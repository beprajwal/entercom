import Foundation
import Testing
@testable import EntercomCore

@Suite struct PayloadTests {
    @Test func presetRoundTripAndIds() throws {
        #expect(Preset.allCases.map(\.rawValue) == [1, 2, 3, 4, 5, 6])
        for preset in Preset.allCases {
            #expect(try Preset.decode(preset.payload) == preset)
        }
        #expect(Preset.allCases.filter(\.isUrgent) == [.hazard])
    }

    @Test func presetRejectsBadPayloads() {
        #expect(throws: PayloadError.unknownPreset(7)) { try Preset.decode(Data([7])) }
        #expect(throws: PayloadError.malformed) { try Preset.decode(Data()) }
        #expect(throws: PayloadError.malformed) { try Preset.decode(Data([1, 2])) }
    }

    @Test func ackRoundTripIsEightBigEndianBytes() throws {
        let payload = Ack.payload(acking: 0x0102_0304_0506_0708)
        #expect(payload == Data([1, 2, 3, 4, 5, 6, 7, 8]))
        #expect(try Ack.decode(payload) == 0x0102_0304_0506_0708)
        #expect(throws: PayloadError.malformed) { try Ack.decode(Data([1, 2, 3])) }
        #expect(throws: PayloadError.malformed) { try Ack.decode(Data(repeating: 0, count: 9)) }
    }

    @Test func onlyPresetsAreReliable() {
        #expect(MessageType.ack.rawValue == 5)
        #expect(MessageType.preset.isReliable)
        for type in [MessageType.voiceClip, .hello, .presence, .ack] { #expect(!type.isReliable) }
    }

    @Test func helloRoundTrip() throws {
        #expect(try Hello.decode(Hello.payload(displayName: "Prajwal")) == "Prajwal")
    }

    @Test func helloTruncatesOnCharacterBoundary() throws {
        // 11 × "🚲" (4 bytes each) = 44 bytes → truncated to 8 bikes = 32 bytes.
        let payload = Hello.payload(displayName: String(repeating: "🚲", count: 11))
        #expect(payload.count == 32)
        #expect(try Hello.decode(payload) == String(repeating: "🚲", count: 8))
    }

    @Test func helloRejectsOversizeAndInvalidUTF8() {
        #expect(throws: PayloadError.tooLong) { try Hello.decode(Data(count: 33)) }
        #expect(throws: PayloadError.malformed) { try Hello.decode(Data([0xFF, 0xFE])) }
    }

    @Test func voiceClipRoundTrip() throws {
        let clip = VoiceClip(packets: [Data([1, 2, 3]), Data(), Data(repeating: 9, count: 40)])
        let bytes = try clip.encoded()
        // 4-byte clip header + (2+3) + (2+0) + (2+40)
        #expect(bytes.count == 4 + 5 + 2 + 42)
        #expect(try VoiceClip.decode(bytes) == clip)
        #expect(clip.durationSeconds == 0.06)
    }

    @Test func voiceClipRejectsTruncationAndTrailingBytes() throws {
        let bytes = try VoiceClip(packets: [Data([1, 2, 3])]).encoded()
        #expect(throws: PayloadError.malformed) { try VoiceClip.decode(bytes.dropLast()) }
        #expect(throws: PayloadError.malformed) { try VoiceClip.decode(bytes + Data([0])) }
        #expect(throws: PayloadError.malformed) { try VoiceClip.decode(Data([1])) }
    }
}
