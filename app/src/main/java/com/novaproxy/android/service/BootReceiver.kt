package com.novaproxy.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.novaproxy.android.data.AppSettings
import com.novaproxy.android.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        ProxyController.init(appContext)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val settings = SettingsRepository(appContext).ensureInitialized()
                val shouldStart = when (action) {
                    Intent.ACTION_BOOT_COMPLETED -> settings.autoStartOnBoot
                    Intent.ACTION_MY_PACKAGE_REPLACED -> settings.wasRunning || settings.autoStartOnBoot
                    else -> false
                }
                if (shouldStart) {
                    if (settings.mode == AppSettings.MODE_VPN) {
                        // VPN consent survives reboots, so a previously running
                        // VPN can restart here without user interaction.
                        runCatching { ProxyController.startVpn() }
                    } else {
                        runCatching { ProxyForegroundService.start(appContext) }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
