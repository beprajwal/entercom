@preconcurrency import AVFoundation
import Foundation

/// Plays the synthesized earcons on its own engine (separate from clip
/// playback so a beep never queues behind or interrupts a voice clip).
/// No session category changes: those stop running engines (see
/// `AudioSetup.configureSession`). It holds the session while a beep sounds
/// (`AudioSetup.acquire`), then stops its engine and gives the hold back, so
/// the rider's music comes back up once nothing else holds the session.
@MainActor
public final class EarconPlayer {
    public var isEnabled = true {
        didSet { if !isEnabled { stop() } }
    }

    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private var buffers: [Earcon: AVAudioPCMBuffer] = [:]
    /// Last earcon started, replayed if the engine's first-start
    /// configuration change stops it before it is heard.
    private var pending: Earcon?
    /// Bumped per schedule; a completion from an older one (stopped to play
    /// a newer earcon) is ignored.
    private var scheduleID = 0
    private var holdingSession = false
    /// Safety net: finishes the run if a completion never arrives (engine
    /// stopped by a route change and not restarted).
    private var watchdog: Task<Void, Never>?
    private var observer: NSObjectProtocol?

    public init() {
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: OpusCodec.pcmFormat)
        observer = NotificationCenter.default.addObserver(
            forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.recoverFromEngineStop() }
        }
    }

    deinit {
        if let observer { NotificationCenter.default.removeObserver(observer) }
    }

    /// Whether a beep is sounding (or about to).
    public var isPlaying: Bool { pending != nil }
    /// The beep sounding (or about to), if any.
    public var playing: Earcon? { pending }

    public func play(_ earcon: Earcon) {
        guard isEnabled, let buffer = buffer(for: earcon) else { return }
        if holdingSession {
            AudioSetup.activate()
        } else {
            holdingSession = true
            AudioSetup.acquire()
        }
        if !engine.isRunning {
            do { try engine.start() } catch { return finished() }
        }
        pending = earcon
        start(buffer)
    }

    /// Stops any beep and the engine, and gives the session hold back.
    public func stop() {
        scheduleID += 1
        player.stop()
        finished()
    }

    private func start(_ buffer: AVAudioPCMBuffer) {
        scheduleID += 1
        let id = scheduleID
        player.stop()
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { [weak self] _ in
            Task { @MainActor in self?.scheduleFinished(id) }
        }
        player.play()
        watchdog?.cancel()
        let limit = Double(buffer.frameLength) / buffer.format.sampleRate + 1
        watchdog = Task { [weak self] in
            try? await Task.sleep(for: .seconds(limit))
            guard !Task.isCancelled, let self, self.scheduleID == id else { return }
            self.stop()
        }
    }

    private func scheduleFinished(_ id: Int) {
        guard id == scheduleID else { return }
        finished()
    }

    /// End of a run: engine off (a running engine is session I/O) and the
    /// hold returned.
    private func finished() {
        watchdog?.cancel()
        watchdog = nil
        pending = nil
        engine.stop()
        guard holdingSession else { return }
        holdingSession = false
        AudioSetup.release()
    }

    private func recoverFromEngineStop() {
        guard !engine.isRunning, let earcon = pending, let buffer = buffer(for: earcon) else { return }
        scheduleID += 1 // the stop below must not count as the beep finishing
        player.stop()
        do { try engine.start() } catch { return finished() }
        start(buffer)
    }

    private func buffer(for earcon: Earcon) -> AVAudioPCMBuffer? {
        if let cached = buffers[earcon] { return cached }
        let samples = EarconSynth.samples(for: earcon, sampleRate: OpusCodec.pcmFormat.sampleRate)
        guard let buffer = AVAudioPCMBuffer(pcmFormat: OpusCodec.pcmFormat, frameCapacity: AVAudioFrameCount(samples.count))
        else { return nil }
        buffer.frameLength = AVAudioFrameCount(samples.count)
        samples.withUnsafeBufferPointer { buffer.floatChannelData![0].update(from: $0.baseAddress!, count: samples.count) }
        buffers[earcon] = buffer
        return buffer
    }
}
