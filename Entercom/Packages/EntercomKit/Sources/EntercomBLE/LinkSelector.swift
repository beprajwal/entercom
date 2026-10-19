import Foundation

/// Decides which BLE peers to hold central-role links to: at most
/// `maxLinks`, the strongest by RSSI, swapping only for a clear gain.
///
/// Why a cap: each BLE central link costs connection-interval airtime, and a
/// phone in a group of ten can't serve nine links well. Three strong links
/// keep the mesh connected (relays carry the rest) without starving them.
///
/// Why hysteresis: RSSI jitters by several dB from one reading to the next.
/// Swapping whenever a candidate read stronger would drop and reconnect links
/// constantly, and each reconnect costs a hello, presence and replay. A
/// candidate must beat the weakest link by `hysteresisDB`, so after a swap
/// the dropped peer can't win its slot back on the same readings.
///
/// Pure value type: CoreBluetooth only feeds it readings and carries out its
/// decisions, so the policy is unit-tested without radios. Time is passed in.
public struct LinkSelector<ID: Hashable & Sendable>: Sendable {
    public enum Decision: Equatable, Sendable {
        /// Below the cap: open a link to this candidate.
        case connect(ID)
        /// At the cap: close `drop`, then open `connect`.
        case swap(drop: ID, connect: ID)
    }

    public let maxLinks: Int
    public let hysteresisDB: Int
    public let evaluationInterval: TimeInterval
    private var lastEvaluation: TimeInterval?

    public init(maxLinks: Int = 3, hysteresisDB: Int = 6, evaluationInterval: TimeInterval = 10) {
        self.maxLinks = maxLinks
        self.hysteresisDB = hysteresisDB
        self.evaluationInterval = evaluationInterval
    }

    /// Whether a newly discovered peer may be connected right away.
    public func admits(connectedCount: Int) -> Bool { connectedCount < maxLinks }

    /// One periodic evaluation: below the cap, connect the strongest
    /// candidate; at the cap, swap the weakest unpinned link for the
    /// strongest candidate if that is at least `hysteresisDB` stronger.
    /// Returns nil when there's nothing to do, or when called again within
    /// `evaluationInterval` of the last evaluation.
    ///
    /// - Parameters:
    ///   - connected: RSSI (dBm) of each peer we hold a central link to.
    ///   - candidates: RSSI of each discovered peer we aren't linked to.
    ///   - pinned: connected peers that must not be dropped (e.g. the link is
    ///     the only path to that node).
    public mutating func evaluate(
        now: TimeInterval, connected: [ID: Int], candidates: [ID: Int], pinned: Set<ID> = []
    ) -> Decision? {
        if let lastEvaluation, now - lastEvaluation < evaluationInterval { return nil }
        lastEvaluation = now
        guard let best = candidates.max(by: { $0.value < $1.value }) else { return nil }
        if admits(connectedCount: connected.count) { return .connect(best.key) }
        guard let weakest = connected.filter({ !pinned.contains($0.key) }).min(by: { $0.value < $1.value }),
              best.value - weakest.value >= hysteresisDB else { return nil }
        return .swap(drop: weakest.key, connect: best.key)
    }
}
