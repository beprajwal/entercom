import Foundation

public enum PayloadError: Error, Equatable {
    case malformed
    case tooLong
}

/// Preset payload (M3 spec §4; sealed like every payload when the loop
/// layer is on): `flags(1: bit0 urgent) · label(UTF-8, 1…16 B)`.
///
/// Replaces M1's one-byte preset ids: presets come from each loop's
/// template, so the label itself travels and the receiver speaks whatever
/// text it gets. RIDE, TREK, HOME and CUSTOM loops share one wire format, and
/// a member whose config is a version behind still hears the right words.
/// Lives in Core (Foundation only) so the message layer, the app and the
/// loop layer share one codec; `EntercomLoop` adds `init(_: PresetKey)`.
public struct TextPreset: Hashable, Sendable {
    public static let maxLabelBytes = 16
    public static let urgentFlag: UInt8 = 1 << 0

    public let label: String
    /// Urgent presets preempt clip playback on the receiver.
    public let urgent: Bool

    /// Trims `label` on a character boundary to `maxLabelBytes` (same rule
    /// as `Hello.payload`), so the payload is always valid UTF-8.
    public init(label: String, urgent: Bool) {
        var trimmed = Substring(label)
        while trimmed.utf8.count > Self.maxLabelBytes { trimmed = trimmed.dropLast() }
        self.label = String(trimmed)
        self.urgent = urgent
    }

    public var payload: Data {
        Data([urgent ? Self.urgentFlag : 0]) + Data(label.utf8)
    }

    /// Reserved flag bits are ignored for forward compatibility.
    public static func decode(_ payload: Data) throws(PayloadError) -> TextPreset {
        guard let flags = payload.first, payload.count > 1 else { throw .malformed }
        let labelBytes = payload.dropFirst()
        guard labelBytes.count <= maxLabelBytes else { throw .tooLong }
        guard let label = String(bytes: labelBytes, encoding: .utf8) else { throw .malformed }
        return TextPreset(label: label, urgent: flags & urgentFlag != 0)
    }

    /// What the receiver's TTS says: labels are shouted in caps on the
    /// keys, and many voices spell all-caps words letter by letter, so speak
    /// them in sentence case ("WHICH WAY?" → "Which way?").
    public var spokenText: String {
        let lower = label.lowercased()
        guard let first = lower.first else { return lower }
        return first.uppercased() + lower.dropFirst()
    }
}

/// Hello payload: the sender's display name, UTF-8, at most 32 bytes.
public enum Hello {
    public static let maxNameBytes = 32

    /// Truncates on a character boundary so the result stays valid UTF-8.
    public static func payload(displayName: String) -> Data {
        var name = Substring(displayName)
        while name.utf8.count > maxNameBytes { name = name.dropLast() }
        return Data(name.utf8)
    }

    public static func decode(_ payload: Data) throws -> String {
        guard payload.count <= maxNameBytes else { throw PayloadError.tooLong }
        guard let name = String(data: payload, encoding: .utf8) else { throw PayloadError.malformed }
        return name
    }

    /// Sealed loops (M3): `recipient(8, big-endian) · name`. The hello is
    /// addressed to the node at the other end of the link, so a hello
    /// captured on one link can't verify a stranger's link to anyone else
    /// (see `Messenger`, "Verified links").
    public static func payload(displayName: String, recipient: NodeID) -> Data {
        var w = ByteWriter()
        w.u64(recipient.raw)
        w.bytes(payload(displayName: displayName))
        return w.data
    }

    public static func decode(bound payload: Data) throws -> (recipient: NodeID, name: String) {
        var r = ByteReader(payload)
        guard let recipient = r.u64(), let name = r.bytes(r.remaining) else { throw PayloadError.malformed }
        return (NodeID(recipient), try decode(name))
    }
}

/// Presence payload: `nameLen`(1) · name (UTF-8, ≤ 32 bytes) · `count`(1) ·
/// `nodeId`(8, big-endian) × count — the sender's display name and its direct
/// neighbours (we send at most `maxNeighbours`; a longer list is accepted and
/// read up to `maxNeighbours`).
///
/// Why the neighbours: a node relaying a message that first came from
/// neighbour U can skip U's own neighbours, since U already sent it to them
/// (see `Messenger`'s relay rule).
///
/// Compatibility: M2.1/M2.2 builds send the bare hello encoding (just the
/// name bytes). `decode` accepts it and reports the neighbours as unknown.
/// The two forms are told apart by the new form's exact layout: an old name
/// would have to start with a byte ≤ 32 (a control character or space) and
/// happen to fit the layout exactly to be misread, and even then it only
/// reads as a shorter name with a few neighbour IDs.
public enum Presence {
    public static let maxNeighbours = 16

    public struct Content: Sendable, Equatable {
        public var name: String
        /// Nil for the old name-only form: neighbours unknown, not none.
        public var neighbours: [NodeID]?
    }

    /// Names past the first `maxNeighbours` are left out: a shorter list
    /// only means fewer skipped relays, never a missed rider.
    public static func payload(displayName: String, neighbours: [NodeID]) -> Data {
        let name = Hello.payload(displayName: displayName)
        let ids = neighbours.prefix(maxNeighbours)
        var w = ByteWriter()
        w.u8(UInt8(name.count))
        w.bytes(name)
        w.u8(UInt8(ids.count))
        for id in ids { w.u64(id.raw) }
        return w.data
    }

    public static func decode(_ payload: Data) throws -> Content {
        if let content = decodeWithNeighbours(payload) { return content }
        return Content(name: try Hello.decode(payload), neighbours: nil)
    }

    private static func decodeWithNeighbours(_ payload: Data) -> Content? {
        var r = ByteReader(payload)
        guard let nameLen = r.u8(), Int(nameLen) <= Hello.maxNameBytes,
              let nameBytes = r.bytes(Int(nameLen)),
              let count = r.u8(), r.remaining == Int(count) * 8,
              let name = String(data: nameBytes, encoding: .utf8) else { return nil }
        // A newer build may list more than we keep: read the first
        // `maxNeighbours`, leave the rest (fewer skipped relays, nothing missed).
        return Content(name: name, neighbours: (0..<min(Int(count), maxNeighbours)).map { _ in NodeID(r.u64()!) })
    }
}

/// Ack payload: `count`(1) · `msgId`(8, big-endian) × count, with count
/// 1…`maxIds`. One envelope acknowledges every message its sender delivered
/// within one batching window (see `Messenger.defaultAckWindow`). The acker
/// is the ACK envelope's own `senderId`.
public enum Ack {
    /// Most msgIds in one ACK envelope.
    public static let maxIds = 32

    /// - Precondition: `msgIds` holds 1…`maxIds` IDs.
    public static func payload(acking msgIds: [UInt64]) -> Data {
        precondition((1...maxIds).contains(msgIds.count), "an ACK carries 1…\(maxIds) msgIds")
        var w = ByteWriter()
        w.u8(UInt8(msgIds.count))
        for msgId in msgIds { w.u64(msgId) }
        return w.data
    }

    public static func payload(acking msgId: UInt64) -> Data { payload(acking: [msgId]) }

    public static func decode(_ payload: Data) throws -> [UInt64] {
        var r = ByteReader(payload)
        guard let count = r.u8(), (1...maxIds).contains(Int(count)), r.remaining == Int(count) * 8 else {
            throw PayloadError.malformed
        }
        return (0..<count).map { _ in r.u64()! }
    }
}

/// Voice clip payload:
/// `codec`(1) · `frameMs`(1) · `packetCount`(2) · per packet `len`(2) + bytes.
public struct VoiceClip: Equatable, Sendable {
    public static let codecOpus16kMono: UInt8 = 1

    public var codec: UInt8
    public var frameMs: UInt8
    public var packets: [Data]

    public init(codec: UInt8 = VoiceClip.codecOpus16kMono, frameMs: UInt8 = 20, packets: [Data]) {
        self.codec = codec
        self.frameMs = frameMs
        self.packets = packets
    }

    /// Clip duration implied by packet count × packet length.
    public var durationSeconds: Double { Double(packets.count) * Double(frameMs) / 1000 }

    public func encoded() throws -> Data {
        guard packets.count <= Int(UInt16.max),
              packets.allSatisfy({ $0.count <= Int(UInt16.max) }) else { throw PayloadError.tooLong }
        var w = ByteWriter()
        w.u8(codec)
        w.u8(frameMs)
        w.u16(UInt16(packets.count))
        for packet in packets {
            w.u16(UInt16(packet.count))
            w.bytes(packet)
        }
        return w.data
    }

    public static func decode(_ payload: Data) throws -> VoiceClip {
        var r = ByteReader(payload)
        guard let codec = r.u8(), let frameMs = r.u8(), let count = r.u16() else { throw PayloadError.malformed }
        var packets: [Data] = []
        // `count` comes from untrusted radio bytes: each packet needs ≥ 2 bytes
        // (its length prefix), so never reserve more than the input can hold.
        packets.reserveCapacity(min(Int(count), r.remaining / 2))
        for _ in 0..<count {
            guard let len = r.u16(), let bytes = r.bytes(Int(len)) else { throw PayloadError.malformed }
            packets.append(bytes)
        }
        guard r.remaining == 0 else { throw PayloadError.malformed }
        return VoiceClip(codec: codec, frameMs: frameMs, packets: packets)
    }
}
