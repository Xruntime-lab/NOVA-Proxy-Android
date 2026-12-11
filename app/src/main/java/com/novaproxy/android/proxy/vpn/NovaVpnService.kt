package com.novaproxy.android.proxy.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.novaproxy.android.MainActivity
import com.novaproxy.android.R
import com.novaproxy.android.proxy.DnsResolver
import com.novaproxy.android.proxy.ProxyLogger
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * System-wide VPN service: terminates device TCP in the TUN interface and
 * forwards it through VLESS-over-WebSocket, with DNS answered by DoH.
 *
 * [TunEngine] runs the packets; this service owns the VpnService lifecycle
 * (establish the interface, foreground notification, protect sockets).
 *
 * The service is started/stopped by [com.novaproxy.android.proxy.ProxyController].
 * It reports live stats and errors back through [Companion.Listener]; the
 * listener is set by the controller when the VPN is started and cleared on
 * destroy, so no stale callback can outlive the UI.
 */
class NovaVpnService : VpnService() {

    interface Listener {
        fun onVpnStarted()
        fun onVpnStopped()
        fun onVpnError(message: String)
        fun onVpnStats(stats: VpnStatsSnapshot)
    }

    companion object {
        const val ACTION_START_VPN = "com.novaproxy.android.action.START_VPN"
        const val ACTION_STOP_VPN = "com.novaproxy.android.action.STOP_VPN"
        // VpnConfig fields are passed as plain extras (VpnConfig is not Parcelable).
        const val EXTRA_HOST = "vpn_host"
        const val EXTRA_PORT = "vpn_port"
        const val EXTRA_PATH = "vpn_path"
        const val EXTRA_UUID = "vpn_uuid"
        const val EXTRA_DOH = "vpn_doh"
        const val EXTRA_IP_PREF = "vpn_ip_pref"

        private const val NOTIFICATION_ID = 2001
        private const val CHANNEL_ID = "nova_vpn_channel"

        private const val IFACE_ADDRESS = "10.0.0.2"
        private const val IFACE_PREFIX = 32
        private const val DNS_ADDRESS = "10.0.0.1"
        private const val MTU = 1500

        @Volatile
        var listener: Listener? = null

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private var tunFd: ParcelFileDescriptor? = null
    private var engine: TunEngine? = null
    private val running = AtomicBoolean(false)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_VPN -> {
                stopVpn()
                return START_NOT_STICKY
            }
            ACTION_START_VPN -> {
                val config = readConfig(intent)
                if (config == null) {
                    ProxyLogger.e("NovaVpnService started without a valid VpnConfig")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startVpn(config)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun readConfig(intent: Intent): VpnConfig? {
        val host = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
        val uuid = intent.getStringExtra(EXTRA_UUID)?.trim().orEmpty()
        if (host.isEmpty() || uuid.isEmpty()) return null
        return VpnConfig(
            host = host,
            port = intent.getIntExtra(EXTRA_PORT, VlessClient.DEFAULT_PORT).coerceIn(1, 65535),
            path = intent.getStringExtra(EXTRA_PATH)?.trim().orEmpty().ifEmpty { VlessClient.DEFAULT_PATH },
            uuid = uuid,
            dohProvider = intent.getStringExtra(EXTRA_DOH)?.trim().orEmpty()
                .ifEmpty { DnsResolver.DOH_SYSTEM },
            ipPreference = intent.getStringExtra(EXTRA_IP_PREF)?.trim().orEmpty()
                .ifEmpty { DnsResolver.IP_PREF_AUTO },
        )
    }

    private fun startVpn(config: VpnConfig) {
        if (!running.compareAndSet(false, true)) return
        try {
            startForegroundWithNotification(config)
            // The DNS resolver's OkHttp DoH client creates its sockets internally;
            // protect them so their traffic is not captured by our own TUN device.
            DnsResolver.socketProtector = { socket -> protect(socket) }

            val builder = Builder()
                .setSession("Nova Proxy VPN")
                .addAddress(IFACE_ADDRESS, IFACE_PREFIX)
                .addDnsServer(DNS_ADDRESS)
                .addRoute("0.0.0.0", 0)
                .setMtu(MTU)
                .setBlocking(false)
            val fd = builder.establish()
            if (fd == null) {
                throw IllegalStateException("VpnService.Builder.establish() returned null")
            }
            tunFd = fd
            val tunIn = FileInputStream(fd.fileDescriptor)
            val tunOut = FileOutputStream(fd.fileDescriptor)
            val protectSocket: (Socket) -> Boolean = { socket -> protect(socket) }
            val engine = TunEngine(
                tunIn = tunIn,
                tunOut = tunOut,
                config = config,
                protect = protectSocket,
                onStats = { stats -> listener?.onVpnStats(stats) },
            )
            this.engine = engine
            engine.start()
            isRunning = true
            listener?.onVpnStarted()
            ProxyLogger.d("NovaVpnService started (VLESS ${config.host}:${config.port}${config.path})")
        } catch (t: Throwable) {
            ProxyLogger.e("Failed to start VPN", t)
            listener?.onVpnError(t.message ?: "Failed to start VPN")
            stopVpn()
        }
    }

    private fun stopVpn() {
        if (!running.compareAndSet(true, false)) return
        isRunning = false
        runCatching { engine?.stop() }
        engine = null
        runCatching { tunFd?.close() }
        tunFd = null
        DnsResolver.socketProtector = null
        listener?.onVpnStopped()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
        ProxyLogger.d("NovaVpnService stopped")
    }

    override fun onRevoke() {
        // The system revoked VPN permission (another VPN app took over, or the
        // user turned it off in Settings). Stop cleanly and report it.
        ProxyLogger.d("NovaVpnService revoked by the system")
        listener?.onVpnError("VPN permission revoked")
        stopVpn()
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }

    private fun startForegroundWithNotification(config: VpnConfig) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager != null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.vpn_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.vpn_channel_desc)
            }
            manager.createNotificationChannel(channel)
        }
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(
                getString(R.string.vpn_notification_text, config.host, config.port),
            )
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
        // API 34+ requires the foreground service type; older versions use
        // the two-argument startForeground (same pattern as ProxyForegroundService).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
