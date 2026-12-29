package ai.kompile.chat.local.android.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import ai.kompile.chat.local.android.MainActivity
import ai.kompile.chat.local.android.harness.HarnessKourierInboxItemUi
import ai.kompile.chat.local.android.harness.HarnessKourierSnapshotUi
import java.util.LinkedHashSet

data class KourierNotificationCandidate(
    val id: String,
    val peer: String,
    val kind: String,
    val urgent: Boolean,
    val title: String,
    val body: String,
    val sessionId: String,
    val source: String,
    val scheduleId: String,
)

data class KourierNotificationPlanResult(
    val notifications: List<KourierNotificationCandidate>,
    val updatedSeenIds: List<String>,
    val nowSeeded: Boolean,
)

/**
 * Pure JVM-testable notification diffing and deduplication planner for mobile Kourier.
 *
 * - On the very first sync (`seeded == false`), historical non-urgent items are silently seeded
 *   so pairing a peer does not flood the user with old history; active `URGENT` / `BLOCKED_AGENT`
 *   unread items ARE surfaced immediately.
 * - On every subsequent sync, any newly observed `UNREAD` item (blocked agent, fired reminder,
 *   completed/failed schedule run, peer message, or concluded agent) emits a notification once
 *   and is added to a capped ring buffer of seen IDs (`maxSeenIds`, default 500).
 */
object KourierNotificationPlanner {

    const val DEFAULT_MAX_SEEN_IDS = 500

    fun plan(
        snapshot: HarnessKourierSnapshotUi,
        alreadySeenIds: Collection<String>,
        seeded: Boolean,
        maxSeenIds: Int = DEFAULT_MAX_SEEN_IDS,
    ): KourierNotificationPlanResult {
        val seen = LinkedHashSet<String>(alreadySeenIds)
        val toNotify = mutableListOf<KourierNotificationCandidate>()

        for (item in snapshot.inbox) {
            if (item.id.isBlank()) continue
            val isUnread = item.triageState.equals("UNREAD", ignoreCase = true)
            val isUrgent = item.priority.equals("URGENT", ignoreCase = true)
                || item.kind.equals("BLOCKED_AGENT", ignoreCase = true)
            val alreadySeen = seen.contains(item.id)

            if (!alreadySeen) {
                if (isUnread && (seeded || isUrgent)) {
                    toNotify.add(toCandidate(item, isUrgent))
                }
                seen.add(item.id)
            }
        }

        // Trim oldest entries if ring buffer exceeds cap
        val trimmed = if (seen.size > maxSeenIds) {
            seen.toList().takeLast(maxSeenIds)
        } else {
            seen.toList()
        }

        return KourierNotificationPlanResult(
            notifications = toNotify,
            updatedSeenIds = trimmed,
            nowSeeded = true,
        )
    }

    private fun toCandidate(item: HarnessKourierInboxItemUi, urgent: Boolean): KourierNotificationCandidate {
        val prefix = when (item.kind.uppercase()) {
            "BLOCKED_AGENT" -> "Needs input"
            "REMINDER_FIRED" -> "Reminder"
            "SCHEDULE_RUN" -> "Scheduled task"
            "PEER_MESSAGE" -> "Peer message"
            "CONCLUDED_AGENT" -> "Agent finished"
            else -> "Kourier"
        }
        val cleanTitle = item.title.ifBlank { "$prefix on ${item.peer.ifBlank { "peer" }}" }
        val cleanBody = item.blockedReason.ifBlank { item.body }.ifBlank { "$prefix from ${item.peer.ifBlank { "local" }}" }
        return KourierNotificationCandidate(
            id = item.id,
            peer = item.peer,
            kind = item.kind,
            urgent = urgent,
            title = if (item.peer.isNotBlank() && !cleanTitle.contains(item.peer, ignoreCase = true)) {
                "[${item.peer}] $cleanTitle"
            } else {
                cleanTitle
            },
            body = cleanBody,
            sessionId = item.sessionId,
            source = item.source.ifBlank { "kompile" },
            scheduleId = item.scheduleId,
        )
    }
}

/**
 * Native Android notification dispatcher for Kourier peer events, blocked agents, and reminders.
 */
class KourierNotificationManager(private val context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var notificationsEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        }

    var backgroundMonitorEnabled: Boolean
        get() = prefs.getBoolean(KEY_BG_MONITOR, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BG_MONITOR, value).apply()
        }

    fun ensureChannels() {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val urgent = NotificationChannel(
            CHANNEL_URGENT,
            "Kourier Urgent Alerts",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Blocked peer agents needing approval or input and urgent reminders"
            enableVibration(true)
            setShowBadge(true)
        }
        val events = NotificationChannel(
            CHANNEL_EVENTS,
            "Kourier Peer Events & Reminders",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Fired reminders, completed recurring tasks, concluded peer agents, and peer messages"
            setShowBadge(true)
        }
        nm.createNotificationChannel(urgent)
        nm.createNotificationChannel(events)
    }

    fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Diffs [snapshot] against previously seen IDs and posts native OS notifications for new items.
     * Returns the number of notifications dispatched.
     */
    @Synchronized
    fun processSnapshot(snapshot: HarnessKourierSnapshotUi): Int {
        val seenRaw = prefs.getString(KEY_SEEN_IDS, "") ?: ""
        val seenList = if (seenRaw.isBlank()) emptyList() else seenRaw.split('\n').filter { it.isNotBlank() }
        val seeded = prefs.getBoolean(KEY_SEEDED, false)

        val plan = KourierNotificationPlanner.plan(
            snapshot = snapshot,
            alreadySeenIds = seenList,
            seeded = seeded,
        )

        prefs.edit()
            .putString(KEY_SEEN_IDS, plan.updatedSeenIds.joinToString("\n"))
            .putBoolean(KEY_SEEDED, plan.nowSeeded)
            .apply()

        if (!notificationsEnabled || !hasNotificationPermission() || plan.notifications.isEmpty()) {
            return 0
        }

        ensureChannels()
        val nm = context.getSystemService(NotificationManager::class.java) ?: return 0
        var dispatched = 0
        for (candidate in plan.notifications) {
            val channelId = if (candidate.urgent) CHANNEL_URGENT else CHANNEL_EVENTS
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_NAV_ROUTE, "kourier")
                if (candidate.peer.isNotBlank()) putExtra(EXTRA_KOURIER_PEER, candidate.peer)
                if (candidate.sessionId.isNotBlank()) putExtra(EXTRA_KOURIER_SESSION_ID, candidate.sessionId)
                if (candidate.source.isNotBlank()) putExtra(EXTRA_KOURIER_SOURCE, candidate.source)
            }
            val requestCode = (candidate.id.hashCode() and 0x7fffffff)
            val pendingIntent = PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val icon = if (candidate.urgent) {
                android.R.drawable.stat_sys_warning
            } else {
                android.R.drawable.stat_notify_chat
            }
            val category = when (candidate.kind.uppercase()) {
                "BLOCKED_AGENT" -> Notification.CATEGORY_ALARM
                "PEER_MESSAGE" -> Notification.CATEGORY_MESSAGE
                "REMINDER_FIRED" -> Notification.CATEGORY_REMINDER
                else -> Notification.CATEGORY_STATUS
            }
            val notification = Notification.Builder(context, channelId)
                .setSmallIcon(icon)
                .setContentTitle(candidate.title)
                .setContentText(candidate.body)
                .setStyle(Notification.BigTextStyle().bigText(candidate.body))
                .setSubText(candidate.peer.ifBlank { "Kourier" })
                .setCategory(category)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            nm.notify(NOTIFICATION_ID_BASE + (requestCode % 100_000), notification)
            dispatched++
        }
        return dispatched
    }

    companion object {
        const val CHANNEL_URGENT = "kompile_kourier_urgent"
        const val CHANNEL_EVENTS = "kompile_kourier_events"
        const val EXTRA_NAV_ROUTE = "ai.kompile.extra.NAV_ROUTE"
        const val EXTRA_KOURIER_PEER = "ai.kompile.extra.KOURIER_PEER"
        const val EXTRA_KOURIER_SESSION_ID = "ai.kompile.extra.KOURIER_SESSION_ID"
        const val EXTRA_KOURIER_SOURCE = "ai.kompile.extra.KOURIER_SOURCE"
        private const val PREFS_NAME = "kompile_kourier_notifications"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_BG_MONITOR = "bg_monitor"
        private const val KEY_SEEDED = "seeded"
        private const val KEY_SEEN_IDS = "seen_ids"
        private const val NOTIFICATION_ID_BASE = 41_000
    }
}
