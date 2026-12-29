package ai.kompile.chat.local.android.harness

import ai.kompile.chat.local.android.notifications.KourierNotificationPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM contract tests for Android embedded Kourier JSON parsing, Tailscale peer address
 * normalization, and native notification diffing/deduplication.
 */
class KourierMobileContractTest {

    @Test
    fun normalizesTailscaleMagicDnsAndIpv4Addresses() {
        assertEquals("tls://fedora.tail883e56.ts.net:7337", KourierJsonParser.normalizePeerAddress("fedora.tail883e56.ts.net"))
        assertEquals("tls://fedora.tail883e56.ts.net:8443", KourierJsonParser.normalizePeerAddress("fedora.tail883e56.ts.net:8443"))
        assertEquals("tls://100.64.2.15:7337", KourierJsonParser.normalizePeerAddress("100.64.2.15"))
        assertEquals("tls://100.64.2.15:7337", KourierJsonParser.normalizePeerAddress("tls://100.64.2.15:7337"))
        assertEquals("tls://[fd7a:115c:a1e0::1]:7337", KourierJsonParser.normalizePeerAddress("fd7a:115c:a1e0::1"))
    }

    @Test
    fun parsesFederatedKourierSnapshotAndModels() {
        val raw = """
            {
              "ok": true,
              "generatedAtMs": 1767000000000,
              "connectedPeerCount": 1,
              "totalPeerCount": 2,
              "liveCount": 1,
              "blockedCount": 1,
              "unreadCount": 2,
              "peers": [
                {"peer":"spark","reachable":true,"address":"tls://spark.tail123.ts.net:7337","hostname":"spark","eventCount":2,"blockedCount":1,"scheduleCount":1,"alertCount":1},
                {"peer":"laptop","reachable":false,"address":"tls://100.64.1.9:7337","error":"Connection refused"}
              ],
              "events": [
                {"eventId":"ev-1","peer":"spark","sessionId":"sess-42","source":"kompile","title":"Build fix","status":"BLOCKED","blockedKind":"APPROVAL","blockedReason":"Needs deploy approval","timestampMs":1767000000000,"model":"qwen3"}
              ],
              "inbox": [
                {"id":"blocked:spark:sess-42","peer":"spark","kind":"BLOCKED_AGENT","priority":"URGENT","title":"Build fix","body":"Needs deploy approval","timestampMs":1767000000000,"triageState":"UNREAD","sessionId":"sess-42","source":"kompile","actionable":true},
                {"id":"alert:spark:1","peer":"spark","kind":"REMINDER_FIRED","priority":"HIGH","title":"Morning check","body":"Check overnight builds","timestampMs":1766999900000,"triageState":"UNREAD","scheduleId":"sched-1","actionable":true}
              ],
              "schedules": [
                {"id":"sched-1","title":"Morning check","kind":"RECURRING_TASK","scheduleType":"CRON","schedule":"0 9 * * *","targetPeer":"spark","status":"ACTIVE","model":"claude-haiku-4-5"}
              ],
              "runs": [
                {"runId":"run-1","scheduleId":"sched-1","scheduleTitle":"Morning check","peer":"spark","firedAtMs":1766999900000,"status":"OK","summary":"All green"}
              ]
            }
        """.trimIndent()

        val snap = KourierJsonParser.parseSnapshot(raw)
        assertEquals(1, snap.connectedPeerCount)
        assertEquals(2, snap.totalPeerCount)
        assertEquals(2, snap.unreadCount)
        assertEquals(2, snap.peers.size)
        assertTrue(snap.peers[0].reachable)
        assertFalse(snap.peers[1].reachable)
        assertEquals("ev-1", snap.events[0].eventId)
        assertEquals("BLOCKED", snap.events[0].status)
        assertEquals(2, snap.inbox.size)
        assertEquals("sched-1", snap.schedules[0].id)
        assertEquals("claude-haiku-4-5", snap.schedules[0].model)
        assertEquals("run-1", snap.runs[0].runId)

        val models = KourierJsonParser.parseModels(
            """{"ok":true,"models":[{"id":"spark/qwen3","name":"qwen3","peer":"spark","provider":"kompile-peer","model":"qwen3"}]}"""
        )
        assertEquals(1, models.size)
        assertEquals("spark", models[0].peer)
    }

    @Test
    fun plannerSeedsHistoricalNonUrgentItemsNotifiesUrgentImmediatelyAndDeduplicates() {
        val initial = HarnessKourierSnapshotUi(
            inbox = listOf(
                HarnessKourierInboxItemUi(
                    id = "blocked:spark:s1",
                    peer = "spark",
                    kind = "BLOCKED_AGENT",
                    priority = "URGENT",
                    title = "Deploy approval",
                    blockedReason = "Approve prod rollout?",
                    triageState = "UNREAD",
                    sessionId = "s1",
                ),
                HarnessKourierInboxItemUi(
                    id = "concluded:spark:s0:3",
                    peer = "spark",
                    kind = "CONCLUDED_AGENT",
                    priority = "NORMAL",
                    title = "Old finished task",
                    body = "Done yesterday",
                    triageState = "UNREAD",
                ),
            ),
        )

        // First poll (unseeded): notifies ONLY urgent blocked agent, seeds historical concluded item silently
        val first = KourierNotificationPlanner.plan(initial, emptyList(), seeded = false)
        assertTrue(first.nowSeeded)
        assertEquals(1, first.notifications.size)
        assertTrue(first.notifications[0].urgent)
        assertEquals("blocked:spark:s1", first.notifications[0].id)
        assertTrue(first.updatedSeenIds.contains("concluded:spark:s0:3"))

        // Second poll with identical snapshot: zero duplicate notifications
        val second = KourierNotificationPlanner.plan(initial, first.updatedSeenIds, seeded = true)
        assertTrue(second.notifications.isEmpty())

        // Third poll adds a new fired reminder + an already-ACKED item: notifies ONLY the unread reminder
        val thirdSnap = initial.copy(
            inbox = initial.inbox + listOf(
                HarnessKourierInboxItemUi(
                    id = "alert:spark:2",
                    peer = "spark",
                    kind = "REMINDER_FIRED",
                    priority = "HIGH",
                    title = "Daily standup",
                    body = "Time for standup",
                    triageState = "UNREAD",
                ),
                HarnessKourierInboxItemUi(
                    id = "alert:spark:3",
                    peer = "spark",
                    kind = "REMINDER_FIRED",
                    priority = "HIGH",
                    title = "Already handled",
                    body = "Acked on desktop",
                    triageState = "ACKED",
                ),
            ),
        )
        val third = KourierNotificationPlanner.plan(thirdSnap, second.updatedSeenIds, seeded = true)
        assertEquals(1, third.notifications.size)
        assertEquals("alert:spark:2", third.notifications[0].id)
        assertFalse(third.notifications[0].urgent)
        assertTrue(third.notifications[0].title.contains("[spark]"))
    }
}
