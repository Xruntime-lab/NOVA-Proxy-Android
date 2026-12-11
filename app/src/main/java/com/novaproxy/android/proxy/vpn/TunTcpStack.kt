package com.novaproxy.android.proxy.vpn

import com.novaproxy.android.proxy.DnsResolver
import com.novaproxy.android.proxy.ProxyClock
import com.novaproxy.android.proxy.ProxyLogger
import com.novaproxy.android.proxy.RawWebSocket
import com.novaproxy.android.proxy.StatsSnapshot
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Minimal user-space TCP/IP stack for the VPN tunnel.
 *
 * The TUN interface hands us raw IPv4 packets; this engine terminates TCP
 * locally (SYN -> SYN-ACK -> relay -> FIN/RST with correct seq/ack numbers,
 * checksums and MSS clamping) and forwards each connection's payload through
 * one VLESS-over-WebSocket stream to the configured Xray server. DNS (UDP/53)
 * is answered from the app's existing DoH resolver. All other UDP and ICMP
 * are dropped in this v1 (QUIC-capable apps fall back to TCP).
 *
 * Design notes:
 * - One coroutine drains each connection's outbound channel into its VLESS
 *   stream (in-order).
 * - ACKs are sent as soon as data is accepted into the outbound channel.
 * - A timer thread retransmits the oldest un-ACKed segment (RTO 500ms-2s,
 *   up to 6 retries) and reaps idle connections.
 * - All sockets created for the outside world (VLESS streams, DoH) must be
 *   passed through [protect] BEFORE connect, otherwise their packets would
 *   be captured by our own TUN interface and loop forever.
 */
data class VpnStatsSnapshot(
    val bytesUp: Long = 0L,
    val bytesDown: Long = 0L,
    val connectionsActive: Long = 0L,
    val connectionsTotal: Long = 0L,
) {
    fun toStatsSnapshot(): StatsSnapshot = StatsSnapshot(
        connectionsTotal = connectionsTotal,
        connectionsActive = connectionsActive,
        bytesUp = bytesUp,
        bytesDown = bytesDown,
    )
}

private data class FourTuple(val srcIp: Int, val srcPort: Int, val dstIp: Int, val dstPort: Int)

private const val PROTO_TCP = 6
private const val PROTO_UDP = 17
private const val DNS_IP_INT = 0x0A000001 // 10.0.0.1 — our virtual DNS server
private const val RECV_WINDOW = 65535
private const val MSS = 1400
private const val RTO_BASE_MS = 500L
private const val RTO_MAX_MS = 2000L
private const val MAX_RETX = 6
private const val SYN_ACK_MAX_RETRIES = 5
private const val IDLE_TIMEOUT_MS = 120_000L
private const val FIN_WAIT_TIMEOUT_MS = 10_000L
private const val DNS_TTL_SEC = 60L

private const val FLAG_FIN = 0x01
private const val FLAG_SYN = 0x02
private const val FLAG_RST = 0x04
private const val FLAG_PSH = 0x08
private const val FLAG_ACK = 0x10

private fun seqLt(a: Int, b: Int): Boolean = (a - b) < 0
private fun seqLeq(a: Int, b: Int): Boolean = (a - b) <= 0

private fun readU16(b: ByteArray, off: Int): Int =
    ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

private fun readU32(b: ByteArray, off: Int): Long =
    ((b[off].toLong() and 0xFF) shl 24) or
        ((b[off + 1].toLong() and 0xFF) shl 16) or
        ((b[off + 2].toLong() and 0xFF) shl 8) or
        (b[off + 3].toLong() and 0xFF)

private fun writeU16(b: ByteArray, off: Int, v: Int) {
    b[off] = ((v ushr 8) and 0xFF).toByte()
    b[off + 1] = (v and 0xFF).toByte()
}

private fun writeU32(b: ByteArray, off: Int, v: Long) {
    b[off] = ((v ushr 24) and 0xFF).toByte()
    b[off + 1] = ((v ushr 16) and 0xFF).toByte()
    b[off + 2] = ((v ushr 8) and 0xFF).toByte()
    b[off + 3] = (v and 0xFF).toByte()
}

/** Raw one's-complement sum (before the final complement). */
private fun checksumSum(data: ByteArray, off: Int, len: Int): Int {
    var sum = 0L
    var i = off
    val end = off + len
    while (i + 1 < end) {
        sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
        i += 2
    }
    if (i < end) sum += (data[i].toInt() and 0xFF) shl 8
    while (sum ushr 16 != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
    return sum.toInt() and 0xFFFF
}

/** The checksum field value for a buffer whose checksum field is currently zero. */
private fun computeChecksum(data: ByteArray, off: Int, len: Int): Int =
    checksumSum(data, off, len) xor 0xFFFF

private fun ipIntToString(ip: Int): String =
    "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"

private fun buildIpv4Packet(srcIp: Int, dstIp: Int, protocol: Int, payload: ByteArray): ByteArray {
    val total = 20 + payload.size
    val buf = ByteArray(total)
    buf[0] = 0x45 // version 4, IHL 5
    buf[1] = 0
    writeU16(buf, 2, total)
    writeU16(buf, 4, IpIdGenerator.next())
    writeU16(buf, 6, 0x4000) // DF
    buf[8] = 64 // TTL
    buf[9] = protocol.toByte()
    writeU16(buf, 10, 0)
    writeU32(buf, 12, srcIp.toLong() and 0xFFFFFFFFL)
    writeU32(buf, 16, dstIp.toLong() and 0xFFFFFFFFL)
    writeU16(buf, 10, computeChecksum(buf, 0, 20))
    payload.copyInto(buf, 20)
    return buf
}

private object IpIdGenerator {
    private val counter = AtomicInteger(1)
    fun next(): Int = counter.getAndIncrement() and 0xFFFF
}

private fun tcpChecksum(srcIp: Int, dstIp: Int, segment: ByteArray): Int {
    // Pseudo-header: src, dst, zero, protocol, TCP length.
    val pseudo = ByteArray(12)
    writeU32(pseudo, 0, srcIp.toLong() and 0xFFFFFFFFL)
    writeU32(pseudo, 4, dstIp.toLong() and 0xFFFFFFFFL)
    pseudo[8] = 0
    pseudo[9] = PROTO_TCP.toByte()
    writeU16(pseudo, 10, segment.size)
    var sum = checksumSum(pseudo, 0, 12) + checksumSum(segment, 0, segment.size)
    while (sum ushr 16 != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
    return sum xor 0xFFFF
}

private fun buildTcpSegment(
    srcIp: Int,
    dstIp: Int,
    srcPort: Int,
    dstPort: Int,
    seq: Int,
    ack: Int,
    flags: Int,
    window: Int,
    payload: ByteArray,
    mss: Int? = null,
): ByteArray {
    val headerLen = 20 + if (mss != null) 4 else 0
    val buf = ByteArray(headerLen + payload.size)
    writeU16(buf, 0, srcPort)
    writeU16(buf, 2, dstPort)
    writeU32(buf, 4, seq.toLong() and 0xFFFFFFFFL)
    writeU32(buf, 8, ack.toLong() and 0xFFFFFFFFL)
    buf[12] = ((headerLen / 4) shl 4).toByte()
    buf[13] = flags.toByte()
    writeU16(buf, 14, window)
    writeU16(buf, 16, 0)
    writeU16(buf, 18, 0)
    if (mss != null) {
        buf[20] = 2
        buf[21] = 4
        writeU16(buf, 22, mss)
    }
    payload.copyInto(buf, headerLen)
    writeU16(buf, 16, tcpChecksum(srcIp, dstIp, buf))
    return buf
}

private fun buildUdpPacket(
    srcIp: Int,
    dstIp: Int,
    srcPort: Int,
    dstPort: Int,
    payload: ByteArray,
): ByteArray {
    val buf = ByteArray(8 + payload.size)
    writeU16(buf, 0, srcPort)
    writeU16(buf, 2, dstPort)
    writeU16(buf, 4, buf.size)
    writeU16(buf, 6, 0)
    payload.copyInto(buf, 8)
    // UDP checksum over pseudo-header + datagram (0 would also mean "none" for IPv4).
    val pseudo = ByteArray(12)
    writeU32(pseudo, 0, srcIp.toLong() and 0xFFFFFFFFL)
    writeU32(pseudo, 4, dstIp.toLong() and 0xFFFFFFFFL)
    pseudo[8] = 0
    pseudo[9] = PROTO_UDP.toByte()
    writeU16(pseudo, 10, buf.size)
    var sum = checksumSum(pseudo, 0, 12) + checksumSum(buf, 0, buf.size)
    while (sum ushr 16 != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
    var csum = sum xor 0xFFFF
    if (csum == 0) csum = 0xFFFF // a transmitted zero means "no checksum"
    writeU16(buf, 6, csum)
    return buf
}

private data class SentSegment(
    val seq: Int,
    val data: ByteArray,
    var sentMs: Long,
    var retries: Int,
)

private enum class TcpState {
    SYN_RECEIVED,
    ESTABLISHED,
    FIN_WAIT,
    CLOSED,
}

class TunEngine(
    private val tunIn: FileInputStream,
    private val tunOut: FileOutputStream,
    private val config: VpnConfig,
    private val protect: (Socket) -> Boolean,
    private val onStats: (VpnStatsSnapshot) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connections = ConcurrentHashMap<FourTuple, TcpConnection>()
    private val writeLock = Any()

    @Volatile
    private var stopped = false

    private val bytesUp = AtomicLong(0)
    private val bytesDown = AtomicLong(0)
    private val connectionsTotal = AtomicLong(0)
    private val isnRandom = java.security.SecureRandom()

    private val readerThread = Thread(::readerLoop, "NovaVpn-TunReader")
    private val timerThread = Thread(::timerLoop, "NovaVpn-Timer")

    fun start() {
        readerThread.start()
        timerThread.start()
    }

    fun stop() {
        stopped = true
        scope.cancel()
        runCatching { tunIn.close() }
        runCatching { tunOut.close() }
        for (conn in connections.values) conn.close()
        connections.clear()
    }

    fun snapshot(): VpnStatsSnapshot = VpnStatsSnapshot(
        bytesUp = bytesUp.get(),
        bytesDown = bytesDown.get(),
        connectionsActive = connections.size.toLong(),
        connectionsTotal = connectionsTotal.get(),
    )

    private fun writeTun(packet: ByteArray) {
        synchronized(writeLock) {
            try {
                tunOut.write(packet)
                tunOut.flush()
            } catch (e: IOException) {
                if (!stopped) ProxyLogger.d("TUN write failed: ${e.message}")
            }
        }
    }

    private fun readerLoop() {
        val buf = ByteArray(65535)
        while (!stopped) {
            val n = try {
                tunIn.read(buf)
            } catch (_: IOException) {
                if (stopped) return else continue
            }
            if (n <= 0) continue
            try {
                handlePacket(buf, n)
            } catch (t: Throwable) {
                if (!stopped) ProxyLogger.d("TUN packet handling failed: ${t.message}")
            }
        }
    }

    private fun timerLoop() {
        var tick = 0
        while (!stopped) {
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                return
            }
            if (stopped) return
            val now = ProxyClock.monotonicMs()
            for (conn in connections.values) conn.onTimer(now)
            tick++
            if (tick % 4 == 0) {
                runCatching { onStats(snapshot()) }
            }
        }
    }

    private fun handlePacket(packet: ByteArray, len: Int) {
        if (len < 20) return
        if ((packet[0].toInt() ushr 4) and 0xF != 4) return
        val ihl = (packet[0].toInt() and 0xF) * 4
        if (ihl < 20 || len < ihl) return
        val totalLen = readU16(packet, 2)
        if (totalLen < ihl || totalLen > len) return
        if (checksumSum(packet, 0, ihl) != 0xFFFF) return
        val protocol = packet[9].toInt() and 0xFF
        val frag = readU16(packet, 6)
        if (frag and 0x3FFF != 0) return // fragmented — drop in v1
        val srcIp = readU32(packet, 12).toInt()
        val dstIp = readU32(packet, 16).toInt()
        when (protocol) {
            PROTO_TCP -> handleTcp(packet, ihl, totalLen, srcIp, dstIp)
            PROTO_UDP -> handleUdp(packet, ihl, totalLen, srcIp, dstIp)
            else -> Unit // ICMP etc. dropped in v1
        }
    }

    private fun handleTcp(packet: ByteArray, ihl: Int, totalLen: Int, srcIp: Int, dstIp: Int) {
        val tcpLen = totalLen - ihl
        if (tcpLen < 20) return
        // Validate TCP checksum (pseudo-header + segment must fold to 0xFFFF).
        val pseudo = ByteArray(12)
        writeU32(pseudo, 0, srcIp.toLong() and 0xFFFFFFFFL)
        writeU32(pseudo, 4, dstIp.toLong() and 0xFFFFFFFFL)
        pseudo[8] = 0
        pseudo[9] = PROTO_TCP.toByte()
        writeU16(pseudo, 10, tcpLen)
        var sum = checksumSum(pseudo, 0, 12) + checksumSum(packet, ihl, tcpLen)
        while (sum ushr 16 != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        if (sum != 0xFFFF) return

        val srcPort = readU16(packet, ihl)
        val dstPort = readU16(packet, ihl + 2)
        val seq = readU32(packet, ihl + 4).toInt()
        val ack = readU32(packet, ihl + 8).toInt()
        val dataOff = ((packet[ihl + 12].toInt() ushr 4) and 0xF) * 4
        if (dataOff < 20 || tcpLen < dataOff) return
        val flags = packet[ihl + 13].toInt() and 0xFF
        val payloadLen = tcpLen - dataOff
        val payload = if (payloadLen > 0) {
            packet.copyOfRange(ihl + dataOff, ihl + dataOff + payloadLen)
        } else {
            ByteArray(0)
        }

        val key = FourTuple(srcIp, srcPort, dstIp, dstPort)
        val conn = connections[key]
        if (conn != null) {
            conn.onTunPacket(seq, ack, flags, payload)
            return
        }
        if (flags and FLAG_SYN != 0 && flags and FLAG_ACK == 0) {
            if (dstIp == DNS_IP_INT) return // no TCP service on our virtual DNS
            val created = TcpConnection(key, seq)
            connections[key] = created
            connectionsTotal.incrementAndGet()
            created.sendSynAck()
        } else if (flags and FLAG_RST == 0) {
            // Stray packet for an unknown connection: RST so the client gives up fast.
            sendRstFor(key, seq, ack, flags, payloadLen)
        }
    }

    private fun sendRstFor(key: FourTuple, seq: Int, ack: Int, flags: Int, payloadLen: Int) {
        val rstSeq: Int
        val rstAck: Int
        val rstFlags: Int
        if (flags and FLAG_ACK != 0) {
            rstSeq = ack
            rstAck = 0
            rstFlags = FLAG_RST
        } else {
            var a = seq + payloadLen
            if (flags and FLAG_SYN != 0) a += 1
            if (flags and FLAG_FIN != 0) a += 1
            rstSeq = 0
            rstAck = a
            rstFlags = FLAG_RST or FLAG_ACK
        }
        val tcp = buildTcpSegment(
            key.dstIp, key.srcIp, key.dstPort, key.srcPort,
            rstSeq, rstAck, rstFlags, RECV_WINDOW, ByteArray(0),
        )
        writeTun(buildIpv4Packet(key.dstIp, key.srcIp, PROTO_TCP, tcp))
    }

    private fun handleUdp(packet: ByteArray, ihl: Int, totalLen: Int, srcIp: Int, dstIp: Int) {
        val udpLen = totalLen - ihl
        if (udpLen < 8) return
        val srcPort = readU16(packet, ihl)
        val dstPort = readU16(packet, ihl + 2)
        val len = readU16(packet, ihl + 4)
        if (len < 8 || len > udpLen) return
        val payload = packet.copyOfRange(ihl + 8, ihl + len)
        if (dstPort == 53) {
            handleDnsQuery(srcIp, srcPort, payload)
        }
        // Other UDP is dropped in v1 (QUIC-capable apps fall back to TCP).
    }

    private fun handleDnsQuery(srcIp: Int, srcPort: Int, query: ByteArray) {
        scope.launch {
            val response = try {
                buildDnsResponse(query)
            } catch (t: Throwable) {
                ProxyLogger.d("DNS handling failed: ${t.message}")
                null
            } ?: return@launch
            val udp = buildUdpPacket(DNS_IP_INT, srcIp, 53, srcPort, response)
            writeTun(buildIpv4Packet(DNS_IP_INT, srcIp, PROTO_UDP, udp))
        }
    }

    /**
     * Answers one DNS query (A/AAAA) using the app's DoH resolver. The system
     * resolver would loop back through our own VPN DNS, so a real DoH provider
     * is forced here (Cloudflare when the setting is "system").
     */
    private fun buildDnsResponse(query: ByteArray): ByteArray? {
        if (query.size < 12) return null
        val id = readU16(query, 0)
        val qdCount = readU16(query, 4)
        if (qdCount < 1) return null

        // Parse the question section.
        var pos = 12
        val hostLabels = ArrayList<String>()
        var qtype = 0
        var questionEnd = -1
        var steps = 0
        while (pos < query.size && steps < 128) {
            val len = query[pos].toInt() and 0xFF
            if (len == 0) {
                pos++
                break
            }
            if (len and 0xC0 == 0xC0) return null // compressed name in a query: refuse
            if (len > 63 || pos + 1 + len > query.size) return null
            hostLabels.add(String(query, pos + 1, len, Charsets.US_ASCII))
            pos += 1 + len
            steps++
        }
        if (pos + 4 > query.size) return null
        qtype = readU16(query, pos)
        // qclass at pos+2 is ignored (IN assumed).
        questionEnd = pos + 4
        val host = hostLabels.joinToString(".")
        if (host.isEmpty()) return null
        val question = query.copyOfRange(12, questionEnd)

        val doh = if (config.dohProvider.trim().lowercase() == DnsResolver.DOH_SYSTEM) {
            DnsResolver.DOH_CLOUDFLARE
        } else {
            config.dohProvider
        }
        // DoH-only on purpose: the system resolver would loop back through
        // our own VPN DNS (see DnsResolver.resolveViaDohOnly).
        val addrs = DnsResolver.resolveViaDohOnly(host, dohProvider = doh, ipPreference = config.ipPreference)
            ?: return dnsErrorResponse(id, question, rcode = 2) // SERVFAIL

        val wanted = when (qtype) {
            1 -> addrs.filterIsInstance<Inet4Address>()
            28 -> addrs.filterIsInstance<Inet6Address>()
            else -> emptyList()
        }
        return dnsOkResponse(id, question, qtype, wanted)
    }

    private fun dnsErrorResponse(id: Int, question: ByteArray, rcode: Int): ByteArray {
        val out = ByteArray(12 + question.size)
        writeU16(out, 0, id)
        writeU16(out, 2, 0x8180 or rcode)
        writeU16(out, 4, 1)
        writeU16(out, 6, 0)
        writeU16(out, 8, 0)
        writeU16(out, 10, 0)
        question.copyInto(out, 12)
        return out
    }

    private fun dnsOkResponse(
        id: Int,
        question: ByteArray,
        qtype: Int,
        addrs: List<InetAddress>,
    ): ByteArray {
        var size = 12 + question.size
        for (addr in addrs) size += 12 + addr.address.size
        val out = ByteArray(size)
        writeU16(out, 0, id)
        writeU16(out, 2, 0x8180)
        writeU16(out, 4, 1)
        writeU16(out, 6, addrs.size)
        writeU16(out, 8, 0)
        writeU16(out, 10, 0)
        var pos = 12
        question.copyInto(out, pos)
        pos += question.size
        for (addr in addrs) {
            val raw = addr.address
            writeU16(out, pos, 0xC00C) // pointer to the question name
            writeU16(out, pos + 2, qtype)
            writeU16(out, pos + 4, 1) // class IN
            writeU32(out, pos + 6, DNS_TTL_SEC)
            writeU16(out, pos + 10, raw.size)
            raw.copyInto(out, pos + 12)
            pos += 12 + raw.size
        }
        return out
    }

    private fun removeConnection(key: FourTuple) {
        connections.remove(key)
    }

    private inner class TcpConnection(
        private val key: FourTuple,
        private val clientIsn: Int,
    ) {
        private val serverIsn: Int = isnRandom.nextInt()

        @Volatile
        private var state = TcpState.SYN_RECEIVED

        private var clientSeq: Int = clientIsn + 1 // next byte expected from the client
        private var serverSeq: Int = serverIsn // next byte we will send
        private val unacked = ArrayDeque<SentSegment>()
        private var lastActivityMs = ProxyClock.monotonicMs()
        private var synAckSentMs = 0L
        private var synAckRetries = 0
        private var finSentMs = 0L
        private var finSent = false

        @Volatile
        private var closed = false

        private val wsReady = CompletableDeferred<RawWebSocket>()
        private val outbound = Channel<ByteArray>(Channel.UNLIMITED)
        private var drainJob: Job? = null

        @Volatile
        private var ws: RawWebSocket? = null

        private fun dstHostString(): String = ipIntToString(key.dstIp)

        private fun sendSegmentLocked(seq: Int, ack: Int, flags: Int, payload: ByteArray, mss: Int? = null) {
            val tcp = buildTcpSegment(
                key.dstIp, key.srcIp, key.dstPort, key.srcPort,
                seq, ack, flags, RECV_WINDOW, payload, mss,
            )
            writeTun(buildIpv4Packet(key.dstIp, key.srcIp, PROTO_TCP, tcp))
        }

        @Synchronized
        fun sendSynAck() {
            if (closed) return
            sendSegmentLocked(
                serverIsn, clientSeq, FLAG_SYN or FLAG_ACK, ByteArray(0), MSS,
            )
            if (serverSeq == serverIsn) serverSeq = serverIsn + 1
            synAckSentMs = ProxyClock.monotonicMs()
            synAckRetries++
            lastActivityMs = synAckSentMs
        }

        @Synchronized
        fun sendAck() {
            if (closed) return
            sendSegmentLocked(serverSeq, clientSeq, FLAG_ACK, ByteArray(0))
        }

        @Synchronized
        fun sendFin() {
            if (closed || finSent) return
            finSent = true
            state = TcpState.FIN_WAIT
            sendSegmentLocked(serverSeq, clientSeq, FLAG_FIN or FLAG_ACK, ByteArray(0))
            serverSeq += 1
            finSentMs = ProxyClock.monotonicMs()
        }

        @Synchronized
        fun sendRst() {
            if (closed) return
            sendSegmentLocked(serverSeq, clientSeq, FLAG_RST or FLAG_ACK, ByteArray(0))
        }

        @Synchronized
        fun onTunPacket(seq: Int, ack: Int, flags: Int, payload: ByteArray) {
            if (closed) return
            lastActivityMs = ProxyClock.monotonicMs()
            if (flags and FLAG_RST != 0) {
                cleanupLocked()
                return
            }
            when (state) {
                TcpState.SYN_RECEIVED -> {
                    if (flags and FLAG_SYN != 0) {
                        if (seq == clientIsn) sendSynAck() // duplicate SYN: resend SYN-ACK
                        return
                    }
                    if (flags and FLAG_ACK != 0 && ack == serverIsn + 1) {
                        state = TcpState.ESTABLISHED
                        startVless()
                    } else {
                        return
                    }
                }
                TcpState.FIN_WAIT -> {
                    if (flags and FLAG_ACK != 0 && seqLeq(serverSeq, ack)) {
                        cleanupLocked()
                    } else if (flags and FLAG_FIN != 0 && seq + payload.size == clientSeq) {
                        // The client's FIN arrived after we sent ours: ACK it so
                        // it stops retransmitting while we wait for our FIN's ACK.
                        clientSeq += 1
                        sendAck()
                    }
                    return
                }
                TcpState.ESTABLISHED -> Unit
                TcpState.CLOSED -> return
            }
            if (flags and FLAG_ACK != 0) onAckLocked(ack)
            if (payload.isNotEmpty()) handleDataLocked(seq, payload)
            if (flags and FLAG_FIN != 0) {
                // The FIN occupies the sequence number right after this segment's data.
                if (seq + payload.size == clientSeq) {
                    clientSeq += 1
                    sendAck()
                    outbound.close() // drain flushes, then closes the stream and sends our FIN
                } else if (seq + payload.size < clientSeq) {
                    sendAck() // duplicate FIN
                }
                // else: gap — ignore; the client will retransmit.
            }
        }

        private fun onAckLocked(ack: Int) {
            while (unacked.isNotEmpty()) {
                val seg = unacked.first()
                if (seqLeq(seg.seq + seg.data.size, ack)) {
                    unacked.removeFirst()
                } else {
                    break
                }
            }
        }

        private fun handleDataLocked(seq: Int, payload: ByteArray) {
            if (seqLeq(seq + payload.size, clientSeq)) {
                sendAck() // duplicate retransmission of already-accepted data
                return
            }
            if (seqLt(clientSeq, seq)) {
                sendAck() // gap: ask the client to retransmit from clientSeq
                return
            }
            val skip = clientSeq - seq // partial overlap: trim the already-seen prefix
            val fresh = if (skip > 0) payload.copyOfRange(skip, payload.size) else payload
            clientSeq += fresh.size
            bytesUp.addAndGet(fresh.size.toLong())
            if (outbound.trySend(fresh).isFailure) {
                // Channel already closed (FIN seen) — data is dropped; we are closing anyway.
                return
            }
            sendAck()
        }

        @Synchronized
        fun onWsData(data: ByteArray) {
            if (closed || state != TcpState.ESTABLISHED) return
            lastActivityMs = ProxyClock.monotonicMs()
            var off = 0
            while (off < data.size) {
                val len = minOf(MSS, data.size - off)
                val chunk = data.copyOfRange(off, off + len)
                sendSegmentLocked(serverSeq, clientSeq, FLAG_PSH or FLAG_ACK, chunk)
                unacked.addLast(SentSegment(serverSeq, chunk, ProxyClock.monotonicMs(), 0))
                serverSeq += len
                bytesDown.addAndGet(len.toLong())
                off += len
            }
        }

        @Synchronized
        fun onWsClosed() {
            if (closed || finSent) return
            if (state == TcpState.ESTABLISHED) {
                sendFin() // remote closed: half-close towards the client
            }
        }

        @Synchronized
        fun onTimer(nowMs: Long) {
            if (closed) return
            when (state) {
                TcpState.SYN_RECEIVED -> {
                    if (nowMs - synAckSentMs > RTO_BASE_MS) {
                        if (synAckRetries >= SYN_ACK_MAX_RETRIES) {
                            sendRst()
                            cleanupLocked()
                        } else {
                            sendSynAck()
                        }
                    }
                }
                TcpState.FIN_WAIT -> {
                    if (nowMs - finSentMs > FIN_WAIT_TIMEOUT_MS) cleanupLocked()
                }
                TcpState.ESTABLISHED -> {
                    val oldest = unacked.firstOrNull()
                    if (oldest != null) {
                        val rto = minOf(RTO_BASE_MS shl oldest.retries, RTO_MAX_MS)
                        if (nowMs - oldest.sentMs > rto) {
                            if (oldest.retries >= MAX_RETX) {
                                sendRst()
                                cleanupLocked()
                                return
                            }
                            oldest.retries++
                            oldest.sentMs = nowMs
                            sendSegmentLocked(
                                oldest.seq, clientSeq, FLAG_PSH or FLAG_ACK, oldest.data,
                            )
                        }
                    }
                    if (nowMs - lastActivityMs > IDLE_TIMEOUT_MS) {
                        sendRst()
                        cleanupLocked()
                    }
                }
                TcpState.CLOSED -> Unit
            }
        }

        private fun startVless() {
            drainJob = scope.launch {
                val socket = try {
                    wsReady.await()
                } catch (t: Throwable) {
                    if (t !is CancellationException) {
                        sendRst()
                        cleanup()
                    }
                    return@launch
                }
                ws = socket
                var ok = true
                for (payload in outbound) {
                    try {
                        socket.send(payload)
                    } catch (t: Throwable) {
                        if (t !is CancellationException) ok = false
                        break
                    }
                }
                if (!ok) {
                    sendRst()
                    cleanup()
                    return@launch
                }
                try {
                    socket.closeQuietly()
                } catch (_: Exception) {
                }
                sendFin()
            }
            scope.launch {
                var socket: RawWebSocket? = null
                try {
                    val (opened, initial) = VlessClient.openStream(
                        config, dstHostString(), key.dstPort, protect,
                    )
                    socket = opened
                    wsReady.complete(opened)
                    if (initial.isNotEmpty()) onWsData(initial)
                    while (!stopped && !closed) {
                        val msg = opened.recv() ?: break
                        onWsData(msg)
                    }
                    onWsClosed()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    if (socket == null) {
                        if (!wsReady.isCompleted) wsReady.completeExceptionally(t)
                        sendRst()
                        cleanup()
                    } else {
                        onWsClosed()
                    }
                }
            }
        }

        @Synchronized
        fun close() {
            cleanupLocked()
        }

        private fun cleanupLocked() {
            if (closed) return
            closed = true
            state = TcpState.CLOSED
            drainJob?.cancel()
            drainJob = null
            try {
                ws?.closeQuietly()
            } catch (_: Exception) {
            }
            ws = null
            outbound.close()
            removeConnection(key)
        }
    }
}
