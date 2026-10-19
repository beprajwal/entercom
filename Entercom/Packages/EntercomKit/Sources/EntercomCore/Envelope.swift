import Foundation

/// Random 64-bit device identity, generated once per install and persisted.
public struct NodeID: Hashable, Sendable, Comparable, CustomStringConvertible {
    public let raw: UInt64

    public init(_ raw: UInt64) { self.raw = raw }

    public static func random() -> NodeID { NodeID(UInt64.random(in: 1...UInt64.max)) }

    public static func < (a: NodeID, b: NodeID) -> Bool { a.raw < b.raw }

    public var description: String { String(format: "%016llx", raw) }
}

public enum MessageType: UInt8, Sendable {
    case voiceClip = 1
    case preset = 2
    case hello = 3
    /// Periodic "I'm here", flooded mesh-wide so every node can build a
    /// roster beyond its direct links. M1 builds drop it as an unknown type.
    case presence = 4
    /// "I delivered your message": payload is the acknowledged msgId (see
    /// `Ack`). Floods back like any message; only the original sender acts
    /// on it. M2.1 builds relay it as an unknown type.
    case ack = 5
    /// The loop's whole config (name, template, LWW stamp), flooded when a
    /// member edits it (M3 spec §4). Opaque to Core: the payload codec is
    /// `LoopConfigMessage` in EntercomLoop, and the app applies it with
    /// `LoopConfig.applying(_:sentBy: envelope.senderId)`. M2 builds relay it
    /// as an unknown type.
    case loopConfig = 6
    /// The loop's starter ended it for everyone (M3.1 spec §8): `loopId ·
    /// endedAt · Ed25519 signature` by the starter's key from the invite.
    /// Opaque to Core: the codec and the check are `LoopEndMessage` in
    /// EntercomLoop. M3 builds relay it as an unknown type.
    case loopEnd = 7

    /// Reliable types are acknowledged by every recipient and kept for
    /// store-and-forward replay: presets, loop configs and loop ends. All are
    /// small and still matter minutes later (a rider who was out of range
    /// must still get the edited keys, or learn the loop has ended). A voice clip goes stale, and hello, presence and
    /// ack are control traffic that is either link-local or re-sent anyway.
    public var isReliable: Bool { Self.allReliable.contains(self) }

    public static let allReliable: [MessageType] = [.preset, .loopConfig, .loopEnd]
}

/// Wire envelope: fixed 32-byte big-endian header + opaque payload.
///
/// | off | size | field       |
/// |-----|------|-------------|
/// | 0   | 1    | version (1) |
/// | 1   | 1    | type        |
/// | 2   | 1    | ttl         |
/// | 3   | 1    | flags       |
/// | 4   | 8    | msgId       |
/// | 12  | 8    | senderId    |
/// | 20  | 8    | timestamp, ms since Unix epoch (display only) |
/// | 28  | 2    | payloadLen  |
/// | 30  | 2    | CRC-16/CCITT-FALSE over bytes 0–29 |
///
/// **Flags** (bit 0 = least significant; unknown bits are carried as-is):
/// - bit 0, `replayedFlag`: this copy was replayed from a store-and-forward
///   store rather than flooded live. Set by the node that replays it and kept
///   by every relay after it. Receivers still deliver it, but don't count it
///   as a sign of life from its sender: it may be minutes old.
/// - bits 1–7: reserved, 0.
public struct Envelope: Equatable, Sendable {
    public static let version: UInt8 = 1
    /// `flags` bit: a store-and-forward replay (see the table above).
    public static let replayedFlag: UInt8 = 1 << 0
    public static let headerSize = 32
    public static let maxPayload = Int(UInt16.max)

    public enum DecodeError: Error, Equatable {
        case tooShort
        case badCRC
        case unsupportedVersion(UInt8)
        case unknownType(UInt8)
        case lengthMismatch
    }

    public enum EncodeError: Error, Equatable {
        case payloadTooLarge(Int)
    }

    public var type: MessageType
    public var ttl: UInt8
    public var flags: UInt8
    public var msgId: UInt64
    public var senderId: NodeID
    public var timestampMillis: UInt64
    public var payload: Data

    /// Whether `replayedFlag` is set.
    public var isReplayed: Bool { flags & Self.replayedFlag != 0 }

    public init(
        type: MessageType, ttl: UInt8 = 1, flags: UInt8 = 0, msgId: UInt64,
        senderId: NodeID, timestampMillis: UInt64, payload: Data
    ) {
        self.type = type
        self.ttl = ttl
        self.flags = flags
        self.msgId = msgId
        self.senderId = senderId
        self.timestampMillis = timestampMillis
        self.payload = payload
    }

    /// Builds the typed envelope from a decoded header of a known type.
    /// Returns nil when `raw.rawType` isn't a `MessageType`.
    public init?(_ raw: RawEnvelope) {
        guard let type = MessageType(rawValue: raw.rawType) else { return nil }
        self.init(
            type: type, ttl: raw.ttl, flags: raw.flags, msgId: raw.msgId, senderId: raw.senderId,
            timestampMillis: raw.timestampMillis, payload: raw.payload
        )
    }

    public func encoded() throws -> Data {
        try RawEnvelope(
            rawType: type.rawValue, ttl: ttl, flags: flags, msgId: msgId, senderId: senderId,
            timestampMillis: timestampMillis, payload: payload
        ).encoded()
    }

    /// Full decode: header checks plus a known `MessageType`.
    public static func decode(_ data: Data) throws -> Envelope {
        let raw = try decodeHeader(data)
        guard let envelope = Envelope(raw) else { throw DecodeError.unknownType(raw.rawType) }
        return envelope
    }

    /// Permissive decode: checks length, CRC and version but accepts any
    /// type byte. Lets a node dedup and relay message types added by newer
    /// builds without understanding them.
    public static func decodeHeader(_ data: Data) throws -> RawEnvelope {
        guard data.count >= headerSize else { throw DecodeError.tooShort }
        let header = [UInt8](data.prefix(headerSize))
        let storedCRC = UInt16(header[30]) << 8 | UInt16(header[31])
        guard CRC16.ccittFalse(header[0..<30]) == storedCRC else { throw DecodeError.badCRC }

        var r = ByteReader(data)
        let version = r.u8()!
        guard version == Self.version else { throw DecodeError.unsupportedVersion(version) }
        let rawType = r.u8()!
        let ttl = r.u8()!
        let flags = r.u8()!
        let msgId = r.u64()!
        let sender = r.u64()!
        let timestamp = r.u64()!
        let length = Int(r.u16()!)
        _ = r.u16() // CRC, already checked
        guard r.remaining == length, let payload = r.bytes(length) else { throw DecodeError.lengthMismatch }

        return RawEnvelope(
            rawType: rawType, ttl: ttl, flags: flags, msgId: msgId, senderId: NodeID(sender),
            timestampMillis: timestamp, payload: payload
        )
    }
}

/// An envelope whose type byte may be one this build doesn't know: the
/// result of `Envelope.decodeHeader`. Same wire format as `Envelope`.
public struct RawEnvelope: Equatable, Sendable {
    public var rawType: UInt8
    public var ttl: UInt8
    public var flags: UInt8
    public var msgId: UInt64
    public var senderId: NodeID
    public var timestampMillis: UInt64
    public var payload: Data

    /// Whether `Envelope.replayedFlag` is set.
    public var isReplayed: Bool { flags & Envelope.replayedFlag != 0 }

    public init(
        rawType: UInt8, ttl: UInt8, flags: UInt8, msgId: UInt64,
        senderId: NodeID, timestampMillis: UInt64, payload: Data
    ) {
        self.rawType = rawType
        self.ttl = ttl
        self.flags = flags
        self.msgId = msgId
        self.senderId = senderId
        self.timestampMillis = timestampMillis
        self.payload = payload
    }

    /// The same envelope with its type as a raw byte.
    public init(_ envelope: Envelope) {
        self.init(
            rawType: envelope.type.rawValue, ttl: envelope.ttl, flags: envelope.flags, msgId: envelope.msgId,
            senderId: envelope.senderId, timestampMillis: envelope.timestampMillis, payload: envelope.payload
        )
    }

    public func encoded() throws -> Data {
        var data = try header(payloadLength: payload.count)
        data.append(payload)
        return data
    }

    /// The 32-byte header this envelope would have with a payload of
    /// `payloadLength` bytes (CRC included): what a `PayloadSealer` binds
    /// the sealed payload to before the payload exists.
    public func header(payloadLength: Int) throws -> Data {
        guard payloadLength <= Envelope.maxPayload else { throw Envelope.EncodeError.payloadTooLarge(payloadLength) }
        var w = ByteWriter()
        w.u8(Envelope.version)
        w.u8(rawType)
        w.u8(ttl)
        w.u8(flags)
        w.u64(msgId)
        w.u64(senderId.raw)
        w.u64(timestampMillis)
        w.u16(UInt16(payloadLength))
        w.u16(CRC16.ccittFalse(w.data))
        return w.data
    }
}
