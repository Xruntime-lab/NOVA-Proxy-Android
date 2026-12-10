package com.novaproxy.android.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.math.min

interface ClientStream {
    fun read(buf: ByteArray): Int
    fun readExactly(n: Int): ByteArray
    fun write(data: ByteArray)
    fun write(data: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        if (off == 0 && len == data.size) {
            write(data)
        } else {
            write(data.copyOfRange(off, off + len))
        }
    }
    fun close()
}

class RawClientStream(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: OutputStream,
) : ClientStream {
    private val writeLock = Any()

    override fun read(buf: ByteArray): Int = input.read(buf)

    override fun readExactly(n: Int): ByteArray {
        val out = ByteArray(n)
        input.readFully(out)
        return out
    }

    override fun write(data: ByteArray) = write(data, 0, data.size)

    override fun write(data: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        synchronized(writeLock) {
            output.write(data, off, len)
            output.flush()
        }
    }

    override fun close() {
        try { socket.close() } catch (_: Exception) {}
    }
}

class FakeTlsClientStream(
    private val tlsStream: FakeTlsStream,
) : ClientStream {
    override fun read(buf: ByteArray): Int = tlsStream.read(buf)

    override fun readExactly(n: Int): ByteArray = tlsStream.readExactly(n)

    override fun write(data: ByteArray) = tlsStream.write(data, 0, data.size)

    override fun write(data: ByteArray, off: Int, len: Int) = tlsStream.write(data, off, len)

    override fun close() = tlsStream.close()
}

object ProxyBridge {
    private const val TCP_BACKOFF_INITIAL_MS = 30_000L
    private const val TCP_BACKOFF_MAX_MS = 3_600_000L
    private const val CF_RACE_STAGGER_MS = 1_000L
    private const val AUTO_P80_STAGGER_MS = 750L
    private const val CF_TLS_TIMEOUT_MS = 4_500
    private const val CF_HTTP80_TIMEOUT_MS = 4_500
    private const val WS_HEARTBEAT_IDLE_MS = 25_000L
    private const val WS_HEARTBEAT_PONG_TIMEOUT_MS = 10_000L

    private data class TcpEndpoint(val dst: String, val port: Int)

    internal data class CfConnectWinner(
        val ws: RawWebSocket,
        val baseDomain: String,
        val usedPort80: Boolean,
        val rttMs: Long,
    )

    private val tcpFailures = ConcurrentHashMap<TcpEndpoint, Int>()
    private val tcpRetryAfterMs = ConcurrentHashMap<TcpEndpoint, Long>()
    private val tcpConnecting = ConcurrentHashMap.newKeySet<TcpEndpoint>()

    fun resetTcpBackoff() {
        tcpFailures.clear()
        tcpRetryAfterMs.clear()
        tcpConnecting.clear()
    }

    suspend fun doFallback(
        stream: ClientStream,
        relayInit: ByteArray,
        label: String,
        dc: Int,
        isTestDc: Boolean,
        isMedia: Boolean,
        ctx: CryptoCtx,
        splitter: MsgSplitter?,
        config: ProxyConfig,
        balancer: DomainBalancer,
        cfWorkerPool: CfWorkerPool,
        h2Pool: CfH2Pool?,
        protoTag: ByteArray,
        cfProxyPool: CfProxyWsPool? = null,
        relayDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clientSetup: ClientSetupGuard = ClientSetupGuard.NOOP,
    ): Boolean {
        val ipTable = if (isTestDc) DC_TEST_IPS else DC_DEFAULT_IPS
        val fallbackDst = ipTable[dc]
        val useCf = config.fallbackCfproxy && !isTestDc
        val workerDomains = config.cfproxyWorkerDomains

        val methods = ArrayList<String>(3)
        if (workerDomains.isNotEmpty() && fallbackDst != null) {
            methods.add("cf_worker")
        }
        if (useCf) {
            methods.add("cf")
        }
        if (fallbackDst != null) {
            methods.add("tcp")
        }

        for (method in methods) {
            when (method) {
                "cf_worker" -> if (fallbackDst != null) {
                    val ok = cfWorkerFallback(
                        stream = stream,
                        relayInit = relayInit,
                        label = label,
                        ctx = ctx,
                        dc = dc,
                        isTestDc = isTestDc,
                        isMedia = isMedia,
                        fallbackDst = fallbackDst,
                        config = config,
                        cfWorkerPool = cfWorkerPool,
                        relayDispatcher = relayDispatcher,
                        clientSetup = clientSetup,
                    )
                    if (ok) return true
                }
                "cf" -> {
                    if (isMedia && h2Pool != null) {
                        val channel = clientSetup.guard { h2Pool.open(dc, label) }
                        if (channel != null) {
                            ProxyStats.connectionsH2.incrementAndGet()
                            ProxyStats.connectionsCfproxy.incrementAndGet()
                            ProxyStats.setActiveRoute(ActiveRoute.CF_H2)
                            h2Pool.bridgeH2(stream, channel, ctx, protoTag)
                            return true
                        }
                    }
                    val ok = cfProxyFallback(
                        stream = stream,
                        relayInit = relayInit,
                        label = label,
                        ctx = ctx,
                        dc = dc,
                        isMedia = isMedia,
                        splitter = splitter,
                        config = config,
                        balancer = balancer,
                        cfProxyPool = cfProxyPool,
                        relayDispatcher = relayDispatcher,
                        clientSetup = clientSetup,
                    )
                    if (ok) return true
                }
                "tcp" -> if (fallbackDst != null) {
                    val ok = tcpFallback(
                        stream = stream,
                        dst = fallbackDst,
                        port = 443,
                        relayInit = relayInit,
                        label = label,
                        ctx = ctx,
                        bufferSize = config.bufferSize,
                        relayDispatcher = relayDispatcher,
                        clientSetup = clientSetup,
                    )
                    if (ok) return true
                }
            }
        }
        return false
    }

    private suspend fun cfWorkerFallback(
        stream: ClientStream,
        relayInit: ByteArray,
        label: String,
        ctx: CryptoCtx,
        dc: Int,
        isTestDc: Boolean,
        isMedia: Boolean,
        fallbackDst: String,
        config: ProxyConfig,
        cfWorkerPool: CfWorkerPool,
        relayDispatcher: CoroutineDispatcher,
        clientSetup: ClientSetupGuard,
    ): Boolean {
        val mediaTag = if (isMedia) " media" else ""
        val workerDomains = config.cfproxyWorkerDomains
        if (workerDomains.isEmpty()) return false

        var ws: RawWebSocket? = null
        val pooled = if (isTestDc) null else cfWorkerPool.get(dc, fallbackDst, workerDomains)
        if (pooled != null) {
            try {
                pooled.ws.sendInit(relayInit)
                ws = pooled.ws
                val portTag = if (pooled.usedPort80) " :80" else ""
                ProxyLogger.i("[$label] DC$dc$mediaTag -> CF worker pool hit via ${pooled.workerDomain}$portTag for $fallbackDst")
            } catch (e: CancellationException) {
                pooled.ws.closeQuietly()
                throw e
            } catch (exc: Exception) {
                pooled.ws.closeQuietly()
                ProxyLogger.d("[$label] Stale CF worker pooled socket for DC$dc (${exc.message}), reconnecting fresh")
            }
        }

        if (ws == null) {
            val connected = clientSetup.guard {
                cfWorkerPool.connectOne(
                    workerDomains = workerDomains,
                    fallbackDst = fallbackDst,
                    dc = dc,
                    cfg = config,
                    timeoutMs = 10_000,
                )
            } ?: return false
            try {
                connected.ws.sendInit(relayInit)
            } catch (e: CancellationException) {
                connected.ws.closeQuietly()
                throw e
            } catch (exc: Exception) {
                connected.ws.closeQuietly()
                cfWorkerPool.reportFailure(connected.workerDomain, exc)
                ProxyLogger.w("[$label] DC$dc$mediaTag CF worker ${connected.workerDomain} init failed: ${exc.javaClass.simpleName}: ${exc.message}")
                return false
            }
            val portTag = if (connected.usedPort80) " :80" else ""
            ProxyLogger.i("[$label] DC$dc$mediaTag -> CF worker ${connected.workerDomain}$portTag for $fallbackDst")
            ws = connected.ws
        }

        val readyWs = ws ?: return false
        ProxyStats.connectionsCfproxy.incrementAndGet()
        ProxyStats.setActiveRoute(ActiveRoute.CF_WORKER)
        bridgeWsReencrypt(
            stream = stream,
            ws = readyWs,
            label = label,
            ctx = ctx,
            dc = dc,
            isMedia = isMedia,
            splitter = null,
            relayDispatcher = relayDispatcher,
        )
        return true
    }

    private suspend fun cfProxyFallback(
        stream: ClientStream,
        relayInit: ByteArray,
        label: String,
        ctx: CryptoCtx,
        dc: Int,
        isMedia: Boolean,
        splitter: MsgSplitter?,
        config: ProxyConfig,
        balancer: DomainBalancer,
        cfProxyPool: CfProxyWsPool?,
        relayDispatcher: CoroutineDispatcher,
        clientSetup: ClientSetupGuard,
    ): Boolean {
        val mediaTag = if (isMedia) " media" else ""

        // Fast path: reuse a pre-warmed CF proxy WebSocket if available.
        val pooled = cfProxyPool?.get(dc)
        if (pooled != null) {
            try {
                pooled.ws.sendInit(relayInit)
                val routeTag = if (pooled.usedPort80) "cf-p80" else "cf"
                val liveRoute = when {
                    config.disableSecure -> ActiveRoute.CF_HTTP80
                    pooled.usedPort80 -> ActiveRoute.CF_HTTP80_AUTO
                    else -> ActiveRoute.CF_TLS
                }
                ProxyLogger.i("[$label] DC$dc$mediaTag -> CF proxy pool hit ($routeTag)")
                ProxyStats.connectionsCfproxy.incrementAndGet()
                ProxyStats.setActiveRoute(liveRoute)
                bridgeWsReencrypt(
                    stream = stream,
                    ws = pooled.ws,
                    label = label,
                    ctx = ctx,
                    dc = dc,
                    isMedia = isMedia,
                    splitter = splitter,
                    relayDispatcher = relayDispatcher,
                )
                return true
            } catch (e: CancellationException) {
                pooled.ws.closeQuietly()
                throw e
            } catch (exc: Exception) {
                pooled.ws.closeQuietly()
                ProxyLogger.d("[$label] Stale CF proxy pooled socket for DC$dc (${exc.message}), racing fresh")
            }
        }

        val modeDesc = when {
            config.disableSecure -> "port 80"
            config.autoPort80Fallback && balancer.isCfTlsBlocked() -> "auto port 80"
            config.autoPort80Fallback -> "TLS 443 / auto :80"
            else -> "TLS 443"
        }
        ProxyLogger.i("[$label] DC$dc$mediaTag -> trying CF proxy ($modeDesc)")
        val connectStarted = ProxyClock.monotonicMs()
        val orderedDomains = balancer.getDomainsForDc(dc)
        if (orderedDomains.isEmpty()) return false

        // Race first wave (up to 3 top-ranked domains), then a second wave of 3 if all failed.
        var winner = clientSetup.guard {
            val firstWave = raceCfDomains(
                dc = dc,
                candidates = orderedDomains.take(3),
                config = config,
                balancer = balancer,
                label = label,
                mediaTag = mediaTag,
            )
            if (firstWave != null || orderedDomains.size <= 3) {
                firstWave
            } else {
                raceCfDomains(
                    dc = dc,
                    candidates = orderedDomains.drop(3).take(3),
                    config = config,
                    balancer = balancer,
                    label = label,
                    mediaTag = mediaTag,
                )
            }
        }
        if (winner == null) return false

        val setupMs = ProxyClock.monotonicMs() - connectStarted
        val routeTag = if (winner.usedPort80) "cf-p80" else "cf"
        val liveRoute = when {
            winner.usedPort80 && config.disableSecure -> ActiveRoute.CF_HTTP80
            winner.usedPort80 -> ActiveRoute.CF_HTTP80_AUTO
            else -> ActiveRoute.CF_TLS
        }
        ProxyLogger.d("[$label] WS CONNECT DC$dc$mediaTag route=$routeTag setup_ms=$setupMs")
        if (balancer.reportSuccess(dc, winner.baseDomain, winner.rttMs, usedPort80 = winner.usedPort80)) {
            ProxyLogger.i("[$label] Switched active CF domain (rtt=${winner.rttMs}ms, $routeTag)")
        }

        ProxyStats.connectionsCfproxy.incrementAndGet()
        ProxyStats.setActiveRoute(liveRoute)
        try {
            winner.ws.sendInit(relayInit)
        } catch (exc: Exception) {
            winner.ws.closeQuietly()
            throw exc
        }
        bridgeWsReencrypt(
            stream = stream,
            ws = winner.ws,
            label = label,
            ctx = ctx,
            dc = dc,
            isMedia = isMedia,
            splitter = splitter,
            relayDispatcher = relayDispatcher,
        )
        return true
    }

    private suspend fun raceCfDomains(
        dc: Int,
        candidates: List<String>,
        config: ProxyConfig,
        balancer: DomainBalancer,
        label: String,
        mediaTag: String,
    ): CfConnectWinner? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) {
            return connectSingleCfDomain(dc, candidates[0], config, balancer, label, mediaTag)
        }

        val winnerRef = AtomicReference<CfConnectWinner?>(null)
        val done = CompletableDeferred<CfConnectWinner?>()
        val remaining = AtomicInteger(candidates.size)
        val failedSignal = Channel<Unit>(Channel.CONFLATED)

        return coroutineScope {
            val launcher = launch(Dispatchers.IO) {
                for ((idx, baseDomain) in candidates.withIndex()) {
                    if (winnerRef.get() != null || !isActive) break
                    if (idx > 0) {
                        withTimeoutOrNull(CF_RACE_STAGGER_MS) { failedSignal.receive() }
                        if (winnerRef.get() != null || !isActive) break
                    }
                    launch {
                        val res = try {
                            connectSingleCfDomain(dc, baseDomain, config, balancer, label, mediaTag)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        if (res != null) {
                            if (winnerRef.compareAndSet(null, res)) {
                                if (!done.complete(res)) {
                                    res.ws.closeQuietly()
                                }
                            } else {
                                res.ws.closeQuietly()
                            }
                        } else {
                            failedSignal.trySend(Unit)
                            if (remaining.decrementAndGet() == 0) {
                                done.complete(null)
                            }
                        }
                    }
                }
            }

            val result = try {
                done.await()
            } catch (e: CancellationException) {
                done.cancel()
                launcher.cancel()
                failedSignal.close()
                winnerRef.getAndSet(null)?.ws?.closeQuietly()
                throw e
            }
            launcher.cancel()
            failedSignal.close()
            result
        }
    }

    internal suspend fun connectSingleCfDomain(
        dc: Int,
        baseDomain: String,
        config: ProxyConfig,
        balancer: DomainBalancer,
        label: String,
        mediaTag: String,
    ): CfConnectWinner? {
        val domain = "kws$dc.$baseDomain"
        val cleanIp = config.effectiveCfCleanIp

        // Direct port 80 (manual override) or TLS-only (auto-fallback disabled)
        if (config.disableSecure || !config.autoPort80Fallback) {
            val secure = !config.disableSecure
            val winner = connectSinglePort(
                dc = dc,
                baseDomain = baseDomain,
                domain = domain,
                cleanIp = cleanIp,
                secure = secure,
                config = config,
                label = label,
                mediaTag = mediaTag,
            )
            if (winner == null) {
                balancer.reportFailure(baseDomain, tlsSpecific = false)
            }
            return winner
        }

        // TLS :443 already known blocked on this network/domain -> go straight to HTTP :80 in 0ms.
        if (balancer.shouldPreferPort80(baseDomain)) {
            val http80 = connectSinglePort(
                dc = dc,
                baseDomain = baseDomain,
                domain = domain,
                cleanIp = cleanIp,
                secure = false,
                config = config,
                label = label,
                mediaTag = mediaTag,
            )
            if (http80 != null) return http80

            // Port 80 failed too; probe TLS :443 once before cooling down the domain.
            val tls443 = connectSinglePort(
                dc = dc,
                baseDomain = baseDomain,
                domain = domain,
                cleanIp = cleanIp,
                secure = true,
                config = config,
                label = label,
                mediaTag = mediaTag,
            )
            if (tls443 != null) return tls443

            balancer.reportFailure(baseDomain, tlsSpecific = false)
            return null
        }

        // Unknown TLS status with autoPort80Fallback: stagger-race TLS :443 vs HTTP :80.
        return raceTlsAndPort80(
            dc = dc,
            baseDomain = baseDomain,
            domain = domain,
            cleanIp = cleanIp,
            config = config,
            balancer = balancer,
            label = label,
            mediaTag = mediaTag,
        )
    }

    private suspend fun connectSinglePort(
        dc: Int,
        baseDomain: String,
        domain: String,
        cleanIp: String,
        secure: Boolean,
        config: ProxyConfig,
        label: String,
        mediaTag: String,
    ): CfConnectWinner? {
        val started = ProxyClock.monotonicMs()
        return try {
            val ws = RawWebSocket.connect(
                host = domain,
                domain = domain,
                timeoutMs = if (secure) CF_TLS_TIMEOUT_MS else CF_HTTP80_TIMEOUT_MS,
                path = WS_PATH,
                secure = secure,
                bufferSize = config.bufferSize,
                dohProvider = config.dohProvider,
                ipPreference = config.ipPreference,
                cleanIpOverride = cleanIp,
            )
            val rtt = (ProxyClock.monotonicMs() - started).coerceAtLeast(1L)
            CfConnectWinner(ws, baseDomain, usedPort80 = !secure, rttMs = rtt)
        } catch (e: CancellationException) {
            throw e
        } catch (exc: Exception) {
            ProxyLogger.w(
                "[$label] DC$dc$mediaTag CF proxy (${if (secure) "443" else "80"}) failed: " +
                    "${exc.javaClass.simpleName}: ${exc.message}"
            )
            null
        }
    }

    private suspend fun raceTlsAndPort80(
        dc: Int,
        baseDomain: String,
        domain: String,
        cleanIp: String,
        config: ProxyConfig,
        balancer: DomainBalancer,
        label: String,
        mediaTag: String,
    ): CfConnectWinner? {
        val winnerRef = AtomicReference<CfConnectWinner?>(null)
        val done = CompletableDeferred<CfConnectWinner?>()
        val tlsFailedSignal = Channel<Unit>(Channel.CONFLATED)
        val tlsFailedFlag = AtomicBoolean(false)
        val remaining = AtomicInteger(2)

        return coroutineScope {
            val tlsJob = launch(Dispatchers.IO) {
                val started = ProxyClock.monotonicMs()
                try {
                    val ws = RawWebSocket.connect(
                        host = domain,
                        domain = domain,
                        timeoutMs = CF_TLS_TIMEOUT_MS,
                        path = WS_PATH,
                        secure = true,
                        bufferSize = config.bufferSize,
                        dohProvider = config.dohProvider,
                        ipPreference = config.ipPreference,
                        cleanIpOverride = cleanIp,
                    )
                    val rtt = (ProxyClock.monotonicMs() - started).coerceAtLeast(1L)
                    val win = CfConnectWinner(ws, baseDomain, usedPort80 = false, rttMs = rtt)
                    if (winnerRef.compareAndSet(null, win)) {
                        if (!done.complete(win)) {
                            ws.closeQuietly()
                        }
                    } else {
                        ws.closeQuietly()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (exc: Exception) {
                    if (!isActive || winnerRef.get() != null) return@launch
                    tlsFailedFlag.set(true)
                    ProxyLogger.w(
                        "[$label] DC$dc$mediaTag CF proxy (443) failed: ${exc.javaClass.simpleName}: ${exc.message}"
                    )
                    tlsFailedSignal.trySend(Unit)
                    if (remaining.decrementAndGet() == 0) {
                        done.complete(null)
                    }
                }
            }

            val http80Job = launch(Dispatchers.IO) {
                // Give TLS :443 a brief head start; wake immediately if :443 fails early.
                withTimeoutOrNull(AUTO_P80_STAGGER_MS) {
                    tlsFailedSignal.receive()
                }
                if (winnerRef.get() != null || !isActive) {
                    if (remaining.decrementAndGet() == 0) {
                        done.complete(null)
                    }
                    return@launch
                }
                val started = ProxyClock.monotonicMs()
                try {
                    val ws = RawWebSocket.connect(
                        host = domain,
                        domain = domain,
                        timeoutMs = CF_HTTP80_TIMEOUT_MS,
                        path = WS_PATH,
                        secure = false,
                        bufferSize = config.bufferSize,
                        dohProvider = config.dohProvider,
                        ipPreference = config.ipPreference,
                        cleanIpOverride = cleanIp,
                    )
                    val rtt = (ProxyClock.monotonicMs() - started).coerceAtLeast(1L)
                    val win = CfConnectWinner(ws, baseDomain, usedPort80 = true, rttMs = rtt)
                    if (winnerRef.compareAndSet(null, win)) {
                        if (!done.complete(win)) {
                            ws.closeQuietly()
                        }
                    } else {
                        ws.closeQuietly()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (exc: Exception) {
                    if (!isActive || winnerRef.get() != null) return@launch
                    ProxyLogger.w(
                        "[$label] DC$dc$mediaTag CF proxy (80) failed: ${exc.javaClass.simpleName}: ${exc.message}"
                    )
                    if (remaining.decrementAndGet() == 0) {
                        done.complete(null)
                    }
                }
            }

            val winner = try {
                done.await()
            } catch (e: CancellationException) {
                done.cancel()
                tlsJob.cancel()
                http80Job.cancel()
                tlsFailedSignal.close()
                winnerRef.getAndSet(null)?.ws?.closeQuietly()
                throw e
            }
            tlsJob.cancel()
            http80Job.cancel()
            tlsFailedSignal.close()

            if (winner != null && winner.usedPort80) {
                balancer.reportFailure(baseDomain, tlsSpecific = true)
                val reason = if (tlsFailedFlag.get()) "TLS failed" else "TLS stalled"
                ProxyLogger.i(
                    "[$label] DC$dc$mediaTag auto port-80 switch succeeded ($reason, rtt=${winner.rttMs}ms)"
                )
            } else if (winner == null) {
                balancer.reportFailure(baseDomain, tlsSpecific = false)
            }
            winner
        }
    }

    private suspend fun tcpFallback(
        stream: ClientStream,
        dst: String,
        port: Int,
        relayInit: ByteArray,
        label: String,
        ctx: CryptoCtx,
        bufferSize: Int,
        relayDispatcher: CoroutineDispatcher,
        clientSetup: ClientSetupGuard,
    ): Boolean = withContext(relayDispatcher) {
        val key = TcpEndpoint(dst, port)
        val now = ProxyClock.monotonicMs()
        val retryAt = tcpRetryAfterMs[key] ?: 0L
        if (now < retryAt || !tcpConnecting.add(key)) {
            ProxyLogger.d("[$label] TCP fallback to $dst:$port skipped (backoff or connecting)")
            return@withContext false
        }

        val remote = Socket()
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                try { remote.close() } catch (_: Exception) {}
                stream.close()
            }
        }
        try {
            try {
                ProxyLogger.i("[$label] TCP fallback to $dst:$port")
                remote.tcpNoDelay = true
                runCatching { remote.keepAlive = true }
                runCatching {
                    remote.receiveBufferSize = bufferSize
                    remote.sendBufferSize = bufferSize
                }
                clientSetup.guard {
                    val dialCancel = coroutineContext[Job]?.invokeOnCompletion { cause ->
                        if (cause != null) {
                            try { remote.close() } catch (_: Exception) {}
                        }
                    }
                    try {
                        remote.connect(InetSocketAddress(dst, port), 8_000)
                        val remoteOut = remote.getOutputStream()
                        remoteOut.write(relayInit)
                        remoteOut.flush()
                    } finally {
                        dialCancel?.dispose()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (exc: Exception) {
                val failures = (tcpFailures[key] ?: 0) + 1
                tcpFailures[key] = failures
                val exp = min(failures - 1, 7)
                val delayMs = min(TCP_BACKOFF_INITIAL_MS shl exp, TCP_BACKOFF_MAX_MS)
                tcpRetryAfterMs[key] = ProxyClock.monotonicMs() + delayMs
                ProxyLogger.w("[$label] TCP fallback to $dst:$port failed: ${exc.javaClass.simpleName}: ${exc.message}; retry in ${delayMs / 1000}s")
                try { remote.close() } catch (_: Exception) {}
                return@withContext false
            } finally {
                tcpConnecting.remove(key)
            }

            tcpFailures.remove(key)
            tcpRetryAfterMs.remove(key)
            ProxyStats.connectionsTcpFallback.incrementAndGet()
            ProxyStats.setActiveRoute(ActiveRoute.TCP_FALLBACK)
            bridgeTcpReencrypt(stream, remote, label, ctx, relayDispatcher)
            true
        } finally {
            cancelHandle?.dispose()
            try { remote.close() } catch (_: Exception) {}
        }
    }

    suspend fun bridgeWsReencrypt(
        stream: ClientStream,
        ws: RawWebSocket,
        label: String,
        ctx: CryptoCtx,
        dc: Int? = null,
        isMedia: Boolean = false,
        splitter: MsgSplitter? = null,
        relayDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) = withContext(relayDispatcher) {
        val dcTag = if (dc != null) "DC$dc${if (isMedia) "m" else ""}" else "DC?"
        var upBytes = 0L
        var downBytes = 0L
        var upPackets = 0L
        var downPackets = 0L
        val startTime = ProxyClock.monotonicMs()
        val closeReason = AtomicReference("normal")
        val firstFinisher = AtomicBoolean(false)

        fun recordCloseReason(reason: String) {
            if (firstFinisher.compareAndSet(false, true)) {
                closeReason.set(reason)
            }
        }

        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                ws.closeQuietly()
                stream.close()
            }
        }

        try {
            coroutineScope {
                val heartbeatJob = launch {
                    while (isActive && !ws.isClosed) {
                        delay(WS_HEARTBEAT_IDLE_MS)
                        if (ws.isClosed) break
                        val idleMs = ProxyClock.monotonicMs() - ws.lastRecvMs
                        if (idleMs < WS_HEARTBEAT_IDLE_MS) continue
                        val pingSentMs = ProxyClock.monotonicMs()
                        try {
                            ws.ping()
                        } catch (_: Exception) {
                            recordCloseReason("upstream: ping_failed")
                            ws.closeQuietly()
                            stream.close()
                            break
                        }
                        delay(WS_HEARTBEAT_PONG_TIMEOUT_MS)
                        if (!ws.isClosed && ws.lastRecvMs < pingSentMs && ws.lastPongMs < pingSentMs) {
                            recordCloseReason("upstream: pong_timeout")
                            ProxyLogger.d("[$label] $dcTag WS heartbeat pong timeout; closing dead socket")
                            ws.closeQuietly()
                            stream.close()
                            break
                        }
                    }
                }

                val tcpToWs = launch {
                    val buf = ByteArray(65536)
                    val plainBuf = if (splitter != null) ByteArray(65536) else null
                    val encBuf = if (splitter != null) ByteArray(65536) else null
                    try {
                        while (true) {
                            val n = stream.read(buf)
                            if (n <= 0) {
                                recordCloseReason("normal")
                                if (splitter != null) {
                                    val tail = splitter.flush()
                                    if (tail.isNotEmpty()) {
                                        ws.send(tail[0])
                                    }
                                }
                                break
                            }
                            ProxyStats.bytesUp.addAndGet(n.toLong())
                            upBytes += n
                            upPackets++
                            if (splitter != null && plainBuf != null && encBuf != null) {
                                ctx.cltDec.updateInto(buf, 0, n, plainBuf, 0)
                                ctx.tgEnc.updateInto(plainBuf, 0, n, encBuf, 0)
                                val parts = splitter.split(encBuf, 0, plainBuf, 0, n)
                                if (parts.isEmpty()) continue
                                if (parts.size > 1) {
                                    ws.sendBatch(parts)
                                } else {
                                    ws.send(parts[0])
                                }
                            } else {
                                ctx.cltDec.updateInPlace(buf, 0, n)
                                ctx.tgEnc.updateInPlace(buf, 0, n)
                                ws.send(buf, 0, n)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        recordCloseReason("client: ${e.javaClass.simpleName}")
                        ProxyLogger.d("[$label] tcp->ws ended: ${e.message}")
                    } finally {
                        ws.closeQuietly()
                    }
                }

                val wsToTcp = launch {
                    try {
                        while (true) {
                            val data = ws.recv()
                            if (data == null) {
                                val code = ws.lastCloseCode
                                val reason = if (code != null) "upstream: ws_close($code)" else "upstream: ws_close"
                                recordCloseReason(reason)
                                break
                            }
                            val n = data.size.toLong()
                            ProxyStats.bytesDown.addAndGet(n)
                            downBytes += n
                            downPackets++
                            ctx.tgDec.updateInPlace(data)
                            ctx.cltEnc.updateInPlace(data)
                            stream.write(data)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: EOFException) {
                        recordCloseReason("upstream: tcp_reset")
                    } catch (e: Exception) {
                        recordCloseReason("upstream: ${e.javaClass.simpleName}")
                        ProxyLogger.d("[$label] ws->tcp ended: ${e.message}")
                    } finally {
                        stream.close()
                    }
                }

                tcpToWs.join()
                wsToTcp.join()
                heartbeatJob.cancel()
            }
        } finally {
            cancelHandle?.dispose()
            val elapsedSec = (ProxyClock.monotonicMs() - startTime) / 1000.0
            ProxyLogger.i(
                "[$label] $dcTag WS session closed (${closeReason.get()}): " +
                    "^${humanBytes(upBytes)} ($upPackets pkts) " +
                    "v${humanBytes(downBytes)} ($downPackets pkts) in ${"%.1f".format(elapsedSec)}s"
            )
            ws.closeQuietly()
            stream.close()
        }
    }

    private suspend fun bridgeTcpReencrypt(
        stream: ClientStream,
        remote: Socket,
        label: String,
        ctx: CryptoCtx,
        relayDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) = withContext(relayDispatcher) {
        val remoteIn = remote.getInputStream()
        val remoteOut = remote.getOutputStream()
        try {
            coroutineScope {
                val up = launch {
                    val buf = ByteArray(65536)
                    try {
                        while (true) {
                            val n = stream.read(buf)
                            if (n <= 0) break
                            ProxyStats.bytesUp.addAndGet(n.toLong())
                            ctx.cltDec.updateInPlace(buf, 0, n)
                            ctx.tgEnc.updateInPlace(buf, 0, n)
                            remoteOut.write(buf, 0, n)
                            remoteOut.flush()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ProxyLogger.d("[$label] tcp forward up ended: ${e.message}")
                    } finally {
                        try { remote.close() } catch (_: Exception) {}
                    }
                }
                val down = launch {
                    val buf = ByteArray(65536)
                    try {
                        while (true) {
                            val n = remoteIn.read(buf)
                            if (n <= 0) break
                            ProxyStats.bytesDown.addAndGet(n.toLong())
                            ctx.tgDec.updateInPlace(buf, 0, n)
                            ctx.cltEnc.updateInPlace(buf, 0, n)
                            stream.write(buf, 0, n)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ProxyLogger.d("[$label] tcp forward down ended: ${e.message}")
                    } finally {
                        stream.close()
                    }
                }
                up.join()
                down.join()
            }
        } finally {
            try { remote.close() } catch (_: Exception) {}
            stream.close()
        }
    }
}
