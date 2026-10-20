import FixtureKit
import Foundation
import Testing
@testable import EntercomVoice

@Suite struct FixturesEarconsTests {
    @Test func earcons() throws {
        let sounds: [(String, Earcon)] = [
            ("listenOpen", .listenOpen), ("sent", .sent), ("roger", .roger),
            ("error", .error), ("memberJoin", .riderJoin), ("memberLost", .riderLost)
        ]
        var cases: [[String: Any]] = []
        for rate in [16_000, 48_000] {
            for (name, sound) in sounds {
                let samples = EarconSynth.samples(for: sound, sampleRate: Double(rate))
                var bytes = Data()
                for sample in samples {
                    var bits = sample.bitPattern.littleEndian
                    withUnsafeBytes(of: &bits) { bytes.append(contentsOf: $0) }
                }
                cases.append([
                    "id": "\(name)-\(rate)", "earcon": name, "sampleRate": rate,
                    "expect": ["count": samples.count,
                        "durationUs": Int((EarconSynth.targetDuration(of: sound) * 1_000_000).rounded()),
                        "peakE6": Int(((samples.map { abs($0) }.max() ?? 0) * 1_000_000).rounded()),
                        "pcmF32LE": Fixture.hex(bytes)]
                ])
            }
        }
        try Fixture(name: "earcons", cases: cases).check()
    }
}
