import CoreImage
import CryptoKit
import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

@Suite struct InviteTests {
    static func hex(_ s: String) -> Data {
        let digits = s.filter(\.isHexDigit)
        var out = Data()
        var i = digits.startIndex
        while i < digits.endIndex {
            let j = digits.index(i, offsetBy: 2)
            out.append(UInt8(digits[i..<j], radix: 16)!)
            i = j
        }
        return out
    }

    /// Spec §2 layout, assembled by hand for `Fixtures.loop`.
    static let golden = hex("""
        01
        000102030405060708090a0b0c0d0e0f
        a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf
        00000001
        0102030405060708
        0b 53554e4441592052494445
        01
        00 08 53544f5050494e47
        01 06 48415a415244
        00 07 524547524f5550
        00 08 50554e4354555245
        00 04 4c454654
        00 05 5249474854
        """)

    @Test func encodesTheGoldenBytes() {
        #expect(LoopInvite.encode(Fixtures.loop) == Self.golden)
    }

    @Test func decodesTheGoldenBytes() throws {
        let loop = try LoopInvite.decode(Self.golden)
        #expect(loop == Fixtures.loop)
        #expect(loop.keyData == Fixtures.keyBytes)
        #expect(loop.config.editor == Fixtures.editor)
    }

    @Test func roundTripsEveryTemplateAndMultiByteText() throws {
        for template in LoopTemplate.builtIns {
            let loop = Loop.create(name: "Café 🚲", template: template, editor: NodeID(.max))
            #expect(try LoopInvite.decode(LoopInvite.encode(loop)) == loop.withoutSigningKey)
        }
        let keys = ["ÜBER", "ß", "🚨 SOS", "x", "SIXTEEN BYTES!!!", "日本"].enumerated()
            .map { PresetKey(label: $1, urgent: $0 == 2) }
        let custom = Loop(loopId: .random(), key: SymmetricKey(size: .bits256), config: try LoopConfig(
            name: String(repeating: "N", count: 32), template: LoopTemplate(id: .custom, keys: keys),
            version: .max, editor: NodeID(1)))
        #expect(try LoopInvite.decode(LoopInvite.encode(custom)) == custom)
    }

    @Test func rejectsUnknownVersion() {
        var bytes = Self.golden
        bytes[0] = 3
        #expect(throws: LoopDecodeError.unsupportedVersion(3)) { try LoopInvite.decode(bytes) }
    }

    @Test func rejectsEveryTruncation() {
        for length in 0..<Self.golden.count {
            #expect(throws: LoopDecodeError.self) { try LoopInvite.decode(Self.golden.prefix(length)) }
        }
        #expect(throws: LoopDecodeError.truncated) { try LoopInvite.decode(Self.golden.dropLast()) }
    }

    @Test func rejectsTrailingBytes() {
        #expect(throws: LoopDecodeError.trailingBytes) { try LoopInvite.decode(Self.golden + Data([0])) }
    }

    @Test func rejectsInvalidTemplates() {
        // Offsets into the golden bytes.
        let templateByte = 1 + 16 + 32 + 4 + 8 + 1 + 11
        let firstFlags = templateByte + 1
        let secondFlags = firstFlags + 2 + 8

        var unknown = Self.golden
        unknown[templateByte] = 9
        #expect(throws: LoopDecodeError.unknownTemplate(9)) { try LoopInvite.decode(unknown) }

        var twoUrgent = Self.golden
        twoUrgent[firstFlags] = 1
        #expect(throws: LoopDecodeError.invalidConfig(.urgentCount(2))) { try LoopInvite.decode(twoUrgent) }

        var noUrgent = Self.golden
        noUrgent[secondFlags] = 0
        #expect(throws: LoopDecodeError.invalidConfig(.urgentCount(0))) { try LoopInvite.decode(noUrgent) }

        // A 17-byte label, otherwise well-formed.
        var longLabel = Self.golden.prefix(firstFlags)
        longLabel += Data([0, 17]) + Data(repeating: 0x41, count: 17)
        longLabel += Self.golden.suffix(from: secondFlags)
        #expect(throws: LoopDecodeError.invalidConfig(.labelLength(index: 0))) { try LoopInvite.decode(longLabel) }
    }

    @Test func rejectsBadNames() {
        let nameLen = 1 + 16 + 32 + 4 + 8
        var long = Self.golden.prefix(nameLen)
        long += Data([33]) + Data(repeating: 0x41, count: 33)
        long += Self.golden.suffix(from: nameLen + 1 + 11)
        #expect(throws: LoopDecodeError.invalidConfig(.nameTooLong)) { try LoopInvite.decode(long) }

        var badUTF8 = Self.golden
        badUTF8[nameLen + 1] = 0xFF
        #expect(throws: LoopDecodeError.invalidUTF8) { try LoopInvite.decode(badUTF8) }
    }

    @Test func urlIsBase64URLOfThePayload() throws {
        let url = LoopInvite.url(for: Fixtures.loop)
        let expected = Self.golden.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
        #expect(url.absoluteString == "entercom://join/" + expected)
        #expect(try LoopInvite.decode(url: url) == Fixtures.loop)
        // A pasted code on the Mac: the URL or just the base64url part,
        // with stray whitespace.
        #expect(try LoopInvite.decode(text: "  \(url.absoluteString)\n") == Fixtures.loop)
        #expect(try LoopInvite.decode(text: expected) == Fixtures.loop)
    }

    @Test func base64URLHandlesEveryPaddingLength() throws {
        for count in 0..<8 {
            let data = Data((0..<count).map { UInt8(0xF8 &+ $0) })
            let text = Base64URL.encode(data)
            #expect(!text.contains("=") && !text.contains("+") && !text.contains("/"))
            #expect(Base64URL.decode(text) == data)
        }
        #expect(Base64URL.decode("a") == nil)
        #expect(Base64URL.decode("ab$d") == nil)
    }

    @Test func rejectsForeignURLs() {
        #expect(throws: LoopDecodeError.notAnInvite) { try LoopInvite.decode(url: URL(string: "https://example.com/join/AQ")!) }
        #expect(throws: LoopDecodeError.notAnInvite) { try LoopInvite.decode(url: URL(string: "entercom://leave/AQ")!) }
        #expect(throws: LoopDecodeError.notAnInvite) { try LoopInvite.decode(text: "not base64 !!") }
    }

    @Test func qrImageEncodesTheInviteURL() throws {
        let url = LoopInvite.url(for: Fixtures.loop).absoluteString
        let image = try #require(QRImage.make(url, scale: 4))
        #expect(image.width == image.height)
        #expect(image.width % 4 == 0)

        let detector = try #require(CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: nil))
        let features = detector.features(in: CIImage(cgImage: image)).compactMap { $0 as? CIQRCodeFeature }
        #expect(features.map(\.messageString) == [url])
    }
}
