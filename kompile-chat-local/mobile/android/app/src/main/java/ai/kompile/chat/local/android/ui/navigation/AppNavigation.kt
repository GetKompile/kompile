package ai.kompile.chat.local.android.ui.navigation

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import ai.kompile.chat.local.android.ui.screens.ChannelsScreen
import ai.kompile.chat.local.android.ui.screens.ChatScreen
import ai.kompile.chat.local.android.ui.screens.InsightsScreen
import ai.kompile.chat.local.android.ui.screens.IntegrationsScreen
import ai.kompile.chat.local.android.ui.screens.KourierScreen
import ai.kompile.chat.local.android.ui.screens.MoreHubScreen
import ai.kompile.chat.local.android.ui.screens.PeersScreen
import ai.kompile.chat.local.android.ui.screens.ProcessesAndLogsScreen
import ai.kompile.chat.local.android.ui.screens.ProvidersScreen
import ai.kompile.chat.local.android.ui.screens.RemoteTerminalScreen
import ai.kompile.chat.local.android.ui.screens.SettingsScreen
import ai.kompile.chat.local.android.ui.screens.SourcesScreen
import ai.kompile.chat.local.android.ui.screens.StorageScreen
import ai.kompile.chat.local.android.viewmodel.AppNavigationEvent
import ai.kompile.chat.local.android.viewmodel.ChatViewModel
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel

private const val ROUTE_CHAT = "chat"
private const val ROUTE_PROVIDERS = "providers"
private const val ROUTE_PEERS = "peers"
private const val ROUTE_SOURCES = "sources"
private const val ROUTE_MORE = "more"
private const val ROUTE_KOURIER = "kourier"
private const val ROUTE_INSIGHTS = "insights"
private const val ROUTE_PROCESSES = "processes"
private const val ROUTE_REMOTE_TERMINAL = "remote-terminal"
private const val ROUTE_INTEGRATIONS = "integrations"
private const val ROUTE_CHANNELS = "channels"
private const val ROUTE_STORAGE = "storage"
private const val ROUTE_SETTINGS = "settings"

private data class TopDestination(
    val route: String,
    val label: String,
    val icon: ImageVector,
)

private val TOP_DESTINATIONS = listOf(
    TopDestination(ROUTE_CHAT, "Chat", Icons.AutoMirrored.Filled.Chat),
    TopDestination(ROUTE_PROVIDERS, "Providers", Icons.Default.Cloud),
    TopDestination(ROUTE_PEERS, "Peers", Icons.Default.Devices),
    TopDestination(ROUTE_SOURCES, "Sources", Icons.Default.FolderCopy),
    TopDestination(ROUTE_MORE, "More", Icons.Default.GridView),
)

private val MORE_SUBROUTES = setOf(
    ROUTE_MORE,
    ROUTE_KOURIER,
    ROUTE_INSIGHTS,
    ROUTE_PROCESSES,
    ROUTE_REMOTE_TERMINAL,
    ROUTE_INTEGRATIONS,
    ROUTE_CHANNELS,
    ROUTE_STORAGE,
    ROUTE_SETTINGS,
)

@Composable
fun AppNavigation(
    vm: ChatViewModel,
    harnessVm: HarnessViewModel? = null,
) {
    val navController = rememberNavController()
    val openChat = {
        if (!navController.popBackStack(ROUTE_CHAT, inclusive = false)) {
            navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
        }
    }
    val navigateTo: (String) -> Unit = { target ->
        if (target == ROUTE_CHAT) {
            openChat()
        } else {
            navController.navigate(target) {
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    LaunchedEffect(vm, navController) {
        openChat()
        vm.navigationEvents.collect { event ->
            when (event) {
                AppNavigationEvent.OpenChat -> openChat()
            }
        }
    }

    val pendingRoute = harnessVm?.pendingNavigationRoute?.collectAsState()?.value
    LaunchedEffect(pendingRoute) {
        if (!pendingRoute.isNullOrBlank()) {
            navigateTo(pendingRoute)
            harnessVm?.consumePendingNavigationRoute()
        }
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: ROUTE_CHAT
    val isImeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (harnessVm != null && !isImeVisible) {
                NavigationBar {
                    TOP_DESTINATIONS.forEach { dest ->
                        val selected = if (dest.route == ROUTE_MORE) {
                            currentRoute in MORE_SUBROUTES
                        } else {
                            currentRoute == dest.route
                        }
                        NavigationBarItem(
                            selected = selected,
                            onClick = { navigateTo(dest.route) },
                            icon = { Icon(dest.icon, contentDescription = dest.label) },
                            label = { Text(dest.label, maxLines = 1) },
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = ROUTE_CHAT,
            modifier = Modifier
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) {
            composable(ROUTE_CHAT) {
                ChatScreen(
                    onOpenSettings = { navigateTo(ROUTE_SETTINGS) },
                    vm = vm,
                    harnessVm = harnessVm,
                    onOpenProviders = { navigateTo(ROUTE_PROVIDERS) },
                    onOpenPeers = { navigateTo(ROUTE_PEERS) },
                )
            }
            composable(ROUTE_PROVIDERS) {
                if (harnessVm != null) {
                    ProvidersScreen(
                        harnessVm = harnessVm,
                        onOpenChat = openChat,
                        onOpenLocalSettings = { navigateTo(ROUTE_SETTINGS) },
                    )
                }
            }
            composable(ROUTE_PEERS) {
                if (harnessVm != null) {
                    PeersScreen(
                        harnessVm = harnessVm,
                        onUsePeerModels = openChat,
                        onOpenKourier = { navigateTo(ROUTE_KOURIER) },
                    )
                }
            }
            composable(ROUTE_SOURCES) {
                if (harnessVm != null) {
                    SourcesScreen(harnessVm = harnessVm)
                }
            }
            composable(ROUTE_MORE) {
                val kourierUnread = harnessVm?.kourierSnapshot?.collectAsState()?.value?.unreadCount ?: 0
                MoreHubScreen(
                    onOpenKourier = { navigateTo(ROUTE_KOURIER) },
                    kourierUnreadCount = kourierUnread,
                    onOpenInsights = { navigateTo(ROUTE_INSIGHTS) },
                    onOpenProcesses = { navigateTo(ROUTE_PROCESSES) },
                    onOpenRemoteTerminal = { navigateTo(ROUTE_REMOTE_TERMINAL) },
                    onOpenIntegrations = { navigateTo(ROUTE_INTEGRATIONS) },
                    onOpenChannels = { navigateTo(ROUTE_CHANNELS) },
                    onOpenStorage = { navigateTo(ROUTE_STORAGE) },
                    onOpenLocalModels = { navigateTo(ROUTE_SETTINGS) },
                )
            }
            composable(ROUTE_KOURIER) {
                if (harnessVm != null) {
                    KourierScreen(
                        harnessVm = harnessVm,
                        onBack = { navController.popBackStack() },
                        onOpenPeers = { navigateTo(ROUTE_PEERS) },
                    )
                }
            }
            composable(ROUTE_INSIGHTS) {
                if (harnessVm != null) {
                    InsightsScreen(harnessVm = harnessVm, onBack = { navController.popBackStack() })
                }
            }
            composable(ROUTE_PROCESSES) {
                if (harnessVm != null) {
                    ProcessesAndLogsScreen(
                        harnessVm = harnessVm,
                        onBack = { navController.popBackStack() },
                        onOpenRemoteTerminal = { navigateTo(ROUTE_REMOTE_TERMINAL) },
                    )
                }
            }
            composable(ROUTE_REMOTE_TERMINAL) {
                if (harnessVm != null) {
                    RemoteTerminalScreen(harnessVm = harnessVm, onBack = { navController.popBackStack() })
                }
            }
            composable(ROUTE_INTEGRATIONS) {
                if (harnessVm != null) {
                    IntegrationsScreen(harnessVm = harnessVm, onBack = { navController.popBackStack() })
                }
            }
            composable(ROUTE_CHANNELS) {
                if (harnessVm != null) {
                    ChannelsScreen(harnessVm = harnessVm, onBack = { navController.popBackStack() })
                }
            }
            composable(ROUTE_STORAGE) {
                if (harnessVm != null) {
                    StorageScreen(harnessVm = harnessVm, onBack = { navController.popBackStack() })
                }
            }
            composable(ROUTE_SETTINGS) {
                SettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenChat = openChat,
                    vm = vm,
                )
            }
        }
    }
}
