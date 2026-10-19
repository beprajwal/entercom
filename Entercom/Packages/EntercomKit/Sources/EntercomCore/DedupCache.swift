import Foundation

/// Remembers recently seen message IDs so a message arriving twice (over two
/// links, or re-sent by a transport) is handed up once. Bounded by count and
/// by age, whichever bites first. Time is injected (seconds on any monotonic
/// clock) so tests control it.
///
/// Inserts and evictions are amortised O(1) (a FIFO with a moving head), so
/// a large capacity costs memory, not time.
public struct DedupCache: Sendable {
    public let capacity: Int
    public let maxAge: TimeInterval

    private var seenAt: [UInt64: TimeInterval] = [:]
    /// Insertion order, oldest first, from `head` on; slots before `head`
    /// are already forgotten and compacted away now and then.
    private var order: [UInt64] = []
    private var head = 0

    public init(capacity: Int = 500, maxAge: TimeInterval = 15 * 60) {
        self.capacity = capacity
        self.maxAge = maxAge
    }

    public var count: Int { seenAt.count }

    /// Returns true and records `id` if it hasn't been seen (within limits);
    /// returns false for a duplicate.
    public mutating func insertIfNew(_ id: UInt64, now: TimeInterval) -> Bool {
        evict(now: now)
        guard seenAt[id] == nil else { return false }
        seenAt[id] = now
        order.append(id)
        if seenAt.count > capacity { forgetOldest() }
        compact()
        return true
    }

    private mutating func evict(now: TimeInterval) {
        while head < order.count, let t = seenAt[order[head]], now - t > maxAge { forgetOldest() }
    }

    private mutating func forgetOldest() {
        seenAt[order[head]] = nil
        head += 1
    }

    private mutating func compact() {
        guard head >= 256, head * 2 >= order.count else { return }
        order.removeFirst(head)
        head = 0
    }
}
