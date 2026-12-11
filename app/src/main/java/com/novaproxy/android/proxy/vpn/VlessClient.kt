package com.novaproxy.android.proxy.vpn

import com.novaproxy.android.proxy.DnsResolver
import com.novaproxy.android.proxy.RawWebSocket
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.Socket
import java.net.URI
import java.net.URLDecoder

/**
 * VLESS (version 0) over plain WebSocket, as served by Hossein's Xray on the
 * botkeep host: one public port (61974) multiplexed by the first HTTP bytes —
 * `GET /vmess` goes to VMess, any other `GET ...` (WebSocket upgrade) goes to
 * VLESS on path `/`. No TLS (encryption=none, security=none), so the client
 * speaks plain `ws://` and the server accepts it.
 *
 * One WebSocket stream carries exactly one TCP connection. The VLESS request
 * header is [version=0][uuid 16B][addonLen=0][cmd=1 TCP][port BE][addrType][addr].
 * The response starts with [version][addonLen][addon...]; everything after that
 * is the raw proxied byte stream.
 */
data class VpnConfig(
    val host: String,
    val port: Int,
    val path: String,
    val uuid: String,
    val dohProvider: String = DnsResolver.DOH_SYSTEM,
    val ipPreference: String = DnsResolver.IP_PREF_AUTO,
)

object VlessClient {
    const val DEFAULT_HOST = "node18.botkeep.cloud"
    const val DEFAULT_PORT = 61974
    const val DEFAULT_PATH = "/"

    private const val CMD_TCP = 0x01
    private const val ADDR_IPV4 = 0x01
    private const val ADDR_DOMAIN = 0x02
    private const val ADDR_IPV6 = 0x03

    /** Parses a canonical UUID string ("xxxxxxxx-xxxx-...") into 16 raw bytes, or null. */
    fun parseUuid(raw: String): ByteArray? {
        val hex = raw.trim().replace("-", "").lowercase()
        if (hex.length != 32 || hex.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        return try {
            ByteArray(16) { i ->
                ((hex[i * 2].digitToInt(16) shl 4) or hex[i * 2 + 1].digitToInt(16)).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Parses a `vless://uuid@host:port?encryption=none&security=none&type=ws&path=%2F#name`
     * link (the exact shape the proxy bot generates) into a [VpnConfig], or null.
     */
    fun parseVlessLink(raw: String): VpnConfig? {
        val text = raw.trim()
        if (!text.startsWith("vless://", ignoreCase = true)) return null
        return try {
            val uri = URI(text)
            val uuid = uri.userInfo?.trim().orEmpty()
            if (parseUuid(uuid) == null) return null
            val host = uri.host?.trim().orEmpty()
            if (host.isEmpty()) return null
            val port = if (uri.port > 0) uri.port else DEFAULT_PORT
            val params = (uri.rawQuery ?: "")
                .split("&")
                .mapNotNull { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
                }.toMap()
            val path = params["path"]
                ?.let { URLDecoder.decode(it, "UTF-8") }
                ?.ifEmpty { DEFAULT_PATH }
                ?: DEFAULT_PATH
            VpnConfig(host = host, port = port, path = path, uuid = uuid)
        } catch (_: Exception) {
            null
        }
    }

    private fun buildRequestHeader(uuid: ByteArray, targetHost: String, targetPort: Int): ByteArray {
        val literal = DnsResolver.parseIpLiteralOrNull(targetHost.trim())
        val addrBytes: ByteArray
        val addrType: Int
        when (literal) {
            is Inet4Address -> {
                addrType = ADDR_IPV4
                addrBytes = literal.address
            }
            is Inet6Address -> {
                addrType = ADDR_IPV6
                addrBytes = literal.address
            }
            else -> {
                addrType = ADDR_DOMAIN
                val hostBytes = targetHost.trim().toByteArray(Charsets.UTF_8)
                addrBytes = ByteArray(1 + hostBytes.size)
                addrBytes[0] = hostBytes.size.toByte()
                hostBytes.copyInto(addrBytes, 1)
            }
        }
        val out = ByteArray(1 + 16 + 1 + 1 + 2 + 1 + addrBytes.size)
        var pos = 0
        out[pos++] = 0x00 // VLESS version 0
        uuid.copyInto(out, pos); pos += 16
        out[pos++] = 0x00 // additional info length = 0
        out[pos++] = CMD_TCP.toByte()
        out[pos++] = ((targetPort ushr 8) and 0xFF).toByte()
        out[pos++] = (targetPort and 0xFF).toByte()
        out[pos++] = addrType.toByte()
        addrBytes.copyInto(out, pos)
        return out
    }

    /**
     * Opens one VLESS stream for a single TCP connection to [targetHost]:[targetPort].
     * Returns the open WebSocket plus any payload bytes that arrived together with
     * the VLESS response header (usually empty). The caller owns the socket afterwards.
     *
     * [protect] is applied to the raw TCP socket BEFORE connect, so the stream
     * bypasses the VPN's own TUN interface (otherwise it would loop back into it).
     */
    suspend fun openStream(
        config: VpnConfig,
        targetHost: String,
        targetPort: Int,
        protect: (Socket) -> Boolean,
    ): Pair<RawWebSocket, ByteArray> {
        val uuid = parseUuid(config.uuid) ?: throw IOException("Invalid VLESS UUID")
        // The system resolver would route through our own VPN DNS (10.0.0.1); force
        // a real DoH provider so the VLESS host resolves without a loop.
        val doh = if (config.dohProvider.trim().lowercase() == DnsResolver.DOH_SYSTEM) {
            DnsResolver.DOH_CLOUDFLARE
        } else {
            config.dohProvider
        }
        val ws = RawWebSocket.connect(
            host = config.host,
            domain = config.host,
            timeoutMs = 10_000,
            path = config.path.ifEmpty { DEFAULT_PATH },
            secure = false,
            dohProvider = doh,
            ipPreference = config.ipPreference,
            portOverride = config.port,
            protectSocket = protect,
        )
        try {
            ws.send(buildRequestHeader(uuid, targetHost, targetPort))
            val first = ws.recv() ?: throw IOException("VLESS: no response from server")
            if (first.size < 2) throw IOException("VLESS: short response from server")
            val addonLen = first[1].toInt() and 0xFF
            if (first.size < 2 + addonLen) throw IOException("VLESS: malformed response from server")
            val payload = first.copyOfRange(2 + addonLen, first.size)
            return ws to payload
        } catch (t: Throwable) {
            ws.closeQuietly()
            throw t
        }
    }
}
