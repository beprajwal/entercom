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
        AudioSetup.activate()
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
        AudioSetup.activate()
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
        // `.duckOthers` implies `.mixWithOthers`: a mixable session may
        // reactivate from the background while the rider's music plays
        // (a non-mixable one is refused), and the music dips under voice.
        try session.setCategory(
            .playAndRecord, mode: .voiceChat, options: [.allowBluetoothA2DP, .defaultToSpeaker, .duckOthers]
        )
        try session.setActive(true)
        observeInterruptions()
        #endif
    }

    /// Re-activates the session before each sound: a call, Siri or another
    /// app may have deactivated it since launch. macOS has no session.
    public static func activate() {
        #if os(iOS)
        try? AVAudioSession.sharedInstance().setActive(true)
        #endif
    }

    #if os(iOS)
    /// Only touched from `configureSession`, which the app calls on the main actor.
    nonisolated(unsafe) private static var interruptionObserver: NSObjectProtocol?

    /// After an interruption ends the system leaves the session inactive;
    /// take it back so the next clip doesn't play into nothing.
    private static func observeInterruptions() {
        guard interruptionObserver == nil else { return }
        interruptionObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification, object: nil, queue: .main
        ) { note in
            guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                  AVAudioSession.InterruptionType(rawValue: raw) == .ended else { return }
            activate()
        }
    }
    #endif

    public static func requestMicrophone() async -> Bool {
        await AVAudioApplication.requestRecordPermission()
    }
}
