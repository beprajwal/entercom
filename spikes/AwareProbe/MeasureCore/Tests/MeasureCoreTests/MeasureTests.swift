import Foundation
import Testing
@testable import MeasureCore

// NOTE: The plan specified XCTest, but XCTest ships only with Xcode and this
// package must test under CommandLineTools. Swift Testing (bundled with the
// CLT toolchain) is used instead; assertions and tolerances are identical.

@Suite struct MeasureTests {
    @Test func chunkRoundTrip() throws {
        let c = Chunk(seq: 42, sentAtNanos: 1_000_000, payloadSize: 1024)
        let data = c.encoded()
        #expect(data.count == Chunk.headerSize + 1024)
        let d = try #require(Chunk.decode(data))
        #expect(d.seq == 42)
        #expect(d.sentAtNanos == 1_000_000)
    }

    @Test func decodeRejectsShortData() {
        #expect(Chunk.decode(Data([0x01, 0x02])) == nil)
    }

    @Test func statsThroughputAndLoss() {
        var s = RunStats(startedAtNanos: 0)
        for seq in [0, 1, 2, 4, 5, 6, 8, 9] {
            s.record(seq: UInt32(seq), bytes: 1000, sentAtNanos: UInt64(seq) * 100_000_000,
                     receivedAtNanos: UInt64(seq) * 100_000_000 + 20_000_000)
        }
        s.close(expectedCount: 10, endedAtNanos: 1_000_000_000)
        #expect(s.received == 8)
        #expect(abs(s.lossPercent - 20.0) <= 0.01)
        #expect(abs(s.kbps - 64.0) <= 0.5)
        #expect(abs(s.meanLatencyMillis - 20.0) <= 0.01)
    }

    @Test func negativeClockDeltaClampsToZeroLatency() {
        var s = RunStats(startedAtNanos: 0)
        s.record(seq: 0, bytes: 100, sentAtNanos: 5_000_000, receivedAtNanos: 1_000_000)
        s.close(expectedCount: 1, endedAtNanos: 100_000_000)
        #expect(s.received == 1)
        #expect(s.meanLatencyMillis == 0)
    }

    @Test func liveKbpsMidRun() {
        var s = RunStats(startedAtNanos: 0)
        s.record(seq: 0, bytes: 1000, sentAtNanos: 0, receivedAtNanos: 10_000_000)
        // No close() — mid-run readout: 1000 B * 8 bits over 1 s = 8 kbps.
        #expect(abs(s.liveKbps(atNanos: 1_000_000_000) - 8.0) <= 0.01)
        #expect(s.liveKbps(atNanos: 0) == 0)
    }

    @Test func csvLine() {
        var s = RunStats(startedAtNanos: 0)
        s.record(seq: 0, bytes: 500, sentAtNanos: 0, receivedAtNanos: 5_000_000)
        s.close(expectedCount: 1, endedAtNanos: 100_000_000)
        let csv = CSVLog.line(run: "bench-1m", role: "subscriber", stats: s)
        #expect(csv.hasPrefix("bench-1m,subscriber,1,1,0.00,"))
    }
}
