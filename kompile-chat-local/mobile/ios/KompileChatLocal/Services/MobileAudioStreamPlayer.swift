import AVFoundation
import Foundation

/// Low-latency real-time PCM16LE audio player for iOS backed by the embedded AOT Kompile
/// mobile harness (`audio.stream_start` / `audio.stream_poll` / `audio.stream_cancel`).
///
/// All network I/O stays inside the embedded harness runtime (`MobileHarnessGateway.callRaw`),
/// keeping the Swift layer free of direct HTTP clients while scheduling decoded PCM16LE chunks
/// onto `AVAudioEngine` + `AVAudioPlayerNode` for gapless real-time playback.
final class MobileAudioStreamPlayer {

    private let gateway: MobileHarnessGateway
    private let stateLock = NSLock()
    private var activeStreamId: String?
    private var engine: AVAudioEngine?
    private var playerNode: AVAudioPlayerNode?
    private var currentSampleRate: Int = 0

    init(gateway: MobileHarnessGateway) {
        self.gateway = gateway
    }

    func streamAndPlay(
        baseURL: String,
        text: String,
        voice: String = "",
        language: String = "",
        speed: Double? = nil,
        sampleRate: Int? = nil,
        isPhonemes: Bool? = nil
    ) async throws {
        await stop()

        var params: [String: Any] = [
            "baseUrl": baseURL.trimmingCharacters(in: .whitespacesAndNewlines),
            "text": text.trimmingCharacters(in: .whitespacesAndNewlines)
        ]
        if !voice.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            params["voice"] = voice.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if !language.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            params["language"] = language.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if let speed { params["speed"] = speed }
        if let sampleRate, sampleRate > 0 { params["sampleRate"] = sampleRate }
        if let isPhonemes { params["isPhonemes"] = isPhonemes }

        let startObj = await gateway.callRaw(method: "audio.stream_start", params: params)
        guard (startObj["ok"] as? Bool) == true,
              let streamId = startObj["streamId"] as? String,
              !streamId.isEmpty else {
            let errMsg = (startObj["error"] as? String) ?? "Failed to start real-time audio stream"
            throw NSError(domain: "KompileAudio", code: 1, userInfo: [NSLocalizedDescriptionKey: errMsg])
        }

        setActiveStreamId(streamId)
        configureAudioSession()

        var scheduledBuffers = 0
        let playbackDone = DispatchSemaphore(value: 0)
        let pendingCount = OSAllocatedCount()

        do {
            var done = false
            while !done && !Task.isCancelled && getActiveStreamId() == streamId {
                let pollObj = await gateway.callRaw(
                    method: "audio.stream_poll",
                    params: ["streamId": streamId, "timeoutMs": 150]
                )
                guard (pollObj["ok"] as? Bool) == true else {
                    let errMsg = (pollObj["error"] as? String) ?? "Audio stream poll failed"
                    throw NSError(domain: "KompileAudio", code: 2, userInfo: [NSLocalizedDescriptionKey: errMsg])
                }

                let events = (pollObj["events"] as? [[String: Any]]) ?? []
                for ev in events {
                    let type = (ev["type"] as? String) ?? ""
                    switch type {
                    case "audio.chunk":
                        let sr = max(8_000, (ev["sampleRateHz"] as? Int) ?? 24_000)
                        if let b64 = ev["audio"] as? String,
                           let pcmData = Data(base64Encoded: b64),
                           !pcmData.isEmpty {
                            if let buffer = makePCMBuffer(pcm16LeData: pcmData, sampleRate: sr) {
                                let node = try ensureEngine(sampleRate: sr)
                                pendingCount.increment()
                                scheduledBuffers += 1
                                node.scheduleBuffer(buffer) {
                                    if pendingCount.decrement() == 0 {
                                        playbackDone.signal()
                                    }
                                }
                                if !node.isPlaying {
                                    node.play()
                                }
                            }
                        }
                    case "audio.error":
                        let errMsg = (ev["error"] as? String) ?? "Audio stream error"
                        throw NSError(domain: "KompileAudio", code: 3, userInfo: [NSLocalizedDescriptionKey: errMsg])
                    case "audio.done":
                        done = true
                    default:
                        break
                    }
                }
                if (pollObj["done"] as? Bool) == true {
                    done = true
                }
            }

            if Task.isCancelled || getActiveStreamId() != streamId {
                _ = await gateway.callRaw(method: "audio.stream_cancel", params: ["streamId": streamId])
            } else if scheduledBuffers > 0 && pendingCount.value > 0 {
                // Wait briefly for remaining scheduled buffers to drain unless cancelled.
                while pendingCount.value > 0 && !Task.isCancelled && getActiveStreamId() == streamId {
                    if playbackDone.wait(timeout: .now() + .milliseconds(100)) == .success {
                        break
                    }
                }
            }
        } catch {
            _ = await gateway.callRaw(method: "audio.stream_cancel", params: ["streamId": streamId])
            teardownEngine()
            clearActiveStreamId(ifMatches: streamId)
            throw error
        }

        teardownEngine()
        clearActiveStreamId(ifMatches: streamId)
    }

    func stop() async {
        let sid = clearAndTakeStreamId()
        teardownEngine()
        if let sid, !sid.isEmpty {
            _ = await gateway.callRaw(method: "audio.stream_cancel", params: ["streamId": sid])
        }
    }

    private func configureAudioSession() {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .spokenAudio, options: [.duckOthers])
        try? session.setActive(true)
        #endif
    }

    private func ensureEngine(sampleRate: Int) throws -> AVAudioPlayerNode {
        stateLock.lock()
        defer { stateLock.unlock() }
        if let existingNode = playerNode, let existingEngine = engine, currentSampleRate == sampleRate {
            if !existingEngine.isRunning {
                try existingEngine.start()
            }
            return existingNode
        }
        teardownEngineLocked()

        let newEngine = AVAudioEngine()
        let newNode = AVAudioPlayerNode()
        guard let format = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: Double(sampleRate),
            channels: 1,
            interleaved: false
        ) else {
            throw NSError(domain: "KompileAudio", code: 4, userInfo: [NSLocalizedDescriptionKey: "Invalid audio format"])
        }
        newEngine.attach(newNode)
        newEngine.connect(newNode, to: newEngine.mainMixerNode, format: format)
        try newEngine.start()

        self.engine = newEngine
        self.playerNode = newNode
        self.currentSampleRate = sampleRate
        return newNode
    }

    private func makePCMBuffer(pcm16LeData: Data, sampleRate: Int) -> AVAudioPCMBuffer? {
        let sampleCount = pcm16LeData.count / 2
        guard sampleCount > 0,
              let format = AVAudioFormat(
                  commonFormat: .pcmFormatFloat32,
                  sampleRate: Double(sampleRate),
                  channels: 1,
                  interleaved: false
              ),
              let buffer = AVAudioPCMBuffer(
                  pcmFormat: format,
                  frameCapacity: AVAudioFrameCount(sampleCount)
              ),
              let dst = buffer.floatChannelData?[0] else {
            return nil
        }
        buffer.frameLength = AVAudioFrameCount(sampleCount)
        pcm16LeData.withUnsafeBytes { raw in
            let samples = raw.bindMemory(to: Int16.self)
            for i in 0..<sampleCount {
                dst[i] = Float(Int16(littleEndian: samples[i])) / 32768.0
            }
        }
        return buffer
    }

    private func teardownEngine() {
        stateLock.lock()
        defer { stateLock.unlock() }
        teardownEngineLocked()
    }

    private func teardownEngineLocked() {
        playerNode?.stop()
        engine?.stop()
        playerNode = nil
        engine = nil
        currentSampleRate = 0
    }

    private func setActiveStreamId(_ id: String) {
        stateLock.lock()
        activeStreamId = id
        stateLock.unlock()
    }

    private func getActiveStreamId() -> String? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return activeStreamId
    }

    private func clearActiveStreamId(ifMatches id: String) {
        stateLock.lock()
        if activeStreamId == id {
            activeStreamId = nil
        }
        stateLock.unlock()
    }

    private func clearAndTakeStreamId() -> String? {
        stateLock.lock()
        defer { stateLock.unlock() }
        let prev = activeStreamId
        activeStreamId = nil
        return prev
    }
}

private final class OSAllocatedCount {
    private let lock = NSLock()
    private var count: Int = 0

    var value: Int {
        lock.lock()
        defer { lock.unlock() }
        return count
    }

    func increment() {
        lock.lock()
        count += 1
        lock.unlock()
    }

    @discardableResult
    func decrement() -> Int {
        lock.lock()
        defer { lock.unlock() }
        count = max(0, count - 1)
        return count
    }
}
