package ai.kompile.chat.local.android.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import ai.kompile.chat.local.android.MainActivity
import ai.kompile.chat.local.android.harness.KompileHarnessClient
import ai.kompile.chat.local.android.harness.KourierJsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Optional user-enabled lightweight foreground service that keeps polling paired Kompile peers
 * (e.g. over Tailscale mTLS) while the app is backgrounded so Kourier alerts and blocked-agent
 * notifications arrive reliably in real time.
 */
class KourierMonitorForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var harnessClient: KompileHarnessClient? = null
    private lateinit var notificationManager: KourierNotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = KourierNotificationManager(this)
        notificationManager.ensureChannels()
        createMonitorChannel()
        startAsForeground(buildStatusNotification("Connecting to paired Kompile peers…"))
        harnessClient = KompileHarnessClient(application)

        serviceScope.launch {
            while (isActive) {
                try {
                    val client = harnessClient ?: break
                    val raw = client.callJson("kourier.snapshot", "{\"limit\":80}")
                    val snap = KourierJsonParser.parseSnapshot(raw)
                    notificationManager.processSnapshot(snap)
                    val summary = when {
                        snap.totalPeerCount == 0 -> "No paired peers yet — add a peer in Kompile"
                        snap.connectedPeerCount == 0 -> "${snap.totalPeerCount} peer(s) offline · retrying"
                        snap.blockedCount > 0 -> "${snap.connectedPeerCount}/${snap.totalPeerCount} peers online · ${snap.blockedCount} blocked"
                        snap.liveCount > 0 -> "${snap.connectedPeerCount}/${snap.totalPeerCount} peers online · ${snap.liveCount} active"
                        else -> "${snap.connectedPeerCount}/${snap.totalPeerCount} peers online · listening for alerts"
                    }
                    getSystemService(NotificationManager::class.java)
                        ?.notify(NOTIFICATION_ID, buildStatusNotification(summary))
                } catch (t: Throwable) {
                    Log.w(TAG, "Kourier background peer poll failed: ${t.message}")
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf(startId)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        runCatching { harnessClient?.close() }
        harnessClient = null
        super.onDestroy()
    }

    private fun startAsForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildStatusNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(KourierNotificationManager.EXTRA_NAV_ROUTE, "kourier")
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Kompile Kourier Peer Monitor")
            .setContentText(statusText)
            .setContentIntent(contentIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    private fun createMonitorChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_MONITOR,
            "Kourier Background Peer Monitor",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Maintains background polling for Tailscale/LAN peer alerts and reminders"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "KourierMonitorService"
        private const val CHANNEL_MONITOR = "kompile_kourier_monitor"
        private const val NOTIFICATION_ID = 40_999
        private const val POLL_INTERVAL_MS = 30_000L
        private const val ACTION_STOP = "ai.kompile.action.STOP_KOURIER_MONITOR"

        fun start(context: Context) {
            val intent = Intent(context, KourierMonitorForegroundService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, KourierMonitorForegroundService::class.java))
        }
    }
}
