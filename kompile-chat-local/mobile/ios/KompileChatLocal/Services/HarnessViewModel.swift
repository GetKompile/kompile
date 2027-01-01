import Foundation
import Combine

/// Unified SwiftUI ViewModel exposing full Kompile Web Harness parity on iOS over `MobileHarnessGateway`.
@MainActor
final class HarnessViewModel: ObservableObject {
    private let gateway: MobileHarnessGateway
    private let audioPlayer: MobileAudioStreamPlayer
    private var activeTurnTask: Task<Void, Never>?
    private var activeTurnId: String?
    private var activeAudioTask: Task<Void, Never>?
    private var kourierPollTask: Task<Void, Never>?

    // MARK: - Core Status & Navigation
    @Published var selectedTab: Int = 0
    @Published var showPeersSheet: Bool = false
    @Published var isHarnessAvailable: Bool = false
    @Published var statusBanner: String?
    @Published var errorBanner: String?
    @Published var speakingMessageId: String? = nil
    @Published var webModelRunnerStatus: HarnessWebModelRunnerStatus? = nil

    // MARK: - Providers, Models, Capabilities
    @Published var providers: [HarnessProvider] = []
    @Published var activeConfig: HarnessActiveConfig = HarnessActiveConfig()
    @Published var discoveredModels: [HarnessModel] = []
    @Published var modelsMessage: String? = nil
    @Published var modelsErrors: [String] = []
    @Published var modelsLoading: Bool = false
    @Published var oauthSession: HarnessOAuthSession?
    @Published var capabilities: HarnessCapabilities = HarnessCapabilities(
        version: "mobile-aot",
        commands: [],
        features: []
    )

    // MARK: - Chat & Sessions
    @Published var sessions: [HarnessSessionSummary] = []
    @Published var activeSessionId: String = "default"
    @Published var harnessMessages: [HarnessChatTurnMessage] = []
    @Published var pendingAttachments: [HarnessChatAttachment] = []
    @Published var isStreamingTurn: Bool = false
    @Published var turnStartedAt: Date? = nil
    @Published var activeTurnPhase: String = "Connecting…"
    @Published var contextBudget: HarnessContextBudget = HarnessContextBudget(
        sessionId: "default",
        usedTokens: 0,
        maxTokens: 128_000,
        percentUsed: 0,
        autoCompactEnabled: true,
        messageCount: 0
    )

    // MARK: - Session Config & Safety
    @Published var subagentSettings: HarnessSubagentSettings = HarnessSubagentSettings()
    @Published var failoverLadders: HarnessModelFailoverState = HarnessModelFailoverState()
    @Published var permissionsState: HarnessPermissionsState = HarnessPermissionsState()
    @Published var hooks: [HarnessHookRule] = []
    @Published var enforcerState: HarnessEnforcerState = HarnessEnforcerState()
    @Published var sessionSettings: HarnessSessionSettings = HarnessSessionSettings()
    @Published var reminders: [HarnessReminder] = []
    @Published var scheduledLoops: [HarnessScheduledLoop] = []
    @Published var queuedMessages: [HarnessQueuedMessage] = []
    @Published var skills: [HarnessSkill] = []
    @Published var roles: [HarnessRole] = []

    // MARK: - Sources & Peers
    @Published var sources: [HarnessSource] = []
    @Published var discoveredSources: [HarnessSource] = []
    @Published var blobBackends: [HarnessBlobBackend] = []
    @Published var sourceBrowseEntries: [String] = []

    @Published var peers: [HarnessPeer] = []
    @Published var discoveredPeers: [HarnessPeer] = []
    @Published var peerStatusSummary: String = "Idle"
    @Published var selectedPeerName: String = ""
    @Published var peerArtifacts: [HarnessPeerArtifact] = []
    @Published var peerLogsText: String = ""
    @Published var peerAgents: [HarnessPeerAgent] = []
    @Published var peerInbox: [HarnessPeerInboxItem] = []
    @Published var peerModels: [HarnessModel] = []
    @Published var peerModelsErrors: [String] = []
    @Published var peerModelsMessage: String? = nil
    @Published var peerModelsScopeAll: Bool = true
    @Published var peerModelsLoading: Bool = false
    @Published var peerChats: [HarnessPeerChatSummary] = []
    @Published var peerChatsTotal: Int = 0
    @Published var peerChatsLimit: Int = 100
    @Published var peerChatsQuery: String = ""
    @Published var peerChatsErrors: [String] = []
    @Published var peerChatsScopeAll: Bool = true
    @Published var peerChatsLoading: Bool = false
    @Published var activePeerChat: HarnessPeerChatTranscript? = nil
    @Published var showPeerChatFromDeepLink: Bool = false
    @Published var showOpenByIdPrompt: Bool = false
    @Published var peerChatLoading: Bool = false
    @Published var peerChatError: String? = nil
    @Published var peerChatResuming: Bool = false
    @Published var peerChatReplying: Bool = false
    @Published var peerChatLiveTailing: Bool = true

    private var peerChatTailTask: Task<Void, Never>? = nil
    private var peerChatFastTailUntil: Date = .distantPast

    @Published var remoteComputerPeer: String? = nil
    @Published var remoteComputer: HarnessPeerComputerResponse? = nil
    @Published var remoteComputerLoading: Bool = false
    @Published var remoteComputerError: String? = nil

    // MARK: - Embedded Kourier
    @Published var kourierSnapshot: HarnessKourierSnapshot = HarnessKourierSnapshot()
    @Published var kourierModels: [HarnessKourierModel] = []
    @Published var kourierLoading: Bool = false
    @Published var kourierError: String? = nil

    // MARK: - Tasks, Logs, Peer-Delegated Desktop Host Control
    @Published var todos: [HarnessTodoItem] = []
    @Published var progressReports: [HarnessProgressReport] = []
    @Published var timeline: [HarnessTimelineItem] = []
    @Published var durableSubagents: [HarnessSubagentRun] = []
    @Published var logSources: [HarnessLogSource] = []
    @Published var selectedLogContent: String = ""

    @Published var hostProcesses: [HarnessHostProcess] = []
    @Published var hostEnforcers: [HarnessHostEnforcer] = []
    @Published var hostTerminals: [HarnessHostTerminal] = []
    @Published var hostCompanions: [HarnessHostCompanion] = []
    @Published var hostControlError: String?

    // MARK: - Insights, Integrations, Channels, Storage
    @Published var insights: HarnessInsightsState = HarnessInsightsState(
        summaryText: "No insights loaded yet.",
        toolCallsTotal: 0,
        milestonesCompleted: 0,
        estimatedCostUsd: 0,
        vendorUsageText: "",
        topics: ["overview", "tools", "milestones", "disk", "cost"]
    )
    @Published var sessionInsights: HarnessSessionInsights = HarnessSessionInsights(
        sessionId: "default",
        inputTokens: 0,
        outputTokens: 0,
        totalTokens: 0,
        estimatedCostUsd: 0,
        turns: 0,
        model: ""
    )
    @Published var dashboardReport: String = ""

    @Published var integrations: [HarnessIntegrationItem] = []
    @Published var channels: [HarnessChannelConnection] = []
    @Published var channelMessages: [HarnessChannelMessage] = []

    @Published var storageState: HarnessStorageState = HarnessStorageState(
        totalBytes: 0,
        subsystems: [],
        gcRetentionDays: 14,
        logRetentionDays: 7
    )
    @Published var storageBrowseItems: [HarnessStorageBrowseItem] = []
    @Published var lastGcSummary: HarnessStorageGcSummary?

    init(gateway: MobileHarnessGateway = KompileHarnessGateway()) {
        self.gateway = gateway
        self.audioPlayer = MobileAudioStreamPlayer(gateway: gateway)
        self.isHarnessAvailable = gateway.isAvailable
    }

    private var harnessBootstrapped = false
    private var pendingChatLaunch: ChatDeepLinkTarget? = nil

    func initialise() {
        gateway.initialise()
        isHarnessAvailable = gateway.isAvailable
        Task {
            await refreshBootstrap()
            startKourierPolling()
        }
    }

    func refreshBootstrap() async {
        async let caps = gateway.fetchCapabilities()
        async let cfg = gateway.fetchActiveConfig()
        async let provs = gateway.fetchProviders()
        async let sess = gateway.listSessions()
        async let p = gateway.fetchPeers()
        capabilities = await caps
        activeConfig = await cfg
        providers = await provs
        sessions = await sess
        peers = await p
        if selectedPeerName.isEmpty, let first = peers.first {
            selectedPeerName = first.name
        }
        if let first = sessions.first, activeSessionId == "default" {
            activeSessionId = first.id
        }
        contextBudget = await gateway.fetchContextBudget(sessionId: activeSessionId)
        if !peers.isEmpty && peerChats.isEmpty && !peerChatsLoading {
            await refreshPeerChats(peerName: "all")
        }
        harnessBootstrapped = true
        if let queued = pendingChatLaunch {
            pendingChatLaunch = nil
            await executeChatLaunch(queued)
        }
    }

    // MARK: - Chat-ID Deep Linking & Launching

    func handleIncomingURL(_ url: URL) {
        _ = handleIncomingDeepLink(url.absoluteString)
    }

    @discardableResult
    func handleIncomingDeepLink(_ rawUrlOrId: String) -> Bool {
        guard let target = ChatDeepLink.parse(rawUrlOrId) else {
            return false
        }
        if target.route == "kourier" && target.chatId.isEmpty {
            selectedTab = 3
            Task { await refreshKourier() }
            return true
        }
        if !harnessBootstrapped {
            pendingChatLaunch = target
            return true
        }
        Task { await executeChatLaunch(target) }
        return true
    }

    func openChatById(
        chatId: String,
        peer: String = "",
        source: String = "kompile",
        resumePeer: Bool = false
    ) async {
        let cleanId = chatId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard ChatDeepLink.isValidChatId(cleanId) else {
            errorBanner = "Invalid chat ID: \(chatId)"
            return
        }
        let target = ChatDeepLinkTarget(
            chatId: cleanId,
            peer: peer.trimmingCharacters(in: .whitespacesAndNewlines),
            source: source.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "kompile" : source.trimmingCharacters(in: .whitespacesAndNewlines),
            mode: resumePeer ? "resume" : ""
        )
        if !harnessBootstrapped {
            pendingChatLaunch = target
            return
        }
        await executeChatLaunch(target)
    }

    private func executeChatLaunch(_ target: ChatDeepLinkTarget) async {
        let cleanId = target.chatId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanId.isEmpty else { return }
        let cleanPeer = target.peer.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanSource = target.source.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? "kompile"
            : target.source.trimmingCharacters(in: .whitespacesAndNewlines)

        errorBanner = nil

        // 1. Explicit remote peer chat
        if !cleanPeer.isEmpty && cleanPeer.lowercased() != "local" {
            if target.mode == "resume" {
                await resumePeerChat(peer: cleanPeer, sessionId: cleanId, source: cleanSource)
                selectedTab = 0
            } else {
                showPeerChatFromDeepLink = true
                await openPeerChatByIds(peer: cleanPeer, sessionId: cleanId, source: cleanSource)
            }
            return
        }

        // 2. Local session lookup first, then automatic search across paired peers
        let latestSessions = await gateway.listSessions()
        sessions = latestSessions
        let localListed = latestSessions.contains { $0.id == cleanId }
        let localMessages = await gateway.readSessionMessages(sessionId: cleanId)
        if localListed || !localMessages.isEmpty {
            activePeerChat = nil
            showPeerChatFromDeepLink = false
            activeSessionId = cleanId
            harnessMessages = localMessages
            contextBudget = await gateway.fetchContextBudget(sessionId: cleanId)
            selectedTab = 0
            let title = latestSessions.first(where: { $0.id == cleanId })?.title
            let displayName = (title?.isEmpty == false) ? title! : cleanId
            statusBanner = "Opened chat \(displayName)"
            return
        }

        // 3. Search cached and live paired peer chats for this chat ID
        if let cachedMatch = peerChats.first(where: { $0.sessionId == cleanId }) {
            showPeerChatFromDeepLink = true
            await openPeerChatByIds(peer: cachedMatch.peer, sessionId: cachedMatch.sessionId, source: cachedMatch.source)
            return
        }

        if !peers.isEmpty {
            if case .success(let res) = await gateway.fetchPeerChats(peerName: "all", query: cleanId, source: "", limit: 25),
               let peerMatch = res.chats.first(where: { $0.sessionId == cleanId }) {
                showPeerChatFromDeepLink = true
                await openPeerChatByIds(peer: peerMatch.peer, sessionId: peerMatch.sessionId, source: peerMatch.source)
                return
            }
        }

        errorBanner = "Chat \"\(cleanId)\" was not found on this device or paired peers."
    }

    func ensurePeersAndChatsLoaded(forcePeerRefresh: Bool = false) async {
        sessions = await gateway.listSessions()
        if forcePeerRefresh || peers.isEmpty {
            peers = await gateway.fetchPeers()
            if selectedPeerName.isEmpty, let first = peers.first {
                selectedPeerName = first.name
            }
        }
        if !peers.isEmpty && !peerChatsLoading && (peerChats.isEmpty || forcePeerRefresh) {
            await refreshPeerChats(peerName: "all")
        }
    }

    // MARK: - Providers & Auth

    func refreshProvidersAndConfig() async {
        providers = await gateway.fetchProviders()
        activeConfig = await gateway.fetchActiveConfig()
    }

    func setActiveRoute(provider: String, model: String, credentialName: String = "") async {
        let result = await gateway.setActiveRoute(provider: provider, model: model, credentialName: credentialName)
        handleVoidResult(result, successMessage: "Switched route to \(provider)\(model.isEmpty ? "" : " / \(model)").")
        activeConfig = await gateway.fetchActiveConfig()
    }

    func saveProviderCredential(provider: String, account: String, secret: String) async {
        let result = await gateway.saveProviderCredential(provider: provider, account: account, secret: secret)
        handleVoidResult(result, successMessage: "Saved credential for \(provider).")
        providers = await gateway.fetchProviders()
    }

    func deleteProviderAccount(provider: String, account: String) async {
        let result = await gateway.deleteProviderAccount(provider: provider, account: account)
        handleVoidResult(result, successMessage: "Removed account \(account).")
        providers = await gateway.fetchProviders()
    }

    func discoverModels(provider: String, peerName: String = "") async {
        modelsLoading = true
        modelsMessage = nil
        modelsErrors = []
        let discovery = await gateway.discoverModelsDetailed(provider: provider, peerName: peerName)
        discoveredModels = discovery.models
        modelsMessage = discovery.message.isEmpty ? nil : discovery.message
        modelsErrors = discovery.peerErrors
        if provider.lowercased() == "kompile-peer" && peerName.isEmpty {
            peerModels = discovery.models
            peerModelsErrors = discovery.peerErrors
            peerModelsMessage = discovery.message.isEmpty ? nil : discovery.message
        }
        modelsLoading = false
    }

    func startOAuth(provider: String) async {
        switch await gateway.startOAuth(provider: provider) {
        case .success(let session):
            oauthSession = session
            errorBanner = nil
        case .failure(let err):
            errorBanner = err.localizedDescription
        }
    }

    func pollOAuth() async {
        guard let session = oauthSession else { return }
        switch await gateway.pollOAuth(sessionId: session.sessionId) {
        case .success(let updated):
            oauthSession = updated
            if updated.status == "completed" || updated.status == "authorized" {
                statusBanner = "OAuth connected for \(updated.provider)."
                oauthSession = nil
                await refreshProvidersAndConfig()
            }
        case .failure(let err):
            errorBanner = err.localizedDescription
        }
    }

    func cancelOAuth() async {
        if let session = oauthSession {
            await gateway.cancelOAuth(sessionId: session.sessionId)
        }
        oauthSession = nil
    }

    func saveOAuthClient(provider: String, clientId: String, clientSecret: String, redirectUri: String) async {
        let result = await gateway.saveOAuthClient(
            provider: provider,
            clientId: clientId,
            clientSecret: clientSecret,
            redirectUri: redirectUri
        )
        handleVoidResult(result, successMessage: "Saved OAuth app credentials for \(provider).")
    }

    // MARK: - Slash Commands, Sessions & Chat Turns

    func matchingSlashCommands(for input: String) -> [HarnessSlashCommand] {
        let trimmed = input.trimmingCharacters(in: .whitespaces)
        guard trimmed.hasPrefix("/") else { return [] }
        let needle = trimmed.lowercased()
        return capabilities.commands.filter {
            $0.name.lowercased().hasPrefix(needle) || ("/" + $0.name.lowercased()).hasPrefix(needle)
        }
    }

    func sendHarnessPrompt(
        _ input: String,
        graphToolDispatcher: ((String, String) async -> String)? = nil
    ) async {
        let trimmed = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !isStreamingTurn else { return }

        if trimmed.hasPrefix("/") {
            let cmd = await gateway.executeCommand(input: trimmed, sessionId: activeSessionId)
            if cmd.handled {
                harnessMessages.append(HarnessChatTurnMessage(role: "user", content: trimmed))
                if let err = cmd.error {
                    errorBanner = err
                } else {
                    harnessMessages.append(HarnessChatTurnMessage(role: "assistant", content: cmd.output.isEmpty ? "Command executed." : cmd.output))
                }
                contextBudget = await gateway.fetchContextBudget(sessionId: activeSessionId)
                return
            }
        }

        errorBanner = nil
        harnessMessages.append(HarnessChatTurnMessage(role: "user", content: trimmed))
        let assistantId = UUID()
        harnessMessages.append(HarnessChatTurnMessage(id: assistantId, role: "assistant", content: ""))
        let attachmentsSnapshot = pendingAttachments
        pendingAttachments = []
        isStreamingTurn = true
        turnStartedAt = Date()
        activeTurnPhase = "Sending request…"

        let startResult = await gateway.startChatTurn(
            sessionId: activeSessionId,
            prompt: trimmed,
            planMode: activeConfig.planMode,
            thinking: activeConfig.thinking,
            attachments: attachmentsSnapshot
        )

        guard case .success(let turnId) = startResult else {
            if case .failure(let err) = startResult {
                errorBanner = err.localizedDescription
            }
            isStreamingTurn = false
            turnStartedAt = nil
            return
        }

        activeTurnId = turnId
        activeTurnPhase = "Waiting for model response…"
        activeTurnTask = Task { [weak self] in
            guard let self else { return }
            var done = false
            while !done && !Task.isCancelled {
                let events = await self.gateway.pollChatTurn(turnId: turnId, timeoutMs: 150)
                for ev in events {
                    switch ev.type {
                    case "delta", "text":
                        self.activeTurnPhase = "Streaming response…"
                        self.appendToAssistant(id: assistantId, text: ev.text)
                    case "thinking":
                        self.activeTurnPhase = "Thinking…"
                        self.appendThinkingToAssistant(id: assistantId, text: ev.text)
                    case "usage":
                        self.updateAssistantUsage(id: assistantId, input: ev.inputTokens, output: ev.outputTokens)
                    case "compaction":
                        self.activeTurnPhase = "Compacted context…"
                        let label = ev.text.isEmpty ? "Context compacted" : ev.text
                        if let idx = self.harnessMessages.firstIndex(where: { $0.id == assistantId }) {
                            self.harnessMessages.insert(HarnessChatTurnMessage(role: "compaction", content: label), at: idx)
                        } else {
                            self.harnessMessages.append(HarnessChatTurnMessage(role: "compaction", content: label))
                        }
                        self.statusBanner = label
                        self.contextBudget = await self.gateway.fetchContextBudget(sessionId: self.activeSessionId)
                    case "tool_call":
                        self.activeTurnPhase = ev.toolName.isEmpty ? "Running tool…" : "Running tool: \(ev.toolName)…"
                        if let dispatcher = graphToolDispatcher {
                            let resultJson = await dispatcher(ev.toolName, ev.argsJson)
                            await self.gateway.submitChatToolResult(
                                turnId: turnId,
                                callId: ev.callId,
                                resultJson: resultJson,
                                isError: false
                            )
                            self.activeTurnPhase = "Continuing after \(ev.toolName)…"
                        }
                    case "error":
                        self.errorBanner = ev.error.isEmpty ? "Turn error" : ev.error
                        done = true
                    case "done", "cancelled":
                        done = true
                    default:
                        break
                    }
                }
                if events.isEmpty {
                    try? await Task.sleep(nanoseconds: 50_000_000)
                }
            }
            self.isStreamingTurn = false
            self.turnStartedAt = nil
            self.activeTurnId = nil
            self.contextBudget = await self.gateway.fetchContextBudget(sessionId: self.activeSessionId)
        }
    }

    func cancelActiveTurn() async {
        activeTurnTask?.cancel()
        if let tid = activeTurnId {
            await gateway.cancelChatTurn(turnId: tid)
        }
        activeTurnId = nil
        isStreamingTurn = false
        turnStartedAt = nil
    }

    func refreshSessions() async {
        sessions = await gateway.listSessions()
    }

    func createSession(title: String) async {
        if let created = await gateway.createSession(title: title) {
            sessions.insert(created, at: 0)
            activeSessionId = created.id
            harnessMessages = []
            contextBudget = await gateway.fetchContextBudget(sessionId: created.id)
        }
    }

    func selectSession(_ sessionId: String) async {
        activeSessionId = sessionId
        harnessMessages = await gateway.readSessionMessages(sessionId: sessionId)
        contextBudget = await gateway.fetchContextBudget(sessionId: sessionId)
    }

    func renameSession(sessionId: String, title: String) async {
        let res = await gateway.renameSession(sessionId: sessionId, title: title)
        handleVoidResult(res, successMessage: "Renamed session.")
        sessions = await gateway.listSessions()
    }

    func clearSessionContext(sessionId: String) async {
        let res = await gateway.clearSessionContext(sessionId: sessionId)
        handleVoidResult(res, successMessage: "Cleared session context.")
        harnessMessages = []
        contextBudget = await gateway.fetchContextBudget(sessionId: sessionId)
    }

    func deleteSession(sessionId: String) async {
        let res = await gateway.deleteSession(sessionId: sessionId)
        handleVoidResult(res, successMessage: "Deleted session.")
        sessions = await gateway.listSessions()
    }

    func compactActiveSession() async {
        switch await gateway.compactSession(sessionId: activeSessionId) {
        case .success(let summary):
            statusBanner = summary
            harnessMessages.append(HarnessChatTurnMessage(role: "compaction", content: summary))
            contextBudget = await gateway.fetchContextBudget(sessionId: activeSessionId)
        case .failure(let err):
            errorBanner = err.localizedDescription
        }
    }

    func togglePlanMode() async {
        var next = sessionSettings
        next.planMode = !activeConfig.planMode
        activeConfig.planMode = next.planMode
        sessionSettings = next
        _ = await gateway.saveSessionSettings(sessionId: activeSessionId, settings: next)
    }

    func cycleThinkingLevel() async {
        let levels = ["off", "low", "medium", "high"]
        let idx = levels.firstIndex(of: activeConfig.thinking) ?? 0
        let nextLevel = levels[(idx + 1) % levels.count]
        activeConfig.thinking = nextLevel
        sessionSettings.thinking = nextLevel
        _ = await gateway.saveSessionSettings(sessionId: activeSessionId, settings: sessionSettings)
    }

    // MARK: - Session Config & Safety

    func refreshSessionConfig() async {
        async let sub = gateway.fetchSubagentSettings()
        async let lad = gateway.fetchFailoverLadders()
        async let perm = gateway.fetchPermissions()
        async let hk = gateway.fetchHooks()
        async let enf = gateway.fetchEnforcers()
        async let sst = gateway.fetchSessionSettings(sessionId: activeSessionId)
        async let rem = gateway.fetchReminders()
        async let lp = gateway.fetchScheduledLoops()
        async let qm = gateway.fetchQueuedMessages(sessionId: activeSessionId)
        async let sk = gateway.fetchSkills()
        async let rl = gateway.fetchRoles()
        subagentSettings = await sub
        failoverLadders = await lad
        permissionsState = await perm
        hooks = await hk
        enforcerState = await enf
        sessionSettings = await sst
        reminders = await rem
        scheduledLoops = await lp
        queuedMessages = await qm
        skills = await sk
        roles = await rl
    }

    func saveSubagentSettings(_ value: HarnessSubagentSettings) async {
        subagentSettings = value
        handleVoidResult(await gateway.saveSubagentSettings(value), successMessage: "Saved subagent policy.")
    }

    func saveFailoverLadders(_ value: HarnessModelFailoverState) async {
        failoverLadders = value
        handleVoidResult(await gateway.saveFailoverLadders(value), successMessage: "Saved failover ladders.")
    }

    func savePermissions(_ value: HarnessPermissionsState) async {
        permissionsState = value
        handleVoidResult(await gateway.savePermissions(value), successMessage: "Saved permissions.")
    }

    func addHook(event: String, command: String) async {
        handleVoidResult(await gateway.saveHook(event: event, command: command, enabled: true), successMessage: "Saved hook.")
        hooks = await gateway.fetchHooks()
    }

    func deleteHook(id: String) async {
        handleVoidResult(await gateway.deleteHook(id: id), successMessage: "Deleted hook.")
        hooks = await gateway.fetchHooks()
    }

    func saveEnforcers(_ value: HarnessEnforcerState) async {
        enforcerState = value
        handleVoidResult(await gateway.saveEnforcers(value), successMessage: "Saved enforcers.")
    }

    func saveSessionSettings(_ value: HarnessSessionSettings) async {
        let res = await gateway.saveSessionSettings(sessionId: activeSessionId, settings: value)
        handleVoidResult(res, successMessage: "Saved session settings.")
        if case .success = res {
            activeConfig.planMode = value.planMode
            activeConfig.thinking = value.thinking
            sessionSettings = await gateway.fetchSessionSettings(sessionId: activeSessionId)
            contextBudget = await gateway.fetchContextBudget(sessionId: activeSessionId)
        }
    }

    func addReminder(text: String) async {
        handleVoidResult(await gateway.addReminder(text: text), successMessage: "Added reminder.")
        reminders = await gateway.fetchReminders()
    }

    func deleteReminder(id: String) async {
        handleVoidResult(await gateway.deleteReminder(id: id), successMessage: "Deleted reminder.")
        reminders = await gateway.fetchReminders()
    }

    func createScheduledLoop(name: String, schedule: String, prompt: String) async {
        handleVoidResult(await gateway.createScheduledLoop(name: name, schedule: schedule, prompt: prompt), successMessage: "Created loop.")
        scheduledLoops = await gateway.fetchScheduledLoops()
    }

    func toggleScheduledLoop(id: String, paused: Bool) async {
        handleVoidResult(await gateway.toggleScheduledLoop(id: id, paused: paused), successMessage: paused ? "Paused loop." : "Resumed loop.")
        scheduledLoops = await gateway.fetchScheduledLoops()
    }

    func deleteScheduledLoop(id: String) async {
        handleVoidResult(await gateway.deleteScheduledLoop(id: id), successMessage: "Deleted loop.")
        scheduledLoops = await gateway.fetchScheduledLoops()
    }

    func enqueueMessage(text: String) async {
        handleVoidResult(await gateway.enqueueMessage(sessionId: activeSessionId, text: text), successMessage: "Queued message.")
        queuedMessages = await gateway.fetchQueuedMessages(sessionId: activeSessionId)
    }

    func clearQueuedMessages() async {
        handleVoidResult(await gateway.clearQueuedMessages(sessionId: activeSessionId), successMessage: "Cleared queue.")
        queuedMessages = await gateway.fetchQueuedMessages(sessionId: activeSessionId)
    }

    func saveRole(_ role: HarnessRole) async {
        handleVoidResult(await gateway.saveRole(role), successMessage: "Saved role \(role.name).")
        roles = await gateway.fetchRoles()
    }

    func deleteRole(name: String) async {
        handleVoidResult(await gateway.deleteRole(name: name), successMessage: "Deleted role \(name).")
        roles = await gateway.fetchRoles()
    }

    // MARK: - Sources & Blobs

    func refreshSources() async {
        sources = await gateway.fetchSources()
        blobBackends = await gateway.fetchBlobBackends()
    }

    func addSource(name: String, kind: String, pathOrUrl: String) async {
        handleVoidResult(await gateway.addSource(name: name, kind: kind, pathOrUrl: pathOrUrl), successMessage: "Added source \(name).")
        await refreshSources()
    }

    func removeSource(id: String) async {
        handleVoidResult(await gateway.removeSource(id: id), successMessage: "Removed source.")
        await refreshSources()
    }

    func syncSource(id: String) async {
        handleStringResult(await gateway.syncSource(id: id))
        await refreshSources()
    }

    func discoverSources() async {
        discoveredSources = await gateway.discoverSources()
        statusBanner = "Discovered \(discoveredSources.count) backend(s)."
    }

    func autoAttachSources() async {
        handleStringResult(await gateway.autoAttachSources())
        await refreshSources()
    }

    func testSource(id: String) async {
        handleStringResult(await gateway.testSource(id: id))
    }

    func browseSource(id: String, path: String = "") async {
        sourceBrowseEntries = await gateway.browseSource(id: id, path: path)
    }

    func pushSource(id: String) async {
        handleStringResult(await gateway.pushSource(id: id))
    }

    func testBlobBackend(name: String) async {
        handleStringResult(await gateway.testBlobBackend(name: name))
    }

    // MARK: - Peers & Host Control

    func refreshPeers() async {
        peers = await gateway.fetchPeers()
        peerStatusSummary = await gateway.fetchPeerStatus()
        if selectedPeerName.isEmpty, let first = peers.first {
            selectedPeerName = first.name
        }
    }

    func addPeer(name: String, host: String, port: Int, fingerprint: String = "", token: String = "") async {
        handleVoidResult(
            await gateway.addPeer(name: name, host: host, port: port, fingerprint: fingerprint, token: token),
            successMessage: "Paired peer \(name) — syncing Kourier alerts."
        )
        await refreshPeers()
        await refreshProvidersAndConfig()
        await refreshKourier()
        await refreshKourierModels()
    }

    func removePeer(name: String) async {
        handleVoidResult(await gateway.removePeer(name: name), successMessage: "Removed peer \(name).")
        await refreshPeers()
        await refreshProvidersAndConfig()
    }

    func testPeer(name: String) async {
        handleStringResult(await gateway.testPeer(name: name))
    }

    func discoverPeers() async {
        let found = await gateway.discoverPeers()
        discoveredPeers = found
        statusBanner = "Discovered \(found.count) LAN peer(s)."
    }

    func refreshPeerModels(peerName: String? = nil) async {
        let target: String
        if let peerName, !peerName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            target = peerName.trimmingCharacters(in: .whitespacesAndNewlines)
        } else if peerModelsScopeAll || selectedPeerName.isEmpty {
            target = "all"
        } else {
            target = selectedPeerName
        }
        peerModelsLoading = true
        peerModelsMessage = nil
        errorBanner = nil
        let discovery = await gateway.discoverModelsDetailed(
            provider: "kompile-peer",
            peerName: target.lowercased() == "all" ? "" : target
        )
        peerModels = discovery.models
        peerModelsErrors = discovery.peerErrors
        peerModelsMessage = discovery.message.isEmpty ? nil : discovery.message
        let scopeLabel = target.lowercased() == "all" ? "all peers" : target
        if !discovery.models.isEmpty {
            statusBanner = "Found \(discovery.models.count) model(s) on \(scopeLabel)."
        } else if !discovery.message.isEmpty {
            statusBanner = discovery.message
        }
        peerModelsLoading = false
    }

    func startPeerChat(model: HarnessModel, startNewSession: Bool = true) async {
        let qualifiedId = model.id.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !qualifiedId.isEmpty else { return }
        let res = await gateway.setActiveRoute(provider: "kompile-peer", model: qualifiedId, credentialName: "")
        switch res {
        case .success:
            activeConfig = await gateway.fetchActiveConfig()
            if startNewSession {
                if let created = await gateway.createSession(title: "Peer: \(model.name)") {
                    sessions.insert(created, at: 0)
                    activeSessionId = created.id
                } else {
                    activeSessionId = "mobile-" + String(UUID().uuidString.prefix(8)).lowercased()
                }
                harnessMessages = []
                contextBudget = await gateway.fetchContextBudget(sessionId: activeSessionId)
            }
            statusBanner = "Switched chat to peer model \(qualifiedId)."
            errorBanner = nil
            showPeersSheet = false
            selectedTab = 0
        case .failure(let err):
            errorBanner = err.localizedDescription
        }
    }

    func resumePeerChat(peer: String, sessionId: String, source: String = "kompile", forceNew: Bool = false) async {
        guard !peer.isEmpty, !sessionId.isEmpty else { return }
        peerChatResuming = true
        peerChatError = nil
        switch await gateway.resumePeerChat(peerName: peer, sessionId: sessionId, source: source.isEmpty ? "kompile" : source, forceNew: forceNew) {
        case .success(let resumed):
            activeSessionId = resumed.localSessionId
            harnessMessages = await gateway.readSessionMessages(sessionId: resumed.localSessionId)
            sessions = await gateway.listSessions()
            contextBudget = await gateway.fetchContextBudget(sessionId: resumed.localSessionId)
            activePeerChat = nil
            statusBanner = resumed.reused
                ? "Reopened peer chat '\(resumed.title)' from \(resumed.peer)."
                : "Imported \(resumed.turnsImported) turn(s) from \(resumed.peer) ('\(resumed.title)')."
            errorBanner = nil
            showPeersSheet = false
            selectedTab = 0
        case .failure(let err):
            peerChatError = err.localizedDescription
            errorBanner = err.localizedDescription
        }
        peerChatResuming = false
    }

    func replyToActivePeerChat(prompt: String) async {
        guard let current = activePeerChat else { return }
        let trimmed = prompt.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !peerChatReplying else { return }
        peerChatReplying = true
        peerChatError = nil
        let res = await gateway.sendKourierSessionPrompt(
            peer: current.peer,
            sessionId: current.sessionId,
            prompt: trimmed,
            source: current.source.isEmpty ? "kompile" : current.source
        )
        switch res {
        case .success:
            statusBanner = "Sent follow-up to \(current.peer) (\(current.title.isEmpty ? current.sessionId : current.title))."
            peerChatFastTailUntil = Date().addingTimeInterval(30)
            peerChatLiveTailing = true
            startPeerChatLiveTail()
            try? await Task.sleep(nanoseconds: 400_000_000)
            await pollActivePeerChatTail()
        case .failure(let err):
            peerChatError = err.localizedDescription
        }
        peerChatReplying = false
    }

    func refreshPeerDetails(peerName: String) async {
        selectedPeerName = peerName
        async let art = gateway.fetchPeerArtifacts(peerName: peerName)
        async let logs = gateway.fetchPeerLogs(peerName: peerName, tail: 100)
        async let agents = gateway.fetchPeerAgents(peerName: peerName)
        async let inbox = gateway.fetchPeerInbox(peerName: peerName)
        peerArtifacts = await art
        peerLogsText = await logs
        peerAgents = await agents
        peerInbox = await inbox
    }

    func refreshPeerChats(
        peerName: String? = nil,
        query: String = "",
        source: String = "",
        limit: Int? = nil,
        silent: Bool = false
    ) async {
        if silent && peerChatsLoading { return }
        let target: String
        if let peerName, !peerName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            target = peerName.trimmingCharacters(in: .whitespacesAndNewlines)
        } else if peerChatsScopeAll || selectedPeerName.isEmpty {
            target = "all"
        } else {
            target = selectedPeerName
        }
        let trimmedQuery = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let safeLimit = min(max(limit ?? max(peerChatsLimit, 100), 20), 200)
        peerChatsQuery = trimmedQuery
        peerChatsLimit = safeLimit
        if !silent {
            peerChatsLoading = true
            errorBanner = nil
        }
        switch await gateway.fetchPeerChats(peerName: target, query: trimmedQuery, source: source, limit: safeLimit) {
        case .success(let response):
            if response.chats != peerChats {
                peerChats = response.chats
            }
            peerChatsTotal = max(response.total, response.chats.count)
            if !silent || response.peerErrors.isEmpty {
                peerChatsErrors = response.peerErrors
            }
            if !silent {
                let scopeLabel = target == "all" ? "all peers" : target
                statusBanner = "Loaded \(response.chats.count) chat(s) from \(scopeLabel)."
            }
        case .failure(let err):
            if !silent {
                peerChatsErrors = [err.localizedDescription]
                errorBanner = err.localizedDescription
            }
        }
        if !silent {
            peerChatsLoading = false
        }
    }

    func searchPeerChats(query: String, peerName: String = "all") async {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed == peerChatsQuery && !peerChats.isEmpty { return }
        await refreshPeerChats(
            peerName: peerName,
            query: trimmed,
            limit: trimmed.isEmpty ? max(peerChatsLimit, 100) : 200
        )
    }

    func loadMorePeerChats(step: Int = 50) async {
        let nextLimit = min(peerChatsLimit + step, 200)
        if nextLimit == peerChatsLimit && peerChats.count >= peerChatsTotal { return }
        await refreshPeerChats(peerName: "all", query: peerChatsQuery, limit: nextLimit)
    }

    func openPeerChat(_ chat: HarnessPeerChatSummary, limit: Int = 100) async {
        await openPeerChatByIds(peer: chat.peer, sessionId: chat.sessionId, source: chat.source, limit: limit)
    }

    func openPeerChatByIds(peer: String, sessionId: String, source: String = "kompile", limit: Int = 100) async {
        stopPeerChatLiveTail()
        peerChatLoading = true
        peerChatError = nil
        switch await gateway.readPeerChat(peerName: peer, sessionId: sessionId, source: source.isEmpty ? "kompile" : source, limit: limit, before: nil) {
        case .success(let transcript):
            activePeerChat = transcript
            if peerChatLiveTailing {
                startPeerChatLiveTail()
            }
        case .failure(let err):
            peerChatError = err.localizedDescription
            errorBanner = err.localizedDescription
        }
        peerChatLoading = false
    }

    func setPeerChatLiveTailing(_ enabled: Bool) {
        peerChatLiveTailing = enabled
        if enabled && activePeerChat != nil {
            startPeerChatLiveTail()
        } else {
            stopPeerChatLiveTail()
        }
    }

    private func startPeerChatLiveTail() {
        peerChatTailTask?.cancel()
        guard peerChatLiveTailing else { return }
        peerChatTailTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let self, self.peerChatLiveTailing, let current = self.activePeerChat else { break }
                let isFast = current.externallyActive
                    || (current.turns.last?.streaming == true)
                    || Date() < self.peerChatFastTailUntil
                let intervalNs: UInt64 = isFast ? 750_000_000 : 2_000_000_000
                try? await Task.sleep(nanoseconds: intervalNs)
                if Task.isCancelled || !self.peerChatLiveTailing || self.activePeerChat == nil { break }
                await self.pollActivePeerChatTail()
            }
        }
    }

    private func stopPeerChatLiveTail() {
        peerChatTailTask?.cancel()
        peerChatTailTask = nil
    }

    private func mergePeerTranscriptTail(
        current: HarnessPeerChatTranscript,
        latest: HarnessPeerChatTranscript
    ) -> HarnessPeerChatTranscript? {
        guard current.peer.caseInsensitiveCompare(latest.peer) == .orderedSame,
              current.sessionId == latest.sessionId else {
            return latest
        }
        let mergedStartIndex: Int
        let mergedHasMore: Bool
        let mergedNextBefore: Int?
        let mergedTurns: [HarnessPeerChatTurn]
        if current.startIndex < latest.startIndex {
            let prefixCount = min(latest.startIndex - current.startIndex, current.turns.count)
            mergedStartIndex = current.startIndex
            mergedHasMore = current.hasMore
            mergedNextBefore = current.nextBefore
            mergedTurns = Array(current.turns.prefix(prefixCount)) + latest.turns
        } else {
            mergedStartIndex = latest.startIndex
            mergedHasMore = latest.hasMore
            mergedNextBefore = latest.nextBefore
            mergedTurns = latest.turns
        }

        let merged = HarnessPeerChatTranscript(
            peer: current.peer,
            sessionId: current.sessionId,
            source: current.source,
            sourceDisplayName: current.sourceDisplayName,
            title: latest.title.isEmpty ? current.title : latest.title,
            workingDirectory: latest.workingDirectory.isEmpty ? current.workingDirectory : latest.workingDirectory,
            projectName: latest.projectName.isEmpty ? current.projectName : latest.projectName,
            totalTurns: max(latest.totalTurns, mergedTurns.count),
            startIndex: mergedStartIndex,
            hasMore: mergedHasMore,
            nextBefore: mergedNextBefore,
            externallyActive: latest.externallyActive,
            activeReason: latest.activeReason,
            route: latest.route.isEmpty ? current.route : latest.route,
            model: latest.model.isEmpty ? current.model : latest.model,
            provider: latest.provider.isEmpty ? current.provider : latest.provider,
            thinkingLevel: latest.thinkingLevel.isEmpty ? current.thinkingLevel : latest.thinkingLevel,
            turns: mergedTurns
        )
        return merged == current ? nil : merged
    }

    func pollActivePeerChatTail(limit: Int = 100) async {
        guard let current = activePeerChat, !peerChatLoading else { return }
        if case .success(let latest) = await gateway.readPeerChat(
            peerName: current.peer,
            sessionId: current.sessionId,
            source: current.source,
            limit: limit,
            before: nil
        ) {
            if let stillCurrent = activePeerChat,
               let merged = mergePeerTranscriptTail(current: stillCurrent, latest: latest) {
                activePeerChat = merged
            }
        }
    }

    func refreshActivePeerChat(limit: Int = 100) async {
        guard let current = activePeerChat else { return }
        peerChatLoading = true
        peerChatError = nil
        switch await gateway.readPeerChat(peerName: current.peer, sessionId: current.sessionId, source: current.source, limit: limit, before: nil) {
        case .success(let transcript):
            if let stillCurrent = activePeerChat {
                activePeerChat = mergePeerTranscriptTail(current: stillCurrent, latest: transcript) ?? stillCurrent
            } else {
                activePeerChat = transcript
            }
        case .failure(let err):
            peerChatError = err.localizedDescription
        }
        peerChatLoading = false
    }

    func loadOlderPeerChatTurns(limit: Int = 100) async {
        guard let current = activePeerChat, current.hasMore, let before = current.nextBefore, !peerChatLoading else { return }
        peerChatLoading = true
        peerChatError = nil
        switch await gateway.readPeerChat(peerName: current.peer, sessionId: current.sessionId, source: current.source, limit: limit, before: before) {
        case .success(let older):
            activePeerChat = HarnessPeerChatTranscript(
                peer: current.peer,
                sessionId: current.sessionId,
                source: current.source,
                sourceDisplayName: current.sourceDisplayName,
                title: current.title,
                workingDirectory: current.workingDirectory,
                projectName: current.projectName,
                totalTurns: older.totalTurns,
                startIndex: older.startIndex,
                hasMore: older.hasMore,
                nextBefore: older.nextBefore,
                externallyActive: older.externallyActive,
                activeReason: older.activeReason,
                route: current.route,
                model: current.model,
                provider: current.provider,
                thinkingLevel: current.thinkingLevel,
                turns: older.turns + current.turns
            )
        case .failure(let err):
            peerChatError = err.localizedDescription
        }
        peerChatLoading = false
    }

    func closePeerChat() {
        stopPeerChatLiveTail()
        activePeerChat = nil
        peerChatError = nil
    }

    func openRemoteComputer(peerName: String) async {
        guard !peerName.isEmpty else { return }
        remoteComputerPeer = peerName
        remoteComputer = nil
        remoteComputerError = nil
        await refreshRemoteComputerScreenshot(peerName: peerName)
    }

    func closeRemoteComputer() {
        remoteComputerPeer = nil
        remoteComputer = nil
        remoteComputerError = nil
        remoteComputerLoading = false
    }

    func refreshRemoteComputerScreenshot(peerName: String) async {
        guard !peerName.isEmpty else { return }
        remoteComputerLoading = true
        remoteComputerError = nil
        switch await gateway.peerComputerAction(peerName: peerName, subAction: "screenshot", extra: [:]) {
        case .success(let resp):
            remoteComputer = resp
        case .failure(let err):
            remoteComputerError = err.localizedDescription
        }
        remoteComputerLoading = false
    }

    func sendRemoteComputerAction(peerName: String, subAction: String, extra: [String: Any] = [:]) async {
        guard !peerName.isEmpty else { return }
        remoteComputerLoading = true
        remoteComputerError = nil
        switch await gateway.peerComputerAction(peerName: peerName, subAction: subAction, extra: extra) {
        case .success(let resp):
            remoteComputer = resp
        case .failure(let err):
            remoteComputerError = err.localizedDescription
        }
        remoteComputerLoading = false
    }

    func refreshHostProcessesAndEnforcers() async {
        guard !selectedPeerName.isEmpty else {
            hostControlError = "Select a desktop peer to inspect host processes and enforcers."
            return
        }
        hostControlError = nil
        switch await gateway.fetchHostProcesses(peerName: selectedPeerName) {
        case .success(let list): hostProcesses = list
        case .failure(let err): hostControlError = err.localizedDescription
        }
        switch await gateway.fetchHostEnforcers(peerName: selectedPeerName) {
        case .success(let list): hostEnforcers = list
        case .failure(let err):
            if hostControlError == nil { hostControlError = err.localizedDescription }
        }
    }

    func controlHostProcess(action: String, processId: String? = nil, command: String? = nil) async {
        guard !selectedPeerName.isEmpty else { return }
        handleStringResult(await gateway.controlHostProcess(peerName: selectedPeerName, action: action, processId: processId, command: command))
        await refreshHostProcessesAndEnforcers()
    }

    func setHostEnforcer(name: String, enabled: Bool) async {
        guard !selectedPeerName.isEmpty else { return }
        handleStringResult(await gateway.setHostEnforcer(peerName: selectedPeerName, name: name, enabled: enabled))
        await refreshHostProcessesAndEnforcers()
    }

    func refreshHostTerminalsAndCompanions() async {
        guard !selectedPeerName.isEmpty else {
            hostControlError = "Select a desktop peer with --allow-host-control enabled."
            return
        }
        hostControlError = nil
        switch await gateway.fetchHostTerminals(peerName: selectedPeerName) {
        case .success(let list): hostTerminals = list
        case .failure(let err): hostControlError = err.localizedDescription
        }
        switch await gateway.fetchHostCompanions(peerName: selectedPeerName) {
        case .success(let list): hostCompanions = list
        case .failure(let err):
            if hostControlError == nil { hostControlError = err.localizedDescription }
        }
    }

    func hostTerminalAction(action: String, terminalId: String? = nil, input: String? = nil) async {
        guard !selectedPeerName.isEmpty else { return }
        handleStringResult(await gateway.hostTerminalAction(peerName: selectedPeerName, action: action, terminalId: terminalId, input: input))
        await refreshHostTerminalsAndCompanions()
    }

    func controlHostCompanion(name: String, action: String) async {
        guard !selectedPeerName.isEmpty else { return }
        handleStringResult(await gateway.controlHostCompanion(peerName: selectedPeerName, name: name, action: action))
        await refreshHostTerminalsAndCompanions()
    }

    // MARK: - Tasks, Subagents, Logs

    func refreshTasksAndLogs() async {
        async let td = gateway.fetchTodos(sessionId: activeSessionId)
        async let pr = gateway.fetchProgressReports(source: "all")
        async let tl = gateway.fetchTimeline(sessionId: activeSessionId)
        async let sa = gateway.fetchDurableSubagents()
        async let ls = gateway.fetchLogSources()
        todos = await td
        progressReports = await pr
        timeline = await tl
        durableSubagents = await sa
        logSources = await ls
    }

    func addTodo(title: String, priority: String = "medium") async {
        handleVoidResult(await gateway.addTodo(sessionId: activeSessionId, title: title, priority: priority), successMessage: "Added todo.")
        todos = await gateway.fetchTodos(sessionId: activeSessionId)
    }

    func updateTodoStatus(id: String, status: String) async {
        handleVoidResult(await gateway.updateTodoStatus(sessionId: activeSessionId, id: id, status: status), successMessage: "Updated todo.")
        todos = await gateway.fetchTodos(sessionId: activeSessionId)
    }

    func readLog(name: String) async {
        selectedLogContent = await gateway.fetchLogContent(name: name, tail: 200)
    }

    // MARK: - Insights

    func refreshInsights() async {
        insights = await gateway.fetchInsights()
        sessionInsights = await gateway.fetchSessionInsights(sessionId: activeSessionId)
    }

    func loadDashboardTopic(_ topic: String) async {
        dashboardReport = await gateway.fetchDashboardTopic(topic: topic)
    }

    // MARK: - Integrations & Channels

    func refreshIntegrations() async {
        integrations = await gateway.fetchIntegrations()
    }

    func connectIntegration(name: String, secret: String) async {
        handleStringResult(await gateway.connectIntegration(name: name, secret: secret))
        await refreshIntegrations()
    }

    func disconnectIntegration(name: String) async {
        handleVoidResult(await gateway.disconnectIntegration(name: name), successMessage: "Disconnected \(name).")
        await refreshIntegrations()
    }

    func testIntegration(name: String) async {
        handleStringResult(await gateway.testIntegration(name: name))
    }

    func refreshChannels() async {
        channels = await gateway.fetchChannels()
    }

    func connectChannel(kind: String, name: String, endpoint: String, token: String) async {
        handleVoidResult(
            await gateway.connectChannel(kind: kind, name: name, endpoint: endpoint, token: token),
            successMessage: "Connected channel \(name)."
        )
        await refreshChannels()
    }

    func disconnectChannel(id: String) async {
        handleVoidResult(await gateway.disconnectChannel(id: id), successMessage: "Disconnected channel.")
        await refreshChannels()
    }

    func testChannel(id: String) async {
        handleStringResult(await gateway.testChannel(id: id))
    }

    func loadChannelMessages(id: String) async {
        channelMessages = await gateway.fetchChannelMessages(id: id)
    }

    func sendChannelMessage(id: String, body: String) async {
        handleVoidResult(await gateway.sendChannelMessage(id: id, body: body), successMessage: "Sent message.")
        await loadChannelMessages(id: id)
    }

    // MARK: - Storage

    func refreshStorage() async {
        storageState = await gateway.fetchStorageSummary()
        storageBrowseItems = await gateway.browseStorage(path: "")
    }

    func browseStorage(path: String) async {
        storageBrowseItems = await gateway.browseStorage(path: path)
    }

    func runStorageGc(dryRun: Bool) async {
        lastGcSummary = await gateway.runStorageGc(dryRun: dryRun)
        if !dryRun {
            await refreshStorage()
        }
    }

    func clearStorageCaches() async {
        handleStringResult(await gateway.clearStorageCaches())
        await refreshStorage()
    }

    func clearStorageTmp() async {
        handleStringResult(await gateway.clearStorageTmp())
        await refreshStorage()
    }

    func saveStorageConfig(gcRetentionDays: Int, logRetentionDays: Int) async {
        handleVoidResult(
            await gateway.saveStorageConfig(gcRetentionDays: gcRetentionDays, logRetentionDays: logRetentionDays),
            successMessage: "Saved storage retention config."
        )
        await refreshStorage()
    }

    // MARK: - Real-Time Streaming Audio (TTS)

    func toggleSpeakMessage(
        id: String,
        text: String,
        stagingBaseURL: String,
        voice: String = "",
        language: String = "",
        speed: Double? = nil,
        sampleRate: Int? = nil
    ) {
        if speakingMessageId == id {
            stopSpeaking()
            return
        }
        let trimmedBase = stagingBaseURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedBase.isEmpty else {
            errorBanner = "Configure a Kompile Model Staging URL in Settings to use real-time audio."
            return
        }
        let trimmedText = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedText.isEmpty else { return }

        activeAudioTask?.cancel()
        speakingMessageId = id
        let player = self.audioPlayer
        activeAudioTask = Task { [weak self] in
            do {
                try await player.streamAndPlay(
                    baseURL: trimmedBase,
                    text: trimmedText,
                    voice: voice,
                    language: language,
                    speed: speed,
                    sampleRate: sampleRate
                )
            } catch is CancellationError {
                // Cancelled by user
            } catch {
                await MainActor.run {
                    self?.errorBanner = error.localizedDescription
                }
            }
            await MainActor.run {
                if self?.speakingMessageId == id {
                    self?.speakingMessageId = nil
                }
            }
        }
    }

    func stopSpeaking() {
        activeAudioTask?.cancel()
        activeAudioTask = nil
        speakingMessageId = nil
        let player = self.audioPlayer
        Task {
            await player.stop()
        }
    }

    // MARK: - Self-Contained WebGPU + WebAssembly Model Runner

    func loadWebModelRunnerStatus() async -> HarnessWebModelRunnerStatus {
        let obj = await gateway.callRaw(method: "models.web_runner_status", params: [:])
        let parsed = KompileHarnessGateway.parseWebModelRunnerStatus(obj)
        self.webModelRunnerStatus = parsed
        return parsed
    }

    func startWebModelRunner(modelPath: String, port: Int = 0) async throws -> String {
        let obj = await gateway.callRaw(
            method: "models.web_runner_serve",
            params: ["modelPath": modelPath, "port": port]
        )
        guard (obj["ok"] as? Bool) == true,
              let url = obj["url"] as? String else {
            let errMsg = (obj["error"] as? String) ?? "Failed to start WebGPU model runner"
            self.errorBanner = errMsg
            throw NSError(domain: "KompileHarness", code: 2, userInfo: [NSLocalizedDescriptionKey: errMsg])
        }
        self.statusBanner = "WebGPU model runner serving at \(url)"
        _ = await loadWebModelRunnerStatus()
        return url
    }

    func stopWebModelRunner() async {
        _ = await gateway.callRaw(method: "models.web_runner_stop", params: [:])
        self.statusBanner = "Stopped WebGPU model runner"
        _ = await loadWebModelRunnerStatus()
    }

    // MARK: - Embedded Kourier & Native Peer Notifications

    func startKourierPolling() {
        kourierPollTask?.cancel()
        kourierPollTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            while !Task.isCancelled {
                guard let self else { break }
                if self.isHarnessAvailable && !self.peers.isEmpty {
                    await self.pollKourierSilently()
                }
                try? await Task.sleep(nanoseconds: 15_000_000_000)
            }
        }
    }

    private func pollKourierSilently() async {
        if case .success(let snap) = await gateway.fetchKourierSnapshot(peer: "all", limit: 120) {
            self.kourierSnapshot = snap
            self.kourierError = nil
            KourierNotificationService.shared.processSnapshot(snap)
        }
    }

    func performBackgroundKourierRefresh() async {
        guard isHarnessAvailable else { return }
        await pollKourierSilently()
    }

    func refreshKourier() async {
        kourierLoading = true
        switch await gateway.fetchKourierSnapshot(peer: "all", limit: 120) {
        case .success(let snap):
            kourierSnapshot = snap
            kourierError = nil
            KourierNotificationService.shared.processSnapshot(snap)
        case .failure(let err):
            kourierError = err.localizedDescription
        }
        kourierLoading = false
    }

    func refreshKourierModels() async {
        kourierModels = await gateway.fetchKourierModels(peer: "all")
    }

    func upsertKourierSchedule(payload: [String: Any], previousPeer: String = "") async {
        kourierLoading = true
        handleVoidResult(
            await gateway.upsertKourierSchedule(payload: payload, previousPeer: previousPeer),
            successMessage: "Saved Kourier schedule."
        )
        await pollKourierSilently()
        kourierLoading = false
    }

    func actionKourierSchedule(peer: String, scheduleId: String, action: String) async {
        kourierLoading = true
        handleVoidResult(
            await gateway.actionKourierSchedule(peer: peer, scheduleId: scheduleId, action: action),
            successMessage: "Updated schedule (\(action))."
        )
        await pollKourierSilently()
        kourierLoading = false
    }

    func ackKourierInbox(item: HarnessKourierInboxItem, state: String, snoozeUntilMs: Int64 = 0) async {
        handleVoidResult(
            await gateway.ackKourierInbox(
                peer: item.peer,
                itemId: item.id,
                messageId: item.messageId,
                state: state,
                snoozeUntilMs: snoozeUntilMs
            ),
            successMessage: "Marked \(state.lowercased())."
        )
        await pollKourierSilently()
    }

    func replyKourierSession(peer: String, sessionId: String, prompt: String, source: String = "kompile") async {
        kourierLoading = true
        handleVoidResult(
            await gateway.sendKourierSessionPrompt(peer: peer, sessionId: sessionId, prompt: prompt, source: source),
            successMessage: "Sent reply to \(peer)."
        )
        await pollKourierSilently()
        kourierLoading = false
    }

    // MARK: - Private Helpers

    private func appendToAssistant(id: UUID, text: String) {
        if let idx = harnessMessages.firstIndex(where: { $0.id == id }) {
            harnessMessages[idx].content += text
        }
    }

    private func appendThinkingToAssistant(id: UUID, text: String) {
        if let idx = harnessMessages.firstIndex(where: { $0.id == id }) {
            harnessMessages[idx].thinking += text
        }
    }

    private func updateAssistantUsage(id: UUID, input: Int, output: Int) {
        if let idx = harnessMessages.firstIndex(where: { $0.id == id }) {
            harnessMessages[idx].inputTokens = input
            harnessMessages[idx].outputTokens = output
        }
    }

    private func handleVoidResult(_ result: Result<Void, Error>, successMessage: String) {
        switch result {
        case .success:
            statusBanner = successMessage
            errorBanner = nil
        case .failure(let err):
            errorBanner = err.localizedDescription
        }
    }

    private func handleStringResult(_ result: Result<String, Error>) {
        switch result {
        case .success(let message):
            statusBanner = message
            errorBanner = nil
        case .failure(let err):
            errorBanner = err.localizedDescription
        }
    }
}
