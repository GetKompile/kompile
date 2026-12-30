package ai.kompile.chat.local.android.harness

import ai.kompile.graph.reasoning.unified.MiniJson

/**
 * Strongly-typed Kotlin models and gateway contract for the AOT-compiled Kompile mobile harness
 * ({@code libkompile_harness_android.so} running in the isolated {@code :kompile_harness} process).
 */
interface MobileHarnessGateway {
    suspend fun callJson(method: String, paramsJson: String = "{}"): String
    suspend fun chatStart(paramsJson: String): String
    suspend fun chatPoll(turnId: String, timeoutMs: Long = 250L): String
    suspend fun chatToolResult(turnId: String, callId: String, resultJson: String, isError: Boolean): String
    suspend fun chatCancel(turnId: String): String
}

data class HarnessConfigUi(
    val provider: String = "kompile-local",
    val model: String = "",
    val baseUrl: String = "",
    val credentialName: String = "",
    val authMethod: String = "",
    val thinking: String = "",
    val defaultMemory: Boolean = true,
) {
    val isLocalRoute: Boolean
        get() = provider.isBlank() || provider.equals("kompile-local", ignoreCase = true)

    val isPeerRoute: Boolean
        get() = provider.equals("kompile-peer", ignoreCase = true)
}

data class HarnessCredentialUi(
    val providerId: String,
    val name: String,
    val type: String,
    val active: Boolean,
    val summary: String = "",
)

data class HarnessProviderUi(
    val id: String,
    val label: String,
    val kind: String,
    val vendor: String = id,
    val oauthProvider: String = "",
    val connected: Boolean = false,
    val activeAccount: String = "",
    val statusText: String = "",
    val supportsApiKey: Boolean = false,
    val interactiveLogin: Boolean = false,
    val loginMethods: List<String> = emptyList(),
    val credentials: List<HarnessCredentialUi> = emptyList(),
)

data class HarnessModelUi(
    val id: String,
    val contextWindow: Int = 0,
    val maxOutputTokens: Int = 0,
    val defaultVariant: String = "",
    val variants: List<String> = emptyList(),
    val peer: String = "",
    val remoteModelId: String = "",
    val name: String = "",
) {
    val displayName: String
        get() = name.ifBlank { remoteModelId.ifBlank { id } }
}

data class HarnessModelDiscoveryUi(
    val models: List<HarnessModelUi> = emptyList(),
    val status: String = "",
    val message: String = "",
    val peerErrors: List<String> = emptyList(),
)

data class HarnessPeerChatResumeResultUi(
    val peer: String,
    val remoteSessionId: String,
    val localSessionId: String,
    val title: String = "",
    val source: String = "kompile",
    val turnsImported: Int = 0,
    val reused: Boolean = false,
)

data class HarnessPeerUi(
    val name: String,
    val address: String,
    val fingerprint: String = "",
    val remoteHostname: String = "",
    val selfPeer: Boolean = false,
    val validSyncPeer: Boolean = true,
    val invalidReason: String = "",
)

data class HarnessDiscoveredPeerUi(
    val suggestedName: String,
    val hostname: String,
    val address: String,
    val fingerprint: String = "",
)

data class HarnessPeerChatSummaryUi(
    val peer: String,
    val sessionId: String,
    val source: String = "kompile",
    val sourceDisplayName: String = "Kompile",
    val title: String = "",
    val agent: String = "",
    val messageCount: Int = 0,
    val lastModifiedMillis: Long = 0L,
    val workingDirectory: String = "",
    val projectName: String = "",
    val model: String = "",
    val provider: String = "",
    val thinkingLevel: String = "",
    val liveActive: Boolean = false,
    val activeReason: String = "",
)

data class HarnessPeerChatsResultUi(
    val peersQueried: List<String> = emptyList(),
    val total: Int = 0,
    val count: Int = 0,
    val chats: List<HarnessPeerChatSummaryUi> = emptyList(),
    val peerErrors: List<String> = emptyList(),
)

data class HarnessPeerChatToolUseUi(
    val callId: String = "",
    val tool: String = "",
    val toolName: String = "",
    val displayName: String = "",
    val input: String = "",
    val status: String = "",
    val ok: Boolean? = null,
    val preview: String = "",
    val error: String = "",
)

data class HarnessPeerChatTurnUi(
    val role: String,
    val content: String,
    val thinking: String = "",
    val timestamp: String = "",
    val streaming: Boolean = false,
    val toolUses: List<HarnessPeerChatToolUseUi> = emptyList(),
)

data class HarnessPeerChatTranscriptUi(
    val peer: String,
    val sessionId: String,
    val source: String = "kompile",
    val sourceDisplayName: String = "Kompile",
    val title: String = "",
    val workingDirectory: String = "",
    val projectName: String = "",
    val totalTurns: Int = 0,
    val startIndex: Int = 0,
    val hasMore: Boolean = false,
    val nextBefore: Int? = null,
    val externallyActive: Boolean = false,
    val activeReason: String = "",
    val route: String = "",
    val model: String = "",
    val provider: String = "",
    val thinkingLevel: String = "",
    val turns: List<HarnessPeerChatTurnUi> = emptyList(),
)

data class HarnessPeerComputerResultUi(
    val ok: Boolean,
    val peer: String,
    val hostname: String = "",
    val action: String = "status",
    val backend: String = "",
    val available: Boolean = false,
    val sandboxed: Boolean = false,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val detail: String = "",
    val output: String = "",
    val error: String = "",
    val imageMimeType: String = "",
    val imageDataUrl: String = "",
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
) {
    val imageBase64: String
        get() {
            val comma = imageDataUrl.indexOf(',')
            return if (comma >= 0) imageDataUrl.substring(comma + 1) else imageDataUrl
        }
}

data class HarnessSourceUi(
    val name: String,
    val type: String,
    val ref: String,
    val mode: String,
    val enabled: Boolean = true,
    val components: List<String> = emptyList(),
    val description: String = "",
)

data class HarnessBlobStoreUi(
    val name: String,
    val provider: String,
    val endpoint: String = "",
    val bucket: String = "",
    val region: String = "",
    val localPath: String = "",
    val hasCredentials: Boolean = false,
)

data class HarnessSkillUi(
    val name: String,
    val displayName: String,
    val description: String,
    val category: String,
    val builtIn: Boolean,
    val promptTemplate: String = "",
)

data class HarnessRoleUi(
    val name: String,
    val displayName: String,
    val description: String,
    val category: String,
    val builtIn: Boolean,
    val active: Boolean,
)

data class HarnessMcpServerUi(
    val name: String,
    val scope: String,
    val transport: String,
    val endpoint: String,
)

data class HarnessPluginUi(
    val id: String,
    val version: String,
    val capabilities: List<String>,
    val toolIds: List<String>,
)

data class HarnessSessionSummaryUi(
    val id: String,
    val title: String,
    val timestamp: String,
    val agent: String,
    val lastModified: Long = 0L,
)

data class HarnessOAuthSessionUi(
    val sessionId: String,
    val provider: String,
    val status: String = "running",
    val authUrl: String? = null,
    val instructions: String? = null,
    val deviceUserCode: String? = null,
    val deviceVerificationUri: String? = null,
    val promptId: String? = null,
    val promptMessage: String? = null,
    val promptSecret: Boolean = false,
    val statusMessage: String = "",
    val error: String? = null,
)

/**
 * Pure-JVM + Android JSON parser backed by {@link MiniJson} (no Android org.json stubs).
 */
object HarnessJsonParser {

    @Suppress("UNCHECKED_CAST")
    fun parseObject(rawJson: String): Map<String, Any?> =
        MiniJson.parseObject(rawJson) as Map<String, Any?>

    fun writeJson(value: Any?): String = MiniJson.write(value)

    fun str(map: Map<*, *>?, key: String, default: String = ""): String =
        (map?.get(key) as? String) ?: default

    fun bool(map: Map<*, *>?, key: String, default: Boolean = false): Boolean =
        when (val v = map?.get(key)) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true)
            else -> default
        }

    fun intVal(map: Map<*, *>?, key: String, default: Int = 0): Int =
        (map?.get(key) as? Number)?.toInt() ?: default

    fun longVal(map: Map<*, *>?, key: String, default: Long = 0L): Long =
        (map?.get(key) as? Number)?.toLong() ?: default

    @Suppress("UNCHECKED_CAST")
    fun obj(map: Map<*, *>?, key: String): Map<String, Any?>? =
        map?.get(key) as? Map<String, Any?>

    fun list(map: Map<*, *>?, key: String): List<Any?> =
        (map?.get(key) as? List<*>) ?: emptyList()

    fun stringList(raw: Any?): List<String> =
        (raw as? List<*>)?.mapNotNull { (it as? String)?.takeIf(String::isNotBlank) } ?: emptyList()

    fun parseConfig(root: Map<*, *>?): HarnessConfigUi {
        if (root == null) return HarnessConfigUi()
        val provider = str(root, "provider").ifBlank { "kompile-local" }
        return HarnessConfigUi(
            provider = provider,
            model = str(root, "model"),
            baseUrl = str(root, "baseUrl"),
            credentialName = str(root, "credentialName"),
            authMethod = str(root, "authMethod"),
            thinking = str(root, "thinking"),
            defaultMemory = bool(root, "defaultMemory", true),
        )
    }

    fun parseProviders(rawJson: String): Pair<List<HarnessProviderUi>, HarnessConfigUi> {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) {
            throw IllegalStateException(str(root, "error", "Failed to list providers"))
        }
        val config = parseConfig(obj(root, "config"))
        val providers = list(root, "providers").mapNotNull { entry ->
            val p = entry as? Map<*, *> ?: return@mapNotNull null
            val id = str(p, "id")
            val creds = list(p, "credentials").mapNotNull { cEntry ->
                val c = cEntry as? Map<*, *> ?: return@mapNotNull null
                HarnessCredentialUi(
                    providerId = str(c, "providerId", id),
                    name = str(c, "name"),
                    type = str(c, "type"),
                    active = bool(c, "active"),
                    summary = str(c, "summary"),
                )
            }
            HarnessProviderUi(
                id = id,
                label = str(p, "label", id),
                kind = str(p, "kind"),
                vendor = str(p, "vendor", id),
                oauthProvider = str(p, "oauthProvider"),
                connected = bool(p, "connected"),
                activeAccount = str(p, "activeAccount"),
                statusText = str(p, "statusText"),
                supportsApiKey = bool(p, "supportsApiKey"),
                interactiveLogin = bool(p, "interactiveLogin"),
                loginMethods = stringList(p["loginMethods"]),
                credentials = creds,
            )
        }
        return providers to config
    }

    fun parseModelDiscovery(rawJson: String): HarnessModelDiscoveryUi {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) {
            throw IllegalStateException(str(root, "error", "Model discovery failed"))
        }
        val models = list(root, "models").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            val peer = str(m, "peer")
            val remoteId = str(m, "remoteModelId", str(m, "id"))
            val id = str(m, "qualifiedId", str(m, "id")).ifBlank {
                if (peer.isNotBlank() && remoteId.isNotBlank()) "$peer/$remoteId" else remoteId
            }
            if (id.isBlank()) return@mapNotNull null
            val resolvedPeer = peer.ifBlank {
                if (id.contains('/')) id.substringBefore('/') else ""
            }
            val resolvedRemote = remoteId.ifBlank {
                if (id.contains('/')) id.substringAfter('/') else id
            }
            HarnessModelUi(
                id = id,
                contextWindow = intVal(m, "contextWindow"),
                maxOutputTokens = intVal(m, "maxOutputTokens"),
                defaultVariant = str(m, "defaultVariant", str(m, "defaultThinking")),
                variants = stringList(m["variants"]).ifEmpty { stringList(m["thinkingVariants"]) },
                peer = resolvedPeer,
                remoteModelId = resolvedRemote,
                name = str(m, "name", resolvedRemote),
            )
        }
        val errors = buildList {
            addAll(stringList(root["peerErrors"]))
            list(root, "peers").forEach { entry ->
                val p = entry as? Map<*, *> ?: return@forEach
                if (!bool(p, "ok", true)) {
                    val pName = str(p, "peer")
                    val err = str(p, "error")
                    if (err.isNotBlank()) {
                        val line = if (pName.isNotBlank()) "$pName: $err" else err
                        if (!contains(line)) add(line)
                    }
                }
            }
        }
        return HarnessModelDiscoveryUi(
            models = models,
            status = str(root, "status"),
            message = str(root, "message"),
            peerErrors = errors,
        )
    }

    fun parseModels(rawJson: String): List<HarnessModelUi> =
        parseModelDiscovery(rawJson).models

    fun parsePeerChatResume(rawJson: String): HarnessPeerChatResumeResultUi {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) {
            throw IllegalStateException(str(root, "error", "Failed to resume peer chat"))
        }
        val chat = obj(root, "chat")
        val localSessionId = str(chat, "id", str(root, "sessionId"))
        if (localSessionId.isBlank()) {
            throw IllegalStateException("Peer chat resume did not return a local session id")
        }
        return HarnessPeerChatResumeResultUi(
            peer = str(root, "peer"),
            remoteSessionId = str(root, "remoteSessionId"),
            localSessionId = localSessionId,
            title = str(chat, "name", str(root, "remoteSessionId", localSessionId)),
            source = str(root, "source", "kompile"),
            turnsImported = intVal(root, "turnsImported", 0),
            reused = bool(root, "reused", false),
        )
    }

    fun parsePeers(rawJson: String): List<HarnessPeerUi> {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) {
            throw IllegalStateException(str(root, "error", "Peer list failed"))
        }
        return list(root, "peers").mapNotNull { entry ->
            val p = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessPeerUi(
                name = str(p, "name"),
                address = str(p, "address"),
                fingerprint = str(p, "fingerprint"),
                remoteHostname = str(p, "remoteHostname"),
                selfPeer = bool(p, "selfPeer"),
                validSyncPeer = bool(p, "validSyncPeer", true),
                invalidReason = str(p, "invalidReason"),
            )
        }
    }

    fun parseDiscoveredPeers(rawJson: String): List<HarnessDiscoveredPeerUi> {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) {
            throw IllegalStateException(str(root, "error", "Peer discovery failed"))
        }
        return list(root, "discovered").mapNotNull { entry ->
            val d = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessDiscoveredPeerUi(
                suggestedName = str(d, "suggestedName", str(d, "hostname", "peer")),
                hostname = str(d, "hostname"),
                address = str(d, "address"),
                fingerprint = str(d, "fingerprint"),
            )
        }
    }

    fun parsePeerChats(rawJson: String): HarnessPeerChatsResultUi {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) {
            throw IllegalStateException(str(root, "error", "Peer chats list failed"))
        }
        val chats = list(root, "chats").mapNotNull { entry ->
            val c = entry as? Map<*, *> ?: return@mapNotNull null
            val sessionId = str(c, "sessionId")
            if (sessionId.isBlank()) return@mapNotNull null
            val source = str(c, "source", "kompile").ifBlank { "kompile" }
            HarnessPeerChatSummaryUi(
                peer = str(c, "peer", str(root, "peer")),
                sessionId = sessionId,
                source = source,
                sourceDisplayName = str(c, "sourceDisplayName", source),
                title = str(c, "title", sessionId).ifBlank { sessionId },
                agent = str(c, "agent"),
                messageCount = intVal(c, "messageCount", 0),
                lastModifiedMillis = longVal(c, "lastModifiedMillis", 0L),
                workingDirectory = str(c, "workingDirectory"),
                projectName = str(c, "projectName"),
                model = str(c, "model"),
                provider = str(c, "provider"),
                thinkingLevel = str(c, "thinkingLevel"),
                liveActive = bool(c, "liveActive", false),
                activeReason = str(c, "activeReason"),
            )
        }
        return HarnessPeerChatsResultUi(
            peersQueried = stringList(root["peersQueried"]),
            total = intVal(root, "total", chats.size),
            count = intVal(root, "count", chats.size),
            chats = chats,
            peerErrors = stringList(root["peerErrors"]),
        )
    }

    fun parsePeerComputer(rawJson: String, peerFallback: String = ""): HarnessPeerComputerResultUi {
        val root = parseObject(rawJson)
        val ok = bool(root, "ok", false)
        val img = obj(root, "image")
        return HarnessPeerComputerResultUi(
            ok = ok,
            peer = str(root, "peer", peerFallback).ifBlank { peerFallback },
            hostname = str(root, "hostname"),
            action = str(root, "action", "status"),
            backend = str(root, "backend"),
            available = bool(root, "available", false),
            sandboxed = bool(root, "sandboxed", false),
            screenWidth = intVal(root, "screenWidth", 0),
            screenHeight = intVal(root, "screenHeight", 0),
            detail = str(root, "detail"),
            output = str(root, "output"),
            error = str(root, "error", if (ok) "" else str(root, "detail")),
            imageMimeType = str(img, "mimeType"),
            imageDataUrl = str(img, "dataUrl"),
            imageWidth = intVal(img, "width", 0),
            imageHeight = intVal(img, "height", 0),
        )
    }

    fun parsePeerChatTranscript(rawJson: String): HarnessPeerChatTranscriptUi {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) {
            throw IllegalStateException(str(root, "error", "Peer chat read failed"))
        }
        val meta = obj(root, "metadata")
        val sessionId = str(root, "sessionId")
        val source = str(root, "source", str(meta, "source", "kompile")).ifBlank { "kompile" }
        val sourceDisplayName = str(root, "sourceDisplayName", str(meta, "sourceDisplayName", source))
        val hasMore = bool(root, "hasMore", false)
        val nextBefore = (root["nextBefore"] as? Number)?.toInt()
        val turns = list(root, "turns").mapNotNull { entry ->
            val t = entry as? Map<*, *> ?: return@mapNotNull null
            val tools = list(t, "toolUses").mapNotNull { tcEntry ->
                val tc = tcEntry as? Map<*, *> ?: return@mapNotNull null
                val detail = obj(tc, "detail")
                val okVal = when (val rawOk = tc["ok"]) {
                    is Boolean -> rawOk
                    is String -> rawOk.toBooleanStrictOrNull()
                    else -> null
                }
                val toolName = str(tc, "toolName", str(tc, "tool"))
                HarnessPeerChatToolUseUi(
                    callId = str(tc, "callId"),
                    tool = str(tc, "tool"),
                    toolName = toolName,
                    displayName = str(detail, "displayName", toolName),
                    input = str(tc, "input"),
                    status = str(tc, "status"),
                    ok = okVal,
                    preview = str(detail, "preview"),
                    error = str(detail, "error"),
                )
            }
            HarnessPeerChatTurnUi(
                role = str(t, "role", "assistant"),
                content = str(t, "content"),
                thinking = str(t, "thinking"),
                timestamp = str(t, "timestamp"),
                streaming = bool(t, "streaming", false),
                toolUses = tools,
            )
        }
        return HarnessPeerChatTranscriptUi(
            peer = str(root, "peer"),
            sessionId = sessionId,
            source = source,
            sourceDisplayName = sourceDisplayName,
            title = str(root, "title", sessionId).ifBlank { sessionId },
            workingDirectory = str(root, "workingDirectory"),
            projectName = str(root, "projectName"),
            totalTurns = intVal(root, "totalTurns", turns.size),
            startIndex = intVal(root, "startIndex", 0),
            hasMore = hasMore,
            nextBefore = nextBefore,
            externallyActive = bool(root, "externallyActive", false),
            activeReason = str(root, "activeReason"),
            route = str(meta, "route"),
            model = str(meta, "model"),
            provider = str(meta, "provider"),
            thinkingLevel = str(meta, "thinkingLevel"),
            turns = turns,
        )
    }

    fun parseSources(rawJson: String): List<HarnessSourceUi> {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) {
            throw IllegalStateException(str(root, "error", "Sources status failed"))
        }
        val data = obj(root, "data") ?: root
        return list(data, "sources").mapNotNull { entry ->
            val s = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessSourceUi(
                name = str(s, "name"),
                type = str(s, "type"),
                ref = str(s, "ref"),
                mode = str(s, "mode", "read-only"),
                enabled = bool(s, "enabled", true),
                components = stringList(s["components"]),
                description = str(s, "description"),
            )
        }
    }

    fun parseBlobStores(rawJson: String): List<HarnessBlobStoreUi> {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) return emptyList()
        return list(root, "stores").mapNotNull { entry ->
            val s = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessBlobStoreUi(
                name = str(s, "name"),
                provider = str(s, "provider"),
                endpoint = str(s, "endpoint"),
                bucket = str(s, "bucket"),
                region = str(s, "region"),
                localPath = str(s, "localPath"),
                hasCredentials = bool(s, "hasCredentials"),
            )
        }
    }

    fun parseSkills(rawJson: String): List<HarnessSkillUi> {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) return emptyList()
        return list(root, "skills").mapNotNull { entry ->
            val s = entry as? Map<*, *> ?: return@mapNotNull null
            val name = str(s, "name")
            HarnessSkillUi(
                name = name,
                displayName = str(s, "displayName", name),
                description = str(s, "description"),
                category = str(s, "category"),
                builtIn = bool(s, "builtIn"),
                promptTemplate = str(s, "promptTemplate"),
            )
        }
    }

    fun parseRoles(rawJson: String): Pair<List<HarnessRoleUi>, String> {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) return emptyList<HarnessRoleUi>() to ""
        val active = str(root, "activeRole")
        val roles = list(root, "roles").mapNotNull { entry ->
            val r = entry as? Map<*, *> ?: return@mapNotNull null
            val name = str(r, "name")
            HarnessRoleUi(
                name = name,
                displayName = str(r, "displayName", name),
                description = str(r, "description"),
                category = str(r, "category"),
                builtIn = bool(r, "builtIn"),
                active = bool(r, "active"),
            )
        }
        return roles to active
    }

    fun parseMcpServers(rawJson: String): List<HarnessMcpServerUi> {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) return emptyList()
        return list(root, "servers").mapNotNull { entry ->
            val s = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessMcpServerUi(
                name = str(s, "name"),
                scope = str(s, "scope", "user"),
                transport = str(s, "transport", "http"),
                endpoint = str(s, "endpoint"),
            )
        }
    }

    fun parsePlugins(rawJson: String): List<HarnessPluginUi> {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) return emptyList()
        return list(root, "plugins").mapNotNull { entry ->
            val p = entry as? Map<*, *> ?: return@mapNotNull null
            val toolIds = list(p, "tools").mapNotNull { t ->
                val tm = t as? Map<*, *> ?: return@mapNotNull null
                str(tm, "id").takeIf(String::isNotBlank)
            }
            HarnessPluginUi(
                id = str(p, "id"),
                version = str(p, "version"),
                capabilities = stringList(p["capabilities"]),
                toolIds = toolIds,
            )
        }
    }

    fun parseSessions(rawJson: String): List<HarnessSessionSummaryUi> {
        val root = parseObject(rawJson)
        if (!bool(root, "ok")) return emptyList()
        return list(root, "sessions").mapNotNull { entry ->
            val s = entry as? Map<*, *> ?: return@mapNotNull null
            val id = str(s, "id")
            HarnessSessionSummaryUi(
                id = id,
                title = str(s, "title").ifBlank { id },
                timestamp = str(s, "timestamp"),
                agent = str(s, "agent"),
                lastModified = longVal(s, "lastModified"),
            )
        }
    }

    fun parseWebModelRunnerStatus(rawJson: String): HarnessWebModelRunnerStatusUi {
        val root = parseObject(rawJson)
        val models = list(root, "models").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessWebModelItemUi(
                id = str(m, "id"),
                path = str(m, "path"),
                hasWebPlan = bool(m, "hasWebPlan"),
                shaderFormat = str(m, "shaderFormat"),
                sdnbShardCount = intVal(m, "sdnbShardCount"),
                archiveBytes = longVal(m, "archiveBytes"),
            )
        }
        return HarnessWebModelRunnerStatusUi(
            bundledWasmAvailable = bool(root, "bundledWasmAvailable"),
            bundledWasmBytes = longVal(root, "bundledWasmBytes"),
            spirvInBrowserCompiler = bool(root, "spirvInBrowserCompiler", true),
            running = bool(root, "running"),
            url = str(root, "url"),
            port = intVal(root, "port"),
            modelPath = str(root, "modelPath"),
            totalSdzModels = intVal(root, "totalSdzModels", models.size),
            webReadyModels = intVal(root, "webReadyModels"),
            models = models,
        )
    }
}

data class HarnessWebModelItemUi(
    val id: String,
    val path: String,
    val hasWebPlan: Boolean = false,
    val shaderFormat: String = "none",
    val sdnbShardCount: Int = 0,
    val archiveBytes: Long = 0L,
)

data class HarnessWebModelRunnerStatusUi(
    val bundledWasmAvailable: Boolean = false,
    val bundledWasmBytes: Long = 0L,
    val spirvInBrowserCompiler: Boolean = true,
    val running: Boolean = false,
    val url: String = "",
    val port: Int = 0,
    val modelPath: String = "",
    val totalSdzModels: Int = 0,
    val webReadyModels: Int = 0,
    val models: List<HarnessWebModelItemUi> = emptyList(),
)
