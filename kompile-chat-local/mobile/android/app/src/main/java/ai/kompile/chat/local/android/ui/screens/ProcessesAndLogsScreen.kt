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
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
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
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProcessesAndLogsScreen(
    harnessVm: HarnessViewModel,
    onBack: () -> Unit,
    onOpenRemoteTerminal: () -> Unit,
) {
    val todos by harnessVm.todos.collectAsState()
    val progressOutput by harnessVm.progressOutput.collectAsState()
    val timelineOutput by harnessVm.timelineOutput.collectAsState()
    val subagentsOutput by harnessVm.subagentsOutput.collectAsState()
    val logs by harnessVm.logs.collectAsState()
    val selectedLogContent by harnessVm.selectedLogContent.collectAsState()
    val peers by harnessVm.peers.collectAsState()
    val remoteProcesses by harnessVm.remoteProcesses.collectAsState()
    val remoteProcessOutput by harnessVm.remoteProcessOutput.collectAsState()
    val remoteCompanions by harnessVm.remoteCompanions.collectAsState()

    var tab by remember { mutableIntStateOf(0) }
    var selectedPeer by remember(peers) { mutableStateOf(peers.firstOrNull()?.name ?: "") }
    val tabs = listOf("Tasks & Timeline", "Subagents", "Logs", "Remote Host", "Companions")

    LaunchedEffect(Unit) { harnessVm.refreshTasksSubagentsAndLogs() }
    LaunchedEffect(selectedPeer) {
        if (selectedPeer.isNotBlank()) harnessVm.refreshRemotePeerHost(selectedPeer)
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("Processes, Tasks & Logs") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        harnessVm.refreshTasksSubagentsAndLogs()
                        if (selectedPeer.isNotBlank()) harnessVm.refreshRemotePeerHost(selectedPeer)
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
        ) {
            ScrollableTabRow(selectedTabIndex = tab, edgePadding = 8.dp) {
                tabs.forEachIndexed { idx, label ->
                    Tab(selected = tab == idx, onClick = { tab = idx }, text = { Text(label) })
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (tab) {
                    0 -> {
                        Text("Session Todos (${todos.size})", style = MaterialTheme.typography.titleSmall)
                        todos.forEach { todo ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(todo.subject, style = MaterialTheme.typography.bodyMedium)
                                        Text("${todo.status} · ${todo.priority}", style = MaterialTheme.typography.labelSmall)
                                    }
                                    Row {
                                        TextButton(onClick = { harnessVm.editTodo("done ${todo.id}") }) { Text("Done") }
                                        TextButton(onClick = { harnessVm.editTodo("cancel ${todo.id}") }) { Text("Cancel") }
                                    }
                                }
                            }
                        }
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Progress Reports", style = MaterialTheme.typography.titleSmall)
                                Text(progressOutput.ifBlank { "No progress reports." }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Activity Timeline", style = MaterialTheme.typography.titleSmall)
                                Text(timelineOutput.ifBlank { "No timeline events." }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }

                    1 -> {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Durable Subagents", style = MaterialTheme.typography.titleSmall)
                                Text(subagentsOutput.ifBlank { "No saved durable subagents." }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                        var resumeId by remember { mutableStateOf("") }
                        var resumePrompt by remember { mutableStateOf("Continue from where you left off.") }
                        OutlinedTextField(value = resumeId, onValueChange = { resumeId = it }, label = { Text("Subagent session ID") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        OutlinedTextField(value = resumePrompt, onValueChange = { resumePrompt = it }, label = { Text("Resume prompt") }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        Button(
                            onClick = { if (resumeId.isNotBlank()) harnessVm.resumeSubagent(resumeId.trim(), resumePrompt) },
                            enabled = resumeId.isNotBlank(),
                        ) { Text("Resume Subagent") }
                    }

                    2 -> {
                        Text("Mobile & Harness Logs (${logs.size})", style = MaterialTheme.typography.titleSmall)
                        var searchQ by remember { mutableStateOf("") }
                        OutlinedTextField(value = searchQ, onValueChange = { searchQ = it }, label = { Text("Filter / Search inside log") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        logs.forEach { log ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(log.name, style = MaterialTheme.typography.bodyMedium)
                                        Text("${log.scope} · ${log.sizeBytes} B", style = MaterialTheme.typography.labelSmall)
                                    }
                                    OutlinedButton(onClick = {
                                        harnessVm.readLog(log.logId, if (searchQ.isBlank()) "tail" else "search", searchQ)
                                    }) { Text("Inspect") }
                                }
                            }
                        }
                        if (selectedLogContent.isNotBlank()) {
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Text(selectedLogContent, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }

                    3 -> {
                        Text("Paired Desktop Host Processes", style = MaterialTheme.typography.titleSmall)
                        if (peers.isEmpty()) {
                            Text("Pair a desktop Kompile peer (started with --allow-host-control) to manage remote host processes and terminal sessions.")
                        } else {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                peers.forEach { p ->
                                    FilterChip(
                                        selected = selectedPeer == p.name,
                                        onClick = { selectedPeer = p.name },
                                        label = { Text(p.name) },
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { harnessVm.refreshRemotePeerHost(selectedPeer) }) { Text("Refresh Host") }
                                Button(onClick = onOpenRemoteTerminal) { Text("Open Remote Terminal") }
                            }
                            remoteProcesses.forEach { proc ->
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("${proc.processId} (${proc.state} · PID ${proc.pid})", style = MaterialTheme.typography.titleSmall)
                                        Text(proc.command, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(onClick = { harnessVm.readRemoteProcessOutput(selectedPeer, proc.processId) }) { Text("Output") }
                                            if (proc.state == "running") {
                                                TextButton(onClick = { harnessVm.killRemoteProcess(selectedPeer, proc.processId) }) { Text("Kill") }
                                            }
                                        }
                                    }
                                }
                            }
                            if (remoteProcessOutput.isNotBlank()) {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    Text(remoteProcessOutput, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                }
                            }
                        }
                    }

                    4 -> {
                        Text("Desktop Companion Modules (via Paired Peer)", style = MaterialTheme.typography.titleSmall)
                        if (peers.isEmpty()) {
                            Text("On-device local Knowledge Graph reasoning is built-in. Pair a desktop peer with --allow-host-control to detect and launch desktop Contextual Intelligence or Coding Tools.")
                        } else {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                peers.forEach { p ->
                                    FilterChip(selected = selectedPeer == p.name, onClick = { selectedPeer = p.name }, label = { Text(p.name) })
                                }
                            }
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("Contextual Intelligence: ${if (remoteCompanions.contextualIntelligenceRunning) "Running (${remoteCompanions.contextualIntelligenceUrl})" else if (remoteCompanions.contextualIntelligenceInstalled) "Installed (stopped)" else "Not detected"}")
                                    Button(onClick = { harnessVm.launchRemoteCompanion(selectedPeer, "contextual-intelligence") }) {
                                        Text("Launch Contextual Intelligence")
                                    }
                                }
                            }
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("Coding Tools: ${if (remoteCompanions.codingToolsRunning) "Running (${remoteCompanions.codingToolsUrl})" else if (remoteCompanions.codingToolsInstalled) "Installed (stopped)" else "Not detected"}")
                                    Button(onClick = { harnessVm.launchRemoteCompanion(selectedPeer, "coding-tools") }) {
                                        Text("Launch Coding Tools")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
