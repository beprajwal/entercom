import Foundation

/// What `RogerAfterClips` needs of the earcon player (a fake in tests).
@MainActor
public protocol RogerEarcons: AnyObject {
    var isEnabled: Bool { get }
    func play(_ earcon: Earcon)
}

extension EarconPlayer: RogerEarcons {}

/// The speaker, with `roger` appended after every received clip that plays
/// to its end (Earcons board): the queue's next item waits for the beep, so
/// it's heard between clips rather than over the next one.
///
/// In the app it sits between the queue and `DuckCycle`, so a roger after
/// a ducked clip sounds within the cycle (the restore waits for it).
@MainActor
public final class RogerAfterClips: AudioOutput {
    private let inner: any AudioOutput
    private let earcons: any RogerEarcons
    /// How long the next item waits for the roger.
    public var rogerDelay: Duration = .seconds(EarconSynth.targetDuration(of: .roger) + 0.05)
    /// Length of the clip whose roger is sounding, else nil.
    private var rogerFor: Int?

    public init(inner: any AudioOutput, earcons: any RogerEarcons) {
        self.inner = inner
        self.earcons = earcons
    }

    public func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void) {
        rogerFor = nil
        // A clip resumed at (or past) its end — paused during its roger —
        // finishes without a second one.
        guard frame < samples.count else { return inner.playClip(samples, from: frame, onFinish: onFinish) }
        inner.playClip(samples, from: frame) { [weak self] in
            guard let self, self.earcons.isEnabled else { return onFinish() }
            self.rogerFor = samples.count
            self.earcons.play(.roger)
            let delay = self.rogerDelay
            Task {
                try? await Task.sleep(for: delay)
                onFinish()
            }
        }
    }

    public func pauseClip() -> Int {
        // An urgent preset arrived while the roger sounded: the clip is done.
        if let length = rogerFor {
            rogerFor = nil
            return length
        }
        return inner.pauseClip()
    }

    public func speak(_ text: String, onFinish: @escaping @MainActor () -> Void) {
        rogerFor = nil
        inner.speak(text, onFinish: onFinish)
    }

    public func stopSpeaking() {
        rogerFor = nil
        inner.stopSpeaking()
    }

    public func playbackDidBecomeIdle() {
        rogerFor = nil
        inner.playbackDidBecomeIdle()
        onIdle?()
    }

    /// Playback went idle (the lock-screen card stops showing the speaker).
    public var onIdle: (() -> Void)?
}
