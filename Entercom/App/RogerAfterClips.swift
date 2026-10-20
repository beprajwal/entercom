import EntercomVoice
import Foundation

/// The speaker, with `roger` appended after every received clip that plays
/// to its end (Earcons board): the queue's next item waits for the beep, so
/// it's heard between clips rather than over the next one.
@MainActor
final class RogerAfterClips: AudioOutput {
    private let inner: SystemAudioOutput
    private let earcons: EarconPlayer
    /// Length of the clip whose roger is sounding, else nil.
    private var rogerFor: Int?

    init(inner: SystemAudioOutput, earcons: EarconPlayer) {
        self.inner = inner
        self.earcons = earcons
    }

    func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void) {
        rogerFor = nil
        // A clip resumed at (or past) its end — paused during its roger —
        // finishes without a second one.
        guard frame < samples.count else { return inner.playClip(samples, from: frame, onFinish: onFinish) }
        inner.playClip(samples, from: frame) { [weak self] in
            guard let self, self.earcons.isEnabled else { return onFinish() }
            self.rogerFor = samples.count
            self.earcons.play(.roger)
            Task {
                try? await Task.sleep(for: .seconds(EarconSynth.targetDuration(of: .roger) + 0.05))
                onFinish()
            }
        }
    }

    func pauseClip() -> Int {
        // An urgent preset arrived while the roger sounded: the clip is done.
        if let length = rogerFor {
            rogerFor = nil
            return length
        }
        return inner.pauseClip()
    }

    func speak(_ text: String, onFinish: @escaping @MainActor () -> Void) {
        rogerFor = nil
        inner.speak(text, onFinish: onFinish)
    }

    func stopSpeaking() {
        rogerFor = nil
        inner.stopSpeaking()
    }

    func playbackDidBecomeIdle() {
        rogerFor = nil
        inner.playbackDidBecomeIdle()
        onIdle?()
    }

    /// Playback went idle (the lock-screen card stops showing the speaker).
    var onIdle: (() -> Void)?
}
