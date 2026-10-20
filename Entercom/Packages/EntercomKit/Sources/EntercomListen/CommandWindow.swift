import EntercomVoice
import Foundation

/// What a command window produced.
public enum CommandResult: Sendable, Equatable {
    /// The rider said one of the loop's preset labels (returned as given).
    case preset(String)
    /// Speech but no preset: the recorded audio (16 kHz mono Float32, the
    /// `OpusCodec.pcmFormat` of EntercomVoice) goes out as a voice clip.
    case clip([Float])
    /// Nothing was said before the window timed out.
    case silence
    /// Cancelled (second earbud press, interruption, engine stopped).
    case cancelled
}

/// The command window's decision logic, with no audio, timers or Speech
/// types: feed it transcript segments and clock ticks, it says when to close
/// and with what. `CommandListener` drives it in the app; tests drive it with
/// scripted events and a fake clock.
///
/// Timing (SPIKE-03, tuned on device):
/// - **End of speech**: close `endOfSpeech` (1.2 s) after the last *new*
///   words. Waiting out a fixed 4 s made every preset feel slow.
/// - **Nobody spoke**: close as silence at `noSpeechTimeout` (4 s) plus
///   `recognizerGrace` (0.7 s) — results trail the audio, so a word said at
///   3.9 s needs a moment to show up.
/// - **Still talking**: hard cap `hardCap` (10 s, the PTT clip limit).
/// - **Instant preset**: a *final* result whose whole utterance is exactly a
///   preset closes at once — no end-of-speech wait for a crisp "hazard".
public struct CommandWindow: Sendable {
    public struct Timing: Sendable, Equatable {
        public var endOfSpeech: TimeInterval = 1.2
        public var noSpeechTimeout: TimeInterval = 4.0
        public var recognizerGrace: TimeInterval = 0.7
        public var hardCap: TimeInterval = 10.0
        /// Words starting up to this long before the boundary still count
        /// (the recognizer's word starts are approximate).
        public var boundarySlack: Double = 0.15
        /// Free words allowed beside a preset ("uh, hazard").
        public var maxExtraWords: Int = 2

        public init() {}
    }

    /// Where the rider's command starts in the audio.
    public struct Boundary: Sendable, Equatable {
        /// Audio time from which words belong to the command.
        public let audioStart: Double
        /// For wake-opened windows: the segment carrying the wake word and the
        /// word count through the wake word (position fallback for untimed
        /// refinements of that segment).
        public let wakeSegmentStart: Double?
        public let wordsThroughWake: Int

        public init(audioStart: Double, wakeSegmentStart: Double? = nil, wordsThroughWake: Int = 0) {
            self.audioStart = audioStart
            self.wakeSegmentStart = wakeSegmentStart
            self.wordsThroughWake = wordsThroughWake
        }

        public init(wake: WakeHit) {
            self.init(audioStart: wake.wordEnd, wakeSegmentStart: wake.segmentStart,
                      wordsThroughWake: wake.wordsThroughWake)
        }
    }

    /// The decision, before audio is attached.
    public enum Outcome: Sendable, Equatable {
        case preset(String)
        case speech
        case silence
    }

    public let matcher: KeyMatcher
    public let boundary: Boundary
    public let timing: Timing
    public let openedAt: TimeInterval

    /// Post-boundary text per segment, keyed by the segment's start (ms).
    private var heardBySegment: [Int: String] = [:]
    /// Everything heard so far in the window, in audio order.
    public private(set) var heard = ""
    /// Wall time new words last arrived.
    public private(set) var lastNewWordsAt: TimeInterval?
    /// Audio time the last heard word ended — trims the clip's silent tail.
    public private(set) var lastWordEnd: Double?
    public private(set) var outcome: Outcome?

    public init(matcher: KeyMatcher, boundary: Boundary, openedAt: TimeInterval, timing: Timing = Timing()) {
        self.matcher = matcher
        self.boundary = boundary
        self.openedAt = openedAt
        self.timing = timing
    }

    public var isOpen: Bool { outcome == nil }

    /// Takes a recognizer result. Returns the outcome if this closes the window.
    @discardableResult
    public mutating func ingest(_ segment: TranscriptSegment, now: TimeInterval) -> Outcome? {
        guard isOpen else { return nil }
        let post = postBoundaryText(segment)
        let key = Int((segment.start * 1000).rounded())
        if segment.isFinal {
            // A final result supersedes any guesses that started inside it.
            let lo = key, hi = Int((segment.end * 1000).rounded())
            heardBySegment = heardBySegment.filter { $0.key == lo || $0.key < lo || $0.key >= hi }
        }
        if post.isEmpty { heardBySegment[key] = nil } else { heardBySegment[key] = post }
        let joined = heardBySegment.sorted { $0.key < $1.key }.map(\.value).joined(separator: " ")
        if joined != heard {
            if !joined.isEmpty { lastNewWordsAt = now }
            heard = joined
        }
        if !post.isEmpty {
            let end = segment.words.filter { $0.start >= boundary.audioStart - timing.boundarySlack }
                .map(\.end).max() ?? segment.end
            lastWordEnd = max(lastWordEnd ?? end, end)
        }
        if segment.isFinal, let label = matcher.exactUtterance(heard) {
            return close(.preset(label))
        }
        return nil
    }

    /// Advances time. Returns the outcome if the window closes now.
    @discardableResult
    public mutating func tick(now: TimeInterval) -> Outcome? {
        guard isOpen, let deadline = nextDeadline else { return nil }
        // Tolerance so a tick scheduled for the deadline isn't lost to
        // floating-point rounding.
        guard now >= deadline - 1e-6 else { return nil }
        return close(heard.isEmpty ? .silence : decide())
    }

    /// The earliest wall time `tick` could close the window — for a timer
    /// that sleeps instead of polling.
    public var nextDeadline: TimeInterval? {
        guard isOpen else { return nil }
        if let last = lastNewWordsAt, !heard.isEmpty {
            return min(last + timing.endOfSpeech, openedAt + timing.hardCap)
        }
        return openedAt + timing.noSpeechTimeout + timing.recognizerGrace
    }

    private mutating func close(_ o: Outcome) -> Outcome {
        outcome = o
        return o
    }

    private func decide() -> Outcome {
        matcher.matchCommand(heard, maxExtraWords: timing.maxExtraWords).map(Outcome.preset) ?? .speech
    }

    /// Words of `segment` that belong to the command: by each word's audio
    /// time when the result is timed; by position (dropping the wake words)
    /// for an untimed refinement of the wake segment; whole when the segment
    /// itself starts after the boundary.
    func postBoundaryText(_ segment: TranscriptSegment) -> String {
        let cutoff = boundary.audioStart - timing.boundarySlack
        var post = ""
        if !segment.words.isEmpty {
            post = KeyMatcher.normalize(segment.words.filter { $0.start >= cutoff }.map(\.text).joined(separator: " "))
        } else if let wakeStart = boundary.wakeSegmentStart, abs(segment.start - wakeStart) < 0.05 {
            post = KeyMatcher.words(KeyMatcher.normalize(segment.text))
                .dropFirst(boundary.wordsThroughWake).joined(separator: " ")
        }
        if post.isEmpty, segment.start >= cutoff { post = KeyMatcher.normalize(segment.text) }
        return post
    }
}
