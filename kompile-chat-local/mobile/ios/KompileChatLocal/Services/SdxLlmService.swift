import Foundation
import Combine
import Darwin
#if canImport(SdxLlm)
import SdxLlm
#endif

enum LocalInferenceStage: String, Equatable {
    case starting
    case modelLoad
    case dspCompile
    case planWarmup
    case prefill
    case decode
    case tool
    case finalizing

    var badge: String {
        switch self {
        case .starting: return "STARTING"
        case .modelLoad: return "MODEL LOAD"
        case .dspCompile: return "DSP COMPILE"
        case .planWarmup: return "PLAN WARMUP"
        case .prefill: return "PREFILL"
        case .decode: return "DECODING"
        case .tool: return "TOOL"
        case .finalizing: return "FINALIZING"
        }
    }
}

struct LocalInferenceLiveState: Equatable {
    var stage: LocalInferenceStage = .starting
    var title: String = "Preparing prompt…"
    var detail: String? = nil
    var promptTokens: Int? = nil
    var prefillCompletedTokens: Int? = nil
    var compiledShaders: Int = 0
    var cachedShaders: Int = 0
    var generatedChunks: Int = 0
    var streamingText: String = ""
    var startedAt: Date = Date()
    var firstTokenAt: Date? = nil
    var dspCompileElapsedMs: Int64 = 0
    var prefillElapsedMs: Int64 = 0
    var memorySummary: String? = nil
}

/// Swift wrapper for the SDX AOT C ABI v2. The same runtime now owns canonical SDZ
/// resolution, tokenizer-aware chat rendering, model loading, and generation.
final class SdxLlmService: ObservableObject {
    @Published var isAvailable = false
    @Published var isModelLoaded = false
    @Published var loadError: String?
    @Published private(set) var abiVersion: Int32 = 0
    @Published var liveState: LocalInferenceLiveState? = nil
    @Published private(set) var expertStreamSummary: String? = nil

    /// Flash MoE expert offloading mode for direct GGUF loads ("auto", "enabled", "disabled").
    var flashMoeOffloadMode: String = "auto"
    /// Optional explicit hot-cache budget in MiB when flashMoeOffloadMode == "enabled" (0 = auto).
    var flashMoeCacheBudgetMb: Int = 0

    #if canImport(SdxLlm)
    // Graal isolate handles are OS-thread-affine. A serial DispatchQueue is not enough:
    // GCD may move successive blocks between threads, so all native calls use one Thread.
    private let inferenceThread = SdxAffineExecutor(name: "ai.kompile.chat.local.sdx")
    private var runtime: OpaquePointer?
    private var modelHandle: OpaquePointer?
    private var livePhaseFileURL: URL?
    #endif

    init() {
        #if canImport(SdxLlm)
        createRuntime()
        #else
        loadError = "SdxLlm xcframework is not linked."
        #endif
    }

    deinit {
        unloadModel()
        destroyRuntime()
        #if canImport(SdxLlm)
        inferenceThread.stop()
        #endif
    }

    /// Resolve the selected target from a canonical complete SDZ. This delegates all
    /// archive bounds, hash, containment and complete-text-asset checks to SdxModelCache.
    func resolveModelBundle(
        sourcePath: String,
        targetProfile: String,
        cacheDirectory: String
    ) async throws -> SdxResolvedModelBundle {
        #if canImport(SdxLlm)
        return try await withCheckedThrowingContinuation { continuation in
            inferenceThread.async { [weak self] in
                guard let self, let rt = self.runtime else {
                    continuation.resume(
                        throwing: SdxServiceError.unavailable(
                            "SDX runtime is not ready. Check the import log and runtime build."
                        )
                    )
                    return
                }
                var out: UnsafeMutablePointer<CChar>?
                let status = sdxLlmResolveModelBundle(
                    rt,
                    sourcePath,
                    targetProfile,
                    cacheDirectory,
                    &out
                )
                guard status == SDX_LLM_STATUS_OK, let pointer = out else {
                    if let pointer = out { sdxLlmFree(rt, pointer) }
                    continuation.resume(
                        throwing: SdxServiceError.operation(self.lastError(rt: rt))
                    )
                    return
                }
                let data = Data(String(cString: pointer).utf8)
                sdxLlmFree(rt, pointer)
                do {
                    let resolved = try JSONDecoder().decode(
                        SdxResolvedModelBundle.self,
                        from: data
                    )
                    guard resolved.schema == "sdx-resolved-text-model-v1" else {
                        throw SdxServiceError.operation(
                            "The runtime returned an unsupported model-bundle schema."
                        )
                    }
                    continuation.resume(returning: resolved)
                } catch {
                    continuation.resume(
                        throwing: SdxServiceError.operation(
                            "The runtime returned invalid model-bundle metadata: \(error.localizedDescription)"
                        )
                    )
                }
            }
        }
        #else
        throw SdxServiceError.unavailable(
            "Canonical SDZ import requires the SDX AOT ABI v2 xcframework."
        )
        #endif
    }

    /// Load one complete local model bundle. Canonical SDZ imports execute the resolver's
    /// immutable bundle through SdxRuntime/SdxTextSession; advanced loose GGUF/GGML imports
    /// retain the explicit legacy importer path. Both use the same tokenizer-owned template.
    func loadModel(bundle: LocalModelBundle) async {
        #if canImport(SdxLlm)
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            inferenceThread.async { [weak self] in
                guard let self else {
                    continuation.resume()
                    return
                }
                guard let rt = self.runtime else {
                    DispatchQueue.main.async {
                        self.isModelLoaded = false
                        self.loadError = "SDX runtime is not initialised."
                        continuation.resume()
                    }
                    return
                }
                guard !bundle.tokenizerPath
                    .trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                    DispatchQueue.main.async {
                        self.isModelLoaded = false
                        self.loadError = "tokenizer.json is required for local chat."
                        continuation.resume()
                    }
                    return
                }

                if let existing = self.modelHandle {
                    sdxLlmUnloadModel(rt, existing)
                    self.modelHandle = nil
                }

                let loadStartedAt = Date()
                DispatchQueue.main.async {
                    self.liveState = LocalInferenceLiveState(
                        stage: .modelLoad,
                        title: "Loading model weights & runtime…",
                        detail: "Opening canonical SDZ and initializing Metal buffers",
                        startedAt: loadStartedAt,
                        memorySummary: Self.currentPhysicalMemorySummary()
                    )
                }
                let loadPoller = self.startLivePhasePoller(turnStartedAt: loadStartedAt)
                defer {
                    loadPoller?.cancel()
                    DispatchQueue.main.async {
                        if self.liveState?.stage == .modelLoad {
                            self.liveState = nil
                        }
                    }
                }

                let handle: OpaquePointer?
                switch bundle.sourceKind {
                case .canonicalSdz:
                    do {
                        let cache = try self.deviceCompilationCacheDirectory()
                        let kvCache = try self.kvPrefixCacheDirectory()
                        let fingerprint = "target=\(bundle.targetProfile)|bundle=\(bundle.modelPath)"
                        let data = try JSONSerialization.data(
                            withJSONObject: [
                                "deviceCompilationCacheDirectory": cache.path,
                                "prefixCacheDiskEnabled": true,
                                "prefixCacheDiskDir": kvCache.path,
                                "prefixCacheDiskMaxBytes": 512 * 1024 * 1024,
                                "prefixCacheDiskMinTokens": 64,
                                "prefixCacheModelFingerprint": fingerprint
                            ],
                            options: []
                        )
                        guard let options = String(data: data, encoding: .utf8) else {
                            throw SdxServiceError.operation(
                                "Could not encode the SDX device compilation cache path."
                            )
                        }
                        handle = sdxLlmLoadCompiledModel(
                            rt,
                            bundle.modelPath,
                            bundle.tokenizerPath,
                            bundle.targetProfile,
                            options
                        )
                    } catch {
                        DispatchQueue.main.async {
                            self.isModelLoaded = false
                            self.loadError =
                                "Could not prepare the SDX device cache: \(error.localizedDescription)"
                            continuation.resume()
                        }
                        return
                    }
                case .manualComponents:
                    let manualOptions = self.buildManualLoadOptionsJson(modelPath: bundle.modelPath)
                    handle = sdxLlmLoadModel(
                        rt,
                        bundle.modelPath,
                        bundle.tokenizerPath,
                        manualOptions
                    )
                }

                let error = handle == nil ? self.lastError(rt: rt) : nil
                let moeSummary = handle.flatMap { self.queryExpertStreamSummary(rt: rt, model: $0) }
                self.modelHandle = handle
                DispatchQueue.main.async {
                    self.isModelLoaded = handle != nil
                    self.loadError = error
                    self.expertStreamSummary = moeSummary
                    continuation.resume()
                }
            }
        }
        #else
        await MainActor.run {
            self.isModelLoaded = false
            self.loadError = "SdxLlm xcframework is not linked."
        }
        #endif
    }

    func unloadModel() {
        #if canImport(SdxLlm)
        inferenceThread.sync { [weak self] in
            guard let self,
                  let rt = self.runtime,
                  let model = self.modelHandle else {
                return
            }
            sdxLlmUnloadModel(rt, model)
            self.modelHandle = nil
            DispatchQueue.main.async { self.isModelLoaded = false }
        }
        #endif
    }

    /// Run one model-owned structured chat turn.
    func generateChat(
        messages: [ChatMessage],
        toolsJson: String,
        toolChoice: ChatToolChoice,
        options: GenOptions
    ) async throws -> StructuredChatResponse {
        #if canImport(SdxLlm)
        let toolsData = Data(toolsJson.utf8)
        guard let tools = try JSONSerialization.jsonObject(with: toolsData) as? [[String: Any]] else {
            throw SdxServiceError.operation("Graph tool catalog must be a JSON array.")
        }
        let encodedMessages: [[String: Any]] = try messages.map { message in
            var value: [String: Any] = [
                "role": message.role.rawValue,
                "content": message.content
            ]
            if let callsJson = message.toolCallsJson {
                guard let calls = try JSONSerialization.jsonObject(
                    with: Data(callsJson.utf8)
                ) as? [[String: Any]] else {
                    throw SdxServiceError.operation(
                        "Assistant tool-call history is not a JSON array."
                    )
                }
                value["tool_calls"] = calls
            }
            if let id = message.toolCallId { value["tool_call_id"] = id }
            if let name = message.toolName { value["name"] = name }
            return value
        }
        let request: [String: Any] = [
            "messages": encodedMessages,
            "tools": toolChoice == .none ? [] : tools,
            "tool_choice": toolChoice.rawValue,
            "add_generation_prompt": true
        ]
        let requestData = try JSONSerialization.data(withJSONObject: request)
        guard let requestJson = String(data: requestData, encoding: .utf8) else {
            throw SdxServiceError.operation("Could not encode structured chat request.")
        }

        let turnStartedAt = Date()
        return try await withCheckedThrowingContinuation { continuation in
            inferenceThread.async { [weak self] in
                guard let self,
                      let rt = self.runtime,
                      let model = self.modelHandle else {
                    continuation.resume(
                        throwing: SdxServiceError.unavailable("Model is not loaded.")
                    )
                    return
                }

                self.resetLivePhaseFile()
                DispatchQueue.main.async {
                    self.liveState = LocalInferenceLiveState(
                        stage: .prefill,
                        title: "Preparing prompt…",
                        detail: "Rendering chat template",
                        startedAt: turnStartedAt,
                        memorySummary: Self.currentPhysicalMemorySummary()
                    )
                }
                let poller = self.startLivePhasePoller(turnStartedAt: turnStartedAt)
                defer {
                    poller?.cancel()
                    SdxStreamingBridge.clear()
                    DispatchQueue.main.async {
                        self.liveState = nil
                    }
                }

                // 1. Render chat template via tokenizer-owned protocol.
                var promptPtr: UnsafeMutablePointer<CChar>?
                let renderStatus = sdxLlmRenderChatPrompt(rt, model, requestJson, 1, &promptPtr)
                guard renderStatus == SDX_LLM_STATUS_OK, let renderedPtr = promptPtr else {
                    if let p = promptPtr { sdxLlmFree(rt, p) }
                    continuation.resume(
                        throwing: SdxServiceError.operation(self.lastError(rt: rt))
                    )
                    return
                }
                let renderedPrompt = String(cString: renderedPtr)
                sdxLlmFree(rt, renderedPtr)

                // 2. Count exact prompt tokens for live prefill display.
                var idsPtr: UnsafeMutablePointer<Int32>?
                var tokenCount: Int32 = 0
                let tokStatus = sdxLlmTokenize(rt, model, renderedPrompt, 0, &idsPtr, &tokenCount)
                if let ids = idsPtr { sdxLlmFree(rt, ids) }
                let promptTokens: Int? = (tokStatus == SDX_LLM_STATUS_OK && tokenCount > 0) ? Int(tokenCount) : nil
                DispatchQueue.main.async {
                    var next = self.liveState ?? LocalInferenceLiveState(startedAt: turnStartedAt)
                    next.stage = .prefill
                    next.promptTokens = promptTokens
                    next.title = promptTokens.map { "Prefill (\($0) tokens)…" } ?? "Prefill…"
                    next.detail = "Evaluating prompt tokens into KV cache"
                    self.liveState = next
                }

                // 3. Stream generation chunks live so iOS differentiates DSP compile, prefill, and decode.
                let mergedOptionsJson = Self.mergeRenderedChatPromptMode(into: options.toOptionsJson())
                SdxStreamingBridge.install { [weak self] chunk in
                    guard let self, !chunk.isEmpty else { return }
                    let now = Date()
                    DispatchQueue.main.async {
                        var next = self.liveState ?? LocalInferenceLiveState(startedAt: turnStartedAt)
                        next.stage = .decode
                        next.title = "Decoding response…"
                        next.detail = nil
                        if next.firstTokenAt == nil {
                            next.firstTokenAt = now
                        }
                        next.generatedChunks += 1
                        next.streamingText.append(chunk)
                        self.liveState = next
                    }
                }

                var rawOut: UnsafeMutablePointer<CChar>?
                let genStatus = sdxLlmGenerateStreaming(
                    rt,
                    model,
                    renderedPrompt,
                    mergedOptionsJson,
                    SdxStreamingBridge.cOnChunk,
                    SdxStreamingBridge.cShouldCancel,
                    &rawOut
                )
                guard genStatus == SDX_LLM_STATUS_OK, let rawPointer = rawOut else {
                    if let rawPointer = rawOut { sdxLlmFree(rt, rawPointer) }
                    continuation.resume(
                        throwing: SdxServiceError.operation(self.lastError(rt: rt))
                    )
                    return
                }
                let rawText = String(cString: rawPointer)
                sdxLlmFree(rt, rawPointer)

                // 4. Parse structured chat response (tool calls / reasoning / content).
                DispatchQueue.main.async {
                    var next = self.liveState ?? LocalInferenceLiveState(startedAt: turnStartedAt)
                    next.stage = .finalizing
                    next.title = "Finalizing reply…"
                    self.liveState = next
                }
                var parsedOut: UnsafeMutablePointer<CChar>?
                let parseStatus = sdxLlmParseChatResult(
                    rt,
                    model,
                    requestJson,
                    rawText,
                    &parsedOut
                )
                guard parseStatus == SDX_LLM_STATUS_OK, let pointer = parsedOut else {
                    if let pointer = parsedOut { sdxLlmFree(rt, pointer) }
                    continuation.resume(
                        throwing: SdxServiceError.operation(self.lastError(rt: rt))
                    )
                    return
                }
                let structuredJson = String(cString: pointer)
                sdxLlmFree(rt, pointer)
                do {
                    continuation.resume(
                        returning: try StructuredChatResponse.decode(structuredJson)
                    )
                } catch {
                    continuation.resume(
                        throwing: SdxServiceError.operation(error.localizedDescription)
                    )
                }
            }
        }
        #else
        throw SdxServiceError.unavailable("SdxLlm xcframework is not linked.")
        #endif
    }

    /// Render conversation history with the tokenizer-owned chat template.
    func renderChatPrompt(messages: [ChatMessage]) async throws -> String {
        #if canImport(SdxLlm)
        let payload: [[String: String]] = messages.map { message in
            [
                "role": message.role.rawValue,
                "content": message.content
            ]
        }
        let data = try JSONSerialization.data(withJSONObject: payload, options: [])
        guard let json = String(data: data, encoding: .utf8) else {
            throw SdxServiceError.operation("Could not encode chat messages.")
        }

        return try await withCheckedThrowingContinuation { continuation in
            inferenceThread.async { [weak self] in
                guard let self,
                      let rt = self.runtime,
                      let model = self.modelHandle else {
                    continuation.resume(
                        throwing: SdxServiceError.unavailable("Model is not loaded.")
                    )
                    return
                }
                var out: UnsafeMutablePointer<CChar>?
                let status = sdxLlmRenderChatPrompt(rt, model, json, 1, &out)
                guard status == SDX_LLM_STATUS_OK, let pointer = out else {
                    if let pointer = out { sdxLlmFree(rt, pointer) }
                    continuation.resume(
                        throwing: SdxServiceError.operation(self.lastError(rt: rt))
                    )
                    return
                }
                let prompt = String(cString: pointer)
                sdxLlmFree(rt, pointer)
                continuation.resume(returning: prompt)
            }
        }
        #else
        throw SdxServiceError.unavailable("SdxLlm xcframework is not linked.")
        #endif
    }

    func generate(prompt: String, options: GenOptions) async -> String {
        #if canImport(SdxLlm)
        return await withCheckedContinuation { continuation in
            inferenceThread.async { [weak self] in
                guard let self,
                      let rt = self.runtime,
                      let model = self.modelHandle else {
                    continuation.resume(returning: "[SdxError] Model not loaded")
                    return
                }
                var out: UnsafeMutablePointer<CChar>?
                let status = sdxLlmGenerate(
                    rt,
                    model,
                    prompt,
                    options.toOptionsJson(),
                    &out
                )
                if status == SDX_LLM_STATUS_OK, let pointer = out {
                    let text = String(cString: pointer)
                    sdxLlmFree(rt, pointer)
                    continuation.resume(returning: text)
                } else {
                    let error = self.lastError(rt: rt)
                    if let pointer = out { sdxLlmFree(rt, pointer) }
                    continuation.resume(returning: "[SdxError] \(error)")
                }
            }
        }
        #else
        return "[SdxError] SdxLlm xcframework is not linked"
        #endif
    }

    private func createRuntime() {
        #if canImport(SdxLlm)
        inferenceThread.async { [weak self] in
            guard let self else { return }
            if let phaseURL = try? self.prepareLivePhaseFileURL() {
                self.livePhaseFileURL = phaseURL
                setenv("ND4J_SDX_LIVE_PHASE_FILE", phaseURL.path, 1)
            }
            guard let rt = sdxLlmCreateRuntime() else {
                DispatchQueue.main.async {
                    self.isAvailable = false
                    self.loadError = "sdxLlmCreateRuntime() returned NULL."
                }
                return
            }
            let version = Int32(sdxLlmAbiVersion(rt))
            guard version >= 2 else {
                sdxLlmDestroyRuntime(rt)
                DispatchQueue.main.async {
                    self.abiVersion = version
                    self.isAvailable = false
                    self.loadError =
                        "SDX AOT ABI v2 is required for canonical SDZ import and tokenizer chat templates; linked runtime reports v\(version)."
                }
                return
            }
            self.runtime = rt
            DispatchQueue.main.async {
                self.abiVersion = version
                self.isAvailable = true
                self.loadError = nil
            }
        }
        #endif
    }

    func cancelActiveGeneration() {
        #if canImport(SdxLlm)
        SdxStreamingBridge.requestCancel()
        #endif
    }

    private func destroyRuntime() {
        #if canImport(SdxLlm)
        inferenceThread.sync { [weak self] in
            guard let self, let rt = self.runtime else { return }
            sdxLlmDestroyRuntime(rt)
            self.runtime = nil
        }
        #endif
    }

    static func currentPhysicalMemorySummary() -> String? {
        var info = task_vm_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<integer_t>.size)
        let result: kern_return_t = withUnsafeMutablePointer(to: &info) { ptr in
            ptr.withMemoryRebound(to: integer_t.self, capacity: Int(count)) { intPtr in
                task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), intPtr, &count)
            }
        }
        guard result == KERN_SUCCESS, info.phys_footprint > 0 else { return nil }
        let mb = Double(info.phys_footprint) / (1024.0 * 1024.0)
        if mb >= 1024.0 {
            return String(format: "Mem %.2f GB", mb / 1024.0)
        }
        return String(format: "Mem %.0f MB", mb)
    }

    #if canImport(SdxLlm)
    private func buildManualLoadOptionsJson(modelPath: String) -> String? {
        var root: [String: Any] = [:]
        if let kvCache = try? self.kvPrefixCacheDirectory() {
            root["prefixCacheEnabled"] = true
            root["prefixCacheDiskEnabled"] = true
            root["prefixCacheDiskDir"] = kvCache.path
            root["prefixCacheDiskMaxBytes"] = 512 * 1024 * 1024
            root["prefixCacheDiskMinTokens"] = 64
            root["prefixCacheModelFingerprint"] = "manual|model=\(modelPath)"
        }

        let mode = self.flashMoeOffloadMode.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if mode == "disabled" || mode == "off" || mode == "false" {
            root["ssdExpertOffload"] = false
        } else {
            var ssd: [String: Any] = [
                "auto": true,
                "tierMode": "UNIFIED_2TIER",
                "hostCacheBytes": 0,
                "useODirect": true,
                "apstKeepAlive": false,
                "widePrefillEnabled": true,
                "widePrefillMaxChunkSize": 2048
            ]
            if let histDir = try? self.expertHistogramDirectory() {
                let modelName = URL(fileURLWithPath: modelPath).lastPathComponent
                ssd["histogramPath"] = histDir.appendingPathComponent("\(modelName).expert-histogram").path
                ssd["autoHistogram"] = true
            }
            if mode == "enabled" || mode == "on" || mode == "true" {
                ssd["enabled"] = true
                let budgetBytes: Int64
                if self.flashMoeCacheBudgetMb > 0 {
                    budgetBytes = Int64(self.flashMoeCacheBudgetMb) * 1024 * 1024
                } else {
                    let avail = Int64(os_proc_available_memory())
                    let fallback = Int64(ProcessInfo.processInfo.physicalMemory / 3)
                    let base = avail > 0 ? avail : fallback
                    let target = (base * 45) / 100
                    budgetBytes = min(max(target, 256 * 1024 * 1024), 2 * 1024 * 1024 * 1024)
                }
                ssd["deviceCacheBytes"] = budgetBytes
            } else {
                ssd["memoryFraction"] = 0.55
            }
            root["ssdExpertOffload"] = ssd
        }

        guard let data = try? JSONSerialization.data(withJSONObject: root, options: []) else {
            return nil
        }
        return String(data: data, encoding: .utf8)
    }

    private func expertHistogramDirectory() throws -> URL {
        let caches = try FileManager.default.url(
            for: .cachesDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: true
        )
        let dir = caches.appendingPathComponent("SDXExpertHistograms", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    private func queryExpertStreamSummary(rt: OpaquePointer, model: OpaquePointer) -> String? {
        var out: UnsafeMutablePointer<CChar>?
        guard sdxLlmInfoJson(rt, model, &out) == SDX_LLM_STATUS_OK, let ptr = out else {
            if let ptr = out { sdxLlmFree(rt, ptr) }
            return nil
        }
        let jsonString = String(cString: ptr)
        sdxLlmFree(rt, ptr)
        guard let data = jsonString.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let stats = obj["expertStreamStats"] as? [String: Any] else {
            return nil
        }
        let io = stats["ioBackend"] as? String ?? "parallel_pread"
        let poolMb = (stats["devicePoolBytes"] as? NSNumber)?.doubleValue ?? 0.0
        let slots = (stats["activeDeviceSlots"] as? NSNumber)?.intValue ?? 0
        let hitRate = ((stats["tier0HitRate"] as? NSNumber)?.doubleValue ?? 0.0) * 100.0
        return String(format: "%@ · %.0f MB (%d slots) · %.0f%% hit", io, poolMb / (1024.0 * 1024.0), slots, hitRate)
    }

    private func prepareLivePhaseFileURL() throws -> URL {
        let caches = try FileManager.default.url(
            for: .cachesDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: true
        )
        let dir = caches.appendingPathComponent("SDXDiagnostics", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir.appendingPathComponent("live-phase.json")
    }

    private func resetLivePhaseFile() {
        guard let url = livePhaseFileURL else { return }
        try? FileManager.default.removeItem(at: url)
    }

    private static func mergeRenderedChatPromptMode(into optionsJson: String) -> String {
        guard let data = optionsJson.data(using: .utf8),
              var dict = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return "{\"promptMode\":\"rendered_chat\"}"
        }
        dict["promptMode"] = "rendered_chat"
        guard let encoded = try? JSONSerialization.data(withJSONObject: dict),
              let str = String(data: encoded, encoding: .utf8) else {
            return optionsJson
        }
        return str
    }

    private func startLivePhasePoller(turnStartedAt: Date) -> DispatchSourceTimer? {
        let queue = DispatchQueue(label: "ai.kompile.chat.local.sdx.phase-poll", qos: .utility)
        let timer = DispatchSource.makeTimerSource(queue: queue)
        var lastTick = Date()
        var tickCount = 0
        var lastMem: String? = Self.currentPhysicalMemorySummary()
        timer.schedule(deadline: .now() + .milliseconds(400), repeating: .milliseconds(750))
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            let now = Date()
            let deltaMs = Int64(max(0.0, min(5.0, now.timeIntervalSince(lastTick))) * 1000.0)
            lastTick = now
            if tickCount % 3 == 0 {
                lastMem = Self.currentPhysicalMemorySummary()
            }
            tickCount += 1
            let parsed = self.readLivePhaseFile(since: turnStartedAt)
            DispatchQueue.main.async {
                guard var current = self.liveState else { return }
                if let mem = lastMem {
                    current.memorySummary = mem
                }
                if current.streamingText.isEmpty, let parsed {
                    current.stage = parsed.stage
                    current.title = parsed.title
                    current.detail = parsed.detail
                    if let pt = parsed.promptTokens { current.promptTokens = pt }
                    if let pd = parsed.prefillCompletedTokens { current.prefillCompletedTokens = pd }
                    current.compiledShaders = max(current.compiledShaders, parsed.compiledShaders)
                    current.cachedShaders = max(current.cachedShaders, parsed.cachedShaders)
                }
                if current.streamingText.isEmpty {
                    switch current.stage {
                    case .dspCompile, .planWarmup:
                        current.dspCompileElapsedMs += deltaMs
                    case .prefill:
                        current.prefillElapsedMs += deltaMs
                    default:
                        break
                    }
                }
                self.liveState = current
            }
        }
        timer.resume()
        return timer
    }

    private struct ParsedNativePhase {
        let stage: LocalInferenceStage
        let title: String
        let detail: String?
        let promptTokens: Int?
        let prefillCompletedTokens: Int?
        let compiledShaders: Int
        let cachedShaders: Int
    }

    private func readLivePhaseFile(since turnStartedAt: Date) -> ParsedNativePhase? {
        guard let url = livePhaseFileURL,
              let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let mtime = attrs[.modificationDate] as? Date,
              mtime >= turnStartedAt.addingTimeInterval(-1.5),
              let data = try? Data(contentsOf: url),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let phase = (obj["phase"] as? String)?.lowercased() else {
            return nil
        }
        if phase == "idle" || phase == "complete" { return nil }
        let detail = (obj["detail"] as? String)?.isEmpty == false ? (obj["detail"] as? String) : nil
        let promptTokens = (obj["prompt_tokens"] as? Int).flatMap { $0 > 0 ? $0 : nil }
        let prefillDone = (obj["prefill_done"] as? Int).flatMap { $0 >= 0 ? $0 : nil }
        let compiled = max(0, obj["compiled"] as? Int ?? 0)
        let cached = max(0, obj["cached"] as? Int ?? 0)
        let pass = max(0, obj["pass"] as? Int ?? 0)
        let totalPasses = max(0, obj["total_passes"] as? Int ?? 0)

        switch phase {
        case "model_load", "loading_model":
            return ParsedNativePhase(
                stage: .modelLoad,
                title: "Loading model weights & runtime…",
                detail: detail ?? "Opening canonical SDZ and initializing Metal buffers",
                promptTokens: nil,
                prefillCompletedTokens: nil,
                compiledShaders: 0,
                cachedShaders: 0
            )
        case "dsp_compile", "compile", "shader_compile":
            var counts: [String] = []
            if compiled > 0 { counts.append("\(compiled) compiled") }
            if cached > 0 { counts.append("\(cached) cached") }
            let suffix = counts.isEmpty ? "" : " (\(counts.joined(separator: ", ")))"
            return ParsedNativePhase(
                stage: .dspCompile,
                title: "Compiling DSP / shaders\(suffix)…",
                detail: detail ?? "Building Metal / SDX device pipelines",
                promptTokens: promptTokens,
                prefillCompletedTokens: nil,
                compiledShaders: compiled,
                cachedShaders: cached
            )
        case "plan_warmup", "warmup", "convergence":
            let passText = (pass > 0 && totalPasses > 0) ? " (pass \(pass)/\(totalPasses))" : ""
            return ParsedNativePhase(
                stage: .planWarmup,
                title: "Warming up decode plan\(passText)…",
                detail: detail ?? "Freezing shapes and capturing Metal replay graph",
                promptTokens: promptTokens,
                prefillCompletedTokens: nil,
                compiledShaders: compiled,
                cachedShaders: cached
            )
        case "prefill":
            let progress: String
            if let done = prefillDone, done > 0, let total = promptTokens {
                progress = " (\(done)/\(total) tokens)"
            } else if let total = promptTokens {
                progress = " (\(total) tokens)"
            } else {
                progress = ""
            }
            return ParsedNativePhase(
                stage: .prefill,
                title: "Prefill\(progress)…",
                detail: detail ?? "Evaluating prompt tokens before first output token",
                promptTokens: promptTokens,
                prefillCompletedTokens: prefillDone,
                compiledShaders: compiled,
                cachedShaders: cached
            )
        case "decode", "native_decode", "decoding":
            let emitted = max(0, obj["emitted_tokens"] as? Int ?? 0)
            let suffix = emitted > 0 ? " (\(emitted) tokens)" : ""
            return ParsedNativePhase(
                stage: .decode,
                title: "Decoding response\(suffix)…",
                detail: detail ?? "Generating tokens on Metal",
                promptTokens: promptTokens,
                prefillCompletedTokens: prefillDone,
                compiledShaders: compiled,
                cachedShaders: cached
            )
        default:
            return nil
        }
    }

    private func deviceCompilationCacheDirectory() throws -> URL {
        let caches = try FileManager.default.url(
            for: .cachesDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: true
        )
        let directory = caches.appendingPathComponent(
            "SDXDeviceCompilation",
            isDirectory: true
        )
        try FileManager.default.createDirectory(
            at: directory,
            withIntermediateDirectories: true
        )
        return directory
    }

    private func kvPrefixCacheDirectory() throws -> URL {
        let caches = try FileManager.default.url(
            for: .cachesDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: true
        )
        let directory = caches.appendingPathComponent(
            "SDXKvPrefixCache",
            isDirectory: true
        )
        try FileManager.default.createDirectory(
            at: directory,
            withIntermediateDirectories: true
        )
        return directory
    }

    private func lastError(rt: OpaquePointer) -> String {
        var buffer = [CChar](repeating: 0, count: 1024)
        sdxLlmGetLastError(rt, &buffer, Int32(buffer.count))
        let result = String(cString: buffer)
        return result.isEmpty ? "Unknown SDX runtime error." : result
    }
    #endif
}

#if canImport(SdxLlm)
private enum SdxStreamingBridge {
    private static let lock = NSLock()
    private static var chunkHandler: ((String) -> Void)?
    private static var cancelRequested = false

    static func install(onChunk: @escaping (String) -> Void) {
        lock.lock()
        chunkHandler = onChunk
        cancelRequested = false
        lock.unlock()
    }

    static func requestCancel() {
        lock.lock()
        cancelRequested = true
        lock.unlock()
    }

    static func clear() {
        lock.lock()
        chunkHandler = nil
        cancelRequested = false
        lock.unlock()
    }

    static let cOnChunk: @convention(c) (UnsafePointer<CChar>?) -> Void = { ptr in
        guard let ptr else { return }
        let chunk = String(cString: ptr)
        lock.lock()
        let handler = chunkHandler
        lock.unlock()
        handler?(chunk)
    }

    static let cShouldCancel: @convention(c) () -> Int32 = {
        lock.lock()
        let cancelled = cancelRequested
        lock.unlock()
        return cancelled ? 1 : 0
    }
}
#endif

/// Minimal single-thread executor for Graal isolate C APIs. It intentionally drains work on
/// one long-lived Foundation Thread instead of relying on a merely serial GCD queue.
private final class SdxAffineExecutor {
    private let condition = NSCondition()
    private var pending: [() -> Void] = []
    private var stopping = false
    private var worker: Thread!

    init(name: String) {
        worker = Thread { [weak self] in
            self?.drain()
        }
        worker.name = name
        worker.qualityOfService = .userInitiated
        worker.start()
    }

    func async(_ work: @escaping () -> Void) {
        condition.lock()
        guard !stopping else {
            condition.unlock()
            return
        }
        pending.append(work)
        condition.signal()
        condition.unlock()
    }

    func sync(_ work: @escaping () -> Void) {
        if Thread.current === worker {
            work()
            return
        }
        let completion = DispatchSemaphore(value: 0)
        async {
            work()
            completion.signal()
        }
        completion.wait()
    }

    func stop() {
        condition.lock()
        stopping = true
        condition.broadcast()
        condition.unlock()
    }

    private func drain() {
        while true {
            condition.lock()
            while pending.isEmpty && !stopping {
                condition.wait()
            }
            if stopping && pending.isEmpty {
                condition.unlock()
                return
            }
            let work = pending.removeFirst()
            condition.unlock()
            autoreleasepool {
                work()
            }
        }
    }
}

enum ChatToolChoice: String {
    case auto
    case required
    case none
}

enum SdxServiceError: LocalizedError {
    case unavailable(String)
    case operation(String)

    var errorDescription: String? {
        switch self {
        case .unavailable(let message), .operation(let message):
            return message
        }
    }
}
