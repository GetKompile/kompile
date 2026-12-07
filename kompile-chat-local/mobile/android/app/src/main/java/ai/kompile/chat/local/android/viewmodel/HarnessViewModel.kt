package ai.kompile.chat.local.android.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ai.kompile.chat.local.android.harness.HarnessBlobStoreUi
import ai.kompile.chat.local.android.harness.HarnessConfigUi
import ai.kompile.chat.local.android.harness.HarnessDiscoveredPeerUi
import ai.kompile.chat.local.android.harness.HarnessJsonParser
import ai.kompile.chat.local.android.harness.HarnessMcpServerUi
import ai.kompile.chat.local.android.harness.HarnessModelUi
import ai.kompile.chat.local.android.harness.HarnessOAuthSessionUi
import ai.kompile.chat.local.android.harness.HarnessPeerUi
import ai.kompile.chat.local.android.harness.HarnessPluginUi
import ai.kompile.chat.local.android.harness.HarnessProviderUi
import ai.kompile.chat.local.android.harness.HarnessRoleUi
import ai.kompile.chat.local.android.harness.HarnessSessionSummaryUi
import ai.kompile.chat.local.android.harness.HarnessSkillUi
import ai.kompile.chat.local.android.harness.HarnessSourceUi
import ai.kompile.chat.local.android.harness.KompileHarnessClient
import ai.kompile.chat.local.android.harness.MobileHarnessGateway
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

    private val _modelsLoading = MutableStateFlow(false)
    val modelsLoading: StateFlow<Boolean> = _modelsLoading.asStateFlow()

    private val _oauthSession = MutableStateFlow<HarnessOAuthSessionUi?>(null)
    val oauthSession: StateFlow<HarnessOAuthSessionUi?> = _oauthSession.asStateFlow()

    private val _peers = MutableStateFlow<List<HarnessPeerUi>>(emptyList())
    val peers: StateFlow<List<HarnessPeerUi>> = _peers.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<HarnessDiscoveredPeerUi>>(emptyList())
    val discoveredPeers: StateFlow<List<HarnessDiscoveredPeerUi>> = _discoveredPeers.asStateFlow()

    private val _peerOutput = MutableStateFlow("")
    val peerOutput: StateFlow<String> = _peerOutput.asStateFlow()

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

    private var activeTurnId: String? = null
    private var activeChatJob: Job? = null
    private var oauthPollJob: Job? = null

    init {
        refreshAll()
    }

    fun clearBanners() {
        _statusBanner.value = null
        _errorBanner.value = null
    }

    fun refreshAll() {
        viewModelScope.launch {
            refreshProvidersAndConfig()
            refreshPeers()
            refreshSourcesAndBlobs()
            refreshComponents()
            refreshSessions()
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

    fun discoverModelsForProvider(providerId: String, baseUrl: String = "") {
        viewModelScope.launch {
            _modelsLoading.value = true
            runCatching {
                val payload = json("provider" to providerId, "baseUrl" to baseUrl.takeIf(String::isNotBlank))
                _discoveredModels.value = HarnessJsonParser.parseModels(gateway.callJson("providers.models", payload))
                _errorBanner.value = null
            }.onFailure {
                _discoveredModels.value = emptyList()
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

    fun addPeer(name: String, address: String, fingerprint: String = "", tokenFile: String = "") {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val payload = json(
                    "action" to "add",
                    "peer" to name.trim(),
                    "address" to address.trim().takeIf(String::isNotBlank),
                    "fingerprint" to fingerprint.trim().takeIf(String::isNotBlank),
                    "tokenFile" to tokenFile.trim().takeIf(String::isNotBlank),
                    "confirmed" to true,
                )
                val raw = gateway.callJson("peer.execute", payload)
                val obj = HarnessJsonParser.parseObject(raw)
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
                _statusBanner.value = "Paired peer '$name'"
                _peerOutput.value = raw
                refreshPeers()
                refreshProvidersAndConfig()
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

    fun listPeerModels(peerName: String = "all") {
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val raw = gateway.callJson("peer.execute", json("action" to "models", "peer" to peerName))
                val obj = HarnessJsonParser.parseObject(raw)
                _peerOutput.value = raw
                if (!HarnessJsonParser.bool(obj, "ok")) throw IllegalStateException(HarnessJsonParser.str(obj, "error"))
            }.onFailure { _errorBanner.value = it.message }
            _busy.value = false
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
                    UiMessage(
                        role = HarnessJsonParser.str(t, "role", "assistant"),
                        content = HarnessJsonParser.str(t, "content"),
                    )
                }
                _activeSessionId.value = sessionId
                _messages.value = loaded
                _streamingState.value = null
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

        _messages.value = _messages.value + UiMessage(role = "user", content = text)
        _isGenerating.value = true
        _errorBanner.value = null
        _streamingState.value = StreamingUiState(phase = "starting")

        activeChatJob = viewModelScope.launch {
            try {
                val hostTools: List<Map<String, Any?>>? = hostGraphToolCatalogJson?.takeIf(String::isNotBlank)?.let { raw ->
                    runCatching {
                        val parsed = MiniJson.parse(raw) as? List<*> ?: return@runCatching null
                        parsed.mapNotNull { entry ->
                            val t = entry as? Map<*, *> ?: return@mapNotNull null
                            val name = HarnessJsonParser.str(t, "name")
                            if (name.isBlank()) return@mapNotNull null
                            mapOf(
                                "name" to name,
                                "description" to HarnessJsonParser.str(t, "description"),
                                "inputSchema" to (t["inputSchema"] ?: t["parameters"] ?: mapOf("type" to "object")),
                            )
                        }.takeIf { it.isNotEmpty() }
                    }.getOrNull()
                }

                val startPayload = json(
                    "sessionId" to sessionId,
                    "message" to text,
                    "provider" to cfg.provider,
                    "model" to cfg.model.takeIf(String::isNotBlank),
                    "baseUrl" to cfg.baseUrl.takeIf(String::isNotBlank),
                    "credentialName" to cfg.credentialName.takeIf(String::isNotBlank),
                    "role" to _activeRole.value.takeIf(String::isNotBlank),
                    "enableTools" to true,
                    "includeMemory" to cfg.defaultMemory,
                    "hostTools" to hostTools,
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
                                    executeHostGraphTool?.invoke(tool, argsJson)
                                        ?: Result.failure(IllegalStateException("Host graph tool '$tool' unavailable"))
                                }
                                gateway.chatToolResult(
                                    turnId = turnId,
                                    callId = callId,
                                    resultJson = res.getOrElse { it.message ?: "Host tool error" },
                                    isError = res.isFailure,
                                )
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

    override fun onCleared() {
        oauthPollJob?.cancel()
        activeChatJob?.cancel()
        (gateway as? KompileHarnessClient)?.close()
        super.onCleared()
    }
}
