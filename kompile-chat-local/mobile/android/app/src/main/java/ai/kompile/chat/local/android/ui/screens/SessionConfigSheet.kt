package ai.kompile.chat.local.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.harness.HarnessFailoverRungUi
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel

/**
 * In-place Session Configuration & Safety dialog mirroring Web Harness CommandConfigDialog +
 * SafetySettings: Route/Thinking/Plan, Lead & Child Failover Ladders, Subagent Policy,
 * Permissions, Hooks, Enforcers, Auto-Compact, Reminders, Scheduled Loops, and Message Queue.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SessionConfigDialog(
    harnessVm: HarnessViewModel,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(Unit) { harnessVm.refreshSessionConfig() }

    val sessionState by harnessVm.sessionState.collectAsState()
    val subagentPolicy by harnessVm.subagentPolicy.collectAsState()
    val leadFailover by harnessVm.leadFailover.collectAsState()
    val childFailover by harnessVm.childFailover.collectAsState()
    val permissionRows by harnessVm.permissionRows.collectAsState()
    val hooksSummary by harnessVm.hooksSummary.collectAsState()
    val enforcers by harnessVm.enforcers.collectAsState()
    val autoCompact by harnessVm.autoCompact.collectAsState()
    val sessionReminders by harnessVm.sessionReminders.collectAsState()
    val projectReminders by harnessVm.projectReminders.collectAsState()
    val loops by harnessVm.loops.collectAsState()
    val queueItems by harnessVm.queueItems.collectAsState()

    var tab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Route", "Failover", "Subagents", "Safety", "Enforcers", "Compact", "Automations")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Session Config & Safety") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ScrollableTabRow(selectedTabIndex = tab, edgePadding = 0.dp) {
                    tabs.forEachIndexed { index, label ->
                        Tab(
                            selected = tab == index,
                            onClick = { tab = index },
                            text = { Text(label) },
                        )
                    }
                }

                when (tab) {
                    0 -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Plan Mode (require plan before mutations)")
                            Switch(
                                checked = sessionState.planMode,
                                onCheckedChange = { harnessVm.setPlanMode(it) },
                            )
                        }
                        Text("Thinking / Reasoning Effort", style = MaterialTheme.typography.labelMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("", "low", "medium", "high", "max").forEach { level ->
                                FilterChip(
                                    selected = sessionState.thinking.equals(level, ignoreCase = true),
                                    onClick = { harnessVm.setThinking(level) },
                                    label = { Text(level.ifBlank { "default" }) },
                                )
                            }
                        }
                    }

                    1 -> {
                        var target by remember { mutableStateOf("lead") }
                        val activeLadder = if (target == "child") childFailover else leadFailover
                        var enabled by remember(target, activeLadder) { mutableStateOf(activeLadder.enabled) }
                        var providerIn by remember { mutableStateOf("") }
                        var modelIn by remember { mutableStateOf("") }
                        var rungs by remember(target, activeLadder) { mutableStateOf(activeLadder.rungs) }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = target == "lead", onClick = { target = "lead" }, label = { Text("Main Ladder") })
                            FilterChip(selected = target == "child", onClick = { target = "child" }, label = { Text("Child Ladder") })
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Enable $target failover")
                            Switch(checked = enabled, onCheckedChange = { enabled = it })
                        }
                        rungs.forEachIndexed { idx, rung ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("${idx + 1}. ${rung.provider.ifBlank { "active" }} / ${rung.model}", modifier = Modifier.weight(1f))
                                    TextButton(onClick = { rungs = rungs.toMutableList().also { it.removeAt(idx) } }) {
                                        Text("Remove")
                                    }
                                }
                            }
                        }
                        OutlinedTextField(value = providerIn, onValueChange = { providerIn = it }, label = { Text("Provider (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        OutlinedTextField(value = modelIn, onValueChange = { modelIn = it }, label = { Text("Fallback Model ID") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                if (modelIn.isNotBlank()) {
                                    rungs = rungs + HarnessFailoverRungUi(provider = providerIn.trim(), model = modelIn.trim())
                                    modelIn = ""
                                }
                            }) { Text("Add Rung") }
                            Button(onClick = { harnessVm.saveFailoverLadder(target, enabled, rungs) }) { Text("Save Ladder") }
                        }
                    }

                    2 -> {
                        var maxConc by remember(subagentPolicy) { mutableStateOf(subagentPolicy.maxConcurrent.toString()) }
                        var bannedText by remember(subagentPolicy) { mutableStateOf(subagentPolicy.bannedModels.joinToString(", ")) }
                        OutlinedTextField(value = maxConc, onValueChange = { maxConc = it }, label = { Text("Max concurrent subagents") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        OutlinedTextField(value = bannedText, onValueChange = { bannedText = it }, label = { Text("Banned models (comma-separated)") }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        Button(onClick = {
                            val parsedConc = maxConc.toIntOrNull()?.coerceIn(1, 32) ?: 4
                            val banned = bannedText.split(",").map { it.trim() }.filter { it.isNotBlank() }
                            harnessVm.saveSubagentPolicy(parsedConc, banned)
                        }) { Text("Save Subagent Policy") }
                    }

                    3 -> {
                        Text("Permissions", style = MaterialTheme.typography.titleSmall)
                        var overrides by remember(permissionRows) {
                            mutableStateOf(permissionRows.associate { it.key to it.effectiveLevel })
                        }
                        permissionRows.take(10).forEach { row ->
                            val current = overrides[row.key] ?: row.effectiveLevel
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(row.key, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    listOf("allow", "ask", "deny").forEach { lvl ->
                                        FilterChip(
                                            selected = current.equals(lvl, ignoreCase = true),
                                            onClick = { overrides = overrides + (row.key to lvl) },
                                            label = { Text(lvl) },
                                        )
                                    }
                                }
                            }
                        }
                        if (permissionRows.isNotEmpty()) {
                            Button(onClick = { harnessVm.savePermissions(overrides) }) { Text("Save Permissions") }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text("Hooks", style = MaterialTheme.typography.titleSmall)
                        Text(hooksSummary.ifBlank { "No hooks configured." }, style = MaterialTheme.typography.bodySmall)
                        var hookEvent by remember { mutableStateOf("pre_tool") }
                        var hookCmd by remember { mutableStateOf("") }
                        OutlinedTextField(value = hookEvent, onValueChange = { hookEvent = it }, label = { Text("Hook event (pre_tool, post_tool, stop)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        OutlinedTextField(value = hookCmd, onValueChange = { hookCmd = it }, label = { Text("Hook command") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        OutlinedButton(onClick = {
                            if (hookCmd.isNotBlank()) {
                                harnessVm.mutateHook(
                                    "add",
                                    mapOf(
                                        "event" to hookEvent.trim(),
                                        "scope" to "project",
                                        "confirmed" to true,
                                        "hooks" to listOf(mapOf("type" to "command", "command" to hookCmd.trim(), "timeout" to 30)),
                                    ),
                                )
                                hookCmd = ""
                            }
                        }) { Text("Add Hook") }
                    }

                    4 -> {
                        var procEnabled by remember(enforcers) { mutableStateOf(enforcers.process.enabled) }
                        var procPatterns by remember(enforcers) { mutableStateOf(enforcers.process.bannedPatterns.joinToString("\n")) }
                        var buildEnabled by remember(enforcers) { mutableStateOf(enforcers.build.enabled) }
                        var buildPatterns by remember(enforcers) { mutableStateOf(enforcers.build.bannedPatterns.joinToString("\n")) }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Process Enforcer")
                            Switch(checked = procEnabled, onCheckedChange = { procEnabled = it })
                        }
                        OutlinedTextField(value = procPatterns, onValueChange = { procPatterns = it }, label = { Text("Process banned regexes (1/line)") }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        OutlinedButton(onClick = {
                            harnessVm.saveEnforcer("process", procEnabled, procPatterns.lines().map { it.trim() }.filter { it.isNotBlank() })
                        }) { Text("Save Process Enforcer") }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Build Enforcer")
                            Switch(checked = buildEnabled, onCheckedChange = { buildEnabled = it })
                        }
                        OutlinedTextField(value = buildPatterns, onValueChange = { buildPatterns = it }, label = { Text("Build banned regexes (1/line)") }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        Button(onClick = {
                            harnessVm.saveEnforcer("build", buildEnabled, buildPatterns.lines().map { it.trim() }.filter { it.isNotBlank() })
                        }) { Text("Save Build Enforcer") }
                    }

                    5 -> {
                        var acEnabled by remember(autoCompact) { mutableStateOf(autoCompact.enabled) }
                        var threshold by remember(autoCompact) { mutableStateOf((autoCompact.threshold * 100).toInt().toString()) }
                        var ctxWindowText by remember(autoCompact) { mutableStateOf(if (autoCompact.contextWindowTokens > 0) autoCompact.contextWindowTokens.toString() else "") }
                        var maxOutText by remember(autoCompact) { mutableStateOf(if (autoCompact.maxOutputTokens > 0) autoCompact.maxOutputTokens.toString() else "") }
                        var localMode by remember(autoCompact) { mutableStateOf(autoCompact.localMode) }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Auto-Compact Enabled")
                            Switch(checked = acEnabled, onCheckedChange = { acEnabled = it })
                        }
                        OutlinedTextField(value = threshold, onValueChange = { threshold = it }, label = { Text("Threshold % (50-95)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        OutlinedTextField(
                            value = ctxWindowText,
                            onValueChange = { ctxWindowText = it },
                            label = { Text("Context Window (blank/0 = auto)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        )
                        OutlinedTextField(
                            value = maxOutText,
                            onValueChange = { maxOutText = it },
                            label = { Text("Max Output Tokens (blank/0 = auto)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        )
                        if (autoCompact.modelMaxContextWindow > 0) {
                            Text(
                                "Active: ${autoCompact.effectiveContextWindow} · Model max: ${autoCompact.modelMaxContextWindow} tokens",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = localMode == "tiered", onClick = { localMode = "tiered" }, label = { Text("tiered") })
                            FilterChip(selected = localMode == "fast", onClick = { localMode = "fast" }, label = { Text("fast") })
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                harnessVm.saveAutoCompact(
                                    enabled = acEnabled,
                                    thresholdPercent = threshold.toIntOrNull()?.coerceIn(50, 95) ?: 80,
                                    localMode = localMode,
                                    contextWindowTokens = ctxWindowText.trim().toIntOrNull() ?: 0,
                                    maxOutputTokens = maxOutText.trim().toIntOrNull() ?: 0,
                                )
                            }) { Text("Save Auto-Compact") }
                            OutlinedButton(onClick = { harnessVm.compactSession() }) { Text("Compact Now") }
                        }
                    }

                    6 -> {
                        Text("Reminders (${sessionReminders.size} session, ${projectReminders.size} project)", style = MaterialTheme.typography.titleSmall)
                        var remText by remember { mutableStateOf("") }
                        var remScope by remember { mutableStateOf("session") }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(selected = remScope == "session", onClick = { remScope = "session" }, label = { Text("Session") })
                            FilterChip(selected = remScope == "project", onClick = { remScope = "project" }, label = { Text("Project") })
                        }
                        OutlinedTextField(value = remText, onValueChange = { remText = it }, label = { Text("Add reminder") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        OutlinedButton(onClick = {
                            if (remText.isNotBlank()) { harnessVm.addReminder(remScope, remText); remText = "" }
                        }) { Text("Add Reminder") }
                        sessionReminders.forEachIndexed { idx, r ->
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("${idx + 1}. $r", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                TextButton(onClick = { harnessVm.removeReminder("session", idx + 1) }) { Text("Remove") }
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        Text("Scheduled Loops (${loops.size})", style = MaterialTheme.typography.titleSmall)
                        var loopSched by remember { mutableStateOf("15m") }
                        var loopPrompt by remember { mutableStateOf("") }
                        OutlinedTextField(value = loopSched, onValueChange = { loopSched = it }, label = { Text("Schedule (5m or cron)") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        OutlinedTextField(value = loopPrompt, onValueChange = { loopPrompt = it }, label = { Text("Prompt or /command") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        OutlinedButton(onClick = {
                            if (loopPrompt.isNotBlank()) { harnessVm.addLoop(loopSched, loopPrompt); loopPrompt = "" }
                        }) { Text("Add Loop") }
                        loops.forEach { loop ->
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("${loop.schedule} · ${loop.prompt} (${loop.status})", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                TextButton(onClick = { harnessVm.mutateLoop(if (loop.status == "PAUSED") "resume" else "pause", loop.id) }) {
                                    Text(if (loop.status == "PAUSED") "Resume" else "Pause")
                                }
                                TextButton(onClick = { harnessVm.mutateLoop("remove", loop.id) }) { Text("Del") }
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        Text("Message Queue (${queueItems.size})", style = MaterialTheme.typography.titleSmall)
                        var qText by remember { mutableStateOf("") }
                        OutlinedTextField(value = qText, onValueChange = { qText = it }, label = { Text("Queue follow-up message") }, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { if (qText.isNotBlank()) { harnessVm.addQueueItem(qText); qText = "" } }) { Text("Enqueue") }
                            if (queueItems.isNotEmpty()) {
                                TextButton(onClick = { harnessVm.clearQueue() }) { Text("Clear Queue") }
                            }
                        }
                        queueItems.forEach { q ->
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(q.content, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                TextButton(onClick = { harnessVm.removeQueueItem(q.id) }) { Text("Remove") }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}
