package ai.kompile.chat.local.android.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.harness.HarnessPeerChatSummaryUi
import ai.kompile.chat.local.android.harness.HarnessPeerUi
import ai.kompile.chat.local.android.harness.HarnessSessionSummaryUi

enum class ChatSidebarScope {
    ALL,
    LOCAL,
    PEERS,
}

/**
 * Pure-JVM search & filter helpers for the mobile chat browser sidebar.
 */
object ChatSidebarFilter {
    fun filterLocalSessions(
        sessions: List<HarnessSessionSummaryUi>,
        query: String,
        scope: ChatSidebarScope,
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
        scope: ChatSidebarScope,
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
}

/**
 * Slide-out Conversations sidebar mirroring the Kompile Web App's left chat browser:
 * quick New Chat, instant search, On Device / Peers scope & per-peer filters, inline session
 * rename/clear/delete, and direct browsing + resuming of federated peer chats.
 */
@Composable
internal fun ChatHistorySidebar(
    sessions: List<HarnessSessionSummaryUi>,
    activeSessionId: String,
    peers: List<HarnessPeerUi>,
    peerChats: List<HarnessPeerChatSummaryUi>,
    peerChatsLoading: Boolean,
    peerChatsErrors: List<String>,
    onNewChat: () -> Unit,
    onSelectSession: (String) -> Unit,
    onRenameSession: (String, String) -> Unit,
    onClearSessionContext: (String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onSelectPeerChat: (HarnessPeerChatSummaryUi) -> Unit,
    onRefreshAll: (String) -> Unit,
    onOpenPeersScreen: () -> Unit,
    onClose: () -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    var scope by remember { mutableStateOf(ChatSidebarScope.ALL) }
    var selectedPeer by remember { mutableStateOf("all") }
    var editingSessionId by remember { mutableStateOf<String?>(null) }
    var editingTitle by remember { mutableStateOf("") }

    val filteredLocal = remember(sessions, searchQuery, scope) {
        ChatSidebarFilter.filterLocalSessions(sessions, searchQuery, scope)
    }
    val filteredPeer = remember(peerChats, searchQuery, scope, selectedPeer) {
        ChatSidebarFilter.filterPeerChats(peerChats, searchQuery, scope, selectedPeer)
    }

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
                IconButton(
                    onClick = { onRefreshAll(selectedPeer) },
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

        // Search input
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search chats…", maxLines = 1) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(Icons.Default.Close, contentDescription = "Clear search", modifier = Modifier.size(16.dp))
                    }
                }
            },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .heightIn(min = 50.dp),
        )

        Spacer(Modifier.height(8.dp))

        // Scope & Peer filter chips
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                FilterChip(
                    selected = scope == ChatSidebarScope.ALL && selectedPeer == "all",
                    onClick = {
                        scope = ChatSidebarScope.ALL
                        selectedPeer = "all"
                    },
                    label = { Text("All") },
                )
            }
            item {
                FilterChip(
                    selected = scope == ChatSidebarScope.LOCAL,
                    onClick = {
                        scope = ChatSidebarScope.LOCAL
                        selectedPeer = "all"
                    },
                    label = { Text("On Device (${sessions.size})") },
                )
            }
            item {
                FilterChip(
                    selected = scope == ChatSidebarScope.PEERS && selectedPeer == "all",
                    onClick = {
                        scope = ChatSidebarScope.PEERS
                        selectedPeer = "all"
                        if (peerChats.isEmpty() && peers.isNotEmpty() && !peerChatsLoading) {
                            onRefreshAll("all")
                        }
                    },
                    label = { Text("Peers (${peerChats.size})") },
                )
            }
            items(peers, key = { it.name }) { peer ->
                FilterChip(
                    selected = scope != ChatSidebarScope.LOCAL && selectedPeer == peer.name,
                    onClick = {
                        scope = ChatSidebarScope.PEERS
                        selectedPeer = peer.name
                        if (peerChats.none { it.peer.equals(peer.name, ignoreCase = true) } && !peerChatsLoading) {
                            onRefreshAll(peer.name)
                        }
                    },
                    label = { Text(peer.name, maxLines = 1) },
                )
            }
        }

        HorizontalDivider(modifier = Modifier.padding(top = 8.dp))

        // Scrollable conversations list
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Local / on-device sessions
            if (scope != ChatSidebarScope.PEERS) {
                item(key = "hdr_local") {
                    SidebarSectionHeader(
                        title = "On this device",
                        count = filteredLocal.size,
                    )
                }
                if (filteredLocal.isEmpty()) {
                    item(key = "empty_local") {
                        Text(
                            text = if (searchQuery.isBlank()) {
                                "No saved conversations on this device yet."
                            } else {
                                "No local conversations match \"$searchQuery\"."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp),
                        )
                    }
                } else {
                    items(filteredLocal, key = { "local:${it.id}" }) { session ->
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
                            onDelete = {
                                if (editingSessionId == session.id) editingSessionId = null
                                onDeleteSession(session.id)
                            },
                        )
                    }
                }
            }

            // Paired peer chats
            if (scope != ChatSidebarScope.LOCAL) {
                item(key = "hdr_peers") {
                    Spacer(Modifier.height(if (scope == ChatSidebarScope.ALL) 6.dp else 0.dp))
                    SidebarSectionHeader(
                        title = if (selectedPeer == "all") "Paired peers" else "Peer · $selectedPeer",
                        count = filteredPeer.size,
                    )
                }

                if (peerChatsErrors.isNotEmpty() && filteredPeer.isEmpty()) {
                    item(key = "peer_errors") {
                        Text(
                            text = peerChatsErrors.joinToString("\n"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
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
                } else if (filteredPeer.isEmpty()) {
                    item(key = "empty_peers") {
                        Text(
                            text = when {
                                peerChatsLoading -> "Connecting to paired peers…"
                                searchQuery.isNotBlank() -> "No peer conversations match \"$searchQuery\"."
                                else -> "No conversations returned from connected peers yet. Tap refresh to retry."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp),
                        )
                    }
                } else {
                    items(
                        items = filteredPeer,
                        key = { "peer:${it.peer}:${it.source}:${it.sessionId}" },
                    ) { chat ->
                        SidebarPeerChatRow(
                            chat = chat,
                            onClick = { onSelectPeerChat(chat) },
                        )
                    }
                    if (peerChatsErrors.isNotEmpty()) {
                        item(key = "peer_partial_errors") {
                            Text(
                                text = "Some peers offline: ${peerChatsErrors.joinToString(" · ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                            )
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
private fun SidebarSectionHeader(title: String, count: Int) {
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
            text = "$count",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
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
                if (chat.peer.isNotBlank()) add(chat.peer)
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
            if (footer.isNotBlank()) {
                Text(
                    text = footer,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}
