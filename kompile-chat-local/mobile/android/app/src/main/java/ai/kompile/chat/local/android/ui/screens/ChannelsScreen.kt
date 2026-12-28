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
fun ChannelsScreen(
    harnessVm: HarnessViewModel,
    onBack: () -> Unit,
) {
    val providers by harnessVm.channelProviders.collectAsState()
    val connections by harnessVm.channelConnections.collectAsState()
    val controlPlaneUrl by harnessVm.channelControlPlaneUrl.collectAsState()
    val output by harnessVm.channelsOutput.collectAsState()

    var cpInput by remember(controlPlaneUrl) { mutableStateOf(controlPlaneUrl) }
    var name by remember { mutableStateOf("") }
    var provider by remember { mutableStateOf("telegram") }
    var botToken by remember { mutableStateOf("") }
    var defaultTarget by remember { mutableStateOf("") }
    var webhookUrl by remember { mutableStateOf("") }

    LaunchedEffect(Unit) { harnessVm.refreshChannels() }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("Chat Channels") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { harnessVm.refreshChannels() }) {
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
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Control Plane Endpoint (Optional)", style = MaterialTheme.typography.titleSmall)
                    Text("Leave blank for offline mobile channel profiles, or enter your Kompile Web Harness URL for live bot/webhook control.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = cpInput, onValueChange = { cpInput = it }, label = { Text("e.g. https://workstation.local:8081") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    OutlinedButton(onClick = { harnessVm.setChannelControlPlaneUrl(cpInput) }) { Text("Apply Control Plane") }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Connect a Channel", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        (providers.map { it.id }.ifEmpty { listOf("telegram", "discord", "slack", "whatsapp", "matrix") }).forEach { id ->
                            FilterChip(selected = provider == id, onClick = { provider = id }, label = { Text(id) })
                        }
                    }
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Connection name (e.g. ops-bot)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    OutlinedTextField(value = botToken, onValueChange = { botToken = it }, label = { Text("Bot Token / Secret (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    OutlinedTextField(value = defaultTarget, onValueChange = { defaultTarget = it }, label = { Text("Default Target / Chat ID") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    OutlinedTextField(value = webhookUrl, onValueChange = { webhookUrl = it }, label = { Text("Webhook URL (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    Button(
                        onClick = {
                            if (name.isNotBlank()) {
                                harnessVm.saveChannel(name, provider, botToken, defaultTarget, webhookUrl)
                                name = ""; botToken = ""; defaultTarget = ""; webhookUrl = ""
                            }
                        },
                        enabled = name.isNotBlank(),
                    ) { Text("Save Channel") }
                }
            }

            Text("Configured Connections (${connections.size})", style = MaterialTheme.typography.titleSmall)
            connections.forEach { conn ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("${conn.name} · ${conn.provider.uppercase()} (${conn.status})", style = MaterialTheme.typography.titleSmall)
                        if (conn.defaultTarget.isNotBlank()) Text("Target: ${conn.defaultTarget}", style = MaterialTheme.typography.bodySmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { harnessVm.toggleChannel(conn.name, !conn.enabled) }) {
                                Text(if (conn.enabled) "Disable" else "Enable")
                            }
                            OutlinedButton(onClick = { harnessVm.testChannel(conn.name, false) }) { Text("Test") }
                            OutlinedButton(onClick = { harnessVm.testChannel(conn.name, true) }) { Text("Send Test") }
                            TextButton(onClick = { harnessVm.deleteChannel(conn.name) }) { Text("Delete") }
                        }
                    }
                }
            }

            if (output.isNotBlank()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(output, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}
