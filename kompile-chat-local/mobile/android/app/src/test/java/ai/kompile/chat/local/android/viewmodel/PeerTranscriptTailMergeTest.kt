package ai.kompile.chat.local.android.viewmodel

import ai.kompile.chat.local.android.harness.HarnessPeerChatTranscriptUi
import ai.kompile.chat.local.android.harness.HarnessPeerChatTurnUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerTranscriptTailMergeTest {

    private fun turn(role: String, content: String, streaming: Boolean = false) =
        HarnessPeerChatTurnUi(role = role, content = content, streaming = streaming)

    @Test
    fun returnsNullWhenTailPollHasNoChanges() {
        val base = HarnessPeerChatTranscriptUi(
            peer = "fedora",
            sessionId = "s-1",
            source = "kompile",
            totalTurns = 2,
            startIndex = 0,
            externallyActive = true,
            turns = listOf(turn("user", "hi"), turn("assistant", "hello")),
        )
        assertNull(PeerTranscriptTailMerge.merge(base, base.copy()))
    }

    @Test
    fun updatesStreamingTailAndPreservesEarlierLoadedPages() {
        val current = HarnessPeerChatTranscriptUi(
            peer = "fedora",
            sessionId = "s-1",
            source = "kompile",
            totalTurns = 4,
            startIndex = 0,
            hasMore = false,
            nextBefore = null,
            externallyActive = true,
            turns = listOf(
                turn("user", "t0"),
                turn("assistant", "t1"),
                turn("user", "t2"),
                turn("assistant", "partial", streaming = true),
            ),
        )
        val latestTailWindow = HarnessPeerChatTranscriptUi(
            peer = "fedora",
            sessionId = "s-1",
            source = "kompile",
            totalTurns = 5,
            startIndex = 2,
            hasMore = true,
            nextBefore = 2,
            externallyActive = true,
            turns = listOf(
                turn("user", "t2"),
                turn("assistant", "completed answer", streaming = false),
                turn("user", "follow-up"),
            ),
        )

        val merged = PeerTranscriptTailMerge.merge(current, latestTailWindow)
        assertNotNull(merged)
        assertEquals(0, merged!!.startIndex)
        assertEquals(false, merged.hasMore)
        assertEquals(5, merged.totalTurns)
        assertEquals(
            listOf("t0", "t1", "t2", "completed answer", "follow-up"),
            merged.turns.map { it.content },
        )
        assertTrue(merged.externallyActive)
    }
}
