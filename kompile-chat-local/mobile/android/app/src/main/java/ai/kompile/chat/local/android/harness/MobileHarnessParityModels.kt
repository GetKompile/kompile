package ai.kompile.chat.local.android.harness

/**
 * Strongly-typed Kotlin UI models and parsers for full Web Harness parity across
 * Slash Commands, Compaction, Session Config/Failover/Safety, Insights/Cost, Tasks/Subagents/Logs,
 * Peer Host Control (Remote Processes, Enforcers, Terminal, Companions), Integrations, Channels,
 * and Storage/GC.
 */
data class HarnessSlashCommandUi(
    val name: String,
    val command: String,
    val support: String,
    val description: String = "",
)

data class HarnessContextBudgetUi(
    val sessionId: String = "",
    val estimatedTokens: Long = 0L,
    val contextWindowTokens: Int = 128_000,
    val modelMaxContextWindow: Int = 0,
    val maxOutputTokens: Int = 8_192,
    val inputBudgetTokens: Int = 0,
    val percentUsed: Double = 0.0,
    val autoCompactEnabled: Boolean = true,
    val autoCompactThreshold: Double = 0.80,
    val messageCount: Int = 0,
)

data class HarnessSessionStateUi(
    val sessionId: String = "",
    val planMode: Boolean = false,
    val thinking: String = "",
    val role: String = "",
    val provider: String = "",
    val model: String = "",
)

data class HarnessAttachmentUi(
    val name: String,
    val path: String,
    val mimeType: String,
    val isImage: Boolean,
    val base64Data: String? = null,
    val textContent: String? = null,
)

data class HarnessUsageUi(
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val totalTokens: Long = 0L,
)

data class HarnessFailoverRungUi(
    val provider: String = "",
    val model: String = "",
    val credentialName: String = "",
    val label: String = "",
)

data class HarnessFailoverLadderUi(
    val enabled: Boolean = false,
    val rungs: List<HarnessFailoverRungUi> = emptyList(),
)

data class HarnessSubagentPolicyUi(
    val maxConcurrent: Int = 4,
    val bannedModels: List<String> = emptyList(),
    val defaultTokenBudget: Long = 0L,
    val defaultWallClockMinutes: Int = 0,
    val workerAutoResume: Boolean = false,
)

data class HarnessPermissionRowUi(
    val key: String,
    val defaultLevel: String,
    val effectiveLevel: String,
    val overrideLevel: String = "",
    val roleLevel: String = "",
)

data class HarnessEnforcerPolicyUi(
    val enabled: Boolean = true,
    val bannedPatterns: List<String> = emptyList(),
)

data class HarnessEnforcersUi(
    val process: HarnessEnforcerPolicyUi = HarnessEnforcerPolicyUi(),
    val build: HarnessEnforcerPolicyUi = HarnessEnforcerPolicyUi(),
    val judgeEnabled: Boolean = false,
    val judgeMode: String = "auto",
)

data class HarnessAutoCompactUi(
    val enabled: Boolean = true,
    val threshold: Double = 0.80,
    val reserveTokens: Int = 0,
    val contextWindowTokens: Int = 0,
    val maxOutputTokens: Int = 0,
    val effectiveContextWindow: Int = 0,
    val effectiveMaxOutputTokens: Int = 0,
    val modelMaxContextWindow: Int = 0,
    val localMode: String = "tiered",
)

data class HarnessLoopUi(
    val id: String,
    val schedule: String,
    val prompt: String,
    val status: String,
    val isCron: Boolean = false,
    val fireCount: Int = 0,
)

data class HarnessQueueItemUi(
    val id: String,
    val content: String,
    val status: String = "PENDING",
)

data class HarnessTodoItemUi(
    val id: String,
    val subject: String,
    val status: String,
    val priority: String = "medium",
)

data class HarnessLogEntryUi(
    val logId: String,
    val name: String,
    val scope: String,
    val sizeBytes: Long = 0L,
    val peer: String = "",
)

data class HarnessSessionMetricsUi(
    val turns: Int = 0,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val totalTokens: Long = 0L,
    val estimatedCostUsd: Double = 0.0,
)

data class HarnessRemoteProcessUi(
    val processId: String,
    val sessionId: String,
    val kind: String,
    val state: String,
    val pid: Long,
    val command: String,
    val description: String = "",
)

data class HarnessRemoteTerminalSessionUi(
    val id: String,
    val command: String,
    val workingDirectory: String,
    val running: Boolean,
    val exitCode: Int? = null,
    val lineCount: Int = 0,
)

data class HarnessCompanionStatusUi(
    val hostname: String = "",
    val contextualIntelligenceInstalled: Boolean = false,
    val contextualIntelligenceRunning: Boolean = false,
    val contextualIntelligenceUrl: String = "",
    val crawlManagerInstalled: Boolean = false,
    val crawlManagerRunning: Boolean = false,
    val crawlUrl: String = "",
    val codingToolsInstalled: Boolean = false,
    val codingToolsRunning: Boolean = false,
    val codingToolsUrl: String = "",
)

data class HarnessIntegrationProviderUi(
    val id: String,
    val label: String,
    val connected: Boolean = false,
    val hasClientRegistration: Boolean = false,
    val supportsOAuth: Boolean = false,
    val supportsStaticToken: Boolean = false,
    val statusText: String = "",
)

data class HarnessObsidianVaultUi(
    val name: String,
    val path: String,
    val restUrl: String = "",
    val enabled: Boolean = true,
)

data class HarnessErpConnectionUi(
    val name: String,
    val type: String,
    val baseUrl: String = "",
)

data class HarnessChannelProviderUi(
    val id: String,
    val label: String,
    val supportsWebhook: Boolean = false,
    val supportsPairing: Boolean = false,
)

data class HarnessChannelConnectionUi(
    val name: String,
    val provider: String,
    val enabled: Boolean = true,
    val status: String = "",
    val defaultTarget: String = "",
    val webhookUrl: String = "",
)

data class HarnessSubsystemDiskUi(
    val name: String,
    val bytes: Long,
    val formatted: String,
)

data class HarnessGcTargetUi(
    val id: String,
    val description: String,
    val reversible: Boolean,
    val defaultSelected: Boolean,
    val scannedFormatted: String,
    val reclaimableFormatted: String,
    val items: Int,
)

data class HarnessDiskEntryUi(
    val name: String,
    val relativePath: String,
    val directory: Boolean,
    val bytes: Long,
    val formatted: String,
)

data class HarnessStorageOverviewUi(
    val kompileHome: String = "",
    val totalBytes: Long = 0L,
    val totalFormatted: String = "0 B",
    val subsystems: List<HarnessSubsystemDiskUi> = emptyList(),
    val gcTargets: List<HarnessGcTargetUi> = emptyList(),
    val archivedSessions: List<Pair<String, String>> = emptyList(),
)

object HarnessParityJsonParser {

    fun parseSlashCommands(rawJson: String): List<HarnessSlashCommandUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return emptyList()
        return HarnessJsonParser.list(root, "commands").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            val name = HarnessJsonParser.str(m, "name")
            if (name.isBlank()) return@mapNotNull null
            HarnessSlashCommandUi(
                name = name,
                command = HarnessJsonParser.str(m, "command", "/$name"),
                support = HarnessJsonParser.str(m, "support", "SUPPORTED"),
                description = HarnessJsonParser.str(m, "description"),
            )
        }
    }

    fun parseContextBudget(rawJson: String): HarnessContextBudgetUi {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return HarnessContextBudgetUi()
        val ctxWin = HarnessJsonParser.longVal(root, "contextWindowTokens", 128_000L).toInt()
        return HarnessContextBudgetUi(
            sessionId = HarnessJsonParser.str(root, "sessionId"),
            estimatedTokens = HarnessJsonParser.longVal(root, "estimatedTokens"),
            contextWindowTokens = ctxWin,
            modelMaxContextWindow = HarnessJsonParser.longVal(root, "modelMaxContextWindow", ctxWin.toLong()).toInt(),
            maxOutputTokens = HarnessJsonParser.longVal(root, "maxOutputTokens", 8_192L).toInt(),
            inputBudgetTokens = HarnessJsonParser.longVal(root, "inputBudgetTokens").toInt(),
            percentUsed = (root["percentUsed"] as? Number)?.toDouble() ?: 0.0,
            autoCompactEnabled = HarnessJsonParser.bool(root, "autoCompactEnabled", true),
            autoCompactThreshold = (root["autoCompactThreshold"] as? Number)?.toDouble() ?: 0.80,
            messageCount = HarnessJsonParser.longVal(root, "messageCount").toInt(),
        )
    }

    fun parseSessionState(rawJson: String): HarnessSessionStateUi {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return HarnessSessionStateUi()
        return HarnessSessionStateUi(
            sessionId = HarnessJsonParser.str(root, "sessionId"),
            planMode = HarnessJsonParser.bool(root, "planMode"),
            thinking = HarnessJsonParser.str(root, "thinking"),
            role = HarnessJsonParser.str(root, "role"),
            provider = HarnessJsonParser.str(root, "provider"),
            model = HarnessJsonParser.str(root, "model"),
        )
    }

    fun parseFailover(rawJson: String): HarnessFailoverLadderUi {
        val root = HarnessJsonParser.parseObject(rawJson)
        val f = HarnessJsonParser.obj(root, "failover") ?: return HarnessFailoverLadderUi()
        val rungs = HarnessJsonParser.list(f, "rungs").mapNotNull { entry ->
            val r = entry as? Map<*, *> ?: return@mapNotNull null
            val model = HarnessJsonParser.str(r, "model")
            if (model.isBlank()) return@mapNotNull null
            HarnessFailoverRungUi(
                provider = HarnessJsonParser.str(r, "provider"),
                model = model,
                credentialName = HarnessJsonParser.str(r, "credentialName"),
                label = HarnessJsonParser.str(r, "label"),
            )
        }
        return HarnessFailoverLadderUi(
            enabled = HarnessJsonParser.bool(f, "enabled"),
            rungs = rungs,
        )
    }

    fun parseSubagentPolicy(rawJson: String): HarnessSubagentPolicyUi {
        val root = HarnessJsonParser.parseObject(rawJson)
        val s = HarnessJsonParser.obj(root, "subagents") ?: return HarnessSubagentPolicyUi()
        val h = HarnessJsonParser.obj(s, "harness") ?: emptyMap<String, Any?>()
        return HarnessSubagentPolicyUi(
            maxConcurrent = HarnessJsonParser.longVal(s, "maxConcurrent", 4L).toInt(),
            bannedModels = HarnessJsonParser.stringList(s["bannedModels"]),
            defaultTokenBudget = HarnessJsonParser.longVal(h, "defaultTokenBudget"),
            defaultWallClockMinutes = HarnessJsonParser.longVal(h, "defaultWallClockMinutes").toInt(),
            workerAutoResume = HarnessJsonParser.bool(h, "workerAutoResume"),
        )
    }

    fun parsePermissions(rawJson: String): List<HarnessPermissionRowUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        val data = HarnessJsonParser.obj(root, "data") ?: return emptyList()
        return HarnessJsonParser.list(data, "rows").mapNotNull { entry ->
            val r = entry as? Map<*, *> ?: return@mapNotNull null
            val key = HarnessJsonParser.str(r, "key")
            if (key.isBlank()) return@mapNotNull null
            HarnessPermissionRowUi(
                key = key,
                defaultLevel = HarnessJsonParser.str(r, "defaultLevel", "ask"),
                effectiveLevel = HarnessJsonParser.str(r, "effectiveLevel", "ask"),
                overrideLevel = HarnessJsonParser.str(r, "overrideLevel"),
                roleLevel = HarnessJsonParser.str(r, "roleLevel"),
            )
        }
    }

    fun parseEnforcers(rawJson: String): HarnessEnforcersUi {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return HarnessEnforcersUi()
        val proc = HarnessJsonParser.obj(root, "process") ?: emptyMap<String, Any?>()
        val build = HarnessJsonParser.obj(root, "build") ?: emptyMap<String, Any?>()
        val judge = HarnessJsonParser.obj(root, "judge") ?: emptyMap<String, Any?>()
        return HarnessEnforcersUi(
            process = HarnessEnforcerPolicyUi(
                enabled = HarnessJsonParser.bool(proc, "enabled", true),
                bannedPatterns = HarnessJsonParser.stringList(proc["bannedPatterns"]),
            ),
            build = HarnessEnforcerPolicyUi(
                enabled = HarnessJsonParser.bool(build, "enabled", true),
                bannedPatterns = HarnessJsonParser.stringList(build["bannedPatterns"]),
            ),
            judgeEnabled = HarnessJsonParser.bool(judge, "enabled"),
            judgeMode = HarnessJsonParser.str(judge, "mode", "auto"),
        )
    }

    fun parseAutoCompact(rawJson: String): HarnessAutoCompactUi {
        val root = HarnessJsonParser.parseObject(rawJson)
        val ac = HarnessJsonParser.obj(root, "autoCompact") ?: return HarnessAutoCompactUi()
        return HarnessAutoCompactUi(
            enabled = HarnessJsonParser.bool(ac, "enabled", true),
            threshold = (ac["threshold"] as? Number)?.toDouble() ?: 0.80,
            reserveTokens = HarnessJsonParser.longVal(ac, "reserveTokens").toInt(),
            contextWindowTokens = HarnessJsonParser.longVal(ac, "contextWindowTokens").toInt(),
            maxOutputTokens = HarnessJsonParser.longVal(ac, "maxOutputTokens").toInt(),
            effectiveContextWindow = HarnessJsonParser.longVal(ac, "effectiveContextWindow").toInt(),
            effectiveMaxOutputTokens = HarnessJsonParser.longVal(ac, "effectiveMaxOutputTokens").toInt(),
            modelMaxContextWindow = HarnessJsonParser.longVal(ac, "modelMaxContextWindow").toInt(),
            localMode = HarnessJsonParser.str(ac, "localMode", "tiered"),
        )
    }

    fun parseLoops(rawJson: String): List<HarnessLoopUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return emptyList()
        return HarnessJsonParser.list(root, "loops").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessLoopUi(
                id = HarnessJsonParser.str(m, "id"),
                schedule = HarnessJsonParser.str(m, "schedule"),
                prompt = HarnessJsonParser.str(m, "prompt"),
                status = HarnessJsonParser.str(m, "status", "ACTIVE"),
                isCron = HarnessJsonParser.bool(m, "isCron"),
                fireCount = HarnessJsonParser.longVal(m, "fireCount").toInt(),
            )
        }
    }

    fun parseQueue(rawJson: String): List<HarnessQueueItemUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return emptyList()
        return HarnessJsonParser.list(root, "items").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessQueueItemUi(
                id = HarnessJsonParser.str(m, "id"),
                content = HarnessJsonParser.str(m, "content"),
                status = HarnessJsonParser.str(m, "status", "PENDING"),
            )
        }
    }

    fun parseTodos(rawJson: String): List<HarnessTodoItemUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return emptyList()
        return HarnessJsonParser.list(root, "items").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessTodoItemUi(
                id = HarnessJsonParser.str(m, "id"),
                subject = HarnessJsonParser.str(m, "subject"),
                status = HarnessJsonParser.str(m, "status", "pending"),
                priority = HarnessJsonParser.str(m, "priority", "medium"),
            )
        }
    }

    fun parseLogs(rawJson: String): List<HarnessLogEntryUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return emptyList()
        return HarnessJsonParser.list(root, "logs").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            val id = HarnessJsonParser.str(m, "logId")
            if (id.isBlank()) return@mapNotNull null
            HarnessLogEntryUi(
                logId = id,
                name = HarnessJsonParser.str(m, "name", id),
                scope = HarnessJsonParser.str(m, "scope", "runtime"),
                sizeBytes = HarnessJsonParser.longVal(m, "sizeBytes"),
                peer = HarnessJsonParser.str(m, "peer"),
            )
        }
    }

    fun parseSessionMetrics(rawJson: String): HarnessSessionMetricsUi {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return HarnessSessionMetricsUi()
        return HarnessSessionMetricsUi(
            turns = HarnessJsonParser.longVal(root, "turns").toInt(),
            inputTokens = HarnessJsonParser.longVal(root, "inputTokens"),
            outputTokens = HarnessJsonParser.longVal(root, "outputTokens"),
            cacheReadTokens = HarnessJsonParser.longVal(root, "cacheReadTokens"),
            totalTokens = HarnessJsonParser.longVal(root, "totalTokens"),
            estimatedCostUsd = (root["estimatedCostUsd"] as? Number)?.toDouble() ?: 0.0,
        )
    }

    fun parseRemoteProcesses(rawJson: String): List<HarnessRemoteProcessUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return emptyList()
        return HarnessJsonParser.list(root, "processes").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessRemoteProcessUi(
                processId = HarnessJsonParser.str(m, "processId"),
                sessionId = HarnessJsonParser.str(m, "sessionId"),
                kind = HarnessJsonParser.str(m, "kind", "command"),
                state = HarnessJsonParser.str(m, "state", "unknown"),
                pid = HarnessJsonParser.longVal(m, "pid"),
                command = HarnessJsonParser.str(m, "command"),
                description = HarnessJsonParser.str(m, "description"),
            )
        }
    }

    fun parseRemoteTerminals(rawJson: String): List<HarnessRemoteTerminalSessionUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return emptyList()
        return HarnessJsonParser.list(root, "sessions").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessRemoteTerminalSessionUi(
                id = HarnessJsonParser.str(m, "id"),
                command = HarnessJsonParser.str(m, "command"),
                workingDirectory = HarnessJsonParser.str(m, "workingDirectory"),
                running = HarnessJsonParser.bool(m, "running"),
                exitCode = (m["exitCode"] as? Number)?.toInt(),
                lineCount = HarnessJsonParser.longVal(m, "lineCount").toInt(),
            )
        }
    }

    fun parseCompanions(rawJson: String): HarnessCompanionStatusUi {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return HarnessCompanionStatusUi()
        return HarnessCompanionStatusUi(
            hostname = HarnessJsonParser.str(root, "hostname"),
            contextualIntelligenceInstalled = HarnessJsonParser.bool(root, "contextualIntelligenceInstalled"),
            contextualIntelligenceRunning = HarnessJsonParser.bool(root, "contextualIntelligenceRunning"),
            contextualIntelligenceUrl = HarnessJsonParser.str(root, "contextualIntelligenceUrl"),
            crawlManagerInstalled = HarnessJsonParser.bool(root, "crawlManagerInstalled"),
            crawlManagerRunning = HarnessJsonParser.bool(root, "crawlManagerRunning"),
            crawlUrl = HarnessJsonParser.str(root, "crawlUrl"),
            codingToolsInstalled = HarnessJsonParser.bool(root, "codingToolsInstalled"),
            codingToolsRunning = HarnessJsonParser.bool(root, "codingToolsRunning"),
            codingToolsUrl = HarnessJsonParser.str(root, "codingToolsUrl"),
        )
    }

    fun parseIntegrations(rawJson: String): Triple<List<HarnessIntegrationProviderUi>, List<HarnessObsidianVaultUi>, List<HarnessErpConnectionUi>> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return Triple(emptyList(), emptyList(), emptyList())
        val providers = HarnessJsonParser.list(root, "integrations").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            val id = HarnessJsonParser.str(m, "id")
            if (id.isBlank()) return@mapNotNull null
            HarnessIntegrationProviderUi(
                id = id,
                label = HarnessJsonParser.str(m, "label", id),
                connected = HarnessJsonParser.bool(m, "connected"),
                hasClientRegistration = HarnessJsonParser.bool(m, "hasClientRegistration") || HarnessJsonParser.bool(m, "clientConfigured"),
                supportsOAuth = HarnessJsonParser.bool(m, "supportsOAuth") || HarnessJsonParser.bool(m, "interactiveLogin"),
                supportsStaticToken = HarnessJsonParser.bool(m, "supportsStaticToken") || HarnessJsonParser.bool(m, "supportsApiKey"),
                statusText = HarnessJsonParser.str(m, "statusText"),
            )
        }
        val vaults = HarnessJsonParser.list(root, "obsidianVaults").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessObsidianVaultUi(
                name = HarnessJsonParser.str(m, "name"),
                path = HarnessJsonParser.str(m, "path"),
                restUrl = HarnessJsonParser.str(m, "restUrl"),
                enabled = HarnessJsonParser.bool(m, "enabled", true),
            )
        }
        val erps = HarnessJsonParser.list(root, "erpConnections").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessErpConnectionUi(
                name = HarnessJsonParser.str(m, "name"),
                type = HarnessJsonParser.str(m, "type", "erp"),
                baseUrl = HarnessJsonParser.str(m, "baseUrl"),
            )
        }
        return Triple(providers, vaults, erps)
    }

    fun parseChannelProviders(rawJson: String): List<HarnessChannelProviderUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return emptyList()
        return HarnessJsonParser.list(root, "providers").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            val id = HarnessJsonParser.str(m, "id")
            if (id.isBlank()) return@mapNotNull null
            HarnessChannelProviderUi(
                id = id,
                label = HarnessJsonParser.str(m, "label", id),
                supportsWebhook = HarnessJsonParser.bool(m, "supportsWebhook"),
                supportsPairing = HarnessJsonParser.bool(m, "supportsPairing"),
            )
        }
    }

    fun parseChannelConnections(rawJson: String): List<HarnessChannelConnectionUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return emptyList()
        return HarnessJsonParser.list(root, "connections").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessChannelConnectionUi(
                name = HarnessJsonParser.str(m, "name"),
                provider = HarnessJsonParser.str(m, "provider"),
                enabled = HarnessJsonParser.bool(m, "enabled", true),
                status = HarnessJsonParser.str(m, "status", "CONFIGURED"),
                defaultTarget = HarnessJsonParser.str(m, "defaultTarget"),
                webhookUrl = HarnessJsonParser.str(m, "webhookUrl"),
            )
        }
    }

    fun parseStorageOverview(rawJson: String): HarnessStorageOverviewUi {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return HarnessStorageOverviewUi()
        val subs = HarnessJsonParser.list(root, "subsystems").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessSubsystemDiskUi(
                name = HarnessJsonParser.str(m, "name"),
                bytes = HarnessJsonParser.longVal(m, "bytes"),
                formatted = HarnessJsonParser.str(m, "formatted", "0 B"),
            )
        }
        val targets = HarnessJsonParser.list(root, "gcTargets").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessGcTargetUi(
                id = HarnessJsonParser.str(m, "id"),
                description = HarnessJsonParser.str(m, "description"),
                reversible = HarnessJsonParser.bool(m, "reversible", true),
                defaultSelected = HarnessJsonParser.bool(m, "defaultSelected"),
                scannedFormatted = HarnessJsonParser.str(m, "scannedFormatted", "0 B"),
                reclaimableFormatted = HarnessJsonParser.str(m, "reclaimableFormatted", "0 B"),
                items = HarnessJsonParser.longVal(m, "items").toInt(),
            )
        }
        val archived = HarnessJsonParser.list(root, "archivedSessions").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessJsonParser.str(m, "name") to HarnessJsonParser.str(m, "formatted", "0 B")
        }
        return HarnessStorageOverviewUi(
            kompileHome = HarnessJsonParser.str(root, "kompileHome"),
            totalBytes = HarnessJsonParser.longVal(root, "totalBytes"),
            totalFormatted = HarnessJsonParser.str(root, "totalFormatted", "0 B"),
            subsystems = subs,
            gcTargets = targets,
            archivedSessions = archived,
        )
    }

    fun parseDiskEntries(rawJson: String): List<HarnessDiskEntryUi> {
        val root = HarnessJsonParser.parseObject(rawJson)
        if (!HarnessJsonParser.bool(root, "ok")) return emptyList()
        return HarnessJsonParser.list(root, "entries").mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            HarnessDiskEntryUi(
                name = HarnessJsonParser.str(m, "name"),
                relativePath = HarnessJsonParser.str(m, "relativePath"),
                directory = HarnessJsonParser.bool(m, "directory"),
                bytes = HarnessJsonParser.longVal(m, "bytes"),
                formatted = HarnessJsonParser.str(m, "formatted", "0 B"),
            )
        }
    }
}
