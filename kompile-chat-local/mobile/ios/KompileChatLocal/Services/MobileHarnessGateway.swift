import Foundation

// MARK: - Core & Provider Models

struct HarnessProvider: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let displayName: String
    let supportsApiKey: Bool
    let supportsOAuth: Bool
    let hasCredentials: Bool
    let activeAccount: String
    let accounts: [String]
    var kind: String = ""
    var statusText: String = ""
}

struct HarnessModel: Identifiable, Equatable, Codable {
    let id: String
    let name: String
    let contextWindow: Int
    var peer: String = ""
    var peerModelId: String = ""
    var variants: [String] = []
}

struct HarnessModelDiscoveryResponse: Equatable, Codable {
    let models: [HarnessModel]
    let status: String
    let message: String
    let peerErrors: [String]
}

struct HarnessPeerChatResumeResponse: Equatable, Codable {
    let peer: String
    let remoteSessionId: String
    let localSessionId: String
    let title: String
    let source: String
    let turnsImported: Int
    let reused: Bool
}

struct HarnessActiveConfig: Equatable, Codable {
    var provider: String = "kompile-local"
    var model: String = ""
    var credentialName: String = ""
    var planMode: Bool = false
    var thinking: String = "off"

    var isLocalRoute: Bool {
        let p = provider.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return p.isEmpty || p == "local" || p == "kompile-local"
    }

    var isPeerRoute: Bool {
        provider.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == "kompile-peer"
    }
}

struct HarnessOAuthSession: Equatable, Codable {
    let sessionId: String
    let provider: String
    let status: String
    let verificationUri: String
    let userCode: String
    let authorizeUrl: String
    let message: String
}

struct HarnessSlashCommand: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let description: String
    let usage: String
    let category: String
}

struct HarnessCapabilities: Equatable, Codable {
    let version: String
    let commands: [HarnessSlashCommand]
    let features: [String]
}

// MARK: - Chat & Session Models

struct HarnessChatAttachment: Identifiable, Equatable, Codable {
    var id: String { name + "::" + mimeType }
    let name: String
    let mimeType: String
    let textContent: String
    let base64Content: String
    let byteCount: Int
}

struct HarnessSessionSummary: Identifiable, Equatable, Codable {
    let id: String
    var title: String
    let updatedAt: String
    let messageCount: Int
}

struct HarnessContextBudget: Equatable, Codable {
    let sessionId: String
    let usedTokens: Int
    let maxTokens: Int
    let modelMaxContextWindow: Int
    let inputBudgetTokens: Int
    let maxOutputTokens: Int
    let percentUsed: Double
    let autoCompactEnabled: Bool
    let messageCount: Int

    init(
        sessionId: String,
        usedTokens: Int,
        maxTokens: Int,
        modelMaxContextWindow: Int = 0,
        inputBudgetTokens: Int = 0,
        maxOutputTokens: Int = 8_192,
        percentUsed: Double,
        autoCompactEnabled: Bool,
        messageCount: Int
    ) {
        self.sessionId = sessionId
        self.usedTokens = usedTokens
        self.maxTokens = maxTokens
        self.modelMaxContextWindow = modelMaxContextWindow
        self.inputBudgetTokens = inputBudgetTokens
        self.maxOutputTokens = maxOutputTokens
        self.percentUsed = percentUsed
        self.autoCompactEnabled = autoCompactEnabled
        self.messageCount = messageCount
    }
}

struct HarnessChatTurnMessage: Identifiable, Equatable {
    let id: UUID
    let role: String
    var content: String
    var thinking: String
    var inputTokens: Int
    var outputTokens: Int
    var timestamp: Date

    init(
        id: UUID = UUID(),
        role: String,
        content: String,
        thinking: String = "",
        inputTokens: Int = 0,
        outputTokens: Int = 0,
        timestamp: Date = Date()
    ) {
        self.id = id
        self.role = role
        self.content = content
        self.thinking = thinking
        self.inputTokens = inputTokens
        self.outputTokens = outputTokens
        self.timestamp = timestamp
    }
}

struct HarnessChatEvent: Equatable {
    let type: String
    let text: String
    let callId: String
    let toolName: String
    let argsJson: String
    let error: String
    let inputTokens: Int
    let outputTokens: Int
}

// MARK: - Sources & Peers Models

struct HarnessSource: Identifiable, Equatable, Codable {
    let id: String
    let name: String
    let kind: String
    let pathOrUrl: String
    let status: String
    let lastSynced: String
}

struct HarnessBlobBackend: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let provider: String
    let localPath: String
    let status: String
}

struct HarnessPeer: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let host: String
    let port: Int
    let status: String
    let allowHostControl: Bool
    var address: String = ""
    var fingerprint: String = ""
    var remoteHostname: String = ""
}

// MARK: - Embedded Kourier Models

struct HarnessKourierPeer: Identifiable, Equatable, Codable {
    var id: String { peer }
    let peer: String
    let reachable: Bool
    let inboundOnly: Bool
    let address: String
    let hostname: String
    let error: String
    let eventCount: Int
    let blockedCount: Int
    let scheduleCount: Int
    let alertCount: Int
}

struct HarnessKourierEvent: Identifiable, Equatable, Codable {
    var id: String { eventId }
    let eventId: String
    let peer: String
    let sessionId: String
    let source: String
    let sourceDisplayName: String
    let workingDirectory: String
    let projectName: String
    let title: String
    let status: String
    let blockedKind: String
    let blockedReason: String
    let summary: String
    let timestampMs: Int64
    let model: String
    let agent: String
}

struct HarnessKourierInboxItem: Identifiable, Equatable, Codable {
    let id: String
    let peer: String
    let kind: String
    let priority: String
    let title: String
    let body: String
    let timestampMs: Int64
    let triageState: String
    let snoozeUntilMs: Int64
    let sessionId: String
    let source: String
    let workingDirectory: String
    let projectName: String
    let agent: String
    let blockedKind: String
    let blockedReason: String
    let messageId: String
    let scheduleId: String
    let actionable: Bool
}

struct HarnessKourierSchedule: Identifiable, Equatable, Codable {
    let id: String
    let title: String
    let kind: String
    let scheduleType: String
    let dueAt: String
    let schedule: String
    let timezone: String
    let targetPeer: String
    let workingDirectory: String
    let targetSessionId: String
    let prompt: String
    let actionMode: String
    let status: String
    let nextFireAt: String
    let lastFiredAt: String
    let fireCount: Int
    let lastOutcomeSummary: String
    let provider: String
    let model: String
    let agent: String
    let thinking: String
}

struct HarnessKourierRun: Identifiable, Equatable, Codable {
    var id: String { runId }
    let runId: String
    let scheduleId: String
    let scheduleTitle: String
    let peer: String
    let firedAtMs: Int64
    let status: String
    let sessionId: String
    let summary: String
    let error: String
}

struct HarnessKourierModel: Identifiable, Equatable, Codable {
    let id: String
    let name: String
    let peer: String
    let provider: String
    let model: String
}

struct HarnessKourierSnapshot: Equatable, Codable {
    var generatedAtMs: Int64 = 0
    var connectedPeerCount: Int = 0
    var totalPeerCount: Int = 0
    var liveCount: Int = 0
    var blockedCount: Int = 0
    var unreadCount: Int = 0
    var peers: [HarnessKourierPeer] = []
    var events: [HarnessKourierEvent] = []
    var inbox: [HarnessKourierInboxItem] = []
    var schedules: [HarnessKourierSchedule] = []
    var runs: [HarnessKourierRun] = []
}

struct HarnessPeerArtifact: Identifiable, Equatable, Codable {
    var id: String { path }
    let path: String
    let sizeBytes: Int64
    let sha256: String
}

struct HarnessPeerAgent: Identifiable, Equatable, Codable {
    let id: String
    let name: String
    let status: String
    let model: String
}

struct HarnessPeerInboxItem: Identifiable, Equatable, Codable {
    let id: String
    let from: String
    let body: String
    let timestamp: String
}

struct HarnessPeerChatSummary: Identifiable, Equatable, Codable {
    var id: String { "\(peer)::\(source)::\(sessionId)" }
    let peer: String
    let sessionId: String
    let source: String
    let sourceDisplayName: String
    let title: String
    let agent: String
    let messageCount: Int
    let lastModifiedMillis: Int64
    let workingDirectory: String
    let projectName: String
    let model: String
    let provider: String
    let thinkingLevel: String
    let liveActive: Bool
    let activeReason: String
}

struct HarnessPeerChatsResponse: Equatable, Codable {
    let peersQueried: [String]
    let total: Int
    let count: Int
    let chats: [HarnessPeerChatSummary]
    let peerErrors: [String]
}

struct HarnessPeerComputerResponse: Equatable, Codable {
    let ok: Bool
    let peer: String
    let hostname: String
    let action: String
    let backend: String
    let available: Bool
    let sandboxed: Bool
    let screenWidth: Int
    let screenHeight: Int
    let detail: String
    let output: String
    let error: String
    let imageMimeType: String
    let imageDataUrl: String
    let imageWidth: Int
    let imageHeight: Int

    var imageBase64: String {
        if let idx = imageDataUrl.firstIndex(of: ",") {
            return String(imageDataUrl[imageDataUrl.index(after: idx)...])
        }
        return imageDataUrl
    }
}

struct HarnessPeerChatToolUse: Identifiable, Equatable, Codable {
    let id: String
    let callId: String
    let tool: String
    let toolName: String
    let displayName: String
    let input: String
    let status: String
    let ok: Bool?
    let preview: String
    let error: String
}

struct HarnessPeerChatTurn: Identifiable, Equatable, Codable {
    let id: String
    let role: String
    let content: String
    let thinking: String
    let timestamp: String
    let streaming: Bool
    let toolUses: [HarnessPeerChatToolUse]
}

struct HarnessPeerChatTranscript: Identifiable, Equatable, Codable {
    var id: String { "\(peer)::\(source)::\(sessionId)" }
    let peer: String
    let sessionId: String
    let source: String
    let sourceDisplayName: String
    let title: String
    let workingDirectory: String
    let projectName: String
    let totalTurns: Int
    let startIndex: Int
    let hasMore: Bool
    let nextBefore: Int?
    let externallyActive: Bool
    let activeReason: String
    let route: String
    let model: String
    let provider: String
    let thinkingLevel: String
    let turns: [HarnessPeerChatTurn]
}

// MARK: - Settings, Safety, Hooks, Enforcers, Automation Models

struct HarnessSubagentSettings: Equatable, Codable {
    var maxConcurrent: Int = 4
    var defaultModel: String = ""
    var childProvider: String = ""
    var childModel: String = ""
    var allowNested: Bool = false
}

struct HarnessPermissionRule: Identifiable, Equatable, Codable {
    var id: String { tool + "::" + decision + "::" + pattern }
    let tool: String
    let decision: String
    let pattern: String
}

struct HarnessPermissionsState: Equatable, Codable {
    var defaultPolicy: String = "ask"
    var rules: [HarnessPermissionRule] = []
}

struct HarnessHookRule: Identifiable, Equatable, Codable {
    let id: String
    let event: String
    let command: String
    let enabled: Bool
}

struct HarnessEnforcerState: Equatable, Codable {
    var processEnforcementEnabled: Bool = false
    var buildEnforcementEnabled: Bool = false
    var judgeEnforcementEnabled: Bool = false
    var summary: String = ""
}

struct HarnessModelFailoverState: Equatable, Codable {
    var leadLadder: [String] = []
    var childLadder: [String] = []
}

struct HarnessSessionSettings: Equatable, Codable {
    var mode: String = "normal"
    var autoCompactEnabled: Bool = true
    var autoCompactThresholdPct: Int = 80
    var contextWindowTokens: Int = 0
    var maxOutputTokens: Int = 0
    var effectiveContextWindow: Int = 0
    var modelMaxContextWindow: Int = 0
    var localMode: String = "tiered"
    var planMode: Bool = false
    var thinking: String = "off"
}

struct HarnessReminder: Identifiable, Equatable, Codable {
    let id: String
    let text: String
    let enabled: Bool
}

struct HarnessScheduledLoop: Identifiable, Equatable, Codable {
    let id: String
    let name: String
    let schedule: String
    let prompt: String
    let paused: Bool
}

struct HarnessQueuedMessage: Identifiable, Equatable, Codable {
    let id: String
    let text: String
    let createdAt: String
}

struct HarnessSkill: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let description: String
    let source: String
}

struct HarnessRole: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let description: String
    let systemPrompt: String
    let model: String
}

// MARK: - Tasks, Subagents, Logs, Host Control Models

struct HarnessTodoItem: Identifiable, Equatable, Codable {
    let id: String
    let title: String
    let status: String
    let priority: String
}

struct HarnessProgressReport: Identifiable, Equatable, Codable {
    let id: String
    let title: String
    let agent: String
    let source: String
    let summary: String
    let timestamp: String
}

struct HarnessTimelineItem: Identifiable, Equatable, Codable {
    let id: String
    let kind: String
    let label: String
    let detail: String
    let timestamp: String
}

struct HarnessSubagentRun: Identifiable, Equatable, Codable {
    let id: String
    let role: String
    let status: String
    let model: String
    let summary: String
}

struct HarnessLogSource: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let path: String
    let sizeBytes: Int64
}

struct HarnessHostProcess: Identifiable, Equatable, Codable {
    let id: String
    let command: String
    let status: String
    let pid: Int
    let exitCode: Int?
}

struct HarnessHostEnforcer: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let enabled: Bool
    let status: String
}

struct HarnessHostTerminal: Identifiable, Equatable, Codable {
    let id: String
    let title: String
    let status: String
    let outputTail: String
}

struct HarnessHostCompanion: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let port: Int
    let running: Bool
    let url: String
}

// MARK: - Insights, Integrations, Channels, Storage Models

struct HarnessInsightsState: Equatable, Codable {
    let summaryText: String
    let toolCallsTotal: Int
    let milestonesCompleted: Int
    let estimatedCostUsd: Double
    let vendorUsageText: String
    let topics: [String]
}

struct HarnessSessionInsights: Equatable, Codable {
    let sessionId: String
    let inputTokens: Int
    let outputTokens: Int
    let totalTokens: Int
    let estimatedCostUsd: Double
    let turns: Int
    let model: String
}

struct HarnessIntegrationItem: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let displayName: String
    let connected: Bool
    let status: String
    let account: String
}

struct HarnessChannelConnection: Identifiable, Equatable, Codable {
    let id: String
    let kind: String
    let name: String
    let status: String
    let mode: String
}

struct HarnessChannelMessage: Identifiable, Equatable, Codable {
    let id: String
    let sender: String
    let body: String
    let timestamp: String
}

// MARK: - Self-Contained WebGPU + WebAssembly Model Runner

struct HarnessWebModelItem: Identifiable, Equatable, Codable {
    let id: String
    let path: String
    let hasWebPlan: Bool
    let shaderFormat: String
    let sdnbShardCount: Int
    let archiveBytes: Int64
}

struct HarnessWebModelRunnerStatus: Equatable, Codable {
    let bundledWasmAvailable: Bool
    let bundledWasmBytes: Int64
    let spirvInBrowserCompiler: Bool
    let running: Bool
    let url: String
    let port: Int
    let modelPath: String
    let totalSdzModels: Int
    let webReadyModels: Int
    let models: [HarnessWebModelItem]
}

struct HarnessStorageDiskItem: Identifiable, Equatable, Codable {
    var id: String { label }
    let label: String
    let path: String
    let sizeBytes: Int64
}

struct HarnessStorageBrowseItem: Identifiable, Equatable, Codable {
    var id: String { path }
    let name: String
    let path: String
    let isDirectory: Bool
    let sizeBytes: Int64
}

struct HarnessStorageGcSummary: Equatable, Codable {
    let dryRun: Bool
    let reclaimedBytes: Int64
    let itemsAffected: Int
    let report: String
}

struct HarnessStorageState: Equatable, Codable {
    let totalBytes: Int64
    let subsystems: [HarnessStorageDiskItem]
    let gcRetentionDays: Int
    let logRetentionDays: Int
}

// MARK: - Gateway Protocol

protocol MobileHarnessGateway {
    var isAvailable: Bool { get }
    func initialise()

    // Core RPC
    func callRaw(method: String, params: [String: Any]) async -> [String: Any]

    // Capabilities & Commands
    func fetchCapabilities() async -> HarnessCapabilities
    func executeCommand(input: String, sessionId: String) async -> (handled: Bool, output: String, error: String?)

    // Providers, Auth, Models
    func fetchProviders() async -> [HarnessProvider]
    func fetchActiveConfig() async -> HarnessActiveConfig
    func setActiveRoute(provider: String, model: String, credentialName: String) async -> Result<Void, Error>
    func saveProviderCredential(provider: String, account: String, secret: String) async -> Result<Void, Error>
    func deleteProviderAccount(provider: String, account: String) async -> Result<Void, Error>
    func discoverModels(provider: String) async -> [HarnessModel]
    func discoverModelsDetailed(provider: String, peerName: String) async -> HarnessModelDiscoveryResponse
    func startOAuth(provider: String) async -> Result<HarnessOAuthSession, Error>
    func pollOAuth(sessionId: String) async -> Result<HarnessOAuthSession, Error>
    func cancelOAuth(sessionId: String) async
    func saveOAuthClient(provider: String, clientId: String, clientSecret: String, redirectUri: String) async -> Result<Void, Error>

    // Chat & Sessions
    func listSessions() async -> [HarnessSessionSummary]
    func createSession(title: String) async -> HarnessSessionSummary?
    func renameSession(sessionId: String, title: String) async -> Result<Void, Error>
    func clearSessionContext(sessionId: String) async -> Result<Void, Error>
    func deleteSession(sessionId: String) async -> Result<Void, Error>
    func readSessionMessages(sessionId: String) async -> [HarnessChatTurnMessage]
    func fetchContextBudget(sessionId: String) async -> HarnessContextBudget
    func compactSession(sessionId: String) async -> Result<String, Error>
    func startChatTurn(
        sessionId: String,
        prompt: String,
        planMode: Bool,
        thinking: String,
        attachments: [HarnessChatAttachment]
    ) async -> Result<String, Error>
    func pollChatTurn(turnId: String, timeoutMs: Int64) async -> [HarnessChatEvent]
    func submitChatToolResult(turnId: String, callId: String, resultJson: String, isError: Bool) async
    func cancelChatTurn(turnId: String) async

    // Settings, Permissions, Hooks, Enforcers, Automation
    func fetchSubagentSettings() async -> HarnessSubagentSettings
    func saveSubagentSettings(_ settings: HarnessSubagentSettings) async -> Result<Void, Error>
    func fetchFailoverLadders() async -> HarnessModelFailoverState
    func saveFailoverLadders(_ state: HarnessModelFailoverState) async -> Result<Void, Error>
    func fetchPermissions() async -> HarnessPermissionsState
    func savePermissions(_ state: HarnessPermissionsState) async -> Result<Void, Error>
    func fetchHooks() async -> [HarnessHookRule]
    func saveHook(event: String, command: String, enabled: Bool) async -> Result<Void, Error>
    func deleteHook(id: String) async -> Result<Void, Error>
    func fetchEnforcers() async -> HarnessEnforcerState
    func saveEnforcers(_ state: HarnessEnforcerState) async -> Result<Void, Error>
    func fetchSessionSettings(sessionId: String) async -> HarnessSessionSettings
    func saveSessionSettings(sessionId: String, settings: HarnessSessionSettings) async -> Result<Void, Error>
    func fetchReminders() async -> [HarnessReminder]
    func addReminder(text: String) async -> Result<Void, Error>
    func deleteReminder(id: String) async -> Result<Void, Error>
    func fetchScheduledLoops() async -> [HarnessScheduledLoop]
    func createScheduledLoop(name: String, schedule: String, prompt: String) async -> Result<Void, Error>
    func toggleScheduledLoop(id: String, paused: Bool) async -> Result<Void, Error>
    func deleteScheduledLoop(id: String) async -> Result<Void, Error>
    func fetchQueuedMessages(sessionId: String) async -> [HarnessQueuedMessage]
    func enqueueMessage(sessionId: String, text: String) async -> Result<Void, Error>
    func clearQueuedMessages(sessionId: String) async -> Result<Void, Error>
    func fetchSkills() async -> [HarnessSkill]
    func fetchRoles() async -> [HarnessRole]
    func saveRole(_ role: HarnessRole) async -> Result<Void, Error>
    func deleteRole(name: String) async -> Result<Void, Error>

    // Sources & Blobs
    func fetchSources() async -> [HarnessSource]
    func addSource(name: String, kind: String, pathOrUrl: String) async -> Result<Void, Error>
    func removeSource(id: String) async -> Result<Void, Error>
    func syncSource(id: String) async -> Result<String, Error>
    func discoverSources() async -> [HarnessSource]
    func autoAttachSources() async -> Result<String, Error>
    func testSource(id: String) async -> Result<String, Error>
    func browseSource(id: String, path: String) async -> [String]
    func pushSource(id: String) async -> Result<String, Error>
    func fetchBlobBackends() async -> [HarnessBlobBackend]
    func testBlobBackend(name: String) async -> Result<String, Error>

    // Peers & Peer-Delegated Desktop Host Control
    func fetchPeers() async -> [HarnessPeer]
    func addPeer(name: String, host: String, port: Int) async -> Result<Void, Error>
    func removePeer(name: String) async -> Result<Void, Error>
    func testPeer(name: String) async -> Result<String, Error>
    func discoverPeers() async -> [HarnessPeer]
    func fetchPeerStatus() async -> String
    func fetchPeerArtifacts(peerName: String) async -> [HarnessPeerArtifact]
    func fetchPeerLogs(peerName: String, tail: Int) async -> String
    func fetchPeerAgents(peerName: String) async -> [HarnessPeerAgent]
    func fetchPeerInbox(peerName: String) async -> [HarnessPeerInboxItem]
    func fetchPeerChats(peerName: String, query: String, source: String, limit: Int) async -> Result<HarnessPeerChatsResponse, Error>
    func readPeerChat(peerName: String, sessionId: String, source: String, limit: Int, before: Int?) async -> Result<HarnessPeerChatTranscript, Error>
    func resumePeerChat(peerName: String, sessionId: String, source: String, forceNew: Bool) async -> Result<HarnessPeerChatResumeResponse, Error>
    func peerComputerAction(peerName: String, subAction: String, extra: [String: Any]) async -> Result<HarnessPeerComputerResponse, Error>

    func fetchHostProcesses(peerName: String) async -> Result<[HarnessHostProcess], Error>
    func controlHostProcess(peerName: String, action: String, processId: String?, command: String?) async -> Result<String, Error>
    func fetchHostEnforcers(peerName: String) async -> Result<[HarnessHostEnforcer], Error>
    func setHostEnforcer(peerName: String, name: String, enabled: Bool) async -> Result<String, Error>
    func fetchHostTerminals(peerName: String) async -> Result<[HarnessHostTerminal], Error>
    func hostTerminalAction(peerName: String, action: String, terminalId: String?, input: String?) async -> Result<String, Error>
    func fetchHostCompanions(peerName: String) async -> Result<[HarnessHostCompanion], Error>
    func controlHostCompanion(peerName: String, name: String, action: String) async -> Result<String, Error>

    // Tasks, Subagents, Logs
    func fetchTodos(sessionId: String) async -> [HarnessTodoItem]
    func addTodo(sessionId: String, title: String, priority: String) async -> Result<Void, Error>
    func updateTodoStatus(sessionId: String, id: String, status: String) async -> Result<Void, Error>
    func fetchProgressReports(source: String) async -> [HarnessProgressReport]
    func fetchTimeline(sessionId: String) async -> [HarnessTimelineItem]
    func fetchDurableSubagents() async -> [HarnessSubagentRun]
    func fetchLogSources() async -> [HarnessLogSource]
    func fetchLogContent(name: String, tail: Int) async -> String

    // Insights
    func fetchInsights() async -> HarnessInsightsState
    func fetchSessionInsights(sessionId: String) async -> HarnessSessionInsights
    func fetchDashboardTopic(topic: String) async -> String

    // Integrations & Channels
    func fetchIntegrations() async -> [HarnessIntegrationItem]
    func connectIntegration(name: String, secret: String) async -> Result<String, Error>
    func disconnectIntegration(name: String) async -> Result<Void, Error>
    func testIntegration(name: String) async -> Result<String, Error>

    func fetchChannels() async -> [HarnessChannelConnection]
    func connectChannel(kind: String, name: String, endpoint: String, token: String) async -> Result<Void, Error>
    func disconnectChannel(id: String) async -> Result<Void, Error>
    func testChannel(id: String) async -> Result<String, Error>
    func fetchChannelMessages(id: String) async -> [HarnessChannelMessage]
    func sendChannelMessage(id: String, body: String) async -> Result<Void, Error>

    // Storage
    func fetchStorageSummary() async -> HarnessStorageState
    func browseStorage(path: String) async -> [HarnessStorageBrowseItem]
    func runStorageGc(dryRun: Bool) async -> HarnessStorageGcSummary
    func clearStorageCaches() async -> Result<String, Error>
    func clearStorageTmp() async -> Result<String, Error>
    func saveStorageConfig(gcRetentionDays: Int, logRetentionDays: Int) async -> Result<Void, Error>
}

extension MobileHarnessGateway {
    func discoverModelsDetailed(provider: String, peerName: String = "") async -> HarnessModelDiscoveryResponse {
        let models = await discoverModels(provider: provider)
        return HarnessModelDiscoveryResponse(
            models: models,
            status: models.isEmpty ? "SUCCESS_EMPTY" : "SUCCESS",
            message: "",
            peerErrors: []
        )
    }

    func resumePeerChat(peerName: String, sessionId: String, source: String = "kompile", forceNew: Bool = false) async -> Result<HarnessPeerChatResumeResponse, Error> {
        return .failure(HarnessGatewayError.rpcFailed("Peer chat resume is not implemented by this gateway."))
    }

    func addPeer(name: String, host: String, port: Int, fingerprint: String, token: String) async -> Result<Void, Error> {
        let normalized = KompileHarnessGateway.normalizePeerAddress(hostOrAddress: host, port: port)
        var params: [String: Any] = [
            "action": "add",
            "peer": name.trimmingCharacters(in: .whitespacesAndNewlines),
            "address": normalized,
            "confirmed": true
        ]
        let fp = fingerprint.trimmingCharacters(in: .whitespacesAndNewlines)
        if !fp.isEmpty { params["fingerprint"] = fp }
        let tok = token.trimmingCharacters(in: .whitespacesAndNewlines)
        if !tok.isEmpty { params["token"] = tok }
        let res = await callRaw(method: "peer.execute", params: params)
        if (res["ok"] as? Bool) == false {
            return .failure(HarnessGatewayError.rpcFailed((res["error"] as? String) ?? "Failed to pair peer"))
        }
        return .success(())
    }

    func fetchKourierSnapshot(peer: String = "all", limit: Int = 120) async -> Result<HarnessKourierSnapshot, Error> {
        let res = await callRaw(method: "kourier.snapshot", params: ["peer": peer, "limit": limit])
        if (res["ok"] as? Bool) == false {
            return .failure(HarnessGatewayError.rpcFailed((res["error"] as? String) ?? "Kourier snapshot failed"))
        }
        return .success(KompileHarnessGateway.parseKourierSnapshot(res))
    }

    func fetchKourierModels(peer: String = "all") async -> [HarnessKourierModel] {
        let res = await callRaw(method: "kourier.models", params: ["peer": peer])
        return KompileHarnessGateway.parseKourierModels(res)
    }

    func upsertKourierSchedule(payload: [String: Any], previousPeer: String = "") async -> Result<Void, Error> {
        var req = payload
        if !previousPeer.isEmpty { req["previousPeer"] = previousPeer }
        let res = await callRaw(method: "kourier.schedule_upsert", params: req)
        if (res["ok"] as? Bool) == false {
            return .failure(HarnessGatewayError.rpcFailed((res["error"] as? String) ?? "Schedule save failed"))
        }
        return .success(())
    }

    func actionKourierSchedule(peer: String, scheduleId: String, action: String) async -> Result<Void, Error> {
        let res = await callRaw(method: "kourier.schedule_action", params: [
            "peer": peer.isEmpty ? "local" : peer,
            "scheduleId": scheduleId,
            "scheduleAction": action
        ])
        if (res["ok"] as? Bool) == false {
            return .failure(HarnessGatewayError.rpcFailed((res["error"] as? String) ?? "Schedule action failed"))
        }
        return .success(())
    }

    func ackKourierInbox(peer: String, itemId: String, messageId: String, state: String, snoozeUntilMs: Int64) async -> Result<Void, Error> {
        var params: [String: Any] = [
            "peer": peer,
            "itemId": itemId,
            "state": state,
            "snoozeUntilMs": snoozeUntilMs
        ]
        if !messageId.isEmpty { params["messageId"] = messageId }
        let res = await callRaw(method: "kourier.inbox_ack", params: params)
        if (res["ok"] as? Bool) == false {
            return .failure(HarnessGatewayError.rpcFailed((res["error"] as? String) ?? "Inbox update failed"))
        }
        return .success(())
    }

    func sendKourierSessionPrompt(peer: String, sessionId: String, prompt: String, source: String) async -> Result<Void, Error> {
        let res = await callRaw(method: "kourier.session_prompt", params: [
            "peer": peer,
            "sessionId": sessionId,
            "prompt": prompt,
            "source": source.isEmpty ? "kompile" : source
        ])
        if (res["ok"] as? Bool) == false {
            return .failure(HarnessGatewayError.rpcFailed((res["error"] as? String) ?? "Prompt send failed"))
        }
        return .success(())
    }
}

// MARK: - Embedded AOT Implementation

enum HarnessGatewayError: LocalizedError {
    case rpcFailed(String)

    var errorDescription: String? {
        switch self {
        case .rpcFailed(let msg): return msg
        }
    }
}

final class KompileHarnessGateway: MobileHarnessGateway {
    private let runtime: KompileHarnessRuntime

    init(runtime: KompileHarnessRuntime = KompileHarnessRuntime()) {
        self.runtime = runtime
    }

    var isAvailable: Bool { runtime.isAvailable }

    func initialise() {
        runtime.initialise()
    }

    func callRaw(method: String, params: [String: Any] = [:]) async -> [String: Any] {
        let jsonStr = Self.encodeJson(params)
        let response = await runtime.call(method: method, paramsJson: jsonStr)
        return Self.decodeJsonObject(response)
    }

    // MARK: Capabilities & Commands

    func fetchCapabilities() async -> HarnessCapabilities {
        let res = await callRaw(method: "chat.capabilities")
        let data = Self.payload(res)
        let rawCmds = (data["commands"] as? [[String: Any]]) ?? []
        let cmds = rawCmds.map { item in
            HarnessSlashCommand(
                name: Self.str(item, "name"),
                description: Self.str(item, "description"),
                usage: Self.str(item, "usage"),
                category: Self.str(item, "category", fallback: "general")
            )
        }
        let features = (data["features"] as? [String]) ?? []
        return HarnessCapabilities(
            version: Self.str(data, "version", fallback: "mobile-aot"),
            commands: cmds,
            features: features
        )
    }

    func executeCommand(input: String, sessionId: String) async -> (handled: Bool, output: String, error: String?) {
        let res = await callRaw(method: "command.execute", params: [
            "input": input,
            "sessionId": sessionId
        ])
        if let err = Self.errorMessage(res) {
            return (true, "", err)
        }
        let data = Self.payload(res)
        let handled = (data["handled"] as? Bool) ?? true
        let output = Self.str(data, "output", fallback: Self.str(data, "message"))
        return (handled, output, nil)
    }

    // MARK: Providers, Auth, Models

    func fetchProviders() async -> [HarnessProvider] {
        let res = await callRaw(method: "providers.list")
        return Self.parseProviders(Self.payload(res))
    }

    func fetchActiveConfig() async -> HarnessActiveConfig {
        let res = await callRaw(method: "config.get")
        return Self.parseActiveConfig(Self.payload(res))
    }

    func setActiveRoute(provider: String, model: String, credentialName: String) async -> Result<Void, Error> {
        var params: [String: Any] = [
            "provider": provider
        ]
        if !model.isEmpty || provider == "kompile-local" || provider == "local" {
            params["model"] = model
        }
        if !credentialName.isEmpty {
            params["credentialName"] = credentialName
        }
        let res = await callRaw(method: "config.set", params: params)
        return Self.voidResult(res)
    }

    func saveProviderCredential(provider: String, account: String, secret: String) async -> Result<Void, Error> {
        let res = await callRaw(method: "auth.api_key", params: [
            "provider": provider,
            "account": account,
            "apiKey": secret
        ])
        return Self.voidResult(res)
    }

    func deleteProviderAccount(provider: String, account: String) async -> Result<Void, Error> {
        let res = await callRaw(method: "auth.logout", params: [
            "provider": provider,
            "account": account
        ])
        return Self.voidResult(res)
    }

    func discoverModels(provider: String) async -> [HarnessModel] {
        return await discoverModelsDetailed(provider: provider, peerName: "").models
    }

    func discoverModelsDetailed(provider: String, peerName: String = "") async -> HarnessModelDiscoveryResponse {
        var params: [String: Any] = ["provider": provider]
        let trimmedPeer = peerName.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedPeer.isEmpty && trimmedPeer.lowercased() != "all" {
            params["peer"] = trimmedPeer
        }
        let res = await callRaw(method: "providers.models", params: params)
        if let err = Self.errorMessage(res) {
            return HarnessModelDiscoveryResponse(models: [], status: "ERROR", message: err, peerErrors: [err])
        }
        return Self.parseModelDiscovery(Self.payload(res))
    }

    func startOAuth(provider: String) async -> Result<HarnessOAuthSession, Error> {
        let res = await callRaw(method: "auth.oauth_start", params: ["provider": provider])
        if let err = Self.errorMessage(res) { return .failure(HarnessGatewayError.rpcFailed(err)) }
        let data = Self.payload(res)
        return .success(Self.parseOAuthSession(data, fallbackProvider: provider))
    }

    func pollOAuth(sessionId: String) async -> Result<HarnessOAuthSession, Error> {
        let res = await callRaw(method: "auth.oauth_poll", params: ["sessionId": sessionId])
        if let err = Self.errorMessage(res) { return .failure(HarnessGatewayError.rpcFailed(err)) }
        return .success(Self.parseOAuthSession(Self.payload(res), fallbackProvider: ""))
    }

    func cancelOAuth(sessionId: String) async {
        _ = await callRaw(method: "auth.oauth_cancel", params: ["sessionId": sessionId])
    }

    func saveOAuthClient(provider: String, clientId: String, clientSecret: String, redirectUri: String) async -> Result<Void, Error> {
        let res = await callRaw(method: "auth.client_set", params: [
            "provider": provider,
            "clientId": clientId,
            "clientSecret": clientSecret,
            "redirectUri": redirectUri
        ])
        return Self.voidResult(res)
    }

    // MARK: Chat & Sessions

    func listSessions() async -> [HarnessSessionSummary] {
        let res = await callRaw(method: "sessions.list")
        let data = Self.payload(res)
        let items = (data["sessions"] as? [[String: Any]]) ?? []
        return items.map { item in
            HarnessSessionSummary(
                id: Self.str(item, "id"),
                title: Self.str(item, "title", fallback: "Untitled"),
                updatedAt: Self.str(item, "updatedAt", fallback: Self.str(item, "timestamp")),
                messageCount: Self.int(item, "messageCount")
            )
        }
    }

    func createSession(title: String) async -> HarnessSessionSummary? {
        let res = await callRaw(method: "sessions.create", params: ["title": title])
        guard Self.errorMessage(res) == nil else { return nil }
        let data = Self.payload(res)
        let id = Self.str(data, "id")
        guard !id.isEmpty else { return nil }
        return HarnessSessionSummary(
            id: id,
            title: Self.str(data, "title", fallback: title),
            updatedAt: Self.str(data, "updatedAt"),
            messageCount: Self.int(data, "messageCount")
        )
    }

    func renameSession(sessionId: String, title: String) async -> Result<Void, Error> {
        let res = await callRaw(method: "sessions.rename", params: ["sessionId": sessionId, "title": title])
        return Self.voidResult(res)
    }

    func clearSessionContext(sessionId: String) async -> Result<Void, Error> {
        let res = await callRaw(method: "sessions.clear_context", params: ["sessionId": sessionId])
        return Self.voidResult(res)
    }

    func deleteSession(sessionId: String) async -> Result<Void, Error> {
        let res = await callRaw(method: "sessions.delete", params: ["sessionId": sessionId])
        return Self.voidResult(res)
    }

    func readSessionMessages(sessionId: String) async -> [HarnessChatTurnMessage] {
        let res = await callRaw(method: "sessions.read", params: ["sessionId": sessionId])
        let data = Self.payload(res)
        let turns = (data["turns"] as? [[String: Any]]) ?? []
        return turns.map { item in
            let role = Self.str(item, "role", fallback: "assistant")
            let rawContent = Self.str(item, "content")
            let displayContent: String
            if role == "compaction" {
                displayContent = Self.formatCompactionLabel(rawContent)
            } else {
                displayContent = rawContent
            }
            return HarnessChatTurnMessage(
                role: role,
                content: displayContent,
                thinking: Self.str(item, "thinking")
            )
        }
    }

    private static func formatCompactionLabel(_ raw: String) -> String {
        guard let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return raw.isEmpty ? "Context compacted" : raw
        }
        let before = (obj["tokensBefore"] as? Int) ?? 0
        let after = (obj["tokensAfter"] as? Int) ?? 0
        let strategy = (obj["strategy"] as? String) ?? ""
        if before > 0 || after > 0 {
            let tag = strategy.isEmpty ? "" : " (\(strategy))"
            return "Context compacted\(tag): ~\(before) -> ~\(after) tokens"
        }
        return "Context compacted"
    }

    func fetchContextBudget(sessionId: String) async -> HarnessContextBudget {
        let res = await callRaw(method: "chat.context_budget", params: ["sessionId": sessionId])
        let data = Self.payload(res)
        let used = Self.int(data, "estimatedTokens", fallback: Self.int(data, "usedTokens"))
        let maxTok = Self.int(data, "contextWindowTokens", fallback: Self.int(data, "maxTokens", fallback: 128_000))
        return HarnessContextBudget(
            sessionId: sessionId,
            usedTokens: used,
            maxTokens: maxTok,
            modelMaxContextWindow: Self.int(data, "modelMaxContextWindow", fallback: maxTok),
            inputBudgetTokens: Self.int(data, "inputBudgetTokens", fallback: 0),
            maxOutputTokens: Self.int(data, "maxOutputTokens", fallback: 8_192),
            percentUsed: (data["percentUsed"] as? Double) ?? 0.0,
            autoCompactEnabled: (data["autoCompactEnabled"] as? Bool) ?? true,
            messageCount: Self.int(data, "messageCount")
        )
    }

    func compactSession(sessionId: String) async -> Result<String, Error> {
        let res = await callRaw(method: "chat.compact", params: ["sessionId": sessionId])
        if let err = Self.errorMessage(res) { return .failure(HarnessGatewayError.rpcFailed(err)) }
        let data = Self.payload(res)
        let msg = Self.str(data, "message", fallback: Self.str(data, "summary", fallback: "Session compacted."))
        return .success(msg)
    }

    func startChatTurn(
        sessionId: String,
        prompt: String,
        planMode: Bool,
        thinking: String,
        attachments: [HarnessChatAttachment]
    ) async -> Result<String, Error> {
        let attList: [[String: Any]] = attachments.map {
            let isImage = $0.mimeType.lowercased().hasPrefix("image/")
            return [
                "name": $0.name,
                "path": $0.name,
                "mimeType": $0.mimeType,
                "isImage": isImage,
                "textContent": $0.textContent,
                "base64Data": $0.base64Content,
                "base64Content": $0.base64Content
            ]
        }
        let params: [String: Any] = [
            "sessionId": sessionId,
            "message": prompt,
            "prompt": prompt,
            "planMode": planMode,
            "thinking": thinking,
            "attachments": attList
        ]
        let raw = await runtime.chatStart(paramsJson: Self.encodeJson(params))
        let res = Self.decodeJsonObject(raw)
        if let err = Self.errorMessage(res) {
            return .failure(HarnessGatewayError.rpcFailed(err))
        }
        let data = Self.payload(res)
        let turnId = Self.str(data, "turnId", fallback: Self.str(res, "turnId"))
        guard !turnId.isEmpty else {
            return .failure(HarnessGatewayError.rpcFailed("No turnId returned by harness."))
        }
        return .success(turnId)
    }

    func pollChatTurn(turnId: String, timeoutMs: Int64 = 150) async -> [HarnessChatEvent] {
        let raw = await runtime.chatPoll(turnId: turnId, timeoutMs: timeoutMs)
        let res = Self.decodeJsonObject(raw)
        let data = Self.payload(res)
        let items = (data["events"] as? [[String: Any]]) ?? (res["events"] as? [[String: Any]]) ?? []
        return items.map { item in
            let textVal = Self.str(
                item,
                "text",
                fallback: Self.str(item, "delta", fallback: Self.str(item, "message"))
            )
            return HarnessChatEvent(
                type: Self.str(item, "type"),
                text: textVal,
                callId: Self.str(item, "callId"),
                toolName: Self.str(item, "toolName", fallback: Self.str(item, "name")),
                argsJson: Self.str(item, "argsJson", fallback: "{}"),
                error: Self.str(item, "error"),
                inputTokens: Self.int(item, "inputTokens", fallback: Self.int(item, "promptTokens")),
                outputTokens: Self.int(item, "outputTokens", fallback: Self.int(item, "completionTokens"))
            )
        }
    }

    func submitChatToolResult(turnId: String, callId: String, resultJson: String, isError: Bool) async {
        _ = await runtime.chatToolResult(turnId: turnId, callId: callId, resultJson: resultJson, isError: isError)
    }

    func cancelChatTurn(turnId: String) async {
        _ = await runtime.chatCancel(turnId: turnId)
    }

    // MARK: Settings, Permissions, Hooks, Enforcers, Automation

    func fetchSubagentSettings() async -> HarnessSubagentSettings {
        let data = Self.payload(await callRaw(method: "settings.subagents_get"))
        return HarnessSubagentSettings(
            maxConcurrent: Self.int(data, "maxConcurrent", fallback: 4),
            defaultModel: Self.str(data, "defaultModel"),
            childProvider: Self.str(data, "childProvider"),
            childModel: Self.str(data, "childModel"),
            allowNested: (data["allowNested"] as? Bool) ?? false
        )
    }

    func saveSubagentSettings(_ settings: HarnessSubagentSettings) async -> Result<Void, Error> {
        let res = await callRaw(method: "settings.subagents_set", params: [
            "maxConcurrent": settings.maxConcurrent,
            "defaultModel": settings.defaultModel,
            "childProvider": settings.childProvider,
            "childModel": settings.childModel,
            "allowNested": settings.allowNested
        ])
        return Self.voidResult(res)
    }

    func fetchFailoverLadders() async -> HarnessModelFailoverState {
        let data = Self.payload(await callRaw(method: "settings.failover_get"))
        return HarnessModelFailoverState(
            leadLadder: (data["leadLadder"] as? [String]) ?? [],
            childLadder: (data["childLadder"] as? [String]) ?? []
        )
    }

    func saveFailoverLadders(_ state: HarnessModelFailoverState) async -> Result<Void, Error> {
        let res = await callRaw(method: "settings.failover_set", params: [
            "leadLadder": state.leadLadder,
            "childLadder": state.childLadder
        ])
        return Self.voidResult(res)
    }

    func fetchPermissions() async -> HarnessPermissionsState {
        let data = Self.payload(await callRaw(method: "settings.permissions_get"))
        let rulesRaw = (data["rules"] as? [[String: Any]]) ?? []
        let rules = rulesRaw.map {
            HarnessPermissionRule(
                tool: Self.str($0, "tool"),
                decision: Self.str($0, "decision", fallback: "ask"),
                pattern: Self.str($0, "pattern")
            )
        }
        return HarnessPermissionsState(
            defaultPolicy: Self.str(data, "defaultPolicy", fallback: "ask"),
            rules: rules
        )
    }

    func savePermissions(_ state: HarnessPermissionsState) async -> Result<Void, Error> {
        let encodedRules: [[String: Any]] = state.rules.map {
            ["tool": $0.tool, "decision": $0.decision, "pattern": $0.pattern]
        }
        let res = await callRaw(method: "settings.permissions_set", params: [
            "defaultPolicy": state.defaultPolicy,
            "rules": encodedRules
        ])
        return Self.voidResult(res)
    }

    func fetchHooks() async -> [HarnessHookRule] {
        let data = Self.payload(await callRaw(method: "settings.hooks_get"))
        let items = (data["hooks"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessHookRule(
                id: Self.str($0, "id", fallback: UUID().uuidString),
                event: Self.str($0, "event"),
                command: Self.str($0, "command"),
                enabled: ($0["enabled"] as? Bool) ?? true
            )
        }
    }

    func saveHook(event: String, command: String, enabled: Bool) async -> Result<Void, Error> {
        let res = await callRaw(method: "settings.hooks_mutate", params: [
            "action": "add",
            "event": event,
            "command": command,
            "enabled": enabled
        ])
        return Self.voidResult(res)
    }

    func deleteHook(id: String) async -> Result<Void, Error> {
        let res = await callRaw(method: "settings.hooks_mutate", params: ["action": "remove", "id": id])
        return Self.voidResult(res)
    }

    func fetchEnforcers() async -> HarnessEnforcerState {
        let data = Self.payload(await callRaw(method: "settings.enforcers_get"))
        return HarnessEnforcerState(
            processEnforcementEnabled: (data["processEnforcementEnabled"] as? Bool) ?? false,
            buildEnforcementEnabled: (data["buildEnforcementEnabled"] as? Bool) ?? false,
            judgeEnforcementEnabled: (data["judgeEnforcementEnabled"] as? Bool) ?? false,
            summary: Self.str(data, "summary")
        )
    }

    func saveEnforcers(_ state: HarnessEnforcerState) async -> Result<Void, Error> {
        let res = await callRaw(method: "settings.enforcers_set", params: [
            "processEnforcementEnabled": state.processEnforcementEnabled,
            "buildEnforcementEnabled": state.buildEnforcementEnabled,
            "judgeEnforcementEnabled": state.judgeEnforcementEnabled
        ])
        return Self.voidResult(res)
    }

    func fetchSessionSettings(sessionId: String) async -> HarnessSessionSettings {
        let stateData = Self.payload(await callRaw(method: "sessions.state_get", params: ["sessionId": sessionId]))
        let acRes = Self.payload(await callRaw(method: "settings.autocompact_get"))
        let ac = (acRes["autoCompact"] as? [String: Any]) ?? [:]
        let thresholdFrac = (ac["threshold"] as? Double) ?? 0.80
        let thresholdPct = max(50, min(95, Int((thresholdFrac * 100.0).rounded())))
        return HarnessSessionSettings(
            mode: Self.str(stateData, "mode", fallback: "normal"),
            autoCompactEnabled: (ac["enabled"] as? Bool) ?? true,
            autoCompactThresholdPct: thresholdPct,
            contextWindowTokens: Self.int(ac, "contextWindowTokens"),
            maxOutputTokens: Self.int(ac, "maxOutputTokens"),
            effectiveContextWindow: Self.int(ac, "effectiveContextWindow"),
            modelMaxContextWindow: Self.int(ac, "modelMaxContextWindow"),
            localMode: Self.str(ac, "localMode", fallback: "tiered"),
            planMode: (stateData["planMode"] as? Bool) ?? false,
            thinking: Self.str(stateData, "thinking", fallback: "off")
        )
    }

    func saveSessionSettings(sessionId: String, settings: HarnessSessionSettings) async -> Result<Void, Error> {
        let stateRes = await callRaw(method: "sessions.state_set", params: [
            "sessionId": sessionId,
            "mode": settings.mode,
            "planMode": settings.planMode,
            "thinking": settings.thinking
        ])
        if let err = Self.errorMessage(stateRes) {
            return .failure(HarnessGatewayError.rpcFailed(err))
        }
        let acParams: [String: Any] = [
            "enabled": settings.autoCompactEnabled,
            "threshold": "\(max(50, min(95, settings.autoCompactThresholdPct)))%",
            "contextWindowTokens": settings.contextWindowTokens > 0 ? "\(settings.contextWindowTokens)" : "auto",
            "maxOutputTokens": settings.maxOutputTokens > 0 ? "\(settings.maxOutputTokens)" : "auto",
            "localMode": settings.localMode.isEmpty ? "tiered" : settings.localMode
        ]
        let acRes = await callRaw(method: "settings.autocompact_set", params: acParams)
        return Self.voidResult(acRes)
    }

    func fetchReminders() async -> [HarnessReminder] {
        let data = Self.payload(await callRaw(method: "reminders.list"))
        let items = (data["reminders"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessReminder(
                id: Self.str($0, "id", fallback: UUID().uuidString),
                text: Self.str($0, "text"),
                enabled: ($0["enabled"] as? Bool) ?? true
            )
        }
    }

    func addReminder(text: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "reminders.add", params: ["text": text]))
    }

    func deleteReminder(id: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "reminders.remove", params: ["id": id]))
    }

    func fetchScheduledLoops() async -> [HarnessScheduledLoop] {
        let data = Self.payload(await callRaw(method: "loops.list"))
        let items = (data["loops"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessScheduledLoop(
                id: Self.str($0, "id"),
                name: Self.str($0, "name"),
                schedule: Self.str($0, "schedule"),
                prompt: Self.str($0, "prompt"),
                paused: ($0["paused"] as? Bool) ?? false
            )
        }
    }

    func createScheduledLoop(name: String, schedule: String, prompt: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "loops.add", params: [
            "name": name,
            "schedule": schedule,
            "prompt": prompt
        ]))
    }

    func toggleScheduledLoop(id: String, paused: Bool) async -> Result<Void, Error> {
        let method = paused ? "loops.pause" : "loops.resume"
        return Self.voidResult(await callRaw(method: method, params: ["id": id]))
    }

    func deleteScheduledLoop(id: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "loops.remove", params: ["id": id]))
    }

    func fetchQueuedMessages(sessionId: String) async -> [HarnessQueuedMessage] {
        let data = Self.payload(await callRaw(method: "queue.list", params: ["sessionId": sessionId]))
        let items = (data["messages"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessQueuedMessage(
                id: Self.str($0, "id", fallback: UUID().uuidString),
                text: Self.str($0, "text"),
                createdAt: Self.str($0, "createdAt")
            )
        }
    }

    func enqueueMessage(sessionId: String, text: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "queue.add", params: [
            "sessionId": sessionId,
            "text": text
        ]))
    }

    func clearQueuedMessages(sessionId: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "queue.clear", params: ["sessionId": sessionId]))
    }

    func fetchSkills() async -> [HarnessSkill] {
        let data = Self.payload(await callRaw(method: "skills.list"))
        let items = (data["skills"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessSkill(
                name: Self.str($0, "name"),
                description: Self.str($0, "description"),
                source: Self.str($0, "source")
            )
        }
    }

    func fetchRoles() async -> [HarnessRole] {
        let data = Self.payload(await callRaw(method: "roles.list"))
        let items = (data["roles"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessRole(
                name: Self.str($0, "name"),
                description: Self.str($0, "description"),
                systemPrompt: Self.str($0, "systemPrompt"),
                model: Self.str($0, "model")
            )
        }
    }

    func saveRole(_ role: HarnessRole) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "roles.save", params: [
            "name": role.name,
            "description": role.description,
            "systemPrompt": role.systemPrompt,
            "model": role.model
        ]))
    }

    func deleteRole(name: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "roles.delete", params: ["name": name]))
    }

    // MARK: Sources & Blobs

    func fetchSources() async -> [HarnessSource] {
        let data = Self.payload(await callRaw(method: "sources.execute", params: ["action": "list"]))
        let items = (data["sources"] as? [[String: Any]]) ?? []
        return items.map { Self.parseSource($0) }
    }

    func addSource(name: String, kind: String, pathOrUrl: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "sources.execute", params: [
            "action": "add",
            "name": name,
            "kind": kind,
            "path": pathOrUrl
        ]))
    }

    func removeSource(id: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "sources.execute", params: ["action": "remove", "id": id]))
    }

    func syncSource(id: String) async -> Result<String, Error> {
        let res = await callRaw(method: "sources.execute", params: ["action": "sync", "id": id])
        return Self.messageResult(res, fallback: "Source synced.")
    }

    func discoverSources() async -> [HarnessSource] {
        let data = Self.payload(await callRaw(method: "sources.execute", params: ["action": "discover"]))
        let items = (data["sources"] as? [[String: Any]]) ?? []
        return items.map { Self.parseSource($0) }
    }

    func autoAttachSources() async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "sources.execute", params: ["action": "auto_attach"]), fallback: "Auto-attach complete.")
    }

    func testSource(id: String) async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "sources.execute", params: ["action": "test", "id": id]), fallback: "Source reachable.")
    }

    func browseSource(id: String, path: String) async -> [String] {
        let data = Self.payload(await callRaw(method: "sources.execute", params: ["action": "browse", "id": id, "path": path]))
        return (data["entries"] as? [String]) ?? []
    }

    func pushSource(id: String) async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "sources.execute", params: ["action": "push", "id": id]), fallback: "Pushed.")
    }

    func fetchBlobBackends() async -> [HarnessBlobBackend] {
        let data = Self.payload(await callRaw(method: "blob.list"))
        let items = (data["stores"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessBlobBackend(
                name: Self.str($0, "name"),
                provider: Self.str($0, "provider"),
                localPath: Self.str($0, "localPath"),
                status: Self.str($0, "status", fallback: "ready")
            )
        }
    }

    func testBlobBackend(name: String) async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "blob.test", params: ["name": name]), fallback: "Blob backend OK.")
    }

    // MARK: Peers & Host Control

    func fetchPeers() async -> [HarnessPeer] {
        let data = Self.payload(await callRaw(method: "peer.execute", params: ["action": "list"]))
        let items = (data["peers"] as? [[String: Any]]) ?? []
        return items.map { Self.parsePeer($0) }
    }

    func addPeer(name: String, host: String, port: Int) async -> Result<Void, Error> {
        return await addPeer(name: name, host: host, port: port, fingerprint: "", token: "")
    }

    func removePeer(name: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "peer.execute", params: [
            "action": "remove",
            "peer": name,
            "confirmed": true
        ]))
    }

    func testPeer(name: String) async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "peer.execute", params: [
            "action": "status",
            "peer": name
        ]), fallback: "Peer reachable.")
    }

    func discoverPeers() async -> [HarnessPeer] {
        let data = Self.payload(await callRaw(method: "peer.execute", params: ["action": "discover"]))
        let items = (data["discovered"] as? [[String: Any]]) ?? (data["peers"] as? [[String: Any]]) ?? []
        return items.map { Self.parsePeer($0) }
    }

    func fetchPeerStatus() async -> String {
        let data = Self.payload(await callRaw(method: "peer.execute", params: ["action": "status"]))
        return Self.str(data, "status", fallback: Self.str(data, "summary", fallback: "Idle"))
    }

    func fetchPeerArtifacts(peerName: String) async -> [HarnessPeerArtifact] {
        let data = Self.payload(await callRaw(method: "peer.execute", params: ["action": "artifacts", "peer": peerName]))
        let items = (data["artifacts"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessPeerArtifact(
                path: Self.str($0, "path"),
                sizeBytes: Self.int64($0, "sizeBytes"),
                sha256: Self.str($0, "sha256")
            )
        }
    }

    func fetchPeerLogs(peerName: String, tail: Int) async -> String {
        let data = Self.payload(await callRaw(method: "peer.execute", params: ["action": "logs", "peer": peerName, "tail": tail]))
        return Self.str(data, "content", fallback: Self.str(data, "logs"))
    }

    func fetchPeerAgents(peerName: String) async -> [HarnessPeerAgent] {
        let data = Self.payload(await callRaw(method: "peer.execute", params: ["action": "agents", "peer": peerName]))
        let items = (data["agents"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessPeerAgent(
                id: Self.str($0, "id", fallback: Self.str($0, "name")),
                name: Self.str($0, "name"),
                status: Self.str($0, "status"),
                model: Self.str($0, "model")
            )
        }
    }

    func fetchPeerInbox(peerName: String) async -> [HarnessPeerInboxItem] {
        let data = Self.payload(await callRaw(method: "peer.execute", params: ["action": "inbox", "peer": peerName]))
        let items = (data["messages"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessPeerInboxItem(
                id: Self.str($0, "id", fallback: UUID().uuidString),
                from: Self.str($0, "from"),
                body: Self.str($0, "body"),
                timestamp: Self.str($0, "timestamp")
            )
        }
    }

    func fetchPeerChats(peerName: String, query: String = "", source: String = "", limit: Int = 50) async -> Result<HarnessPeerChatsResponse, Error> {
        var params: [String: Any] = [
            "action": "chats",
            "peer": peerName.isEmpty ? "all" : peerName,
            "includeNative": true,
            "limit": limit
        ]
        let trimmedQuery = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedQuery.isEmpty { params["query"] = trimmedQuery }
        let trimmedSource = source.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedSource.isEmpty { params["source"] = trimmedSource }
        let res = await callRaw(method: "peer.execute", params: params)
        if let err = Self.errorMessage(res) { return .failure(HarnessGatewayError.rpcFailed(err)) }
        return .success(Self.parsePeerChatsResponse(Self.payload(res)))
    }

    func readPeerChat(peerName: String, sessionId: String, source: String = "kompile", limit: Int = 100, before: Int? = nil) async -> Result<HarnessPeerChatTranscript, Error> {
        var params: [String: Any] = [
            "action": "chat_read",
            "peer": peerName,
            "sessionId": sessionId,
            "source": source.isEmpty ? "kompile" : source,
            "limit": limit
        ]
        if let before { params["before"] = before }
        let res = await callRaw(method: "peer.execute", params: params)
        if let err = Self.errorMessage(res) { return .failure(HarnessGatewayError.rpcFailed(err)) }
        return .success(Self.parsePeerChatTranscript(Self.payload(res), fallbackPeer: peerName, fallbackSessionId: sessionId, fallbackSource: source))
    }

    func resumePeerChat(peerName: String, sessionId: String, source: String = "kompile", forceNew: Bool = false) async -> Result<HarnessPeerChatResumeResponse, Error> {
        let params: [String: Any] = [
            "action": "chat_resume",
            "peer": peerName,
            "sessionId": sessionId,
            "source": source.isEmpty ? "kompile" : source,
            "forceNew": forceNew
        ]
        let res = await callRaw(method: "peer.execute", params: params)
        if let err = Self.errorMessage(res) { return .failure(HarnessGatewayError.rpcFailed(err)) }
        return Self.parsePeerChatResumeResponse(Self.payload(res), fallbackPeer: peerName, fallbackSessionId: sessionId, fallbackSource: source)
    }

    func peerComputerAction(peerName: String, subAction: String, extra: [String: Any] = [:]) async -> Result<HarnessPeerComputerResponse, Error> {
        var params: [String: Any] = [
            "action": "host_computer",
            "subAction": subAction,
            "peer": peerName,
            "confirmed": true,
            "withScreenshot": true
        ]
        for (k, v) in extra {
            params[k] = v
        }
        let res = await callRaw(method: "peer.execute", params: params)
        let parsed = Self.parsePeerComputerResponse(Self.payload(res), fallbackPeer: peerName)
        if !parsed.ok, !parsed.error.isEmpty {
            return .failure(HarnessGatewayError.rpcFailed(parsed.error))
        }
        if let err = Self.errorMessage(res) {
            return .failure(HarnessGatewayError.rpcFailed(err))
        }
        return .success(parsed)
    }

    func fetchHostProcesses(peerName: String) async -> Result<[HarnessHostProcess], Error> {
        let res = await callRaw(method: "peer.execute", params: ["action": "host_processes", "peer": peerName, "subAction": "list"])
        if let err = Self.errorMessage(res) { return .failure(HarnessGatewayError.rpcFailed(err)) }
        let data = Self.payload(res)
        let items = (data["processes"] as? [[String: Any]]) ?? []
        return .success(items.map {
            HarnessHostProcess(
                id: Self.str($0, "id"),
                command: Self.str($0, "command"),
                status: Self.str($0, "status"),
                pid: Self.int($0, "pid"),
                exitCode: $0["exitCode"] as? Int
            )
        })
    }

    func controlHostProcess(peerName: String, action: String, processId: String?, command: String?) async -> Result<String, Error> {
        var params: [String: Any] = ["action": "host_processes", "peer": peerName, "subAction": action]
        if let processId { params["processId"] = processId }
        if let command { params["command"] = command }
        return Self.messageResult(await callRaw(method: "peer.execute", params: params), fallback: "OK")
    }

    func fetchHostEnforcers(peerName: String) async -> Result<[HarnessHostEnforcer], Error> {
        let res = await callRaw(method: "peer.execute", params: ["action": "host_enforcers", "peer": peerName, "subAction": "list"])
        if let err = Self.errorMessage(res) { return .failure(HarnessGatewayError.rpcFailed(err)) }
        let data = Self.payload(res)
        let items = (data["enforcers"] as? [[String: Any]]) ?? []
        return .success(items.map {
            HarnessHostEnforcer(
                name: Self.str($0, "name"),
                enabled: ($0["enabled"] as? Bool) ?? false,
                status: Self.str($0, "status")
            )
        })
    }

    func setHostEnforcer(peerName: String, name: String, enabled: Bool) async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "peer.execute", params: [
            "action": "host_enforcers",
            "peer": peerName,
            "subAction": "set",
            "name": name,
            "enabled": enabled
        ]), fallback: "Updated")
    }

    func fetchHostTerminals(peerName: String) async -> Result<[HarnessHostTerminal], Error> {
        let res = await callRaw(method: "peer.execute", params: ["action": "host_terminal", "peer": peerName, "subAction": "list"])
        if let err = Self.errorMessage(res) { return .failure(HarnessGatewayError.rpcFailed(err)) }
        let data = Self.payload(res)
        let items = (data["terminals"] as? [[String: Any]]) ?? []
        return .success(items.map {
            HarnessHostTerminal(
                id: Self.str($0, "id"),
                title: Self.str($0, "title", fallback: Self.str($0, "id")),
                status: Self.str($0, "status"),
                outputTail: Self.str($0, "outputTail", fallback: Self.str($0, "output"))
            )
        })
    }

    func hostTerminalAction(peerName: String, action: String, terminalId: String?, input: String?) async -> Result<String, Error> {
        var params: [String: Any] = ["action": "host_terminal", "peer": peerName, "subAction": action]
        if let terminalId { params["terminalId"] = terminalId }
        if let input { params["input"] = input }
        return Self.messageResult(await callRaw(method: "peer.execute", params: params), fallback: "")
    }

    func fetchHostCompanions(peerName: String) async -> Result<[HarnessHostCompanion], Error> {
        let res = await callRaw(method: "peer.execute", params: ["action": "host_companions", "peer": peerName, "subAction": "list"])
        if let err = Self.errorMessage(res) { return .failure(HarnessGatewayError.rpcFailed(err)) }
        let data = Self.payload(res)
        let items = (data["companions"] as? [[String: Any]]) ?? []
        return .success(items.map {
            HarnessHostCompanion(
                name: Self.str($0, "name"),
                port: Self.int($0, "port"),
                running: ($0["running"] as? Bool) ?? false,
                url: Self.str($0, "url")
            )
        })
    }

    func controlHostCompanion(peerName: String, name: String, action: String) async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "peer.execute", params: [
            "action": "host_companions",
            "peer": peerName,
            "name": name,
            "subAction": action
        ]), fallback: "OK")
    }

    // MARK: Tasks, Subagents, Logs

    func fetchTodos(sessionId: String) async -> [HarnessTodoItem] {
        let data = Self.payload(await callRaw(method: "tasks.todos", params: ["sessionId": sessionId]))
        let items = (data["todos"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessTodoItem(
                id: Self.str($0, "id", fallback: UUID().uuidString),
                title: Self.str($0, "title", fallback: Self.str($0, "content")),
                status: Self.str($0, "status", fallback: "pending"),
                priority: Self.str($0, "priority", fallback: "medium")
            )
        }
    }

    func addTodo(sessionId: String, title: String, priority: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "tasks.todos", params: [
            "sessionId": sessionId,
            "action": "add",
            "title": title,
            "priority": priority
        ]))
    }

    func updateTodoStatus(sessionId: String, id: String, status: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "tasks.todos", params: [
            "sessionId": sessionId,
            "action": "update",
            "id": id,
            "status": status
        ]))
    }

    func fetchProgressReports(source: String) async -> [HarnessProgressReport] {
        let data = Self.payload(await callRaw(method: "tasks.progress", params: ["source": source]))
        let items = (data["reports"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessProgressReport(
                id: Self.str($0, "id", fallback: UUID().uuidString),
                title: Self.str($0, "title", fallback: "Report"),
                agent: Self.str($0, "agent"),
                source: Self.str($0, "source", fallback: source),
                summary: Self.str($0, "summary"),
                timestamp: Self.str($0, "timestamp")
            )
        }
    }

    func fetchTimeline(sessionId: String) async -> [HarnessTimelineItem] {
        let data = Self.payload(await callRaw(method: "tasks.timeline", params: ["sessionId": sessionId]))
        let items = (data["items"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessTimelineItem(
                id: Self.str($0, "id", fallback: UUID().uuidString),
                kind: Self.str($0, "kind"),
                label: Self.str($0, "label"),
                detail: Self.str($0, "detail"),
                timestamp: Self.str($0, "timestamp")
            )
        }
    }

    func fetchDurableSubagents() async -> [HarnessSubagentRun] {
        let data = Self.payload(await callRaw(method: "subagents.manage", params: ["action": "saved"]))
        let items = (data["subagents"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessSubagentRun(
                id: Self.str($0, "id"),
                role: Self.str($0, "role"),
                status: Self.str($0, "status"),
                model: Self.str($0, "model"),
                summary: Self.str($0, "summary")
            )
        }
    }

    func fetchLogSources() async -> [HarnessLogSource] {
        let data = Self.payload(await callRaw(method: "logs.list"))
        let items = (data["logs"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessLogSource(
                name: Self.str($0, "name"),
                path: Self.str($0, "path"),
                sizeBytes: Self.int64($0, "sizeBytes")
            )
        }
    }

    func fetchLogContent(name: String, tail: Int) async -> String {
        let data = Self.payload(await callRaw(method: "logs.read", params: ["logId": name, "tail": tail]))
        return Self.str(data, "content")
    }

    // MARK: Insights

    func fetchInsights() async -> HarnessInsightsState {
        let data = Self.payload(await callRaw(method: "insights.query"))
        return HarnessInsightsState(
            summaryText: Self.str(data, "summary", fallback: "No insights collected yet."),
            toolCallsTotal: Self.int(data, "toolCallsTotal"),
            milestonesCompleted: Self.int(data, "milestonesCompleted"),
            estimatedCostUsd: (data["estimatedCostUsd"] as? Double) ?? 0.0,
            vendorUsageText: Self.str(data, "vendorUsage"),
            topics: (data["topics"] as? [String]) ?? ["overview", "tools", "milestones", "disk", "cost"]
        )
    }

    func fetchSessionInsights(sessionId: String) async -> HarnessSessionInsights {
        let data = Self.payload(await callRaw(method: "metrics.summary", params: ["sessionId": sessionId]))
        return HarnessSessionInsights(
            sessionId: sessionId,
            inputTokens: Self.int(data, "inputTokens"),
            outputTokens: Self.int(data, "outputTokens"),
            totalTokens: Self.int(data, "totalTokens"),
            estimatedCostUsd: (data["estimatedCostUsd"] as? Double) ?? 0.0,
            turns: Self.int(data, "turns"),
            model: Self.str(data, "model")
        )
    }

    func fetchDashboardTopic(topic: String) async -> String {
        let data = Self.payload(await callRaw(method: "insights.dashboard", params: ["topic": topic]))
        return Self.str(data, "report", fallback: Self.str(data, "output"))
    }

    // MARK: Integrations & Channels

    func fetchIntegrations() async -> [HarnessIntegrationItem] {
        let data = Self.payload(await callRaw(method: "integrations.status"))
        let items = (data["integrations"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessIntegrationItem(
                name: Self.str($0, "name"),
                displayName: Self.str($0, "displayName", fallback: Self.str($0, "name")),
                connected: ($0["connected"] as? Bool) ?? false,
                status: Self.str($0, "status"),
                account: Self.str($0, "account")
            )
        }
    }

    func connectIntegration(name: String, secret: String) async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "integrations.execute", params: [
            "action": "connect",
            "name": name,
            "token": secret
        ]), fallback: "Connected.")
    }

    func disconnectIntegration(name: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "integrations.execute", params: ["action": "disconnect", "name": name]))
    }

    func testIntegration(name: String) async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "integrations.execute", params: ["action": "test", "name": name]), fallback: "Integration OK.")
    }

    func fetchChannels() async -> [HarnessChannelConnection] {
        let data = Self.payload(await callRaw(method: "channels.list"))
        let items = (data["channels"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessChannelConnection(
                id: Self.str($0, "id"),
                kind: Self.str($0, "kind"),
                name: Self.str($0, "name"),
                status: Self.str($0, "status", fallback: "local"),
                mode: Self.str($0, "mode", fallback: "offline")
            )
        }
    }

    func connectChannel(kind: String, name: String, endpoint: String, token: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "channels.save", params: [
            "kind": kind,
            "name": name,
            "endpoint": endpoint,
            "token": token
        ]))
    }

    func disconnectChannel(id: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "channels.delete", params: ["id": id]))
    }

    func testChannel(id: String) async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "channels.test", params: ["id": id]), fallback: "Channel OK.")
    }

    func fetchChannelMessages(id: String) async -> [HarnessChannelMessage] {
        let data = Self.payload(await callRaw(method: "channels.list", params: ["id": id, "includeMessages": true]))
        let items = (data["messages"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessChannelMessage(
                id: Self.str($0, "id", fallback: UUID().uuidString),
                sender: Self.str($0, "sender"),
                body: Self.str($0, "body"),
                timestamp: Self.str($0, "timestamp")
            )
        }
    }

    func sendChannelMessage(id: String, body: String) async -> Result<Void, Error> {
        return Self.voidResult(await callRaw(method: "channels.deliver", params: ["id": id, "body": body]))
    }

    // MARK: Storage

    func fetchStorageSummary() async -> HarnessStorageState {
        let data = Self.payload(await callRaw(method: "storage.overview"))
        let rawSub = (data["subsystems"] as? [[String: Any]]) ?? []
        let subs = rawSub.map {
            HarnessStorageDiskItem(
                label: Self.str($0, "label"),
                path: Self.str($0, "path"),
                sizeBytes: Self.int64($0, "sizeBytes")
            )
        }
        return HarnessStorageState(
            totalBytes: Self.int64(data, "totalBytes"),
            subsystems: subs,
            gcRetentionDays: Self.int(data, "gcRetentionDays", fallback: 14),
            logRetentionDays: Self.int(data, "logRetentionDays", fallback: 7)
        )
    }

    func browseStorage(path: String) async -> [HarnessStorageBrowseItem] {
        let data = Self.payload(await callRaw(method: "storage.browse", params: ["path": path]))
        let items = (data["entries"] as? [[String: Any]]) ?? []
        return items.map {
            HarnessStorageBrowseItem(
                name: Self.str($0, "name"),
                path: Self.str($0, "path"),
                isDirectory: ($0["isDirectory"] as? Bool) ?? false,
                sizeBytes: Self.int64($0, "sizeBytes")
            )
        }
    }

    func runStorageGc(dryRun: Bool) async -> HarnessStorageGcSummary {
        let data = Self.payload(await callRaw(method: "storage.gc", params: ["dryRun": dryRun]))
        return HarnessStorageGcSummary(
            dryRun: dryRun,
            reclaimedBytes: Self.int64(data, "reclaimedBytes"),
            itemsAffected: Self.int(data, "itemsAffected"),
            report: Self.str(data, "report", fallback: "GC finished.")
        )
    }

    func clearStorageCaches() async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "storage.caches_clear"), fallback: "Caches cleared.")
    }

    func clearStorageTmp() async -> Result<String, Error> {
        return Self.messageResult(await callRaw(method: "storage.tmp_clear"), fallback: "Temp files cleared.")
    }

    func saveStorageConfig(gcRetentionDays: Int, logRetentionDays: Int) async -> Result<Void, Error> {
        let gcRes = await callRaw(method: "storage.config_set", params: ["gcRetentionDays": gcRetentionDays])
        if case .failure(let err) = Self.voidResult(gcRes) { return .failure(err) }
        return Self.voidResult(await callRaw(method: "storage.log_retention_set", params: ["logRetentionDays": logRetentionDays]))
    }

    // MARK: JSON Helpers

    static func encodeJson(_ object: [String: Any]) -> String {
        guard JSONSerialization.isValidJSONObject(object),
              let data = try? JSONSerialization.data(withJSONObject: object),
              let str = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return str
    }

    static func decodeJsonObject(_ json: String) -> [String: Any] {
        guard let data = json.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return ["ok": false, "error": "Invalid JSON returned from harness"]
        }
        return parsed
    }

    private static func payload(_ root: [String: Any]) -> [String: Any] {
        if let data = root["data"] as? [String: Any] { return data }
        return root
    }

    private static func errorMessage(_ root: [String: Any]) -> String? {
        if let ok = root["ok"] as? Bool, !ok {
            return (root["error"] as? String) ?? "Harness request failed."
        }
        if let err = root["error"] as? String, !err.isEmpty {
            return err
        }
        return nil
    }

    private static func voidResult(_ root: [String: Any]) -> Result<Void, Error> {
        if let err = errorMessage(root) {
            return .failure(HarnessGatewayError.rpcFailed(err))
        }
        return .success(())
    }

    private static func messageResult(_ root: [String: Any], fallback: String) -> Result<String, Error> {
        if let err = errorMessage(root) {
            return .failure(HarnessGatewayError.rpcFailed(err))
        }
        let data = payload(root)
        let msg = str(data, "message", fallback: str(data, "output", fallback: fallback))
        return .success(msg)
    }

    private static func str(_ dict: [String: Any], _ key: String, fallback: String = "") -> String {
        if let v = dict[key] as? String { return v }
        if let n = dict[key] as? NSNumber { return n.stringValue }
        return fallback
    }

    private static func int(_ dict: [String: Any], _ key: String, fallback: Int = 0) -> Int {
        if let v = dict[key] as? Int { return v }
        if let n = dict[key] as? NSNumber { return n.intValue }
        return fallback
    }

    private static func int64(_ dict: [String: Any], _ key: String, fallback: Int64 = 0) -> Int64 {
        if let v = dict[key] as? Int64 { return v }
        if let v = dict[key] as? Int { return Int64(v) }
        if let n = dict[key] as? NSNumber { return n.int64Value }
        return fallback
    }

    private static func parseOAuthSession(_ data: [String: Any], fallbackProvider: String) -> HarnessOAuthSession {
        HarnessOAuthSession(
            sessionId: str(data, "sessionId"),
            provider: str(data, "provider", fallback: fallbackProvider),
            status: str(data, "status", fallback: "pending"),
            verificationUri: str(data, "verificationUri"),
            userCode: str(data, "userCode"),
            authorizeUrl: str(data, "authorizeUrl"),
            message: str(data, "message")
        )
    }

    private static func parseSource(_ item: [String: Any]) -> HarnessSource {
        HarnessSource(
            id: str(item, "id", fallback: str(item, "name")),
            name: str(item, "name"),
            kind: str(item, "kind", fallback: "local"),
            pathOrUrl: str(item, "path", fallback: str(item, "url")),
            status: str(item, "status", fallback: "ready"),
            lastSynced: str(item, "lastSynced")
        )
    }

    static func normalizePeerAddress(hostOrAddress: String, port: Int = 7337) -> String {
        let trimmed = hostOrAddress.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "" }
        let safePort = port > 0 ? port : 7337
        var body = trimmed
        for prefix in ["tls://", "https://", "http://"] {
            if body.hasPrefix(prefix) {
                body = String(body.dropFirst(prefix.count))
                break
            }
        }
        while body.hasSuffix("/") { body.removeLast() }
        guard !body.isEmpty else { return "" }
        if body.hasPrefix("[") {
            if let close = body.firstIndex(of: "]") {
                let after = body.index(after: close)
                if after < body.endIndex && body[after] == ":" {
                    return "tls://\(body)"
                }
            }
            return "tls://\(body):\(safePort)"
        }
        let colons = body.filter { $0 == ":" }.count
        if colons == 1 {
            return "tls://\(body)"
        } else if colons > 1 {
            return "tls://[\(body)]:\(safePort)"
        }
        return "tls://\(body):\(safePort)"
    }

    static func parseProviders(_ data: [String: Any]) -> [HarnessProvider] {
        let items = (data["providers"] as? [[String: Any]]) ?? []
        return items.compactMap { item in
            let id = str(item, "id", fallback: str(item, "name"))
            guard !id.isEmpty else { return nil }
            let label = str(item, "label", fallback: str(item, "displayName", fallback: id))
            let supportsApiKey = (item["supportsApiKey"] as? Bool) ?? false
            let supportsOAuth = (item["interactiveLogin"] as? Bool) ?? (item["supportsOAuth"] as? Bool) ?? false
            let connected = (item["connected"] as? Bool) ?? (item["hasCredentials"] as? Bool) ?? false
            let activeAccount = str(item, "activeAccount")
            var accounts = (item["accounts"] as? [String]) ?? []
            if accounts.isEmpty, let creds = item["credentials"] as? [[String: Any]] {
                accounts = creds.compactMap { c in
                    let n = str(c, "name")
                    return n.isEmpty ? nil : n
                }
            }
            return HarnessProvider(
                name: id,
                displayName: label,
                supportsApiKey: supportsApiKey,
                supportsOAuth: supportsOAuth,
                hasCredentials: connected,
                activeAccount: activeAccount,
                accounts: accounts,
                kind: str(item, "kind"),
                statusText: str(item, "statusText")
            )
        }
    }

    static func parseActiveConfig(_ data: [String: Any]) -> HarnessActiveConfig {
        let cfg = (data["config"] as? [String: Any]) ?? data
        let rawProvider = str(cfg, "provider", fallback: "kompile-local")
        return HarnessActiveConfig(
            provider: rawProvider.isEmpty ? "kompile-local" : rawProvider,
            model: str(cfg, "model"),
            credentialName: str(cfg, "credentialName"),
            planMode: (cfg["planMode"] as? Bool) ?? false,
            thinking: str(cfg, "thinking", fallback: "off")
        )
    }

    static func parseModelDiscovery(_ data: [String: Any]) -> HarnessModelDiscoveryResponse {
        let items = (data["models"] as? [[String: Any]]) ?? []
        let models: [HarnessModel] = items.compactMap { item in
            let peer = str(item, "peer")
            let rawModelId = str(item, "peerModelId", fallback: str(item, "name", fallback: str(item, "id")))
            var id = str(item, "qualifiedId", fallback: str(item, "id"))
            if id.isEmpty {
                id = (!peer.isEmpty && !rawModelId.isEmpty) ? "\(peer)/\(rawModelId)" : rawModelId
            }
            guard !id.isEmpty else { return nil }
            let resolvedPeer = peer.isEmpty && id.contains("/") ? String(id.split(separator: "/", maxSplits: 1).first ?? "") : peer
            let resolvedModel = rawModelId.isEmpty && id.contains("/") ? String(id.split(separator: "/", maxSplits: 1).last ?? "") : rawModelId
            let variants = (item["variants"] as? [String]) ?? (item["thinkingVariants"] as? [String]) ?? []
            return HarnessModel(
                id: id,
                name: str(item, "name", fallback: resolvedModel.isEmpty ? id : resolvedModel),
                contextWindow: int(item, "contextWindow", fallback: 0),
                peer: resolvedPeer,
                peerModelId: resolvedModel.isEmpty ? id : resolvedModel,
                variants: variants
            )
        }
        var errors = (data["peerErrors"] as? [String]) ?? []
        if let peers = data["peers"] as? [[String: Any]] {
            for p in peers {
                if (p["ok"] as? Bool) == false {
                    let pName = str(p, "peer")
                    let err = str(p, "error")
                    if !err.isEmpty {
                        let line = pName.isEmpty ? err : "\(pName): \(err)"
                        if !errors.contains(line) { errors.append(line) }
                    }
                }
            }
        }
        return HarnessModelDiscoveryResponse(
            models: models,
            status: str(data, "status"),
            message: str(data, "message"),
            peerErrors: errors
        )
    }

    static func parsePeerChatResumeResponse(
        _ data: [String: Any],
        fallbackPeer: String = "",
        fallbackSessionId: String = "",
        fallbackSource: String = "kompile"
    ) -> Result<HarnessPeerChatResumeResponse, Error> {
        let chat = (data["chat"] as? [String: Any]) ?? [:]
        let localId = str(chat, "id", fallback: str(data, "sessionId"))
        guard !localId.isEmpty else {
            return .failure(HarnessGatewayError.rpcFailed("Peer chat resume did not return a local session id."))
        }
        return .success(HarnessPeerChatResumeResponse(
            peer: str(data, "peer", fallback: fallbackPeer),
            remoteSessionId: str(data, "remoteSessionId", fallback: fallbackSessionId),
            localSessionId: localId,
            title: str(chat, "name", fallback: str(data, "remoteSessionId", fallback: localId)),
            source: str(data, "source", fallback: fallbackSource),
            turnsImported: int(data, "turnsImported", fallback: 0),
            reused: (data["reused"] as? Bool) ?? false
        ))
    }

    private static func parsePeer(_ item: [String: Any]) -> HarnessPeer {
        let rawAddress = str(item, "address")
        var parsedHost = str(item, "host")
        var parsedPort = int(item, "port", fallback: 7337)
        if parsedHost.isEmpty && !rawAddress.isEmpty {
            let normalized = normalizePeerAddress(hostOrAddress: rawAddress, port: 7337)
            if let comps = URLComponents(string: normalized) {
                parsedHost = comps.host ?? rawAddress
                if let p = comps.port, p > 0 { parsedPort = p }
            } else {
                parsedHost = rawAddress
            }
        }
        let name = str(item, "name", fallback: str(item, "suggestedName", fallback: str(item, "hostname")))
        return HarnessPeer(
            name: name,
            host: parsedHost,
            port: parsedPort,
            status: str(item, "status", fallback: (item["inboundOnly"] as? Bool) == true ? "inbound-only" : "paired"),
            allowHostControl: (item["allowHostControl"] as? Bool) ?? false,
            address: rawAddress,
            fingerprint: str(item, "fingerprint"),
            remoteHostname: str(item, "remoteHostname", fallback: str(item, "hostname"))
        )
    }

    static func parseKourierSnapshot(_ data: [String: Any]) -> HarnessKourierSnapshot {
        let peers = ((data["peers"] as? [[String: Any]]) ?? []).map { p in
            HarnessKourierPeer(
                peer: str(p, "peer"),
                reachable: (p["reachable"] as? Bool) ?? false,
                inboundOnly: (p["inboundOnly"] as? Bool) ?? false,
                address: str(p, "address"),
                hostname: str(p, "hostname"),
                error: str(p, "error"),
                eventCount: int(p, "eventCount", fallback: 0),
                blockedCount: int(p, "blockedCount", fallback: 0),
                scheduleCount: int(p, "scheduleCount", fallback: 0),
                alertCount: int(p, "alertCount", fallback: 0)
            )
        }
        let events = ((data["events"] as? [[String: Any]]) ?? []).map { e in
            let eid = str(e, "eventId")
            return HarnessKourierEvent(
                eventId: eid.isEmpty ? "\(str(e, "peer")):\(str(e, "sessionId")):\(int64(e, "timestampMs"))" : eid,
                peer: str(e, "peer"),
                sessionId: str(e, "sessionId"),
                source: str(e, "source", fallback: "kompile"),
                sourceDisplayName: str(e, "sourceDisplayName"),
                workingDirectory: str(e, "workingDirectory"),
                projectName: str(e, "projectName"),
                title: str(e, "title"),
                status: str(e, "status", fallback: "ACTIVE"),
                blockedKind: str(e, "blockedKind", fallback: "NONE"),
                blockedReason: str(e, "blockedReason"),
                summary: str(e, "summary"),
                timestampMs: int64(e, "timestampMs"),
                model: str(e, "model"),
                agent: str(e, "agent")
            )
        }
        let inbox = ((data["inbox"] as? [[String: Any]]) ?? []).map { i in
            HarnessKourierInboxItem(
                id: str(i, "id"),
                peer: str(i, "peer"),
                kind: str(i, "kind", fallback: "REMINDER_FIRED"),
                priority: str(i, "priority", fallback: "NORMAL"),
                title: str(i, "title"),
                body: str(i, "body"),
                timestampMs: int64(i, "timestampMs"),
                triageState: str(i, "triageState", fallback: "UNREAD"),
                snoozeUntilMs: int64(i, "snoozeUntilMs"),
                sessionId: str(i, "sessionId"),
                source: str(i, "source", fallback: "kompile"),
                workingDirectory: str(i, "workingDirectory"),
                projectName: str(i, "projectName"),
                agent: str(i, "agent"),
                blockedKind: str(i, "blockedKind", fallback: "NONE"),
                blockedReason: str(i, "blockedReason"),
                messageId: str(i, "messageId"),
                scheduleId: str(i, "scheduleId"),
                actionable: (i["actionable"] as? Bool) ?? false
            )
        }
        let schedules = ((data["schedules"] as? [[String: Any]]) ?? []).map { s in
            HarnessKourierSchedule(
                id: str(s, "id"),
                title: str(s, "title"),
                kind: str(s, "kind", fallback: "REMINDER"),
                scheduleType: str(s, "scheduleType", fallback: "INTERVAL"),
                dueAt: str(s, "dueAt"),
                schedule: str(s, "schedule"),
                timezone: str(s, "timezone", fallback: "UTC"),
                targetPeer: str(s, "targetPeer", fallback: "local"),
                workingDirectory: str(s, "workingDirectory"),
                targetSessionId: str(s, "targetSessionId"),
                prompt: str(s, "prompt"),
                actionMode: str(s, "actionMode", fallback: "NOTIFY_INBOX"),
                status: str(s, "status", fallback: "ACTIVE"),
                nextFireAt: str(s, "nextFireAt"),
                lastFiredAt: str(s, "lastFiredAt"),
                fireCount: int(s, "fireCount", fallback: 0),
                lastOutcomeSummary: str(s, "lastOutcomeSummary"),
                provider: str(s, "provider"),
                model: str(s, "model"),
                agent: str(s, "agent"),
                thinking: str(s, "thinking")
            )
        }
        let runs = ((data["runs"] as? [[String: Any]]) ?? []).map { r in
            HarnessKourierRun(
                runId: str(r, "runId"),
                scheduleId: str(r, "scheduleId"),
                scheduleTitle: str(r, "scheduleTitle"),
                peer: str(r, "peer"),
                firedAtMs: int64(r, "firedAtMs"),
                status: str(r, "status"),
                sessionId: str(r, "sessionId"),
                summary: str(r, "summary"),
                error: str(r, "error")
            )
        }
        return HarnessKourierSnapshot(
            generatedAtMs: int64(data, "generatedAtMs"),
            connectedPeerCount: int(data, "connectedPeerCount", fallback: 0),
            totalPeerCount: int(data, "totalPeerCount", fallback: peers.count),
            liveCount: int(data, "liveCount", fallback: 0),
            blockedCount: int(data, "blockedCount", fallback: 0),
            unreadCount: int(data, "unreadCount", fallback: 0),
            peers: peers,
            events: events,
            inbox: inbox,
            schedules: schedules,
            runs: runs
        )
    }

    static func parseKourierModels(_ data: [String: Any]) -> [HarnessKourierModel] {
        return ((data["models"] as? [[String: Any]]) ?? []).compactMap { m in
            let id = str(m, "id")
            guard !id.isEmpty else { return nil }
            return HarnessKourierModel(
                id: id,
                name: str(m, "name", fallback: id),
                peer: str(m, "peer"),
                provider: str(m, "provider", fallback: "kompile-peer"),
                model: str(m, "model", fallback: id)
            )
        }
    }

    static func parsePeerChatsResponse(_ data: [String: Any]) -> HarnessPeerChatsResponse {
        let fallbackPeer = str(data, "peer")
        let items = (data["chats"] as? [[String: Any]]) ?? []
        let chats: [HarnessPeerChatSummary] = items.compactMap { item in
            let sessionId = str(item, "sessionId")
            guard !sessionId.isEmpty else { return nil }
            let source = str(item, "source", fallback: "kompile")
            let title = str(item, "title", fallback: sessionId)
            return HarnessPeerChatSummary(
                peer: str(item, "peer", fallback: fallbackPeer),
                sessionId: sessionId,
                source: source.isEmpty ? "kompile" : source,
                sourceDisplayName: str(item, "sourceDisplayName", fallback: source.isEmpty ? "Kompile" : source),
                title: title.isEmpty ? sessionId : title,
                agent: str(item, "agent"),
                messageCount: int(item, "messageCount", fallback: 0),
                lastModifiedMillis: int64(item, "lastModifiedMillis", fallback: 0),
                workingDirectory: str(item, "workingDirectory"),
                projectName: str(item, "projectName"),
                model: str(item, "model"),
                provider: str(item, "provider"),
                thinkingLevel: str(item, "thinkingLevel"),
                liveActive: (item["liveActive"] as? Bool) ?? false,
                activeReason: str(item, "activeReason")
            )
        }
        let queried = (data["peersQueried"] as? [String]) ?? []
        let errors = (data["peerErrors"] as? [String]) ?? []
        return HarnessPeerChatsResponse(
            peersQueried: queried,
            total: int(data, "total", fallback: chats.count),
            count: int(data, "count", fallback: chats.count),
            chats: chats,
            peerErrors: errors
        )
    }

    static func parseWebModelRunnerStatus(_ data: [String: Any]) -> HarnessWebModelRunnerStatus {
        let rawModels = (data["models"] as? [[String: Any]]) ?? []
        let models = rawModels.map { item in
            HarnessWebModelItem(
                id: str(item, "id"),
                path: str(item, "path"),
                hasWebPlan: (item["hasWebPlan"] as? Bool) ?? false,
                shaderFormat: str(item, "shaderFormat", fallback: "none"),
                sdnbShardCount: int(item, "sdnbShardCount", fallback: 0),
                archiveBytes: int64(item, "archiveBytes", fallback: 0)
            )
        }
        return HarnessWebModelRunnerStatus(
            bundledWasmAvailable: (data["bundledWasmAvailable"] as? Bool) ?? false,
            bundledWasmBytes: int64(data, "bundledWasmBytes", fallback: 0),
            spirvInBrowserCompiler: (data["spirvInBrowserCompiler"] as? Bool) ?? true,
            running: (data["running"] as? Bool) ?? false,
            url: str(data, "url"),
            port: int(data, "port", fallback: 0),
            modelPath: str(data, "modelPath"),
            totalSdzModels: int(data, "totalSdzModels", fallback: models.count),
            webReadyModels: int(data, "webReadyModels", fallback: 0),
            models: models
        )
    }

    static func parsePeerComputerResponse(_ data: [String: Any], fallbackPeer: String = "") -> HarnessPeerComputerResponse {
        let ok = (data["ok"] as? Bool) ?? false
        let img = (data["image"] as? [String: Any]) ?? [:]
        let detail = str(data, "detail")
        return HarnessPeerComputerResponse(
            ok: ok,
            peer: str(data, "peer", fallback: fallbackPeer),
            hostname: str(data, "hostname"),
            action: str(data, "action", fallback: "status"),
            backend: str(data, "backend"),
            available: (data["available"] as? Bool) ?? false,
            sandboxed: (data["sandboxed"] as? Bool) ?? false,
            screenWidth: int(data, "screenWidth", fallback: 0),
            screenHeight: int(data, "screenHeight", fallback: 0),
            detail: detail,
            output: str(data, "output"),
            error: str(data, "error", fallback: ok ? "" : detail),
            imageMimeType: str(img, "mimeType"),
            imageDataUrl: str(img, "dataUrl"),
            imageWidth: int(img, "width", fallback: 0),
            imageHeight: int(img, "height", fallback: 0)
        )
    }

    static func parsePeerChatTranscript(
        _ data: [String: Any],
        fallbackPeer: String = "",
        fallbackSessionId: String = "",
        fallbackSource: String = "kompile"
    ) -> HarnessPeerChatTranscript {
        let meta = (data["metadata"] as? [String: Any]) ?? [:]
        let sessionId = str(data, "sessionId", fallback: fallbackSessionId)
        let source = str(data, "source", fallback: str(meta, "source", fallback: fallbackSource))
        let effectiveSource = source.isEmpty ? "kompile" : source
        let sourceDisplayName = str(data, "sourceDisplayName", fallback: str(meta, "sourceDisplayName", fallback: effectiveSource))
        let startIndex = int(data, "startIndex", fallback: 0)
        let hasMore = (data["hasMore"] as? Bool) ?? false
        let nextBefore: Int?
        if let n = data["nextBefore"] as? Int {
            nextBefore = n
        } else if let n = data["nextBefore"] as? NSNumber {
            nextBefore = n.intValue
        } else {
            nextBefore = nil
        }

        let rawTurns = (data["turns"] as? [[String: Any]]) ?? []
        let turns: [HarnessPeerChatTurn] = rawTurns.enumerated().map { idx, t in
            let rawTools = (t["toolUses"] as? [[String: Any]]) ?? []
            let toolUses: [HarnessPeerChatToolUse] = rawTools.enumerated().map { tIdx, tc in
                let detail = (tc["detail"] as? [String: Any]) ?? [:]
                let toolName = str(tc, "toolName", fallback: str(tc, "tool"))
                let callId = str(tc, "callId")
                return HarnessPeerChatToolUse(
                    id: callId.isEmpty ? "turn-\(startIndex + idx)-tool-\(tIdx)" : callId,
                    callId: callId,
                    tool: str(tc, "tool"),
                    toolName: toolName,
                    displayName: str(detail, "displayName", fallback: toolName),
                    input: str(tc, "input"),
                    status: str(tc, "status"),
                    ok: tc["ok"] as? Bool,
                    preview: str(detail, "preview"),
                    error: str(detail, "error")
                )
            }
            return HarnessPeerChatTurn(
                id: "turn-\(startIndex + idx)-\(str(t, "timestamp"))",
                role: str(t, "role", fallback: "assistant"),
                content: str(t, "content"),
                thinking: str(t, "thinking"),
                timestamp: str(t, "timestamp"),
                streaming: (t["streaming"] as? Bool) ?? false,
                toolUses: toolUses
            )
        }
        let title = str(data, "title", fallback: sessionId)
        return HarnessPeerChatTranscript(
            peer: str(data, "peer", fallback: fallbackPeer),
            sessionId: sessionId,
            source: effectiveSource,
            sourceDisplayName: sourceDisplayName,
            title: title.isEmpty ? sessionId : title,
            workingDirectory: str(data, "workingDirectory"),
            projectName: str(data, "projectName"),
            totalTurns: int(data, "totalTurns", fallback: turns.count),
            startIndex: startIndex,
            hasMore: hasMore,
            nextBefore: nextBefore,
            externallyActive: (data["externallyActive"] as? Bool) ?? false,
            activeReason: str(data, "activeReason"),
            route: str(meta, "route"),
            model: str(meta, "model"),
            provider: str(meta, "provider"),
            thinkingLevel: str(meta, "thinkingLevel"),
            turns: turns
        )
    }
}
