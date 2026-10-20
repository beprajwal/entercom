import Foundation

/// Live Activity updates at most twice a second (spec §4.3): a burst of
/// reducer changes becomes one delivery of the latest value. `reset()` (a
/// new loop on air) drops what is pending and starts the next loop fresh;
/// a pending delivery from before a reset never runs, and never blocks the
/// next one.
@MainActor
public final class CoalescingFeed<Value> {
    public typealias Sleep = @Sendable (TimeInterval) async -> Void

    private let now: () -> Date
    private let sleep: Sleep
    private let deliver: @MainActor (Value) -> Void
    private var throttle = UpdateThrottle()
    private var latest: Value?
    private var pending: Task<Void, Never>?
    /// Bumped by `reset()`: a pending task from an older generation is void.
    private var generation = 0

    /// A delivery is waiting for the interval to pass.
    public var isPending: Bool { pending != nil }

    public init(
        now: @escaping () -> Date = { Date() },
        sleep: @escaping Sleep = { try? await Task.sleep(for: .seconds($0)) },
        deliver: @escaping @MainActor (Value) -> Void
    ) {
        self.now = now
        self.sleep = sleep
        self.deliver = deliver
    }

    /// Delivers `value` now if the interval allows, else once it has
    /// passed — then the newest value submitted meanwhile.
    public func submit(_ value: Value) {
        latest = value
        let delay = throttle.delay(now: now())
        guard delay > 0 else {
            if pending != nil {
                generation += 1 // the dropped task must not clear a later one
                pending?.cancel()
                pending = nil
            }
            return send(value)
        }
        guard pending == nil else { return }
        let generation = generation
        let sleep = sleep
        pending = Task { [weak self] in
            await sleep(delay)
            guard let self, generation == self.generation else { return }
            self.pending = nil
            guard !Task.isCancelled, let latest = self.latest else { return }
            self.send(latest)
        }
    }

    /// Something just went out another way (the request that started the
    /// activity): the next delivery waits out the interval from now, and
    /// anything pending is dropped.
    public func markSent() {
        if pending != nil {
            generation += 1
            pending?.cancel()
            pending = nil
        }
        latest = nil
        throttle.sent(at: now())
    }

    /// Drops anything pending and the interval (a new loop on air).
    public func reset() {
        generation += 1
        pending?.cancel()
        pending = nil
        latest = nil
        throttle = UpdateThrottle()
    }

    private func send(_ value: Value) {
        latest = nil
        throttle.sent(at: now())
        deliver(value)
    }
}
