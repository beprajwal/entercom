import Foundation

/// When our own speaker sounded, on the listen pipeline's *audio clock*
/// (seconds since its first sample — the clock words are timed on).
///
/// Recognizer results trail the audio by a second or two, so "is something
/// playing now?" at arrival says little about the words in a result. This
/// keeps the intervals instead, stamped with the mic's audio time when
/// playback started and stopped, and judges each word by where it sits in
/// the audio: a word overlapping an interval (widened by `before` and
/// `after`) was our speaker,
/// not the rider. The same intervals are cut out of a command window's
/// clip, so a clip or preset played in the middle of one is never sent
/// back to the loop. Pure value type, testable.
public struct OwnAudioTimeline: Sendable, Equatable {
    /// Slack before an interval's start: sampling granularity and the
    /// recognizer's word boundaries.
    public var before: Double
    /// Slack after its end, larger: output latency (Bluetooth adds 100 ms
    /// and more), the room's ring-out and a late sample all push our audio
    /// past the moment playback reported it stopped.
    public var after: Double
    /// How far back intervals are kept (the pipeline's clip ring).
    public var horizon: Double

    private(set) var intervals: [(start: Double, end: Double?)] = []

    public init(before: Double = 0.25, after: Double = 0.5, horizon: Double = 30) {
        self.before = before
        self.after = after
        self.horizon = horizon
    }

    /// The same slack on both sides.
    public init(margin: Double, horizon: Double = 30) {
        self.init(before: margin, after: margin, horizon: horizon)
    }

    public static func == (a: Self, b: Self) -> Bool {
        a.before == b.before && a.after == b.after && a.horizon == b.horizon
            && a.intervals.elementsEqual(b.intervals) { $0.start == $1.start && $0.end == $1.end }
    }

    /// Our audio is sounding now (the last interval is open).
    public var isPlaying: Bool { intervals.last.map { $0.end == nil } ?? false }

    /// Own audio started or stopped at audio time `t`.
    public mutating func mark(playing: Bool, at t: Double) {
        guard playing != isPlaying else { return }
        if playing {
            intervals.append((t, nil))
        } else {
            intervals[intervals.count - 1].end = t
        }
        intervals.removeAll { ($0.end ?? .infinity) < t - horizon }
    }

    /// A new pipeline: its audio clock starts again at 0.
    public mutating func reset(playingNow: Bool = false) {
        intervals = playingNow ? [(0, nil)] : []
    }

    /// Whether `[start, end]` overlaps our own audio (widened by the slack).
    public func overlaps(start: Double, end: Double) -> Bool {
        intervals.contains { start <= ($0.end ?? .infinity) + after && end >= $0.start - before }
    }

    /// `segment` without the words our speaker produced; nil if nothing of
    /// the rider's is left. A segment without word timings is judged whole.
    public func filter(_ segment: TranscriptSegment) -> TranscriptSegment? {
        guard !intervals.isEmpty else { return segment }
        guard !segment.words.isEmpty else {
            return overlaps(start: segment.start, end: segment.end) ? nil : segment
        }
        let kept = segment.words.filter { !overlaps(start: $0.start, end: $0.end) }
        guard !kept.isEmpty else { return nil }
        if kept.count == segment.words.count { return segment }
        return TranscriptSegment(
            text: kept.map(\.text).joined(separator: " "), start: kept[0].start, end: kept[kept.count - 1].end,
            isFinal: segment.isFinal, words: kept
        )
    }

    /// `samples` (starting at audio time `from`, `sampleRate` Hz) with our
    /// own audio (widened by the slack) cut out.
    public func removingOwnAudio(from samples: [Float], startingAt from: Double, sampleRate: Double) -> [Float] {
        guard !intervals.isEmpty, !samples.isEmpty else { return samples }
        let to = from + Double(samples.count) / sampleRate
        var out: [Float] = []
        out.reserveCapacity(samples.count)
        var cursor = 0
        for interval in intervals {
            let cutStart = max(from, interval.start - before)
            let cutEnd = min(to, (interval.end ?? .infinity) + after)
            guard cutEnd > cutStart else { continue }
            let a = max(cursor, Int(((cutStart - from) * sampleRate).rounded(.down)))
            let b = min(samples.count, Int(((cutEnd - from) * sampleRate).rounded(.up)))
            if a > cursor { out.append(contentsOf: samples[cursor..<a]) }
            cursor = max(cursor, b)
        }
        if cursor < samples.count { out.append(contentsOf: samples[cursor...]) }
        return out
    }
}
