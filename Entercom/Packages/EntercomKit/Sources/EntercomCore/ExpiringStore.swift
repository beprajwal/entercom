import Foundation

/// Values keyed by msgId, forgotten after `maxAge` seconds or once more than
/// `capacity` are held (oldest first), whichever bites first. Time is
/// injected, like `DedupCache`, so tests drive expiry with a manual clock.
///
/// A value can arrive already aged (`insert(_:_:now:age:)`): a carried
/// message's life counts from its origin, not from when we got it, so
/// passing it node to node never extends it.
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

    /// Stores `value` under `id`, `age` seconds old already, unless it is
    /// already held (the first copy wins and keeps its age) or already past
    /// `maxAge`. Returns whether it was stored.
    @discardableResult
    mutating func insert(_ id: UInt64, _ value: Value, now: TimeInterval, age: TimeInterval = 0) -> Bool {
        evict(now: now)
        guard values[id] == nil, age <= maxAge else { return false }
        values[id] = (value, now - max(age, 0))
        order.append(id)
        if order.count > capacity { values[order.removeFirst()] = nil }
        return true
    }

    /// Changes the live value under `id` in place and returns `body`'s
    /// result, or nil (without calling `body`) when there is none.
    @discardableResult
    mutating func modify<R>(_ id: UInt64, now: TimeInterval, _ body: (inout Value) -> R) -> R? {
        evict(now: now)
        guard var entry = values[id] else { return nil }
        let result = body(&entry.value)
        values[id] = entry
        return result
    }

    /// Whether a live value is held under `id`.
    mutating func contains(_ id: UInt64, now: TimeInterval) -> Bool {
        evict(now: now)
        return values[id] != nil
    }

    /// Every live value, most recently stored first.
    mutating func newestFirst(now: TimeInterval) -> [Value] {
        evict(now: now)
        return order.reversed().compactMap { values[$0]?.value }
    }

    /// Values can arrive pre-aged, so expiry isn't in insertion order: scan
    /// them all (at most `capacity`).
    private mutating func evict(now: TimeInterval) {
        let expired = values.filter { now - $0.value.storedAt > maxAge }.keys
        guard !expired.isEmpty else { return }
        for id in expired { values[id] = nil }
        order.removeAll { values[$0] == nil }
    }
}
