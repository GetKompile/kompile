package ai.kompile.chat.local.android.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Snooze
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.harness.HarnessKourierEventUi
import ai.kompile.chat.local.android.harness.HarnessKourierInboxItemUi
import ai.kompile.chat.local.android.harness.HarnessKourierModelUi
import ai.kompile.chat.local.android.harness.HarnessKourierScheduleUi
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Embedded mobile Kourier: real-time peer agent feed (newest on top), unified notification inbox
 * with Ack/Snooze/Archive/Reply, and multi-peer recurring reminders & schedules.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun KourierScreen(
    harnessVm: HarnessViewModel,
    onBack: () -> Unit,
    onOpenPeers: () -> Unit,
) {
    val snapshot by harnessVm.kourierSnapshot.collectAsState()
    val models by harnessVm.kourierModels.collectAsState()
    val loading by harnessVm.kourierLoading.collectAsState()
    val error by harnessVm.kourierError.collectAsState()
    val notificationsEnabled by harnessVm.kourierNotificationsEnabled.collectAsState()
    val bgMonitorEnabled by harnessVm.kourierBackgroundMonitorEnabled.collectAsState()
    val activePeerChat by harnessVm.activePeerChat.collectAsState()
    val peerChatLoading by harnessVm.peerChatLoading.collectAsState()
    val peerChatError by harnessVm.peerChatError.collectAsState()
    val peers by harnessVm.peers.collectAsState()
    val statusBanner by harnessVm.statusBanner.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var editingSchedule by remember { mutableStateOf<HarnessKourierScheduleUi?>(null) }
    var showScheduleDialog by remember { mutableStateOf(false) }
    var replyTarget by remember { mutableStateOf<Pair<String, String>?>(null) } // peer to sessionId
    var replySource by remember { mutableStateOf("kompile") }
    var replyText by remember { mutableStateOf("") }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            harnessVm.setKourierNotificationsEnabled(true)
        }
    }

    LaunchedEffect(Unit) {
        harnessVm.refreshKourier()
        harnessVm.refreshKourierModels()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Kourier", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${snapshot.connectedPeerCount}/${snapshot.totalPeerCount} peers · ${snapshot.unreadCount} unread",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            if (!notificationsEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                harnessVm.setKourierNotificationsEnabled(!notificationsEnabled)
                            }
                        },
                    ) {
                        Icon(
                            imageVector = if (notificationsEnabled) Icons.Default.Notifications else Icons.Default.NotificationsOff,
                            contentDescription = if (notificationsEnabled) "Notifications On" else "Notifications Off",
                            tint = if (notificationsEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { harnessVm.refreshKourier() }, enabled = !loading) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh Kourier")
                    }
                },
            )
        },
        floatingActionButton = {
            if (selectedTab == 2) {
                FloatingActionButton(
                    onClick = {
                        editingSchedule = null
                        showScheduleDialog = true
                    },
                ) {
                    Icon(Icons.Default.Add, contentDescription = "New Schedule")
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // Peer connectivity & background alerts bar
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Background Peer Alerts", style = MaterialTheme.typography.labelLarge)
                            Text(
                                "Poll connected Tailscale/LAN peers while backgrounded",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = bgMonitorEnabled,
                            onCheckedChange = { enable ->
                                if (enable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                                harnessVm.setKourierBackgroundMonitorEnabled(enable)
                            },
                        )
                    }

                    if (snapshot.peers.isEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "No peers paired yet. Pair a Tailscale or LAN peer to receive live events & alerts.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(onClick = onOpenPeers) { Text("Pair Peer") }
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            snapshot.peers.forEach { p ->
                                val statusDot = if (p.reachable) "●" else "○"
                                AssistChip(
                                    onClick = onOpenPeers,
                                    label = {
                                        Text(
                                            "$statusDot ${p.peer}" +
                                                if (p.blockedCount > 0) " (${p.blockedCount} blocked)" else "",
                                            maxLines = 1,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }

            if (!statusBanner.isNullOrBlank()) {
                Text(
                    statusBanner.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                )
            }
            if (!error.isNullOrBlank()) {
                Text(
                    error.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                )
            }

            TabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("Feed (${snapshot.events.size})", maxLines = 1) },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text("Inbox (${snapshot.unreadCount})", maxLines = 1) },
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    text = { Text("Schedules (${snapshot.schedules.size})", maxLines = 1) },
                )
            }

            when (selectedTab) {
                0 -> KourierFeedList(
                    events = snapshot.events,
                    onOpenChat = { ev ->
                        if (ev.peer.isNotBlank() && ev.sessionId.isNotBlank()) {
                            harnessVm.openPeerChat(ev.peer, ev.sessionId, ev.source.ifBlank { "kompile" })
                        }
                    },
                    onQuickReply = { ev ->
                        if (ev.peer.isNotBlank() && ev.sessionId.isNotBlank()) {
                            replyTarget = ev.peer to ev.sessionId
                            replySource = ev.source.ifBlank { "kompile" }
                            replyText = ""
                        }
                    },
                )
                1 -> KourierInboxList(
                    items = snapshot.inbox,
                    onAck = { item -> harnessVm.ackKourierInbox(item.peer, item.id, item.messageId, "ACKED") },
                    onSnooze = { item ->
                        val oneHourLater = System.currentTimeMillis() + 3_600_000L
                        harnessVm.ackKourierInbox(item.peer, item.id, item.messageId, "SNOOZED", oneHourLater)
                    },
                    onArchive = { item -> harnessVm.ackKourierInbox(item.peer, item.id, item.messageId, "ARCHIVED") },
                    onOpenChat = { item ->
                        if (item.peer.isNotBlank() && item.sessionId.isNotBlank()) {
                            harnessVm.openPeerChat(item.peer, item.sessionId, item.source.ifBlank { "kompile" })
                        }
                    },
                    onReply = { item ->
                        if (item.peer.isNotBlank() && item.sessionId.isNotBlank()) {
                            replyTarget = item.peer to item.sessionId
                            replySource = item.source.ifBlank { "kompile" }
                            replyText = ""
                        }
                    },
                )
                2 -> KourierSchedulesList(
                    schedules = snapshot.schedules,
                    onRunNow = { s -> harnessVm.actionKourierSchedule(s.targetPeer, s.id, "run-now") },
                    onTogglePause = { s ->
                        val act = if (s.status.equals("PAUSED", ignoreCase = true)) "resume" else "pause"
                        harnessVm.actionKourierSchedule(s.targetPeer, s.id, act)
                    },
                    onEdit = { s ->
                        editingSchedule = s
                        showScheduleDialog = true
                    },
                    onDelete = { s -> harnessVm.actionKourierSchedule(s.targetPeer, s.id, "delete") },
                )
            }
        }
    }

    // Quick Reply / Unblock dialog
    replyTarget?.let { (peer, sessionId) ->
        AlertDialog(
            onDismissRequest = { replyTarget = null },
            title = { Text("Reply to $peer") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Session: $sessionId",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    OutlinedTextField(
                        value = replyText,
                        onValueChange = { replyText = it },
                        label = { Text("Message / unblock instruction") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        harnessVm.replyKourierSession(peer, sessionId, replyText, replySource)
                        replyTarget = null
                    },
                    enabled = replyText.isNotBlank(),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Send")
                }
            },
            dismissButton = {
                TextButton(onClick = { replyTarget = null }) { Text("Cancel") }
            },
        )
    }

    // Create / Edit Schedule Dialog
    if (showScheduleDialog) {
        KourierScheduleEditorDialog(
            initial = editingSchedule,
            peerNames = listOf("local") + peers.map { it.name }.distinct(),
            models = models,
            onDismiss = { showScheduleDialog = false },
            onSave = { payload, previousPeer ->
                harnessVm.upsertKourierSchedule(payload, previousPeer)
                showScheduleDialog = false
            },
        )
    }

    // Inline peer chat transcript dialog when tapping a feed/inbox item
    activePeerChat?.let { transcript ->
        AlertDialog(
            onDismissRequest = { harnessVm.closePeerChat() },
            title = {
                Column {
                    Text(
                        transcript.title.ifBlank { transcript.sessionId },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${transcript.peer} · ${transcript.sourceDisplayName.ifBlank { transcript.source }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!peerChatError.isNullOrBlank()) {
                        Text(peerChatError.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    if (peerChatLoading && transcript.turns.isEmpty()) {
                        Text("Loading peer transcript…", style = MaterialTheme.typography.bodySmall)
                    } else if (transcript.turns.isEmpty()) {
                        Text("No turns recorded yet.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        transcript.turns.takeLast(20).forEach { turn ->
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = if (turn.role.equals("user", ignoreCase = true)) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        turn.role.uppercase(Locale.ROOT),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    Text(turn.content.ifBlank { "(tool turn)" }, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val peer = transcript.peer
                        val sid = transcript.sessionId
                        val src = transcript.source.ifBlank { "kompile" }
                        harnessVm.closePeerChat()
                        replyTarget = peer to sid
                        replySource = src
                        replyText = ""
                    },
                ) { Text("Reply") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { harnessVm.refreshActivePeerChat() }) { Text("Refresh") }
                    TextButton(onClick = { harnessVm.closePeerChat() }) { Text("Close") }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KourierFeedList(
    events: List<HarnessKourierEventUi>,
    onOpenChat: (HarnessKourierEventUi) -> Unit,
    onQuickReply: (HarnessKourierEventUi) -> Unit,
) {
    if (events.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("No peer agent events yet.", style = MaterialTheme.typography.titleSmall)
            Text(
                "Connect a paired peer (Tailscale or LAN) to stream live, blocked, and concluded agents.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(events, key = { it.eventId }) { ev ->
            val isBlocked = ev.status.equals("BLOCKED", ignoreCase = true)
            val isActive = ev.status.equals("ACTIVE", ignoreCase = true)
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = when {
                        isBlocked -> MaterialTheme.colorScheme.errorContainer
                        isActive -> MaterialTheme.colorScheme.secondaryContainer
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    },
                ),
                modifier = Modifier.fillMaxWidth().clickable { onOpenChat(ev) },
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            ev.title.ifBlank { ev.sessionId },
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            ev.status,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Text(
                        listOf(ev.peer, ev.projectName, ev.model, formatShortTime(ev.timestampMs))
                            .filter { it.isNotBlank() }
                            .joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (ev.blockedReason.isNotBlank()) {
                        Text(ev.blockedReason, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                    } else if (ev.summary.isNotBlank()) {
                        Text(ev.summary, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    if (ev.sessionId.isNotBlank()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { onOpenChat(ev) }) {
                                Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Open Chat")
                            }
                            if (isBlocked || isActive) {
                                TextButton(onClick = { onQuickReply(ev) }) {
                                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Reply")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KourierInboxList(
    items: List<HarnessKourierInboxItemUi>,
    onAck: (HarnessKourierInboxItemUi) -> Unit,
    onSnooze: (HarnessKourierInboxItemUi) -> Unit,
    onArchive: (HarnessKourierInboxItemUi) -> Unit,
    onOpenChat: (HarnessKourierInboxItemUi) -> Unit,
    onReply: (HarnessKourierInboxItemUi) -> Unit,
) {
    if (items.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Inbox clear", style = MaterialTheme.typography.titleSmall)
            Text(
                "Blocked peer agents, fired reminders, schedule runs, and peer messages will arrive here and push native notifications.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(items, key = { it.id }) { item ->
            val urgent = item.priority.equals("URGENT", ignoreCase = true) || item.kind.equals("BLOCKED_AGENT", ignoreCase = true)
            val unread = item.triageState.equals("UNREAD", ignoreCase = true)
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = when {
                        urgent && unread -> MaterialTheme.colorScheme.errorContainer
                        unread -> MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    },
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            item.title.ifBlank { item.kind },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "${item.priority} · ${item.triageState}",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    Text(
                        listOf(item.peer, item.kind, formatShortTime(item.timestampMs))
                            .filter { it.isNotBlank() }
                            .joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (item.body.isNotBlank()) {
                        Text(item.body, style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (unread) {
                            TextButton(onClick = { onAck(item) }) {
                                Icon(Icons.Default.Check, contentDescription = null)
                                Spacer(Modifier.width(2.dp))
                                Text("Ack")
                            }
                        }
                        TextButton(onClick = { onSnooze(item) }) {
                            Icon(Icons.Default.Snooze, contentDescription = null)
                            Spacer(Modifier.width(2.dp))
                            Text("1h")
                        }
                        TextButton(onClick = { onArchive(item) }) {
                            Icon(Icons.Default.Delete, contentDescription = null)
                            Spacer(Modifier.width(2.dp))
                            Text("Archive")
                        }
                        if (item.sessionId.isNotBlank()) {
                            TextButton(onClick = { onOpenChat(item) }) { Text("Chat") }
                            TextButton(onClick = { onReply(item) }) { Text("Reply") }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KourierSchedulesList(
    schedules: List<HarnessKourierScheduleUi>,
    onRunNow: (HarnessKourierScheduleUi) -> Unit,
    onTogglePause: (HarnessKourierScheduleUi) -> Unit,
    onEdit: (HarnessKourierScheduleUi) -> Unit,
    onDelete: (HarnessKourierScheduleUi) -> Unit,
) {
    if (schedules.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("No reminders or recurring tasks yet.", style = MaterialTheme.typography.titleSmall)
            Text(
                "Tap + to schedule a reminder or recurring agent task on any paired peer or locally.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(schedules, key = { "${it.targetPeer}:${it.id}" }) { sched ->
            val paused = sched.status.equals("PAUSED", ignoreCase = true)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(sched.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        Text(sched.status, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                    }
                    Text(
                        listOf(
                            "Peer: ${sched.targetPeer}",
                            sched.schedule.ifBlank { sched.dueAt },
                            sched.model.takeIf { it.isNotBlank() }?.let { "Model: $it" } ?: "",
                        ).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (sched.prompt.isNotBlank()) {
                        Text(sched.prompt, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = { onRunNow(sched) }) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Text("Run Now")
                        }
                        TextButton(onClick = { onTogglePause(sched) }) {
                            Icon(if (paused) Icons.Default.PlayArrow else Icons.Default.Pause, contentDescription = null)
                            Text(if (paused) "Resume" else "Pause")
                        }
                        TextButton(onClick = { onEdit(sched) }) {
                            Icon(Icons.Default.Edit, contentDescription = null)
                            Text("Edit")
                        }
                        TextButton(onClick = { onDelete(sched) }) {
                            Icon(Icons.Default.Delete, contentDescription = null)
                            Text("Delete")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KourierScheduleEditorDialog(
    initial: HarnessKourierScheduleUi?,
    peerNames: List<String>,
    models: List<HarnessKourierModelUi>,
    onDismiss: () -> Unit,
    onSave: (Map<String, Any?>, String) -> Unit,
) {
    var title by remember { mutableStateOf(initial?.title ?: "") }
    var kind by remember { mutableStateOf(initial?.kind ?: "RECURRING_TASK") }
    var scheduleType by remember { mutableStateOf(initial?.scheduleType ?: "INTERVAL") }
    var schedule by remember { mutableStateOf(initial?.schedule?.ifBlank { "1h" } ?: "1h") }
    var dueAt by remember { mutableStateOf(initial?.dueAt ?: "") }
    var prompt by remember { mutableStateOf(initial?.prompt ?: "") }
    var targetPeer by remember { mutableStateOf(initial?.targetPeer?.ifBlank { peerNames.lastOrNull() ?: "local" } ?: (peerNames.lastOrNull() ?: "local")) }
    var model by remember { mutableStateOf(initial?.model ?: "") }
    var provider by remember { mutableStateOf(initial?.provider ?: "") }
    val previousPeer = initial?.targetPeer ?: ""

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "New Reminder / Task" else "Edit Schedule") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Run on Peer", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    peerNames.forEach { p ->
                        FilterChip(
                            selected = targetPeer == p,
                            onClick = { targetPeer = p },
                            label = { Text(p) },
                        )
                    }
                }
                Text("Type", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("REMINDER" to "Reminder", "RECURRING_TASK" to "Recurring Task").forEach { (k, label) ->
                        FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(label) })
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("INTERVAL", "CRON", "ONCE").forEach { t ->
                        FilterChip(selected = scheduleType == t, onClick = { scheduleType = t }, label = { Text(t) })
                    }
                }
                if (scheduleType == "ONCE") {
                    OutlinedTextField(
                        value = dueAt,
                        onValueChange = { dueAt = it },
                        label = { Text("Due At (ISO-8601, e.g. 2026-12-30T09:00:00Z)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = schedule,
                        onValueChange = { schedule = it },
                        label = { Text(if (scheduleType == "CRON") "Cron (e.g. 0 9 * * *)" else "Interval (e.g. 30m, 2h, 1d)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("Model (optional — leave blank for peer default)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (models.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        models.take(8).forEach { m ->
                            AssistChip(
                                onClick = {
                                    model = m.model.ifBlank { m.id }
                                    provider = m.provider
                                    if (m.peer.isNotBlank() && peerNames.contains(m.peer)) {
                                        targetPeer = m.peer
                                    }
                                },
                                label = { Text(m.name.take(24), maxLines = 1) },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("Prompt / reminder body") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 84.dp),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val payload = linkedMapOf<String, Any?>(
                        "id" to initial?.id,
                        "peer" to targetPeer,
                        "targetPeer" to targetPeer,
                        "title" to title.trim(),
                        "kind" to kind,
                        "scheduleType" to scheduleType,
                        "schedule" to if (scheduleType == "ONCE") null else schedule.trim(),
                        "dueAt" to if (scheduleType == "ONCE") dueAt.trim() else null,
                        "timezone" to TimeZone.getDefault().id,
                        "prompt" to prompt.trim(),
                        "actionMode" to if (kind == "RECURRING_TASK") "RUN_PROMPT" else "NOTIFY_INBOX",
                        "model" to model.trim().takeIf { it.isNotEmpty() },
                        "provider" to provider.trim().takeIf { it.isNotEmpty() },
                    )
                    onSave(payload, previousPeer)
                },
                enabled = title.isNotBlank(),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun formatShortTime(tsMs: Long): String {
    if (tsMs <= 0L) return ""
    return SimpleDateFormat("MMM d HH:mm", Locale.getDefault()).format(Date(tsMs))
}
