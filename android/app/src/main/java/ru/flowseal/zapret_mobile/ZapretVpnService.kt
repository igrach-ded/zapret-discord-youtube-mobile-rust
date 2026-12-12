package ru.flowseal.zapret_mobile

private const val PREF_STRATEGY = "strategy"

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * VpnService: establishes the TUN, starts the Rust SOCKS5 engine and the
 * hev TUN↔SOCKS5 bridge.
 *
 * The application is excluded from the tunnel (addDisallowedApplication),
 * so its own outbound SOCKS5 connections go directly to the engine and never
 * loop back into the tunnel.
 *
 * Order of operations:
 *   1. Rust engine (127.0.0.1:1080)
 *   2. TUN via VpnService.Builder.establish()
 *   3. hev TProxyStartService(config, fd)
 */
class ZapretVpnService : VpnService() {

    companion object {
        const val ACTION_START = "ru.flowseal.zapret_mobile.action.VPN_START"
        const val ACTION_STOP = "ru.flowseal.zapret_mobile.action.VPN_STOP"
        private const val TAG = "ZapretVpnService"
        const val NOTIF_ID = 26361
        private const val CHANNEL_ID = "zapret_vpn"
        private const val TUN_IPV4 = "198.18.0.1"
        private const val TUN_MTU = 1500
        private const val PROXY_PORT = 1080

        @Volatile
        var running: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, ZapretVpnService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ZapretVpnService::class.java).setAction(ACTION_STOP)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private var tunInterface: ParcelFileDescriptor? = null
    private val prefs by lazy { getSharedPreferences("zapret_prefs", Context.MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForegroundCompat(getString(R.string.notify_starting))
                startTunnel()
            }
            ACTION_STOP -> stopEverything()
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.i(TAG, "VPN permission revoked")
        stopEverything()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopEverything()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Start
    // ------------------------------------------------------------------

    private fun startTunnel() {
        try {
            val strategy = prefs.getInt(PREF_STRATEGY, 0)
            Log.i(TAG, "starting engine (strategy=$strategy)")
            if (Engine.start(PROXY_PORT, strategy) != 0) {
                failStart(getString(R.string.error_engine_start))
                return
            }

            val tun = buildTun()
            if (tun == null) {
                failStart(getString(R.string.error_tun, "establish() returned null"))
                return
            }
            tunInterface = tun
            Log.i(TAG, "TUN established")

            if (!HevTunnel.start(cacheDir, tun.fd)) {
                failStart(getString(R.string.error_tun, "hev failed to start"))
                return
            }
            Log.i(TAG, "hev started")

            running = true
            updateNotification(getString(R.string.notify_running))
        } catch (t: Throwable) {
            Log.e(TAG, "failed to start", t)
            failStart(getString(R.string.error_unknown))
        }
    }

    private fun buildTun(): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(TUN_MTU)
            .addAddress(TUN_IPV4, 24)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")
            .addDisallowedApplication(packageName)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        return builder.establish()
    }

    private fun failStart(message: String) {
        Log.e(TAG, "start failed: $message")
        stopEverything()
        notifyError(message)
    }

    // ------------------------------------------------------------------
    // Stop
    // ------------------------------------------------------------------

    private fun stopEverything() {
        if (running) {
            running = false
        }
        HevTunnel.stop()
        closeTun()
        Engine.stop()
        stopForegroundAndSelf()
    }

    private fun closeTun() {
        try {
            tunInterface?.close()
        } catch (e: Exception) {
            Log.w(TAG, "failed to close tun fd", e)
        }
        tunInterface = null
    }

    private fun stopForegroundAndSelf() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "failed to stop foreground", e)
        }
        stopSelf()
    }

    // ------------------------------------------------------------------
    // Notifications
    // ------------------------------------------------------------------

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.app_name),
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = getString(R.string.notify_running)
            manager.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat(text: String) {
        val notification = buildNotification(text)
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, ZapretVpnService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = android.app.PendingIntent.getService(
            this,
            10,
            stopIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openAppIntent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val openAppPendingIntent = android.app.PendingIntent.getActivity(
            this,
            20,
            openAppIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppPendingIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.button_stop),
                stopPendingIntent
            )
            .build()
    }

    private fun notifyError(message: String) {
        // Best-effort: try to show something useful to the user.
        try {
            val notification = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_vpn_notification)
                .setContentTitle(getString(R.string.error_title))
                .setContentText(message)
                .setOngoing(false)
                .setOnlyAlertOnce(true)
                .build()
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIF_ID + 1, notification)
        } catch (t: Throwable) {
            Log.e(TAG, "could not show error notification", t)
        }
        // Clear the error notification after a few seconds.
        Handler(Looper.getMainLooper()).postDelayed({
            getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIF_ID + 1)
        }, 5000)
    }

}
