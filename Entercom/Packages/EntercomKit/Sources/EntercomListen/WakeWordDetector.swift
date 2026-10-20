import EntercomVoice
import Foundation

/// A wake word heard in the transcript.
public struct WakeHit: Sendable, Equatable {
    /// The variant that matched ("intercom", "enter calm", …).
    public let variant: String
    /// Audio time the wake word ended — the command window takes words from here.
    public let wordEnd: Double
    /// The segment that carried it, and how many normalised words of that
    /// segment ran up to and including the wake word: a later, untimed
    /// refinement of the same segment drops that many words by position.
    public let segmentStart: Double
    public let wordsThroughWake: Int
    /// Normalised words said after the wake word in the same breath
    /// ("entercom hazard" → "hazard").
    public let after: String
}

/// Spots "entercom" in a continuous transcript (spec §4 input tier 3).
///
/// "Entercom" is a nonce word, so the recognizer spells it many ways; on
/// device (SPIKE-03) it came back mostly as "intercom", sometimes "enter
/// calm". `variants` is the editable list of accepted spellings, matched as
/// whole words — no fuzzy matching here, because a false wake opens the mic
/// window and plays an earcon in the middle of a conversation. "intercom" is
/// a real word and the likeliest false-wake source; drop it if field data says so.
///
/// Each utterance is reported several times (volatile → refined → final)
/// and the wording can change between reports, so a hit is de-duplicated by
/// *audio time* (a wake ending within 1 s of the last one is the same
/// utterance) and debounced by wall time (2 s).
///
/// Pure logic: the engine feeds it segments; tests feed it scripted ones.
@MainActor
public final class WakeWordDetector {
    public static let defaultVariants = [
        "entercom", "enter com", "enter calm", "inter com", "intercom", "enter come",
    ]
    public static let debounce: TimeInterval = 2.0
    public static let sameUtteranceWindow: Double = 1.0

    /// Accepted spellings; edit freely (normalised on set).
    public var variants: [String] {
        didSet { normalizedVariants = Self.prepare(variants) }
    }

    private var normalizedVariants: [String]
    private let now: () -> TimeInterval
    private var lastWakeAt: TimeInterval = -.infinity
    private var lastWakeAudioEnd: Double = -.infinity
    private var ignoreBefore: Double = -.infinity

    /// - Parameter now: wall clock in seconds (monotonic); injected for tests.
    public init(variants: [String] = WakeWordDetector.defaultVariants,
                now: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }) {
        self.variants = variants
        self.normalizedVariants = Self.prepare(variants)
        self.now = now
    }

    /// The hit this segment produces, if any. Call for every result while
    /// in wake mode.
    public func ingest(_ segment: TranscriptSegment) -> WakeHit? {
        let norm = KeyMatcher.normalize(segment.text)
        guard let (variant, after) = find(in: norm) else { return nil }
        let wordEnd = Self.wordEnd(of: variant, in: segment) ?? segment.end
        guard wordEnd > ignoreBefore else { return nil }
        guard abs(wordEnd - lastWakeAudioEnd) >= Self.sameUtteranceWindow else { return nil }
        let t = now()
        guard t - lastWakeAt >= Self.debounce else { return nil }
        lastWakeAt = t
        lastWakeAudioEnd = wordEnd
        let total = KeyMatcher.words(norm).count
        return WakeHit(variant: variant, wordEnd: wordEnd, segmentStart: segment.start,
                       wordsThroughWake: total - KeyMatcher.words(after).count, after: after)
    }

    /// Ignore wake words in audio up to `audioTime` — called when a command
    /// window closes, so "entercom" said *inside* a button-opened window
    /// (whose final result often lands after the window has closed) doesn't
    /// immediately re-open one.
    public func suppress(through audioTime: Double) {
        ignoreBefore = max(ignoreBefore, audioTime)
    }

    /// Forget audio-time state: the next pipeline starts its clock at 0.
    public func resetAudioClock() {
        lastWakeAudioEnd = -.infinity
        ignoreBefore = -.infinity
    }

    /// Variant and the text after its *last* occurrence.
    func find(in norm: String) -> (String, String)? {
        let padded = " \(norm) "
        var best: (variant: String, end: String.Index)?
        for v in normalizedVariants {
            if let r = padded.range(of: " \(v) ", options: .backwards), best == nil || r.upperBound > best!.end {
                best = (v, r.upperBound)
            }
        }
        guard let best else { return nil }
        return (best.variant, String(padded[best.end...]).trimmingCharacters(in: .whitespaces))
    }

    private static func wordEnd(of variant: String, in segment: TranscriptSegment) -> Double? {
        let last = variant.split(separator: " ").last.map(String.init) ?? variant
        var end: Double?
        for word in segment.words {
            let w = KeyMatcher.normalize(word.text)
            if " \(w) ".contains(" \(last) ") || w.hasSuffix(last) { end = word.end }
        }
        return end
    }

    private static func prepare(_ variants: [String]) -> [String] {
        variants.map(KeyMatcher.normalize).filter { !$0.isEmpty }
    }
}
