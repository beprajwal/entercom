import Foundation

/// One rider somewhere in the mesh, as last heard.
public struct RosterEntry: Sendable, Equatable {
    public var nodeId: NodeID
    /// From that node's presence or hello; nil until one of those arrives
    /// (a relayed clip can reach us before the sender's presence does).
    public var name: String?
    /// Hops the most recent envelope from this node travelled; 1 = direct neighbour.
    public var hops: Int
    /// Monotonic seconds (same clock as `Messenger`'s) when any envelope from
    /// this node last arrived.
    public var lastHeard: TimeInterval

    public init(nodeId: NodeID, name: String?, hops: Int, lastHeard: TimeInterval) {
        self.nodeId = nodeId
        self.name = name
        self.hops = hops
        self.lastHeard = lastHeard
    }

    /// Signal-age bars (of 4): 4 while heard within the last presence
    /// interval, 2 up to a minute, 1 beyond. A function of `now`, not stored,
    /// so the UI can redraw ageing bars between events.
    public func segments(now: TimeInterval) -> Int {
        let age = now - lastHeard
        if age < 10 { return 4 }
        if age <= 60 { return 2 }
        return 1
    }
}

/// Everyone the local node has heard from, directly or over relays.
/// Pure value type: time is passed in, so tests drive it without a clock.
public struct Roster: Sendable {
    /// Entries silent for longer than this are dropped by `sweep`.
    public static let maxAge: TimeInterval = 5 * 60

    public let localNode: NodeID
    private var byNode: [NodeID: RosterEntry] = [:]

    public init(localNode: NodeID) {
        self.localNode = localNode
    }

    /// Records an envelope from `node`. `name` is nil for envelopes that
    /// don't carry one, which keeps the last known name. The local node is
    /// ignored: relays can echo our own messages back in principle.
    public mutating func heard(node: NodeID, name: String?, hops: Int, at now: TimeInterval) {
        guard node != localNode else { return }
        let knownName = name ?? byNode[node]?.name
        byNode[node] = RosterEntry(nodeId: node, name: knownName, hops: hops, lastHeard: now)
    }

    public func segments(for node: NodeID, now: TimeInterval) -> Int? {
        byNode[node]?.segments(now: now)
    }

    /// Drops entries older than `maxAge`. Returns whether any were removed.
    @discardableResult
    public mutating func sweep(now: TimeInterval) -> Bool {
        let before = byNode.count
        byNode = byNode.filter { now - $0.value.lastHeard <= Self.maxAge }
        return byNode.count != before
    }

    /// Live entries, nearest first, then by name (node ID breaks ties so the
    /// order is stable). Entries past `maxAge` are hidden even before the
    /// next sweep removes them.
    public func entries(now: TimeInterval) -> [RosterEntry] {
        byNode.values
            .filter { now - $0.lastHeard <= Self.maxAge }
            .sorted { a, b in
                if a.hops != b.hops { return a.hops < b.hops }
                let an = a.name ?? "", bn = b.name ?? ""
                if an != bn { return an < bn }
                return a.nodeId < b.nodeId
            }
    }
}
