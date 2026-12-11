package com.novaproxy.android.service

import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.novaproxy.android.MainActivity
import com.novaproxy.android.data.AppSettings
import com.novaproxy.android.proxy.ActiveRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class ProxyTileService : TileService() {

    private var scope: CoroutineScope? = null
    private var stateJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        ProxyController.init(applicationContext)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        stateJob = scope?.launch {
            combine(
                ProxyController.isRunning,
                ProxyController.isTransitioning,
                ProxyController.currentConfig,
                ProxyController.activeEngine,
                ProxyController.statsSnapshot.map { it.activeRoute }.distinctUntilChanged(),
            ) { running, transitioning, _, _, route ->
                Triple(running, transitioning, route)
            }.collect { (running, transitioning, route) ->
                updateTile(running = running, transitioning = transitioning, activeRoute = route)
            }
        }
    }

    override fun onStopListening() {
        stateJob?.cancel()
        stateJob = null
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        ProxyController.init(applicationContext)
        if (ProxyController.isTransitioning.value) return
        if (ProxyController.isRunning.value) {
            if (ProxyController.activeEngine.value == "vpn") {
                ProxyController.stopVpnAsync()
            } else {
                ProxyForegroundService.stop(applicationContext)
            }
            updateTile(running = false, transitioning = true)
        } else if (ProxyController.settings.value.mode == AppSettings.MODE_VPN) {
            // The tile cannot run the VPN consent flow: if consent was already
            // granted, start the VPN directly; otherwise open the app so the
            // user can grant it there.
            if (VpnService.prepare(this) == null) {
                CoroutineScope(Dispatchers.Main.immediate).launch {
                    ProxyController.startVpn()
                }
                updateTile(running = true, transitioning = true)
            } else {
                val openApp = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                startActivityAndCollapse(openApp)
            }
        } else {
            ProxyForegroundService.start(applicationContext)
            updateTile(running = true, transitioning = true)
        }
    }

    private fun updateTile(
        running: Boolean,
        transitioning: Boolean,
        activeRoute: ActiveRoute = ProxyController.statsSnapshot.value.activeRoute,
    ) {
        val tile = qsTile ?: return
        tile.state = when {
            transitioning -> Tile.STATE_UNAVAILABLE
            running -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        val cfg = ProxyController.settings.value
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val isRu = cfg.language == "ru"
            tile.subtitle = when {
                transitioning -> if (isRu) "Подождите…" else "Starting…"
                running && cfg.mode == AppSettings.MODE_VPN -> "VPN :${cfg.vpnPort}"
                running -> when {
                    cfg.disableSecure && cfg.cfproxyEnabled -> ":${cfg.port} · HTTP :80"
                    activeRoute == ActiveRoute.CF_HTTP80_AUTO ->
                        if (isRu) ":${cfg.port} · Авто :80" else ":${cfg.port} · Auto :80"
                    else -> ":${cfg.port}"
                }
                else -> null
            }
        }
        tile.updateTile()
    }
}
