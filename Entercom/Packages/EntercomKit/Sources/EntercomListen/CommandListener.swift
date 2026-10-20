import EntercomVoice
import Foundation

/// What opened a command window.
public enum ListenTrigger: Sendable, Equatable {
    /// "entercom" heard (input tier 3).
    case wake
    /// Earbud / headset button or an on-screen control (input tier 2).
    case button
}

/// Runs one command window: feeds recognizer results into a
/// `CommandWindow`, keeps its deadline timer, and on close turns the outcome
/// into a `CommandResult` — attaching the recorded audio when the rider
/// talked but said no preset.
///
/// It owns no audio itself: `HandsFreeEngine` holds the one mic + analyzer
/// pipeline (shared with wake listening, so there is no hand-over gap
/// between "entercom" and the command) and hands this listener its results
/// and a way to cut a clip. That split also makes the listener testable with
/// a fake clock and scripted transcripts.
@MainActor
public final class CommandListener {
    /// Silence kept after the last word when cutting a clip, so it doesn't
    /// end mid-syllable.
    public static let clipTail: Double = 0.4
    /// Longest clip (matches EntercomVoice's PTT limit).
    public static let maxClipSeconds: Double = 10

    public let trigger: ListenTrigger
    public private(set) var window: CommandWindow
    public private(set) var result: CommandResult?

    private let now: () -> TimeInterval
    private let audioNow: () -> Double
    private let cutClip: (_ from: Double, _ to: Double) -> [Float]
    private let onFinish: (CommandResult) -> Void
    private var timer: Task<Void, Never>?

    /// - Parameters:
    ///   - now: wall clock (monotonic seconds).
    ///   - audioNow: current audio time of the pipeline.
    ///   - cutClip: samples between two audio times (16 kHz mono).
    ///   - onFinish: called exactly once, with the result.
    public init(matcher: KeyMatcher, boundary: CommandWindow.Boundary, trigger: ListenTrigger,
                timing: CommandWindow.Timing = .init(),
                now: @escaping () -> TimeInterval,
                audioNow: @escaping () -> Double,
                cutClip: @escaping (_ from: Double, _ to: Double) -> [Float],
                onFinish: @escaping (CommandResult) -> Void) {
        self.trigger = trigger
        self.now = now
        self.audioNow = audioNow
        self.cutClip = cutClip
        self.onFinish = onFinish
        window = CommandWindow(matcher: matcher, boundary: boundary, openedAt: now(), timing: timing)
    }

    public var isOpen: Bool { result == nil }
    /// Live text for the listening screen.
    public var heard: String { window.heard }

    public func ingest(_ segment: TranscriptSegment) {
        guard isOpen else { return }
        if let outcome = window.ingest(segment, now: now()) { finish(outcome) } else { rearm() }
    }

    /// Checks the deadlines; the timer calls this, tests call it directly.
    public func tick() {
        guard isOpen else { return }
        if let outcome = window.tick(now: now()) { finish(outcome) }
    }

    public func cancel() {
        guard isOpen else { return }
        complete(.cancelled)
    }

    /// Starts the deadline timer (sleeps to the window's next deadline;
    /// re-armed whenever new words move it).
    public func startTimer() {
        rearm(force: true)
    }

    private var timerArmed = false

    private func rearm(force: Bool = false) {
        guard force || timerArmed, isOpen, let deadline = window.nextDeadline else { return }
        timerArmed = true
        timer?.cancel()
        let delay = max(0.02, deadline - now())
        timer = Task { [weak self] in
            try? await Task.sleep(for: .seconds(delay))
            guard !Task.isCancelled, let self else { return }
            self.tick()
            if self.isOpen { self.rearm() }
        }
    }

    private func finish(_ outcome: CommandWindow.Outcome) {
        switch outcome {
        case .preset(let label): complete(.preset(label))
        case .silence: complete(.silence)
        case .speech:
            let range = Self.clipRange(boundary: window.boundary.audioStart, lastWordEnd: window.lastWordEnd,
                                       audioNow: audioNow())
            let samples = cutClip(range.from, range.to)
            complete(samples.isEmpty ? .silence : .clip(samples))
        }
    }

    private func complete(_ r: CommandResult) {
        result = r
        timer?.cancel()
        timer = nil
        onFinish(r)
    }

    /// Audio span of the clip: from the boundary (wake word end / press) to
    /// just after the last word — not to "now", which is ~1.2 s of the
    /// silence that closed the window — capped at `maxClipSeconds`.
    public static func clipRange(boundary: Double, lastWordEnd: Double?, audioNow: Double,
                                 tail: Double = clipTail, maxSeconds: Double = maxClipSeconds) -> (from: Double, to: Double) {
        let from = max(0, boundary)
        var to = audioNow
        if let last = lastWordEnd { to = min(audioNow, last + tail) }
        to = min(max(to, from), from + maxSeconds)
        return (from, to)
    }
}
