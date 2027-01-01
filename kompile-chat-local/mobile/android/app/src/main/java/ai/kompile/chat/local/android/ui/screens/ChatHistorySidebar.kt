package ai.kompile.chat.local.android.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.harness.HarnessPeerChatSummaryUi
import ai.kompile.chat.local.android.harness.HarnessPeerUi
import ai.kompile.chat.local.android.harness.HarnessSessionSummaryUi
import kotlinx.coroutines.delay

enum class ChatSidebarScope {
    ALL,
    LOCAL,
    PEERS,
}

data class ChatSidebarPage<T>(
    val items: List<T>,
    val page: Int,
    val totalPages: Int,
    val totalItems: Int,
    val startIndex: Int,
    val endIndex: Int,
) {
    val hasPrev: Boolean get() = page > 1
    val hasNext: Boolean get() = page < totalPages
}

data class PeerChatGroup(
    val peerName: String,
    val address: String,
    val chats: List<HarnessPeerChatSummaryUi>,
    val error: String? = null,
    val isConnected: Boolean = chats.isNotEmpty() && error == null,
)

/**
 * Pure-JVM search, peer-grouping & pagination helpers for the mobile chat browser sidebar.
 */
object ChatSidebarFilter {
    const val DEFAULT_PAGE_SIZE = 10

    fun filterLocalSessions(
        sessions: List<HarnessSessionSummaryUi>,
        query: String,
        scope: ChatSidebarScope = ChatSidebarScope.ALL,
    ): List<HarnessSessionSummaryUi> {
        if (scope == ChatSidebarScope.PEERS) return emptyList()
        val q = query.trim().lowercase()
        if (q.isEmpty()) return sessions
        return sessions.filter { s ->
            s.title.lowercase().contains(q) ||
                s.id.lowercase().contains(q) ||
                s.agent.lowercase().contains(q) ||
                s.timestamp.lowercase().contains(q)
        }
    }

    fun filterPeerChats(
        peerChats: List<HarnessPeerChatSummaryUi>,
        query: String,
        scope: ChatSidebarScope = ChatSidebarScope.ALL,
        selectedPeer: String = "all",
    ): List<HarnessPeerChatSummaryUi> {
        if (scope == ChatSidebarScope.LOCAL) return emptyList()
        val q = query.trim().lowercase()
        val peerFilter = selectedPeer.trim()
        return peerChats.filter { c ->
            val peerMatches = peerFilter.isEmpty() ||
                peerFilter.equals("all", ignoreCase = true) ||
                c.peer.equals(peerFilter, ignoreCase = true)
            if (!peerMatches) return@filter false
            if (q.isEmpty()) return@filter true
            c.title.lowercase().contains(q) ||
                c.peer.lowercase().contains(q) ||
                c.projectName.lowercase().contains(q) ||
                c.source.lowercase().contains(q) ||
                c.sourceDisplayName.lowercase().contains(q) ||
                c.sessionId.lowercase().contains(q)
        }
    }

    fun <T> paginate(
        items: List<T>,
        page: Int,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): ChatSidebarPage<T> {
        val safePageSize = pageSize.coerceAtLeast(1)
        val totalItems = items.size
        if (totalItems == 0) {
            return ChatSidebarPage(
                items = emptyList(),
                page = 1,
                totalPages = 1,
                totalItems = 0,
                startIndex = 0,
                endIndex = 0,
            )
        }
        val totalPages = ((totalItems - 1) / safePageSize) + 1
        val safePage = page.coerceIn(1, totalPages)
        val fromIndex = (safePage - 1) * safePageSize
        val toIndex = (fromIndex + safePageSize).coerceAtMost(totalItems)
        return ChatSidebarPage(
            items = items.subList(fromIndex, toIndex),
            page = safePage,
            totalPages = totalPages,
            totalItems = totalItems,
            startIndex = fromIndex + 1,
            endIndex = toIndex,
        )
    }

    /**
     * Groups filtered peer chats by paired peer so the sidebar can render each peer as a
     * collapsible menu. Connected peers with chats sort first (most recently active first),
     * followed by paired peers without chats or currently offline.
     */
    fun groupPeerChatsByPeer(
        peers: List<HarnessPeerUi>,
        peerChats: List<HarnessPeerChatSummaryUi>,
        peerErrors: List<String>,
        query: String,
    ): List<PeerChatGroup> {
        val filtered = filterPeerChats(peerChats, query, ChatSidebarScope.ALL, "all")
        val chatsByPeer = LinkedHashMap<String, MutableList<HarnessPeerChatSummaryUi>>()
        val addressByPeer = LinkedHashMap<String, String>()

        peers.filter { !it.selfPeer }.forEach { peer ->
            chatsByPeer.putIfAbsent(peer.name, mutableListOf())
            addressByPeer[peer.name] = peer.address
        }
        filtered.forEach { chat ->
            val key = chat.peer.ifBlank { "peer" }
            val existingKey = chatsByPeer.keys.firstOrNull { it.equals(key, ignoreCase = true) } ?: key
            chatsByPeer.getOrPut(existingKey) { mutableListOf() }.add(chat)
        }

        val q = query.trim().lowercase()
        val groups = chatsByPeer.entries.mapNotNull { (peerName, chats) ->
            val matchedError = peerErrors.firstOrNull { err ->
                err.startsWith("$peerName:", ignoreCase = true) ||
                    err.contains(peerName, ignoreCase = true)
            }
            // When actively searching, hide peers that have zero matches unless their peer name itself matches.
            if (q.isNotEmpty() && chats.isEmpty() && !peerName.lowercase().contains(q)) {
                return@mapNotNull null
            }
            val sortedChats = chats.sortedByDescending { it.lastModifiedMillis }
            PeerChatGroup(
                peerName = peerName,
                address = addressByPeer[peerName].orEmpty(),
                chats = sortedChats,
                error = matchedError,
                isConnected = sortedChats.isNotEmpty() || (matchedError == null && peerChats.any { it.peer.equals(peerName, ignoreCase = true) }),
            )
        }

        return groups.sortedWith(
            compareByDescending<PeerChatGroup> { it.chats.isNotEmpty() }
                .thenByDescending { it.chats.firstOrNull()?.lastModifiedMillis ?: 0L }
                .thenBy { it.error != null }
                .thenBy { it.peerName.lowercase() }
        )
    }
}

/**
 * Slide-out Conversations sidebar mirroring the Kompile Web App's left chat browser:
 * quick New Chat, live search across local & paired-peer sessions, collapsible On This Device
 * and per-peer menus, inline session rename/clear/delete, and per-section pagination.
 */
@Composable
internal fun ChatHistorySidebar(
    sessions: List<HarnessSessionSummaryUi>,
    activeSessionId: String,
    peers: List<HarnessPeerUi>,
    peerChats: List<HarnessPeerChatSummaryUi>,
    peerChatsTotal: Int = peerChats.size,
    canLoadMorePeerChats: Boolean = false,
    peerChatsLoading: Boolean,
    peerChatsErrors: List<String>,
    isVisible: Boolean = true,
    onNewChat: () -> Unit,
    onSelectSession: (String) -> Unit,
    onRenameSession: (String, String) -> Unit,
    onClearSessionContext: (String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onShareSessionLink: (String) -> Unit = {},
    onSelectPeerChat: (HarnessPeerChatSummaryUi) -> Unit,
    onSharePeerChatLink: (HarnessPeerChatSummaryUi) -> Unit = {},
    onOpenById: () -> Unit = {},
    onSearchPeerChats: (String) -> Unit = {},
    onLoadMorePeerChats: () -> Unit = {},
    onSilentRefreshPeerChats: (String) -> Unit = {},
    onRefreshAll: (String, String) -> Unit,
    onOpenPeersScreen: () -> Unit,
    onClose: () -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    var lastRemoteQuery by remember { mutableStateOf("") }
    var editingSessionId by remember { mutableStateOf<String?>(null) }
    var editingTitle by remember { mutableStateOf("") }

    // Collapsible menu state + per-section page numbers
    var localExpanded by remember { mutableStateOf(true) }
    var localPage by remember { mutableStateOf(1) }
    val peerExpandedState = remember { mutableStateMapOf<String, Boolean>() }
    val peerPages = remember { mutableStateMapOf<String, Int>() }

    // Debounced server-side peer chat search so searching reaches beyond the currently fetched page.
    LaunchedEffect(searchQuery, peers.size) {
        if (peers.isEmpty()) return@LaunchedEffect
        val trimmed = searchQuery.trim()
        if (trimmed == lastRemoteQuery) return@LaunchedEffect
        delay(350L)
        lastRemoteQuery = trimmed
        onSearchPeerChats(trimmed)
    }

    // Periodic silent refresh while the Chats drawer is open so live badges, turn counts, and active peer chats stay fresh.
    LaunchedEffect(isVisible, peers.size, searchQuery) {
        if (!isVisible || peers.isEmpty()) return@LaunchedEffect
        while (true) {
            delay(8_000L)
            onSilentRefreshPeerChats(searchQuery.trim())
        }
    }

    // Reset pagination to page 1 when the search query changes.
    LaunchedEffect(searchQuery) {
        localPage = 1
        peerPages.keys.toList().forEach { peerPages[it] = 1 }
    }

    val filteredLocal = remember(sessions, searchQuery) {
        ChatSidebarFilter.filterLocalSessions(sessions, searchQuery, ChatSidebarScope.ALL)
    }
    val localPaged = remember(filteredLocal, localPage) {
        ChatSidebarFilter.paginate(filteredLocal, localPage, ChatSidebarFilter.DEFAULT_PAGE_SIZE)
    }

    val peerGroups = remember(peers, peerChats, peerChatsErrors, searchQuery) {
        ChatSidebarFilter.groupPeerChatsByPeer(peers, peerChats, peerChatsErrors, searchQuery)
    }

    // Default expansion: auto-expand the most active connected peer once chats arrive so
    // connected peer chats render immediately without drowning the drawer in offline peers.
    LaunchedEffect(peerGroups) {
        if (peerExpandedState.isEmpty()) {
            val firstConnected = peerGroups.firstOrNull { it.chats.isNotEmpty() }
            if (firstConnected != null) {
                peerExpandedState[firstConnected.peerName] = true
            }
        }
    }

    val isSearching = searchQuery.trim().isNotEmpty()

    Column(
        modifier = Modifier
            .fillMaxHeight()
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
    ) {
        // Header row matching the web app's "Conversations" sidebar header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Conversations",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onOpenById) {
                    Icon(Icons.Default.Link, contentDescription = "Open chat by ID or link")
                }
                IconButton(
                    onClick = { onRefreshAll("all", searchQuery.trim()) },
                    enabled = !peerChatsLoading,
                ) {
                    if (peerChatsLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh conversations")
                    }
                }
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, contentDescription = "Close sidebar")
                }
            }
        }

        // Primary "+ New conversation" button
        Button(
            onClick = {
                editingSessionId = null
                onNewChat()
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        ) {
            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("New conversation")
        }

        Spacer(Modifier.height(10.dp))

        // Live local + server-backed search bar
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search chats & peers…", maxLines = 1) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (peerChatsLoading && isSearching) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp).padding(end = 4.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                    if (searchQuery.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                searchQuery = ""
                                lastRemoteQuery = ""
                                onSearchPeerChats("")
                            },
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Clear search", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(
                onSearch = {
                    val trimmed = searchQuery.trim()
                    lastRemoteQuery = trimmed
                    onSearchPeerChats(trimmed)
                }
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .heightIn(min = 50.dp),
        )

        HorizontalDivider(modifier = Modifier.padding(top = 10.dp))

        // Scrollable collapsible sections + paginated conversation lists
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // ── Collapsible "On This Device" menu ──
            val showLocalExpanded = isSearching || localExpanded
            item(key = "hdr_local") {
                CollapsibleGroupHeader(
                    title = "On this device",
                    subtitle = null,
                    countLabel = "${filteredLocal.size}",
                    expanded = showLocalExpanded,
                    statusConnected = true,
                    onClick = { localExpanded = !localExpanded },
                )
            }
            if (showLocalExpanded) {
                if (localPaged.items.isEmpty()) {
                    item(key = "empty_local") {
                        Text(
                            text = if (isSearching) {
                                "No local conversations match \"${searchQuery.trim()}\"."
                            } else {
                                "No saved conversations on this device yet."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                } else {
                    items(localPaged.items, key = { "local:${it.id}" }) { session ->
                        val isActive = session.id == activeSessionId
                        val isEditing = editingSessionId == session.id
                        SidebarLocalSessionRow(
                            session = session,
                            isActive = isActive,
                            isEditing = isEditing,
                            editingTitle = editingTitle,
                            onEditingTitleChange = { editingTitle = it },
                            onSelect = {
                                editingSessionId = null
                                onSelectSession(session.id)
                            },
                            onStartRename = {
                                editingSessionId = session.id
                                editingTitle = session.title
                            },
                            onSaveRename = {
                                val next = editingTitle.trim()
                                if (next.isNotEmpty()) {
                                    onRenameSession(session.id, next)
                                }
                                editingSessionId = null
                            },
                            onCancelRename = { editingSessionId = null },
                            onClearContext = { onClearSessionContext(session.id) },
                            onShareLink = { onShareSessionLink(session.id) },
                            onDelete = {
                                if (editingSessionId == session.id) editingSessionId = null
                                onDeleteSession(session.id)
                            },
                        )
                    }
                    if (localPaged.totalPages > 1) {
                        item(key = "pager_local") {
                            SidebarPaginationBar(
                                page = localPaged,
                                showLoadMore = false,
                                loadingMore = false,
                                onPrev = { localPage = (localPaged.page - 1).coerceAtLeast(1) },
                                onNext = { localPage = (localPaged.page + 1).coerceAtMost(localPaged.totalPages) },
                                onLoadMore = {},
                            )
                        }
                    }
                }
            }

            // ── Paired Peers collapsible menus ──
            item(key = "hdr_peers_divider") {
                Spacer(Modifier.height(6.dp))
                SidebarSectionHeader(
                    title = "Paired peers",
                    count = if (peerChatsTotal > peerChats.size) "${peerChats.size}/$peerChatsTotal" else "${peerChats.size}",
                )
            }

            if (peers.isEmpty()) {
                item(key = "no_peers") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Pair a desktop or workstation peer to browse and continue its chats from here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            onClick = onOpenPeersScreen,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Icon(Icons.Default.Devices, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Pair a Peer", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            } else if (peerGroups.isEmpty() && isSearching) {
                item(key = "empty_peer_search") {
                    Text(
                        text = if (peerChatsLoading) {
                            "Searching paired peers for \"${searchQuery.trim()}\"…"
                        } else {
                            "No peer conversations match \"${searchQuery.trim()}\"."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            } else {
                peerGroups.forEach { group ->
                    val expanded = if (isSearching) {
                        group.chats.isNotEmpty()
                    } else {
                        peerExpandedState[group.peerName] ?: false
                    }
                    val currentPage = peerPages[group.peerName] ?: 1
                    val pagedChats = ChatSidebarFilter.paginate(
                        items = group.chats,
                        page = currentPage,
                        pageSize = ChatSidebarFilter.DEFAULT_PAGE_SIZE,
                    )
                    val countBadge = when {
                        group.chats.isNotEmpty() -> "${group.chats.size}"
                        peerChatsLoading -> "…"
                        group.error != null -> "offline"
                        else -> "0"
                    }

                    item(key = "peer_hdr:${group.peerName}") {
                        CollapsibleGroupHeader(
                            title = group.peerName,
                            subtitle = group.address.takeIf { it.isNotBlank() && !expanded },
                            countLabel = countBadge,
                            expanded = expanded,
                            statusConnected = group.isConnected,
                            onClick = {
                                val next = !expanded
                                peerExpandedState[group.peerName] = next
                                if (next && group.chats.isEmpty() && !peerChatsLoading) {
                                    onRefreshAll(group.peerName, searchQuery.trim())
                                }
                            },
                        )
                    }

                    if (expanded) {
                        if (pagedChats.items.isEmpty()) {
                            item(key = "peer_empty:${group.peerName}") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = when {
                                            peerChatsLoading -> "Connecting to ${group.peerName}…"
                                            group.error != null -> "Unreachable (${group.error.substringAfter(": ", group.error)})"
                                            else -> "No chats returned from this peer."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (!peerChatsLoading) {
                                        TextButton(
                                            onClick = { onRefreshAll(group.peerName, searchQuery.trim()) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text("Retry", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                        } else {
                            items(
                                items = pagedChats.items,
                                key = { "peer:${it.peer}:${it.source}:${it.sessionId}" },
                            ) { chat ->
                                SidebarPeerChatRow(
                                    chat = chat,
                                    onClick = { onSelectPeerChat(chat) },
                                    onShareLink = { onSharePeerChatLink(chat) },
                                )
                            }
                            val showPager = pagedChats.totalPages > 1 || (canLoadMorePeerChats && !pagedChats.hasNext)
                            if (showPager) {
                                item(key = "peer_pager:${group.peerName}") {
                                    SidebarPaginationBar(
                                        page = pagedChats,
                                        showLoadMore = canLoadMorePeerChats && !pagedChats.hasNext,
                                        loadingMore = peerChatsLoading,
                                        onPrev = {
                                            peerPages[group.peerName] = (pagedChats.page - 1).coerceAtLeast(1)
                                        },
                                        onNext = {
                                            peerPages[group.peerName] = (pagedChats.page + 1).coerceAtMost(pagedChats.totalPages)
                                        },
                                        onLoadMore = onLoadMorePeerChats,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider()

        // Footer link to full Peers & Models tab
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenPeersScreen)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Default.Devices,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = "Manage Peers & Models",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun SidebarSectionHeader(title: String, count: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = count,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CollapsibleGroupHeader(
    title: String,
    subtitle: String?,
    countLabel: String,
    expanded: Boolean,
    statusConnected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (expanded) 0.55f else 0.30f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (statusConnected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
                    ),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(10.dp),
            ) {
                Text(
                    text = countLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) "Collapse $title" else "Expand $title",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun SidebarPaginationBar(
    page: ChatSidebarPage<*>,
    showLoadMore: Boolean,
    loadingMore: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onLoadMore: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (page.totalPages > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(
                    onClick = onPrev,
                    enabled = page.hasPrev,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Icon(Icons.Default.ChevronLeft, contentDescription = "Previous page", modifier = Modifier.size(16.dp))
                    Text("Prev", style = MaterialTheme.typography.labelSmall)
                }
                Text(
                    text = "${page.startIndex}–${page.endIndex} of ${page.totalItems} · ${page.page}/${page.totalPages}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = onNext,
                    enabled = page.hasNext,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text("Next", style = MaterialTheme.typography.labelSmall)
                    Icon(Icons.Default.ChevronRight, contentDescription = "Next page", modifier = Modifier.size(16.dp))
                }
            }
        }
        if (showLoadMore) {
            OutlinedButton(
                onClick = onLoadMore,
                enabled = !loadingMore,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (loadingMore) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                    Text("Loading more…", style = MaterialTheme.typography.labelSmall)
                } else {
                    Text("Load more from peer…", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun SidebarLocalSessionRow(
    session: HarnessSessionSummaryUi,
    isActive: Boolean,
    isEditing: Boolean,
    editingTitle: String,
    onEditingTitleChange: (String) -> Unit,
    onSelect: () -> Unit,
    onStartRename: () -> Unit,
    onSaveRename: () -> Unit,
    onCancelRename: () -> Unit,
    onClearContext: () -> Unit,
    onShareLink: () -> Unit = {},
    onDelete: () -> Unit,
) {
    val containerColor = if (isActive) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = if (isActive) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)) else null,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !isEditing, onClick = onSelect),
    ) {
        if (isEditing) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedTextField(
                    value = editingTitle,
                    onValueChange = onEditingTitleChange,
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onSaveRename) {
                    Icon(Icons.Default.Check, contentDescription = "Save name", modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onCancelRename) {
                    Icon(Icons.Default.Close, contentDescription = "Cancel rename", modifier = Modifier.size(18.dp))
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.Chat,
                        contentDescription = null,
                        tint = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = session.title.ifBlank { session.id },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (isActive) {
                        Surface(
                            color = MaterialTheme.colorScheme.primary,
                            shape = RoundedCornerShape(4.dp),
                        ) {
                            Text(
                                text = "ACTIVE",
                                color = MaterialTheme.colorScheme.onPrimary,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val subtitle = buildList {
                        if (session.agent.isNotBlank()) add(session.agent)
                        if (session.lastModified > 0L) {
                            add(
                                DateUtils.getRelativeTimeSpanString(
                                    session.lastModified,
                                    System.currentTimeMillis(),
                                    DateUtils.MINUTE_IN_MILLIS,
                                ).toString()
                            )
                        } else if (session.timestamp.isNotBlank()) {
                            add(session.timestamp)
                        }
                    }.joinToString(" · ")
                    Text(
                        text = subtitle.ifBlank { session.id },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onShareLink, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Share, contentDescription = "Share chat link", modifier = Modifier.size(15.dp))
                        }
                        IconButton(onClick = onStartRename, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Edit, contentDescription = "Rename chat", modifier = Modifier.size(15.dp))
                        }
                        IconButton(onClick = onClearContext, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.CleaningServices, contentDescription = "Clear context", modifier = Modifier.size(15.dp))
                        }
                        IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = "Delete chat", modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SidebarPeerChatRow(
    chat: HarnessPeerChatSummaryUi,
    onClick: () -> Unit,
    onShareLink: () -> Unit = {},
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = chat.title.ifBlank { chat.sessionId },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (chat.liveActive) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(4.dp),
                    ) {
                        Text(
                            text = "LIVE",
                            color = MaterialTheme.colorScheme.onPrimary,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
            }
            val meta = buildList {
                add(chat.sourceDisplayName.ifBlank { chat.source })
                if (chat.projectName.isNotBlank()) add(chat.projectName)
            }.joinToString(" · ")
            Text(
                text = meta,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val footer = buildList {
                if (chat.messageCount > 0) add("${chat.messageCount} turns")
                if (chat.lastModifiedMillis > 0L) {
                    add(
                        DateUtils.getRelativeTimeSpanString(
                            chat.lastModifiedMillis,
                            System.currentTimeMillis(),
                            DateUtils.MINUTE_IN_MILLIS,
                        ).toString()
                    )
                }
            }.joinToString(" · ")
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = footer.ifBlank { chat.sessionId },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onShareLink, modifier = Modifier.size(26.dp)) {
                    Icon(Icons.Default.Share, contentDescription = "Share peer chat link", modifier = Modifier.size(14.dp))
                }
            }
        }
    }
}
