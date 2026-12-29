package ai.kompile.chat.local.android.harness

import ai.kompile.graph.reasoning.unified.MiniJson

data class HarnessKourierPeerUi(
    val peer: String,
    val reachable: Boolean = false,
    val inboundOnly: Boolean = false,
    val address: String = "",
    val hostname: String = "",
    val error: String = "",
    val eventCount: Int = 0,
    val blockedCount: Int = 0,
    val scheduleCount: Int = 0,
    val alertCount: Int = 0,
)

data class HarnessKourierEventUi(
    val eventId: String,
    val peer: String,
    val sessionId: String = "",
    val source: String = "kompile",
    val sourceDisplayName: String = "",
    val workingDirectory: String = "",
    val projectName: String = "",
    val title: String = "",
    val status: String = "ACTIVE",
    val blockedKind: String = "NONE",
    val blockedReason: String = "",
    val summary: String = "",
    val timestampMs: Long = 0L,
    val model: String = "",
    val agent: String = "",
)

data class HarnessKourierInboxItemUi(
    val id: String,
    val peer: String,
    val kind: String = "REMINDER_FIRED",
    val priority: String = "NORMAL",
    val title: String = "",
    val body: String = "",
    val timestampMs: Long = 0L,
    val triageState: String = "UNREAD",
    val snoozeUntilMs: Long = 0L,
    val sessionId: String = "",
    val source: String = "kompile",
    val workingDirectory: String = "",
    val projectName: String = "",
    val agent: String = "",
    val blockedKind: String = "NONE",
    val blockedReason: String = "",
    val messageId: String = "",
    val scheduleId: String = "",
    val actionable: Boolean = false,
)

data class HarnessKourierScheduleUi(
    val id: String,
    val title: String,
    val kind: String = "REMINDER",
    val scheduleType: String = "INTERVAL",
    val dueAt: String = "",
    val schedule: String = "",
    val timezone: String = "UTC",
    val targetPeer: String = "local",
    val workingDirectory: String = "",
    val targetSessionId: String = "",
    val prompt: String = "",
    val actionMode: String = "NOTIFY_INBOX",
    val status: String = "ACTIVE",
    val nextFireAt: String = "",
    val lastFiredAt: String = "",
    val fireCount: Int = 0,
    val lastOutcomeSummary: String = "",
    val provider: String = "",
    val model: String = "",
    val agent: String = "",
    val thinking: String = "",
)

data class HarnessKourierRunUi(
    val runId: String,
    val scheduleId: String,
    val scheduleTitle: String = "",
    val peer: String = "",
    val firedAtMs: Long = 0L,
    val status: String = "",
    val sessionId: String = "",
    val summary: String = "",
    val error: String = "",
)

data class HarnessKourierModelUi(
    val id: String,
    val name: String,
    val peer: String = "",
    val provider: String = "kompile-peer",
    val model: String = "",
)

data class HarnessKourierSnapshotUi(
    val generatedAtMs: Long = 0L,
    val connectedPeerCount: Int = 0,
    val totalPeerCount: Int = 0,
    val liveCount: Int = 0,
    val blockedCount: Int = 0,
    val unreadCount: Int = 0,
    val peers: List<HarnessKourierPeerUi> = emptyList(),
    val events: List<HarnessKourierEventUi> = emptyList(),
    val inbox: List<HarnessKourierInboxItemUi> = emptyList(),
    val schedules: List<HarnessKourierScheduleUi> = emptyList(),
    val runs: List<HarnessKourierRunUi> = emptyList(),
)

/**
 * Pure-Kotlin Kourier JSON parser and Tailscale/manual peer address normalizer.
 */
object KourierJsonParser {

    fun normalizePeerAddress(raw: String, defaultPort: Int = 7337): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        var hostPart = trimmed
            .removePrefix("tls://")
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
        if (hostPart.isEmpty()) return ""
        if (hostPart.startsWith("[")) {
            val close = hostPart.indexOf(']')
            return if (close > 0 && close + 1 < hostPart.length && hostPart[close + 1] == ':') {
                "tls://$hostPart"
            } else {
                "tls://$hostPart:$defaultPort"
            }
        }
        val firstColon = hostPart.indexOf(':')
        val lastColon = hostPart.lastIndexOf(':')
        return when {
            lastColon > 0 && lastColon == firstColon -> "tls://$hostPart"
            firstColon != lastColon -> "tls://[$hostPart]:$defaultPort"
            else -> "tls://$hostPart:$defaultPort"
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun parseSnapshot(rawJson: String): HarnessKourierSnapshotUi {
        val obj = (MiniJson.parseObject(rawJson) as? Map<String, Any?>) ?: emptyMap()
        val peers = mapList(obj["peers"]).map { p ->
            HarnessKourierPeerUi(
                peer = str(p, "peer"),
                reachable = bool(p, "reachable"),
                inboundOnly = bool(p, "inboundOnly"),
                address = str(p, "address"),
                hostname = str(p, "hostname"),
                error = str(p, "error"),
                eventCount = int(p, "eventCount"),
                blockedCount = int(p, "blockedCount"),
                scheduleCount = int(p, "scheduleCount"),
                alertCount = int(p, "alertCount"),
            )
        }
        val events = mapList(obj["events"]).map { e ->
            HarnessKourierEventUi(
                eventId = str(e, "eventId").ifBlank { "${str(e, "peer")}:${str(e, "sessionId")}:${lng(e, "timestampMs")}" },
                peer = str(e, "peer"),
                sessionId = str(e, "sessionId"),
                source = str(e, "source", "kompile"),
                sourceDisplayName = str(e, "sourceDisplayName"),
                workingDirectory = str(e, "workingDirectory"),
                projectName = str(e, "projectName"),
                title = str(e, "title"),
                status = str(e, "status", "ACTIVE"),
                blockedKind = str(e, "blockedKind", "NONE"),
                blockedReason = str(e, "blockedReason"),
                summary = str(e, "summary"),
                timestampMs = lng(e, "timestampMs"),
                model = str(e, "model"),
                agent = str(e, "agent"),
            )
        }
        val inbox = mapList(obj["inbox"]).map { i ->
            HarnessKourierInboxItemUi(
                id = str(i, "id"),
                peer = str(i, "peer"),
                kind = str(i, "kind", "REMINDER_FIRED"),
                priority = str(i, "priority", "NORMAL"),
                title = str(i, "title"),
                body = str(i, "body"),
                timestampMs = lng(i, "timestampMs"),
                triageState = str(i, "triageState", "UNREAD"),
                snoozeUntilMs = lng(i, "snoozeUntilMs"),
                sessionId = str(i, "sessionId"),
                source = str(i, "source", "kompile"),
                workingDirectory = str(i, "workingDirectory"),
                projectName = str(i, "projectName"),
                agent = str(i, "agent"),
                blockedKind = str(i, "blockedKind", "NONE"),
                blockedReason = str(i, "blockedReason"),
                messageId = str(i, "messageId"),
                scheduleId = str(i, "scheduleId"),
                actionable = bool(i, "actionable"),
            )
        }
        val schedules = mapList(obj["schedules"]).map { s ->
            HarnessKourierScheduleUi(
                id = str(s, "id"),
                title = str(s, "title"),
                kind = str(s, "kind", "REMINDER"),
                scheduleType = str(s, "scheduleType", "INTERVAL"),
                dueAt = str(s, "dueAt"),
                schedule = str(s, "schedule"),
                timezone = str(s, "timezone", "UTC"),
                targetPeer = str(s, "targetPeer", "local"),
                workingDirectory = str(s, "workingDirectory"),
                targetSessionId = str(s, "targetSessionId"),
                prompt = str(s, "prompt"),
                actionMode = str(s, "actionMode", "NOTIFY_INBOX"),
                status = str(s, "status", "ACTIVE"),
                nextFireAt = str(s, "nextFireAt"),
                lastFiredAt = str(s, "lastFiredAt"),
                fireCount = int(s, "fireCount"),
                lastOutcomeSummary = str(s, "lastOutcomeSummary"),
                provider = str(s, "provider"),
                model = str(s, "model"),
                agent = str(s, "agent"),
                thinking = str(s, "thinking"),
            )
        }
        val runs = mapList(obj["runs"]).map { r ->
            HarnessKourierRunUi(
                runId = str(r, "runId"),
                scheduleId = str(r, "scheduleId"),
                scheduleTitle = str(r, "scheduleTitle"),
                peer = str(r, "peer"),
                firedAtMs = lng(r, "firedAtMs"),
                status = str(r, "status"),
                sessionId = str(r, "sessionId"),
                summary = str(r, "summary"),
                error = str(r, "error"),
            )
        }
        return HarnessKourierSnapshotUi(
            generatedAtMs = lng(obj, "generatedAtMs"),
            connectedPeerCount = int(obj, "connectedPeerCount"),
            totalPeerCount = int(obj, "totalPeerCount"),
            liveCount = int(obj, "liveCount"),
            blockedCount = int(obj, "blockedCount"),
            unreadCount = int(obj, "unreadCount"),
            peers = peers,
            events = events,
            inbox = inbox,
            schedules = schedules,
            runs = runs,
        )
    }

    @Suppress("UNCHECKED_CAST")
    fun parseModels(rawJson: String): List<HarnessKourierModelUi> {
        val obj = (MiniJson.parseObject(rawJson) as? Map<String, Any?>) ?: emptyMap()
        return mapList(obj["models"]).mapNotNull { m ->
            val id = str(m, "id")
            if (id.isBlank()) return@mapNotNull null
            HarnessKourierModelUi(
                id = id,
                name = str(m, "name", id),
                peer = str(m, "peer"),
                provider = str(m, "provider", "kompile-peer"),
                model = str(m, "model", id),
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun mapList(value: Any?): List<Map<String, Any?>> =
        (value as? List<*>)?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()

    private fun str(map: Map<String, Any?>, key: String, fallback: String = ""): String {
        val v = map[key]?.toString()?.trim()
        return if (v.isNullOrEmpty() || v == "null") fallback else v
    }

    private fun bool(map: Map<String, Any?>, key: String, fallback: Boolean = false): Boolean =
        when (val v = map[key]) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true)
            else -> fallback
        }

    private fun int(map: Map<String, Any?>, key: String, fallback: Int = 0): Int =
        when (val v = map[key]) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: fallback
            else -> fallback
        }

    private fun lng(map: Map<String, Any?>, key: String, fallback: Long = 0L): Long =
        when (val v = map[key]) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: fallback
            else -> fallback
        }
}
