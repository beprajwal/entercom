@preconcurrency import AVFoundation
import Foundation

/// Real speaker: clips via `AVAudioPlayerNode`, presets via
/// `AVSpeechSynthesizer` (system voice).
@MainActor
public final class SystemAudioOutput: NSObject, AudioOutput {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let synthesizer = AVSpeechSynthesizer()
    private var clipStartFrame = 0
    /// Total frames of the clip in progress, so a pause never reports a
    /// position past its end.
    private var clipLength = 0
    private var speechDone: (@MainActor () -> Void)?

    public override init() {
        super.init()
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: OpusCodec.pcmFormat)
        synthesizer.delegate = self
        // A route or format change (headphones in/out, another engine
        // grabbing the hardware) stops the engine without completing the
        // scheduled buffer, so the queue would wait forever. Stopping the
        // player fires that completion and the queue moves on. Longer term,
        // one shared engine for record + play is likely the real fix —
        // to be checked on device.
        NotificationCenter.default.addObserver(
            self, selector: #selector(engineConfigurationChanged),
            name: .AVAudioEngineConfigurationChange, object: engine
        )
    }

    @objc private nonisolated func engineConfigurationChanged(_ note: Notification) {
        Task { @MainActor in self.player.stop() }
    }

    public func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void) {
        let remaining = max(0, samples.count - frame)
        guard remaining > 0,
              let buffer = AVAudioPCMBuffer(pcmFormat: OpusCodec.pcmFormat, frameCapacity: AVAudioFrameCount(remaining))
        else { return onFinish() }
        buffer.frameLength = AVAudioFrameCount(remaining)
        samples.withUnsafeBufferPointer { src in
            buffer.floatChannelData![0].update(from: src.baseAddress! + frame, count: remaining)
        }
        if !engine.isRunning {
            do { try engine.start() } catch { return onFinish() }
        }
        // `playerTime.sampleTime` counts from the player's first `play()` and
        // keeps running across clips; stopping resets it so `pauseClip` reads
        // a position within this clip. Nothing is pending here — any
        // completion this fires belongs to a retired queue token and is ignored.
        player.stop()
        clipStartFrame = frame
        clipLength = samples.count
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { _ in
            Task { @MainActor in onFinish() }
        }
        player.play()
    }

    public func pauseClip() -> Int {
        var played = 0
        if let nodeTime = player.lastRenderTime, let playerTime = player.playerTime(forNodeTime: nodeTime) {
            played = max(0, Int(playerTime.sampleTime))
        }
        player.stop()
        return min(clipStartFrame + played, clipLength)
    }

    public func speak(_ text: String, onFinish: @escaping @MainActor () -> Void) {
        speechDone = onFinish
        synthesizer.speak(AVSpeechUtterance(string: text))
    }
}

extension SystemAudioOutput: AVSpeechSynthesizerDelegate {
    public nonisolated func speechSynthesizer(_ s: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        Task { @MainActor in self.finishSpeech() }
    }

    public nonisolated func speechSynthesizer(_ s: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
        Task { @MainActor in self.finishSpeech() }
    }

    private func finishSpeech() {
        let done = speechDone
        speechDone = nil
        done?()
    }
}

/// Platform audio setup and permissions.
public enum AudioSetup {
    /// iOS: record + play together in `.voiceChat` mode, Bluetooth
    /// headphones allowed, speaker by default. `.voiceChat` alone does not
    /// turn on echo cancellation for AVAudioEngine (that needs
    /// `setVoiceProcessingEnabled` on the I/O node), so none is applied yet.
    /// macOS needs no session.
    public static func configureSession() throws {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetoothA2DP, .defaultToSpeaker])
        try session.setActive(true)
        #endif
    }

    public static func requestMicrophone() async -> Bool {
        await AVAudioApplication.requestRecordPermission()
    }
}
