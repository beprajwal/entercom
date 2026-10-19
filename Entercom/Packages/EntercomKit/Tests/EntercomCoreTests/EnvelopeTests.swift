import Foundation
import Testing
@testable import EntercomCore

@Suite struct EnvelopeTests {
    static let sample = Envelope(
        type: .preset, ttl: 1, flags: 0,
        msgId: 0x0102_0304_0506_0708,
        senderId: NodeID(0x1112_1314_1516_1718),
        timestampMillis: 0x0000_018B_2C3D_4E5F,
        payload: Data([0x02])
    )

    /// Golden bytes for `sample`. This fixture is the wire contract: a future
    /// Kotlin implementation must produce exactly these bytes.
    static let golden: [UInt8] = [
        0x01, 0x02, 0x01, 0x00,                         // version, type, ttl, flags
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, // msgId
        0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, // senderId
        0x00, 0x00, 0x01, 0x8B, 0x2C, 0x3D, 0x4E, 0x5F, // timestamp
        0x00, 0x01,                                     // payloadLen
        0x2A, 0xB8,                                     // CRC-16 over bytes 0–29
        0x02,                                           // payload
    ]

    @Test func crcCheckValue() {
        #expect(CRC16.ccittFalse(Array("123456789".utf8)) == 0x29B1)
    }

    @Test func encodesGoldenBytes() throws {
        #expect([UInt8](try Self.sample.encoded()) == Self.golden)
    }

    @Test func decodesGoldenBytes() throws {
        #expect(try Envelope.decode(Data(Self.golden)) == Self.sample)
    }

    @Test func roundTripsLargePayload() throws {
        var e = Self.sample
        e.type = .voiceClip
        e.payload = Data((0..<10_000).map { UInt8($0 & 0xFF) })
        #expect(try Envelope.decode(try e.encoded()) == e)
    }

    @Test func presenceTypeRoundTrips() throws {
        #expect(MessageType.presence.rawValue == 4)
        var e = Self.sample
        e.type = .presence
        e.ttl = 8
        e.payload = Presence.payload(displayName: "Prajwal", neighbours: [NodeID(2)])
        let decoded = try Envelope.decode(try e.encoded())
        #expect(decoded == e)
        #expect(try Presence.decode(decoded.payload) == Presence.Content(name: "Prajwal", neighbours: [NodeID(2)]))
    }

    @Test func rejectsTooShort() {
        #expect(throws: Envelope.DecodeError.tooShort) { try Envelope.decode(Data(Self.golden.prefix(31))) }
    }

    @Test func rejectsCorruptHeader() {
        var bytes = Self.golden
        bytes[5] ^= 0xFF
        #expect(throws: Envelope.DecodeError.badCRC) { try Envelope.decode(Data(bytes)) }
    }

    @Test func rejectsUnknownVersionAndType() throws {
        var v2 = Self.golden
        v2[0] = 2
        Self.fixCRC(&v2)
        #expect(throws: Envelope.DecodeError.unsupportedVersion(2)) { try Envelope.decode(Data(v2)) }

        var t9 = Self.golden
        t9[1] = 9
        Self.fixCRC(&t9)
        #expect(throws: Envelope.DecodeError.unknownType(9)) { try Envelope.decode(Data(t9)) }
    }

    @Test func rejectsLengthMismatch() {
        #expect(throws: Envelope.DecodeError.lengthMismatch) { try Envelope.decode(Data(Self.golden + [0xAA])) }
        #expect(throws: Envelope.DecodeError.lengthMismatch) { try Envelope.decode(Data(Self.golden.dropLast())) }
    }

    @Test func rejectsOversizePayload() {
        var e = Self.sample
        e.payload = Data(count: Envelope.maxPayload + 1)
        #expect(throws: Envelope.EncodeError.payloadTooLarge(Envelope.maxPayload + 1)) { try e.encoded() }
    }

    @Test func headerDecodeAcceptsUnknownTypes() throws {
        var t9 = Self.golden
        t9[1] = 9
        Self.fixCRC(&t9)
        let raw = try Envelope.decodeHeader(Data(t9))
        #expect(raw.rawType == 9)
        #expect(raw.ttl == 1)
        #expect(raw.msgId == Self.sample.msgId)
        #expect(raw.senderId == Self.sample.senderId)
        #expect(raw.timestampMillis == Self.sample.timestampMillis)
        #expect(raw.payload == Data([0x02]))
        // Re-encodes byte for byte, so an unknown type can be relayed intact.
        #expect(try raw.encoded() == Data(t9))
    }

    @Test func headerDecodeMatchesFullDecodeForKnownTypes() throws {
        let raw = try Envelope.decodeHeader(Data(Self.golden))
        #expect(raw.rawType == MessageType.preset.rawValue)
        #expect(Envelope(raw) == Self.sample)
    }

    @Test func headerDecodeStillRejectsDamage() {
        var corrupt = Self.golden
        corrupt[5] ^= 0xFF
        #expect(throws: Envelope.DecodeError.badCRC) { try Envelope.decodeHeader(Data(corrupt)) }
        var v2 = Self.golden
        v2[0] = 2
        Self.fixCRC(&v2)
        #expect(throws: Envelope.DecodeError.unsupportedVersion(2)) { try Envelope.decodeHeader(Data(v2)) }
        #expect(throws: Envelope.DecodeError.lengthMismatch) { try Envelope.decodeHeader(Data(Self.golden + [0xAA])) }
        #expect(throws: Envelope.DecodeError.tooShort) { try Envelope.decodeHeader(Data(Self.golden.prefix(31))) }
    }

    /// Recomputes the header CRC after a deliberate field edit, so a test can
    /// reach the version/type checks that sit behind the CRC check.
    static func fixCRC(_ bytes: inout [UInt8]) {
        let crc = CRC16.ccittFalse(bytes[0..<30])
        bytes[30] = UInt8(crc >> 8)
        bytes[31] = UInt8(crc & 0xFF)
    }
}
