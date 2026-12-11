package com.novaproxy.android.service

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Immutable
import com.novaproxy.android.data.AppSettings
import com.novaproxy.android.data.SettingsRepository
import com.novaproxy.android.proxy.ProxyClock
import com.novaproxy.android.proxy.ProxyConfig
import com.novaproxy.android.proxy.ProxyLogger
import com.novaproxy.android.proxy.ProxyStats
import com.novaproxy.android.proxy.StatsSnapshot
import com.novaproxy.android.proxy.NovaProxyServer
import com.novaproxy.android.proxy.vpn.NovaVpnService
import com.novaproxy.android.proxy.vpn.VpnConfig
import com.novaproxy.android.proxy.vpn.VpnStatsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Immutable
data class ThroughputTelemetry(
    val downBps: Long = 0L,
    val upBps: Long = 0L,
    val downHistory: List<Float> = EmptyWaveHistory,
    val upHistory: List<Float> = EmptyWaveHistory,
) {
    companion object {
        const val HISTORY_POINTS = 28
        val EmptyWaveHistory: List<Float> = List(HISTORY_POINTS) { 0f }
    }
}

object ProxyController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val opMutex = Mutex()
    private val server = NovaProxyServer()

    @Volatile
    private lateinit var repository: SettingsRepository

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isTransitioning = MutableStateFlow(false)
    val isTransitioning: StateFlow<Boolean> = _isTransitioning.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _statsSnapshot = MutableStateFlow(StatsSnapshot())
    val statsSnapshot: StateFlow<StatsSnapshot> = _statsSnapshot.asStateFlow()

    private val _telemetry = MutableStateFlow(ThroughputTelemetry())
    val telemetry: StateFlow<ThroughputTelemetry> = _telemetry.asStateFlow()

    private val _uptimeSeconds = MutableStateFlow(0L)
    val uptimeSeconds: StateFlow<Long> = _uptimeSeconds.asStateFlow()

    private val _currentConfig = MutableStateFlow<ProxyConfig?>(null)
    val currentConfig: StateFlow<ProxyConfig?> = _currentConfig.asStateFlow()

    /**
     * Which engine is currently running: "proxy" (local MTProto proxy),
     * "vpn" (system-wide VPN through VLESS), or null when stopped.
     */
    private val _activeEngine = MutableStateFlow<String?>(null)
    val activeEngine: StateFlow<String?> = _activeEngine.asStateFlow()

    /** Live stats reported by the VPN service (bytes, connections). */
    private val _vpnStats = MutableStateFlow(VpnStatsSnapshot())
    val vpnStats: StateFlow<VpnStatsSnapshot> = _vpnStats.asStateFlow()

    /**
     * Set when the user switched to VPN mode while an engine was running:
     * the new mode needs the system VPN consent, which only an Activity can
     * request. MainActivity observes this and runs the consent flow, then
     * calls [startVpn].
     */
    private val _vpnStartRequested = MutableStateFlow(false)
    val vpnStartRequested: StateFlow<Boolean> = _vpnStartRequested.asStateFlow()

    private var tickerJob: Job? = null
    private var startedAtMs: Long = 0L
    private var appContext: Context? = null
    private var vpnGeneration = 0

    @Volatile
    private var lastNetworkChangeMs: Long = 0L

    private val persistDomainsCallback: (List<String>) -> Unit = { domains ->
        scope.launch {
            runCatching {
                if (::repository.isInitialized) {
                    repository.saveCachedCfDomains(domains)
                }
            }
        }
    }

    init {
        ProxyStats.onActiveRouteChanged = {
            if (_isRunning.value) {
                _statsSnapshot.value = ProxyStats.snapshot()
            }
        }
    }

    fun init(context: Context) {
        if (::repository.isInitialized) return
        appContext = context.applicationContext
        repository = SettingsRepository(context.applicationContext)
        scope.launch {
            val initial = repository.ensureInitialized()
            _settings.value = initial
            ProxyLogger.setVerbose(initial.verboseLogging)
            repository.settingsFlow.collect { latest ->
                _settings.value = latest
                ProxyLogger.setVerbose(latest.verboseLogging)
            }
        }
    }

    suspend fun startProxy(): Result<Unit> = opMutex.withLock {
        if (_isRunning.value) return Result.success(Unit)
        _isTransitioning.value = true
        _lastError.value = null
        try {
            val current = repository.ensureInitialized()
            _settings.value = current
            val cfg = current.toProxyConfig()
            withContext(Dispatchers.IO) {
                server.start(cfg, persistDomainsCallback)
            }
            repository.setWasRunning(true)
            _settings.value = current.copy(wasRunning = true)
            _currentConfig.value = cfg
            _isRunning.value = true
            _activeEngine.value = "proxy"
            startedAtMs = ProxyClock.monotonicMs()
            startTicker()
            Result.success(Unit)
        } catch (exc: Exception) {
            val msg = exc.message ?: exc.javaClass.simpleName
            _lastError.value = msg
            ProxyLogger.e("Failed to start proxy", exc)
            _isRunning.value = false
            _currentConfig.value = null
            Result.failure(exc)
        } finally {
            _isTransitioning.value = false
        }
    }

    suspend fun stopProxy() = opMutex.withLock {
        stopActiveInternal(persistStopped = true)
    }

    /** Stops whichever engine is running (proxy or VPN). */
    private suspend fun stopActiveInternal(persistStopped: Boolean) {
        if (_activeEngine.value == "vpn") {
            stopVpnInternal(persistStopped)
        } else {
            stopInternal(persistStopped)
        }
    }

    fun stopAsync() {
        scope.launch { stopProxy() }
    }

    /**
     * Starts VPN mode. The caller must already have the system VPN consent
     * (see MainActivity.startVpnWithPermissionIfNeeded); starting the service
     * without it fails and reports through [_lastError].
     */
    suspend fun startVpn(): Result<Unit> = opMutex.withLock {
        if (_isRunning.value || _isTransitioning.value) return Result.success(Unit)
        _isTransitioning.value = true
        _lastError.value = null
        try {
            val ctx = appContext
                ?: return Result.failure(IllegalStateException("ProxyController not initialized"))
            val current = repository.ensureInitialized()
            _settings.value = current
            val cfg: VpnConfig = current.toVpnConfig()
            if (cfg.uuid.isBlank()) {
                throw IllegalStateException("VLESS UUID is empty")
            }
            vpnGeneration++
            val generation = vpnGeneration
            NovaVpnService.listener = object : NovaVpnService.Listener {
                override fun onVpnStarted() = handleVpnStarted(generation)
                override fun onVpnStopped() = handleVpnStopped(generation)
                override fun onVpnError(message: String) = handleVpnError(generation, message)
                override fun onVpnStats(stats: VpnStatsSnapshot) {
                    _vpnStats.value = stats
                }
            }
            val intent = Intent(ctx, NovaVpnService::class.java).apply {
                action = NovaVpnService.ACTION_START_VPN
                putExtra(NovaVpnService.EXTRA_HOST, cfg.host)
                putExtra(NovaVpnService.EXTRA_PORT, cfg.port)
                putExtra(NovaVpnService.EXTRA_PATH, cfg.path)
                putExtra(NovaVpnService.EXTRA_UUID, cfg.uuid)
                putExtra(NovaVpnService.EXTRA_DOH, cfg.dohProvider)
                putExtra(NovaVpnService.EXTRA_IP_PREF, cfg.ipPreference)
            }
            ctx.startForegroundService(intent)
            // The service reports back via onVpnStarted/onVpnError; the
            // transitioning flag is cleared there, not here.
            Result.success(Unit)
        } catch (exc: Exception) {
            val msg = exc.message ?: exc.javaClass.simpleName
            _lastError.value = msg
            ProxyLogger.e("Failed to start VPN", exc)
            _isTransitioning.value = false
            _isRunning.value = false
            _activeEngine.value = null
            Result.failure(exc)
        }
    }

    suspend fun stopVpn() = opMutex.withLock {
        stopVpnInternal(persistStopped = true)
    }

    fun stopVpnAsync() {
        scope.launch { stopVpn() }
    }

    /** Restarts the VPN with the current settings (used after a VPN settings change). */
    suspend fun restartVpn(): Result<Unit> = opMutex.withLock {
        stopVpnInternal(persistStopped = false)
        _isTransitioning.value = true
        _lastError.value = null
        try {
            val ctx = appContext
                ?: return Result.failure(IllegalStateException("ProxyController not initialized"))
            val current = repository.ensureInitialized()
            _settings.value = current
            val cfg: VpnConfig = current.toVpnConfig()
            if (cfg.uuid.isBlank()) {
                throw IllegalStateException("VLESS UUID is empty")
            }
            vpnGeneration++
            val generation = vpnGeneration
            NovaVpnService.listener = object : NovaVpnService.Listener {
                override fun onVpnStarted() = handleVpnStarted(generation)
                override fun onVpnStopped() = handleVpnStopped(generation)
                override fun onVpnError(message: String) = handleVpnError(generation, message)
                override fun onVpnStats(stats: VpnStatsSnapshot) {
                    _vpnStats.value = stats
                }
            }
            val intent = Intent(ctx, NovaVpnService::class.java).apply {
                action = NovaVpnService.ACTION_START_VPN
                putExtra(NovaVpnService.EXTRA_HOST, cfg.host)
                putExtra(NovaVpnService.EXTRA_PORT, cfg.port)
                putExtra(NovaVpnService.EXTRA_PATH, cfg.path)
                putExtra(NovaVpnService.EXTRA_UUID, cfg.uuid)
                putExtra(NovaVpnService.EXTRA_DOH, cfg.dohProvider)
                putExtra(NovaVpnService.EXTRA_IP_PREF, cfg.ipPreference)
            }
            ctx.startForegroundService(intent)
            Result.success(Unit)
        } catch (exc: Exception) {
            val msg = exc.message ?: exc.javaClass.simpleName
            _lastError.value = msg
            ProxyLogger.e("Failed to restart VPN", exc)
            _isTransitioning.value = false
            _isRunning.value = false
            _activeEngine.value = null
            Result.failure(exc)
        }
    }

    /**
     * Switches the mode. If an engine is running it is stopped first; when
     * switching to VPN while it was running, [_vpnStartRequested] is set so
     * MainActivity can run the system VPN consent flow and then start it.
     */
    fun setModeAsync(mode: String) {
        scope.launch {
            val target = if (mode == AppSettings.MODE_VPN) AppSettings.MODE_VPN else AppSettings.MODE_PROXY
            val wasRunning = _isRunning.value
            if (wasRunning) {
                stopProxy()
            }
            updateSettings(restartIfRunning = false) { it.copy(mode = target) }
            if (wasRunning && target == AppSettings.MODE_VPN) {
                _vpnStartRequested.value = true
            }
        }
    }

    fun acknowledgeVpnStartRequest() {
        _vpnStartRequested.value = false
    }

    private fun handleVpnStarted(generation: Int) {
        scope.launch {
            if (generation != vpnGeneration) {
                // Stale start (the user stopped it before the service came up):
                // kill the orphan service instead of tracking it.
                val ctx = appContext
                if (ctx != null) {
                    val intent = Intent(ctx, NovaVpnService::class.java).apply {
                        action = NovaVpnService.ACTION_STOP_VPN
                    }
                    runCatching { ctx.startService(intent) }
                }
                return@launch
            }
            _isTransitioning.value = false
            _isRunning.value = true
            _activeEngine.value = "vpn"
            startedAtMs = ProxyClock.monotonicMs()
            if (::repository.isInitialized) {
                runCatching { repository.setWasRunning(true) }
                _settings.value = _settings.value.copy(wasRunning = true)
            }
            startTicker()
            ProxyLogger.d("VPN started")
        }
    }

    private fun handleVpnStopped(generation: Int) {
        scope.launch {
            if (generation != vpnGeneration) return@launch
            // Only clean up if the proxy engine has not taken over since.
            if (_activeEngine.value == "proxy") return@launch
            tickerJob?.cancel()
            tickerJob = null
            if (::repository.isInitialized) {
                runCatching { repository.setWasRunning(false) }
                _settings.value = _settings.value.copy(wasRunning = false)
            }
            _isRunning.value = false
            _activeEngine.value = null
            _isTransitioning.value = false
            _uptimeSeconds.value = 0L
            _statsSnapshot.value = StatsSnapshot()
            _telemetry.value = ThroughputTelemetry()
            _vpnStats.value = VpnStatsSnapshot()
            ProxyLogger.d("VPN stopped")
        }
    }

    private fun handleVpnError(generation: Int, message: String) {
        scope.launch {
            if (generation != vpnGeneration) return@launch
            if (_activeEngine.value == "proxy") return@launch
            _lastError.value = message
            _isTransitioning.value = false
            ProxyLogger.e("VPN error: $message")
        }
    }

    private suspend fun stopVpnInternal(persistStopped: Boolean) {
        vpnGeneration++
        tickerJob?.cancel()
        tickerJob = null
        val ctx = appContext
        if (ctx != null) {
            val intent = Intent(ctx, NovaVpnService::class.java).apply {
                action = NovaVpnService.ACTION_STOP_VPN
            }
            runCatching { ctx.startService(intent) }
        }
        NovaVpnService.listener = null
        if (persistStopped && ::repository.isInitialized) {
            runCatching { repository.setWasRunning(false) }
            _settings.value = _settings.value.copy(wasRunning = false)
        }
        _isRunning.value = false
        _activeEngine.value = null
        _isTransitioning.value = false
        _uptimeSeconds.value = 0L
        _statsSnapshot.value = StatsSnapshot()
        _telemetry.value = ThroughputTelemetry()
        _vpnStats.value = VpnStatsSnapshot()
    }

    suspend fun restartProxy(): Result<Unit> = opMutex.withLock {
        _isTransitioning.value = true
        _lastError.value = null
        try {
            stopInternal(persistStopped = false)
            val current = repository.ensureInitialized()
            _settings.value = current
            val cfg = current.toProxyConfig()
            withContext(Dispatchers.IO) {
                server.start(cfg, persistDomainsCallback)
            }
            repository.setWasRunning(true)
            _settings.value = current.copy(wasRunning = true)
            _currentConfig.value = cfg
            _isRunning.value = true
            startedAtMs = ProxyClock.monotonicMs()
            startTicker()
            Result.success(Unit)
        } catch (exc: Exception) {
            val msg = exc.message ?: exc.javaClass.simpleName
            _lastError.value = msg
            ProxyLogger.e("Failed to restart proxy", exc)
            _isRunning.value = false
            _currentConfig.value = null
            Result.failure(exc)
        } finally {
            _isTransitioning.value = false
        }
    }

    fun onNetworkChanged() {
        if (!_isRunning.value) return
        if (_activeEngine.value == "vpn") return // the VPN engine re-resolves per connection
        val now = ProxyClock.monotonicMs()
        if (lastNetworkChangeMs > 0L && now - lastNetworkChangeMs < 1500L) return
        lastNetworkChangeMs = now
        scope.launch(Dispatchers.IO) {
            runCatching {
                server.onNetworkChanged()
            }
        }
    }

    fun onNetworkLost() {
        if (!_isRunning.value) return
        if (_activeEngine.value == "vpn") return
        scope.launch(Dispatchers.IO) {
            runCatching {
                server.onNetworkLost()
            }
        }
    }

    fun setNetworkMetered(metered: Boolean) {
        server.setNetworkMetered(metered)
    }

    fun applyDiagnosticWinner(domain: String?, latencyMs: Long?, tlsBlocked: Boolean = false) {
        if (domain.isNullOrBlank() && !tlsBlocked) return
        server.applyDiagnosticWinner(domain, latencyMs, tlsBlocked = tlsBlocked)
    }

    suspend fun updateSettings(
        restartIfRunning: Boolean = true,
        transform: (AppSettings) -> AppSettings,
    ) {
        val previous = _settings.value
        val updated = repository.update(transform)
        _settings.value = updated
        ProxyLogger.setVerbose(updated.verboseLogging)
        if (restartIfRunning && _isRunning.value) {
            applyLiveOrRestart(previous, updated)
        }
    }

    /**
     * Saves settings and applies them if the proxy is running.
     * Returns true if a full restart was performed, false if hot-reloaded or proxy was stopped.
     */
    suspend fun saveSettings(settings: AppSettings, restartIfRunning: Boolean = true): Boolean {
        val previous = _settings.value
        val toSave = settings.copy(wasRunning = _isRunning.value)
        repository.save(toSave)
        _settings.value = toSave
        ProxyLogger.setVerbose(toSave.verboseLogging)
        if (restartIfRunning && _isRunning.value) {
            return applyLiveOrRestart(previous, toSave)
        }
        return false
    }

    private suspend fun applyLiveOrRestart(previous: AppSettings, updated: AppSettings): Boolean {
        if (_activeEngine.value == "vpn") {
            // Never run the proxy restart logic while the VPN is the active engine.
            if (!updated.hasSameVpnConfigAs(previous)) {
                restartVpn()
                return true
            }
            return false
        }
        if (updated.hasSameBindConfigAs(previous)) {
            opMutex.withLock {
                if (!_isRunning.value) return false
                val cfg = updated.toProxyConfig()
                withContext(Dispatchers.IO) {
                    server.updateConfig(cfg, persistDomainsCallback)
                }
                _currentConfig.value = cfg
                _statsSnapshot.value = ProxyStats.snapshot()
            }
            return false
        }
        restartProxy()
        return true
    }

    fun setDisableSecureAsync(enabled: Boolean) {
        scope.launch {
            updateSettings(restartIfRunning = true) { it.copy(disableSecure = enabled) }
        }
    }

    fun setAutoPort80FallbackAsync(enabled: Boolean) {
        scope.launch {
            updateSettings(restartIfRunning = true) { it.copy(autoPort80Fallback = enabled) }
        }
    }

    fun setCfProxyEnabledAsync(enabled: Boolean) {
        scope.launch {
            updateSettings(restartIfRunning = true) { it.copy(cfproxyEnabled = enabled) }
        }
    }

    fun setH2MediaEnabledAsync(enabled: Boolean) {
        scope.launch {
            updateSettings(restartIfRunning = true) { it.copy(cfproxyH2Media = enabled) }
        }
    }

    fun setSimpleModeAsync(simple: Boolean) {
        scope.launch {
            updateSettings(restartIfRunning = false) { it.copy(simpleMode = simple) }
        }
    }

    fun setThemeModeAsync(mode: String) {
        scope.launch {
            updateSettings(restartIfRunning = false) { it.copy(themeMode = mode) }
        }
    }

    fun setDynamicColorsAsync(enabled: Boolean) {
        scope.launch {
            updateSettings(restartIfRunning = false) { it.copy(dynamicColors = enabled) }
        }
    }

    fun setLanguageAsync(lang: String) {
        scope.launch {
            updateSettings(restartIfRunning = false) { it.copy(language = lang) }
        }
    }

    fun setAutoStartAsync(enabled: Boolean) {
        scope.launch {
            updateSettings(restartIfRunning = false) { it.copy(autoStartOnBoot = enabled) }
        }
    }

    fun setKeepWakeLockAsync(enabled: Boolean) {
        scope.launch {
            updateSettings(restartIfRunning = false) { it.copy(keepWakeLock = enabled) }
        }
    }

    fun setCheckUpdatesOnStartupAsync(enabled: Boolean) {
        scope.launch {
            updateSettings(restartIfRunning = false) { it.copy(checkUpdatesOnStartup = enabled) }
        }
    }

    fun cycleThemeAsync() {
        val order = listOf("auto", "dark", "light")
        scope.launch {
            updateSettings(restartIfRunning = false) { cur ->
                val idx = order.indexOf(cur.themeMode)
                val next = order[(idx + 1) % order.size]
                cur.copy(themeMode = next)
            }
        }
    }

    fun toggleLanguageAsync() {
        scope.launch {
            updateSettings(restartIfRunning = false) { cur ->
                cur.copy(language = if (cur.language == "ru") "en" else "ru")
            }
        }
    }

    fun postponeUpdateAsync(version: String, untilMs: Long) {
        scope.launch {
            updateSettings(restartIfRunning = false) { cur ->
                cur.copy(
                    postponedUpdateVersion = version,
                    postponedUpdateUntilMs = untilMs,
                )
            }
        }
    }

    fun clearError() {
        _lastError.value = null
    }

    private suspend fun stopInternal(persistStopped: Boolean) {
        tickerJob?.cancel()
        tickerJob = null
        withContext(Dispatchers.IO) {
            server.stop()
        }
        if (persistStopped && ::repository.isInitialized) {
            runCatching { repository.setWasRunning(false) }
            _settings.value = _settings.value.copy(wasRunning = false)
        }
        _isRunning.value = false
        if (_activeEngine.value == "proxy") _activeEngine.value = null
        _currentConfig.value = null
        _uptimeSeconds.value = 0L
        _statsSnapshot.value = ProxyStats.snapshot()
        _telemetry.value = ThroughputTelemetry()
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            val snapshotForEngine: () -> StatsSnapshot = {
                if (_activeEngine.value == "vpn") _vpnStats.value.toStatsSnapshot()
                else ProxyStats.snapshot()
            }
            val initialSnap = snapshotForEngine()
            var prevDown = initialSnap.bytesDown
            var prevUp = initialSnap.bytesUp
            var prevTimeMs = ProxyClock.monotonicMs()
            val downBuf = ArrayDeque<Float>(ThroughputTelemetry.HISTORY_POINTS).apply {
                repeat(ThroughputTelemetry.HISTORY_POINTS) { addLast(0f) }
            }
            val upBuf = ArrayDeque<Float>(ThroughputTelemetry.HISTORY_POINTS).apply {
                repeat(ThroughputTelemetry.HISTORY_POINTS) { addLast(0f) }
            }

            while (isActive && _isRunning.value) {
                val hasSubscribers = _statsSnapshot.subscriptionCount.value > 0 ||
                    _telemetry.subscriptionCount.value > 0 ||
                    _uptimeSeconds.subscriptionCount.value > 0

                if (!hasSubscribers) {
                    // Sleep with zero CPU wakeups while the UI is in the background.
                    combine(
                        _statsSnapshot.subscriptionCount,
                        _telemetry.subscriptionCount,
                        _uptimeSeconds.subscriptionCount,
                    ) { a, b, c -> a + b + c > 0 }.first { it }

                    if (!isActive || !_isRunning.value) break
                    val resetSnap = snapshotForEngine()
                    prevDown = resetSnap.bytesDown
                    prevUp = resetSnap.bytesUp
                    prevTimeMs = ProxyClock.monotonicMs()
                }

                val nowMs = ProxyClock.monotonicMs()
                val snap = snapshotForEngine()
                _statsSnapshot.value = snap
                _uptimeSeconds.value = ((nowMs - startedAtMs) / 1000L).coerceAtLeast(0L)

                val dtSec = ((nowMs - prevTimeMs).coerceAtLeast(250L)) / 1000f
                val downDelta = (snap.bytesDown - prevDown).coerceAtLeast(0L)
                val upDelta = (snap.bytesUp - prevUp).coerceAtLeast(0L)
                val downRate = (downDelta / dtSec).toLong()
                val upRate = (upDelta / dtSec).toLong()

                prevDown = snap.bytesDown
                prevUp = snap.bytesUp
                prevTimeMs = nowMs

                if (downBuf.size >= ThroughputTelemetry.HISTORY_POINTS) downBuf.removeFirst()
                downBuf.addLast(downRate.toFloat())
                if (upBuf.size >= ThroughputTelemetry.HISTORY_POINTS) upBuf.removeFirst()
                upBuf.addLast(upRate.toFloat())

                _telemetry.value = ThroughputTelemetry(
                    downBps = downRate,
                    upBps = upRate,
                    downHistory = downBuf.toList(),
                    upHistory = upBuf.toList(),
                )
                delay(1000L)
            }
        }
    }
}
