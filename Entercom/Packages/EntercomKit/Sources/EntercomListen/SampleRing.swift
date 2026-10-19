import Foundation

/// The last few seconds of mic audio, addressed by absolute frame index
/// (frames since the pipeline started = audio time × sample rate).
///
/// Why a ring and not "start recording when the window opens": the wake
/// word is recognised a few hundred ms after it was said, and riders say
/// "entercom, bridge is out" in one breath. Keeping a rolling buffer lets the
/// clip start exactly at the wake word's end (or the button press), on the
/// same audio clock the recognizer's word times use.
public struct SampleRing: Sendable {
    public let capacity: Int
    private var storage: [Float]
    /// Total frames ever appended.
    public private(set) var written = 0

    public init(capacity: Int) {
        precondition(capacity > 0)
        self.capacity = capacity
        storage = Array(repeating: 0, count: capacity)
    }

    /// Oldest frame index still held.
    public var oldest: Int { max(0, written - capacity) }

    public mutating func append(_ samples: UnsafeBufferPointer<Float>) {
        var src = samples[...]
        // More than a ring's worth: only the tail survives.
        if src.count > capacity {
            written += src.count - capacity
            src = src.suffix(capacity)
        }
        for s in src {
            storage[written % capacity] = s
            written += 1
        }
    }

    public mutating func append(_ samples: [Float]) {
        samples.withUnsafeBufferPointer { append($0) }
    }

    /// Frames `[from, to)`, clamped to what is still held.
    public func slice(from: Int, to: Int) -> [Float] {
        let lo = max(from, oldest), hi = min(to, written)
        guard lo < hi else { return [] }
        var out: [Float] = []
        out.reserveCapacity(hi - lo)
        for i in lo..<hi { out.append(storage[i % capacity]) }
        return out
    }
}
