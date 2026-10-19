import EntercomCore
import Foundation

/// Phones found to be in another loop (CTRL tag mismatch), which
/// `BLETransport` doesn't connect to again — for `ttl`, and only while our
/// own advertised tag stays the same: at UTC midnight (or with a new loop)
/// the tags move on, and a phone refused yesterday may be one of ours
/// today (a member whose clock was a day off, say).
///
/// `ttl` is short (30 s) because the commonest "foreign" phone is a rider
/// about to join: seen with its old loop's tag while scanning the QR, one
/// of ours seconds later. And `clear` forgets a phone at once when it
/// proves otherwise (its CTRL write to us carries our tag). Pure value type
/// with time passed in.
struct ForeignPeers<ID: Hashable> {
    static var ttl: TimeInterval { 30 }

    private var since: [ID: TimeInterval] = [:]
    /// The node each entry's CTRL named, when it named one.
    private var nodes: [ID: NodeID] = [:]
    private var tag: UInt32?

    init(tag: UInt32?) { self.tag = tag }

    var count: Int { since.count }

    mutating func insert(_ id: ID, node: NodeID? = nil, now: TimeInterval) {
        since = since.filter { now - $0.value <= Self.ttl }
        nodes = nodes.filter { since[$0.key] != nil }
        since[id] = now
        nodes[id] = node
    }

    /// `id` — or whichever entries named `node` (the same phone, seen in the
    /// other BLE role under another identifier) — turned out to be in our
    /// loop: forgotten now. Returns the identifiers forgotten.
    @discardableResult
    mutating func clear(_ id: ID, node: NodeID?) -> [ID] {
        var gone = since.keys.filter { $0 == id || (node != nil && nodes[$0] == node) }
        if since[id] == nil { gone.removeAll { $0 == id } }
        for key in gone {
            since[key] = nil
            nodes[key] = nil
        }
        return gone
    }

    func contains(_ id: ID, now: TimeInterval) -> Bool {
        guard let at = since[id] else { return false }
        return now - at <= Self.ttl
    }

    /// Our advertised tag now; a change forgets everyone.
    mutating func note(tag newTag: UInt32?) {
        guard newTag != tag else { return }
        tag = newTag
        since.removeAll()
        nodes.removeAll()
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
