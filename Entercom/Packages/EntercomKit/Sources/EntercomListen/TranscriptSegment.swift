import Foundation

/// One recognizer result, stripped of Speech-framework types so the wake and
/// command logic can be driven by scripted events in tests.
///
/// SpeechAnalyzer reports each stretch of audio several times — volatile
/// guesses, refined guesses, then a final result — all with the same `start`.
/// Times are seconds on the *analyzer's audio clock* (0 = first sample fed to
/// the current pipeline), not wall time: audio time survives the
/// recognizer's lag and rewording, which is why words are chosen by it.
public struct TranscriptSegment: Sendable, Equatable {
    /// A word (one attributed run) and where it sits in the audio.
    public struct Word: Sendable, Equatable {
        public let text: String
        public let start: Double
        public let end: Double

        public init(_ text: String, start: Double, end: Double) {
            self.text = text
            self.start = start
            self.end = end
        }
    }

    public let text: String
    public let start: Double
    public let end: Double
    public let isFinal: Bool
    /// Runs that carried an audio time range. Volatile results often carry
    /// none, so this can be empty while `text` isn't.
    public let words: [Word]

    public init(text: String, start: Double, end: Double, isFinal: Bool, words: [Word] = []) {
        self.text = text
        self.start = start
        self.end = end
        self.isFinal = isFinal
        self.words = words
    }

    /// Convenience for tests and simple callers: evenly timed words.
    public static func timed(_ text: String, start: Double, end: Double, isFinal: Bool) -> TranscriptSegment {
        let parts = text.split(separator: " ").map(String.init)
        let step = parts.isEmpty ? 0 : (end - start) / Double(parts.count)
        let words = parts.enumerated().map { i, w in
            Word(w, start: start + Double(i) * step, end: start + Double(i + 1) * step)
        }
        return TranscriptSegment(text: text, start: start, end: end, isFinal: isFinal, words: words)
    }
}
