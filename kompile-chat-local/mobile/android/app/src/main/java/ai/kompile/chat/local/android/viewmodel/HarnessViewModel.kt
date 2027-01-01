package ai.kompile.chat.local.android.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ai.kompile.chat.local.android.harness.HarnessAttachmentUi
import ai.kompile.chat.local.android.harness.HarnessAutoCompactUi
import ai.kompile.chat.local.android.harness.HarnessBlobStoreUi
import ai.kompile.chat.local.android.harness.HarnessChannelConnectionUi
import ai.kompile.chat.local.android.harness.HarnessChannelProviderUi
import ai.kompile.chat.local.android.harness.HarnessWebModelRunnerStatusUi
import ai.kompile.chat.local.android.harness.HarnessCompanionStatusUi
import ai.kompile.chat.local.android.harness.HarnessConfigUi
import ai.kompile.chat.local.android.harness.HarnessContextBudgetUi
import ai.kompile.chat.local.android.harness.HarnessDiscoveredPeerUi
import ai.kompile.chat.local.android.harness.HarnessDiskEntryUi
import ai.kompile.chat.local.android.harness.HarnessEnforcersUi
import ai.kompile.chat.local.android.harness.HarnessErpConnectionUi
import ai.kompile.chat.local.android.harness.HarnessFailoverLadderUi
import ai.kompile.chat.local.android.harness.HarnessFailoverRungUi
import ai.kompile.chat.local.android.harness.HarnessIntegrationProviderUi
import ai.kompile.chat.local.android.harness.HarnessJsonParser
import ai.kompile.chat.local.android.harness.HarnessLogEntryUi
import ai.kompile.chat.local.android.harness.HarnessLoopUi
import ai.kompile.chat.local.android.harness.HarnessMcpServerUi
import ai.kompile.chat.local.android.harness.HarnessModelUi
import ai.kompile.chat.local.android.harness.HarnessOAuthSessionUi
import ai.kompile.chat.local.android.harness.HarnessObsidianVaultUi
import ai.kompile.chat.local.android.harness.HarnessParityJsonParser
import ai.kompile.chat.local.android.harness.HarnessPeerChatSummaryUi
import ai.kompile.chat.local.android.harness.HarnessPeerChatTranscriptUi
import ai.kompile.chat.local.android.harness.HarnessPeerComputerResultUi
import ai.kompile.chat.local.android.harness.HarnessPeerUi
import ai.kompile.chat.local.android.phone.KompilePhoneAccessibilityService
import ai.kompile.chat.local.android.harness.HarnessPermissionRowUi
import ai.kompile.chat.local.android.harness.HarnessPluginUi
import ai.kompile.chat.local.android.harness.HarnessProviderUi
import ai.kompile.chat.local.android.harness.HarnessQueueItemUi
import ai.kompile.chat.local.android.harness.HarnessRemoteProcessUi
import ai.kompile.chat.local.android.harness.HarnessRemoteTerminalSessionUi
import ai.kompile.chat.local.android.harness.HarnessRoleUi
import ai.kompile.chat.local.android.harness.HarnessSessionMetricsUi
import ai.kompile.chat.local.android.harness.HarnessSessionStateUi
import ai.kompile.chat.local.android.harness.HarnessSessionSummaryUi
import ai.kompile.chat.local.android.harness.HarnessSkillUi
import ai.kompile.chat.local.android.harness.HarnessSlashCommandUi
import ai.kompile.chat.local.android.harness.HarnessSourceUi
import ai.kompile.chat.local.android.harness.HarnessStorageOverviewUi
import ai.kompile.chat.local.android.harness.HarnessSubagentPolicyUi
import ai.kompile.chat.local.android.harness.HarnessTodoItemUi
import ai.kompile.chat.local.android.harness.HarnessUsageUi
import ai.kompile.chat.local.android.harness.KompileHarnessClient
import ai.kompile.chat.local.android.harness.HarnessKourierModelUi
import ai.kompile.chat.local.android.harness.HarnessKourierSnapshotUi
import ai.kompile.chat.local.android.harness.KourierJsonParser
import ai.kompile.chat.local.android.harness.MobileAudioStreamPlayer
import ai.kompile.chat.local.android.harness.MobileHarnessGateway
import ai.kompile.chat.local.android.notifications.KourierMonitorForegroundService
import ai.kompile.chat.local.android.notifications.KourierNotificationManager
import ai.kompile.graph.reasoning.unified.MiniJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Owns all Kompile CLI harness state inside the mobile app:
 * - Provider authentication (API keys + interactive OAuth via browser / device code / manual)
 * - Active chat route selection (`kompile-local` on-device SDX vs `kompile-peer` vs cloud providers)
 * - Paired TLS peers (LAN UDP discovery, pairing, sync, remote search, peer models)
 * - Unified Harness Sources & Blob Stores
 * - Memories, Skills, Roles, Remote MCP servers, Compiled-in Plugins
 * - Persistent multi-session transcripts & streaming agentic chat (with local `.kgraph` tool bridging)
 */
class HarnessViewModel @JvmOverloads constructor(
    application: Application,
    private val gateway: MobileHarnessGateway = KompileHarnessClient(application),
) : AndroidViewModel(application) {

    private val _harnessAvailable = MutableStateFlow(true)
    val harnessAvailable: StateFlow<Boolean> = _harnessAvailable.asStateFlow()

    private val _activeConfig = MutableStateFlow(HarnessConfigUi())
    val activeConfig: StateFlow<HarnessConfigUi> = _activeConfig.asStateFlow()

    private val _providers = MutableStateFlow<List<HarnessProviderUi>>(emptyList())
    val providers: StateFlow<List<HarnessProviderUi>> = _providers.asStateFlow()

    private val _discoveredModels = MutableStateFlow<List<HarnessModelUi>>(emptyList())
    val discoveredModels: StateFlow<List<HarnessModelUi>> = _discoveredModels.asStateFlow()

    private val _modelsMessage = MutableStateFlow<String?>(null)
    val modelsMessage: StateFlow<String?> = _modelsMessage.asStateFlow()

    private val _modelsErrors = MutableStateFlow<List<String>>(emptyList())
    val modelsErrors: StateFlow<List<String>> = _modelsErrors.asStateFlow()

    private val _modelsLoading = MutableStateFlow(false)
    val modelsLoading: StateFlow<Boolean> = _modelsLoading.asStateFlow()

    private val audioPlayer = MobileAudioStreamPlayer(gateway)
    private var activeAudioJob: Job? = null

    private val _speakingMessageId = MutableStateFlow<String?>(null)
    val speakingMessageId: StateFlow<String?> = _speakingMessageId.asStateFlow()

    private val _webModelRunnerStatus = MutableStateFlow(HarnessWebModelRunnerStatusUi())
    val webModelRunnerStatus: StateFlow<HarnessWebModelRunnerStatusUi> = _webModelRunnerStatus.asStateFlow()

    private val _oauthSession = MutableStateFlow<HarnessOAuthSessionUi?>(null)
    val oauthSession: StateFlow<HarnessOAuthSessionUi?> = _oauthSession.asStateFlow()

    private val _peers = MutableStateFlow<List<HarnessPeerUi>>(emptyList())
    val peers: StateFlow<List<HarnessPeerUi>> = _peers.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<HarnessDiscoveredPeerUi>>(emptyList())
    val discoveredPeers: StateFlow<List<HarnessDiscoveredPeerUi>> = _discoveredPeers.asStateFlow()

    private val _peerOutput = MutableStateFlow("")
    val peerOutput: StateFlow<String> = _peerOutput.asStateFlow()

    private val _peerModels = MutableStateFlow<List<HarnessModelUi>>(emptyList())
    val peerModels: StateFlow<List<HarnessModelUi>> = _peerModels.asStateFlow()

    private val _peerModelsErrors = MutableStateFlow<List<String>>(emptyList())
    val peerModelsErrors: StateFlow<List<String>> = _peerModelsErrors.asStateFlow()

    private val _peerModelsMessage = MutableStateFlow<String?>(null)
    val peerModelsMessage: StateFlow<String?> = _peerModelsMessage.asStateFlow()

    private val _peerModelsFilterPeer = MutableStateFlow("all")
    val peerModelsFilterPeer: StateFlow<String> = _peerModelsFilterPeer.asStateFlow()

    private val _peerModelsLoading = MutableStateFlow(false)
    val peerModelsLoading: StateFlow<Boolean> = _peerModelsLoading.asStateFlow()

    private val _peerChats = MutableStateFlow<List<HarnessPeerChatSummaryUi>>(emptyList())
    val peerChats: StateFlow<List<HarnessPeerChatSummaryUi>> = _peerChats.asStateFlow()

    private val _peerChatsTotal = MutableStateFlow(0)
    val peerChatsTotal: StateFlow<Int> = _peerChatsTotal.asStateFlow()

    private val _peerChatsLimit = MutableStateFlow(100)
    val peerChatsLimit: StateFlow<Int> = _peerChatsLimit.asStateFlow()

    private val _peerChatsQuery = MutableStateFlow("")
    val peerChatsQuery: StateFlow<String> = _peerChatsQuery.asStateFlow()

    private val _peerChatsErrors = MutableStateFlow<List<String>>(emptyList())
    val peerChatsErrors: StateFlow<List<String>> = _peerChatsErrors.asStateFlow()

    private val _peerChatsFilterPeer = MutableStateFlow("all")
    val peerChatsFilterPeer: StateFlow<String> = _peerChatsFilterPeer.asStateFlow()

    private val _peerChatsLoading = MutableStateFlow(false)
    val peerChatsLoading: StateFlow<Boolean> = _peerChatsLoading.asStateFlow()

    private val _activePeerChat = MutableStateFlow<HarnessPeerChatTranscriptUi?>(null)
    val activePeerChat: StateFlow<HarnessPeerChatTranscriptUi?> = _activePeerChat.asStateFlow()

    private val _peerChatLoading = MutableStateFlow(false)
    val peerChatLoading: StateFlow<Boolean> = _peerChatLoading.asStateFlow()

    private val _peerChatError = MutableStateFlow<String?>(null)
    val peerChatError: StateFlow<String?> = _peerChatError.asStateFlow()

    private val _peerChatResuming = MutableStateFlow(false)
    val peerChatResuming: StateFlow<Boolean> = _peerChatResuming.asStateFlow()

    private val _peerChatReplying = MutableStateFlow(false)
    val peerChatReplying: StateFlow<Boolean> = _peerChatReplying.asStateFlow()

    private val _peerChatLiveTailing = MutableStateFlow(true)
    val peerChatLiveTailing: StateFlow<Boolean> = _peerChatLiveTailing.asStateFlow()

    private val _sources = MutableStateFlow<List<HarnessSourceUi>>(emptyList())
    val sources: StateFlow<List<HarnessSourceUi>> = _sources.asStateFlow()

    private val _sourcesOutput = MutableStateFlow("")
    val sourcesOutput: StateFlow<String> = _sourcesOutput.asStateFlow()

    private val _blobStores = MutableStateFlow<List<HarnessBlobStoreUi>>(emptyList())
    val blobStores: StateFlow<List<HarnessBlobStoreUi>> = _blobStores.asStateFlow()

    private val _memoryOutput = MutableStateFlow("")
    val memoryOutput: StateFlow<String> = _memoryOutput.asStateFlow()

    private val _skills = MutableStateFlow<List<HarnessSkillUi>>(emptyList())
    val skills: StateFlow<List<HarnessSkillUi>> = _skills.asStateFlow()

    private val _roles = MutableStateFlow<List<HarnessRoleUi>>(emptyList())
    val roles: StateFlow<List<HarnessRoleUi>> = _roles.asStateFlow()

    private val _activeRole = MutableStateFlow("")
    val activeRole: StateFlow<String> = _activeRole.asStateFlow()

    private val _mcpServers = MutableStateFlow<List<HarnessMcpServerUi>>(emptyList())
    val mcpServers: StateFlow<List<HarnessMcpServerUi>> = _mcpServers.asStateFlow()

    private val _plugins = MutableStateFlow<List<HarnessPluginUi>>(emptyList())
    val plugins: StateFlow<List<HarnessPluginUi>> = _plugins.asStateFlow()

    private val _sessions = MutableStateFlow<List<HarnessSessionSummaryUi>>(emptyList())
    val sessions: StateFlow<List<HarnessSessionSummaryUi>> = _sessions.asStateFlow()

    private val _activeSessionId = MutableStateFlow("mobile-" + UUID.randomUUID().toString().substring(0, 8))
    val activeSessionId: StateFlow<String> = _activeSessionId.asStateFlow()

    private val _messages = MutableStateFlow<List<UiMessage>>(emptyList())
    val messages: StateFlow<List<UiMessage>> = _messages.asStateFlow()

    private val _streamingState = MutableStateFlow<StreamingUiState?>(null)
    val streamingState: StateFlow<StreamingUiState?> = _streamingState.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _errorBanner = MutableStateFlow<String?>(null)
    val errorBanner: StateFlow<String?> = _errorBanner.asStateFlow()

    // ── Web Harness Parity State Flows ────────────────────────────────────────

    private val _slashCommands = MutableStateFlow<List<HarnessSlashCommandUi>>(emptyList())
    val slashCommands: StateFlow<List<HarnessSlashCommandUi>> = _slashCommands.asStateFlow()

    private val _contextBudget = MutableStateFlow(HarnessContextBudgetUi())
    val contextBudget: StateFlow<HarnessContextBudgetUi> = _contextBudget.asStateFlow()

    private val _sessionState = MutableStateFlow(HarnessSessionStateUi())
    val sessionState: StateFlow<HarnessSessionStateUi> = _sessionState.asStateFlow()

    private val _pendingAttachments = MutableStateFlow<List<HarnessAttachmentUi>>(emptyList())
    val pendingAttachments: StateFlow<List<HarnessAttachmentUi>> = _pendingAttachments.asStateFlow()

    private val _lastUsage = MutableStateFlow<HarnessUsageUi?>(null)
    val lastUsage: StateFlow<HarnessUsageUi?> = _lastUsage.asStateFlow()

    private val _subagentPolicy = MutableStateFlow(HarnessSubagentPolicyUi())
    val subagentPolicy: StateFlow<HarnessSubagentPolicyUi> = _subagentPolicy.asStateFlow()

    private val _leadFailover = MutableStateFlow(HarnessFailoverLadderUi())
    val leadFailover: StateFlow<HarnessFailoverLadderUi> = _leadFailover.asStateFlow()

    private val _childFailover = MutableStateFlow(HarnessFailoverLadderUi())
    val childFailover: StateFlow<HarnessFailoverLadderUi> = _childFailover.asStateFlow()

    private val _permissionRows = MutableStateFlow<List<HarnessPermissionRowUi>>(emptyList())
    val permissionRows: StateFlow<List<HarnessPermissionRowUi>> = _permissionRows.asStateFlow()

    private val _hooksSummary = MutableStateFlow("")
    val hooksSummary: StateFlow<String> = _hooksSummary.asStateFlow()

    private val _enforcers = MutableStateFlow(HarnessEnforcersUi())
    val enforcers: StateFlow<HarnessEnforcersUi> = _enforcers.asStateFlow()

    private val _autoCompact = MutableStateFlow(HarnessAutoCompactUi())
    val autoCompact: StateFlow<HarnessAutoCompactUi> = _autoCompact.asStateFlow()

    private val _sessionReminders = MutableStateFlow<List<String>>(emptyList())
    val sessionReminders: StateFlow<List<String>> = _sessionReminders.asStateFlow()

    private val _projectReminders = MutableStateFlow<List<String>>(emptyList())
    val projectReminders: StateFlow<List<String>> = _projectReminders.asStateFlow()

    private val _loops = MutableStateFlow<List<HarnessLoopUi>>(emptyList())
    val loops: StateFlow<List<HarnessLoopUi>> = _loops.asStateFlow()

    private val _queueItems = MutableStateFlow<List<HarnessQueueItemUi>>(emptyList())
    val queueItems: StateFlow<List<HarnessQueueItemUi>> = _queueItems.asStateFlow()

    private val _insightsOutput = MutableStateFlow("")
    val insightsOutput: StateFlow<String> = _insightsOutput.asStateFlow()

    private val _costOutput = MutableStateFlow("")
    val costOutput: StateFlow<String> = _costOutput.asStateFlow()

    private val _remoteComputerPeer = MutableStateFlow<String?>(null)
    val remoteComputerPeer: StateFlow<String?> = _remoteComputerPeer.asStateFlow()

    private val _remoteComputer = MutableStateFlow<HarnessPeerComputerResultUi?>(null)
    val remoteComputer: StateFlow<HarnessPeerComputerResultUi?> = _remoteComputer.asStateFlow()

    private val _remoteComputerLoading = MutableStateFlow(false)
    val remoteComputerLoading: StateFlow<Boolean> = _remoteComputerLoading.asStateFlow()

    private val _usageQuotaOutput = MutableStateFlow("")
    val usageQuotaOutput: StateFlow<String> = _usageQuotaOutput.asStateFlow()

    private val _dashboardOutput = MutableStateFlow("")
    val dashboardOutput: StateFlow<String> = _dashboardOutput.asStateFlow()

    private val _sessionMetrics = MutableStateFlow(HarnessSessionMetricsUi())
    val sessionMetrics: StateFlow<HarnessSessionMetricsUi> = _sessionMetrics.asStateFlow()

    private val _todos = MutableStateFlow<List<HarnessTodoItemUi>>(emptyList())
    val todos: StateFlow<List<HarnessTodoItemUi>> = _todos.asStateFlow()

    private val _progressOutput = MutableStateFlow("")
    val progressOutput: StateFlow<String> = _progressOutput.asStateFlow()

    private val _timelineOutput = MutableStateFlow("")
    val timelineOutput: StateFlow<String> = _timelineOutput.asStateFlow()

    private val _subagentsOutput = MutableStateFlow("")
    val subagentsOutput: StateFlow<String> = _subagentsOutput.asStateFlow()

    private val _logs = MutableStateFlow<List<HarnessLogEntryUi>>(emptyList())
    val logs: StateFlow<List<HarnessLogEntryUi>> = _logs.asStateFlow()

    private val _selectedLogContent = MutableStateFlow("")
    val selectedLogContent: StateFlow<String> = _selectedLogContent.asStateFlow()

    private val _remoteProcesses = MutableStateFlow<List<HarnessRemoteProcessUi>>(emptyList())
    val remoteProcesses: StateFlow<List<HarnessRemoteProcessUi>> = _remoteProcesses.asStateFlow()

    private val _remoteProcessOutput = MutableStateFlow("")
    val remoteProcessOutput: StateFlow<String> = _remoteProcessOutput.asStateFlow()

    private val _remoteEnforcers = MutableStateFlow(HarnessEnforcersUi())
    val remoteEnforcers: StateFlow<HarnessEnforcersUi> = _remoteEnforcers.asStateFlow()

    private val _remoteTerminals = MutableStateFlow<List<HarnessRemoteTerminalSessionUi>>(emptyList())
    val remoteTerminals: StateFlow<List<HarnessRemoteTerminalSessionUi>> = _remoteTerminals.asStateFlow()

    private val _remoteTerminalTranscript = MutableStateFlow("")
    val remoteTerminalTranscript: StateFlow<String> = _remoteTerminalTranscript.asStateFlow()

    private val _remoteCompanions = MutableStateFlow(HarnessCompanionStatusUi())
    val remoteCompanions: StateFlow<HarnessCompanionStatusUi> = _remoteCompanions.asStateFlow()

    private val _integrationProviders = MutableStateFlow<List<HarnessIntegrationProviderUi>>(emptyList())
    val integrationProviders: StateFlow<List<HarnessIntegrationProviderUi>> = _integrationProviders.asStateFlow()

    private val _obsidianVaults = MutableStateFlow<List<HarnessObsidianVaultUi>>(emptyList())
    val obsidianVaults: StateFlow<List<HarnessObsidianVaultUi>> = _obsidianVaults.asStateFlow()

    private val _erpConnections = MutableStateFlow<List<HarnessErpConnectionUi>>(emptyList())
    val erpConnections: StateFlow<List<HarnessErpConnectionUi>> = _erpConnections.asStateFlow()

    private val _integrationsOutput = MutableStateFlow("")
    val integrationsOutput: StateFlow<String> = _integrationsOutput.asStateFlow()

    private val _channelProviders = MutableStateFlow<List<HarnessChannelProviderUi>>(emptyList())
    val channelProviders: StateFlow<List<HarnessChannelProviderUi>> = _channelProviders.asStateFlow()

    private val _channelConnections = MutableStateFlow<List<HarnessChannelConnectionUi>>(emptyList())
    val channelConnections: StateFlow<List<HarnessChannelConnectionUi>> = _channelConnections.asStateFlow()

    private val _channelControlPlaneUrl = MutableStateFlow("")
    val channelControlPlaneUrl: StateFlow<String> = _channelControlPlaneUrl.asStateFlow()

    private val _channelsOutput = MutableStateFlow("")
    val channelsOutput: StateFlow<String> = _channelsOutput.asStateFlow()

    private val _storageOverview = MutableStateFlow(HarnessStorageOverviewUi())
    val storageOverview: StateFlow<HarnessStorageOverviewUi> = _storageOverview.asStateFlow()

    private val _storageEntries = MutableStateFlow<List<HarnessDiskEntryUi>>(emptyList())
    val storageEntries: StateFlow<List<HarnessDiskEntryUi>> = _storageEntries.asStateFlow()

    private val _storageBrowsePath = MutableStateFlow("")
    val storageBrowsePath: StateFlow<String> = _storageBrowsePath.asStateFlow()

    private val _gcOutput = MutableStateFlow("")
    val gcOutput: StateFlow<String> = _gcOutput.asStateFlow()

    private val _gcConfigJson = MutableStateFlow("")
    val gcConfigJson: StateFlow<String> = _gcConfigJson.asStateFlow()

    private var activeTurnId: String? = null
    private val kourierNotificationManager = KourierNotificationManager(application)

    private val _kourierSnapshot = MutableStateFlow(HarnessKourierSnapshotUi())
    val kourierSnapshot: StateFlow<HarnessKourierSnapshotUi> = _kourierSnapshot.asStateFlow()

    private val _kourierModels = MutableStateFlow<List<HarnessKourierModelUi>>(emptyList())
    val kourierModels: StateFlow<List<HarnessKourierModelUi>> = _kourierModels.asStateFlow()

    private val _kourierLoading = MutableStateFlow(false)
    val kourierLoading: StateFlow<Boolean> = _kourierLoading.asStateFlow()

    private val _kourierError = MutableStateFlow<String?>(null)
    val kourierError: StateFlow<String?> = _kourierError.asStateFlow()

    private val _kourierNotificationsEnabled = MutableStateFlow(
        runCatching { kourierNotificationManager.notificationsEnabled }.getOrDefault(true)
    )
    val kourierNotificationsEnabled: StateFlow<Boolean> = _kourierNotificationsEnabled.asStateFlow()

    private val _kourierBackgroundMonitorEnabled = MutableStateFlow(
        runCatching { kourierNotificationManager.backgroundMonitorEnabled }.getOrDefault(false)
    )
    val kourierBackgroundMonitorEnabled: StateFlow<Boolean> = _kourierBackgroundMonitorEnabled.asStateFlow()

    private val _pendingNavigationRoute = MutableStateFlow<String?>(null)
    val pendingNavigationRoute: StateFlow<String?> = _pendingNavigationRoute.asStateFlow()

    private var harnessBootstrapped = false
    private var pendingChatLaunch: ai.kompile.chat.local.android.harness.ChatDeepLinkTarget? = null

    private var activeChatJob: Job? = null
    private var oauthPollJob: Job? = null
    private var kourierPollJob: Job? = null
    private var peerChatTailJob: Job? = null
    private var peerChatFastTailUntilMs: Long = 0L

    init {
        runCatching { kourierNotificationManager.ensureChannels() }
        refreshAll()
        startKourierPolling()
        if (_kourierBackgroundMonitorEnabled.value) {
            runCatching { KourierMonitorForegroundService.start(getApplication()) }
        }
    }

    fun clearBanners() {
        _statusBanner.value = null
        _errorBanner.value = null
    }

    fun refreshAll() {
        viewModelScope.launch {
            refreshProvidersAndConfig()
            ensurePeersAndChatsLoaded(forcePeerRefresh = true, quiet = true)
            refreshSourcesAndBlobs()
            refreshComponents()
            runCatching { _sessions.value = HarnessJsonParser.parseSessions(gateway.callJson("sessions.list")) }
            refreshSlashCommands()
            refreshSessionStateAndBudget()
            harnessBootstrapped = true
            val queued = pendingChatLaunch
            if (queued != null) {
                pendingChatLaunch = null
                executeChatLaunch(queued)
            }
        }
    }

    private fun json(vararg pairs: Pair<String, Any?>): String {
        val map = LinkedHashMap<String, Any?>()
        for ((k, v) in pairs) {
            if (v != null) map[k] = v
        }
        return HarnessJsonParser.writeJson(map)
    }

    // ── Providers, Auth & Route Selection ─────────────────────────────────────

    fun refreshProvidersAndConfig() {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson("providers.list")
                val (list, cfg) = HarnessJsonParser.parseProviders(raw)
                _providers.value = list
                _activeConfig.value = cfg
                _harnessAvailable.value = true
            }.onFailure { err ->
                _harnessAvailable.value = false
                _providers.value = listOf(
                    HarnessProviderUi(
                        id = "kompile-local",
                        label = "On-Device Local Model (SDX)",
                        kind = "local",
                        connected = true,
                        statusText = "Local hardware-accelerated inference",
                    )
                )
                _statusBanner.value = "AOT harness unavailable (${err.message ?: "not packaged"}); local SDX model remains active."
            }
        }
    }

    fun selectRoute(
        provider: String,
        model: String = "",
        baseUrl: String = "",
        credentialName: String = "",
        thinking: String = "",
    ) {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val payload = json(
                    "provider" to provider,
                    "model" to if (model.isNotBlank() || provider == "kompile-local") model else null,
                    "baseUrl" to baseUrl.takeIf(String::isNotBlank),
                    "credentialName" to credentialName.takeIf(String::isNotBlank),
                    "thinking" to thinking.takeIf(String::isNotBlank),
                )
                val obj = HarnessJsonParser.parseObject(gateway.callJson("config.set", payload))
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error", "Failed to update route"))
                }
                _activeConfig.value = HarnessJsonParser.parseConfig(HarnessJsonParser.obj(obj, "config"))
                _statusBanner.value = if (_activeConfig.value.isLocalRoute) {
                    "Switched chat route to On-Device Local Model (SDX)"
                } else {
                    "Switched chat route to $provider${if (model.isNotBlank()) " / $model" else ""}"
                }
                _errorBanner.value = null
            }.onFailure {
                if (provider == "kompile-local") {
                    _activeConfig.value = _activeConfig.value.copy(provider = "kompile-local")
                } else {
                    _errorBanner.value = it.message ?: "Failed to update route"
                }
            }
            _busy.value = false
        }
    }

    fun discoverModelsForProvider(providerId: String, baseUrl: String = "", peerName: String = "") {
        viewModelScope.launch {
            _modelsLoading.value = true
            _modelsMessage.value = null
            _modelsErrors.value = emptyList()
            runCatching {
                val payload = json(
                    "provider" to providerId,
                    "baseUrl" to baseUrl.takeIf(String::isNotBlank),
                    "peer" to peerName.trim().takeIf { it.isNotBlank() && !it.equals("all", ignoreCase = true) },
                )
                val discovery = HarnessJsonParser.parseModelDiscovery(gateway.callJson("providers.models", payload))
                _discoveredModels.value = discovery.models
                _modelsMessage.value = discovery.message.takeIf(String::isNotBlank)
                _modelsErrors.value = discovery.peerErrors
                if (providerId.equals("kompile-peer", ignoreCase = true) && peerName.isBlank()) {
                    _peerModels.value = discovery.models
                    _peerModelsErrors.value = discovery.peerErrors
                    _peerModelsMessage.value = discovery.message.takeIf(String::isNotBlank)
                }
                _errorBanner.value = null
            }.onFailure {
                _discoveredModels.value = emptyList()
                _modelsMessage.value = it.message ?: "Model discovery failed"
                _modelsErrors.value = listOfNotNull(it.message)
                _errorBanner.value = "Model discovery failed: ${it.message}"
            }
            _modelsLoading.value = false
        }
    }

    fun saveApiKey(providerId: String, apiKey: String, credentialName: String = "") {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val payload = json(
                    "provider" to providerId,
                    "apiKey" to apiKey,
                    "credentialName" to credentialName.takeIf(String::isNotBlank),
                    "activate" to true,
                )
                val obj = HarnessJsonParser.parseObject(gateway.callJson("auth.api_key", payload))
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error", "Failed to save API key"))
                }
                _statusBanner.value = HarnessJsonParser.str(obj, "message", "Saved API key for $providerId")
                _errorBanner.value = null
                refreshProvidersAndConfig()
            }.onFailure {
                _errorBanner.value = it.message ?: "Failed to save API key"
            }
            _busy.value = false
        }
    }

    fun switchCredential(providerId: String, credentialName: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("auth.switch", json("provider" to providerId, "credentialName" to credentialName))
                )
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error", "Failed to switch credential"))
                }
                _statusBanner.value = HarnessJsonParser.str(obj, "message", "Switched credential")
                refreshProvidersAndConfig()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun logoutProvider(providerId: String, credentialName: String = "") {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson(
                        "auth.logout",
                        json("provider" to providerId, "credentialName" to credentialName.takeIf(String::isNotBlank)),
                    )
                )
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error", "Logout failed"))
                }
                _statusBanner.value = HarnessJsonParser.str(obj, "message", "Signed out of $providerId")
                refreshProvidersAndConfig()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun startOAuthLogin(
        providerId: String,
        method: String = "",
        manual: Boolean = false,
        credentialName: String = "",
    ) {
        oauthPollJob?.cancel()
        viewModelScope.launch {
            runCatching {
                val payload = json(
                    "provider" to providerId,
                    "method" to method.takeIf(String::isNotBlank),
                    "manual" to manual,
                    "credentialName" to credentialName.takeIf(String::isNotBlank),
                )
                val obj = HarnessJsonParser.parseObject(gateway.callJson("auth.oauth_start", payload))
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error", "Could not start OAuth login"))
                }
                val sessionId = HarnessJsonParser.str(obj, "sessionId")
                _oauthSession.value = HarnessOAuthSessionUi(
                    sessionId = sessionId,
                    provider = providerId,
                    status = "running",
                    statusMessage = "Starting $providerId sign-in…",
                )
                pollOAuthSession(sessionId, providerId)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    private fun pollOAuthSession(sessionId: String, providerId: String) {
        oauthPollJob = viewModelScope.launch {
            while (isActive) {
                val raw = runCatching {
                    gateway.callJson("auth.oauth_poll", json("sessionId" to sessionId, "timeoutMs" to 400L))
                }.getOrNull() ?: break
                val obj = HarnessJsonParser.parseObject(raw)
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    _oauthSession.value = _oauthSession.value?.copy(
                        status = "failed",
                        error = HarnessJsonParser.str(obj, "error", "OAuth poll failed"),
                    )
                    break
                }
                var current = _oauthSession.value ?: HarnessOAuthSessionUi(sessionId, providerId)
                for (entry in HarnessJsonParser.list(obj, "events")) {
                    val ev = entry as? Map<*, *> ?: continue
                    when (HarnessJsonParser.str(ev, "type")) {
                        "info" -> current = current.copy(statusMessage = HarnessJsonParser.str(ev, "message"))
                        "url" -> current = current.copy(
                            authUrl = HarnessJsonParser.str(ev, "url").takeIf(String::isNotBlank),
                            instructions = HarnessJsonParser.str(ev, "instructions").takeIf(String::isNotBlank),
                        )
                        "device_code" -> current = current.copy(
                            deviceUserCode = HarnessJsonParser.str(ev, "userCode").takeIf(String::isNotBlank),
                            deviceVerificationUri = HarnessJsonParser.str(ev, "verificationUri").takeIf(String::isNotBlank),
                        )
                        "prompt" -> current = current.copy(
                            promptId = HarnessJsonParser.str(ev, "promptId").takeIf(String::isNotBlank),
                            promptMessage = HarnessJsonParser.str(ev, "message").takeIf(String::isNotBlank),
                            promptSecret = HarnessJsonParser.bool(ev, "secret"),
                        )
                        "done" -> {
                            val ok = HarnessJsonParser.bool(ev, "ok")
                            val resObj = HarnessJsonParser.obj(ev, "result")
                            val msg = HarnessJsonParser.str(resObj, "message").ifBlank {
                                HarnessJsonParser.str(ev, "error", if (ok) "Signed in!" else "Sign-in failed")
                            }
                            current = current.copy(
                                status = if (ok) "completed" else "failed",
                                statusMessage = msg,
                                error = if (ok) null else msg,
                            )
                            if (ok) {
                                _statusBanner.value = msg
                                refreshProvidersAndConfig()
                            }
                        }
                    }
                }
                val status = HarnessJsonParser.str(obj, "status", current.status)
                current = current.copy(status = status)
                _oauthSession.value = current
                if (status != "running") break
                delay(150L)
            }
        }
    }

    fun submitOAuthReply(value: String) {
        val session = _oauthSession.value ?: return
        viewModelScope.launch {
            runCatching {
                gateway.callJson(
                    "auth.oauth_reply",
                    json("sessionId" to session.sessionId, "promptId" to session.promptId.orEmpty(), "value" to value),
                )
                _oauthSession.value = session.copy(promptId = null, promptMessage = null)
            }
        }
    }

    fun cancelOAuthLogin() {
        val session = _oauthSession.value
        oauthPollJob?.cancel()
        _oauthSession.value = null
        if (session != null && session.status == "running") {
            viewModelScope.launch {
                runCatching { gateway.callJson("auth.oauth_cancel", json("sessionId" to session.sessionId)) }
            }
        }
    }

    fun dismissOAuthDialog() {
        if (_oauthSession.value?.status == "running") cancelOAuthLogin() else _oauthSession.value = null
    }

    // ── Peers ─────────────────────────────────────────────────────────────────

    fun refreshPeers() {
        viewModelScope.launch {
            runCatching {
                _peers.value = HarnessJsonParser.parsePeers(gateway.callJson("peer.execute", json("action" to "list")))
            }
        }
    }

    fun initPeerIdentity() {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("peer.execute", json("action" to "init", "confirmed" to true))
                )
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
                _peerOutput.value = "Peer identity initialized.\nFingerprint: ${HarnessJsonParser.str(obj, "fingerprint")}"
                _statusBanner.value = "Peer TLS identity ready"
                refreshPeers()
            }.onFailure { _errorBanner.value = it.message }
            _busy.value = false
        }
    }

    fun discoverLanPeers() {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val found = HarnessJsonParser.parseDiscoveredPeers(
                    gateway.callJson("peer.execute", json("action" to "discover", "timeoutMs" to 1500))
                )
                _discoveredPeers.value = found
                _statusBanner.value = "LAN scan found ${found.size} peer${if (found.size == 1) "" else "s"}"
            }.onFailure { _errorBanner.value = it.message }
            _busy.value = false
        }
    }

    fun addPeer(
        name: String,
        address: String,
        fingerprint: String = "",
        tokenFile: String = "",
        token: String = "",
    ) {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val normalizedAddress = KourierJsonParser.normalizePeerAddress(address)
                val payload = json(
                    "action" to "add",
                    "peer" to name.trim(),
                    "address" to normalizedAddress.takeIf(String::isNotBlank),
                    "fingerprint" to fingerprint.trim().takeIf(String::isNotBlank),
                    "tokenFile" to tokenFile.trim().takeIf(String::isNotBlank),
                    "token" to token.trim().takeIf(String::isNotBlank),
                    "confirmed" to true,
                )
                val raw = gateway.callJson("peer.execute", payload)
                val obj = HarnessJsonParser.parseObject(raw)
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
                _statusBanner.value = "Paired peer '$name' — syncing Kourier events & alerts"
                _peerOutput.value = raw
                refreshPeers()
                refreshProvidersAndConfig()
                refreshKourier()
                refreshKourierModels()
            }.onFailure { _errorBanner.value = it.message }
            _busy.value = false
        }
    }

    fun removePeer(name: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("peer.execute", json("action" to "remove", "peer" to name, "confirmed" to true))
                refreshPeers()
                refreshProvidersAndConfig()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun syncPeer(name: String, apply: Boolean, components: List<String> = listOf("skills", "memories", "roles", "transcripts")) {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val raw = gateway.callJson(
                    "peer.execute",
                    json(
                        "action" to "sync",
                        "peer" to name,
                        "dryRun" to !apply,
                        "confirmed" to apply,
                        "components" to components,
                    ),
                )
                val obj = HarnessJsonParser.parseObject(raw)
                _peerOutput.value = raw
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
                _statusBanner.value = if (apply) "Synced with peer '$name'" else "Sync preview ready for '$name'"
                if (apply) {
                    refreshComponents()
                    refreshSessions()
                }
            }.onFailure { _errorBanner.value = it.message }
            _busy.value = false
        }
    }

    fun loadPeerModels(peerName: String = "all") {
        val target = peerName.trim().ifBlank { "all" }
        _peerModelsFilterPeer.value = target
        viewModelScope.launch {
            _peerModelsLoading.value = true
            _peerModelsMessage.value = null
            _errorBanner.value = null
            runCatching {
                val payload = json(
                    "provider" to "kompile-peer",
                    "peer" to target.takeUnless { it.equals("all", ignoreCase = true) },
                )
                val raw = gateway.callJson("providers.models", payload)
                val discovery = HarnessJsonParser.parseModelDiscovery(raw)
                _peerModels.value = discovery.models
                _peerModelsErrors.value = discovery.peerErrors
                _peerModelsMessage.value = discovery.message.takeIf(String::isNotBlank)
                val scopeLabel = if (target.equals("all", ignoreCase = true)) "all peers" else target
                _statusBanner.value = if (discovery.models.isNotEmpty()) {
                    "Found ${discovery.models.size} model${if (discovery.models.size == 1) "" else "s"} on $scopeLabel"
                } else {
                    discovery.message.ifBlank { "No models exposed by $scopeLabel" }
                }
            }.onFailure { err ->
                _peerModels.value = emptyList()
                _peerModelsErrors.value = listOf(err.message ?: "Failed to discover peer models")
                _peerModelsMessage.value = err.message
                _errorBanner.value = err.message
            }
            _peerModelsLoading.value = false
        }
    }

    fun listPeerModels(peerName: String = "all") {
        loadPeerModels(peerName)
    }

    fun startPeerChatWithModel(
        model: HarnessModelUi,
        startNewSession: Boolean = true,
        onReady: () -> Unit = {},
    ) {
        val qualifiedId = model.id.trim()
        if (qualifiedId.isBlank()) return
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val payload = json(
                    "provider" to "kompile-peer",
                    "model" to qualifiedId,
                )
                val obj = HarnessJsonParser.parseObject(gateway.callJson("config.set", payload))
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error", "Failed to select peer model"))
                }
                _activeConfig.value = HarnessJsonParser.parseConfig(HarnessJsonParser.obj(obj, "config"))
                if (startNewSession) {
                    newSession()
                }
                _statusBanner.value = "Switched chat to peer model $qualifiedId"
                _errorBanner.value = null
                onReady()
            }.onFailure { err ->
                _errorBanner.value = err.message ?: "Failed to select peer model"
            }
            _busy.value = false
        }
    }

    fun resumePeerChat(
        peerName: String,
        sessionId: String,
        source: String = "kompile",
        forceNew: Boolean = false,
        onResumed: () -> Unit = {},
    ) {
        if (peerName.isBlank() || sessionId.isBlank()) return
        viewModelScope.launch {
            _peerChatResuming.value = true
            _peerChatError.value = null
            runCatching {
                val payload = json(
                    "action" to "chat_resume",
                    "peer" to peerName,
                    "sessionId" to sessionId,
                    "source" to source.ifBlank { "kompile" },
                    "forceNew" to forceNew,
                )
                val resumed = HarnessJsonParser.parsePeerChatResume(gateway.callJson("peer.execute", payload))
                // If still on local route without a model or peer route without model, keep user's active route;
                // open the materialized local session so turns appear immediately in Chat.
                val readObj = HarnessJsonParser.parseObject(
                    gateway.callJson("sessions.read", json("sessionId" to resumed.localSessionId))
                )
                if (HarnessJsonParser.bool(readObj, "ok")) {
                    val loaded = HarnessJsonParser.list(readObj, "turns").mapNotNull { entry ->
                        val t = entry as? Map<*, *> ?: return@mapNotNull null
                        val role = HarnessJsonParser.str(t, "role", "assistant")
                        val rawContent = HarnessJsonParser.str(t, "content")
                        UiMessage(
                            role = role,
                            content = if (role == "compaction") formatCompactionDivider(rawContent) else rawContent,
                        )
                    }
                    _activeSessionId.value = resumed.localSessionId
                    _messages.value = loaded
                    _streamingState.value = null
                }
                _activePeerChat.value = null
                refreshSessions()
                refreshSessionStateAndBudget()
                _statusBanner.value = if (resumed.reused) {
                    "Reopened peer chat '${resumed.title}' from ${resumed.peer}"
                } else {
                    "Imported ${resumed.turnsImported} turn${if (resumed.turnsImported == 1) "" else "s"} from ${resumed.peer} ('${resumed.title}')"
                }
                onResumed()
            }.onFailure { err ->
                _peerChatError.value = err.message ?: "Failed to resume peer chat"
                _errorBanner.value = _peerChatError.value
            }
            _peerChatResuming.value = false
        }
    }

    fun replyToActivePeerChat(prompt: String) {
        val current = _activePeerChat.value ?: return
        val trimmed = prompt.trim()
        if (trimmed.isEmpty() || _peerChatReplying.value) return
        viewModelScope.launch {
            _peerChatReplying.value = true
            _peerChatError.value = null
            runCatching {
                val raw = withContext(Dispatchers.IO) {
                    gateway.callJson(
                        "kourier.session_prompt",
                        json(
                            "peer" to current.peer,
                            "sessionId" to current.sessionId,
                            "prompt" to trimmed,
                            "source" to current.source.ifBlank { "kompile" },
                        ),
                    )
                }
                val obj = HarnessJsonParser.parseObject(raw)
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error").ifBlank { "Failed to send reply to peer session" })
                }
                _statusBanner.value = "Sent message to ${current.peer} (${current.title.ifBlank { current.sessionId }})"
                peerChatFastTailUntilMs = System.currentTimeMillis() + 30_000L
                _peerChatLiveTailing.value = true
                startPeerChatLiveTail()
                delay(400L)
                pollActivePeerChatTail()
            }.onFailure { err ->
                _peerChatError.value = err.message ?: "Failed to send reply to peer session"
            }
            _peerChatReplying.value = false
        }
    }

    fun searchPeers(query: String) {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val raw = gateway.callJson("peer.execute", json("action" to "search", "query" to query))
                val obj = HarnessJsonParser.parseObject(raw)
                _peerOutput.value = raw
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
            }.onFailure { _errorBanner.value = it.message }
            _busy.value = false
        }
    }

    /**
     * Ensures local sessions, paired peers, and connected-peer chats are loaded so opening
     * the Chats browser immediately renders everything reachable from paired peers by default.
     */
    fun ensurePeersAndChatsLoaded(forcePeerRefresh: Boolean = false, quiet: Boolean = false) {
        viewModelScope.launch {
            refreshSessions()
            val currentPeers = if (forcePeerRefresh || _peers.value.isEmpty()) {
                runCatching {
                    HarnessJsonParser.parsePeers(gateway.callJson("peer.execute", json("action" to "list")))
                }.onSuccess { parsed ->
                    _peers.value = parsed
                }.getOrDefault(_peers.value)
            } else {
                _peers.value
            }
            if (currentPeers.isNotEmpty() && !_peerChatsLoading.value && (_peerChats.value.isEmpty() || forcePeerRefresh)) {
                loadPeerChats(peerName = "all", quiet = quiet)
            }
        }
    }

    fun loadPeerChats(
        peerName: String = "all",
        query: String = "",
        source: String = "",
        limit: Int = _peerChatsLimit.value.coerceAtLeast(100),
        quiet: Boolean = false,
        silent: Boolean = false,
    ) {
        val target = peerName.trim().ifBlank { "all" }
        val trimmedQuery = query.trim()
        val safeLimit = limit.coerceIn(20, 200)
        if (silent && _peerChatsLoading.value) return
        _peerChatsFilterPeer.value = target
        _peerChatsQuery.value = trimmedQuery
        _peerChatsLimit.value = safeLimit
        viewModelScope.launch {
            if (!silent) {
                _peerChatsLoading.value = true
                if (!quiet) _errorBanner.value = null
            }
            runCatching {
                val payload = json(
                    "action" to "chats",
                    "peer" to target,
                    "query" to trimmedQuery.takeIf(String::isNotBlank),
                    "source" to source.trim().takeIf(String::isNotBlank),
                    "includeNative" to true,
                    "limit" to safeLimit,
                )
                val raw = withContext(Dispatchers.IO) { gateway.callJson("peer.execute", payload) }
                val parsed = HarnessJsonParser.parsePeerChats(raw)
                if (parsed.chats != _peerChats.value) {
                    _peerChats.value = parsed.chats
                }
                _peerChatsTotal.value = parsed.total.coerceAtLeast(parsed.chats.size)
                if (!silent || parsed.peerErrors.isEmpty()) {
                    _peerChatsErrors.value = parsed.peerErrors
                }
                if (!quiet && !silent) {
                    val scopeLabel = if (target.equals("all", ignoreCase = true)) "all peers" else target
                    _statusBanner.value = "Loaded ${parsed.chats.size} chat${if (parsed.chats.size == 1) "" else "s"} from $scopeLabel"
                }
            }.onFailure { err ->
                if (!silent) {
                    _peerChatsErrors.value = listOf(err.message ?: "Failed to load peer chats")
                    if (!quiet) _errorBanner.value = err.message
                }
            }
            if (!silent) {
                _peerChatsLoading.value = false
            }
        }
    }

    fun searchPeerChats(query: String, peerName: String = "all") {
        val trimmed = query.trim()
        if (trimmed == _peerChatsQuery.value && !_peerChats.value.isEmpty() && peerName.equals(_peerChatsFilterPeer.value, ignoreCase = true)) {
            return
        }
        loadPeerChats(
            peerName = peerName,
            query = trimmed,
            limit = if (trimmed.isNotEmpty()) 200 else _peerChatsLimit.value.coerceAtLeast(100),
            quiet = true,
        )
    }

    fun loadMorePeerChats(step: Int = 50) {
        val nextLimit = (_peerChatsLimit.value + step).coerceAtMost(200)
        if (nextLimit == _peerChatsLimit.value && _peerChats.value.size >= _peerChatsTotal.value) return
        loadPeerChats(
            peerName = _peerChatsFilterPeer.value,
            query = _peerChatsQuery.value,
            limit = nextLimit,
            quiet = true,
        )
    }

    fun openPeerChat(peerName: String, sessionId: String, source: String = "kompile", limit: Int = 100) {
        if (peerName.isBlank() || sessionId.isBlank()) return
        stopPeerChatLiveTail()
        viewModelScope.launch {
            _peerChatLoading.value = true
            _peerChatError.value = null
            runCatching {
                val payload = json(
                    "action" to "chat_read",
                    "peer" to peerName,
                    "sessionId" to sessionId,
                    "source" to source.ifBlank { "kompile" },
                    "limit" to limit,
                )
                val transcript = HarnessJsonParser.parsePeerChatTranscript(gateway.callJson("peer.execute", payload))
                _activePeerChat.value = transcript
                if (_peerChatLiveTailing.value) {
                    startPeerChatLiveTail()
                }
            }.onFailure { err ->
                _peerChatError.value = err.message ?: "Failed to read peer chat"
                _errorBanner.value = _peerChatError.value
            }
            _peerChatLoading.value = false
        }
    }

    fun setPeerChatLiveTailing(enabled: Boolean) {
        _peerChatLiveTailing.value = enabled
        if (enabled && _activePeerChat.value != null) {
            startPeerChatLiveTail()
        } else {
            stopPeerChatLiveTail()
        }
    }

    private fun startPeerChatLiveTail() {
        peerChatTailJob?.cancel()
        if (!_peerChatLiveTailing.value) return
        peerChatTailJob = viewModelScope.launch {
            while (isActive && _peerChatLiveTailing.value) {
                val current = _activePeerChat.value ?: break
                val isFast = current.externallyActive ||
                    current.turns.lastOrNull()?.streaming == true ||
                    System.currentTimeMillis() < peerChatFastTailUntilMs
                delay(if (isFast) 750L else 2_000L)
                if (!_peerChatLiveTailing.value || _activePeerChat.value == null) break
                pollActivePeerChatTail()
            }
        }
    }

    private fun stopPeerChatLiveTail() {
        peerChatTailJob?.cancel()
        peerChatTailJob = null
    }

    private suspend fun pollActivePeerChatTail(limit: Int = 100) {
        val current = _activePeerChat.value ?: return
        if (_peerChatLoading.value) return
        runCatching {
            val payload = json(
                "action" to "chat_read",
                "peer" to current.peer,
                "sessionId" to current.sessionId,
                "source" to current.source.ifBlank { "kompile" },
                "limit" to limit,
            )
            val raw = withContext(Dispatchers.IO) { gateway.callJson("peer.execute", payload) }
            val latest = HarnessJsonParser.parsePeerChatTranscript(raw)
            val stillCurrent = _activePeerChat.value ?: return@runCatching
            val merged = PeerTranscriptTailMerge.merge(stillCurrent, latest)
            if (merged != null) {
                _activePeerChat.value = merged
            }
        }
    }

    fun refreshActivePeerChat(limit: Int = 100) {
        val current = _activePeerChat.value ?: return
        viewModelScope.launch {
            _peerChatLoading.value = true
            _peerChatError.value = null
            runCatching {
                val payload = json(
                    "action" to "chat_read",
                    "peer" to current.peer,
                    "sessionId" to current.sessionId,
                    "source" to current.source.ifBlank { "kompile" },
                    "limit" to limit,
                )
                val latest = HarnessJsonParser.parsePeerChatTranscript(gateway.callJson("peer.execute", payload))
                val stillCurrent = _activePeerChat.value
                _activePeerChat.value = if (stillCurrent != null) {
                    PeerTranscriptTailMerge.merge(stillCurrent, latest) ?: stillCurrent
                } else {
                    latest
                }
            }.onFailure { err ->
                _peerChatError.value = err.message ?: "Failed to refresh peer chat"
            }
            _peerChatLoading.value = false
        }
    }

    fun loadOlderPeerChatTurns(limit: Int = 100) {
        val current = _activePeerChat.value ?: return
        val before = current.nextBefore ?: return
        if (!current.hasMore || _peerChatLoading.value) return
        viewModelScope.launch {
            _peerChatLoading.value = true
            _peerChatError.value = null
            runCatching {
                val payload = json(
                    "action" to "chat_read",
                    "peer" to current.peer,
                    "sessionId" to current.sessionId,
                    "source" to current.source.ifBlank { "kompile" },
                    "limit" to limit,
                    "before" to before,
                )
                val older = HarnessJsonParser.parsePeerChatTranscript(gateway.callJson("peer.execute", payload))
                _activePeerChat.value = current.copy(
                    startIndex = older.startIndex,
                    totalTurns = older.totalTurns,
                    hasMore = older.hasMore,
                    nextBefore = older.nextBefore,
                    externallyActive = older.externallyActive,
                    activeReason = older.activeReason,
                    turns = older.turns + current.turns,
                )
            }.onFailure { err ->
                _peerChatError.value = err.message ?: "Failed to load older turns"
            }
            _peerChatLoading.value = false
        }
    }

    fun closePeerChat() {
        stopPeerChatLiveTail()
        _activePeerChat.value = null
        _peerChatError.value = null
    }

    // ── Sources & Blob Stores ─────────────────────────────────────────────────

    fun refreshSourcesAndBlobs() {
        viewModelScope.launch {
            runCatching {
                _sources.value = HarnessJsonParser.parseSources(
                    gateway.callJson("sources.execute", json("action" to "status", "json" to true))
                )
            }
            runCatching { _blobStores.value = HarnessJsonParser.parseBlobStores(gateway.callJson("blob.list")) }
        }
    }

    fun addSource(name: String, type: String, ref: String, mode: String = "read-write") {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val raw = gateway.callJson(
                    "sources.execute",
                    json(
                        "action" to "add",
                        "name" to name.trim(),
                        "type" to type.trim(),
                        "ref" to ref.trim(),
                        "mode" to mode,
                        "confirmed" to true,
                    ),
                )
                val obj = HarnessJsonParser.parseObject(raw)
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "output", HarnessJsonParser.str(obj, "error")))
                }
                _sourcesOutput.value = HarnessJsonParser.str(obj, "output")
                _statusBanner.value = "Attached source '$name'"
                refreshSourcesAndBlobs()
            }.onFailure { _errorBanner.value = it.message }
            _busy.value = false
        }
    }

    fun removeSource(name: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("sources.execute", json("action" to "remove", "name" to name, "confirmed" to true))
                refreshSourcesAndBlobs()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun searchSources(query: String) {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val raw = gateway.callJson("sources.execute", json("action" to "search", "query" to query))
                val obj = HarnessJsonParser.parseObject(raw)
                _sourcesOutput.value = HarnessJsonParser.str(obj, "output", raw)
            }.onFailure { _errorBanner.value = it.message }
            _busy.value = false
        }
    }

    fun pullFromSource(sourceName: String, component: String = "memories") {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val raw = gateway.callJson(
                    "sources.execute",
                    json(
                        "action" to "pull",
                        "source" to sourceName,
                        "component" to component,
                        "dryRun" to false,
                        "confirmed" to true,
                    ),
                )
                val obj = HarnessJsonParser.parseObject(raw)
                _sourcesOutput.value = HarnessJsonParser.str(obj, "output", raw)
                if (HarnessJsonParser.bool(obj, "ok")) {
                    _statusBanner.value = "Pulled $component from '$sourceName'"
                    refreshComponents()
                    refreshSessions()
                }
            }.onFailure { _errorBanner.value = it.message }
            _busy.value = false
        }
    }

    fun addBlobStore(
        name: String,
        provider: String,
        endpoint: String,
        bucket: String,
        region: String,
        accessKey: String,
        secretKey: String,
        bearerToken: String,
    ) {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson(
                        "blob.add",
                        json(
                            "name" to name.trim(),
                            "provider" to provider.trim(),
                            "endpoint" to endpoint.trim().takeIf(String::isNotBlank),
                            "bucket" to bucket.trim().takeIf(String::isNotBlank),
                            "region" to region.trim().takeIf(String::isNotBlank),
                            "accessKey" to accessKey.trim().takeIf(String::isNotBlank),
                            "secretKey" to secretKey.trim().takeIf(String::isNotBlank),
                            "bearerToken" to bearerToken.trim().takeIf(String::isNotBlank),
                        ),
                    )
                )
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
                _statusBanner.value = HarnessJsonParser.str(obj, "message", "Added blob store '$name'")
                refreshSourcesAndBlobs()
            }.onFailure { _errorBanner.value = it.message }
            _busy.value = false
        }
    }

    fun removeBlobStore(name: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("blob.remove", json("name" to name))
                refreshSourcesAndBlobs()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    // ── Memories, Skills, Roles, MCP, Plugins ─────────────────────────────────

    fun refreshComponents() {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("memory.execute", json("action" to "list", "scope" to "global"))
                )
                _memoryOutput.value = HarnessJsonParser.str(obj, "output")
            }
            runCatching { _skills.value = HarnessJsonParser.parseSkills(gateway.callJson("skills.list")) }
            runCatching {
                val (rolesList, active) = HarnessJsonParser.parseRoles(gateway.callJson("roles.list"))
                _roles.value = rolesList
                _activeRole.value = active
            }
            runCatching { _mcpServers.value = HarnessJsonParser.parseMcpServers(gateway.callJson("mcp.list")) }
            runCatching { _plugins.value = HarnessJsonParser.parsePlugins(gateway.callJson("plugins.list")) }
        }
    }

    fun saveMemory(name: String, type: String, description: String, content: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson(
                        "memory.execute",
                        json(
                            "action" to "save",
                            "name" to name.trim(),
                            "memoryType" to type.ifBlank { "user" },
                            "description" to description.trim().ifBlank { name.trim() },
                            "content" to content.trim(),
                            "scope" to "global",
                        ),
                    )
                )
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "output"))
                _statusBanner.value = "Saved memory '$name'"
                refreshComponents()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun saveSkill(name: String, description: String, promptTemplate: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson(
                        "skills.save",
                        json("name" to name.trim(), "description" to description.trim(), "promptTemplate" to promptTemplate.trim()),
                    )
                )
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
                _statusBanner.value = "Saved skill '$name'"
                refreshComponents()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun deleteSkill(name: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("skills.delete", json("name" to name))
                refreshComponents()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun setActiveRole(roleName: String?) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(gateway.callJson("roles.set_active", json("name" to roleName.orEmpty())))
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
                _activeRole.value = HarnessJsonParser.str(obj, "activeRole")
                _statusBanner.value = if (_activeRole.value.isBlank()) "Cleared active role" else "Active role: ${_activeRole.value}"
                refreshComponents()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun addMcpServer(name: String, url: String, transport: String = "http") {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("mcp.add", json("name" to name.trim(), "url" to url.trim(), "transport" to transport))
                )
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
                _statusBanner.value = "Added MCP server '$name'"
                refreshComponents()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun removeMcpServer(name: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("mcp.remove", json("name" to name))
                refreshComponents()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    // ── Sessions & Streaming Chat (Cloud / Peer + Local Graph Tool Bridge) ────

    fun refreshSessions() {
        viewModelScope.launch {
            runCatching { _sessions.value = HarnessJsonParser.parseSessions(gateway.callJson("sessions.list")) }
        }
    }

    fun newSession() {
        cancelGeneration()
        _activeSessionId.value = "mobile-" + UUID.randomUUID().toString().substring(0, 8)
        _messages.value = emptyList()
        _streamingState.value = null
    }

    fun openSession(sessionId: String) {
        cancelGeneration()
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(gateway.callJson("sessions.read", json("sessionId" to sessionId)))
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
                val loaded = HarnessJsonParser.list(obj, "turns").mapNotNull { entry ->
                    val t = entry as? Map<*, *> ?: return@mapNotNull null
                    val role = HarnessJsonParser.str(t, "role", "assistant")
                    val rawContent = HarnessJsonParser.str(t, "content")
                    UiMessage(
                        role = role,
                        content = if (role == "compaction") formatCompactionDivider(rawContent) else rawContent,
                    )
                }
                _activeSessionId.value = sessionId
                _messages.value = loaded
                _streamingState.value = null
                refreshSessionStateAndBudget()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("sessions.delete", json("sessionId" to sessionId))
                if (_activeSessionId.value == sessionId) newSession()
                refreshSessions()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun sendHarnessMessage(
        userText: String,
        hostGraphToolCatalogJson: String? = null,
        executeHostGraphTool: (suspend (toolName: String, argsJson: String) -> Result<String>)? = null,
    ) {
        val text = userText.trim()
        if (text.isEmpty() || _isGenerating.value) return
        val cfg = _activeConfig.value
        val sessionId = _activeSessionId.value

        // Intercept built-in slash commands (skills stay on the LLM turn for template expansion).
        if (text.startsWith("/")) {
            val cmdName = text.substring(1).substringBefore(' ').trim().lowercase()
            val isKnownSkill = _skills.value.any { it.name.equals(cmdName, ignoreCase = true) }
            if (!isKnownSkill && cmdName.isNotBlank()) {
                executeSlashCommand(text)
                return
            }
        }

        val attached = _pendingAttachments.value
        _pendingAttachments.value = emptyList()
        val displayText = if (attached.isEmpty()) text else "$text\n[Attached: ${attached.joinToString { it.name }}]"

        _messages.value = _messages.value + UiMessage(role = "user", content = displayText)
        _isGenerating.value = true
        _errorBanner.value = null
        _streamingState.value = StreamingUiState(phase = "starting")

        activeChatJob = viewModelScope.launch {
            try {
                val hostToolsList = mutableListOf<Map<String, Any?>>()
                hostGraphToolCatalogJson?.takeIf(String::isNotBlank)?.let { raw ->
                    runCatching {
                        val parsed = MiniJson.parse(raw) as? List<*> ?: return@runCatching
                        parsed.forEach { entry ->
                            val t = entry as? Map<*, *> ?: return@forEach
                            val name = HarnessJsonParser.str(t, "name")
                            if (name.isBlank()) return@forEach
                            hostToolsList.add(
                                mapOf(
                                    "name" to name,
                                    "description" to HarnessJsonParser.str(t, "description"),
                                    "inputSchema" to (t["inputSchema"] ?: t["parameters"] ?: mapOf("type" to "object")),
                                )
                            )
                        }
                    }
                }
                if (KompilePhoneAccessibilityService.isConnected()) {
                    hostToolsList.add(KompilePhoneAccessibilityService.phoneToolDefinition())
                }
                val hostTools: List<Map<String, Any?>>? = hostToolsList.takeIf { it.isNotEmpty() }

                val attachPayload = attached.takeIf { it.isNotEmpty() }?.map { a ->
                    mapOf(
                        "path" to a.path,
                        "mimeType" to a.mimeType,
                        "isImage" to a.isImage,
                        "base64Data" to a.base64Data,
                        "textContent" to a.textContent,
                    )
                }

                val startPayload = json(
                    "sessionId" to sessionId,
                    "message" to text,
                    "provider" to cfg.provider,
                    "model" to cfg.model.takeIf(String::isNotBlank),
                    "baseUrl" to cfg.baseUrl.takeIf(String::isNotBlank),
                    "credentialName" to cfg.credentialName.takeIf(String::isNotBlank),
                    "role" to _activeRole.value.takeIf(String::isNotBlank),
                    "thinking" to (_sessionState.value.thinking.ifBlank { cfg.thinking }).takeIf(String::isNotBlank),
                    "planMode" to _sessionState.value.planMode,
                    "enableTools" to true,
                    "includeMemory" to cfg.defaultMemory,
                    "hostTools" to hostTools,
                    "attachments" to attachPayload,
                )

                val startObj = HarnessJsonParser.parseObject(gateway.chatStart(startPayload))
                if (!HarnessJsonParser.bool(startObj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(startObj, "error", "Failed to start chat turn"))
                }
                val turnId = HarnessJsonParser.str(startObj, "turnId")
                activeTurnId = turnId

                val textBuf = StringBuilder()
                val thinkBuf = StringBuilder()
                val activities = mutableListOf<ToolActivityUi>()
                val completedRounds = mutableListOf<ToolRoundUi>()
                var done = false

                while (isActive && !done) {
                    val pollObj = HarnessJsonParser.parseObject(gateway.chatPoll(turnId, 250L))
                    if (!HarnessJsonParser.bool(pollObj, "ok")) {
                        throw IllegalStateException(HarnessJsonParser.str(pollObj, "error", "Chat polling failed"))
                    }
                    for (entry in HarnessJsonParser.list(pollObj, "events")) {
                        val ev = entry as? Map<*, *> ?: continue
                        when (HarnessJsonParser.str(ev, "type")) {
                            "phase" -> _streamingState.value = (_streamingState.value ?: StreamingUiState())
                                .copy(phase = HarnessJsonParser.str(ev, "phase", "generating"))
                            "text" -> {
                                textBuf.append(HarnessJsonParser.str(ev, "delta"))
                                _streamingState.value = (_streamingState.value ?: StreamingUiState())
                                    .copy(content = textBuf.toString())
                            }
                            "thinking" -> {
                                thinkBuf.append(HarnessJsonParser.str(ev, "delta"))
                                _streamingState.value = (_streamingState.value ?: StreamingUiState())
                                    .copy(reasoning = thinkBuf.toString())
                            }
                            "tool_call" -> {
                                activities.add(
                                    ToolActivityUi(
                                        tool = HarnessJsonParser.str(ev, "tool"),
                                        argsJson = HarnessJsonParser.str(ev, "argsJson", "{}"),
                                        status = "running",
                                    )
                                )
                                _streamingState.value = (_streamingState.value ?: StreamingUiState())
                                    .copy(toolActivities = activities.toList())
                            }
                            "tool_result" -> {
                                val tool = HarnessJsonParser.str(ev, "tool")
                                val output = HarnessJsonParser.str(ev, "output")
                                val isErr = HarnessJsonParser.bool(ev, "isError")
                                val idx = activities.indexOfLast { it.tool == tool && it.status == "running" }
                                val args = if (idx >= 0) activities[idx].argsJson else "{}"
                                if (idx >= 0) {
                                    activities[idx] = activities[idx].copy(
                                        resultJson = output,
                                        status = if (isErr) "error" else "done",
                                    )
                                }
                                completedRounds.add(ToolRoundUi(tool = tool, argsJson = args, resultJson = output))
                                _streamingState.value = (_streamingState.value ?: StreamingUiState())
                                    .copy(toolActivities = activities.toList())
                            }
                            "host_tool_call" -> {
                                val callId = HarnessJsonParser.str(ev, "callId")
                                val tool = HarnessJsonParser.str(ev, "tool")
                                val argsJson = HarnessJsonParser.str(ev, "argsJson", "{}")
                                val res = withContext(Dispatchers.IO) {
                                    if (tool == "phone") {
                                        val svc = KompilePhoneAccessibilityService.instance
                                        svc?.executeToolCall(argsJson)
                                            ?: Result.failure(
                                                IllegalStateException(
                                                    "Android Accessibility 'Kompile Phone Control' is not enabled. Enable it in Android Accessibility Settings first."
                                                )
                                            )
                                    } else {
                                        executeHostGraphTool?.invoke(tool, argsJson)
                                            ?: Result.failure(IllegalStateException("Host graph tool '$tool' unavailable"))
                                    }
                                }
                                gateway.chatToolResult(
                                    turnId = turnId,
                                    callId = callId,
                                    resultJson = res.getOrElse { it.message ?: "Host tool error" },
                                    isError = res.isFailure,
                                )
                            }
                            "escalation_recommended" -> {
                                val msg = HarnessJsonParser.str(
                                    ev,
                                    "message",
                                    "Screen visually stalled — consider switching to a paired peer VLM or taking over.",
                                )
                                _statusBanner.value = msg
                            }
                            "usage" -> {
                                _lastUsage.value = HarnessUsageUi(
                                    promptTokens = HarnessJsonParser.longVal(ev, "promptTokens"),
                                    completionTokens = HarnessJsonParser.longVal(ev, "completionTokens"),
                                    totalTokens = HarnessJsonParser.longVal(ev, "totalTokens"),
                                )
                            }
                            "compaction" -> {
                                val msg = HarnessJsonParser.str(ev, "message", "Context compacted")
                                _messages.value = _messages.value + UiMessage(role = "compaction", content = msg)
                                _statusBanner.value = msg
                                refreshSessionStateAndBudget()
                            }
                            "error" -> {
                                _errorBanner.value = HarnessJsonParser.str(ev, "error", "Provider error")
                                done = true
                            }
                            "done" -> {
                                val finalText = HarnessJsonParser.str(ev, "text", textBuf.toString()).ifBlank { textBuf.toString() }
                                if (finalText.isNotBlank() || completedRounds.isNotEmpty()) {
                                    _messages.value = _messages.value + UiMessage(
                                        role = "assistant",
                                        content = finalText,
                                        toolRounds = completedRounds.toList(),
                                    )
                                }
                                done = true
                            }
                        }
                    }
                    if (HarnessJsonParser.bool(pollObj, "finished")) done = true
                }
                refreshSessions()
                refreshSessionStateAndBudget()
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                _errorBanner.value = e.message ?: "Chat request failed"
            } finally {
                activeTurnId = null
                _streamingState.value = null
                _isGenerating.value = false
            }
        }
    }

    // ── Slash Commands, Session State, Compaction & Attachments ───────────────

    fun refreshSlashCommands() {
        viewModelScope.launch {
            runCatching {
                _slashCommands.value = HarnessParityJsonParser.parseSlashCommands(gateway.callJson("command.catalog"))
            }
        }
    }

    fun executeSlashCommand(command: String) {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            _messages.value = _messages.value + UiMessage(role = "user", content = trimmed)
            runCatching {
                val raw = gateway.callJson(
                    "command.execute",
                    json("sessionId" to _activeSessionId.value, "command" to trimmed),
                )
                val obj = HarnessJsonParser.parseObject(raw)
                val body = HarnessJsonParser.str(obj, "text")
                    .ifBlank { HarnessJsonParser.str(obj, "error") }
                    .ifBlank { raw }
                _messages.value = _messages.value + UiMessage(role = "assistant", content = body)
                refreshSessionStateAndBudget()
                refreshTodos()
            }.onFailure {
                _errorBanner.value = it.message ?: "Slash command failed"
            }
        }
    }

    fun refreshSessionStateAndBudget() {
        viewModelScope.launch {
            val sid = _activeSessionId.value
            runCatching {
                _sessionState.value = HarnessParityJsonParser.parseSessionState(
                    gateway.callJson("sessions.state_get", json("sessionId" to sid))
                )
            }
            runCatching {
                _contextBudget.value = HarnessParityJsonParser.parseContextBudget(
                    gateway.callJson("chat.context_budget", json("sessionId" to sid))
                )
            }
        }
    }

    fun setPlanMode(enabled: Boolean) {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson(
                    "sessions.state_set",
                    json("sessionId" to _activeSessionId.value, "planMode" to enabled),
                )
                _sessionState.value = HarnessParityJsonParser.parseSessionState(raw)
                _statusBanner.value = if (enabled) "Plan mode enabled" else "Standard mode enabled"
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun setThinking(level: String) {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson(
                    "sessions.state_set",
                    json("sessionId" to _activeSessionId.value, "thinking" to level),
                )
                _sessionState.value = HarnessParityJsonParser.parseSessionState(raw)
                gateway.callJson("config.set", json("thinking" to level))
                refreshProvidersAndConfig()
                _statusBanner.value = "Thinking effort set to ${level.ifBlank { "default" }}"
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun compactSession() {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson("chat.compact", json("sessionId" to _activeSessionId.value))
                val obj = HarnessJsonParser.parseObject(raw)
                val msg = HarnessJsonParser.str(obj, "message", "Compacted context")
                _statusBanner.value = msg
                if (HarnessJsonParser.bool(obj, "compacted")) {
                    _messages.value = _messages.value + UiMessage(role = "compaction", content = msg)
                }
                refreshSessionStateAndBudget()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    private fun formatCompactionDivider(raw: String): String {
        if (raw.isBlank()) return "Context compacted"
        val obj = runCatching { HarnessJsonParser.parseObject(raw) }.getOrNull() ?: return raw
        val before = HarnessJsonParser.longVal(obj, "tokensBefore")
        val after = HarnessJsonParser.longVal(obj, "tokensAfter")
        val strategy = HarnessJsonParser.str(obj, "strategy")
        return if (before > 0L || after > 0L) {
            val tag = if (strategy.isNotBlank()) " ($strategy)" else ""
            "Context compacted$tag: ~$before -> ~$after tokens"
        } else {
            "Context compacted"
        }
    }

    fun renameSession(sessionId: String, title: String) {
        if (title.isBlank()) return
        viewModelScope.launch {
            runCatching {
                gateway.callJson("sessions.rename", json("sessionId" to sessionId, "title" to title.trim()))
                refreshSessions()
                _statusBanner.value = "Renamed session"
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun clearSessionContext(sessionId: String = _activeSessionId.value) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("sessions.clear_context", json("sessionId" to sessionId))
                _statusBanner.value = "Cleared session context"
                refreshSessionStateAndBudget()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun addAttachment(attachment: HarnessAttachmentUi) {
        _pendingAttachments.value = _pendingAttachments.value + attachment
    }

    fun removeAttachment(path: String) {
        _pendingAttachments.value = _pendingAttachments.value.filterNot { it.path == path }
    }

    fun clearAttachments() {
        _pendingAttachments.value = emptyList()
    }

    fun refreshWebModelRunnerStatus() {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson("models.web_runner_status", "{}")
                _webModelRunnerStatus.value = HarnessJsonParser.parseWebModelRunnerStatus(raw)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun startWebModelRunner(modelPath: String, port: Int = 0, onStarted: ((String) -> Unit)? = null) {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson(
                    "models.web_runner_serve",
                    json("modelPath" to modelPath, "port" to port),
                )
                val obj = HarnessJsonParser.parseObject(raw)
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error", "Failed to start WebGPU runner"))
                }
                val url = HarnessJsonParser.str(obj, "url")
                _statusBanner.value = "WebGPU model runner serving at $url"
                refreshWebModelRunnerStatus()
                onStarted?.invoke(url)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun stopWebModelRunner() {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("models.web_runner_stop", "{}")
                _statusBanner.value = "Stopped WebGPU model runner"
                refreshWebModelRunnerStatus()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    // ── Session Config, Failover, Safety, Enforcers, Reminders, Loops, Queue ──

    fun refreshSessionConfig() {
        viewModelScope.launch {
            val sid = _activeSessionId.value
            runCatching { _subagentPolicy.value = HarnessParityJsonParser.parseSubagentPolicy(gateway.callJson("settings.subagents_get")) }
            runCatching { _leadFailover.value = HarnessParityJsonParser.parseFailover(gateway.callJson("settings.failover_get", json("target" to "lead", "sessionId" to sid))) }
            runCatching { _childFailover.value = HarnessParityJsonParser.parseFailover(gateway.callJson("settings.failover_get", json("target" to "child", "sessionId" to sid))) }
            runCatching { _permissionRows.value = HarnessParityJsonParser.parsePermissions(gateway.callJson("settings.permissions_get", json("sessionId" to sid))) }
            runCatching {
                val h = HarnessJsonParser.parseObject(gateway.callJson("settings.hooks_get", json("sessionId" to sid)))
                _hooksSummary.value = HarnessJsonParser.str(h, "text", "No hooks configured.")
            }
            runCatching { _enforcers.value = HarnessParityJsonParser.parseEnforcers(gateway.callJson("settings.enforcers_get")) }
            runCatching { _autoCompact.value = HarnessParityJsonParser.parseAutoCompact(gateway.callJson("settings.autocompact_get")) }
            runCatching {
                val r = HarnessJsonParser.parseObject(gateway.callJson("reminders.list", json("sessionId" to sid)))
                _sessionReminders.value = HarnessJsonParser.stringList(r["sessionReminders"])
                _projectReminders.value = HarnessJsonParser.stringList(r["projectReminders"])
            }
            runCatching { _loops.value = HarnessParityJsonParser.parseLoops(gateway.callJson("loops.list", json("sessionId" to sid))) }
            runCatching { _queueItems.value = HarnessParityJsonParser.parseQueue(gateway.callJson("queue.list", json("sessionId" to sid))) }
        }
    }

    fun saveSubagentPolicy(maxConcurrent: Int, bannedModels: List<String>) {
        viewModelScope.launch {
            runCatching {
                val payload = mapOf("maxConcurrent" to maxConcurrent, "bannedModels" to bannedModels)
                val raw = gateway.callJson("settings.subagents_set", json("payload" to payload))
                _subagentPolicy.value = HarnessParityJsonParser.parseSubagentPolicy(raw)
                _statusBanner.value = "Saved subagent policy"
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun saveFailoverLadder(target: String, enabled: Boolean, rungs: List<HarnessFailoverRungUi>) {
        viewModelScope.launch {
            runCatching {
                val rungMaps = rungs.map {
                    mapOf("provider" to it.provider, "model" to it.model, "credentialName" to it.credentialName, "label" to it.label)
                }
                val raw = gateway.callJson(
                    "settings.failover_set",
                    json("target" to target, "sessionId" to _activeSessionId.value, "enabled" to enabled, "rungs" to rungMaps),
                )
                val parsed = HarnessParityJsonParser.parseFailover(raw)
                if (target == "child") _childFailover.value = parsed else _leadFailover.value = parsed
                _statusBanner.value = "Saved $target failover ladder"
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun savePermissions(overrides: Map<String, String>) {
        viewModelScope.launch {
            runCatching {
                val payload = mapOf("overrides" to overrides, "confirmed" to true)
                val raw = gateway.callJson(
                    "settings.permissions_set",
                    json("sessionId" to _activeSessionId.value, "op" to "save", "payload" to payload),
                )
                val obj = HarnessJsonParser.parseObject(raw)
                if (HarnessJsonParser.bool(obj, "ok")) {
                    _permissionRows.value = HarnessParityJsonParser.parsePermissions(raw)
                    _statusBanner.value = "Saved permission policy"
                } else {
                    _errorBanner.value = HarnessJsonParser.str(obj, "error", "Failed to save permissions")
                }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun mutateHook(action: String, payload: Map<String, Any?>) {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson(
                    "settings.hooks_mutate",
                    json("sessionId" to _activeSessionId.value, "action" to action, "payload" to payload),
                )
                val obj = HarnessJsonParser.parseObject(raw)
                _hooksSummary.value = HarnessJsonParser.str(obj, "text", raw)
                if (HarnessJsonParser.bool(obj, "ok")) _statusBanner.value = "Updated hooks"
                else _errorBanner.value = HarnessJsonParser.str(obj, "error", "Hook update rejected")
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun saveEnforcer(kind: String, enabled: Boolean, bannedPatterns: List<String>, judgeMode: String? = null) {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson(
                    "settings.enforcers_set",
                    json("kind" to kind, "enabled" to enabled, "bannedPatterns" to bannedPatterns, "mode" to judgeMode),
                )
                _enforcers.value = HarnessParityJsonParser.parseEnforcers(raw)
                _statusBanner.value = "Saved $kind enforcer"
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun saveAutoCompact(
        enabled: Boolean,
        thresholdPercent: Int,
        localMode: String,
        contextWindowTokens: Int? = null,
        maxOutputTokens: Int? = null,
    ) {
        viewModelScope.launch {
            runCatching {
                val params = mutableMapOf<String, Any?>(
                    "enabled" to enabled,
                    "threshold" to "${thresholdPercent.coerceIn(50, 95)}%",
                    "localMode" to localMode,
                )
                if (contextWindowTokens != null) {
                    params["contextWindowTokens"] = if (contextWindowTokens > 0) contextWindowTokens.toString() else "auto"
                }
                if (maxOutputTokens != null) {
                    params["maxOutputTokens"] = if (maxOutputTokens > 0) maxOutputTokens.toString() else "auto"
                }
                val raw = gateway.callJson("settings.autocompact_set", json(*params.entries.map { it.key to it.value }.toTypedArray()))
                val obj = HarnessJsonParser.parseObject(raw)
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    _errorBanner.value = HarnessJsonParser.str(obj, "error", "Invalid auto-compact settings")
                } else {
                    _errorBanner.value = null
                    _autoCompact.value = HarnessParityJsonParser.parseAutoCompact(raw)
                    _statusBanner.value = "Saved auto-compact settings"
                    refreshSessionStateAndBudget()
                }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun addReminder(scope: String, text: String) {
        if (text.isBlank()) return
        viewModelScope.launch {
            runCatching {
                val r = HarnessJsonParser.parseObject(
                    gateway.callJson("reminders.add", json("sessionId" to _activeSessionId.value, "scope" to scope, "text" to text.trim()))
                )
                _sessionReminders.value = HarnessJsonParser.stringList(r["sessionReminders"])
                _projectReminders.value = HarnessJsonParser.stringList(r["projectReminders"])
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun removeReminder(scope: String, oneBasedIndex: Int) {
        viewModelScope.launch {
            runCatching {
                val r = HarnessJsonParser.parseObject(
                    gateway.callJson("reminders.remove", json("sessionId" to _activeSessionId.value, "scope" to scope, "index" to oneBasedIndex))
                )
                _sessionReminders.value = HarnessJsonParser.stringList(r["sessionReminders"])
                _projectReminders.value = HarnessJsonParser.stringList(r["projectReminders"])
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun addLoop(schedule: String, prompt: String) {
        if (schedule.isBlank() || prompt.isBlank()) return
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson("loops.add", json("sessionId" to _activeSessionId.value, "schedule" to schedule.trim(), "prompt" to prompt.trim()))
                _loops.value = HarnessParityJsonParser.parseLoops(raw)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun mutateLoop(action: String, loopId: String) {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson("loops.$action", json("sessionId" to _activeSessionId.value, "id" to loopId))
                _loops.value = HarnessParityJsonParser.parseLoops(raw)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun addQueueItem(content: String) {
        if (content.isBlank()) return
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson("queue.add", json("sessionId" to _activeSessionId.value, "content" to content.trim()))
                _queueItems.value = HarnessParityJsonParser.parseQueue(raw)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun removeQueueItem(id: String) {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson("queue.remove", json("sessionId" to _activeSessionId.value, "id" to id))
                _queueItems.value = HarnessParityJsonParser.parseQueue(raw)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun clearQueue() {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson("queue.clear", json("sessionId" to _activeSessionId.value))
                _queueItems.value = HarnessParityJsonParser.parseQueue(raw)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    // ── Insights, Dashboard, Cost & Usage Quota ───────────────────────────────

    fun refreshInsights(topic: String = "overview", period: String = "7d", days: Int = 7) {
        viewModelScope.launch {
            val sid = _activeSessionId.value
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("insights.query", json("topic" to topic, "days" to days, "sessionId" to sid))
                )
                _insightsOutput.value = HarnessJsonParser.str(obj, "rendered")
                    .ifBlank { HarnessJsonParser.str(obj, "headline", "No insights recorded yet.") }
            }
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("insights.cost", json("period" to period, "sessionId" to sid))
                )
                _costOutput.value = HarnessJsonParser.str(obj, "rendered", "No cost records yet.")
            }
            runCatching {
                val obj = HarnessJsonParser.parseObject(gateway.callJson("insights.usage"))
                _usageQuotaOutput.value = HarnessJsonParser.str(obj, "text")
                    .ifBlank { HarnessJsonParser.str(obj, "note", "No live vendor quota snapshot.") }
            }
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("insights.dashboard", json("topic" to "summary", "sessionId" to sid, "days" to days))
                )
                _dashboardOutput.value = HarnessJsonParser.str(obj, "rendered")
                    .ifBlank { HarnessJsonParser.str(obj, "text", "No dashboard data.") }
            }
            runCatching {
                _sessionMetrics.value = HarnessParityJsonParser.parseSessionMetrics(
                    gateway.callJson("metrics.summary", json("sessionId" to sid))
                )
            }
        }
    }

    fun queryDashboardTopic(topic: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("insights.dashboard", json("topic" to topic, "sessionId" to _activeSessionId.value))
                )
                _dashboardOutput.value = HarnessJsonParser.str(obj, "rendered")
                    .ifBlank { HarnessJsonParser.str(obj, "text", "No data for $topic.") }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    // ── Tasks, Subagents, Logs & Peer-Delegated Host Controls ─────────────────

    fun refreshTodos() {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson("tasks.todos", json("sessionId" to _activeSessionId.value))
                _todos.value = HarnessParityJsonParser.parseTodos(raw)
            }
        }
    }

    fun editTodo(arguments: String) {
        viewModelScope.launch {
            runCatching {
                val raw = gateway.callJson("tasks.todos", json("sessionId" to _activeSessionId.value, "arguments" to arguments))
                _todos.value = HarnessParityJsonParser.parseTodos(raw)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun refreshTasksSubagentsAndLogs() {
        viewModelScope.launch {
            val sid = _activeSessionId.value
            refreshTodos()
            runCatching {
                val p = HarnessJsonParser.parseObject(gateway.callJson("tasks.progress", json("sessionId" to sid)))
                _progressOutput.value = HarnessJsonParser.str(p, "text", "No progress reports yet.")
            }
            runCatching {
                val t = HarnessJsonParser.parseObject(gateway.callJson("tasks.timeline", json("sessionId" to sid)))
                _timelineOutput.value = HarnessJsonParser.str(t, "text", "No timeline events recorded.")
            }
            runCatching {
                val s = HarnessJsonParser.parseObject(gateway.callJson("subagents.manage", json("action" to "saved")))
                _subagentsOutput.value = HarnessJsonParser.str(s, "text", "No saved durable subagents.")
            }
            runCatching {
                _logs.value = HarnessParityJsonParser.parseLogs(gateway.callJson("logs.list", json("scope" to "all", "limit" to 100)))
            }
        }
    }

    fun readLog(logId: String, mode: String = "tail", query: String = "") {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("logs.read", json("logId" to logId, "mode" to mode, "tail" to 200, "query" to query.takeIf(String::isNotBlank)))
                )
                _selectedLogContent.value = HarnessJsonParser.str(obj, "content")
                    .ifBlank { HarnessJsonParser.str(obj, "text") }
                    .ifBlank { HarnessJsonParser.str(obj, "error", "Empty log") }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun resumeSubagent(subagentSessionId: String, prompt: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("subagents.manage", json("action" to "resume", "sessionId" to subagentSessionId, "prompt" to prompt))
                )
                _subagentsOutput.value = HarnessJsonParser.str(obj, "text", HarnessJsonParser.str(obj, "error"))
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    // Peer-delegated desktop host controls (opt-in on paired desktop peer)
    fun refreshRemotePeerHost(peerName: String) {
        if (peerName.isBlank()) return
        viewModelScope.launch {
            runCatching {
                _remoteProcesses.value = HarnessParityJsonParser.parseRemoteProcesses(
                    gateway.callJson("peer.execute", json("action" to "host_processes", "subAction" to "list", "peer" to peerName))
                )
            }
            runCatching {
                _remoteEnforcers.value = HarnessParityJsonParser.parseEnforcers(
                    gateway.callJson("peer.execute", json("action" to "host_enforcers", "subAction" to "get", "peer" to peerName))
                )
            }
            runCatching {
                _remoteTerminals.value = HarnessParityJsonParser.parseRemoteTerminals(
                    gateway.callJson("peer.execute", json("action" to "host_terminal", "subAction" to "list", "peer" to peerName))
                )
            }
            runCatching {
                _remoteCompanions.value = HarnessParityJsonParser.parseCompanions(
                    gateway.callJson("peer.execute", json("action" to "host_companions", "subAction" to "status", "peer" to peerName))
                )
            }
        }
    }

    fun readRemoteProcessOutput(peerName: String, processId: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("peer.execute", json("action" to "host_processes", "subAction" to "output", "peer" to peerName, "processId" to processId, "tail" to 200))
                )
                _remoteProcessOutput.value = HarnessJsonParser.str(obj, "output", HarnessJsonParser.str(obj, "error"))
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun killRemoteProcess(peerName: String, processId: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("peer.execute", json("action" to "host_processes", "subAction" to "kill", "peer" to peerName, "processId" to processId, "confirmed" to true))
                _statusBanner.value = "Sent kill to remote process $processId"
                refreshRemotePeerHost(peerName)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun saveRemoteEnforcer(peerName: String, kind: String, enabled: Boolean, patterns: List<String>) {
        viewModelScope.launch {
            runCatching {
                val sub = if (kind == "build") "set_build" else "set_process"
                gateway.callJson("peer.execute", json("action" to "host_enforcers", "subAction" to sub, "peer" to peerName, "enabled" to enabled, "bannedPatterns" to patterns, "confirmed" to true))
                _statusBanner.value = "Updated remote $kind enforcer on $peerName"
                refreshRemotePeerHost(peerName)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun launchRemoteCompanion(peerName: String, module: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("peer.execute", json("action" to "host_companions", "subAction" to "launch", "peer" to peerName, "module" to module, "confirmed" to true))
                )
                if (HarnessJsonParser.bool(obj, "ok")) {
                    _statusBanner.value = "Companion $module running at ${HarnessJsonParser.str(obj, "url")}"
                } else {
                    _errorBanner.value = HarnessJsonParser.str(obj, "error", "Failed to launch $module")
                }
                refreshRemotePeerHost(peerName)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun launchRemoteTerminal(peerName: String, command: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("peer.execute", json("action" to "host_terminal", "subAction" to "launch", "peer" to peerName, "command" to command, "confirmed" to true))
                )
                if (HarnessJsonParser.bool(obj, "ok")) {
                    _statusBanner.value = "Launched remote terminal on $peerName"
                    refreshRemotePeerHost(peerName)
                } else {
                    _errorBanner.value = HarnessJsonParser.str(obj, "error", "Failed to launch terminal")
                }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun openRemoteComputer(peerName: String) {
        if (peerName.isBlank()) return
        _remoteComputerPeer.value = peerName
        _remoteComputer.value = null
        refreshRemoteComputerScreenshot(peerName)
    }

    fun closeRemoteComputer() {
        _remoteComputerPeer.value = null
        _remoteComputer.value = null
        _remoteComputerLoading.value = false
    }

    fun refreshRemoteComputerScreenshot(peerName: String) {
        if (peerName.isBlank()) return
        viewModelScope.launch {
            _remoteComputerLoading.value = true
            runCatching {
                val raw = gateway.callJson(
                    "peer.execute",
                    json(
                        "action" to "host_computer",
                        "subAction" to "screenshot",
                        "peer" to peerName,
                        "confirmed" to true,
                    ),
                )
                HarnessJsonParser.parsePeerComputer(raw, peerName)
            }.onSuccess { parsed ->
                _remoteComputer.value = parsed
                if (!parsed.ok && parsed.error.isNotBlank()) {
                    _errorBanner.value = parsed.error
                }
            }.onFailure { err ->
                _remoteComputer.value = HarnessPeerComputerResultUi(
                    ok = false,
                    peer = peerName,
                    error = err.message ?: "Remote computer capture failed",
                )
            }
            _remoteComputerLoading.value = false
        }
    }

    fun sendRemoteComputerAction(
        peerName: String,
        subAction: String,
        extra: Map<String, Any?> = emptyMap(),
    ) {
        if (peerName.isBlank()) return
        viewModelScope.launch {
            _remoteComputerLoading.value = true
            runCatching {
                val payload = linkedMapOf<String, Any?>(
                    "action" to "host_computer",
                    "subAction" to subAction,
                    "peer" to peerName,
                    "confirmed" to true,
                    "withScreenshot" to true,
                )
                payload.putAll(extra)
                val raw = gateway.callJson("peer.execute", HarnessJsonParser.writeJson(payload))
                HarnessJsonParser.parsePeerComputer(raw, peerName)
            }.onSuccess { parsed ->
                _remoteComputer.value = parsed
                if (!parsed.ok && parsed.error.isNotBlank()) {
                    _errorBanner.value = parsed.error
                }
            }.onFailure { err ->
                _errorBanner.value = err.message ?: "Remote computer action failed"
            }
            _remoteComputerLoading.value = false
        }
    }

    fun readRemoteTerminalTranscript(peerName: String, sessionId: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("peer.execute", json("action" to "host_terminal", "subAction" to "transcript", "peer" to peerName, "sessionId" to sessionId, "tail" to 400))
                )
                _remoteTerminalTranscript.value = HarnessJsonParser.str(obj, "transcript", HarnessJsonParser.str(obj, "error"))
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun sendRemoteTerminalInput(peerName: String, sessionId: String, input: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("peer.execute", json("action" to "host_terminal", "subAction" to "input", "peer" to peerName, "sessionId" to sessionId, "input" to input, "confirmed" to true))
                readRemoteTerminalTranscript(peerName, sessionId)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun stopRemoteTerminal(peerName: String, sessionId: String, remove: Boolean = false) {
        viewModelScope.launch {
            runCatching {
                val sub = if (remove) "remove" else "stop"
                gateway.callJson("peer.execute", json("action" to "host_terminal", "subAction" to sub, "peer" to peerName, "sessionId" to sessionId, "confirmed" to true))
                refreshRemotePeerHost(peerName)
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    // ── Integrations & Channels ───────────────────────────────────────────────

    fun refreshIntegrations() {
        viewModelScope.launch {
            runCatching {
                val (providers, vaults, erps) = HarnessParityJsonParser.parseIntegrations(gateway.callJson("integrations.status"))
                _integrationProviders.value = providers
                _obsidianVaults.value = vaults
                _erpConnections.value = erps
            }
        }
    }

    fun saveOAuthClient(providerId: String, clientId: String, clientSecret: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("auth.client_set", json("provider" to providerId, "clientId" to clientId, "clientSecret" to clientSecret))
                )
                if (HarnessJsonParser.bool(obj, "ok")) {
                    _statusBanner.value = "Saved OAuth client for $providerId"
                    refreshIntegrations()
                    refreshProvidersAndConfig()
                } else {
                    _errorBanner.value = HarnessJsonParser.str(obj, "error", "Failed to save OAuth client")
                }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun saveObsidianVault(name: String, path: String, restUrl: String = "") {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("integrations.obsidian_save", json("name" to name, "path" to path, "restUrl" to restUrl.takeIf(String::isNotBlank), "enabled" to true))
                )
                if (HarnessJsonParser.bool(obj, "ok")) {
                    _statusBanner.value = "Saved Obsidian vault '$name'"
                    refreshIntegrations()
                } else {
                    _errorBanner.value = HarnessJsonParser.str(obj, "error", "Failed to save vault")
                }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun removeObsidianVault(name: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("integrations.obsidian_remove", json("name" to name))
                refreshIntegrations()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun saveErpConnection(name: String, type: String, baseUrl: String, token: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("integrations.erp_save", json("name" to name, "type" to type, "baseUrl" to baseUrl, "token" to token))
                )
                if (HarnessJsonParser.bool(obj, "ok")) {
                    _statusBanner.value = "Saved ERP connection '$name'"
                    refreshIntegrations()
                } else {
                    _errorBanner.value = HarnessJsonParser.str(obj, "error", "Failed to save ERP connection")
                }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun removeErpConnection(name: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("integrations.erp_remove", json("name" to name))
                refreshIntegrations()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun runIntegrationAction(action: String, extras: Map<String, Any?> = emptyMap()) {
        viewModelScope.launch {
            runCatching {
                val params = LinkedHashMap<String, Any?>(extras)
                params["action"] = action
                val obj = HarnessJsonParser.parseObject(gateway.callJson("integrations.execute", HarnessJsonParser.writeJson(params)))
                _integrationsOutput.value = HarnessJsonParser.str(obj, "output", HarnessJsonParser.str(obj, "error"))
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun setChannelControlPlaneUrl(url: String) {
        _channelControlPlaneUrl.value = url.trim()
        refreshChannels()
    }

    fun refreshChannels() {
        viewModelScope.launch {
            val cp = _channelControlPlaneUrl.value.takeIf(String::isNotBlank)
            runCatching {
                _channelProviders.value = HarnessParityJsonParser.parseChannelProviders(
                    gateway.callJson("channels.providers", json("controlPlaneUrl" to cp))
                )
            }
            runCatching {
                _channelConnections.value = HarnessParityJsonParser.parseChannelConnections(
                    gateway.callJson("channels.list", json("controlPlaneUrl" to cp))
                )
            }
        }
    }

    fun saveChannel(name: String, provider: String, botToken: String, defaultTarget: String, webhookUrl: String) {
        viewModelScope.launch {
            runCatching {
                val cp = _channelControlPlaneUrl.value.takeIf(String::isNotBlank)
                val raw = gateway.callJson(
                    "channels.save",
                    json(
                        "controlPlaneUrl" to cp,
                        "name" to name.trim(),
                        "provider" to provider.trim(),
                        "botToken" to botToken.takeIf(String::isNotBlank),
                        "defaultTarget" to defaultTarget.takeIf(String::isNotBlank),
                        "webhookUrl" to webhookUrl.takeIf(String::isNotBlank),
                        "enabled" to true,
                    ),
                )
                val obj = HarnessJsonParser.parseObject(raw)
                if (HarnessJsonParser.bool(obj, "ok")) {
                    _statusBanner.value = "Saved channel '$name'"
                    refreshChannels()
                } else {
                    _errorBanner.value = HarnessJsonParser.str(obj, "error", "Failed to save channel")
                }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun toggleChannel(name: String, enable: Boolean) {
        viewModelScope.launch {
            runCatching {
                val cp = _channelControlPlaneUrl.value.takeIf(String::isNotBlank)
                gateway.callJson(if (enable) "channels.enable" else "channels.disable", json("controlPlaneUrl" to cp, "name" to name))
                refreshChannels()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun deleteChannel(name: String) {
        viewModelScope.launch {
            runCatching {
                val cp = _channelControlPlaneUrl.value.takeIf(String::isNotBlank)
                gateway.callJson("channels.delete", json("controlPlaneUrl" to cp, "name" to name))
                refreshChannels()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun testChannel(name: String, deliver: Boolean = false, message: String = "Kompile mobile test") {
        viewModelScope.launch {
            runCatching {
                val cp = _channelControlPlaneUrl.value.takeIf(String::isNotBlank)
                val raw = gateway.callJson(
                    if (deliver) "channels.deliver" else "channels.test",
                    json("controlPlaneUrl" to cp, "name" to name, "message" to message),
                )
                val obj = HarnessJsonParser.parseObject(raw)
                _channelsOutput.value = HarnessJsonParser.str(obj, "message")
                    .ifBlank { HarnessJsonParser.str(obj, "error") }
                    .ifBlank { raw }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    // ── Storage & GC ──────────────────────────────────────────────────────────

    fun refreshStorage(path: String = _storageBrowsePath.value) {
        viewModelScope.launch {
            runCatching {
                _storageOverview.value = HarnessParityJsonParser.parseStorageOverview(gateway.callJson("storage.overview"))
            }
            runCatching {
                _storageBrowsePath.value = path
                _storageEntries.value = HarnessParityJsonParser.parseDiskEntries(
                    gateway.callJson("storage.browse", json("path" to path, "limit" to 100))
                )
            }
            runCatching {
                _gcConfigJson.value = gateway.callJson("storage.config_get")
            }
        }
    }

    fun runGc(action: String = "report", apply: Boolean = false, targets: List<String> = emptyList()) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson(
                        "storage.gc",
                        json("action" to action, "apply" to apply, "targets" to targets.takeIf { it.isNotEmpty() }),
                    )
                )
                _gcOutput.value = HarnessJsonParser.str(obj, "output", HarnessJsonParser.str(obj, "error"))
                refreshStorage()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun clearStorageCaches(tmpOnly: Boolean) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson(if (tmpOnly) "storage.tmp_clear" else "storage.caches_clear")
                )
                _statusBanner.value = "Reclaimed ${HarnessJsonParser.str(obj, "reclaimedFormatted", "0 B")}"
                refreshStorage()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    // ── Sources, Blobs, Roles & Peers Parity Completions ──────────────────────

    fun testBlobStore(name: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(gateway.callJson("blob.test", json("name" to name)))
                _sourcesOutput.value = HarnessJsonParser.str(obj, "message", HarnessJsonParser.str(obj, "error"))
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun saveRole(name: String, displayName: String, description: String, systemPrompt: String) {
        viewModelScope.launch {
            runCatching {
                val obj = HarnessJsonParser.parseObject(
                    gateway.callJson("roles.save", json("name" to name, "displayName" to displayName, "description" to description, "systemPrompt" to systemPrompt))
                )
                if (HarnessJsonParser.bool(obj, "ok")) {
                    _statusBanner.value = "Saved role '$name'"
                    refreshComponents()
                } else {
                    _errorBanner.value = HarnessJsonParser.str(obj, "error", "Failed to save role")
                }
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun deleteRole(name: String) {
        viewModelScope.launch {
            runCatching {
                gateway.callJson("roles.delete", json("name" to name))
                refreshComponents()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun runSourceAction(action: String, extras: Map<String, Any?> = emptyMap()) {
        viewModelScope.launch {
            runCatching {
                val params = LinkedHashMap<String, Any?>(extras)
                params["action"] = action
                val obj = HarnessJsonParser.parseObject(gateway.callJson("sources.execute", HarnessJsonParser.writeJson(params)))
                _sourcesOutput.value = HarnessJsonParser.str(obj, "output", HarnessJsonParser.str(obj, "error"))
                refreshSourcesAndBlobs()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun runPeerAction(action: String, extras: Map<String, Any?> = emptyMap()) {
        viewModelScope.launch {
            runCatching {
                val params = LinkedHashMap<String, Any?>(extras)
                params["action"] = action
                val raw = gateway.callJson("peer.execute", HarnessJsonParser.writeJson(params))
                _peerOutput.value = raw
                refreshPeers()
            }.onFailure { _errorBanner.value = it.message }
        }
    }

    fun cancelGeneration() {
        val id = activeTurnId
        activeChatJob?.cancel()
        activeChatJob = null
        activeTurnId = null
        _streamingState.value = null
        _isGenerating.value = false
        if (id != null) {
            viewModelScope.launch { runCatching { gateway.chatCancel(id) } }
        }
    }

    /**
     * Toggle real-time streaming TTS audio for a chat message via Kompile Model Staging
     * (`/v1/audio/speech` raw PCM16LE) through the embedded AOT mobile harness.
     */
    fun toggleSpeakMessage(
        messageId: String,
        text: String,
        stagingBaseUrl: String,
        voice: String = "",
        language: String = "",
        speed: Double? = null,
        sampleRate: Int? = null,
    ) {
        if (_speakingMessageId.value == messageId) {
            stopSpeaking()
            return
        }
        val baseUrl = stagingBaseUrl.trim()
        if (baseUrl.isBlank()) {
            _errorBanner.value = "Configure a Kompile Model Staging URL in Settings to use real-time audio."
            return
        }
        val trimmedText = text.trim()
        if (trimmedText.isBlank()) return

        activeAudioJob?.cancel()
        audioPlayer.stopImmediate()
        _speakingMessageId.value = messageId
        activeAudioJob = viewModelScope.launch {
            try {
                audioPlayer.streamAndPlay(
                    baseUrl = baseUrl,
                    text = trimmedText,
                    voice = voice,
                    language = language,
                    speed = speed,
                    sampleRate = sampleRate,
                )
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                _errorBanner.value = e.message ?: "Real-time audio playback failed"
            } finally {
                if (_speakingMessageId.value == messageId) {
                    _speakingMessageId.value = null
                }
            }
        }
    }

    fun stopSpeaking() {
        activeAudioJob?.cancel()
        activeAudioJob = null
        _speakingMessageId.value = null
        audioPlayer.stopImmediate()
        viewModelScope.launch { audioPlayer.stop() }
    }

    // ── Embedded Kourier & Native Peer Notifications ──────────────────────────

    private fun startKourierPolling() {
        kourierPollJob?.cancel()
        kourierPollJob = viewModelScope.launch {
            delay(2_000L)
            while (isActive) {
                if (_harnessAvailable.value && _peers.value.isNotEmpty()) {
                    pollKourierSnapshotSilently()
                }
                delay(15_000L)
            }
        }
    }

    private suspend fun pollKourierSnapshotSilently() {
        runCatching {
            val raw = withContext(Dispatchers.IO) { gateway.callJson("kourier.snapshot", json("limit" to 120)) }
            val snap = KourierJsonParser.parseSnapshot(raw)
            _kourierSnapshot.value = snap
            _kourierError.value = null
            runCatching { kourierNotificationManager.processSnapshot(snap) }
        }
    }

    fun refreshKourier() {
        viewModelScope.launch {
            _kourierLoading.value = true
            runCatching {
                val raw = withContext(Dispatchers.IO) { gateway.callJson("kourier.snapshot", json("limit" to 120)) }
                val snap = KourierJsonParser.parseSnapshot(raw)
                _kourierSnapshot.value = snap
                _kourierError.value = null
                runCatching { kourierNotificationManager.processSnapshot(snap) }
            }.onFailure { err ->
                _kourierError.value = err.message ?: "Failed to load Kourier snapshot"
            }
            _kourierLoading.value = false
        }
    }

    fun refreshKourierModels() {
        viewModelScope.launch {
            runCatching {
                val raw = withContext(Dispatchers.IO) { gateway.callJson("kourier.models", "{}") }
                _kourierModels.value = KourierJsonParser.parseModels(raw)
            }
        }
    }

    fun upsertKourierSchedule(schedulePayload: Map<String, Any?>, previousPeer: String = "") {
        viewModelScope.launch {
            _kourierLoading.value = true
            runCatching {
                val body = LinkedHashMap<String, Any?>(schedulePayload)
                if (previousPeer.isNotBlank()) {
                    body["previousPeer"] = previousPeer
                }
                val raw = withContext(Dispatchers.IO) {
                    gateway.callJson("kourier.schedule_upsert", HarnessJsonParser.writeJson(body))
                }
                val obj = HarnessJsonParser.parseObject(raw)
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error").ifBlank { "Schedule save failed" })
                }
                _statusBanner.value = "Saved Kourier schedule on ${body["targetPeer"] ?: "local"}"
                pollKourierSnapshotSilently()
            }.onFailure { err ->
                _kourierError.value = err.message ?: "Failed to save schedule"
            }
            _kourierLoading.value = false
        }
    }

    fun actionKourierSchedule(peer: String, scheduleId: String, scheduleAction: String) {
        viewModelScope.launch {
            _kourierLoading.value = true
            runCatching {
                val raw = withContext(Dispatchers.IO) {
                    gateway.callJson(
                        "kourier.schedule_action",
                        json(
                            "peer" to peer.ifBlank { "local" },
                            "scheduleId" to scheduleId,
                            "scheduleAction" to scheduleAction,
                        ),
                    )
                }
                val obj = HarnessJsonParser.parseObject(raw)
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error").ifBlank { "Schedule action failed" })
                }
                _statusBanner.value = "Schedule '$scheduleAction' completed on ${peer.ifBlank { "local" }}"
                pollKourierSnapshotSilently()
            }.onFailure { err ->
                _kourierError.value = err.message ?: "Schedule action failed"
            }
            _kourierLoading.value = false
        }
    }

    fun ackKourierInbox(
        peer: String,
        itemId: String,
        messageId: String = "",
        state: String = "ACKED",
        snoozeUntilMs: Long = 0L,
    ) {
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    gateway.callJson(
                        "kourier.inbox_ack",
                        json(
                            "peer" to peer,
                            "itemId" to itemId,
                            "messageId" to messageId.takeIf(String::isNotBlank),
                            "state" to state,
                            "snoozeUntilMs" to snoozeUntilMs,
                        ),
                    )
                }
                pollKourierSnapshotSilently()
            }.onFailure { err ->
                _kourierError.value = err.message ?: "Failed to update inbox item"
            }
        }
    }

    fun replyKourierSession(peer: String, sessionId: String, prompt: String, source: String = "kompile") {
        viewModelScope.launch {
            _kourierLoading.value = true
            runCatching {
                val raw = withContext(Dispatchers.IO) {
                    gateway.callJson(
                        "kourier.session_prompt",
                        json(
                            "peer" to peer,
                            "sessionId" to sessionId,
                            "prompt" to prompt.trim(),
                            "source" to source.ifBlank { "kompile" },
                        ),
                    )
                }
                val obj = HarnessJsonParser.parseObject(raw)
                if (!HarnessJsonParser.bool(obj, "ok")) {
                    throw IllegalStateException(HarnessJsonParser.str(obj, "error").ifBlank { "Reply failed" })
                }
                _statusBanner.value = "Sent reply to $peer ($sessionId)"
                pollKourierSnapshotSilently()
            }.onFailure { err ->
                _kourierError.value = err.message ?: "Failed to send reply"
            }
            _kourierLoading.value = false
        }
    }

    fun setKourierNotificationsEnabled(enabled: Boolean) {
        runCatching {
            kourierNotificationManager.notificationsEnabled = enabled
            if (enabled) kourierNotificationManager.ensureChannels()
        }
        _kourierNotificationsEnabled.value = enabled
        _statusBanner.value = if (enabled) "Kourier native notifications enabled" else "Kourier notifications muted"
    }

    fun setKourierBackgroundMonitorEnabled(enabled: Boolean) {
        runCatching { kourierNotificationManager.backgroundMonitorEnabled = enabled }
        _kourierBackgroundMonitorEnabled.value = enabled
        if (enabled) {
            setKourierNotificationsEnabled(true)
            runCatching { KourierMonitorForegroundService.start(getApplication()) }
            _statusBanner.value = "Background peer monitor started"
        } else {
            runCatching { KourierMonitorForegroundService.stop(getApplication()) }
            _statusBanner.value = "Background peer monitor stopped"
        }
    }

    fun handleNotificationDeepLink(route: String, peer: String = "", sessionId: String = "", source: String = "kompile") {
        if (route.isNotBlank()) {
            _pendingNavigationRoute.value = route
        }
        if (route == "kourier") {
            refreshKourier()
            if (peer.isNotBlank() && sessionId.isNotBlank()) {
                openPeerChat(peer, sessionId, source.ifBlank { "kompile" })
            }
        }
    }

    /**
     * Parses a {@code kompile://} URI, Web Harness URL, or bare chat ID and queues or immediately
     * launches the matching local or peer chat.
     */
    fun handleIncomingDeepLink(rawUrlOrId: String): Boolean {
        val target = ai.kompile.chat.local.android.harness.ChatDeepLink.parse(rawUrlOrId) ?: return false
        if (target.route == "kourier" && target.chatId.isBlank()) {
            _pendingNavigationRoute.value = "kourier"
            refreshKourier()
            return true
        }
        if (!harnessBootstrapped) {
            pendingChatLaunch = target
            return true
        }
        executeChatLaunch(target)
        return true
    }

    fun openChatById(
        chatId: String,
        peer: String = "",
        source: String = "kompile",
        resumePeer: Boolean = false,
    ) {
        val cleanId = chatId.trim()
        if (!ai.kompile.chat.local.android.harness.ChatDeepLink.isValidChatId(cleanId)) {
            _errorBanner.value = "Invalid chat ID: $chatId"
            return
        }
        val target = ai.kompile.chat.local.android.harness.ChatDeepLinkTarget(
            chatId = cleanId,
            peer = peer.trim(),
            source = source.trim().ifBlank { "kompile" },
            mode = if (resumePeer) "resume" else "",
        )
        if (!harnessBootstrapped) {
            pendingChatLaunch = target
            return
        }
        executeChatLaunch(target)
    }

    private fun executeChatLaunch(target: ai.kompile.chat.local.android.harness.ChatDeepLinkTarget) {
        val cleanId = target.chatId.trim()
        if (cleanId.isEmpty()) return
        val cleanPeer = target.peer.trim()
        val cleanSource = target.source.trim().ifBlank { "kompile" }

        // 1. Explicit remote peer chat
        if (cleanPeer.isNotEmpty() && !cleanPeer.equals("local", ignoreCase = true)) {
            if (target.mode == "resume") {
                resumePeerChat(
                    peerName = cleanPeer,
                    sessionId = cleanId,
                    source = cleanSource,
                    onResumed = { _pendingNavigationRoute.value = "chat" },
                )
            } else {
                openPeerChat(cleanPeer, cleanId, cleanSource)
            }
            return
        }

        // 2. Local session lookup first, then automatic search across paired peers
        viewModelScope.launch {
            _errorBanner.value = null
            val latestSessions = runCatching {
                HarnessJsonParser.parseSessions(gateway.callJson("sessions.list"))
            }.getOrDefault(_sessions.value)
            _sessions.value = latestSessions

            val localListed = latestSessions.any { it.id == cleanId }
            val localRead = runCatching {
                HarnessJsonParser.parseObject(gateway.callJson("sessions.read", json("sessionId" to cleanId)))
            }.getOrNull()
            val localOk = localRead != null && HarnessJsonParser.bool(localRead, "ok")
            val localTurns = if (localOk) HarnessJsonParser.list(localRead!!, "turns") else emptyList()

            if (localListed || localTurns.isNotEmpty()) {
                cancelGeneration()
                val loaded = localTurns.mapNotNull { entry ->
                    val t = entry as? Map<*, *> ?: return@mapNotNull null
                    val role = HarnessJsonParser.str(t, "role", "assistant")
                    val rawContent = HarnessJsonParser.str(t, "content")
                    UiMessage(
                        role = role,
                        content = if (role == "compaction") formatCompactionDivider(rawContent) else rawContent,
                    )
                }
                _activePeerChat.value = null
                _activeSessionId.value = cleanId
                _messages.value = loaded
                _streamingState.value = null
                _pendingNavigationRoute.value = "chat"
                val title = latestSessions.firstOrNull { it.id == cleanId }?.title?.ifBlank { cleanId } ?: cleanId
                _statusBanner.value = "Opened chat $title"
                refreshSessionStateAndBudget()
                return@launch
            }

            // 3. Not on this device — check cached or live paired peer chats for this chat ID
            val cachedMatch = _peerChats.value.firstOrNull { it.sessionId == cleanId }
            if (cachedMatch != null) {
                openPeerChat(cachedMatch.peer, cachedMatch.sessionId, cachedMatch.source)
                return@launch
            }

            if (_peers.value.isNotEmpty()) {
                val searched = runCatching {
                    val payload = json(
                        "action" to "chats_list",
                        "peer" to "all",
                        "query" to cleanId,
                        "limit" to 25,
                    )
                    HarnessJsonParser.parsePeerChats(gateway.callJson("peer.execute", payload))
                }.getOrNull()
                val peerMatch = searched?.chats?.firstOrNull { it.sessionId == cleanId }
                if (peerMatch != null) {
                    openPeerChat(peerMatch.peer, peerMatch.sessionId, peerMatch.source)
                    return@launch
                }
            }

            _errorBanner.value = "Chat \"$cleanId\" was not found on this device or paired peers."
        }
    }

    fun consumePendingNavigationRoute() {
        _pendingNavigationRoute.value = null
    }

    override fun onCleared() {
        peerChatTailJob?.cancel()
        kourierPollJob?.cancel()
        oauthPollJob?.cancel()
        activeChatJob?.cancel()
        activeAudioJob?.cancel()
        audioPlayer.stopImmediate()
        (gateway as? KompileHarnessClient)?.close()
        super.onCleared()
    }
}
