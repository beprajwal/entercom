import CryptoKit
import EntercomCore
import Foundation

/// Why a loop, template or config was rejected. Shared by the model
/// initialisers and every decoder that builds them from untrusted bytes, so a
/// malformed invite or config message fails the same way a bad edit does.
public enum LoopModelError: Error, Equatable, Sendable {
    /// A template must have exactly `LoopTemplate.keyCount` keys.
    case wrongKeyCount(Int)
    /// A template must have exactly one urgent key; carries how many it had.
    case urgentCount(Int)
    /// The label at `index` is empty or longer than `PresetKey.maxLabelBytes`.
    case labelLength(index: Int)
    /// The label at `index` repeats an earlier key's (ignoring case): a tap
    /// from the Lock Screen names its key by label.
    case duplicateLabel(index: Int)
    /// The loop name (or the starter's name) is longer than
    /// `LoopConfig.maxNameBytes`.
    case nameTooLong
    /// A starter's public key must be a 32-byte Ed25519 key.
    case badStarterKey
}

/// 16 random bytes naming a loop. Not secret: it identifies the loop (and
/// keys the Keychain item), the key is what keeps strangers out.
public struct LoopID: Hashable, Sendable {
    public static let size = 16
    public let bytes: Data

    /// Nil unless `bytes` is exactly 16 bytes.
    public init?(_ bytes: Data) {
        guard bytes.count == Self.size else { return nil }
        self.bytes = Data(bytes)
    }

    public static func random() -> LoopID {
        LoopID(randomBytes(size))!
    }

    /// Lower-case hex, used as the Keychain account.
    public var hex: String { bytes.map { String(format: "%02x", $0) }.joined() }
}

/// Which template a loop's keys came from. The raw value is the template
/// byte in invites and loop config messages.
public enum TemplateID: UInt8, CaseIterable, Sendable, Codable {
    case ride = 1
    case trek = 2
    case home = 3
    case custom = 4
}

/// One of the six keys on the Talk screen. It travels as text (see
/// `TextPreset`), so a label is whatever the loop's members agreed on.
public struct PresetKey: Hashable, Sendable, Codable {
    /// Keeps a key readable on the grid and the preset payload tiny.
    public static let maxLabelBytes = TextPreset.maxLabelBytes

    public var label: String
    /// Urgent presets preempt clip playback and get the urgent colour.
    public var urgent: Bool

    public init(label: String, urgent: Bool = false) {
        self.label = label
        self.urgent = urgent
    }
}

/// The six keys of a loop. Always valid once built: six keys, labels of
/// 1…16 UTF-8 bytes, exactly one urgent key (the one that preempts and is
/// coloured red — zero or two would make the grid ambiguous).
public struct LoopTemplate: Hashable, Sendable {
    public static let keyCount = 6

    public let id: TemplateID
    public let keys: [PresetKey]

    public init(id: TemplateID, keys: [PresetKey]) throws(LoopModelError) {
        guard keys.count == Self.keyCount else { throw .wrongKeyCount(keys.count) }
        for (index, key) in keys.enumerated() where !(1...PresetKey.maxLabelBytes).contains(key.label.utf8.count) {
            throw .labelLength(index: index)
        }
        if let index = Self.firstDuplicate(keys.map(\.label)) { throw .duplicateLabel(index: index) }
        let urgent = keys.filter(\.urgent).count
        guard urgent == 1 else { throw .urgentCount(urgent) }
        self.id = id
        self.keys = keys
    }

    /// A template read back from storage or received from a rider: keys
    /// saved before labels had to differ get ` 2`, ` 3` … so the loop
    /// still loads (validation never rejects a loop already in use).
    public init(decoding id: TemplateID, keys: [PresetKey]) throws(LoopModelError) {
        try self.init(id: id, keys: Self.dedupingLabels(keys))
    }

    /// The index of the first label that repeats an earlier one, ignoring case.
    public static func firstDuplicate(_ labels: [String]) -> Int? {
        var seen: Set<String> = []
        for (index, label) in labels.enumerated() {
            if !seen.insert(label.uppercased()).inserted { return index }
        }
        return nil
    }

    /// Each repeated label (ignoring case) gets the first free ` 2`, ` 3` …,
    /// trimmed on a character boundary to stay within `maxLabelBytes`.
    public static func dedupingLabels(_ keys: [PresetKey]) -> [PresetKey] {
        var seen: Set<String> = []
        return keys.map { key in
            var key = key
            if !seen.contains(key.label.uppercased()) {
                seen.insert(key.label.uppercased())
                return key
            }
            var n = 2
            while true {
                let suffix = " \(n)"
                var base = Substring(key.label)
                while base.utf8.count + suffix.utf8.count > PresetKey.maxLabelBytes, !base.isEmpty { base = base.dropLast() }
                let candidate = String(base) + suffix
                if !seen.contains(candidate.uppercased()) {
                    seen.insert(candidate.uppercased())
                    key.label = candidate
                    return key
                }
                n += 1
            }
        }
    }

    private static func builtIn(_ id: TemplateID, _ labels: [String], urgent: Int) -> LoopTemplate {
        // Constant data checked by the tests; a bad edit here should crash loudly.
        try! LoopTemplate(id: id, keys: labels.enumerated().map { PresetKey(label: $1, urgent: $0 == urgent) })
    }

    public static let ride = builtIn(.ride, ["STOPPING", "HAZARD", "REGROUP", "PUNCTURE", "LEFT", "RIGHT"], urgent: 1)
    public static let trek = builtIn(.trek, ["WAIT UP", "HELP", "WATER", "REST", "WHICH WAY?", "ALL GOOD"], urgent: 1)
    public static let home = builtIn(.home, ["DINNER", "HELP", "COME HERE", "ON MY WAY", "CALL ME", "DOOR"], urgent: 1)

    /// The templates offered by "WHAT'S IT FOR?". CUSTOM has no fixed keys:
    /// build it with `init(id: .custom, keys:)` from the key editor.
    public static let builtIns: [LoopTemplate] = [ride, trek, home]
}

/// Everything about a loop that members may edit and that travels in loop
/// config messages: name, template, and a last-writer-wins stamp.
///
/// Any member may edit, there is no coordinator and phones join and leave the
/// mesh at will, so conflicts are settled by a total order every phone agrees
/// on without talking: higher `version` wins, then higher `editor`.
public struct LoopConfig: Hashable, Sendable {
    public static let maxNameBytes = 32

    public let name: String
    public let template: LoopTemplate
    public let version: UInt32
    public let editor: NodeID

    public init(name: String, template: LoopTemplate, version: UInt32, editor: NodeID) throws(LoopModelError) {
        guard name.utf8.count <= Self.maxNameBytes else { throw .nameTooLong }
        self.name = name
        self.template = template
        self.version = version
        self.editor = editor
    }

    /// Trims `name` on a character boundary to fit `maxNameBytes`, for text
    /// fields (same rule as `Hello.payload`).
    public static func fittingName(_ name: String) -> String {
        var trimmed = Substring(name)
        while trimmed.utf8.count > maxNameBytes { trimmed = trimmed.dropLast() }
        return String(trimmed)
    }

    /// Whether this config wins over `other` under last-writer-wins: higher
    /// version, then higher editor NodeID. Equal stamps don't supersede.
    public func supersedes(_ other: LoopConfig) -> Bool {
        (version, editor.raw) > (other.version, other.editor.raw)
    }

    /// A member's edit: the next version, stamped with that member.
    public func edited(by editor: NodeID, name: String? = nil, template: LoopTemplate? = nil) throws(LoopModelError) -> LoopConfig {
        try LoopConfig(
            name: name ?? self.name, template: template ?? self.template,
            version: version == .max ? .max : version + 1, editor: editor
        )
    }
}

/// Who started a loop (M3.1 spec §8), as every member learns it from the
/// invite: the public half of the starter's Ed25519 signing key, its node
/// and name. Only the holder of the matching private key — the starter's
/// phone — can end the loop for everyone (`LoopEndMessage`).
public struct LoopStarter: Hashable, Sendable {
    public static let publicKeySize = 32

    /// Raw Ed25519 public key (`Curve25519.Signing.PublicKey.rawRepresentation`).
    public let publicKey: Data
    public let nodeId: NodeID
    /// The starter's call sign when it started the loop, ≤ 32 UTF-8 bytes.
    public let name: String
    /// When the loop was started, in ms since 1970: exactly what the invite
    /// carries. Kept as the raw value so any u64 from an invite re-encodes to
    /// the same bytes (a `Date` round trip loses precision past 2^53 ms and
    /// traps converting back near `UInt64.max`).
    public let startedAtMillis: UInt64

    /// `startedAtMillis` as a date, for display.
    public var startedAt: Date { Date(timeIntervalSince1970: TimeInterval(startedAtMillis) / 1000) }

    public init(publicKey: Data, nodeId: NodeID, name: String, startedAt: Date) throws(LoopModelError) {
        try self.init(publicKey: publicKey, nodeId: nodeId, name: name, startedAtMillis: Self.millis(startedAt))
    }

    public init(publicKey: Data, nodeId: NodeID, name: String, startedAtMillis: UInt64) throws(LoopModelError) {
        guard publicKey.count == Self.publicKeySize,
              (try? Curve25519.Signing.PublicKey(rawRepresentation: publicKey)) != nil else { throw .badStarterKey }
        guard name.utf8.count <= LoopConfig.maxNameBytes else { throw .nameTooLong }
        self.publicKey = Data(publicKey)
        self.nodeId = nodeId
        self.name = name
        self.startedAtMillis = startedAtMillis
    }

    /// The key that verifies the starter's signatures.
    public var verifyingKey: Curve25519.Signing.PublicKey {
        // Checked in init.
        try! Curve25519.Signing.PublicKey(rawRepresentation: publicKey)
    }

    static func millis(_ date: Date) -> UInt64 {
        UInt64(max(0, (date.timeIntervalSince1970 * 1000).rounded()))
    }
}

/// A loop this device belongs to: who can hear each other. `key` is the
/// AES-256-GCM key every payload is sealed with; it leaves the device only
/// inside an invite.
///
/// `starter` comes with every v2 invite (nil for a loop joined with a v1
/// invite: then nobody can end it, members can only leave). `signingKey`
/// exists only on the starter's own phone and never leaves it — not in the
/// invite, not in the JSON; the store keeps it in the Keychain with the key.
public struct Loop: Sendable, Equatable {
    public static let keySize = 32

    public let loopId: LoopID
    public let key: SymmetricKey
    public var config: LoopConfig
    public let starter: LoopStarter?
    public let signingKey: Curve25519.Signing.PrivateKey?

    /// - Precondition: `key` is 256 bits; `signingKey`, if given, matches
    ///   `starter`'s public key.
    public init(
        loopId: LoopID, key: SymmetricKey, config: LoopConfig,
        starter: LoopStarter? = nil, signingKey: Curve25519.Signing.PrivateKey? = nil
    ) {
        precondition(key.bitCount == Self.keySize * 8, "a loop key is 256 bits")
        precondition(
            signingKey == nil || signingKey?.publicKey.rawRepresentation == starter?.publicKey,
            "the signing key must be the starter's"
        )
        self.loopId = loopId
        self.key = key
        self.config = config
        self.starter = starter
        self.signingKey = signingKey
    }

    /// Starts a new loop with a fresh random id, key and signing key,
    /// version 1; this phone (`editor`, `starterName`) is its starter.
    public static func create(
        name: String, template: LoopTemplate, editor: NodeID, starterName: String = "", now: Date = Date()
    ) -> Loop {
        let signingKey = Curve25519.Signing.PrivateKey()
        let starter = try! LoopStarter(
            publicKey: signingKey.publicKey.rawRepresentation, nodeId: editor,
            name: LoopConfig.fittingName(starterName), startedAt: now
        )
        return Loop(
            loopId: .random(), key: SymmetricKey(size: .bits256),
            config: try! LoopConfig(name: LoopConfig.fittingName(name), template: template, version: 1, editor: editor),
            starter: starter, signingKey: signingKey
        )
    }

    public var name: String { config.name }
    public var template: LoopTemplate { config.template }

    /// Whether this phone started the loop (holds the signing key), so it
    /// alone may end it for everyone.
    public var isStarter: Bool { signingKey != nil }

    /// The loop as a member holds it (what an invite gives a joiner).
    public var withoutSigningKey: Loop { Loop(loopId: loopId, key: key, config: config, starter: starter) }

    /// The raw key bytes, for the Keychain and the invite.
    public var keyData: Data { key.withUnsafeBytes { Data($0) } }

    public static func == (a: Loop, b: Loop) -> Bool {
        a.loopId == b.loopId && a.config == b.config && a.starter == b.starter
            && a.key.withUnsafeBytes { ka in b.key.withUnsafeBytes { kb in safeCompare(ka, kb) } }
            && sameSigningKey(a.signingKey, b.signingKey)
    }

    private static func sameSigningKey(_ a: Curve25519.Signing.PrivateKey?, _ b: Curve25519.Signing.PrivateKey?) -> Bool {
        switch (a, b) {
        case (nil, nil): true
        case let (a?, b?): safeCompare(a.rawRepresentation, b.rawRepresentation)
        default: false
        }
    }
}

/// Constant-time byte comparison, so comparing keys or MACs doesn't leak
/// how many leading bytes matched.
func safeCompare<A: ContiguousBytes, B: ContiguousBytes>(_ a: A, _ b: B) -> Bool {
    a.withUnsafeBytes { pa in
        b.withUnsafeBytes { pb in
            guard pa.count == pb.count else { return false }
            var diff: UInt8 = 0
            for i in 0..<pa.count { diff |= pa[i] ^ pb[i] }
            return diff == 0
        }
    }
}

/// Cryptographically secure random bytes (SystemRandomNumberGenerator is
/// backed by the OS CSPRNG on Apple platforms).
func randomBytes(_ count: Int) -> Data {
    var rng = SystemRandomNumberGenerator()
    return Data((0..<count).map { _ in UInt8.random(in: .min ... .max, using: &rng) })
}
