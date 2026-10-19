import Foundation
import Testing
@testable import EntercomCore

@Suite struct PayloadTests {
    @Test func textPresetIsFlagsThenLabel() throws {
        #expect(TextPreset(label: "HAZARD", urgent: true).payload == Data([1]) + Data("HAZARD".utf8))
        #expect(TextPreset(label: "LEFT", urgent: false).payload == Data([0]) + Data("LEFT".utf8))
        #expect(try TextPreset.decode(Data([1]) + Data("HELP".utf8)) == TextPreset(label: "HELP", urgent: true))
        #expect(TextPreset.maxLabelBytes == 16)
    }

    @Test func textPresetTruncatesOnACharacterBoundary() throws {
        // 5 × "🚨" = 20 bytes → 4 × "🚨" = 16 bytes.
        let preset = TextPreset(label: String(repeating: "🚨", count: 5), urgent: true)
        #expect(preset.label == String(repeating: "🚨", count: 4))
        #expect(preset.payload.count == 17)
        // "ABCDEFGHIJKLMNO" + "é" = 15 + 2 bytes → the é goes, not half of it.
        let accent = TextPreset(label: "ABCDEFGHIJKLMNOé", urgent: false)
        #expect(accent.label == "ABCDEFGHIJKLMNO")
        #expect(try TextPreset.decode(accent.payload) == accent)
        #expect(TextPreset(label: "SIXTEEN BYTES!!!", urgent: false).label == "SIXTEEN BYTES!!!")
    }

    @Test func textPresetIgnoresReservedFlagBits() throws {
        #expect(try TextPreset.decode(Data([0xFE]) + Data("REST".utf8)) == TextPreset(label: "REST", urgent: false))
        #expect(try TextPreset.decode(Data([0xFF]) + Data("REST".utf8)) == TextPreset(label: "REST", urgent: true))
    }

    @Test func textPresetRejectsBadPayloads() {
        #expect(throws: PayloadError.malformed) { try TextPreset.decode(Data()) }
        #expect(throws: PayloadError.malformed) { try TextPreset.decode(Data([1])) } // no label
        #expect(throws: PayloadError.tooLong) { try TextPreset.decode(Data([0]) + Data(repeating: 0x41, count: 17)) }
        #expect(throws: PayloadError.malformed) { try TextPreset.decode(Data([0, 0xFF, 0xFE])) }
        // A multi-byte character cut in half on the wire is invalid UTF-8.
        #expect(throws: PayloadError.malformed) { try TextPreset.decode(Data([0]) + Data("é".utf8).prefix(1)) }
        // M1's one-byte preset ids are not text presets.
        #expect(throws: PayloadError.malformed) { try TextPreset.decode(Data([2])) }
    }

    @Test func textPresetSpokenTextIsSentenceCase() {
        #expect(TextPreset(label: "WHICH WAY?", urgent: false).spokenText == "Which way?")
        #expect(TextPreset(label: "ON MY WAY", urgent: false).spokenText == "On my way")
        #expect(TextPreset(label: "HAZARD", urgent: true).spokenText == "Hazard")
        #expect(TextPreset(label: "ÜBER", urgent: false).spokenText == "Über")
        #expect(TextPreset(label: "🚨 SOS", urgent: true).spokenText == "🚨 sos")
    }

    @Test func loopConfigIsTypeSixAndReliableLikePresets() {
        #expect(MessageType.loopConfig.rawValue == 6)
        #expect(MessageType.allReliable == [.preset, .loopConfig, .loopEnd])
        #expect(!MessageType.voiceClip.isReliable && !MessageType.ack.isReliable)
    }

    @Test func loopEndIsTypeSevenAndReliable() {
        // M3.1 §8: the starter's signed "end for everyone" is acked, stored
        // and replayed, so a member out of range still gets it later.
        #expect(MessageType(rawValue: 7) == .loopEnd)
        #expect(MessageType.loopEnd.isReliable)
    }

    @Test func ackIsACountThenBigEndianMsgIds() throws {
        let payload = Ack.payload(acking: [0x0102_0304_0506_0708, 9])
        #expect(payload == Data([2, 1, 2, 3, 4, 5, 6, 7, 8, 0, 0, 0, 0, 0, 0, 0, 9]))
        #expect(try Ack.decode(payload) == [0x0102_0304_0506_0708, 9])
        #expect(try Ack.decode(Ack.payload(acking: 7)) == [7])
        let full = (1...UInt64(Ack.maxIds)).map { $0 }
        #expect(try Ack.decode(Ack.payload(acking: full)) == full)

        #expect(throws: PayloadError.malformed) { try Ack.decode(Data()) }
        #expect(throws: PayloadError.malformed) { try Ack.decode(Data([0])) } // count 0
        #expect(throws: PayloadError.malformed) { try Ack.decode(Data([1, 2, 3])) } // short
        #expect(throws: PayloadError.malformed) { try Ack.decode(Data([1] + [UInt8](repeating: 0, count: 9))) } // long
        // Count 33 is over the limit even when the bytes are all there.
        #expect(throws: PayloadError.malformed) { try Ack.decode(Data([33] + [UInt8](repeating: 0, count: 33 * 8))) }
        // The old single-id form (8 bytes, no count) is not accepted.
        #expect(throws: PayloadError.malformed) { try Ack.decode(Data([1, 2, 3, 4, 5, 6, 7, 8])) }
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

    // MARK: - Presence (M2.3 §4)

    @Test func presenceCarriesNameAndNeighbours() throws {
        let ids = [NodeID(0x0102_0304_0506_0708), NodeID(9)]
        let payload = Presence.payload(displayName: "Al", neighbours: ids)
        #expect(payload == Data([2, 0x41, 0x6C, 2, 1, 2, 3, 4, 5, 6, 7, 8, 0, 0, 0, 0, 0, 0, 0, 9]))
        let decoded = try Presence.decode(payload)
        #expect(decoded.name == "Al")
        #expect(decoded.neighbours == ids)
    }

    @Test func presenceWithNoNeighboursIsStillTheNewForm() throws {
        let payload = Presence.payload(displayName: "Al", neighbours: [])
        #expect(payload == Data([2, 0x41, 0x6C, 0]))
        let decoded = try Presence.decode(payload)
        #expect(decoded.name == "Al")
        #expect(decoded.neighbours == [])
    }

    @Test func presenceDecodesTheOldNameOnlyForm() throws {
        // What M2.1/M2.2 builds send: the bare hello encoding.
        let decoded = try Presence.decode(Hello.payload(displayName: "Prajwal"))
        #expect(decoded.name == "Prajwal")
        #expect(decoded.neighbours == nil) // unknown, not "none"
        #expect(try Presence.decode(Data()).name == "")
        #expect(try Presence.decode(Hello.payload(displayName: String(repeating: "x", count: 32))).name
            == String(repeating: "x", count: 32))
    }

    @Test func presenceKeepsAtMostSixteenNeighbours() throws {
        let ids = (1...20).map { NodeID(UInt64($0)) }
        let decoded = try Presence.decode(Presence.payload(displayName: "N", neighbours: ids))
        #expect(decoded.neighbours == Array(ids.prefix(Presence.maxNeighbours)))
        #expect(Presence.maxNeighbours == 16)
    }

    @Test func presenceTruncatesLongNamesLikeHello() throws {
        let payload = Presence.payload(displayName: String(repeating: "🚲", count: 11), neighbours: [NodeID(1)])
        let decoded = try Presence.decode(payload)
        #expect(decoded.name == String(repeating: "🚲", count: 8))
        #expect(decoded.neighbours == [NodeID(1)])
    }

    /// A newer build may list more neighbours than we keep: the first 16
    /// are read and the rest skipped, rather than losing the whole presence.
    @Test func presenceAcceptsMoreThanSixteenNeighbours() throws {
        var bytes: [UInt8] = [2, 0x41, 0x6C, 20]
        for i in 1...20 as ClosedRange<UInt64> { bytes += withUnsafeBytes(of: i.bigEndian) { Array($0) } }
        let decoded = try Presence.decode(Data(bytes))
        #expect(decoded.name == "Al")
        #expect(decoded.neighbours == (1...16).map { NodeID($0) })
        // Still exact: a count that doesn't match the bytes isn't the new form.
        #expect(throws: PayloadError.self) { try Presence.decode(Data(bytes.dropLast())) }
    }

    @Test func presenceRejectsMalformedNewForms() {
        // Too long for either form.
        #expect(throws: PayloadError.self) { try Presence.decode(Data([1, 0x41, 17] + [UInt8](repeating: 0, count: 16 * 8))) }
        #expect(throws: PayloadError.self) { try Presence.decode(Data(count: 60)) }
        // Invalid UTF-8 in either form.
        #expect(throws: PayloadError.malformed) { try Presence.decode(Data([0xFF, 0xFE])) }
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
