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
    /// The loop name is longer than `LoopConfig.maxNameBytes`.
    case nameTooLong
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
        let urgent = keys.filter(\.urgent).count
        guard urgent == 1 else { throw .urgentCount(urgent) }
        self.id = id
        self.keys = keys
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

/// The loop this device belongs to: who can hear each other. `key` is the
/// AES-256-GCM key every payload is sealed with; it leaves the device only
/// inside an invite.
public struct Loop: Sendable, Equatable {
    public static let keySize = 32

    public let loopId: LoopID
    public let key: SymmetricKey
    public var config: LoopConfig

    /// - Precondition: `key` is 256 bits.
    public init(loopId: LoopID, key: SymmetricKey, config: LoopConfig) {
        precondition(key.bitCount == Self.keySize * 8, "a loop key is 256 bits")
        self.loopId = loopId
        self.key = key
        self.config = config
    }

    /// Starts a new loop with a fresh random id and key, version 1.
    public static func create(name: String, template: LoopTemplate, editor: NodeID) -> Loop {
        Loop(
            loopId: .random(), key: SymmetricKey(size: .bits256),
            config: try! LoopConfig(name: LoopConfig.fittingName(name), template: template, version: 1, editor: editor)
        )
    }

    public var name: String { config.name }
    public var template: LoopTemplate { config.template }

    /// The raw key bytes, for the Keychain and the invite.
    public var keyData: Data { key.withUnsafeBytes { Data($0) } }

    public static func == (a: Loop, b: Loop) -> Bool {
        a.loopId == b.loopId && a.config == b.config
            && a.key.withUnsafeBytes { ka in b.key.withUnsafeBytes { kb in safeCompare(ka, kb) } }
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
