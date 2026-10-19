import Foundation

/// Values keyed by msgId, forgotten after `maxAge` seconds or once more than
/// `capacity` are held (oldest first), whichever bites first. Time is
/// injected, like `DedupCache`, so tests drive expiry with a manual clock.
///
/// Both bounds matter on a phone: a long ride sends presets for hours, and
/// whatever the messenger keeps per message (delivery tracking, frames for
/// replay) must not grow with it.
struct ExpiringStore<Value: Sendable>: Sendable {
    let capacity: Int
    let maxAge: TimeInterval

    private var values: [UInt64: (value: Value, storedAt: TimeInterval)] = [:]
    private var order: [UInt64] = [] // insertion order, oldest first

    init(capacity: Int, maxAge: TimeInterval) {
        self.capacity = capacity
        self.maxAge = maxAge
    }

    var count: Int { values.count }

    /// Stores `value` under `id` unless it is already held (the first copy
    /// wins and keeps its age). Returns whether it was stored.
    @discardableResult
    mutating func insert(_ id: UInt64, _ value: Value, now: TimeInterval) -> Bool {
        evict(now: now)
        guard values[id] == nil else { return false }
        values[id] = (value, now)
        order.append(id)
        if order.count > capacity { values[order.removeFirst()] = nil }
        return true
    }

    /// Changes the live value under `id` in place and returns `body`'s
    /// result, or nil (without calling `body`) when there is none.
    mutating func modify<R>(_ id: UInt64, now: TimeInterval, _ body: (inout Value) -> R) -> R? {
        evict(now: now)
        guard var entry = values[id] else { return nil }
        let result = body(&entry.value)
        values[id] = entry
        return result
    }

    /// Every live value, most recently stored first.
    mutating func newestFirst(now: TimeInterval) -> [Value] {
        evict(now: now)
        return order.reversed().compactMap { values[$0]?.value }
    }

    private mutating func evict(now: TimeInterval) {
        var drop = 0
        while drop < order.count, let entry = values[order[drop]], now - entry.storedAt > maxAge {
            values[order[drop]] = nil
            drop += 1
        }
        if drop > 0 { order.removeFirst(drop) }
    }
}
