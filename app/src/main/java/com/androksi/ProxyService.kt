package com.androksi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.net.Network
import android.net.ConnectivityManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat

/**
 * Foreground service (specialUse) that keeps the proxy alive in background.
 * Shows an ongoing notification with live stats and a Stop action.
 */
class ProxyService : Service() {

    companion object {
        const val ACTION_START = "com.androksi.action.START"
        const val ACTION_STOP = "com.androksi.action.STOP"
        const val EXTRA_QUIET = "quiet"

        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "proxy_status"

        fun start(context: Context) {
            val i = Intent(context, ProxyService::class.java).setAction(ACTION_START)
            context.startForegroundServiceCompat(i)
        }

        fun stop(context: Context) {
            val i = Intent(context, ProxyService::class.java).setAction(ACTION_STOP)
            context.startService(i)
        }

        private fun Context.startForegroundServiceCompat(i: Intent) {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val notifManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java)!! }
    @Volatile private var currentNetwork: Network? = null
    private var latestStart = 0
    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (currentNetwork != network) {
                currentNetwork = network
                ProxyManager.networkChanged(true)
            }
        }
        override fun onLost(network: Network) {
            if (network == currentNetwork) {
                currentNetwork = null
                ProxyManager.networkChanged(false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        currentNetwork = connectivity.activeNetwork
        runCatching { connectivity.registerDefaultNetworkCallback(networks) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        when (intent?.action) {
            ACTION_STOP -> {
                Prefs(applicationContext).wasRunning = false
                // Stop on the background worker — closing sockets/pool must
                // never block the main thread (ANR fix).
                ProxyManager.stopAsync(applicationContext) {
                    handler.post {
                        if (latestStart == startId) {
                            stopForegroundCompat()
                            stopSelf(startId)
                        }
                    }
                }
                return START_NOT_STICKY
            }
            else -> {
                // Go foreground first (required within 5s of startForegroundService).
                startForegroundCompat(buildNotification())
                scheduleNotificationUpdates()
                // Start on the background worker — never block the main thread.
                ProxyManager.startAsync(applicationContext) { ok ->
                    if (!ok) {
                        Prefs(applicationContext).wasRunning = false
                        // Port busy or other failure — notify and exit.
                        val err = ProxyManager.state.value.lastError ?: "unknown error"
                        handler.post {
                            if (latestStart == startId) {
                                runCatching { showFatalNotification(err) }
                                stopForegroundCompat()
                                stopSelf(startId)
                            }
                        }
                    }
                }
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching { connectivity.unregisterNetworkCallback(networks) }
        // Release the proxy when the service goes away; START_STICKY will
        // bring it back if the system killed it unexpectedly.
        if (ProxyManager.isRunning()) {
            ProxyManager.stopAsync(applicationContext)
        }
        super.onDestroy()
    }

    private var lastNotifText: String? = null

    private fun scheduleNotificationUpdates() {
        handler.removeCallbacksAndMessages(null)
        val tick = object : Runnable {
            override fun run() {
                if (ProxyManager.isRunning()) {
                    // Battery: re-post only when the visible text actually changed,
                    // and at most every 20s (was 3s). Each notify() briefly wakes
                    // the CPU, so posting an identical notification is pure waste.
                    val text = notificationText(ProxyManager.state.value)
                    if (text != lastNotifText) {
                        lastNotifText = text
                        runCatching { notifManager.notify(NOTIF_ID, buildNotification()) }
                    }
                    handler.postDelayed(this, 20_000)
                }
            }
        }
        handler.postDelayed(tick, 1200)
    }

    private fun notificationText(state: ProxyManager.UiState): String =
        if (state.running) {
            val conn = if (state.activeConnections > 0) {
                " · " + getString(R.string.notif_conn, state.activeConnections)
            } else ""
            "127.0.0.1:${state.port}$conn · ${state.summary}".trim()
        } else {
            getString(R.string.notif_idle_text)
        }

    private fun buildNotification(): Notification {
        val state = ProxyManager.state.value
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ProxyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (state.running) getString(R.string.notif_running_title)
        else getString(R.string.app_name)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(notificationText(state))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_notification, getString(R.string.notif_action_stop), stopIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun showFatalNotification(message: String) {
        createChannel()
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_error_title))
            .setContentText(message)
            .setAutoCancel(true)
            .build()
        notifManager.notify(NOTIF_ID + 1, n)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_desc)
                setShowBadge(false)
            }
            notifManager.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 33) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }
}