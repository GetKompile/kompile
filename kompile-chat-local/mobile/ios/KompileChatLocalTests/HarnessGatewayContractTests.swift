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
        let capsRaw = await runtime.call(method: "chat.capabilities", paramsJson: "{}")
        let capsDecoded = KompileHarnessGateway.decodeJsonObject(capsRaw)
        XCTAssertEqual(capsDecoded["ok"] as? Bool, true, "Expected live chat.capabilities response, got: \(capsRaw)")
        runtime.shutdown()
        #else
        XCTAssertEqual(decoded["ok"] as? Bool, false)
        XCTAssertNotNil(decoded["error"] as? String)
        #endif
    }

    #if canImport(KompileReasoning)
    func testLinkedGraphReasoningIsolateReturnsToolCatalog() {
        let service = GraphReasoningService()
        XCTAssertEqual(service.abiVersion(), KGR_ABI_VERSION)
        let toolsJson = service.catalogJson()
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
        XCTAssertEqual(vm.harnessMessages.last?.role, "compaction")
        XCTAssertEqual(vm.harnessMessages.last?.content, "Compacted 12 messages.")
    }

    @MainActor
    func testViewModelPeerChatsListingAndPagination() async {
        let mock = StubHarnessGateway()
        let vm = HarnessViewModel(gateway: mock)

        await vm.refreshPeerChats(peerName: "all")
        XCTAssertEqual(vm.peerChats.count, 1)
        XCTAssertEqual(vm.peerChats[0].peer, "workstation")
        XCTAssertTrue(vm.peerChats[0].liveActive)

        await vm.openPeerChat(vm.peerChats[0])
        XCTAssertEqual(vm.activePeerChat?.turns.count, 2)
        XCTAssertEqual(vm.activePeerChat?.hasMore, true)
        XCTAssertEqual(vm.activePeerChat?.nextBefore, 2)

        await vm.loadOlderPeerChatTurns()
        XCTAssertEqual(vm.activePeerChat?.turns.count, 3)
        XCTAssertEqual(vm.activePeerChat?.hasMore, false)
        XCTAssertEqual(vm.activePeerChat?.turns.first?.content, "Earlier user turn")

        let parsedList = KompileHarnessGateway.parsePeerChatsResponse([
            "peersQueried": ["workstation"],
            "total": 1,
            "count": 1,
            "peerErrors": ["laptop: disabled"],
            "chats": [[
                "peer": "workstation",
                "sessionId": "s-1",
                "source": "claude",
                "sourceDisplayName": "Claude Code",
                "title": "Fix build",
                "messageCount": 6,
                "liveActive": true
            ]]
        ])
        XCTAssertEqual(parsedList.chats.first?.sourceDisplayName, "Claude Code")
        XCTAssertEqual(parsedList.peerErrors, ["laptop: disabled"])

        let parsedTranscript = KompileHarnessGateway.parsePeerChatTranscript([
            "peer": "workstation",
            "sessionId": "s-1",
            "source": "kompile",
            "sourceDisplayName": "Kompile",
            "title": "Fix build",
            "totalTurns": 4,
            "startIndex": 2,
            "hasMore": true,
            "nextBefore": 2,
            "metadata": ["model": "gpt-5", "provider": "openai", "route": "Kompile · openai / gpt-5"],
            "turns": [[
                "role": "assistant",
                "content": "Done",
                "thinking": "Checked logs",
                "toolUses": [[
                    "callId": "c-1",
                    "toolName": "read",
                    "status": "completed",
                    "ok": true,
                    "detail": ["displayName": "Read log", "preview": "ok"]
                ]]
            ]]
        ])
        XCTAssertEqual(parsedTranscript.model, "gpt-5")
        XCTAssertEqual(parsedTranscript.turns.first?.thinking, "Checked logs")
        XCTAssertEqual(parsedTranscript.turns.first?.toolUses.first?.displayName, "Read log")
    }

    @MainActor
    func testPeerComputerResponseParsingAndViewModelAction() async {
        let parsed = KompileHarnessGateway.parsePeerComputerResponse([
            "ok": true,
            "hostname": "spark",
            "action": "screenshot",
            "backend": "docker-vnc",
            "available": true,
            "sandboxed": true,
            "screenWidth": 1920,
            "screenHeight": 1080,
            "image": [
                "mimeType": "image/jpeg",
                "dataUrl": "data:image/jpeg;base64,BBBB",
                "width": 1280,
                "height": 720
            ]
        ], fallbackPeer: "spark")
        XCTAssertTrue(parsed.ok)
        XCTAssertEqual(parsed.peer, "spark")
        XCTAssertTrue(parsed.sandboxed)
        XCTAssertEqual(parsed.imageBase64, "BBBB")

        let vm = HarnessViewModel(gateway: StubHarnessGateway())
        await vm.openRemoteComputer(peerName: "spark")
        XCTAssertEqual(vm.remoteComputerPeer, "spark")
        XCTAssertEqual(vm.remoteComputer?.backend, "docker-vnc")
        XCTAssertEqual(vm.remoteComputer?.imageBase64, "AAAA")
        vm.closeRemoteComputer()
        XCTAssertNil(vm.remoteComputerPeer)
    }

    func testWebModelRunnerStatusParsing() {
        let parsed = KompileHarnessGateway.parseWebModelRunnerStatus([
            "bundledWasmAvailable": true,
            "bundledWasmBytes": 2_370_381,
            "spirvInBrowserCompiler": true,
            "running": true,
            "url": "http://127.0.0.1:41234/",
            "port": 41234,
            "modelPath": "/models/qwen.sdz",
            "totalSdzModels": 1,
            "webReadyModels": 1,
            "models": [[
                "id": "qwen.sdz",
                "path": "/models/qwen.sdz",
                "hasWebPlan": true,
                "shaderFormat": "spirv",
                "sdnbShardCount": 1,
                "archiveBytes": 1_048_576
            ]]
        ])
        XCTAssertTrue(parsed.bundledWasmAvailable)
        XCTAssertEqual(parsed.bundledWasmBytes, 2_370_381)
        XCTAssertTrue(parsed.spirvInBrowserCompiler)
        XCTAssertTrue(parsed.running)
        XCTAssertEqual(parsed.port, 41234)
        XCTAssertEqual(parsed.models.count, 1)
        XCTAssertEqual(parsed.models.first?.shaderFormat, "spirv")
    }

    func testKourierSnapshotParsingTailscaleNormalizationAndNotificationPlanner() {
        XCTAssertEqual(
            KompileHarnessGateway.normalizePeerAddress(hostOrAddress: "fedora.tail883e56.ts.net"),
            "tls://fedora.tail883e56.ts.net:7337"
        )
        XCTAssertEqual(
            KompileHarnessGateway.normalizePeerAddress(hostOrAddress: "100.64.2.9:8443"),
            "tls://100.64.2.9:8443"
        )

        let snap = KompileHarnessGateway.parseKourierSnapshot([
            "connectedPeerCount": 1,
            "totalPeerCount": 1,
            "unreadCount": 2,
            "peers": [[
                "peer": "spark",
                "reachable": true,
                "address": "tls://spark.tail123.ts.net:7337",
                "blockedCount": 1
            ]],
            "inbox": [
                [
                    "id": "blocked:spark:s1",
                    "peer": "spark",
                    "kind": "BLOCKED_AGENT",
                    "priority": "URGENT",
                    "title": "Approve release",
                    "blockedReason": "Waiting for approval",
                    "triageState": "UNREAD",
                    "sessionId": "s1"
                ],
                [
                    "id": "concluded:spark:s0:2",
                    "peer": "spark",
                    "kind": "CONCLUDED_AGENT",
                    "priority": "NORMAL",
                    "title": "Old run",
                    "body": "Finished",
                    "triageState": "UNREAD"
                ]
            ]
        ])
        XCTAssertEqual(snap.connectedPeerCount, 1)
        XCTAssertEqual(snap.inbox.count, 2)

        let first = KourierNotificationPlanner.plan(snapshot: snap, alreadySeenIds: [], seeded: false)
        XCTAssertTrue(first.nowSeeded)
        XCTAssertEqual(first.notifications.count, 1)
        XCTAssertEqual(first.notifications.first?.id, "blocked:spark:s1")
        XCTAssertTrue(first.notifications.first?.urgent == true)

        let second = KourierNotificationPlanner.plan(snapshot: snap, alreadySeenIds: first.updatedSeenIds, seeded: true)
        XCTAssertTrue(second.notifications.isEmpty)
    }

    @MainActor
    func testProvidersConfigPeerModelDiscoveryAndResumeParsing() async {
        let providers = KompileHarnessGateway.parseProviders([
            "ok": true,
            "providers": [
                [
                    "id": "kompile-local",
                    "label": "On-Device Local Model (SDX)",
                    "kind": "local",
                    "supportsApiKey": false,
                    "interactiveLogin": false,
                    "connected": true,
                    "statusText": "On-device hardware-accelerated inference"
                ],
                [
                    "id": "kompile-peer",
                    "label": "Kompile Peer Models",
                    "kind": "peer",
                    "supportsApiKey": false,
                    "interactiveLogin": false,
                    "connected": true,
                    "statusText": "1 paired peer"
                ],
                [
                    "id": "openai",
                    "label": "OpenAI",
                    "kind": "cloud",
                    "supportsApiKey": true,
                    "interactiveLogin": true,
                    "connected": true,
                    "activeAccount": "work",
                    "credentials": [["name": "work"], ["name": "personal"]]
                ]
            ]
        ])
        XCTAssertEqual(providers.count, 3)
        XCTAssertEqual(providers[1].name, "kompile-peer")
        XCTAssertEqual(providers[1].displayName, "Kompile Peer Models")
        XCTAssertTrue(providers[1].hasCredentials)
        XCTAssertFalse(providers[1].supportsApiKey)
        XCTAssertEqual(providers[2].accounts, ["work", "personal"])

        let cfg = KompileHarnessGateway.parseActiveConfig([
            "ok": true,
            "config": [
                "provider": "kompile-peer",
                "model": "spark/Qwen2.5-7B",
                "thinking": "medium"
            ]
        ])
        XCTAssertEqual(cfg.provider, "kompile-peer")
        XCTAssertEqual(cfg.model, "spark/Qwen2.5-7B")
        XCTAssertFalse(cfg.isLocalRoute)
        XCTAssertTrue(cfg.isPeerRoute)

        let localCfg = KompileHarnessGateway.parseActiveConfig([
            "ok": true,
            "config": ["provider": "kompile-local", "model": ""]
        ])
        XCTAssertTrue(localCfg.isLocalRoute)

        let discovery = KompileHarnessGateway.parseModelDiscovery([
            "ok": true,
            "provider": "kompile-peer",
            "status": "SUCCESS",
            "message": "Found 1 peer model.",
            "models": [
                [
                    "id": "spark/Qwen2.5-7B",
                    "qualifiedId": "spark/Qwen2.5-7B",
                    "remoteModelId": "Qwen2.5-7B",
                    "name": "Qwen2.5-7B",
                    "peer": "spark",
                    "contextWindow": 32768,
                    "variants": ["off", "high"]
                ]
            ],
            "peerErrors": ["laptop: Remote local-model serving is disabled on this peer."]
        ])
        XCTAssertEqual(discovery.models.count, 1)
        XCTAssertEqual(discovery.models[0].id, "spark/Qwen2.5-7B")
        XCTAssertEqual(discovery.models[0].peer, "spark")
        XCTAssertEqual(discovery.models[0].name, "Qwen2.5-7B")
        XCTAssertEqual(discovery.peerErrors.count, 1)

        let stub = StubHarnessGateway()
        let vm = HarnessViewModel(gateway: stub)
        await vm.refreshPeerModels()
        XCTAssertEqual(vm.peerModels.count, 1)
        XCTAssertEqual(vm.peerModels[0].id, "workstation/Qwen2.5-7B")

        await vm.startPeerChat(model: vm.peerModels[0], startNewSession: true)
        XCTAssertEqual(vm.selectedTab, 0)
        XCTAssertEqual(vm.activeConfig.provider, "kompile-peer")
        XCTAssertEqual(vm.activeConfig.model, "workstation/Qwen2.5-7B")

        await vm.resumePeerChat(peer: "workstation", sessionId: "sess-1", source: "kompile")
        XCTAssertEqual(vm.selectedTab, 0)
        XCTAssertEqual(vm.activeSessionId, "resumed-sess-1")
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

    private var currentConfig = HarnessActiveConfig()

    func fetchProviders() async -> [HarnessProvider] { [] }
    func fetchActiveConfig() async -> HarnessActiveConfig { currentConfig }
    func setActiveRoute(provider: String, model: String, credentialName: String) async -> Result<Void, Error> {
        currentConfig = HarnessActiveConfig(provider: provider, model: model, credentialName: credentialName)
        return .success(())
    }
    func saveProviderCredential(provider: String, account: String, secret: String) async -> Result<Void, Error> { .success(()) }
    func deleteProviderAccount(provider: String, account: String) async -> Result<Void, Error> { .success(()) }
    func discoverModels(provider: String) async -> [HarnessModel] {
        if provider == "kompile-peer" {
            return [HarnessModel(id: "workstation/Qwen2.5-7B", name: "Qwen2.5-7B", contextWindow: 32768, peer: "workstation", remoteModelId: "Qwen2.5-7B")]
        }
        return []
    }
    func resumePeerChat(peerName: String, sessionId: String, source: String, forceNew: Bool) async -> Result<HarnessPeerChatResumeResponse, Error> {
        .success(HarnessPeerChatResumeResponse(
            peer: peerName,
            remoteSessionId: sessionId,
            localSessionId: "resumed-\(sessionId)",
            title: "Resumed \(sessionId)",
            source: source,
            turnsImported: 4,
            reused: false
        ))
    }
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
    func readSessionMessages(sessionId: String) async -> [HarnessChatTurnMessage] { [] }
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
    func peerComputerAction(peerName: String, subAction: String, extra: [String: Any]) async -> Result<HarnessPeerComputerResponse, Error> {
        .success(HarnessPeerComputerResponse(
            ok: true,
            peer: peerName,
            hostname: peerName,
            action: subAction,
            backend: "docker-vnc",
            available: true,
            sandboxed: true,
            screenWidth: 1920,
            screenHeight: 1080,
            detail: "ready",
            output: "ok",
            error: "",
            imageMimeType: "image/jpeg",
            imageDataUrl: "data:image/jpeg;base64,AAAA",
            imageWidth: 1280,
            imageHeight: 720
        ))
    }
    func fetchPeerChats(peerName: String, query: String, source: String, limit: Int) async -> Result<HarnessPeerChatsResponse, Error> {
        .success(HarnessPeerChatsResponse(
            peersQueried: ["workstation"],
            total: 1,
            count: 1,
            chats: [
                HarnessPeerChatSummary(
                    peer: "workstation",
                    sessionId: "sess-1",
                    source: "kompile",
                    sourceDisplayName: "Kompile",
                    title: "Kernel tuning",
                    agent: "codex",
                    messageCount: 3,
                    lastModifiedMillis: 1_766_399_000_000,
                    workingDirectory: "/home/user/kompile",
                    projectName: "kompile",
                    model: "gpt-5",
                    provider: "openai",
                    thinkingLevel: "high",
                    liveActive: true,
                    activeReason: "recently_updated"
                )
            ],
            peerErrors: []
        ))
    }
    func readPeerChat(peerName: String, sessionId: String, source: String, limit: Int, before: Int?) async -> Result<HarnessPeerChatTranscript, Error> {
        if before == 2 {
            return .success(HarnessPeerChatTranscript(
                peer: peerName,
                sessionId: sessionId,
                source: source,
                sourceDisplayName: "Kompile",
                title: "Kernel tuning",
                workingDirectory: "/home/user/kompile",
                projectName: "kompile",
                totalTurns: 3,
                startIndex: 0,
                hasMore: false,
                nextBefore: nil,
                externallyActive: true,
                activeReason: "recently_updated",
                route: "Kompile · openai / gpt-5",
                model: "gpt-5",
                provider: "openai",
                thinkingLevel: "high",
                turns: [
                    HarnessPeerChatTurn(id: "t-0", role: "user", content: "Earlier user turn", thinking: "", timestamp: "2026-12-22T09:59:00Z", streaming: false, toolUses: [])
                ]
            ))
        }
        return .success(HarnessPeerChatTranscript(
            peer: peerName,
            sessionId: sessionId,
            source: source,
            sourceDisplayName: "Kompile",
            title: "Kernel tuning",
            workingDirectory: "/home/user/kompile",
            projectName: "kompile",
            totalTurns: 3,
            startIndex: 2,
            hasMore: true,
            nextBefore: 2,
            externallyActive: true,
            activeReason: "recently_updated",
            route: "Kompile · openai / gpt-5",
            model: "gpt-5",
            provider: "openai",
            thinkingLevel: "high",
            turns: [
                HarnessPeerChatTurn(id: "t-1", role: "user", content: "Latest question", thinking: "", timestamp: "2026-12-22T10:00:00Z", streaming: false, toolUses: []),
                HarnessPeerChatTurn(id: "t-2", role: "assistant", content: "Latest answer", thinking: "Reasoning...", timestamp: "2026-12-22T10:00:05Z", streaming: false, toolUses: [])
            ]
        ))
    }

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
