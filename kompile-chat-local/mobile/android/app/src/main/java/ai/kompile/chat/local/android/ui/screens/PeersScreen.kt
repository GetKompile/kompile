package ai.kompile.chat.local.android.ui.screens

import android.content.Intent
import android.graphics.BitmapFactory
import android.provider.Settings
import android.text.format.DateUtils
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.kompile.chat.local.android.harness.HarnessPeerChatSummaryUi
import ai.kompile.chat.local.android.harness.HarnessPeerChatTranscriptUi
import ai.kompile.chat.local.android.harness.HarnessPeerChatTurnUi
import ai.kompile.chat.local.android.harness.HarnessPeerComputerResultUi
import ai.kompile.chat.local.android.phone.KompilePhoneAccessibilityService
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PeersScreen(
    harnessVm: HarnessViewModel,
    onUsePeerModels: () -> Unit,
    onOpenKourier: () -> Unit = {},
) {
    val peers by harnessVm.peers.collectAsState()
    val discovered by harnessVm.discoveredPeers.collectAsState()
    val peerOutput by harnessVm.peerOutput.collectAsState()
    val peerChats by harnessVm.peerChats.collectAsState()
    val peerChatsErrors by harnessVm.peerChatsErrors.collectAsState()
    val peerChatsFilterPeer by harnessVm.peerChatsFilterPeer.collectAsState()
    val peerChatsLoading by harnessVm.peerChatsLoading.collectAsState()
    val activePeerChat by harnessVm.activePeerChat.collectAsState()
    val peerChatLoading by harnessVm.peerChatLoading.collectAsState()
    val peerChatError by harnessVm.peerChatError.collectAsState()
    val remoteComputerPeer by harnessVm.remoteComputerPeer.collectAsState()
    val remoteComputer by harnessVm.remoteComputer.collectAsState()
    val remoteComputerLoading by harnessVm.remoteComputerLoading.collectAsState()
    val context = LocalContext.current
    val busy by harnessVm.busy.collectAsState()
    val statusBanner by harnessVm.statusBanner.collectAsState()
    val errorBanner by harnessVm.errorBanner.collectAsState()

    var peerName by remember { mutableStateOf("") }
    var peerAddress by remember { mutableStateOf("") }
    var peerFingerprint by remember { mutableStateOf("") }
    var peerToken by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }
    var peerChatQuery by remember { mutableStateOf("") }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Kompile Peers") },
                actions = {
                    IconButton(onClick = { harnessVm.refreshPeers() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh peers")
                    }
                },
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!statusBanner.isNullOrBlank()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(statusBanner.orEmpty(), modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (!errorBanner.isNullOrBlank()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(errorBanner.orEmpty(), modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // Quick Actions: Identity + LAN Discovery + Peer Models + Peer Chats
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("TLS Peer Mesh", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Pair encrypted Kompile CLI peers over pinned TLS to sync memories, skills, roles, transcripts, browse remote peer chats, and run models hosted on your desktop/workstation.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { harnessVm.discoverLanPeers() }, enabled = !busy) {
                                Icon(Icons.Default.WifiFind, contentDescription = null)
                                Spacer(Modifier.padding(2.dp))
                                Text("Scan LAN")
                            }
                            OutlinedButton(
                                onClick = { harnessVm.loadPeerChats("all", peerChatQuery) },
                                enabled = !busy && !peerChatsLoading,
                            ) {
                                Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null)
                                Spacer(Modifier.padding(2.dp))
                                Text("Browse Peer Chats")
                            }
                            OutlinedButton(
                                onClick = onOpenKourier,
                                enabled = !busy,
                            ) {
                                Text("Kourier Feed & Alerts")
                            }
                            OutlinedButton(onClick = { harnessVm.initPeerIdentity() }, enabled = !busy) {
                                Text("Init TLS Identity")
                            }
                            OutlinedButton(onClick = { harnessVm.listPeerModels() }, enabled = !busy) {
                                Text("Probe Peer Models")
                            }
                        }
                    }
                }
            }

            // LAN Discovered Peers
            if (discovered.isNotEmpty()) {
                item {
                    Text("Discovered on LAN (${discovered.size})", style = MaterialTheme.typography.titleSmall)
                }
                items(discovered, key = { it.address }) { d ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            Modifier.padding(12.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(d.suggestedName, style = MaterialTheme.typography.titleSmall)
                                Text(d.address, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                            Button(onClick = {
                                harnessVm.addPeer(d.suggestedName, d.address, d.fingerprint)
                            }) { Text("Pair") }
                        }
                    }
                }
            }

            // Manual Peer Pairing
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Pair Peer Manually (Tailscale / LAN)", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Enter a Tailscale MagicDNS hostname (e.g. fedora.tail883e56.ts.net:7337) or Tailscale/LAN IP (100.x.y.z:7337). Leave fingerprint & token blank if your peer has discovery enabled.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = peerName,
                            onValueChange = { peerName = it },
                            label = { Text("Peer name (e.g. workstation)") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp),
                        )
                        OutlinedTextField(
                            value = peerAddress,
                            onValueChange = { peerAddress = it },
                            label = { Text("Tailscale host or IP (e.g. fedora.tail883e56.ts.net:7337)") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp),
                        )
                        OutlinedTextField(
                            value = peerFingerprint,
                            onValueChange = { peerFingerprint = it },
                            label = { Text("SHA-256 fingerprint (optional if peer is discoverable)") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp),
                        )
                        OutlinedTextField(
                            value = peerToken,
                            onValueChange = { peerToken = it },
                            label = { Text("Pairing token (optional if peer is discoverable)") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp),
                        )
                        Button(
                            onClick = {
                                harnessVm.addPeer(peerName, peerAddress, peerFingerprint, token = peerToken)
                                peerName = ""
                                peerAddress = ""
                                peerFingerprint = ""
                                peerToken = ""
                            },
                            enabled = peerName.isNotBlank() && !busy,
                        ) { Text("Add & Pair Peer") }
                    }
                }
            }

            // Paired Peers List
            item {
                Text("Paired Peers (${peers.size})", style = MaterialTheme.typography.titleSmall)
            }
            if (peers.isEmpty()) {
                item {
                    Text(
                        "No peers paired yet. Start `kompile peer listen --bind 0.0.0.0 --port 7337 --allow-models --yes` on your desktop and tap Scan LAN.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(peers, key = { it.name }) { peer ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Default.Devices, contentDescription = null)
                                Column(Modifier.weight(1f)) {
                                    Text(peer.name, style = MaterialTheme.typography.titleSmall)
                                    Text(peer.address, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                }
                            }
                            if (peer.fingerprint.isNotBlank()) {
                                Text(
                                    "SHA-256: ${peer.fingerprint.take(24)}…",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Button(onClick = { harnessVm.syncPeer(peer.name, apply = true) }, enabled = !busy) {
                                    Icon(Icons.Default.Sync, contentDescription = null)
                                    Spacer(Modifier.padding(2.dp))
                                    Text("Sync Now")
                                }
                                OutlinedButton(
                                    onClick = { harnessVm.loadPeerChats(peer.name, peerChatQuery) },
                                    enabled = !busy && !peerChatsLoading,
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null)
                                    Spacer(Modifier.padding(2.dp))
                                    Text("Chats")
                                }
                                OutlinedButton(
                                    onClick = { harnessVm.openRemoteComputer(peer.name) },
                                    enabled = !busy,
                                ) {
                                    Icon(Icons.Default.DesktopWindows, contentDescription = null)
                                    Spacer(Modifier.padding(2.dp))
                                    Text("Remote Screen")
                                }
                                OutlinedButton(onClick = { harnessVm.syncPeer(peer.name, apply = false) }, enabled = !busy) {
                                    Text("Preview Sync")
                                }
                                OutlinedButton(onClick = {
                                    harnessVm.selectRoute("kompile-peer")
                                    onUsePeerModels()
                                }) { Text("Chat via Peer") }
                                OutlinedButton(onClick = { harnessVm.runPeerAction("status", mapOf("peer" to peer.name)) }) {
                                    Text("Status")
                                }
                                OutlinedButton(onClick = { harnessVm.runPeerAction("artifacts", mapOf("peer" to peer.name)) }) {
                                    Text("Artifacts")
                                }
                                OutlinedButton(onClick = { harnessVm.runPeerAction("logs", mapOf("peer" to peer.name)) }) {
                                    Text("Peer Logs")
                                }
                                OutlinedButton(onClick = { harnessVm.runPeerAction("agents", mapOf("peer" to peer.name)) }) {
                                    Text("Agents")
                                }
                                OutlinedButton(onClick = { harnessVm.runPeerAction("inbox") }) {
                                    Text("Inbox")
                                }
                                TextButton(onClick = { harnessVm.removePeer(peer.name) }) {
                                    Text("Remove")
                                }
                            }
                        }
                    }
                }
            }

            // On-Device Android Phone Control (Opt-In AccessibilityService)
            item {
                val phoneControlConnected = KompilePhoneAccessibilityService.isConnected()
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Icons.Default.PhoneAndroid, contentDescription = null)
                                Text("On-Device Phone Control", style = MaterialTheme.typography.titleSmall)
                            }
                            AssistChip(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                },
                                label = { Text(if (phoneControlConnected) "Enabled" else "Off (Opt-In)") },
                            )
                        }
                        Text(
                            if (phoneControlConnected) {
                                "Kompile Phone Control AccessibilityService is active. Agents can use the on-device 'phone' tool (snapshot, tap, swipe, type, takeover)."
                            } else {
                                "Disabled by default. Enable 'Kompile Phone Control' in Android Accessibility Settings to let agents automate apps directly on this device."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            },
                        ) {
                            Text("Open Accessibility Settings")
                        }
                    }
                }
            }

            // Peer Chats Browser
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Peer Chats (${peerChats.size})", style = MaterialTheme.typography.titleSmall)
                            if (peerChatsLoading || peerChatLoading) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                IconButton(
                                    onClick = { harnessVm.loadPeerChats(peerChatsFilterPeer, peerChatQuery) },
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = "Refresh peer chats")
                                }
                            }
                        }

                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            FilterChip(
                                selected = peerChatsFilterPeer.equals("all", ignoreCase = true),
                                onClick = { harnessVm.loadPeerChats("all", peerChatQuery) },
                                label = { Text("All Peers") },
                            )
                            peers.filter { !it.selfPeer }.forEach { peer ->
                                FilterChip(
                                    selected = peerChatsFilterPeer == peer.name,
                                    onClick = { harnessVm.loadPeerChats(peer.name, peerChatQuery) },
                                    label = { Text(peer.name) },
                                )
                            }
                        }

                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = peerChatQuery,
                                onValueChange = { peerChatQuery = it },
                                label = { Text("Filter peer chats by title or project") },
                                singleLine = true,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 56.dp),
                            )
                            IconButton(
                                onClick = { harnessVm.loadPeerChats(peerChatsFilterPeer, peerChatQuery) },
                                enabled = !peerChatsLoading,
                            ) {
                                Icon(Icons.Default.Search, contentDescription = "Filter peer chats")
                            }
                        }

                        if (peerChatsErrors.isNotEmpty()) {
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    peerChatsErrors.forEach { err ->
                                        Text(
                                            err,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                        )
                                    }
                                }
                            }
                        }

                        if (peerChats.isEmpty() && !peerChatsLoading) {
                            Text(
                                "Tap 'Browse Peer Chats' or a peer's 'Chats' button to inspect conversations across your paired peers.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if (peerChats.isNotEmpty()) {
                items(peerChats, key = { "${it.peer}::${it.source}::${it.sessionId}" }) { chat ->
                    PeerChatSummaryCard(
                        chat = chat,
                        onClick = { harnessVm.openPeerChat(chat.peer, chat.sessionId, chat.source) },
                    )
                }
            }

            // Federated Peer Search
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Federated Peer Search", style = MaterialTheme.typography.titleSmall)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                label = { Text("Search memories, transcripts, skills across peers") },
                                singleLine = true,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 56.dp),
                            )
                            IconButton(
                                onClick = { if (searchQuery.isNotBlank()) harnessVm.searchPeers(searchQuery.trim()) },
                                enabled = searchQuery.isNotBlank() && !busy,
                            ) {
                                Icon(Icons.Default.Search, contentDescription = "Search peers")
                            }
                        }
                    }
                }
            }

            if (peerOutput.isNotBlank()) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text("Peer Output", style = MaterialTheme.typography.labelMedium)
                            Spacer(Modifier.height(4.dp))
                            Text(peerOutput, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    val transcript = activePeerChat
    if (transcript != null) {
        PeerChatTranscriptDialog(
            transcript = transcript,
            loading = peerChatLoading,
            error = peerChatError,
            onRefresh = { harnessVm.refreshActivePeerChat() },
            onLoadOlder = { harnessVm.loadOlderPeerChatTurns() },
            onDismiss = { harnessVm.closePeerChat() },
        )
    }

    val activeRemotePeer = remoteComputerPeer
    if (activeRemotePeer != null) {
        PeerRemoteComputerDialog(
            peerName = activeRemotePeer,
            result = remoteComputer,
            loading = remoteComputerLoading,
            onRefresh = { harnessVm.refreshRemoteComputerScreenshot(activeRemotePeer) },
            onAction = { subAction, extra -> harnessVm.sendRemoteComputerAction(activeRemotePeer, subAction, extra) },
            onDismiss = { harnessVm.closeRemoteComputer() },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PeerChatSummaryCard(
    chat: HarnessPeerChatSummaryUi,
    onClick: () -> Unit,
) {
    val relativeTime = remember(chat.lastModifiedMillis) {
        if (chat.lastModifiedMillis > 0L) {
            DateUtils.getRelativeTimeSpanString(
                chat.lastModifiedMillis,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS,
            ).toString()
        } else {
            ""
        }
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = chat.title.ifBlank { chat.sessionId },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (chat.liveActive) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            text = "LIVE",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (chat.peer.isNotBlank()) {
                    AssistChip(onClick = onClick, label = { Text(chat.peer, style = MaterialTheme.typography.labelSmall) })
                }
                AssistChip(
                    onClick = onClick,
                    label = { Text(chat.sourceDisplayName.ifBlank { chat.source }, style = MaterialTheme.typography.labelSmall) },
                )
                if (chat.projectName.isNotBlank()) {
                    AssistChip(onClick = onClick, label = { Text(chat.projectName, style = MaterialTheme.typography.labelSmall) })
                }
            }
            val metaParts = buildList {
                if (chat.model.isNotBlank()) add(chat.model)
                add("${chat.messageCount} turn${if (chat.messageCount == 1) "" else "s"}")
                if (relativeTime.isNotBlank()) add(relativeTime)
            }
            Text(
                text = metaParts.joinToString(" • "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeerChatTranscriptDialog(
    transcript: HarnessPeerChatTranscriptUi,
    loading: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onLoadOlder: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = transcript.title.ifBlank { transcript.sessionId },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            val subtitle = buildList {
                                if (transcript.peer.isNotBlank()) add(transcript.peer)
                                add(transcript.sourceDisplayName.ifBlank { transcript.source })
                                if (transcript.projectName.isNotBlank()) add(transcript.projectName)
                                if (transcript.model.isNotBlank()) add(transcript.model)
                                if (transcript.externallyActive) add("LIVE")
                            }.joinToString(" • ")
                            Text(
                                text = subtitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "Close peer chat")
                        }
                    },
                    actions = {
                        if (loading) {
                            CircularProgressIndicator(
                                modifier = Modifier.padding(end = 12.dp).size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            IconButton(onClick = onRefresh) {
                                Icon(Icons.Default.Refresh, contentDescription = "Refresh peer chat")
                            }
                        }
                    },
                )
            }
        ) { padding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!error.isNullOrBlank()) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = error,
                                modifier = Modifier.padding(10.dp),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }

                if (transcript.hasMore && transcript.nextBefore != null) {
                    item {
                        OutlinedButton(
                            onClick = onLoadOlder,
                            enabled = !loading,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Load older messages (${transcript.startIndex} earlier)")
                        }
                    }
                }

                if (transcript.turns.isEmpty() && !loading) {
                    item {
                        Text(
                            text = "No messages recorded in this peer chat yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    }
                } else {
                    itemsIndexed(
                        items = transcript.turns,
                        key = { index, turn -> "${transcript.startIndex + index}-${turn.role}-${turn.timestamp}" },
                    ) { _, turn ->
                        PeerChatTurnCard(turn = turn)
                    }
                }

                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}

@Composable
private fun PeerChatTurnCard(turn: HarnessPeerChatTurnUi) {
    val isUser = turn.role.equals("user", ignoreCase = true)
    var showThinking by remember { mutableStateOf(false) }
    var showTools by remember { mutableStateOf(false) }

    val containerColor = when {
        isUser -> MaterialTheme.colorScheme.primaryContainer
        turn.role.equals("system", ignoreCase = true) -> MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = when {
        isUser -> MaterialTheme.colorScheme.onPrimaryContainer
        turn.role.equals("system", ignoreCase = true) -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = turn.role.replaceFirstChar { it.uppercase() } + if (turn.streaming) " (streaming)" else "",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                )
                if (turn.timestamp.isNotBlank()) {
                    Text(
                        text = turn.timestamp.take(19).replace('T', ' '),
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.75f),
                    )
                }
            }

            if (turn.thinking.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showThinking = !showThinking },
                ) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Thinking", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
                            Icon(
                                imageVector = if (showThinking) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = if (showThinking) "Collapse thinking" else "Expand thinking",
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        if (showThinking) {
                            SelectionContainer {
                                Text(
                                    text = turn.thinking,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (turn.content.isNotBlank()) {
                SelectionContainer {
                    Text(
                        text = turn.content,
                        style = MaterialTheme.typography.bodyMedium,
                        color = contentColor,
                    )
                }
            }

            if (turn.toolUses.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showTools = !showTools },
                ) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${turn.toolUses.size} tool call${if (turn.toolUses.size == 1) "" else "s"}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                            )
                            Icon(
                                imageVector = if (showTools) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = if (showTools) "Collapse tool calls" else "Expand tool calls",
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        if (showTools) {
                            turn.toolUses.forEach { tc ->
                                val label = tc.displayName.ifBlank { tc.toolName.ifBlank { tc.tool.ifBlank { "tool" } } }
                                val statusSuffix = when {
                                    tc.ok == false -> " [ERR]"
                                    tc.ok == true -> " [OK]"
                                    tc.status.isNotBlank() -> " [${tc.status}]"
                                    else -> ""
                                }
                                Text(
                                    text = "• $label$statusSuffix",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                                if (tc.error.isNotBlank()) {
                                    Text(
                                        text = tc.error,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                } else if (tc.preview.isNotBlank()) {
                                    Text(
                                        text = tc.preview,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PeerRemoteComputerDialog(
    peerName: String,
    result: HarnessPeerComputerResultUi?,
    loading: Boolean,
    onRefresh: () -> Unit,
    onAction: (String, Map<String, Any?>) -> Unit,
    onDismiss: () -> Unit,
) {
    var controlEnabled by remember { mutableStateOf(false) }
    var autoRefresh by remember { mutableStateOf(false) }
    var typeInput by remember { mutableStateOf("") }

    LaunchedEffect(autoRefresh, peerName) {
        while (autoRefresh) {
            delay(2000L)
            onRefresh()
        }
    }

    val decodedBitmap = remember(result?.imageDataUrl) {
        val b64 = result?.imageBase64.orEmpty()
        if (b64.isBlank()) {
            null
        } else {
            runCatching {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                if (controlEnabled) {
                    Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = typeInput,
                                    onValueChange = { typeInput = it },
                                    label = { Text("Type text on $peerName") },
                                    singleLine = true,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 56.dp),
                                )
                                Button(
                                    onClick = {
                                        val text = typeInput
                                        if (text.isNotEmpty()) {
                                            typeInput = ""
                                            onAction("type", mapOf("text" to text))
                                        }
                                    },
                                    enabled = !loading && typeInput.isNotEmpty(),
                                ) {
                                    Text("Type")
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(onClick = { onAction("key", mapOf("key" to "Return")) }, enabled = !loading) { Text("Enter") }
                                OutlinedButton(onClick = { onAction("key", mapOf("key" to "Tab")) }, enabled = !loading) { Text("Tab") }
                                OutlinedButton(onClick = { onAction("key", mapOf("key" to "Escape")) }, enabled = !loading) { Text("Esc") }
                                OutlinedButton(onClick = { onAction("key", mapOf("key" to "BackSpace")) }, enabled = !loading) { Text("Backspace") }
                                OutlinedButton(onClick = { onAction("scroll", mapOf("delta_y" to -3)) }, enabled = !loading) { Text("Scroll Up") }
                                OutlinedButton(onClick = { onAction("scroll", mapOf("delta_y" to 3)) }, enabled = !loading) { Text("Scroll Down") }
                            }
                        }
                    }
                }
            },
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("Remote Screen — $peerName", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val meta = buildList {
                                result?.backend?.takeIf(String::isNotBlank)?.let { add(it) }
                                if ((result?.screenWidth ?: 0) > 0 && (result?.screenHeight ?: 0) > 0) {
                                    add("${result?.screenWidth}×${result?.screenHeight}")
                                }
                                if (result?.sandboxed == true) add("sandbox")
                            }.joinToString(" • ")
                            if (meta.isNotBlank()) {
                                Text(
                                    text = meta,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "Close remote screen")
                        }
                    },
                    actions = {
                        if (loading) {
                            CircularProgressIndicator(
                                modifier = Modifier.padding(end = 12.dp).size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            IconButton(onClick = onRefresh) {
                                Icon(Icons.Default.Refresh, contentDescription = "Capture screenshot")
                            }
                        }
                    },
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(12.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (result != null && !result.ok && result.error.isNotBlank()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = result.error,
                            modifier = Modifier.padding(10.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(checked = controlEnabled, onCheckedChange = { controlEnabled = it })
                        Text(if (controlEnabled) "Tap to Click ON" else "View Only", style = MaterialTheme.typography.labelMedium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(checked = autoRefresh, onCheckedChange = { autoRefresh = it })
                        Text("Auto (2s)", style = MaterialTheme.typography.labelMedium)
                    }
                }

                Surface(
                    tonalElevation = 2.dp,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (decodedBitmap != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 180.dp, max = 420.dp)
                                .pointerInput(controlEnabled, peerName) {
                                    detectTapGestures { offset ->
                                        if (controlEnabled && size.width > 0 && size.height > 0) {
                                            val nx = ((offset.x / size.width.toFloat()) * 1000f).roundToInt().coerceIn(0, 1000)
                                            val ny = ((offset.y / size.height.toFloat()) * 1000f).roundToInt().coerceIn(0, 1000)
                                            onAction("click", mapOf("x" to nx, "y" to ny, "coord_mode" to "normalized-1000"))
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                bitmap = decodedBitmap,
                                contentDescription = "Remote desktop screen for $peerName",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier.fillMaxWidth().height(200.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (loading) "Capturing remote screen…" else "Tap Refresh to capture $peerName's screen.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}
