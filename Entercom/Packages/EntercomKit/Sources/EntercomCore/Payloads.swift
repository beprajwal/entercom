import Foundation

public enum PayloadError: Error, Equatable {
    case malformed
    case unknownPreset(UInt8)
    case tooLong
}

/// Preset payload: 1 byte. Text-only on the wire; the receiver speaks it.
public enum Preset: UInt8, CaseIterable, Sendable {
    case stopping = 1
    case hazard = 2
    case puncture = 3
    case regroup = 4
    case left = 5
    case right = 6

    /// Key label on the Ride screen.
    public var label: String {
        switch self {
        case .stopping: "STOPPING"
        case .hazard: "HAZARD"
        case .puncture: "PUNCTURE"
        case .regroup: "REGROUP"
        case .left: "LEFT"
        case .right: "RIGHT"
        }
    }

    /// What the receiver's TTS says.
    public var spokenText: String {
        switch self {
        case .stopping: "Stopping"
        case .hazard: "Hazard"
        case .puncture: "Puncture"
        case .regroup: "Regroup"
        case .left: "Turning left"
        case .right: "Turning right"
        }
    }

    /// Urgent presets preempt clip playback.
    public var isUrgent: Bool { self == .hazard }

    public var payload: Data { Data([rawValue]) }

    public static func decode(_ payload: Data) throws -> Preset {
        guard payload.count == 1, let byte = payload.first else { throw PayloadError.malformed }
        guard let preset = Preset(rawValue: byte) else { throw PayloadError.unknownPreset(byte) }
        return preset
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
}

/// Presence payload: the same display-name encoding as hello. A separate
/// name keeps call sites honest about which message they handle.
public typealias Presence = Hello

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
