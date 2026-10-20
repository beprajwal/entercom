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
    /// This output's audio session hold (from the first sound of a run
    /// until the queue goes idle).
    private var hold: SessionHold?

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
        holdSession()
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
        holdSession()
        synthesizer.speak(AVSpeechUtterance(string: text))
    }

    public func stopSpeaking() {
        speechDone = nil
        synthesizer.stopSpeaking(at: .immediate)
    }

    public func playbackDidBecomeIdle() {
        // A running engine counts as session I/O: stop it before giving the
        // session back. `playClip` restarts it.
        engine.stop()
        guard let hold else { return }
        self.hold = nil
        AudioSetup.release(hold)
    }

    private func holdSession() {
        if let hold, AudioSetup.isCurrent(hold) {
            AudioSetup.activate() // a call or Siri may have deactivated it
        } else {
            hold = AudioSetup.acquire() // none yet, or voided by a reset
        }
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

/// One outstanding audio session hold (`AudioSetup.acquire`).
public struct SessionHold: Sendable, Equatable {
    let epoch: Int
}

/// Platform audio setup and permissions.
///
/// **Session holds.** Every part that sounds or listens — clip playback,
/// earcons, the PTT recorder, the app's hands-free listener — takes a hold
/// on the session while it is busy (`acquire()`) and gives it back when done
/// (`release()`). The session is active while any hold is outstanding, and
/// is deactivated (bringing the rider's ducked music back up) only when the
/// last hold goes: deactivating stops all running I/O even as it reports
/// busy, so no part may deactivate under another's live engine or mic.
public enum AudioSetup {
    /// iOS: record + play together (`.default` mode), Bluetooth
    /// headphones allowed, speaker by default. Mode is `.default`, not
    /// `.voiceChat`: voice-chat mode routes like a phone call (mono call
    /// speaker at call volume — found on device), and its echo cancellation
    /// isn't used by AVAudioEngine without `setVoiceProcessingEnabled` anyway.
    ///
    /// `mixWithOthers: false` (default) ducks the rider's music while the
    /// session is active — i.e. only while something plays or the mic is live.
    /// `true` (wake word on: the mic is live the whole ride) mixes without
    /// ducking, or the music would stay dipped for the whole ride.
    ///
    /// Set it at launch, and again only with every engine stopped: changing
    /// the category while an engine runs posts AVAudioEngineConfigurationChange,
    /// which stops the engine and silently cuts the clip that just started.
    /// Ducking itself comes from *activation* alone (see the holds above).
    /// macOS needs no session.
    public static func configureSession(mixWithOthers: Bool = false) throws {
        #if os(iOS)
        // A mixable session may reactivate from the background while the
        // rider's music plays (a non-mixable one is refused); both option
        // sets below are mixable.
        let session = AVAudioSession.sharedInstance()
        var options: AVAudioSession.CategoryOptions = [.allowBluetoothA2DP, .defaultToSpeaker]
        options.insert(mixWithOthers ? .mixWithOthers : .duckOthers)
        try session.setCategory(.playAndRecord, mode: .default, options: options)
        #endif
    }

    /// Re-activates the session after an interruption ends (the system
    /// leaves it inactive) — only if something still holds it, so an idle
    /// app doesn't keep the music ducked. macOS has no session.
    @MainActor public static func activate() {
        #if os(iOS)
        guard holds > 0 else { return }
        do {
            try AVAudioSession.sharedInstance().setActive(true)
        } catch {
            return
        }
        onActivated?()
        #endif
    }

    /// Called after `activate()` re-activated the session (an interruption
    /// is over): a standby mic stopped by it can start again.
    @MainActor public static var onActivated: (() -> Void)?

    /// Outstanding session holds (see the type's doc).
    @MainActor public private(set) static var holds = 0
    /// Bumped by `resetHolds()`: holds taken before it are void.
    @MainActor private static var epoch = 0

    /// Media services were reset (iOS `mediaServicesWereResetNotification`):
    /// the session and every engine on it are new, so every hold is void.
    /// Zeroes the count and starts a new epoch — a hold from before, given
    /// back late, is ignored instead of counting against holds taken
    /// since. The app then re-applies the category and restarts what it
    /// needs (each restart takes a fresh hold).
    @MainActor public static func resetHolds() {
        holds = 0
        epoch += 1
    }

    /// Whether `hold` was taken since the last reset (still counts).
    @MainActor public static func isCurrent(_ hold: SessionHold) -> Bool { hold.epoch == epoch }

    /// Whether anything holds the session (a sound playing, a mic live).
    @MainActor public static var isHeld: Bool { holds > 0 }

    /// Takes a hold and (re-)activates the session — a call, Siri or the
    /// last `release` may have left it inactive. Under `.duckOthers` this
    /// dips the rider's music. Give the returned hold back exactly once.
    @MainActor public static func acquire() -> SessionHold {
        holds += 1
        #if os(iOS)
        try? AVAudioSession.sharedInstance().setActive(true)
        #endif
        return SessionHold(epoch: epoch)
    }

    /// Gives a hold back. The last one deactivates the session (with
    /// `.notifyOthersOnDeactivation`, so the rider's music comes back up).
    /// A hold from before a reset is ignored.
    @MainActor public static func release(_ hold: SessionHold) {
        guard hold.epoch == epoch, holds > 0 else { return }
        holds -= 1
        guard holds == 0 else { return }
        #if os(iOS)
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        #endif
    }

    public static func requestMicrophone() async -> Bool {
        await AVAudioApplication.requestRecordPermission()
    }

    /// The microphone permission without asking: true granted, false
    /// denied, nil not asked yet. For a background launch, which must
    /// never prompt.
    public static var microphonePermission: Bool? {
        switch AVAudioApplication.shared.recordPermission {
        case .granted: true
        case .denied: false
        default: nil
        }
    }
}
