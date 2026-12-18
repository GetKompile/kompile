import Foundation
import Combine
#if canImport(KompileReasoning)
import KompileReasoning
#endif

/// Wraps the kompile_reasoning C library (kgr_* ABI).
///
/// Threading contract (from kompile_reasoning.h):
///   - ONE kgr_thread_t* per OS thread.  NOT shareable across threads.
///   - ALL kgr_* calls dispatched on a single dedicated serial DispatchQueue.
///   - kgr_free() called for EVERY char* returned by kgr_tools() / kgr_dispatch().
///   - kgr_tear_down_isolate() called in deinit.
///
/// When the KompileReasoning xcframework is absent the service degrades
/// gracefully: isAvailable == false, all dispatch calls return an error JSON.
/// Process-wide singleton holder for the `-H:-SpawnIsolates` GraalVM `kgr_*` isolate.
private final class SharedKgrIsolate {
    static let shared = SharedKgrIsolate()

    let executor = KompileHarnessAffineExecutor(name: "ai.kompile.chat.local.kgr")
    #if canImport(KompileReasoning)
    var thread: OpaquePointer?

    func ensureThreadLocked() -> OpaquePointer? {
        if let existing = thread {
            return existing
        }
        let created = kgr_create_isolate()
        thread = created
        return created
    }
    #endif
}

final class GraphReasoningService: ObservableObject {

    // MARK: - Published state

    @Published var isAvailable: Bool = false
    @Published var isLoaded: Bool = false
    @Published var loadError: String? = nil
    /// Short OVERVIEW summary fetched on graph load (nil until a graph is open).
    @Published var overviewSummary: String? = nil

    // MARK: - Private C-bridge state

    /// All kgr_* calls share one process-wide thread-affine OS thread and isolate.
    private let shared = SharedKgrIsolate.shared

    #if canImport(KompileReasoning)
    /// Open session handle; 0 means no session.
    private var sessionId: Int64 = 0
    #endif

    // MARK: - Init / deinit

    init() {
        #if canImport(KompileReasoning)
        isAvailable = true
        #else
        isAvailable = false
        #endif
    }

    deinit {
        tearDown()
    }

    // MARK: - Lifecycle

    /// Create the GraalVM isolate.  Must be called once before any other method.
    /// Safe to call multiple times — reuses the single process-wide isolate.
    func initialise() {
        #if canImport(KompileReasoning)
        shared.executor.async { [weak self] in
            guard let self = self else { return }
            let thread = self.shared.ensureThreadLocked()
            DispatchQueue.main.async {
                if thread == nil {
                    self.isAvailable = false
                    self.loadError = "kgr_create_isolate() returned NULL"
                }
            }
        }
        #endif
    }

    /// Return the ABI version reported by the linked `KompileReasoning` isolate (0 if unlinked).
    func abiVersion() -> Int32 {
        #if canImport(KompileReasoning)
        return shared.executor.sync { [shared] in
            guard let thread = shared.ensureThreadLocked() else { return 0 }
            return kgr_abi_version(thread)
        }
        #else
        return 0
        #endif
    }

    /// Open a .kgraph file.  Publishes isLoaded and fetches an OVERVIEW summary.
    /// - Parameter path: Absolute filesystem path to the .kgraph file.
    func openGraph(at path: String) {
        #if canImport(KompileReasoning)
        shared.executor.async { [weak self] in
            guard let self = self else { return }
            guard let thread = self.shared.ensureThreadLocked() else {
                DispatchQueue.main.async { self.loadError = "Isolate not initialised" }
                return
            }
            let sid = kgr_open(thread, path)
            if sid == 0 {
                DispatchQueue.main.async {
                    self.loadError = "kgr_open() failed for path: \(path)"
                    self.isLoaded = false
                }
                return
            }
            self.sessionId = sid
            DispatchQueue.main.async { self.isLoaded = true }

            // Fetch OVERVIEW summary right after opening
            let result = kgr_dispatch(thread, sid, "graph_reasoning_query", "{\"operation\":\"OVERVIEW\"}")
            var overviewStr: String? = nil
            if let result = result {
                overviewStr = String(cString: result)
                kgr_free(thread, result)
            }
            DispatchQueue.main.async { self.overviewSummary = overviewStr }
        }
        #else
        DispatchQueue.main.async {
            self.loadError = "KompileReasoning library not available on this build"
        }
        #endif
    }

    /// Close the current session.
    func closeGraph() {
        #if canImport(KompileReasoning)
        shared.executor.async { [weak self] in
            guard let self = self, let thread = self.shared.thread, self.sessionId != 0 else { return }
            kgr_close(thread, self.sessionId)
            self.sessionId = 0
            DispatchQueue.main.async {
                self.isLoaded = false
                self.overviewSummary = nil
            }
        }
        #endif
    }

    /// Save the current session to disk.
    /// - Parameter path: Destination .kgraph path.
    /// - Returns: true on success.
    func saveGraph(to path: String) async -> Bool {
        #if canImport(KompileReasoning)
        return await withCheckedContinuation { continuation in
            shared.executor.async { [weak self] in
                guard let self = self,
                      let thread = self.shared.thread,
                      self.sessionId != 0 else {
                    continuation.resume(returning: false)
                    return
                }
                let rc = kgr_save(thread, self.sessionId, path)
                continuation.resume(returning: rc == 0)
            }
        }
        #else
        return false
        #endif
    }

    /// Return the tool catalog JSON string.  Returns an empty array "[]" when unavailable.
    func catalogJson() -> String {
        #if canImport(KompileReasoning)
        return shared.executor.sync { [shared] in
            guard let thread = shared.ensureThreadLocked() else { return "[]" }
            guard let raw = kgr_tools(thread) else { return "[]" }
            let result = String(cString: raw)
            kgr_free(thread, raw)
            return result
        }
        #else
        return "[]"
        #endif
    }

    /// Dispatch a tool call against the open session.
    /// - Parameters:
    ///   - tool: Tool name string.
    ///   - argsJson: JSON arguments string.
    /// - Returns: JSON result string.
    func dispatch(tool: String, argsJson: String) async -> String {
        #if canImport(KompileReasoning)
        return await withCheckedContinuation { continuation in
            shared.executor.async { [weak self] in
                guard let self = self,
                      let thread = self.shared.thread,
                      self.sessionId != 0 else {
                    continuation.resume(returning: "{\"status\":\"ERROR\",\"message\":\"No open session\"}")
                    return
                }
                let raw = kgr_dispatch(thread, self.sessionId, tool, argsJson)
                var json = "{\"status\":\"ERROR\",\"message\":\"dispatch returned NULL\"}"
                if let raw = raw {
                    json = String(cString: raw)
                    kgr_free(thread, raw)
                }
                continuation.resume(returning: json)
            }
        }
        #else
        return "{\"status\":\"ERROR\",\"message\":\"KompileReasoning library not available\"}"
        #endif
    }

    // MARK: - Private

    private func tearDown() {
        #if canImport(KompileReasoning)
        let sid = self.sessionId
        self.sessionId = 0
        guard sid != 0 else { return }
        shared.executor.async { [shared] in
            if let thread = shared.thread {
                kgr_close(thread, sid)
            }
        }
        #endif
    }
}
