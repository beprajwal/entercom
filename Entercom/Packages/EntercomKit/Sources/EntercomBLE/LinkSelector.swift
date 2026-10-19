import Foundation

/// Decides which BLE peers to hold central-role links to: at most
/// `maxLinks`, the strongest by RSSI, swapping only for a clear and lasting
/// gain.
///
/// Why a cap: each BLE central link costs connection-interval airtime, and a
/// phone in a group of ten can't serve nine links well. Three strong links
/// keep the mesh connected (relays carry the rest) without starving them.
///
/// Why so reluctant to swap: RSSI jitters by several dB from one reading to
/// the next, and every swap costs a reconnect, a hello, a presence and a
/// replay. Four defences, each cheap:
/// - **Smoothing.** Each peer's RSSI is an exponential average
///   (`smoothing` = weight of the newest sample), a plain mean over its
///   first few samples so that one noisy first reading doesn't stand for a
///   newcomer's strength. A peer we're linked to is
///   fed only `readRSSI` samples from the connection: scan RSSI of a
///   connected peer comes from its advertising, which iOS coalesces and
///   reports late, so it would drag the average with stale values.
/// - **Hysteresis.** A candidate must beat the weakest link by
///   `hysteresisDB`, so after a swap the dropped peer can't win its slot
///   back on the same readings.
/// - **Minimum link age.** A link younger than `minLinkAge` is never the one
///   dropped: it has barely finished its hello and replay.
/// - **Two wins.** The same candidate must come out ahead on `winsToSwap`
///   consecutive evaluations; one lucky reading isn't enough. Wins count
///   against the weakest unpinned link even while it is too young to drop,
///   so a clearly stronger peer swaps in as soon as the link comes of age.
///
/// Why the exceptions to the cap: the cap must never be what cuts a rider
/// off. Two ways it could:
/// - **Lonely fallback.** Normally only the lower node ID connects as
///   central, so a peer with a lower ID is left to connect to us — but with
///   its own cap full it may never. A lower-ID peer we backed off from
///   (`deferToPeer`) that still has no link to us after `lonelyAfter`
///   becomes an ordinary candidate again if it is a sole path (see below):
///   the transport then connects anyway, and the peer's peripheral side
///   accepts it. One we can reach through a neighbour stays deferred —
///   otherwise every node with a spare slot would add links toward lower
///   IDs that connect nothing new, and pile uncapped peripheral-role links
///   onto the lowest IDs.
/// - **Sole-path admission.** A candidate that is our only way to its node
///   (`solePath`: not in the roster, or listed by none of our neighbours) is
///   connected even at the cap, up to `ceiling` (`maxLinks + solePathExtra`).
///   Over the cap, links whose node has another path again are let go
///   (`disconnect`), weakest first, once old enough.
///
/// Pure value type: CoreBluetooth only feeds it readings and carries out its
/// decisions, so the policy is unit-tested without radios. Time is passed in.
public struct LinkSelector<ID: Hashable & Sendable>: Sendable {
    public enum Decision: Equatable, Sendable {
        /// Below the cap: open a link to this candidate.
        case connect(ID)
        /// At the cap: close `drop`, then open `connect`.
        case swap(drop: ID, connect: ID)
        /// Over the cap: close this link (its node has another path).
        case disconnect(ID)
    }

    /// Where an RSSI sample came from.
    public enum Source: Sendable {
        /// Scan (advertising) RSSI; ignored for peers we're linked to.
        case scan
        /// `readRSSI` on a live connection.
        case read
    }

    public let maxLinks: Int
    public let hysteresisDB: Int
    public let evaluationInterval: TimeInterval
    /// Weight of the newest sample in each peer's RSSI average (1 = no smoothing).
    public let smoothing: Double
    /// A link this young is never dropped for a swap.
    public let minLinkAge: TimeInterval
    /// Consecutive evaluations the same candidate must win before a swap.
    public let winsToSwap: Int
    /// How long a lower-ID peer gets to connect to us before we connect to it.
    public let lonelyAfter: TimeInterval
    /// Links allowed over `maxLinks` for candidates that are a node's only path.
    public let solePathExtra: Int
    /// Hard limit on central links, sole paths included.
    public var ceiling: Int { maxLinks + solePathExtra }

    private var lastEvaluation: TimeInterval?
    private var averages: [ID: (value: Double, samples: Int)] = [:]
    /// When each held link came up (`linkUp`).
    private var linkedSince: [ID: TimeInterval] = [:]
    /// The candidate that won the last evaluation, and how many in a row.
    private var challenger: (id: ID, wins: Int)?
    /// When we first backed off from each lower-ID peer.
    private var deferredAt: [ID: TimeInterval] = [:]
    /// Order peers were first heard in: the tie-break.
    private var ordinals: [ID: Int] = [:]
    private var nextOrdinal = 0

    /// What an unread peer counts as (CoreBluetooth's "unavailable" floor).
    static var unknownRSSI: Double { -127 }

    public init(
        maxLinks: Int = 3, hysteresisDB: Int = 6, evaluationInterval: TimeInterval = 10,
        smoothing: Double = 0.3, minLinkAge: TimeInterval = 45, winsToSwap: Int = 2,
        lonelyAfter: TimeInterval = 25, solePathExtra: Int = 2
    ) {
        self.maxLinks = maxLinks
        self.hysteresisDB = hysteresisDB
        self.evaluationInterval = evaluationInterval
        self.smoothing = smoothing
        self.minLinkAge = minLinkAge
        self.winsToSwap = max(winsToSwap, 1)
        self.lonelyAfter = lonelyAfter
        self.solePathExtra = max(solePathExtra, 0)
    }

    /// Whether a newly discovered peer may be connected right away.
    public func admits(connectedCount: Int) -> Bool { connectedCount < maxLinks }

    /// Feeds one RSSI sample (dBm). Scan samples of linked peers are ignored.
    public mutating func observe(_ id: ID, rssi: Int, from source: Source) {
        noteHeard(id)
        if source == .scan, linkedSince[id] != nil { return }
        let sample = Double(rssi)
        let samples = (averages[id]?.samples ?? 0) + 1
        let weight = max(smoothing, 1 / Double(samples))
        averages[id] = (weight * sample + (1 - weight) * (averages[id]?.value ?? sample), samples)
    }

    /// The smoothed RSSI of `id`, if it has been heard.
    public func rssi(of id: ID) -> Double? { averages[id]?.value }

    /// A link to `id` came up: from now on only `readRSSI` feeds its
    /// average, and it can't be dropped for `minLinkAge`.
    public mutating func linkUp(_ id: ID, now: TimeInterval) {
        noteHeard(id)
        linkedSince[id] = now
    }

    /// The link to `id` went down (or a connect to it failed).
    public mutating func linkDown(_ id: ID) { linkedSince[id] = nil }

    /// We backed off from `id` because it has the lower node ID and should
    /// connect to us. Only the first time counts: the wait isn't restarted.
    public mutating func deferToPeer(_ id: ID, now: TimeInterval) {
        noteHeard(id)
        if deferredAt[id] == nil { deferredAt[id] = now }
    }

    /// Whether `id` was deferred to at least `lonelyAfter` ago (and so, if
    /// it is a sole path, a candidate again: connect to it as central after all).
    public func isLonely(_ id: ID, now: TimeInterval) -> Bool {
        guard let since = deferredAt[id] else { return false }
        return now - since >= lonelyAfter
    }

    /// Forgets everything about a peer that has left.
    public mutating func forget(_ id: ID) {
        averages[id] = nil
        linkedSince[id] = nil
        deferredAt[id] = nil
        ordinals[id] = nil
        if challenger?.id == id { challenger = nil }
    }

    /// One periodic evaluation, first match wins:
    /// 1. below the cap: connect the strongest candidate (sole paths first);
    /// 2. below `ceiling`: connect the strongest sole-path candidate;
    /// 3. over the cap: disconnect the weakest droppable link;
    /// 4. at the cap: once the strongest candidate has beaten the weakest
    ///    unpinned link by `hysteresisDB` on `winsToSwap` evaluations in a
    ///    row, swap it for the weakest droppable link if it beats that too.
    /// Droppable: unpinned and at least `minLinkAge` old. Candidates we
    /// deferred to are left out until lonely and sole-path. Returns nil when there's
    /// nothing to do, or when called again within `evaluationInterval`.
    ///
    /// - Parameters:
    ///   - connected: peers we hold (or are setting up) a central link to.
    ///   - candidates: discovered peers we aren't linked to.
    ///   - pinned: connected peers that must not be dropped (e.g. the link is
    ///     the only path to that node).
    ///   - solePath: candidates that are the only way to reach their node.
    public mutating func evaluate(
        now: TimeInterval, connected: Set<ID>, candidates: Set<ID>, pinned: Set<ID> = [], solePath: Set<ID> = []
    ) -> Decision? {
        if let lastEvaluation, now - lastEvaluation < evaluationInterval { return nil }
        lastEvaluation = now
        let eligible = candidates.filter {
            deferredAt[$0] == nil || (isLonely($0, now: now) && solePath.contains($0))
        }
        let sole = eligible.intersection(solePath)
        let unpinned = connected.subtracting(pinned)
        let droppable = unpinned.filter { now - (linkedSince[$0] ?? now) >= minLinkAge }

        if admits(connectedCount: connected.count), let best = strongest(of: sole) ?? strongest(of: eligible) {
            challenger = nil
            return .connect(best)
        }
        if connected.count < ceiling, let best = strongest(of: sole) {
            challenger = nil
            return .connect(best)
        }
        if connected.count > maxLinks, let drop = weakest(of: droppable) {
            challenger = nil
            return .disconnect(drop)
        }
        guard let best = strongest(of: eligible), let weakest = weakest(of: unpinned), beats(best, weakest) else {
            challenger = nil
            return nil
        }
        let wins = challenger?.id == best ? challenger!.wins + 1 : 1
        challenger = (best, wins)
        guard wins >= winsToSwap, let drop = self.weakest(of: droppable), beats(best, drop) else { return nil }
        challenger = nil
        return .swap(drop: drop, connect: best)
    }

    private func beats(_ candidate: ID, _ link: ID) -> Bool {
        strength(candidate) - strength(link) >= Double(hysteresisDB)
    }

    private func strength(_ id: ID) -> Double { averages[id]?.value ?? Self.unknownRSSI }

    /// Equal strengths go to the peer heard first, so a decision never
    /// depends on `Set` iteration order.
    private func strongest(of ids: Set<ID>) -> ID? {
        ids.max { (strength($0), -ordinal($0)) < (strength($1), -ordinal($1)) }
    }

    private func weakest(of ids: Set<ID>) -> ID? {
        ids.min { (strength($0), ordinal($0)) < (strength($1), ordinal($1)) }
    }

    private func ordinal(_ id: ID) -> Int { ordinals[id] ?? Int.max }

    private mutating func noteHeard(_ id: ID) {
        if ordinals[id] == nil {
            ordinals[id] = nextOrdinal
            nextOrdinal += 1
        }
    }
}
