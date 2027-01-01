package ai.kompile.chat.local.android.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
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
import ai.kompile.chat.local.android.ui.screens.PeerChatTranscriptDialog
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
import kotlinx.coroutines.launch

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

private val MORE_SUBROUTES = setOf(
    ROUTE_MORE,
    ROUTE_PEERS,
    ROUTE_PROVIDERS,
    ROUTE_SOURCES,
    ROUTE_KOURIER,
    ROUTE_INSIGHTS,
    ROUTE_PROCESSES,
    ROUTE_REMOTE_TERMINAL,
    ROUTE_INTEGRATIONS,
    ROUTE_CHANNELS,
    ROUTE_STORAGE,
)

@Composable
fun AppNavigation(
    vm: ChatViewModel,
    harnessVm: HarnessViewModel? = null,
) {
    val navController = rememberNavController()
    val scope = rememberCoroutineScope()
    val chatDrawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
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
                AppNavigationEvent.OpenChat -> {
                    scope.launch { chatDrawerState.close() }
                    openChat()
                }
            }
        }
    }

    val pendingRoute = harnessVm?.pendingNavigationRoute?.collectAsState()?.value
    LaunchedEffect(pendingRoute) {
        if (!pendingRoute.isNullOrBlank()) {
            scope.launch { chatDrawerState.close() }
            navigateTo(pendingRoute)
            harnessVm?.consumePendingNavigationRoute()
        }
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: ROUTE_CHAT
    val isImeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val isChatsSidebarOpen = chatDrawerState.isOpen || chatDrawerState.targetValue == DrawerValue.Open
    val kourierUnread = harnessVm?.kourierSnapshot?.collectAsState()?.value?.unreadCount ?: 0
    val activePeerChat = harnessVm?.activePeerChat?.collectAsState()?.value
    val peerChatLoading = harnessVm?.peerChatLoading?.collectAsState()?.value ?: false
    val peerChatResuming = harnessVm?.peerChatResuming?.collectAsState()?.value ?: false
    val peerChatReplying = harnessVm?.peerChatReplying?.collectAsState()?.value ?: false
    val peerChatLiveTailing = harnessVm?.peerChatLiveTailing?.collectAsState()?.value ?: true
    val peerChatError = harnessVm?.peerChatError?.collectAsState()?.value
    var pendingOpenChatsDrawer by remember { mutableStateOf(false) }

    LaunchedEffect(currentRoute, pendingOpenChatsDrawer) {
        if (currentRoute == ROUTE_CHAT && pendingOpenChatsDrawer) {
            pendingOpenChatsDrawer = false
            // Wait one frame so ModalNavigationDrawer attaches its anchors after route switch.
            withFrameNanos { }
            chatDrawerState.open()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            // Mirrors the Kompile Web App's compact mobile bottom bar:
            // Chat / Chats / Settings / More
            if (harnessVm != null && !isImeVisible) {
                NavigationBar {
                    NavigationBarItem(
                        selected = currentRoute == ROUTE_CHAT && !isChatsSidebarOpen,
                        onClick = {
                            pendingOpenChatsDrawer = false
                            scope.launch { chatDrawerState.close() }
                            openChat()
                        },
                        icon = { Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Active chat") },
                        label = { Text("Chat", maxLines = 1) },
                    )
                    NavigationBarItem(
                        selected = currentRoute == ROUTE_CHAT && (isChatsSidebarOpen || pendingOpenChatsDrawer),
                        onClick = {
                            if (currentRoute == ROUTE_CHAT && isChatsSidebarOpen) {
                                pendingOpenChatsDrawer = false
                                scope.launch { chatDrawerState.close() }
                            } else if (currentRoute == ROUTE_CHAT) {
                                harnessVm.ensurePeersAndChatsLoaded()
                                scope.launch { chatDrawerState.open() }
                            } else {
                                harnessVm.ensurePeersAndChatsLoaded()
                                pendingOpenChatsDrawer = true
                                openChat()
                            }
                        },
                        icon = { Icon(Icons.Default.Forum, contentDescription = "Switch chats") },
                        label = { Text("Chats", maxLines = 1) },
                    )
                    NavigationBarItem(
                        selected = currentRoute == ROUTE_SETTINGS,
                        onClick = {
                            pendingOpenChatsDrawer = false
                            scope.launch { chatDrawerState.close() }
                            navigateTo(ROUTE_SETTINGS)
                        },
                        icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                        label = { Text("Settings", maxLines = 1) },
                    )
                    NavigationBarItem(
                        selected = currentRoute in MORE_SUBROUTES,
                        onClick = {
                            pendingOpenChatsDrawer = false
                            scope.launch { chatDrawerState.close() }
                            navigateTo(ROUTE_MORE)
                        },
                        icon = {
                            if (kourierUnread > 0) {
                                BadgedBox(badge = { Badge { Text("$kourierUnread") } }) {
                                    Icon(Icons.Default.MoreHoriz, contentDescription = "More views and options")
                                }
                            } else {
                                Icon(Icons.Default.MoreHoriz, contentDescription = "More views and options")
                            }
                        },
                        label = { Text("More", maxLines = 1) },
                    )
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
                    drawerState = chatDrawerState,
                )
            }
            composable(ROUTE_PROVIDERS) {
                if (harnessVm != null) {
                    ProvidersScreen(
                        harnessVm = harnessVm,
                        onOpenChat = {
                            scope.launch { chatDrawerState.close() }
                            openChat()
                        },
                        onOpenLocalSettings = { navigateTo(ROUTE_SETTINGS) },
                    )
                }
            }
            composable(ROUTE_PEERS) {
                if (harnessVm != null) {
                    PeersScreen(
                        harnessVm = harnessVm,
                        onUsePeerModels = {
                            scope.launch { chatDrawerState.close() }
                            openChat()
                        },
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
                val peerCount = harnessVm?.peers?.collectAsState()?.value?.size ?: 0
                MoreHubScreen(
                    onOpenPeers = { navigateTo(ROUTE_PEERS) },
                    peerCount = peerCount,
                    onOpenProviders = { navigateTo(ROUTE_PROVIDERS) },
                    onOpenSources = { navigateTo(ROUTE_SOURCES) },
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

    if (harnessVm != null && activePeerChat != null) {
        PeerChatTranscriptDialog(
            transcript = activePeerChat,
            loading = peerChatLoading,
            resuming = peerChatResuming,
            replying = peerChatReplying,
            liveTailing = peerChatLiveTailing,
            error = peerChatError,
            onRefresh = { harnessVm.refreshActivePeerChat() },
            onToggleLiveTailing = { harnessVm.setPeerChatLiveTailing(it) },
            onLoadOlder = { harnessVm.loadOlderPeerChatTurns() },
            onContinueInChat = {
                harnessVm.resumePeerChat(
                    peerName = activePeerChat.peer,
                    sessionId = activePeerChat.sessionId,
                    source = activePeerChat.source,
                    onResumed = {
                        pendingOpenChatsDrawer = false
                        scope.launch { chatDrawerState.close() }
                        openChat()
                    },
                )
            },
            onSendReply = { text -> harnessVm.replyToActivePeerChat(text) },
            onDismiss = { harnessVm.closePeerChat() },
        )
    }
    }
}
