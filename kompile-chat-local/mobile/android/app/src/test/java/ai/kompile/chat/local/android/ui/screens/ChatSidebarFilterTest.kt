package ai.kompile.chat.local.android.ui.screens

import ai.kompile.chat.local.android.harness.HarnessPeerChatSummaryUi
import ai.kompile.chat.local.android.harness.HarnessSessionSummaryUi
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatSidebarFilterTest {

    private val localSessions = listOf(
        HarnessSessionSummaryUi(id = "s-1", title = "Vulkan shader triage", timestamp = "2026-12-30", agent = "kompile-peer", lastModified = 200L),
        HarnessSessionSummaryUi(id = "s-2", title = "Weekend groceries", timestamp = "2026-12-29", agent = "local", lastModified = 100L),
    )

    private val peerChats = listOf(
        HarnessPeerChatSummaryUi(
            peer = "fedora.tail883e56.ts.net",
            sessionId = "conv-1",
            source = "kompile",
            sourceDisplayName = "Kompile",
            title = "Fix Mobile Peer Chats",
            projectName = "kompile",
            messageCount = 22,
            lastModifiedMillis = 500L,
            liveActive = true,
        ),
        HarnessPeerChatSummaryUi(
            peer = "bazzite",
            sessionId = "conv-2",
            source = "claude-code",
            sourceDisplayName = "Claude Code",
            title = "DL4J CUDA kernel bench",
            projectName = "deeplearning4j",
            messageCount = 14,
            lastModifiedMillis = 300L,
            liveActive = false,
        ),
    )

    @Test
    fun scopeFiltersLocalAndPeerLists() {
        assertEquals(2, ChatSidebarFilter.filterLocalSessions(localSessions, "", ChatSidebarScope.ALL).size)
        assertEquals(2, ChatSidebarFilter.filterLocalSessions(localSessions, "", ChatSidebarScope.LOCAL).size)
        assertEquals(0, ChatSidebarFilter.filterLocalSessions(localSessions, "", ChatSidebarScope.PEERS).size)

        assertEquals(2, ChatSidebarFilter.filterPeerChats(peerChats, "", ChatSidebarScope.ALL).size)
        assertEquals(0, ChatSidebarFilter.filterPeerChats(peerChats, "", ChatSidebarScope.LOCAL).size)
        assertEquals(2, ChatSidebarFilter.filterPeerChats(peerChats, "", ChatSidebarScope.PEERS).size)
    }

    @Test
    fun searchMatchesLocalTitleAndAgent() {
        val byTitle = ChatSidebarFilter.filterLocalSessions(localSessions, "vulkan", ChatSidebarScope.ALL)
        assertEquals(listOf("s-1"), byTitle.map { it.id })

        val byAgent = ChatSidebarFilter.filterLocalSessions(localSessions, "kompile-peer", ChatSidebarScope.LOCAL)
        assertEquals(listOf("s-1"), byAgent.map { it.id })
    }

    @Test
    fun peerFilterAndSearchMatchPeerSourceAndProject() {
        val onlyBazzite = ChatSidebarFilter.filterPeerChats(peerChats, "", ChatSidebarScope.PEERS, "bazzite")
        assertEquals(listOf("conv-2"), onlyBazzite.map { it.sessionId })

        val byProject = ChatSidebarFilter.filterPeerChats(peerChats, "deeplearning4j", ChatSidebarScope.ALL, "all")
        assertEquals(listOf("conv-2"), byProject.map { it.sessionId })

        val bySource = ChatSidebarFilter.filterPeerChats(peerChats, "claude", ChatSidebarScope.ALL, "all")
        assertEquals(listOf("conv-2"), bySource.map { it.sessionId })
    }
}
