package ai.kompile.chat.local.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageScreen(
    harnessVm: HarnessViewModel,
    onBack: () -> Unit,
) {
    val overview by harnessVm.storageOverview.collectAsState()
    val entries by harnessVm.storageEntries.collectAsState()
    val browsePath by harnessVm.storageBrowsePath.collectAsState()
    val gcOutput by harnessVm.gcOutput.collectAsState()
    val gcConfigJson by harnessVm.gcConfigJson.collectAsState()

    var tab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Overview", "Disk Browser", "GC & Cleanup", "Caches & Trash", "Retention")

    LaunchedEffect(Unit) { harnessVm.refreshStorage("") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Storage & Disk Space") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { harnessVm.refreshStorage(browsePath) }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                },
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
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
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Total Kompile Storage: ${overview.totalFormatted}", style = MaterialTheme.typography.titleMedium)
                                Text(overview.kompileHome, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                        overview.subsystems.forEach { sub ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(sub.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(sub.formatted, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }

                    1 -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Path: /${browsePath}", style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
                            if (browsePath.isNotBlank()) {
                                TextButton(onClick = {
                                    val parent = browsePath.substringBeforeLast('/', "")
                                    harnessVm.refreshStorage(parent)
                                }) { Text("Up") }
                            }
                        }
                        entries.forEach { entry ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("${if (entry.directory) "[DIR] " else ""}${entry.name}", style = MaterialTheme.typography.bodyMedium)
                                        Text(entry.formatted, style = MaterialTheme.typography.labelSmall)
                                    }
                                    if (entry.directory) {
                                        OutlinedButton(onClick = { harnessVm.refreshStorage(entry.relativePath) }) { Text("Open") }
                                    }
                                }
                            }
                        }
                    }

                    2 -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { harnessVm.runGc("report", false) }) { Text("GC Dry-Run") }
                            Button(onClick = { harnessVm.runGc("run", true) }) { Text("Run Safe GC") }
                        }
                        overview.gcTargets.forEach { t ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("${t.id} (${t.reclaimableFormatted} reclaimable · ${t.items} items)", style = MaterialTheme.typography.titleSmall)
                                    Text(t.description, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        if (gcOutput.isNotBlank()) {
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Text(gcOutput, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }

                    3 -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { harnessVm.clearStorageCaches(true) }) { Text("Clear Tmp") }
                            Button(onClick = { harnessVm.clearStorageCaches(false) }) { Text("Clear Caches") }
                        }
                        Text("Archived Sessions in Trash (${overview.archivedSessions.size})", style = MaterialTheme.typography.titleSmall)
                        overview.archivedSessions.forEach { (name, sz) ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(modifier = Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(name)
                                    Text(sz)
                                }
                            }
                        }
                    }

                    4 -> {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("GC & Log Retention Config", style = MaterialTheme.typography.titleSmall)
                                Text(gcConfigJson.ifBlank { "{}" }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }
    }
}
