@preconcurrency import AVFoundation
import Foundation

/// Plays the synthesized earcons on its own engine (separate from clip
/// playback so a beep never queues behind or interrupts a voice clip).
/// No session category changes: those stop running engines (see
/// `SystemAudioOutput`); ducking comes from session activation alone.
@MainActor
public final class EarconPlayer {
    public var isEnabled = true

    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private var buffers: [Earcon: AVAudioPCMBuffer] = [:]
    /// Last earcon started, replayed if the engine's first-start
    /// configuration change stops it before it is heard.
    private var pending: Earcon?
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

    public func play(_ earcon: Earcon) {
        guard isEnabled, let buffer = buffer(for: earcon) else { return }
        AudioSetup.beginDucking()
        if !engine.isRunning {
            do { try engine.start() } catch { return }
        }
        pending = earcon
        start(buffer)
    }

    /// Stops the engine so the session can be deactivated; the next `play`
    /// restarts it.
    public func stop() {
        player.stop()
        engine.stop()
        pending = nil
    }

    private func start(_ buffer: AVAudioPCMBuffer) {
        player.stop()
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { [weak self] _ in
            Task { @MainActor in self?.pending = nil }
        }
        player.play()
    }

    private func recoverFromEngineStop() {
        guard !engine.isRunning, let earcon = pending, let buffer = buffer(for: earcon) else { return }
        player.stop()
        do { try engine.start() } catch { pending = nil; return }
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
