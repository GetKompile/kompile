package ai.kompile.chat.local.android.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

private data class HubDestination(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
)

/**
 * Clean Material 3 hub surfacing every Web Harness page (Insights & Cost, Processes/Subagents/Logs,
 * Remote Terminal, Integrations, Channels, Storage & Disk, and Local SDX/Graph Models).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoreHubScreen(
    onOpenKourier: () -> Unit = {},
    kourierUnreadCount: Int = 0,
    onOpenInsights: () -> Unit,
    onOpenProcesses: () -> Unit,
    onOpenRemoteTerminal: () -> Unit,
    onOpenIntegrations: () -> Unit,
    onOpenChannels: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenLocalModels: () -> Unit,
) {
    val kourierTitle = if (kourierUnreadCount > 0) "Kourier ($kourierUnreadCount unread)" else "Kourier · Events & Reminders"
    val items = listOf(
        HubDestination(kourierTitle, "Real-time peer agent feed, native alerts inbox & recurring peer reminders", Icons.Default.NotificationsActive, onOpenKourier),
        HubDestination("Dashboard, Insights & Cost", "Cost breakdowns, /usage quotas, /dashboard topics & metrics", Icons.Default.Insights, onOpenInsights),
        HubDestination("Processes, Tasks & Logs", "Todos, progress reports, timeline, durable subagents, logs & peer host processes", Icons.Default.Build, onOpenProcesses),
        HubDestination("Remote Peer Terminal", "Interactive shell & command sessions on a paired desktop Kompile peer", Icons.Default.Terminal, onOpenRemoteTerminal),
        HubDestination("Integrations & NoteSync", "OAuth apps, static tokens, Obsidian vaults & ERP connections", Icons.Default.Extension, onOpenIntegrations),
        HubDestination("Chat Channels", "Telegram, Discord, Slack, WhatsApp & Matrix bot connections", Icons.Default.Forum, onOpenChannels),
        HubDestination("Storage & Disk Space", "Subsystem breakdown, disk browser, /gc cleanup & retention", Icons.Default.Storage, onOpenStorage),
        HubDestination("Local Models & Graph", "On-device SDX / GGUF / HuggingFace models & local .kgraph settings", Icons.Default.Memory, onOpenLocalModels),
    )

    Scaffold(
        topBar = { TopAppBar(title = { Text("Kompile Harness") }) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items.forEach { item ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { item.onClick() },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(item.icon, contentDescription = item.title, tint = MaterialTheme.colorScheme.primary)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.title, style = MaterialTheme.typography.titleSmall)
                            Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}
