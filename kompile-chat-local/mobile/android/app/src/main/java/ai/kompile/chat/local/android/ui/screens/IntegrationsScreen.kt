package ai.kompile.chat.local.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IntegrationsScreen(
    harnessVm: HarnessViewModel,
    onBack: () -> Unit,
) {
    val providers by harnessVm.integrationProviders.collectAsState()
    val vaults by harnessVm.obsidianVaults.collectAsState()
    val erps by harnessVm.erpConnections.collectAsState()
    val output by harnessVm.integrationsOutput.collectAsState()

    var tab by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { harnessVm.refreshIntegrations() }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("Integrations & NoteSync") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { harnessVm.refreshIntegrations() }) {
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
            TabRow(selectedTabIndex = tab) {
                listOf("Providers", "Obsidian", "ERP").forEachIndexed { idx, label ->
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
                        var clientProvider by remember { mutableStateOf("google") }
                        var clientId by remember { mutableStateOf("") }
                        var clientSecret by remember { mutableStateOf("") }
                        var staticToken by remember { mutableStateOf("") }

                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("OAuth App Registration & Static Tokens", style = MaterialTheme.typography.titleSmall)
                                OutlinedTextField(value = clientProvider, onValueChange = { clientProvider = it }, label = { Text("Provider ID (google, notion, slack, github, atlassian...)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                OutlinedTextField(value = clientId, onValueChange = { clientId = it }, label = { Text("OAuth Client ID") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                OutlinedTextField(value = clientSecret, onValueChange = { clientSecret = it }, label = { Text("OAuth Client Secret") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        if (clientProvider.isNotBlank() && clientId.isNotBlank()) {
                                            harnessVm.saveOAuthClient(clientProvider.trim(), clientId.trim(), clientSecret.trim())
                                            clientSecret = ""
                                        }
                                    }) { Text("Save OAuth App") }
                                    OutlinedButton(onClick = {
                                        harnessVm.runIntegrationAction("status")
                                    }) { Text("Check Readiness") }
                                }
                                OutlinedTextField(value = staticToken, onValueChange = { staticToken = it }, label = { Text("Static Token / Secret (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                OutlinedButton(onClick = {
                                    if (clientProvider.isNotBlank() && staticToken.isNotBlank()) {
                                        harnessVm.saveApiKey(clientProvider.trim(), staticToken.trim())
                                        staticToken = ""
                                        harnessVm.refreshIntegrations()
                                    }
                                }) { Text("Save Static Token") }
                            }
                        }

                        providers.forEach { p ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("${p.label} (${if (p.connected) "Connected" else "Not connected"})", style = MaterialTheme.typography.titleSmall)
                                    if (p.statusText.isNotBlank()) Text(p.statusText, style = MaterialTheme.typography.bodySmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (p.supportsOAuth) {
                                            OutlinedButton(onClick = { harnessVm.startOAuthLogin(p.id) }) { Text("OAuth Sign-In") }
                                        }
                                        TextButton(onClick = { harnessVm.runIntegrationAction("oauth_guide", mapOf("provider" to p.id)) }) { Text("Setup Guide") }
                                    }
                                }
                            }
                        }
                    }

                    1 -> {
                        var vName by remember { mutableStateOf("") }
                        var vPath by remember { mutableStateOf("") }
                        var vRest by remember { mutableStateOf("") }
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Add / Update Obsidian Vault", style = MaterialTheme.typography.titleSmall)
                                OutlinedTextField(value = vName, onValueChange = { vName = it }, label = { Text("Vault name") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                OutlinedTextField(value = vPath, onValueChange = { vPath = it }, label = { Text("Vault directory path") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                OutlinedTextField(value = vRest, onValueChange = { vRest = it }, label = { Text("Local REST API URL (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                Button(onClick = {
                                    if (vName.isNotBlank() && vPath.isNotBlank()) {
                                        harnessVm.saveObsidianVault(vName.trim(), vPath.trim(), vRest.trim())
                                        vName = ""; vPath = ""; vRest = ""
                                    }
                                }) { Text("Save Vault") }
                            }
                        }
                        vaults.forEach { v ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(modifier = Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(v.name, style = MaterialTheme.typography.titleSmall)
                                        Text(v.path, style = MaterialTheme.typography.bodySmall)
                                    }
                                    TextButton(onClick = { harnessVm.removeObsidianVault(v.name) }) { Text("Remove") }
                                }
                            }
                        }
                    }

                    2 -> {
                        var eName by remember { mutableStateOf("") }
                        var eType by remember { mutableStateOf("odoo") }
                        var eUrl by remember { mutableStateOf("") }
                        var eToken by remember { mutableStateOf("") }
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Add / Update ERP Connection", style = MaterialTheme.typography.titleSmall)
                                OutlinedTextField(value = eName, onValueChange = { eName = it }, label = { Text("Connection name") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                OutlinedTextField(value = eType, onValueChange = { eType = it }, label = { Text("ERP type (odoo, erpnext, netsuite, sap)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                OutlinedTextField(value = eUrl, onValueChange = { eUrl = it }, label = { Text("Base URL") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                OutlinedTextField(value = eToken, onValueChange = { eToken = it }, label = { Text("API Token") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                                Button(onClick = {
                                    if (eName.isNotBlank() && eUrl.isNotBlank()) {
                                        harnessVm.saveErpConnection(eName.trim(), eType.trim(), eUrl.trim(), eToken.trim())
                                        eName = ""; eUrl = ""; eToken = ""
                                    }
                                }) { Text("Save ERP") }
                            }
                        }
                        erps.forEach { e ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(modifier = Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("${e.name} (${e.type})", style = MaterialTheme.typography.titleSmall)
                                        Text(e.baseUrl, style = MaterialTheme.typography.bodySmall)
                                    }
                                    TextButton(onClick = { harnessVm.removeErpConnection(e.name) }) { Text("Remove") }
                                }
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
}
