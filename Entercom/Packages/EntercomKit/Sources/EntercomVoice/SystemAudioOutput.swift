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
    /// The clip in progress and its completion, kept so an engine stop can
    /// resume it instead of dropping it.
    private var currentSamples: [Float]?
    private var currentFinish: (@MainActor () -> Void)?
    /// Bumped on every schedule; a completion from an older schedule (one we
    /// stopped to resume elsewhere) is ignored.
    private var scheduleID = 0

    public override init() {
        super.init()
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: OpusCodec.pcmFormat)
        synthesizer.delegate = self
        // A route or format change (headphones in/out, another engine
        // grabbing the hardware, and the engine's own first start) stops the
        // engine without completing the scheduled buffer. Resume the clip
        // instead — see `recoverFromEngineStop`.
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
        Task { @MainActor in self.recoverFromEngineStop() }
    }

    /// A configuration change stops the engine — notably right after its
    /// first start (seen on both iPhone and Mac: the first clip after launch
    /// was silent) and on route changes. Resume the clip where it stopped;
    /// if the engine won't restart, finish it so the queue moves on.
    private func recoverFromEngineStop() {
        guard !engine.isRunning, let samples = currentSamples, let finish = currentFinish else { return }
        let reached = position()
        scheduleID += 1 // the stop below must not count as this clip finishing
        player.stop()
        do {
            try engine.start()
        } catch {
            currentSamples = nil
            currentFinish = nil
            return finish()
        }
        schedule(samples, from: reached, onFinish: finish)
    }

    #if os(iOS)
    @objc private nonisolated func sessionInterrupted(_ note: Notification) {
        guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: raw) else { return }
        Task { @MainActor in
            switch type {
            case .began:
                // Finish the clip so the queue moves on (no resume after a call).
                let finish = self.currentFinish
                self.currentSamples = nil
                self.currentFinish = nil
                self.scheduleID += 1
                self.player.stop()
                finish?()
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
        guard let buffer = Self.buffer(samples, from: frame) else { return onFinish() }
        AudioSetup.beginDucking()
        if !engine.isRunning {
            do { try engine.start() } catch { return onFinish() }
        }
        schedule(samples, from: frame, onFinish: onFinish, buffer: buffer)
    }

    private func schedule(
        _ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void,
        buffer prepared: AVAudioPCMBuffer? = nil
    ) {
        let remaining = max(0, samples.count - frame)
        guard remaining > 0, let buffer = prepared ?? Self.buffer(samples, from: frame) else {
            currentSamples = nil
            currentFinish = nil
            return onFinish()
        }
        // `playerTime.sampleTime` counts from the player's first `play()` and
        // keeps running across clips; stopping resets it so `pauseClip` reads
        // a position within this clip. Any completion this fires belongs to
        // an older schedule and is ignored via `scheduleID`.
        scheduleID += 1
        let id = scheduleID
        player.stop()
        clipStartFrame = frame
        clipLength = samples.count
        currentSamples = samples
        currentFinish = onFinish
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { _ in
            Task { @MainActor in self.scheduledBufferFinished(id) }
        }
        player.play()
    }

    private func scheduledBufferFinished(_ id: Int) {
        guard id == scheduleID, let finish = currentFinish else { return }
        currentSamples = nil
        currentFinish = nil
        finish()
    }

    private static func buffer(_ samples: [Float], from frame: Int) -> AVAudioPCMBuffer? {
        let remaining = samples.count - frame
        guard remaining > 0,
              let buffer = AVAudioPCMBuffer(pcmFormat: OpusCodec.pcmFormat, frameCapacity: AVAudioFrameCount(remaining))
        else { return nil }
        buffer.frameLength = AVAudioFrameCount(remaining)
        samples.withUnsafeBufferPointer { src in
            buffer.floatChannelData![0].update(from: src.baseAddress! + frame, count: remaining)
        }
        return buffer
    }

    /// Absolute frame reached in the current clip.
    private func position() -> Int {
        var played = 0
        if let nodeTime = player.lastRenderTime, let playerTime = player.playerTime(forNodeTime: nodeTime) {
            played = max(0, Int(playerTime.sampleTime))
        }
        return min(clipStartFrame + played, clipLength)
    }

    public func pauseClip() -> Int {
        let reached = position()
        // The queue resumes the clip itself later; drop ours.
        currentSamples = nil
        currentFinish = nil
        player.stop()
        return reached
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
    /// iOS: record + play together (`.default` mode), Bluetooth
    /// headphones allowed, speaker by default, mixing with the rider's
    /// music (ducked only while something plays — see `beginDucking`). Mode is `.default`, not
    /// `.voiceChat`: voice-chat mode routes like a phone call (mono call
    /// speaker at call volume — found on device), and its echo cancellation
    /// isn't used by AVAudioEngine without `setVoiceProcessingEnabled` anyway.
    /// macOS needs no session.
    public static func configureSession() throws {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        // A mixable session may reactivate from the background while the
        // rider's music plays (a non-mixable one is refused). The category is
        // set once and never changed again: changing it while an engine runs
        // posts AVAudioEngineConfigurationChange, which stops the engine and
        // silently cuts the clip that just started. Ducking therefore comes
        // from *activation* alone — the session is active only while a sound
        // plays or the mic is live, and is left inactive here at launch.
        try session.setCategory(.playAndRecord, mode: .default, options: options)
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
    /// `.duckOthers` implies mixing; it only dims other audio while our
    /// session is active.
    private static let options: AVAudioSession.CategoryOptions =
        [.allowBluetoothA2DP, .defaultToSpeaker, .duckOthers]
    #endif

    /// Before each sound: dip the rider's music and (re-)activate — a call,
    /// Siri or `endDucking` may have left the session inactive. macOS no-op.
    @MainActor static func beginDucking() {
        #if os(iOS)
        try? AVAudioSession.sharedInstance().setActive(true)
        #endif
    }

    /// When the queue runs dry: deactivating (with
    /// `.notifyOthersOnDeactivation`) brings the rider's music back up. Skipped or failed while recording — the music just
    /// stays ducked until the next idle. macOS no-op.
    @MainActor static func endDucking() {
        #if os(iOS)
        guard !recorderRunning else { return }
        let session = AVAudioSession.sharedInstance()
        try? session.setActive(false, options: .notifyOthersOnDeactivation)
        #endif
    }

    public static func requestMicrophone() async -> Bool {
        await AVAudioApplication.requestRecordPermission()
    }
}
