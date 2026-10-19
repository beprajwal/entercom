import Foundation

/// One rider somewhere in the mesh, as last heard.
public struct RosterEntry: Sendable, Equatable {
    public var nodeId: NodeID
    /// From that node's presence or hello; nil until one of those arrives
    /// (a relayed clip can reach us before the sender's presence does).
    public var name: String?
    /// Fewest hops any recent envelope from this node travelled; 1 = direct
    /// neighbour. A longer path only takes over once the shorter one has
    /// gone unconfirmed for `Roster.freshAge` (see `Roster.heard`).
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

    /// Signal-age bars (of 4): 4 while heard within `Roster.freshAge`
    /// (1.5 presence intervals, so a presence arriving a little late doesn't
    /// flicker 4 → 2 → 4), 2 up to a minute, 1 beyond. A function of `now`,
    /// not stored, so the UI can redraw ageing bars between events.
    public func segments(now: TimeInterval) -> Int {
        let age = now - lastHeard
        if age < Roster.freshAge { return 4 }
        if age <= 60 { return 2 }
        return 1
    }
}

/// Everyone the local node has heard from, directly or over relays.
/// Pure value type: time is passed in, so tests drive it without a clock.
public struct Roster: Sendable {
    /// Entries silent for longer than this are dropped by `sweep`.
    public static let maxAge: TimeInterval = 5 * 60
    /// 1.5 × `Messenger.presenceInterval`: one presence may arrive late
    /// before the node counts as less than fresh.
    public static let freshAge: TimeInterval = 1.5 * TimeInterval(Messenger.presenceInterval.components.seconds)
    /// Most riders kept; beyond this the longest-silent entry is evicted.
    public static let maxEntries = 64

    public let localNode: NodeID
    private var byNode: [NodeID: RosterEntry] = [:]
    /// When each node's current (minimum) `hops` was last heard.
    private var hopsConfirmedAt: [NodeID: TimeInterval] = [:]

    public init(localNode: NodeID) {
        self.localNode = localNode
    }

    /// Records an envelope from `node` (duplicates too: each copy's path
    /// counts). `name` is nil for envelopes that don't carry one, which keeps
    /// the last known name. The local node is ignored: relays can echo our
    /// own messages back in principle.
    ///
    /// Hops keep the minimum heard while it is fresh: fewer or equal hops
    /// replace the value at once, more hops only once the current value was
    /// last heard over `freshAge` ago. Copies race over paths of different
    /// lengths, so "latest copy wins" would flap between them.
    ///
    /// A new node beyond `maxEntries` evicts the longest-silent entry.
    public mutating func heard(node: NodeID, name: String?, hops: Int, at now: TimeInterval) {
        guard node != localNode else { return }
        let previous = byNode[node]
        if previous == nil, byNode.count >= Self.maxEntries,
           let oldest = byNode.values.min(by: { $0.lastHeard < $1.lastHeard })?.nodeId {
            remove(oldest)
        }
        var bestHops = hops
        if let previous, previous.hops < hops,
           let confirmed = hopsConfirmedAt[node], now - confirmed <= Self.freshAge {
            bestHops = previous.hops
        } else {
            hopsConfirmedAt[node] = now
        }
        let knownName = name ?? previous?.name
        byNode[node] = RosterEntry(nodeId: node, name: knownName, hops: bestHops, lastHeard: now)
    }

    private mutating func remove(_ node: NodeID) {
        byNode[node] = nil
        hopsConfirmedAt[node] = nil
    }

    public func segments(for node: NodeID, now: TimeInterval) -> Int? {
        byNode[node]?.segments(now: now)
    }

    /// Drops entries older than `maxAge`. Returns whether any were removed.
    @discardableResult
    public mutating func sweep(now: TimeInterval) -> Bool {
        let stale = byNode.values.filter { now - $0.lastHeard > Self.maxAge }.map(\.nodeId)
        for node in stale { remove(node) }
        return !stale.isEmpty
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
