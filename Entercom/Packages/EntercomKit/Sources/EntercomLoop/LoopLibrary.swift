import EntercomCore
import Foundation

/// A loop this device keeps (M3.1 spec §8): the loop itself plus what the
/// "My loops" screen shows about it.
public struct SavedLoop: Sendable, Equatable {
    public var loop: Loop
    /// When this device started or joined it.
    public var joinedAt: Date
    /// When it last stopped being the loop on air; nil while it never has.
    public var lastOnAir: Date?
    /// Every rider's name heard while it was on air, first-heard order,
    /// once each (case-insensitive). Becomes PAST's "WHO WAS IN".
    public var membersSeen: [String]
    /// Every rider's node heard while it was on air (verified by the
    /// loop's key): who may later turn out to be its starter.
    public var nodesSeen: Set<NodeID>

    public init(
        loop: Loop, joinedAt: Date, lastOnAir: Date? = nil, membersSeen: [String] = [], nodesSeen: Set<NodeID> = []
    ) {
        self.loop = loop
        self.joinedAt = joinedAt
        self.lastOnAir = lastOnAir
        self.membersSeen = membersSeen
        self.nodesSeen = nodesSeen
    }
}

/// Why a loop is in PAST.
public enum PastReason: Hashable, Sendable, Codable {
    /// Its starter ended it for everyone (carries the starter's name).
    case endedBy(String)
    /// This device left it; the others may still be on it.
    case left
}

/// A loop in PAST: what it was, never its key (that is deleted the moment
/// a loop moves here, so a past loop can't be talked on).
public struct PastLoop: Hashable, Sendable, Codable, Identifiable {
    public let loopId: LoopID
    public let name: String
    public let templateId: TemplateID
    /// The six keys it used, for "START A NEW LOOP LIKE THIS".
    public let keys: [PresetKey]
    /// Nil for a loop joined with a v1 invite.
    public let starterName: String?
    public let startedByYou: Bool
    public let joinedAt: Date
    public let endedAt: Date
    public let reason: PastReason
    public let members: [String]

    public var id: LoopID { loopId }

    /// Its starter ended it (rather than this device leaving).
    public var wasEnded: Bool {
        if case .endedBy = reason { return true }
        return false
    }

    /// Its keys as a template, nil only if the record was damaged.
    public var template: LoopTemplate? { try? LoopTemplate(decoding: templateId, keys: keys) }
}

public enum LoopLibraryError: Error, Equatable, Sendable {
    /// The starter ended this loop: an old invite can't bring it back.
    case ended
}

/// Every loop on this device: the saved ones (each with its key), which one
/// is on air, and PAST. One loop on air at a time; switching keeps the
/// others saved. Pure value logic; `LoopStore` persists it.
public struct LoopLibrary: Sendable, Equatable {
    /// In the order they were added.
    public private(set) var saved: [SavedLoop]
    /// The loop on air, nil for none (L1 / My loops).
    public private(set) var activeId: LoopID?
    /// Newest first.
    public private(set) var past: [PastLoop]
    /// Every loop its starter ended, as far as this device knows. Outlives
    /// PAST: REMOVE FROM HISTORY drops the record, never this, so an old QR
    /// or code of an ended loop stays refused.
    public private(set) var endedLoopIds: Set<LoopID>

    /// `endedLoopIds` also takes every PAST loop ended by its starter (an
    /// index written before the set existed).
    public init(
        saved: [SavedLoop] = [], activeId: LoopID? = nil, past: [PastLoop] = [], endedLoopIds: Set<LoopID> = []
    ) {
        self.saved = saved
        self.activeId = activeId.flatMap { id in saved.contains { $0.loop.loopId == id } ? id : nil }
        self.past = past
        self.endedLoopIds = endedLoopIds.union(past.filter(\.wasEnded).map(\.loopId))
    }

    /// Its starter ended it: no invite can bring it back.
    public func hasEnded(_ id: LoopID) -> Bool { endedLoopIds.contains(id) }

    public var active: SavedLoop? { activeId.flatMap(saved) }

    public func saved(_ id: LoopID) -> SavedLoop? { saved.first { $0.loop.loopId == id } }

    private func index(of id: LoopID) -> Int? { saved.firstIndex { $0.loop.loopId == id } }

    /// Started or joined: saved and put on air. A loop already saved (an
    /// old invite of it) keeps its history and the newer config, and — if it
    /// was saved without one (a v1 invite) — adopts the invite's starter,
    /// only if the invite carries the same loop key (a stranger's invite
    /// reusing the loop ID can't install a starter who could end it) and the
    /// starter's node has been heard on the loop (`nodesSeen`). The limit:
    /// a member who holds the key can still mint such an invite naming
    /// itself; requiring a node already heard on the loop narrows that to
    /// riders who were really on it. A loop this device left can be joined
    /// again (it leaves PAST); one its starter ended can't, even after
    /// REMOVE FROM HISTORY.
    public mutating func add(_ loop: Loop, at now: Date) throws(LoopLibraryError) {
        if let i = index(of: loop.loopId) {
            let mine = saved[i].loop
            let config = LoopConfig.merge(mine.config, loop.config)
            if mine.starter == nil, let starter = loop.starter, safeCompare(mine.keyData, loop.keyData),
               saved[i].nodesSeen.contains(starter.nodeId) {
                saved[i].loop = Loop(loopId: mine.loopId, key: mine.key, config: config, starter: starter)
            } else {
                saved[i].loop.config = config
            }
        } else {
            if hasEnded(loop.loopId) { throw .ended }
            past.removeAll { $0.loopId == loop.loopId }
            saved.append(SavedLoop(loop: loop, joinedAt: now))
        }
        activate(loop.loopId, at: now)
    }

    /// Puts a saved loop on air; the one it replaces remembers `now` as its
    /// last time on air. False if `id` isn't saved.
    @discardableResult
    public mutating func activate(_ id: LoopID, at now: Date) -> Bool {
        guard index(of: id) != nil else { return false }
        if let current = activeId, current != id, let i = index(of: current) { saved[i].lastOnAir = now }
        activeId = id
        return true
    }

    /// A config edit (ours or a member's) of a saved loop. False if it
    /// isn't saved.
    @discardableResult
    public mutating func update(_ loop: Loop) -> Bool {
        guard let i = index(of: loop.loopId) else { return false }
        saved[i].loop = loop
        return true
    }

    /// Adds riders heard on `id` to its members seen. True if any was new
    /// (the caller then saves).
    public mutating func noteMembers(_ names: some Sequence<String>, in id: LoopID) -> Bool {
        guard let i = index(of: id) else { return false }
        var changed = false
        for raw in names {
            let name = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !name.isEmpty,
                  !saved[i].membersSeen.contains(where: { $0.caseInsensitiveCompare(name) == .orderedSame }) else { continue }
            saved[i].membersSeen.append(name)
            changed = true
        }
        return changed
    }

    /// Adds nodes heard on `id`. True if any was new (the caller then saves).
    public mutating func noteNodes(_ nodes: some Sequence<NodeID>, in id: LoopID) -> Bool {
        guard let i = index(of: id) else { return false }
        let before = saved[i].nodesSeen.count
        saved[i].nodesSeen.formUnion(nodes)
        return saved[i].nodesSeen.count != before
    }

    /// Leave or end: the loop moves to PAST (its key goes with the next
    /// save) and, if it was on air, nothing is. Nil if it wasn't saved.
    @discardableResult
    public mutating func retire(_ id: LoopID, reason: PastReason, at now: Date) -> PastLoop? {
        guard let i = index(of: id) else { return nil }
        let entry = saved.remove(at: i)
        if activeId == id { activeId = nil }
        if case .endedBy = reason { endedLoopIds.insert(id) }
        let loop = entry.loop
        let record = PastLoop(
            loopId: id, name: loop.name, templateId: loop.template.id, keys: loop.template.keys,
            starterName: loop.starter?.name, startedByYou: loop.isStarter, joinedAt: entry.joinedAt,
            endedAt: now, reason: reason, members: entry.membersSeen
        )
        past.removeAll { $0.loopId == id }
        past.insert(record, at: 0)
        return record
    }

    /// A received loop end for saved loop `id`: verified against the
    /// starter's public key from its invite, then the loop moves to PAST,
    /// ended by the starter at the time the starter signed. Throws (and
    /// changes nothing) for anything not signed by the starter. Nil when
    /// `id` isn't saved any more (already ended or left).
    public mutating func applyEnd(_ payload: Data, to id: LoopID) throws(LoopEndRejection) -> PastLoop? {
        guard let loop = saved(id)?.loop else { return nil }
        let end = try loop.verifyEnd(payload)
        return retire(id, reason: .endedBy(end.endedBy), at: end.endedAt)
    }

    /// REMOVE FROM HISTORY. The loop stays in `endedLoopIds` if it was ended.
    public mutating func removePast(_ id: LoopID) {
        past.removeAll { $0.loopId == id }
    }
}

extension LoopID: Codable {
    /// Lower-case hex, like the Keychain account.
    public init(from decoder: any Decoder) throws {
        let text = try decoder.singleValueContainer().decode(String.self)
        guard let id = LoopID(hex: text) else {
            throw DecodingError.dataCorrupted(.init(codingPath: decoder.codingPath, debugDescription: "bad loop id"))
        }
        self = id
    }

    public func encode(to encoder: any Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(hex)
    }

    /// Parses `hex` (32 hex digits).
    public init?(hex: String) {
        guard hex.count == Self.size * 2, hex.allSatisfy(\.isHexDigit) else { return nil }
        var bytes = Data()
        var i = hex.startIndex
        while i < hex.endIndex {
            let j = hex.index(i, offsetBy: 2)
            guard let byte = UInt8(hex[i..<j], radix: 16) else { return nil }
            bytes.append(byte)
            i = j
        }
        self.init(bytes)
    }
}
