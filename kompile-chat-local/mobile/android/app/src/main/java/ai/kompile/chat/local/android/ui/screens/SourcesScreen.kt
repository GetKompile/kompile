package ai.kompile.chat.local.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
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
import androidx.compose.runtime.Composable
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
fun SourcesScreen(harnessVm: HarnessViewModel) {
    val sources by harnessVm.sources.collectAsState()
    val sourcesOutput by harnessVm.sourcesOutput.collectAsState()
    val blobStores by harnessVm.blobStores.collectAsState()
    val memoryOutput by harnessVm.memoryOutput.collectAsState()
    val skills by harnessVm.skills.collectAsState()
    val roles by harnessVm.roles.collectAsState()
    val activeRole by harnessVm.activeRole.collectAsState()
    val mcpServers by harnessVm.mcpServers.collectAsState()
    val plugins by harnessVm.plugins.collectAsState()
    val statusBanner by harnessVm.statusBanner.collectAsState()
    val errorBanner by harnessVm.errorBanner.collectAsState()

    val tabs = listOf("Sources", "Blob Stores", "Memories", "Skills & Roles", "MCP & Plugins")
    var selectedTab by remember { mutableIntStateOf(0) }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Sources & Components") },
                actions = {
                    IconButton(onClick = {
                        harnessVm.refreshSourcesAndBlobs()
                        harnessVm.refreshComponents()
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
            ScrollableTabRow(selectedTabIndex = selectedTab) {
                tabs.forEachIndexed { idx, title ->
                    Tab(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        text = { Text(title) },
                    )
                }
            }

            if (!statusBanner.isNullOrBlank()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(statusBanner.orEmpty(), modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (!errorBanner.isNullOrBlank()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(errorBanner.orEmpty(), modifier = Modifier.padding(10.dp), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
                }
            }

            when (selectedTab) {
                0 -> SourcesTab(harnessVm, sources, sourcesOutput)
                1 -> BlobStoresTab(harnessVm, blobStores)
                2 -> MemoriesTab(harnessVm, memoryOutput)
                3 -> SkillsAndRolesTab(harnessVm, skills, roles, activeRole)
                4 -> McpAndPluginsTab(harnessVm, mcpServers, plugins)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourcesTab(
    harnessVm: HarnessViewModel,
    sources: List<ai.kompile.chat.local.android.harness.HarnessSourceUi>,
    output: String,
) {
    var name by remember { mutableStateOf("") }
    var type by remember { mutableStateOf("peer") }
    var ref by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Attach Harness Source", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("peer", "blob-store", "github-releases", "local-dir").forEach { t ->
                            FilterChip(selected = type == t, onClick = { type = t }, label = { Text(t) })
                        }
                    }
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Source name") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    OutlinedTextField(
                        value = ref,
                        onValueChange = { ref = it },
                        label = { Text("Ref (peer name, blob store, owner/repo, or path)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                    )
                    Button(
                        onClick = {
                            harnessVm.addSource(name, type, ref)
                            name = ""
                            ref = ""
                        },
                        enabled = name.isNotBlank() && ref.isNotBlank(),
                    ) { Text("Attach Source") }
                }
            }
        }

        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text("Search across all sources & local") },
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 56.dp),
                )
                IconButton(onClick = { if (searchQuery.isNotBlank()) harnessVm.searchSources(searchQuery.trim()) }) {
                    Icon(Icons.Default.Search, contentDescription = "Search sources")
                }
            }
        }

        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { harnessVm.runSourceAction("discover") }) { Text("Discover Backends") }
                OutlinedButton(onClick = { harnessVm.runSourceAction("auto_attach") }) { Text("Auto-Attach") }
            }
        }

        items(sources, key = { it.name }) { s ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${s.name} (${s.type} • ${s.mode})", style = MaterialTheme.typography.titleSmall)
                    Text("Ref: ${s.ref}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { harnessVm.runSourceAction("test", mapOf("source" to s.name)) }) { Text("Test") }
                        OutlinedButton(onClick = { harnessVm.runSourceAction("items", mapOf("source" to s.name, "component" to "memories")) }) { Text("Browse") }
                        OutlinedButton(onClick = { harnessVm.pullFromSource(s.name, "memories") }) { Text("Pull Memories") }
                        OutlinedButton(onClick = { harnessVm.runSourceAction("push", mapOf("source" to s.name, "component" to "memories")) }) { Text("Push") }
                        OutlinedButton(onClick = { harnessVm.pullFromSource(s.name, "skills") }) { Text("Pull Skills") }
                        OutlinedButton(onClick = { harnessVm.pullFromSource(s.name, "roles") }) { Text("Pull Roles") }
                        TextButton(onClick = { harnessVm.removeSource(s.name) }) { Text("Remove") }
                    }
                }
            }
        }

        if (output.isNotBlank()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(output, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BlobStoresTab(
    harnessVm: HarnessViewModel,
    stores: List<ai.kompile.chat.local.android.harness.HarnessBlobStoreUi>,
) {
    var name by remember { mutableStateOf("") }
    var provider by remember { mutableStateOf("s3") }
    var endpoint by remember { mutableStateOf("") }
    var bucket by remember { mutableStateOf("") }
    var region by remember { mutableStateOf("auto") }
    var accessKey by remember { mutableStateOf("") }
    var secretKey by remember { mutableStateOf("") }
    var bearerToken by remember { mutableStateOf("") }

    LazyColumn(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Add Blob Store (S3 / R2 / MinIO / Kompile HTTP)", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("s3", "kompile-http").forEach { p ->
                            FilterChip(selected = provider == p, onClick = { provider = p }, label = { Text(p) })
                        }
                    }
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Store name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = endpoint, onValueChange = { endpoint = it }, label = { Text("Endpoint URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (provider == "s3") {
                        OutlinedTextField(value = bucket, onValueChange = { bucket = it }, label = { Text("Bucket") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = region, onValueChange = { region = it }, label = { Text("Region") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = accessKey, onValueChange = { accessKey = it }, label = { Text("Access Key") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = secretKey, onValueChange = { secretKey = it }, label = { Text("Secret Key") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    } else {
                        OutlinedTextField(value = bearerToken, onValueChange = { bearerToken = it }, label = { Text("Bearer Token") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    Button(
                        onClick = {
                            harnessVm.addBlobStore(name, provider, endpoint, bucket, region, accessKey, secretKey, bearerToken)
                            name = ""; endpoint = ""; bucket = ""; accessKey = ""; secretKey = ""; bearerToken = ""
                        },
                        enabled = name.isNotBlank() && endpoint.isNotBlank(),
                    ) { Text("Save Blob Store") }
                }
            }
        }
        items(stores, key = { it.name }) { s ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${s.name} (${s.provider})", style = MaterialTheme.typography.titleSmall)
                        Text(s.endpoint.ifBlank { s.localPath }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                    Row {
                        TextButton(onClick = { harnessVm.testBlobStore(s.name) }) { Text("Test") }
                        TextButton(onClick = { harnessVm.removeBlobStore(s.name) }) { Text("Remove") }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoriesTab(harnessVm: HarnessViewModel, memoryOutput: String) {
    var name by remember { mutableStateOf("") }
    var type by remember { mutableStateOf("user") }
    var description by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }

    LazyColumn(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Save Persistent Memory", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("user", "feedback", "project", "reference").forEach { t ->
                            FilterChip(selected = type == t, onClick = { type = t }, label = { Text(t) })
                        }
                    }
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Memory slug (e.g. concise-style)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    OutlinedTextField(value = description, onValueChange = { description = it }, label = { Text("Short description") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    OutlinedTextField(value = content, onValueChange = { content = it }, label = { Text("Memory content") }, minLines = 3, modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp))
                    Button(
                        onClick = {
                            harnessVm.saveMemory(name, type, description, content)
                            name = ""; description = ""; content = ""
                        },
                        enabled = name.isNotBlank() && content.isNotBlank(),
                    ) { Text("Save Memory") }
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Stored Memories", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        memoryOutput.ifBlank { "No memories saved yet." },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SkillsAndRolesTab(
    harnessVm: HarnessViewModel,
    skills: List<ai.kompile.chat.local.android.harness.HarnessSkillUi>,
    roles: List<ai.kompile.chat.local.android.harness.HarnessRoleUi>,
    activeRole: String,
) {
    var skillName by remember { mutableStateOf("") }
    var skillDesc by remember { mutableStateOf("") }
    var skillBody by remember { mutableStateOf("") }

    LazyColumn(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Active Role: ${activeRole.ifBlank { "None (default)" }}", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        FilterChip(selected = activeRole.isBlank(), onClick = { harnessVm.setActiveRole(null) }, label = { Text("Default") })
                        roles.forEach { r ->
                            FilterChip(
                                selected = r.active,
                                onClick = { harnessVm.setActiveRole(r.name) },
                                label = { Text(r.displayName) },
                            )
                        }
                    }
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Create Custom Skill (invoke via /name in chat)", style = MaterialTheme.typography.titleSmall)
                    OutlinedTextField(value = skillName, onValueChange = { skillName = it }, label = { Text("Skill name") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    OutlinedTextField(value = skillDesc, onValueChange = { skillDesc = it }, label = { Text("Description") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    OutlinedTextField(value = skillBody, onValueChange = { skillBody = it }, label = { Text("Prompt template (use {{args}})") }, minLines = 3, modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp))
                    Button(
                        onClick = {
                            harnessVm.saveSkill(skillName, skillDesc, skillBody)
                            skillName = ""; skillDesc = ""; skillBody = ""
                        },
                        enabled = skillName.isNotBlank() && skillBody.isNotBlank(),
                    ) { Text("Save Skill") }
                }
            }
        }
        item { Text("Skills (${skills.size})", style = MaterialTheme.typography.titleSmall) }
        items(skills, key = { it.name }) { s ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("/${s.name} — ${s.displayName}", style = MaterialTheme.typography.titleSmall)
                        Text(s.description, style = MaterialTheme.typography.bodySmall)
                    }
                    if (!s.builtIn) {
                        TextButton(onClick = { harnessVm.deleteSkill(s.name) }) { Text("Delete") }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpAndPluginsTab(
    harnessVm: HarnessViewModel,
    mcpServers: List<ai.kompile.chat.local.android.harness.HarnessMcpServerUi>,
    plugins: List<ai.kompile.chat.local.android.harness.HarnessPluginUi>,
) {
    var mcpName by remember { mutableStateOf("") }
    var mcpUrl by remember { mutableStateOf("") }
    var transport by remember { mutableStateOf("http") }

    LazyColumn(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Add Remote MCP Server (HTTP / SSE)", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("http", "sse").forEach { t ->
                            FilterChip(selected = transport == t, onClick = { transport = t }, label = { Text(t.uppercase()) })
                        }
                    }
                    OutlinedTextField(value = mcpName, onValueChange = { mcpName = it }, label = { Text("Server name") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    OutlinedTextField(value = mcpUrl, onValueChange = { mcpUrl = it }, label = { Text("HTTPS endpoint URL") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                    Button(
                        onClick = {
                            harnessVm.addMcpServer(mcpName, mcpUrl, transport)
                            mcpName = ""; mcpUrl = ""
                        },
                        enabled = mcpName.isNotBlank() && mcpUrl.isNotBlank(),
                    ) { Text("Add MCP Server") }
                }
            }
        }
        items(mcpServers, key = { it.name }) { s ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${s.name} (${s.transport})", style = MaterialTheme.typography.titleSmall)
                        Text(s.endpoint, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                    TextButton(onClick = { harnessVm.removeMcpServer(s.name) }) { Text("Remove") }
                }
            }
        }
        item {
            Text("Compiled-In AOT Harness Plugins (${plugins.size})", style = MaterialTheme.typography.titleSmall)
        }
        items(plugins, key = { it.id }) { p ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${p.id} v${p.version}", style = MaterialTheme.typography.titleSmall)
                    if (p.capabilities.isNotEmpty()) {
                        Text("Capabilities: ${p.capabilities.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (p.toolIds.isNotEmpty()) {
                        Text("Tools (${p.toolIds.size}): ${p.toolIds.take(10).joinToString(", ")}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}
