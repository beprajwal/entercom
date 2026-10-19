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
        #if os(iOS)
        // A call or Siri stops the engine and the synthesizer without
        // firing their completions, which would hang the queue for good.
        NotificationCenter.default.addObserver(
            self, selector: #selector(sessionInterrupted),
            name: AVAudioSession.interruptionNotification, object: nil
        )
        #endif
    }

    @objc private nonisolated func engineConfigurationChanged(_ note: Notification) {
        Task { @MainActor in
            // Starting playback can itself post a change (e.g. the duck
            // re-applying the category); the engine is running then, and
            // stopping would cut the fresh clip.
            if !self.engine.isRunning { self.player.stop() }
        }
    }

    #if os(iOS)
    @objc private nonisolated func sessionInterrupted(_ note: Notification) {
        guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: raw) else { return }
        Task { @MainActor in
            switch type {
            case .began:
                // Fire the pending completions so the queue moves on.
                self.player.stop()
                self.synthesizer.stopSpeaking(at: .immediate)
            case .ended:
                // The system leaves the session inactive; take it back so the
                // next clip doesn't play into nothing.
                AudioSetup.activate()
            @unknown default:
                break
            }
        }
    }
    #endif

    public func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void) {
        let remaining = max(0, samples.count - frame)
        guard remaining > 0,
              let buffer = AVAudioPCMBuffer(pcmFormat: OpusCodec.pcmFormat, frameCapacity: AVAudioFrameCount(remaining))
        else { return onFinish() }
        buffer.frameLength = AVAudioFrameCount(remaining)
        samples.withUnsafeBufferPointer { src in
            buffer.floatChannelData![0].update(from: src.baseAddress! + frame, count: remaining)
        }
        AudioSetup.beginDucking()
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
        AudioSetup.beginDucking()
        synthesizer.speak(AVSpeechUtterance(string: text))
    }

    public func playbackDidBecomeIdle() {
        // A running engine counts as session I/O: deactivating would stop it
        // with a busy error anyway. `playClip` restarts it.
        engine.stop()
        AudioSetup.endDucking()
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
    /// headphones allowed, speaker by default, mixing with the rider's
    /// music (ducked only while something plays — see `beginDucking`). `.voiceChat` alone does not
    /// turn on echo cancellation for AVAudioEngine (that needs
    /// `setVoiceProcessingEnabled` on the I/O node), so none is applied yet.
    /// macOS needs no session.
    public static func configureSession() throws {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        // A mixable session may reactivate from the background while the
        // rider's music plays (a non-mixable one is refused). Ducking is
        // added only around playback, so music isn't dimmed all ride.
        try session.setCategory(.playAndRecord, mode: .voiceChat, options: mixOptions)
        try session.setActive(true)
        #endif
    }

    /// Re-activates the session after an interruption ends (the system
    /// leaves it inactive). macOS has no session.
    public static func activate() {
        #if os(iOS)
        try? AVAudioSession.sharedInstance().setActive(true)
        #endif
    }

    /// Set by `VoiceRecorder` while the mic is live, so `endDucking` never
    /// deactivates under it: deactivating stops running I/O even as it
    /// reports busy, which would cut the PTT recording.
    @MainActor static var recorderRunning = false

    #if os(iOS)
    private static let mixOptions: AVAudioSession.CategoryOptions =
        [.allowBluetoothA2DP, .defaultToSpeaker, .mixWithOthers]
    #endif

    /// Before each sound: dip the rider's music and (re-)activate — a call,
    /// Siri or `endDucking` may have left the session inactive. macOS no-op.
    @MainActor static func beginDucking() {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        if !session.categoryOptions.contains(.duckOthers) {
            try? session.setCategory(
                .playAndRecord, mode: .voiceChat, options: mixOptions.union(.duckOthers)
            )
        }
        try? session.setActive(true)
        #endif
    }

    /// When the queue runs dry: the music only comes back up on deactivation
    /// (`.notifyOthersOnDeactivation`), then mix-only is restored for the
    /// next activation. Skipped or failed while recording — the music just
    /// stays ducked until the next idle. macOS no-op.
    @MainActor static func endDucking() {
        #if os(iOS)
        guard !recorderRunning else { return }
        let session = AVAudioSession.sharedInstance()
        guard (try? session.setActive(false, options: .notifyOthersOnDeactivation)) != nil else { return }
        try? session.setCategory(.playAndRecord, mode: .voiceChat, options: mixOptions)
        #endif
    }

    public static func requestMicrophone() async -> Bool {
        await AVAudioApplication.requestRecordPermission()
    }
}
