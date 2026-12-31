package ai.kompile.chat.local.android.ui.screens

import ai.kompile.chat.local.android.harness.HarnessPeerChatSummaryUi
import ai.kompile.chat.local.android.harness.HarnessPeerUi
import ai.kompile.chat.local.android.harness.HarnessSessionSummaryUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun paginateSlicesAndClampsPageBounds() {
        val items = (1..25).toList()

        val p1 = ChatSidebarFilter.paginate(items, page = 1, pageSize = 10)
        assertEquals(1, p1.page)
        assertEquals(3, p1.totalPages)
        assertEquals(25, p1.totalItems)
        assertEquals(1, p1.startIndex)
        assertEquals(10, p1.endIndex)
        assertEquals((1..10).toList(), p1.items)
        assertFalse(p1.hasPrev)
        assertTrue(p1.hasNext)

        val p3 = ChatSidebarFilter.paginate(items, page = 99, pageSize = 10)
        assertEquals(3, p3.page)
        assertEquals(21, p3.startIndex)
        assertEquals(25, p3.endIndex)
        assertEquals((21..25).toList(), p3.items)
        assertTrue(p3.hasPrev)
        assertFalse(p3.hasNext)

        val empty = ChatSidebarFilter.paginate(emptyList<Int>(), page = 2, pageSize = 10)
        assertEquals(1, empty.page)
        assertEquals(1, empty.totalPages)
        assertEquals(0, empty.totalItems)
        assertTrue(empty.items.isEmpty())
    }

    @Test
    fun groupPeerChatsByPeerOrdersConnectedFirstAndFiltersSearch() {
        val peers = listOf(
            HarnessPeerUi(name = "offline-box", address = "tls://100.64.0.9:7337", fingerprint = "abc"),
            HarnessPeerUi(name = "bazzite", address = "tls://100.64.0.2:7337", fingerprint = "def"),
            HarnessPeerUi(name = "fedora.tail883e56.ts.net", address = "tls://192.168.1.194:7337", fingerprint = "ghi"),
        )
        val errors = listOf("offline-box: connection refused")

        val allGroups = ChatSidebarFilter.groupPeerChatsByPeer(peers, peerChats, errors, "")
        assertEquals(listOf("fedora.tail883e56.ts.net", "bazzite", "offline-box"), allGroups.map { it.peerName })
        assertTrue(allGroups[0].isConnected)
        assertEquals(1, allGroups[0].chats.size)
        assertFalse(allGroups[2].isConnected)
        assertEquals("offline-box: connection refused", allGroups[2].error)

        val searched = ChatSidebarFilter.groupPeerChatsByPeer(peers, peerChats, errors, "cuda")
        assertEquals(listOf("bazzite"), searched.map { it.peerName })
        assertEquals(listOf("conv-2"), searched.first().chats.map { it.sessionId })
    }
}
