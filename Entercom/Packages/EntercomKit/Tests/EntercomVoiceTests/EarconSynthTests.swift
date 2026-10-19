import Foundation
import Testing
@testable import EntercomVoice

@Suite("EarconSynth")
struct EarconSynthTests {
    static let rate = EarconSynth.defaultSampleRate
    static let targets: [Earcon: Double] = [
        .listenOpen: 0.180, .sent: 0.070, .roger: 0.260,
        .error: 0.240, .riderJoin: 0.060, .riderLost: 0.090,
    ]

    private func crossings(_ s: ArraySlice<Float>) -> Int {
        zip(s, s.dropFirst()).filter { ($0 < 0) != ($1 < 0) }.count
    }

    @Test(arguments: Earcon.allCases)
    func durationPeakAndEdges(_ e: Earcon) throws {
        let s = EarconSynth.samples(for: e)
        let dur = Double(s.count) / Self.rate
        let target = try #require(Self.targets[e])
        print("EARCON \(e.rawValue) ms=\(dur * 1000) peak=\(s.map { abs($0) }.max()!)")
        #expect(abs(dur - target) <= target * 0.2)
        #expect(dur < 0.4)
        #expect(s.allSatisfy { !$0.isNaN && abs($0) <= 0.6 })
        #expect(abs(s.first!) < 0.02 && abs(s.last!) < 0.02)
        #expect(s.contains { abs($0) > 0.1 })
    }

    @Test(arguments: Earcon.allCases)
    func deterministic(_ e: Earcon) {
        #expect(EarconSynth.samples(for: e) == EarconSynth.samples(for: e))
    }

    @Test func otherSampleRate() {
        let s = EarconSynth.samples(for: .roger, sampleRate: 48_000)
        #expect(abs(Double(s.count) / 48_000 - 0.26) < 0.01)
    }

    @Test func listenOpenRises() {
        let s = EarconSynth.samples(for: .listenOpen)
        let mid = s.count / 2
        #expect(crossings(s[mid...]) > crossings(s[..<mid]))
    }

    @Test func riderJoinRisesAndLostFalls() {
        // Compare the inner thirds (ramps excluded).
        func halves(_ s: [Float]) -> (Int, Int) {
            let a = s.count / 6, b = s.count / 2, c = s.count * 5 / 6
            return (crossings(s[a..<b]), crossings(s[b..<c]))
        }
        let (j1, j2) = halves(EarconSynth.samples(for: .riderJoin))
        let (l1, l2) = halves(EarconSynth.samples(for: .riderLost))
        #expect(j2 > j1)
        #expect(l2 < l1)
    }

    @Test func errorHasTwoBuzzesWithSilentGap() {
        let s = EarconSynth.samples(for: .error)
        let gapStart = Int(0.080 * Self.rate), gapEnd = Int(0.120 * Self.rate)
        #expect(s[gapStart..<gapEnd].allSatisfy { abs($0) < 0.01 })
        #expect(s[..<gapStart].contains { abs($0) > 0.2 })
        #expect(s[gapEnd...].contains { abs($0) > 0.2 })
    }

    @Test func rogerTailDecays() {
        let s = EarconSynth.samples(for: .roger)
        let tail = s[Int(0.120 * Self.rate)...]
        func rms(_ x: ArraySlice<Float>) -> Float { (x.reduce(0) { $0 + $1 * $1 } / Float(x.count)).squareRoot() }
        let half = tail.startIndex + tail.count / 2
        #expect(rms(tail[..<half]) > rms(tail[half...]))
    }

    /// Renders WAVs for a listen check when ENTERCOM_EARCON_WAV_DIR is set.
    @Test func writeWavsIfRequested() throws {
        guard let dir = ProcessInfo.processInfo.environment["ENTERCOM_EARCON_WAV_DIR"] else { return }
        try FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        for e in Earcon.allCases {
            let s = EarconSynth.samples(for: e)
            var d = Data()
            func u32(_ v: UInt32) { withUnsafeBytes(of: v.littleEndian) { d.append(contentsOf: $0) } }
            func u16(_ v: UInt16) { withUnsafeBytes(of: v.littleEndian) { d.append(contentsOf: $0) } }
            d.append(contentsOf: Array("RIFF".utf8)); u32(UInt32(36 + s.count * 2))
            d.append(contentsOf: Array("WAVEfmt ".utf8)); u32(16); u16(1); u16(1)
            u32(UInt32(Self.rate)); u32(UInt32(Self.rate) * 2); u16(2); u16(16)
            d.append(contentsOf: Array("data".utf8)); u32(UInt32(s.count * 2))
            for x in s { u16(UInt16(bitPattern: Int16(max(-1, min(1, x)) * 32767))) }
            try d.write(to: URL(fileURLWithPath: dir).appendingPathComponent("\(e.rawValue).wav"))
        }
    }
}
