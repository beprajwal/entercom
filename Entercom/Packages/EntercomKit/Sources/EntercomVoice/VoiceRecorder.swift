@preconcurrency import AVFoundation
import Foundation

/// Captures the microphone as mono 16 kHz Float32 while PTT is held.
/// Audio is collected in memory and encoded once on `stop()`.
@MainActor
public final class VoiceRecorder {
    public static let maxSeconds: Double = 10
    public static let minSeconds: Double = 0.3

    public enum RecorderError: Error {
        case converterUnavailable
    }

    private let engine = AVAudioEngine()
    private var collector: SampleCollector?
    private var hold: SessionHold?

    public init() {}

    public var isRecording: Bool { collector != nil }

    public func start() throws {
        guard collector == nil else { return }
        // Hold the session while the mic is live: nothing else going idle
        // may deactivate it under the recording (that would cut it).
        let hold = AudioSetup.acquire()
        let input = engine.inputNode
        let inputFormat = input.outputFormat(forBus: 0)
        guard let converter = AVAudioConverter(from: inputFormat, to: OpusCodec.pcmFormat) else {
            AudioSetup.release(hold)
            throw RecorderError.converterUnavailable
        }
        let collector = SampleCollector(
            converter: converter, maxSamples: Int(Self.maxSeconds * OpusCodec.sampleRate)
        )
        input.installTap(onBus: 0, bufferSize: 1_024, format: inputFormat, block: Self.makeTap(collector))
        engine.prepare()
        do {
            try engine.start()
        } catch {
            input.removeTap(onBus: 0)
            AudioSetup.release(hold)
            throw error
        }
        self.collector = collector
        self.hold = hold
    }

    /// Builds the tap block outside main-actor isolation. A closure written
    /// inside a `@MainActor` method inherits that isolation, and Swift 6
    /// checks it at runtime: when AVAudioEngine calls the tap on its own
    /// thread the check traps (SIGTRAP). A `nonisolated` factory yields a
    /// plain closure with no such check.
    private nonisolated static func makeTap(_ c: SampleCollector) -> AVAudioNodeTapBlock {
        { buffer, _ in c.append(buffer) }
    }

    /// Stops capture; returns everything recorded (capped at `maxSeconds`).
    public func stop() -> [Float] {
        guard let collector else { return [] }
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        self.collector = nil
        let samples = collector.drain()
        if let hold { AudioSetup.release(hold) }
        hold = nil
        return samples
    }
}

extension VoiceRecorder {
    /// How many leading samples of a recording to drop because they carry
    /// `earcon`, started at `playedAt` (`systemUptime`), when the recorder
    /// started at `recordingStartedAt` while it may still have sounded —
    /// the listen-open beep before PTT. `margin` (150 ms) covers output
    /// latency — Bluetooth routes add 100 ms and more — and the speaker's
    /// ring-out. The recorder starts at once (PTT feels
    /// instant) and the beep is cut afterwards.
    public static func earconSamples(
        _ earcon: Earcon, playedAt: TimeInterval, recordingStartedAt: TimeInterval,
        margin: TimeInterval = 0.15, sampleRate: Double = OpusCodec.sampleRate
    ) -> Int {
        let end = playedAt + EarconSynth.targetDuration(of: earcon) + margin
        return max(0, Int(((end - recordingStartedAt) * sampleRate).rounded(.up)))
    }
}

/// Resamples tap buffers to 16 kHz mono and accumulates them. The tap block
/// runs on an engine-owned (non-real-time) background thread while `drain()` runs on the main actor,
/// so state is lock-guarded — hence `@unchecked Sendable`.
private final class SampleCollector: @unchecked Sendable {
    private let lock = NSLock()
    private let converter: AVAudioConverter
    private let maxSamples: Int
    private var samples: [Float] = []

    init(converter: AVAudioConverter, maxSamples: Int) {
        self.converter = converter
        self.maxSamples = maxSamples
        samples.reserveCapacity(maxSamples)
    }

    func append(_ buffer: AVAudioPCMBuffer) {
        let ratio = OpusCodec.sampleRate / buffer.format.sampleRate
        let capacity = AVAudioFrameCount(Double(buffer.frameLength) * ratio) + 32
        guard let out = AVAudioPCMBuffer(pcmFormat: OpusCodec.pcmFormat, frameCapacity: capacity) else { return }
        let feed = OneShotFeed(buffer)
        var error: NSError?
        lock.lock()
        defer { lock.unlock() }
        // `.noDataNow` (not end-of-stream) keeps the converter's resampler
        // state alive across tap buffers.
        _ = converter.convert(to: out, error: &error) { _, status in feed.next(status) }
        guard error == nil, out.frameLength > 0, samples.count < maxSamples else { return }
        let take = min(Int(out.frameLength), maxSamples - samples.count)
        samples.append(contentsOf: UnsafeBufferPointer(start: out.floatChannelData![0], count: take))
    }

    func drain() -> [Float] {
        lock.lock()
        defer { lock.unlock() }
        defer { samples = [] }
        return samples
    }
}

/// Supplies one buffer to a converter input block, then `.noDataNow`.
/// Only touched synchronously inside one `convert` call.
private final class OneShotFeed: @unchecked Sendable {
    private var buffer: AVAudioPCMBuffer?
    init(_ buffer: AVAudioPCMBuffer) { self.buffer = buffer }

    func next(_ status: UnsafeMutablePointer<AVAudioConverterInputStatus>) -> AVAudioBuffer? {
        guard let b = buffer else {
            status.pointee = .noDataNow
            return nil
        }
        buffer = nil
        status.pointee = .haveData
        return b
    }
}
