import Foundation

/// Phones found to be in another loop (CTRL tag mismatch), which
/// `BLETransport` doesn't connect to again — for `ttl`, and only while our
/// own advertised tag stays the same: at UTC midnight (or with a new loop)
/// the tags move on, and a phone refused yesterday may be one of ours
/// today (a member whose clock was a day off, say). Pure value type with
/// time passed in.
struct ForeignPeers<ID: Hashable> {
    static var ttl: TimeInterval { 10 * 60 }

    private var since: [ID: TimeInterval] = [:]
    private var tag: UInt32?

    init(tag: UInt32?) { self.tag = tag }

    var count: Int { since.count }

    mutating func insert(_ id: ID, now: TimeInterval) {
        since = since.filter { now - $0.value <= Self.ttl }
        since[id] = now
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
