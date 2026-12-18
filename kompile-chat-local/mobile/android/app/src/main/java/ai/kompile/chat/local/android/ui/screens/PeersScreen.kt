package ai.kompile.chat.local.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PeersScreen(
    harnessVm: HarnessViewModel,
    onUsePeerModels: () -> Unit,
) {
    val peers by harnessVm.peers.collectAsState()
    val discovered by harnessVm.discoveredPeers.collectAsState()
    val peerOutput by harnessVm.peerOutput.collectAsState()
    val busy by harnessVm.busy.collectAsState()
    val statusBanner by harnessVm.statusBanner.collectAsState()
    val errorBanner by harnessVm.errorBanner.collectAsState()

    var peerName by remember { mutableStateOf("") }
    var peerAddress by remember { mutableStateOf("") }
    var peerFingerprint by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }

    Scaffold(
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

            // Quick Actions: Identity + LAN Discovery + Peer Models
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("TLS Peer Mesh", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Pair encrypted Kompile CLI peers over pinned TLS to sync memories, skills, roles, transcripts, and run models hosted on your desktop/workstation.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { harnessVm.discoverLanPeers() }, enabled = !busy) {
                                Icon(Icons.Default.WifiFind, contentDescription = null)
                                Spacer(Modifier.padding(2.dp))
                                Text("Scan LAN")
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
                        Text("Pair Peer Manually", style = MaterialTheme.typography.titleSmall)
                        OutlinedTextField(
                            value = peerName,
                            onValueChange = { peerName = it },
                            label = { Text("Peer name (e.g. workstation)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = peerAddress,
                            onValueChange = { peerAddress = it },
                            label = { Text("Address (e.g. tls://192.168.1.50:7337)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = peerFingerprint,
                            onValueChange = { peerFingerprint = it },
                            label = { Text("SHA-256 fingerprint (optional if LAN broadcast enabled)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = {
                                harnessVm.addPeer(peerName, peerAddress, peerFingerprint)
                                peerName = ""
                                peerAddress = ""
                                peerFingerprint = ""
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
                                modifier = Modifier.weight(1f),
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
}
