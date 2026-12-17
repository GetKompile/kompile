import XCTest
@testable import KompileChatLocal
#if canImport(KompileHarness)
import KompileHarness
#endif
#if canImport(KompileReasoning)
import KompileReasoning
#endif

final class HarnessGatewayContractTests: XCTestCase {

    func testHarnessRuntimeContract() async {
        let runtime = KompileHarnessRuntime()
        let response = await runtime.call(method: "config.get", paramsJson: "{}")
        let decoded = KompileHarnessGateway.decodeJsonObject(response)
        #if canImport(KompileHarness)
        XCTAssertEqual(decoded["ok"] as? Bool, true, "Expected live embedded GraalVM AOT harness response, got: \(response)")
        let capsRaw = await runtime.call(method: "harness.capabilities", paramsJson: "{}")
        let capsDecoded = KompileHarnessGateway.decodeJsonObject(capsRaw)
        XCTAssertEqual(capsDecoded["ok"] as? Bool, true, "Expected live harness.capabilities response, got: \(capsRaw)")
        runtime.shutdown()
        #else
        XCTAssertEqual(decoded["ok"] as? Bool, false)
        XCTAssertNotNil(decoded["error"] as? String)
        #endif
    }

    #if canImport(KompileReasoning)
    func testLinkedGraphReasoningIsolateReturnsToolCatalog() {
        guard let thread = kgr_create_isolate() else {
            XCTFail("kgr_create_isolate() returned NULL")
            return
        }
        defer { _ = kgr_tear_down_isolate(thread) }
        XCTAssertEqual(kgr_abi_version(thread), KGR_ABI_VERSION)
        guard let rawTools = kgr_tools(thread) else {
            XCTFail("kgr_tools() returned NULL")
            return
        }
        let toolsJson = String(cString: rawTools)
        kgr_free(thread, rawTools)
        XCTAssertFalse(toolsJson.isEmpty)
        XCTAssertTrue(toolsJson.contains("graph_reasoning_query"), "Expected graph_reasoning_query in tool catalog: \(toolsJson)")
    }
    #endif

    @MainActor
    func testViewModelSlashCommandsAndFailClosedHostControl() async {
        let mock = StubHarnessGateway()
        let vm = HarnessViewModel(gateway: mock)
        await vm.refreshBootstrap()

        XCTAssertEqual(vm.capabilities.commands.count, 2)
        let matches = vm.matchingSlashCommands(for: "/st")
        XCTAssertEqual(matches.map(\.name), ["/stats"])

        await vm.sendHarnessPrompt("/stats")
        XCTAssertEqual(vm.harnessMessages.last?.content, "Tokens: 42")

        vm.selectedPeerName = "workstation"
        await vm.refreshHostProcessesAndEnforcers()
        XCTAssertNotNil(vm.hostControlError)
        XCTAssertTrue(vm.hostControlError?.contains("--allow-host-control") ?? false)
    }

    @MainActor
    func testViewModelStorageChannelsIntegrationsAndSessionOps() async {
        let mock = StubHarnessGateway()
        let vm = HarnessViewModel(gateway: mock)

        await vm.refreshStorage()
        XCTAssertEqual(vm.storageState.totalBytes, 4096)

        await vm.runStorageGc(dryRun: true)
        XCTAssertEqual(vm.lastGcSummary?.dryRun, true)

        await vm.refreshChannels()
        XCTAssertEqual(vm.channels.count, 1)

        await vm.refreshIntegrations()
        XCTAssertEqual(vm.integrations.count, 1)

        await vm.compactActiveSession()
        XCTAssertEqual(vm.statusBanner, "Compacted 12 messages.")
    }
}

private final class StubHarnessGateway: MobileHarnessGateway {
    var isAvailable: Bool { true }
    func initialise() {}

    func callRaw(method: String, params: [String: Any]) async -> [String: Any] { ["ok": true] }

    func fetchCapabilities() async -> HarnessCapabilities {
        HarnessCapabilities(
            version: "mobile-aot-test",
            commands: [
                HarnessSlashCommand(name: "/stats", description: "Show session stats", usage: "/stats", category: "session"),
                HarnessSlashCommand(name: "/todos", description: "Show todos", usage: "/todos", category: "tasks")
            ],
            features: ["sessions", "insights", "storage", "channels", "peer_host_bridge"]
        )
    }

    func executeCommand(input: String, sessionId: String) async -> (handled: Bool, output: String, error: String?) {
        (true, "Tokens: 42", nil)
    }

    func fetchProviders() async -> [HarnessProvider] { [] }
    func fetchActiveConfig() async -> HarnessActiveConfig { HarnessActiveConfig() }
    func setActiveRoute(provider: String, model: String, credentialName: String) async -> Result<Void, Error> { .success(()) }
    func saveProviderCredential(provider: String, account: String, secret: String) async -> Result<Void, Error> { .success(()) }
    func deleteProviderAccount(provider: String, account: String) async -> Result<Void, Error> { .success(()) }
    func discoverModels(provider: String) async -> [HarnessModel] { [] }
    func startOAuth(provider: String) async -> Result<HarnessOAuthSession, Error> {
        .failure(HarnessGatewayError.rpcFailed("not configured"))
    }
    func pollOAuth(sessionId: String) async -> Result<HarnessOAuthSession, Error> {
        .failure(HarnessGatewayError.rpcFailed("not configured"))
    }
    func cancelOAuth(sessionId: String) async {}
    func saveOAuthClient(provider: String, clientId: String, clientSecret: String, redirectUri: String) async -> Result<Void, Error> { .success(()) }

    func listSessions() async -> [HarnessSessionSummary] { [] }
    func createSession(title: String) async -> HarnessSessionSummary? { nil }
    func renameSession(sessionId: String, title: String) async -> Result<Void, Error> { .success(()) }
    func clearSessionContext(sessionId: String) async -> Result<Void, Error> { .success(()) }
    func deleteSession(sessionId: String) async -> Result<Void, Error> { .success(()) }
    func fetchContextBudget(sessionId: String) async -> HarnessContextBudget {
        HarnessContextBudget(sessionId: sessionId, usedTokens: 100, maxTokens: 1000, percentUsed: 10, autoCompactEnabled: true, messageCount: 2)
    }
    func compactSession(sessionId: String) async -> Result<String, Error> { .success("Compacted 12 messages.") }
    func startChatTurn(sessionId: String, prompt: String, planMode: Bool, thinking: String, attachments: [HarnessChatAttachment]) async -> Result<String, Error> {
        .success("turn-1")
    }
    func pollChatTurn(turnId: String, timeoutMs: Int64) async -> [HarnessChatEvent] { [] }
    func submitChatToolResult(turnId: String, callId: String, resultJson: String, isError: Bool) async {}
    func cancelChatTurn(turnId: String) async {}

    func fetchSubagentSettings() async -> HarnessSubagentSettings { HarnessSubagentSettings() }
    func saveSubagentSettings(_ settings: HarnessSubagentSettings) async -> Result<Void, Error> { .success(()) }
    func fetchFailoverLadders() async -> HarnessModelFailoverState { HarnessModelFailoverState() }
    func saveFailoverLadders(_ state: HarnessModelFailoverState) async -> Result<Void, Error> { .success(()) }
    func fetchPermissions() async -> HarnessPermissionsState { HarnessPermissionsState() }
    func savePermissions(_ state: HarnessPermissionsState) async -> Result<Void, Error> { .success(()) }
    func fetchHooks() async -> [HarnessHookRule] { [] }
    func saveHook(event: String, command: String, enabled: Bool) async -> Result<Void, Error> { .success(()) }
    func deleteHook(id: String) async -> Result<Void, Error> { .success(()) }
    func fetchEnforcers() async -> HarnessEnforcerState { HarnessEnforcerState() }
    func saveEnforcers(_ state: HarnessEnforcerState) async -> Result<Void, Error> { .success(()) }
    func fetchSessionSettings(sessionId: String) async -> HarnessSessionSettings { HarnessSessionSettings() }
    func saveSessionSettings(sessionId: String, settings: HarnessSessionSettings) async -> Result<Void, Error> { .success(()) }
    func fetchReminders() async -> [HarnessReminder] { [] }
    func addReminder(text: String) async -> Result<Void, Error> { .success(()) }
    func deleteReminder(id: String) async -> Result<Void, Error> { .success(()) }
    func fetchScheduledLoops() async -> [HarnessScheduledLoop] { [] }
    func createScheduledLoop(name: String, schedule: String, prompt: String) async -> Result<Void, Error> { .success(()) }
    func toggleScheduledLoop(id: String, paused: Bool) async -> Result<Void, Error> { .success(()) }
    func deleteScheduledLoop(id: String) async -> Result<Void, Error> { .success(()) }
    func fetchQueuedMessages(sessionId: String) async -> [HarnessQueuedMessage] { [] }
    func enqueueMessage(sessionId: String, text: String) async -> Result<Void, Error> { .success(()) }
    func clearQueuedMessages(sessionId: String) async -> Result<Void, Error> { .success(()) }
    func fetchSkills() async -> [HarnessSkill] { [] }
    func fetchRoles() async -> [HarnessRole] { [] }
    func saveRole(_ role: HarnessRole) async -> Result<Void, Error> { .success(()) }
    func deleteRole(name: String) async -> Result<Void, Error> { .success(()) }

    func fetchSources() async -> [HarnessSource] { [] }
    func addSource(name: String, kind: String, pathOrUrl: String) async -> Result<Void, Error> { .success(()) }
    func removeSource(id: String) async -> Result<Void, Error> { .success(()) }
    func syncSource(id: String) async -> Result<String, Error> { .success("Synced") }
    func discoverSources() async -> [HarnessSource] { [] }
    func autoAttachSources() async -> Result<String, Error> { .success("Attached") }
    func testSource(id: String) async -> Result<String, Error> { .success("OK") }
    func browseSource(id: String, path: String) async -> [String] { [] }
    func pushSource(id: String) async -> Result<String, Error> { .success("Pushed") }
    func fetchBlobBackends() async -> [HarnessBlobBackend] { [] }
    func testBlobBackend(name: String) async -> Result<String, Error> { .success("OK") }

    func fetchPeers() async -> [HarnessPeer] { [] }
    func addPeer(name: String, host: String, port: Int) async -> Result<Void, Error> { .success(()) }
    func removePeer(name: String) async -> Result<Void, Error> { .success(()) }
    func testPeer(name: String) async -> Result<String, Error> { .success("OK") }
    func discoverPeers() async -> [HarnessPeer] { [] }
    func fetchPeerStatus() async -> String { "Idle" }
    func fetchPeerArtifacts(peerName: String) async -> [HarnessPeerArtifact] { [] }
    func fetchPeerLogs(peerName: String, tail: Int) async -> String { "" }
    func fetchPeerAgents(peerName: String) async -> [HarnessPeerAgent] { [] }
    func fetchPeerInbox(peerName: String) async -> [HarnessPeerInboxItem] { [] }

    func fetchHostProcesses(peerName: String) async -> Result<[HarnessHostProcess], Error> {
        .failure(HarnessGatewayError.rpcFailed("Host control is disabled on peer \(peerName); restart with --allow-host-control."))
    }
    func controlHostProcess(peerName: String, action: String, processId: String?, command: String?) async -> Result<String, Error> {
        .failure(HarnessGatewayError.rpcFailed("Host control disabled"))
    }
    func fetchHostEnforcers(peerName: String) async -> Result<[HarnessHostEnforcer], Error> {
        .failure(HarnessGatewayError.rpcFailed("Host control disabled"))
    }
    func setHostEnforcer(peerName: String, name: String, enabled: Bool) async -> Result<String, Error> {
        .failure(HarnessGatewayError.rpcFailed("Host control disabled"))
    }
    func fetchHostTerminals(peerName: String) async -> Result<[HarnessHostTerminal], Error> {
        .failure(HarnessGatewayError.rpcFailed("Host control disabled"))
    }
    func hostTerminalAction(peerName: String, action: String, terminalId: String?, input: String?) async -> Result<String, Error> {
        .failure(HarnessGatewayError.rpcFailed("Host control disabled"))
    }
    func fetchHostCompanions(peerName: String) async -> Result<[HarnessHostCompanion], Error> {
        .failure(HarnessGatewayError.rpcFailed("Host control disabled"))
    }
    func controlHostCompanion(peerName: String, name: String, action: String) async -> Result<String, Error> {
        .failure(HarnessGatewayError.rpcFailed("Host control disabled"))
    }

    func fetchTodos(sessionId: String) async -> [HarnessTodoItem] { [] }
    func addTodo(sessionId: String, title: String, priority: String) async -> Result<Void, Error> { .success(()) }
    func updateTodoStatus(sessionId: String, id: String, status: String) async -> Result<Void, Error> { .success(()) }
    func fetchProgressReports(source: String) async -> [HarnessProgressReport] { [] }
    func fetchTimeline(sessionId: String) async -> [HarnessTimelineItem] { [] }
    func fetchDurableSubagents() async -> [HarnessSubagentRun] { [] }
    func fetchLogSources() async -> [HarnessLogSource] { [] }
    func fetchLogContent(name: String, tail: Int) async -> String { "" }

    func fetchInsights() async -> HarnessInsightsState {
        HarnessInsightsState(summaryText: "OK", toolCallsTotal: 5, milestonesCompleted: 2, estimatedCostUsd: 0.01, vendorUsageText: "", topics: ["overview"])
    }
    func fetchSessionInsights(sessionId: String) async -> HarnessSessionInsights {
        HarnessSessionInsights(sessionId: sessionId, inputTokens: 10, outputTokens: 20, totalTokens: 30, estimatedCostUsd: 0.001, turns: 1, model: "test")
    }
    func fetchDashboardTopic(topic: String) async -> String { "Report: \(topic)" }

    func fetchIntegrations() async -> [HarnessIntegrationItem] {
        [HarnessIntegrationItem(name: "github", displayName: "GitHub", connected: true, status: "connected", account: "octocat")]
    }
    func connectIntegration(name: String, secret: String) async -> Result<String, Error> { .success("Connected") }
    func disconnectIntegration(name: String) async -> Result<Void, Error> { .success(()) }
    func testIntegration(name: String) async -> Result<String, Error> { .success("OK") }

    func fetchChannels() async -> [HarnessChannelConnection] {
        [HarnessChannelConnection(id: "ch-1", kind: "local", name: "Ops", status: "connected", mode: "offline")]
    }
    func connectChannel(kind: String, name: String, endpoint: String, token: String) async -> Result<Void, Error> { .success(()) }
    func disconnectChannel(id: String) async -> Result<Void, Error> { .success(()) }
    func testChannel(id: String) async -> Result<String, Error> { .success("OK") }
    func fetchChannelMessages(id: String) async -> [HarnessChannelMessage] { [] }
    func sendChannelMessage(id: String, body: String) async -> Result<Void, Error> { .success(()) }

    func fetchStorageSummary() async -> HarnessStorageState {
        HarnessStorageState(totalBytes: 4096, subsystems: [], gcRetentionDays: 14, logRetentionDays: 7)
    }
    func browseStorage(path: String) async -> [HarnessStorageBrowseItem] { [] }
    func runStorageGc(dryRun: Bool) async -> HarnessStorageGcSummary {
        HarnessStorageGcSummary(dryRun: dryRun, reclaimedBytes: 1024, itemsAffected: 3, report: "Dry run OK")
    }
    func clearStorageCaches() async -> Result<String, Error> { .success("Cleared") }
    func clearStorageTmp() async -> Result<String, Error> { .success("Cleared") }
    func saveStorageConfig(gcRetentionDays: Int, logRetentionDays: Int) async -> Result<Void, Error> { .success(()) }
}
