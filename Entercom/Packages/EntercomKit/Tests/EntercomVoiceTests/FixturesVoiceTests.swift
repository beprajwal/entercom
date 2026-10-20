import EntercomCore
import FixtureKit
import Foundation
import Testing
@testable import EntercomVoice

/// The two test signals the Opus fixtures are made of, as exact recipes the
/// Android port (`voice`'s `Signals.kt`) reproduces sample for sample:
/// everything in `Double`, rounded to `Float` once at the end.
enum Signals {
    static let sampleRate = 16_000

    /// 1 s of `0.3 · sin(2π · 440 · i / 16 000)`.
    static func tone440(count: Int = 16_000) -> [Float] {
        (0..<count).map { i in Float(0.3 * sin(2 * Double.pi * 440 * Double(i) / Double(sampleRate))) }
    }

    /// 1 s of SplitMix64(0xE17EC0DE) white noise in [−1, 1) (`(next >> 11) / 2^53 · 2 − 1`)
    /// through the one-pole low-pass `y = 0.2 x + 0.8 y`, scaled to RMS 0.2.
    static func noise(count: Int = 16_000) -> [Float] {
        var state: UInt64 = 0xE17E_C0DE
        var y = 0.0
        var out: [Double] = []
        out.reserveCapacity(count)
        for _ in 0..<count {
            state &+= 0x9E37_79B9_7F4A_7C15
            var z = state
            z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
            z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
            z ^= z >> 31
            let x = Double(z >> 11) * 0x1p-53 * 2 - 1
            y = 0.2 * x + 0.8 * y
            out.append(y)
        }
        let rms = (out.reduce(0) { $0 + $1 * $1 } / Double(count)).squareRoot()
        return out.map { Float($0 * 0.2 / rms) }
    }

    /// Root mean square, accumulated in `Double`.
    static func rms(_ s: [Float]) -> Double {
        guard !s.isEmpty else { return 0 }
        return (s.reduce(0.0) { $0 + Double($1) * Double($1) } / Double(s.count)).squareRoot()
    }

    /// RMS × 10 000, rounded: the fixtures' integer form.
    static func rmsE4(_ s: [Float]) -> Int { Int((rms(s) * 10_000).rounded()) }

    /// The strongest frequency (Hz) of a 4 096-point DFT taken from `offset`
    /// (past the codec's priming), bins 1…2 047.
    static func peakHz(_ s: [Float], offset: Int = 2_000) -> Double {
        let n = 4_096
        guard s.count >= offset + n else { return 0 }
        var best = 0, bestPower = -1.0
        for k in 1..<(n / 2) {
            var re = 0.0, im = 0.0
            let w = 2 * Double.pi * Double(k) / Double(n)
            for i in 0..<n {
                let v = Double(s[offset + i])
                re += v * cos(w * Double(i))
                im -= v * sin(w * Double(i))
            }
            let power = re * re + im * im
            if power > bestPower { (best, bestPower) = (k, power) }
        }
        return Double(best) * Double(sampleRate) / Double(n)
    }

    /// RFC 6716 §3.1: the TOC says 20 ms (config 1, 5, 9, 13, 15, 19, 23,
    /// 27, 31) and one frame (code 0).
    static func isTwentyMsSingleFrame(_ toc: UInt8) -> Bool {
        [1, 5, 9, 13, 15, 19, 23, 27, 31].contains(Int(toc >> 3)) && toc & 3 == 0
    }

    /// The RMS bar: 10 % for the tone, 25 % for the noise (SILK at 8 kbps
    /// drops the top of a noise spectrum; the bar is about the packets
    /// decoding, not fidelity).
    static func rmsTolerance(_ id: String) -> Double { id == "noise" ? 0.25 : 0.10 }
}

/// Golden vectors for the voice codec (android spec §3, §5): `opus.json`,
/// two 1 s clips encoded on the Mac at the defaults (8 kbps, 20 ms), which
/// the realme must decode. The check asserts what the realme and A5 will
/// assert: 20 ms × 1 frame per packet, about 1 KB per second, and that the
/// Mac's own decode comes back at the source level.
@Suite struct FixturesVoiceTests {
    static func clip(_ id: String, _ samples: [Float], peakHz: Int) throws -> [String: Any] {
        let packets = try OpusCodec.encode(samples)
        let bytes = packets.reduce(0) { $0 + $1.count }
        #expect(packets.allSatisfy { Signals.isTwentyMsSingleFrame($0[0]) }, "\(id): a packet isn't 20 ms × 1")
        #expect((45...60).contains(packets.count), "\(id): \(packets.count) packets")
        #expect((600...1_600).contains(bytes), "\(id): \(bytes) bytes")
        let decoded = try OpusCodec.decode(packets)
        #expect(abs(decoded.count - samples.count) <= 1_000, "\(id): \(decoded.count) samples")
        let ratio = Signals.rms(decoded) / Signals.rms(samples)
        #expect(abs(ratio - 1) <= Signals.rmsTolerance(id), "\(id): RMS ratio \(ratio)")
        if peakHz > 0 { #expect(abs(Signals.peakHz(decoded) - Double(peakHz)) <= 4, "\(id): peak") }
        return [
            "id": id, "kind": "clip", "sampleRate": Signals.sampleRate, "samples": samples.count,
            "sourceRmsE4": Signals.rmsE4(samples), "peakHz": peakHz,
            "packets": packets.map { Fixture.hex($0) },
            "voiceClip": Fixture.hex(try VoiceClip(packets: packets).encoded()),
        ]
    }

    @Test func opus() throws {
        let cases = [
            try Self.clip("tone440", Signals.tone440(), peakHz: 440),
            try Self.clip("noise", Signals.noise(), peakHz: 0),
        ]
        try Fixture(name: "opus", cases: cases).check()
    }
}
