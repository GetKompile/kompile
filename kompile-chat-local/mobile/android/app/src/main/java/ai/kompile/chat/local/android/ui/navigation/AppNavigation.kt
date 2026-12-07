package ai.kompile.chat.local.android.ui.navigation

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import ai.kompile.chat.local.android.ui.screens.ChatScreen
import ai.kompile.chat.local.android.ui.screens.PeersScreen
import ai.kompile.chat.local.android.ui.screens.ProvidersScreen
import ai.kompile.chat.local.android.ui.screens.SettingsScreen
import ai.kompile.chat.local.android.ui.screens.SourcesScreen
import ai.kompile.chat.local.android.viewmodel.AppNavigationEvent
import ai.kompile.chat.local.android.viewmodel.ChatViewModel
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel

private const val ROUTE_CHAT = "chat"
private const val ROUTE_PROVIDERS = "providers"
private const val ROUTE_PEERS = "peers"
private const val ROUTE_SOURCES = "sources"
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
    TopDestination(ROUTE_SETTINGS, "Local", Icons.Default.Memory),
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

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: ROUTE_CHAT

    Scaffold(
        bottomBar = {
            if (harnessVm != null) {
                NavigationBar {
                    TOP_DESTINATIONS.forEach { dest ->
                        NavigationBarItem(
                            selected = currentRoute == dest.route,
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
            modifier = Modifier.padding(innerPadding),
        ) {
            composable(ROUTE_CHAT) {
                ChatScreen(
                    onOpenSettings = { navigateTo(ROUTE_SETTINGS) },
                    vm = vm,
                    harnessVm = harnessVm,
                    onOpenProviders = { navigateTo(ROUTE_PROVIDERS) },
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
                    )
                }
            }
            composable(ROUTE_SOURCES) {
                if (harnessVm != null) {
                    SourcesScreen(harnessVm = harnessVm)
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
