package ru.flowseal.zapret_mobile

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
import java.util.concurrent.Executors

private const val PREF_STRATEGY = "strategy"

/**
 * VpnService: establishes the TUN, starts the Rust SOCKS5 engine and the
 * hev TUN↔SOCKS5 bridge.
 *
 * The application is excluded from the tunnel (addDisallowedApplication),
 * so its own outbound SOCKS5 connections go directly to the engine and never
 * loop back into the tunnel.
 *
 * Order of operations (performed on a dedicated worker thread, not the UI
 * thread):
 *   1. Rust engine (127.0.0.1:1080)
 *   2. TUN via VpnService.Builder.establish()
 *   3. hev TProxyStartService(config, fd)
 *   4. health-check the hev thread (a config/init error kills the thread
 *      within milliseconds and would otherwise leave a dead tunnel running)
 *
 * If any step fails the service tears itself down and shows an error
 * notification instead of leaving a half-started tunnel behind.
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

        /** Upper bound for the hev health check. */
        private const val HEALTH_CHECK_WINDOW_MS = 3000L
        private const val HEALTH_CHECK_INTERVAL_MS = 150L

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
    private val mainHandler = Handler(Looper.getMainLooper())

    // Single-threaded worker for the heavy start/stop work. Serialization
    // keeps start and stop from racing each other; the daemon flag lets the
    // process exit cleanly when the app is killed.
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "zapret-vpn-worker").apply { isDaemon = true }
    }

    // Bumped on start/stop requests so an in-flight start can abort itself.
    private var generation = 0

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                // Must be called within ~5 s of receiving the start request.
                // If the system refuses the foreground promotion (e.g. a
                // SecurityException from startForeground on Android 14+),
                // tear down and report instead of letting the exception
                // escape and kill the app.
                try {
                    startForegroundCompat(getString(R.string.notify_starting))
                } catch (t: Throwable) {
                    Log.e(TAG, "foreground promotion failed", t)
                    generation++
                    executor.execute {
                        stopEverything()
                        notifyError(getString(R.string.error_foreground, t.message.orEmpty()))
                    }
                    return START_NOT_STICKY
                }
                val gen = generation + 1
                generation = gen
                executor.execute { startTunnel(gen) }
            }
            ACTION_STOP -> {
                generation++
                executor.execute { stopEverything() }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.i(TAG, "VPN permission revoked")
        generation++
        executor.execute { stopEverything() }
        super.onRevoke()
    }

    override fun onDestroy() {
        Log.i(TAG, "service destroyed")
        generation++
        try {
            stopEverything()
        } finally {
            executor.shutdown()
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Start
    // ------------------------------------------------------------------

    private fun startTunnel(gen: Int) {
        if (running) {
            // Duplicate start intent — nothing to do.
            Log.w(TAG, "start requested while already running")
            return
        }
        if (!Engine.isReady) {
            failStart(getString(R.string.error_load, Engine.loadError.orEmpty()))
            return
        }

        var tun: ParcelFileDescriptor? = null
        try {
            val strategy = prefs.getInt(PREF_STRATEGY, 0)
            Log.i(TAG, "starting engine (strategy=$strategy)")
            val engineLog = java.io.File(cacheDir, "engine.log").absolutePath
            if (Engine.start(PROXY_PORT, strategy, engineLog) != 0) {
                failStart(getString(R.string.error_engine_start))
                return
            }
            Log.i(TAG, "engine started")

            Log.i(TAG, "establishing TUN")
            tun = buildTun()
            if (gen != generation) {
                closeTun(tun)
                try { Engine.stop() } catch (t: Throwable) { Log.w(TAG, "engine stop failed", t) }
                return
            }
            if (tun == null) {
                failStart(getString(R.string.error_tun, "establish() returned null"))
                return
            }
            tunInterface = tun
            Log.i(TAG, "TUN established")

            Log.i(TAG, "spawning hev thread")
            if (!HevTunnel.start(cacheDir, tun.fd)) {
                failStart(getString(R.string.error_hev, "TProxyStartService returned false"))
                return
            }
            Log.i(TAG, "hev thread spawned")

            // The hev thread reports running the moment it is created, so
            // checking once would pass even if hev dies a millisecond later.
            // Wait the whole window and require hev to remain alive and
            // report stats; a silent death at startup is then caught.
            Log.i(TAG, "hev log: ${HevTunnel.logFilePath(cacheDir)}")
            Log.i(TAG, "engine log: ${java.io.File(cacheDir, "engine.log").absolutePath}")
            val deadline = System.currentTimeMillis() + HEALTH_CHECK_WINDOW_MS
            var lastStats: LongArray? = null
            while (System.currentTimeMillis() < deadline) {
                if (gen != generation) {
                    stopEverything()
                    return
                }
                if (!HevTunnel.isRunning()) {
                    failStart(getString(R.string.error_hev, "hev thread is not running"))
                    return
                }
                lastStats = HevTunnel.stats()
                try {
                    Thread.sleep(HEALTH_CHECK_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    stopEverything()
                    return
                }
            }
            if (gen != generation) {
                stopEverything()
                return
            }
            if (!HevTunnel.isRunning()) {
                failStart(getString(R.string.error_hev, "hev thread is not running"))
                return
            }
            Log.i(TAG, "hev alive; stats tx=${lastStats?.get(0) ?: -1}pkts/${lastStats?.get(1) ?: -1}B rx=${lastStats?.get(2) ?: -1}pkts/${lastStats?.get(3) ?: -1}B")

            running = true
            updateNotification(getString(R.string.notify_running))
            Log.i(TAG, "bypass running")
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
            // The tun's resolver is served by hev's mapdns (local), not a
            // public resolver over the tunnel. Sending 1.1.1.1 here would
            // route DNS through the tunnel as UDP via SOCKS5 UDP ASSOCIATE,
            // which the engine does not relay — DNS and with it every
            // HTTPS app (YouTube, Discord) would fail.
            .addDnsServer(HevTunnel.DNS_ADDRESS)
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
        synchronized(teardownLock) {
            running = false
            try {
                HevTunnel.stop()
            } catch (t: Throwable) {
                Log.w(TAG, "hev stop failed", t)
            }
            closeTun()
            try {
                Engine.stop()
            } catch (t: Throwable) {
                Log.w(TAG, "engine stop failed", t)
            }
            stopForegroundAndSelf()
        }
    }

    private val teardownLock = Any()

    private fun closeTun(tun: ParcelFileDescriptor? = tunInterface) {
        try {
            tun?.close()
        } catch (e: Exception) {
            Log.w(TAG, "failed to close tun fd", e)
        }
        if (tun === tunInterface) {
            tunInterface = null
        }
    }

    private fun stopForegroundAndSelf() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "failed to stop foreground", e)
        }
        try {
            stopSelf()
        } catch (e: Exception) {
            Log.w(TAG, "failed to stop service", e)
        }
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
            .setContentIntent(openAppPendingIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.button_stop),
                stopPendingIntent
            )
            .build()
    }

    private fun notifyError(message: String) {
        // Best-effort: report the failure to the user.
        mainHandler.post {
            try {
                val notification = Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_vpn_notification)
                    .setContentTitle(getString(R.string.error_title))
                    .setContentText(message)
                    .setOngoing(false)
                    .setOnlyAlertOnce(true)
                    .build()
                val manager = getSystemService(NotificationManager::class.java) ?: return@post
                manager.notify(NOTIF_ID + 1, notification)
                mainHandler.postDelayed({
                    getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID + 1)
                }, 5000)
            } catch (t: Throwable) {
                Log.e(TAG, "could not show error notification", t)
            }
        }
    }
}
