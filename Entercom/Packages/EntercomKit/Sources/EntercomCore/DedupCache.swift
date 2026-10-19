import Foundation

/// Remembers recently seen message IDs so a message arriving twice (over two
/// links, or re-sent by a transport) is handed up once. Bounded by count and
/// by age, whichever bites first. Time is injected (seconds on any monotonic
/// clock) so tests control it.
public struct DedupCache: Sendable {
    public let capacity: Int
    public let maxAge: TimeInterval

    private var seenAt: [UInt64: TimeInterval] = [:]
    private var order: [UInt64] = [] // insertion order, oldest first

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
        if order.count > capacity {
            seenAt[order.removeFirst()] = nil
        }
        return true
    }

    private mutating func evict(now: TimeInterval) {
        var drop = 0
        while drop < order.count, let t = seenAt[order[drop]], now - t > maxAge {
            seenAt[order[drop]] = nil
            drop += 1
        }
        if drop > 0 { order.removeFirst(drop) }
    }
}
