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
}

/// Wire envelope: fixed 32-byte big-endian header + opaque payload.
///
/// | off | size | field       |
/// |-----|------|-------------|
/// | 0   | 1    | version (1) |
/// | 1   | 1    | type        |
/// | 2   | 1    | ttl         |
/// | 3   | 1    | flags (0)   |
/// | 4   | 8    | msgId       |
/// | 12  | 8    | senderId    |
/// | 20  | 8    | timestamp, ms since Unix epoch (display only) |
/// | 28  | 2    | payloadLen  |
/// | 30  | 2    | CRC-16/CCITT-FALSE over bytes 0–29 |
public struct Envelope: Equatable, Sendable {
    public static let version: UInt8 = 1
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

    public func encoded() throws -> Data {
        guard payload.count <= Self.maxPayload else { throw EncodeError.payloadTooLarge(payload.count) }
        var w = ByteWriter()
        w.u8(Self.version)
        w.u8(type.rawValue)
        w.u8(ttl)
        w.u8(flags)
        w.u64(msgId)
        w.u64(senderId.raw)
        w.u64(timestampMillis)
        w.u16(UInt16(payload.count))
        w.u16(CRC16.ccittFalse(w.data))
        w.bytes(payload)
        return w.data
    }

    public static func decode(_ data: Data) throws -> Envelope {
        guard data.count >= headerSize else { throw DecodeError.tooShort }
        let header = [UInt8](data.prefix(headerSize))
        let storedCRC = UInt16(header[30]) << 8 | UInt16(header[31])
        guard CRC16.ccittFalse(header[0..<30]) == storedCRC else { throw DecodeError.badCRC }

        var r = ByteReader(data)
        let version = r.u8()!
        guard version == Self.version else { throw DecodeError.unsupportedVersion(version) }
        let rawType = r.u8()!
        guard let type = MessageType(rawValue: rawType) else { throw DecodeError.unknownType(rawType) }
        let ttl = r.u8()!
        let flags = r.u8()!
        let msgId = r.u64()!
        let sender = r.u64()!
        let timestamp = r.u64()!
        let length = Int(r.u16()!)
        _ = r.u16() // CRC, already checked
        guard r.remaining == length, let payload = r.bytes(length) else { throw DecodeError.lengthMismatch }

        return Envelope(
            type: type, ttl: ttl, flags: flags, msgId: msgId, senderId: NodeID(sender),
            timestampMillis: timestamp, payload: payload
        )
    }
}
