package ai.kompile.chat.local.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun InsightsScreen(
    harnessVm: HarnessViewModel,
    onBack: () -> Unit,
) {
    val insightsOutput by harnessVm.insightsOutput.collectAsState()
    val costOutput by harnessVm.costOutput.collectAsState()
    val usageQuotaOutput by harnessVm.usageQuotaOutput.collectAsState()
    val dashboardOutput by harnessVm.dashboardOutput.collectAsState()
    val metrics by harnessVm.sessionMetrics.collectAsState()

    var tab by remember { mutableIntStateOf(0) }
    var period by remember { mutableStateOf("7d") }
    var dashTopic by remember { mutableStateOf("summary") }
    var insightTopic by remember { mutableStateOf("overview") }

    LaunchedEffect(Unit) { harnessVm.refreshInsights(insightTopic, period) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Dashboard, Insights & Cost") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { harnessVm.refreshInsights(insightTopic, period) }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                },
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            TabRow(selectedTabIndex = tab) {
                listOf("Cost & Quota", "Dashboard", "Insights", "Metrics").forEachIndexed { idx, label ->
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
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("today", "7d", "30d", "all").forEach { p ->
                                FilterChip(
                                    selected = period == p,
                                    onClick = { period = p; harnessVm.refreshInsights(insightTopic, p) },
                                    label = { Text(p) },
                                )
                            }
                        }
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Vendor Account Allowance (/usage)", style = MaterialTheme.typography.titleSmall)
                                Text(usageQuotaOutput.ifBlank { "No live quota data." }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Model Cost & Token Breakdown (/cost $period)", style = MaterialTheme.typography.titleSmall)
                                Text(costOutput.ifBlank { "No cost data recorded." }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }

                    1 -> {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("summary", "tools", "tasks", "tokens", "disk", "messages", "milestones", "timeline").forEach { t ->
                                FilterChip(
                                    selected = dashTopic == t,
                                    onClick = { dashTopic = t; harnessVm.queryDashboardTopic(t) },
                                    label = { Text(t) },
                                )
                            }
                        }
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("/dashboard-$dashTopic", style = MaterialTheme.typography.titleSmall)
                                Text(dashboardOutput.ifBlank { "No dashboard output." }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }

                    2 -> {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("overview", "tools", "messages", "milestones", "disk", "judge").forEach { t ->
                                FilterChip(
                                    selected = insightTopic == t,
                                    onClick = { insightTopic = t; harnessVm.refreshInsights(t, period) },
                                    label = { Text(t) },
                                )
                            }
                        }
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Insights ($insightTopic)", style = MaterialTheme.typography.titleSmall)
                                Text(insightsOutput.ifBlank { "No insights recorded yet." }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }

                    3 -> {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Session Token & Cost Summary", style = MaterialTheme.typography.titleSmall)
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Turns")
                                    Text("${metrics.turns}")
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Input Tokens")
                                    Text("${metrics.inputTokens}")
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Output Tokens")
                                    Text("${metrics.outputTokens}")
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Cache Read Tokens")
                                    Text("${metrics.cacheReadTokens}")
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Estimated Cost")
                                    Text(String.format(Locale.US, "$%.4f", metrics.estimatedCostUsd))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SessionInsightsDialog(
    harnessVm: HarnessViewModel,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(Unit) { harnessVm.refreshInsights() }
    val metrics by harnessVm.sessionMetrics.collectAsState()
    val budget by harnessVm.contextBudget.collectAsState()
    val costOutput by harnessVm.costOutput.collectAsState()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Session Insights") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Context Budget: ${budget.estimatedTokens} / ${budget.contextWindowTokens} tokens (${budget.percentUsed}%)")
                Text("Session Turns: ${metrics.turns} · Total Tokens: ${metrics.totalTokens}")
                Text(String.format(Locale.US, "Estimated Cost: $%.4f", metrics.estimatedCostUsd))
                if (costOutput.isNotBlank()) {
                    Text(costOutput, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
