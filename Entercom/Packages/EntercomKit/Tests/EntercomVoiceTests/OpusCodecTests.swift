import FixtureKit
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

    /// Written by the real device test, then pulled into fixtures/ for the reverse interop gate.
    @Test func decodesTheRealmesPackets() throws {
        let url = Fixture.defaultDirectory.appendingPathComponent("opus-android.json")
        guard FileManager.default.fileExists(atPath: url.path) else {
            withKnownIssue("opus-android.json not pulled from the realme yet") {
                Issue.record("The Android device fixture is absent")
            }
            return
        }
        let fixture = try JSONDecoder().decode(AndroidOpusFixture.self, from: Data(contentsOf: url))
        #expect(fixture.name == "opus-android")
        #expect(fixture.generatedBy == "android")
        #expect(Set(fixture.cases.map(\.id)) == ["tone440", "noise"])
        #expect(fixture.cases.count == 2)
        for clip in fixture.cases {
            #expect(clip.sampleRate == Signals.sampleRate)
            #expect(clip.samples == 16_000)
            #expect(!clip.packets.isEmpty)
            let packets = try clip.packets.map { hex in
                let packet = try #require(Fixture.data(hex: hex))
                let toc = try #require(packet.first)
                #expect(Signals.isTwentyMsSingleFrame(toc), "\(clip.id): TOC isn't 20 ms x 1")
                return packet
            }
            let decoded = try OpusCodec.decode(packets)
            #expect(abs(decoded.count - clip.samples) <= 1_000, "\(clip.id): \(decoded.count) samples")
            let sourceRms = Double(clip.sourceRmsE4) / 10_000
            let ratio = Signals.rms(decoded) / sourceRms
            #expect(abs(ratio - 1) <= Signals.rmsTolerance(clip.id), "\(clip.id): RMS ratio \(ratio)")
            if clip.id == "tone440" {
                #expect(abs(Signals.peakHz(decoded) - 440) <= 4, "tone440: peak")
            }
        }
    }
}

private struct AndroidOpusFixture: Decodable {
    let name: String
    let generatedBy: String
    let cases: [Clip]

    struct Clip: Decodable {
        let id: String
        let sampleRate: Int
        let samples: Int
        let sourceRmsE4: Int
        let packets: [String]
    }
}
