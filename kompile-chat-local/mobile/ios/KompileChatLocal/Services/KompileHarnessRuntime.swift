import Foundation
import Combine
#if canImport(KompileHarness)
import KompileHarness
#endif

/// Thread-affine executor that keeps every GraalVM `kmh_*` call pinned to one OS thread.
/// Graal isolate handles (`graal_isolatethread_t*`) cannot move between GCD worker threads.
final class KompileHarnessAffineExecutor {
    private final class WorkerThread: Thread {
        private let condition = NSCondition()
        private var queue: [() -> Void] = []
        private var stopped = false

        override func main() {
            while true {
                var work: (() -> Void)?
                condition.lock()
                while queue.isEmpty && !stopped {
                    condition.wait()
                }
                if !queue.isEmpty {
                    work = queue.removeFirst()
                } else if stopped {
                    condition.unlock()
                    return
                }
                condition.unlock()
                work?()
            }
        }

        func enqueue(_ block: @escaping () -> Void) {
            condition.lock()
            if !stopped {
                queue.append(block)
                condition.signal()
            }
            condition.unlock()
        }

        func stopLoop() {
            condition.lock()
            stopped = true
            condition.signal()
            condition.unlock()
        }
    }

    private let worker: WorkerThread

    init(name: String) {
        let thread = WorkerThread()
        thread.name = name
        thread.qualityOfService = .userInitiated
        self.worker = thread
        thread.start()
    }

    func async(_ block: @escaping () -> Void) {
        if Thread.current === worker {
            block()
        } else {
            worker.enqueue(block)
        }
    }

    func sync<T>(_ block: @escaping () -> T) -> T {
        if Thread.current === worker {
            return block()
        }
        let semaphore = DispatchSemaphore(value: 0)
        var result: T!
        worker.enqueue {
            result = block()
            semaphore.signal()
        }
        semaphore.wait()
        return result
    }

    func stop() {
        worker.stopLoop()
    }
}

/// Process-wide singleton holder for the `-H:-SpawnIsolates` GraalVM `kmh_*` isolate.
/// A single-isolate GraalVM image may only call `kmh_create_isolate()` once per process;
/// sharing one thread-affine executor + thread handle prevents `IllegalThreadStateException`
/// when SwiftUI views or XCTest hosts construct multiple `KompileHarnessRuntime` instances.
private final class SharedKmhIsolate {
    static let shared = SharedKmhIsolate()

    let executor = KompileHarnessAffineExecutor(name: "ai.kompile.chat.local.kmh")
    #if canImport(KompileHarness)
    var threadHandle: OpaquePointer?
    var initialized: Bool = false
    var abiVersion: Int32 = 0
    var lastInitError: String?
    #endif
}

/// Swift wrapper around the embedded GraalVM AOT Kompile Mobile Harness (`kmh_*` C ABI).
///
/// When `KompileHarness.xcframework` is absent, this compiles cleanly and degrades gracefully
/// (`isAvailable == false`) without adding any Swift HTTP transport.
final class KompileHarnessRuntime: ObservableObject {
    @Published private(set) var isAvailable: Bool = false
    @Published private(set) var isInitialized: Bool = false
    @Published private(set) var abiVersion: Int32 = 0
    @Published private(set) var lastError: String?

    private let shared = SharedKmhIsolate.shared
    private let userHomePath: String
    private let workDirPath: String

    init(userHome: String? = nil, workDir: String? = nil) {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        self.userHomePath = userHome ?? docs.appendingPathComponent("kompile-home", isDirectory: true).path
        self.workDirPath = workDir ?? docs.appendingPathComponent("kompile-work", isDirectory: true).path

        try? FileManager.default.createDirectory(
            atPath: self.userHomePath,
            withIntermediateDirectories: true
        )
        try? FileManager.default.createDirectory(
            atPath: self.workDirPath,
            withIntermediateDirectories: true
        )

        #if canImport(KompileHarness)
        self.isAvailable = true
        #else
        self.isAvailable = false
        self.lastError = "KompileHarness xcframework is not linked in this build."
        #endif
    }

    func initialise() {
        #if canImport(KompileHarness)
        shared.executor.async { [weak self] in
            guard let self else { return }
            let handle = self.ensureThreadHandleLocked()
            let abi = self.shared.abiVersion
            let ok = handle != nil && self.shared.initialized
            let err = self.shared.lastInitError
            DispatchQueue.main.async {
                self.isAvailable = (handle != nil)
                self.abiVersion = abi
                self.isInitialized = ok
                self.lastError = err
            }
        }
        #endif
    }

    func shutdown() {
        #if canImport(KompileHarness)
        // Do not tear down the process-wide `-H:-SpawnIsolates` isolate;
        // single-isolate GraalVM libraries cannot be re-initialized after teardown.
        DispatchQueue.main.async {
            self.isInitialized = false
        }
        #endif
    }

    func call(method: String, paramsJson: String = "{}") async -> String {
        #if canImport(KompileHarness)
        return await withCheckedContinuation { continuation in
            shared.executor.async { [weak self] in
                guard let self, let handle = self.ensureThreadHandleLocked() else {
                    continuation.resume(returning: Self.unavailableErrorJson)
                    return
                }
                let raw = kmh_call(handle, method, paramsJson)
                let output = self.consumeCString(handle: handle, ptr: raw)
                    ?? Self.errorJson("kmh_call(\(method)) returned NULL")
                continuation.resume(returning: output)
            }
        }
        #else
        return Self.unavailableErrorJson
        #endif
    }

    func chatStart(paramsJson: String) async -> String {
        #if canImport(KompileHarness)
        return await withCheckedContinuation { continuation in
            shared.executor.async { [weak self] in
                guard let self, let handle = self.ensureThreadHandleLocked() else {
                    continuation.resume(returning: Self.unavailableErrorJson)
                    return
                }
                let raw = kmh_chat_start(handle, paramsJson)
                let output = self.consumeCString(handle: handle, ptr: raw)
                    ?? Self.errorJson("kmh_chat_start returned NULL")
                continuation.resume(returning: output)
            }
        }
        #else
        return Self.unavailableErrorJson
        #endif
    }

    func chatPoll(turnId: String, timeoutMs: Int64 = 150) async -> String {
        #if canImport(KompileHarness)
        return await withCheckedContinuation { continuation in
            shared.executor.async { [weak self] in
                guard let self, let handle = self.ensureThreadHandleLocked() else {
                    continuation.resume(returning: Self.unavailableErrorJson)
                    return
                }
                let raw = kmh_chat_poll(handle, turnId, timeoutMs)
                let output = self.consumeCString(handle: handle, ptr: raw)
                    ?? Self.errorJson("kmh_chat_poll returned NULL")
                continuation.resume(returning: output)
            }
        }
        #else
        return Self.unavailableErrorJson
        #endif
    }

    func chatToolResult(
        turnId: String,
        callId: String,
        resultJson: String,
        isError: Bool
    ) async -> String {
        #if canImport(KompileHarness)
        return await withCheckedContinuation { continuation in
            shared.executor.async { [weak self] in
                guard let self, let handle = self.ensureThreadHandleLocked() else {
                    continuation.resume(returning: Self.unavailableErrorJson)
                    return
                }
                let raw = kmh_chat_tool_result(handle, turnId, callId, resultJson, isError ? 1 : 0)
                let output = self.consumeCString(handle: handle, ptr: raw)
                    ?? Self.errorJson("kmh_chat_tool_result returned NULL")
                continuation.resume(returning: output)
            }
        }
        #else
        return Self.unavailableErrorJson
        #endif
    }

    func chatCancel(turnId: String) async -> String {
        #if canImport(KompileHarness)
        return await withCheckedContinuation { continuation in
            shared.executor.async { [weak self] in
                guard let self, let handle = self.ensureThreadHandleLocked() else {
                    continuation.resume(returning: Self.unavailableErrorJson)
                    return
                }
                let raw = kmh_chat_cancel(handle, turnId)
                let output = self.consumeCString(handle: handle, ptr: raw)
                    ?? Self.errorJson("kmh_chat_cancel returned NULL")
                continuation.resume(returning: output)
            }
        }
        #else
        return Self.unavailableErrorJson
        #endif
    }

    #if canImport(KompileHarness)
    private func ensureThreadHandleLocked() -> OpaquePointer? {
        if let existing = shared.threadHandle {
            if !shared.initialized {
                let rc = kmh_init(existing, userHomePath, workDirPath, nil)
                shared.initialized = (rc == 0)
                shared.lastInitError = rc == 0 ? nil : readLastError(handle: existing)
            }
            return existing
        }
        guard let created = kmh_create_isolate() else {
            shared.lastInitError = "kmh_create_isolate() returned NULL"
            return nil
        }
        shared.threadHandle = created
        let abi = kmh_abi_version(created)
        shared.abiVersion = abi
        let rc = kmh_init(created, userHomePath, workDirPath, nil)
        shared.initialized = (rc == 0)
        shared.lastInitError = rc == 0 ? nil : readLastError(handle: created)
        DispatchQueue.main.async {
            self.abiVersion = abi
            self.isInitialized = (rc == 0)
            self.lastError = self.shared.lastInitError
        }
        return created
    }

    private func consumeCString(handle: OpaquePointer, ptr: UnsafeMutablePointer<CChar>?) -> String? {
        guard let ptr else { return nil }
        let value = String(cString: ptr)
        kmh_free(handle, ptr)
        return value
    }

    private func readLastError(handle: OpaquePointer) -> String? {
        let ptr = kmh_last_error(handle)
        return consumeCString(handle: handle, ptr: ptr)
    }
    #endif

    private static let unavailableErrorJson =
        "{\"ok\":false,\"error\":\"KompileHarness xcframework is not linked in this build.\"}"

    private static func errorJson(_ message: String) -> String {
        let escaped = message
            .replacingOccurrences(of: "\\", with: "\\\\")
            .replacingOccurrences(of: "\"", with: "\\\"")
        return "{\"ok\":false,\"error\":\"\(escaped)\"}"
    }
}
