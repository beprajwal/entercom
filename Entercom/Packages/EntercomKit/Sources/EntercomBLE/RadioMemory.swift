import EntercomCore
import Foundation

/// Phones found to be in another loop (CTRL tag mismatch), which
/// `BLETransport` doesn't connect to again — for a while, and only while
/// our own advertised tag stays the same: at UTC midnight (or with a new
/// loop) the tags move on, and a phone refused yesterday may be one of ours
/// today (a member whose clock was a day off, say).
///
/// The first ban is short (`ttl`, 30 s) because the commonest "foreign"
/// phone is a rider about to join: seen with its old loop's tag while
/// scanning the QR, one of ours seconds later. A phone found foreign again
/// backs off per identifier — 30 s, 2 min, then 10 min — so a real
/// stranger nearby isn't reconnected every half minute all ride. `clear`
/// forgets a phone, back-off included, the moment it proves otherwise (its
/// CTRL write to us carries our tag). Pure value type with time passed in.
struct ForeignPeers<ID: Hashable> {
    /// The first ban.
    static var ttl: TimeInterval { backOff[0] }
    static var backOff: [TimeInterval] { [30, 2 * 60, 10 * 60] }

    private var since: [ID: TimeInterval] = [:]
    /// The node each entry's CTRL named, when it named one.
    private var nodes: [ID: NodeID] = [:]
    /// Times each identifier was found foreign and when last (kept past its
    /// ban, so the next one is longer); reset by `clear` or a new tag, and
    /// dropped `strikeMemory` after the last one.
    private var strikes: [ID: (count: Int, at: TimeInterval)] = [:]
    /// How long a strike is remembered: the longest ban.
    static var strikeMemory: TimeInterval { backOff[backOff.count - 1] }

    var strikeCount: Int { strikes.count }
    private var tag: UInt32?

    init(tag: UInt32?) { self.tag = tag }

    var count: Int { since.count }

    private func ban(_ id: ID) -> TimeInterval {
        Self.backOff[min(max(strikes[id]?.count ?? 1, 1), Self.backOff.count) - 1]
    }

    mutating func insert(_ id: ID, node: NodeID? = nil, now: TimeInterval) {
        strikes = strikes.filter { now - $0.value.at <= Self.strikeMemory }
        since = since.filter { now - $0.value <= ban($0.key) }
        nodes = nodes.filter { since[$0.key] != nil }
        since[id] = now
        nodes[id] = node
        strikes[id] = ((strikes[id]?.count ?? 0) + 1, now)
    }

    /// `id` — or whichever entries named `node` (the same phone, seen in the
    /// other BLE role under another identifier) — turned out to be in our
    /// loop: forgotten now, back-off included. Returns the identifiers that
    /// were marked foreign.
    @discardableResult
    mutating func clear(_ id: ID, node: NodeID?) -> [ID] {
        var gone = since.keys.filter { $0 == id || (node != nil && nodes[$0] == node) }
        if since[id] == nil { gone.removeAll { $0 == id } }
        for key in gone {
            since[key] = nil
            nodes[key] = nil
            strikes[key] = nil
        }
        strikes[id] = nil
        return gone
    }

    /// A central with our tag wrote CTRL as `node`: forget it in `foreign`
    /// and lift `ignored` only for the identifiers that were marked foreign.
    /// Others stay ignored — the normal back-off (the peer should be
    /// central) must hold, or every pair would reconnect in a loop.
    static func forgetJoined(_ id: ID, node: NodeID, foreign: inout ForeignPeers, ignored: inout Set<ID>) {
        for gone in foreign.clear(id, node: node) { ignored.remove(gone) }
    }

    func contains(_ id: ID, now: TimeInterval) -> Bool {
        guard let at = since[id] else { return false }
        return now - at <= ban(id)
    }

    /// Our advertised tag now; a change forgets everyone.
    mutating func note(tag newTag: UInt32?) {
        guard newTag != tag else { return }
        tag = newTag
        since.removeAll()
        nodes.removeAll()
        strikes.removeAll()
    }
}

/// Phones whose pairing ADVERT a joining `BLEPairingRadio` has read (or is
/// reading), so it doesn't reconnect to each one on every scan report — but
/// only for `ttl`: the same phone may show a new code (a new nonce) a
/// moment later, and must be read again. Pure value type with time passed in.
struct ProbeLog<ID: Hashable> {
    static var ttl: TimeInterval { 15 }

    private var probedAt: [ID: TimeInterval] = [:]

    /// True (and records the probe) unless `id` was probed within `ttl`.
    mutating func shouldProbe(_ id: ID, now: TimeInterval) -> Bool {
        probedAt = probedAt.filter { now - $0.value < Self.ttl }
        guard probedAt[id] == nil else { return false }
        probedAt[id] = now
        return true
    }

    /// Lets the next scan report probe `id` again (its probe failed).
    mutating func forget(_ id: ID) { probedAt[id] = nil }
}
