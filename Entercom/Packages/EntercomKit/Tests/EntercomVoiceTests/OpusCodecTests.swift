import Foundation
import Testing
@testable import EntercomVoice

@Suite struct OpusCodecTests {
    /// 1 s of a 300 Hz tone at amplitude 0.3 (RMS ≈ 0.21).
    static let tone: [Float] = (0..<16_000).map { i in
        0.3 * sin(Float(i) * 2 * .pi * 300 / 16_000)
    }

    static func rms(_ s: [Float]) -> Float {
        (s.reduce(0) { $0 + $1 * $1 } / Float(max(s.count, 1))).squareRoot()
    }

    @Test func encodesAtRoughlyTargetBitrate() throws {
        let packets = try OpusCodec.encode(Self.tone)
        let bytes = packets.reduce(0) { $0 + $1.count }
        // 20 ms packets → ~50 per second; 8 kbps → ~1,000 bytes per second.
        #expect((45...60).contains(packets.count))
        #expect((600...1_600).contains(bytes))
    }

    @Test func roundTripPreservesLengthAndEnergy() throws {
        let decoded = try OpusCodec.decode(try OpusCodec.encode(Self.tone))
        // Codec priming/padding adds or trims a little; within one packet-ish.
        #expect(abs(decoded.count - Self.tone.count) <= 1_000)
        let ratio = Self.rms(decoded) / Self.rms(Self.tone)
        #expect((0.5...1.5).contains(ratio))
    }

    @Test func emptyInputIsEmptyOutput() throws {
        #expect(try OpusCodec.encode([]).isEmpty)
        #expect(try OpusCodec.decode([]).isEmpty)
    }
}
