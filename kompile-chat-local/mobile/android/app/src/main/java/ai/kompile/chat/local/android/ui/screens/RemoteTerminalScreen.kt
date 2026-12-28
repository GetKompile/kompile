package ai.kompile.chat.local.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RemoteTerminalScreen(
    harnessVm: HarnessViewModel,
    onBack: () -> Unit,
) {
    val peers by harnessVm.peers.collectAsState()
    val sessions by harnessVm.remoteTerminals.collectAsState()
    val transcript by harnessVm.remoteTerminalTranscript.collectAsState()

    var selectedPeer by remember(peers) { mutableStateOf(peers.firstOrNull()?.name ?: "") }
    var activeSessionId by remember { mutableStateOf("") }
    var launchCommand by remember { mutableStateOf("") }
    var stdinLine by remember { mutableStateOf("") }

    LaunchedEffect(selectedPeer) {
        if (selectedPeer.isNotBlank()) harnessVm.refreshRemotePeerHost(selectedPeer)
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("Remote Peer Terminal") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        if (selectedPeer.isNotBlank()) {
                            harnessVm.refreshRemotePeerHost(selectedPeer)
                            if (activeSessionId.isNotBlank()) harnessVm.readRemoteTerminalTranscript(selectedPeer, activeSessionId)
                        }
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                },
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (peers.isEmpty()) {
                Text("Pair a desktop Kompile peer with --allow-host-control enabled to launch remote terminal sessions.")
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    peers.forEach { p ->
                        FilterChip(selected = selectedPeer == p.name, onClick = { selectedPeer = p.name }, label = { Text(p.name) })
                    }
                }
                OutlinedTextField(
                    value = launchCommand,
                    onValueChange = { launchCommand = it },
                    label = { Text("Command (leave blank for interactive shell)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp),
                )
                Button(onClick = {
                    harnessVm.launchRemoteTerminal(selectedPeer, launchCommand.trim())
                    launchCommand = ""
                }) { Text("Launch Terminal Session") }

                Text("Active Sessions (${sessions.size})", style = MaterialTheme.typography.titleSmall)
                sessions.forEach { s ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("${s.id} · ${if (s.running) "Running" else "Exited (${s.exitCode ?: 0})"}", style = MaterialTheme.typography.titleSmall)
                            Text(s.command, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    activeSessionId = s.id
                                    harnessVm.readRemoteTerminalTranscript(selectedPeer, s.id)
                                }) { Text("Attach / Poll") }
                                if (s.running) {
                                    TextButton(onClick = { harnessVm.stopRemoteTerminal(selectedPeer, s.id, false) }) { Text("Stop") }
                                }
                                TextButton(onClick = { harnessVm.stopRemoteTerminal(selectedPeer, s.id, true) }) { Text("Remove") }
                            }
                        }
                    }
                }

                if (activeSessionId.isNotBlank()) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Transcript: $activeSessionId", style = MaterialTheme.typography.titleSmall)
                            Text(transcript.ifBlank { "(no output yet)" }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            OutlinedTextField(
                                value = stdinLine,
                                onValueChange = { stdinLine = it },
                                label = { Text("Send input to stdin") },
                                singleLine = true,
                                modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    harnessVm.sendRemoteTerminalInput(selectedPeer, activeSessionId, stdinLine)
                                    stdinLine = ""
                                }) { Text("Send") }
                                OutlinedButton(onClick = { harnessVm.readRemoteTerminalTranscript(selectedPeer, activeSessionId) }) { Text("Poll Output") }
                            }
                        }
                    }
                }
            }
        }
    }
}
