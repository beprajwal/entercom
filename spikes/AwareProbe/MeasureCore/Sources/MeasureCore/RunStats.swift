import Foundation

public struct RunStats {
    public let startedAtNanos: UInt64
    public private(set) var received = 0
    public private(set) var bytes = 0
    private var latenciesNanos: [UInt64] = []
    public private(set) var expected = 0
    private var endedAtNanos: UInt64 = 0

    public init(startedAtNanos: UInt64) { self.startedAtNanos = startedAtNanos }

    public mutating func record(seq: UInt32, bytes count: Int, sentAtNanos: UInt64, receivedAtNanos: UInt64) {
        received += 1
        bytes += count
        // Defensive clamp: cross-device clocks are independent, so a negative
        // delta is possible; never trap mid-run. Proper clock sync is a later task.
        let latency = receivedAtNanos >= sentAtNanos ? receivedAtNanos - sentAtNanos : 0
        latenciesNanos.append(latency)
    }

    public mutating func close(expectedCount: Int, endedAtNanos: UInt64) {
        expected = expectedCount
        self.endedAtNanos = endedAtNanos
    }

    public var lossPercent: Double {
        expected == 0 ? 0 : Double(expected - received) / Double(expected) * 100
    }
    /// Mid-run throughput readout; `kbps` is 0 until close() sets endedAtNanos.
    public func liveKbps(atNanos now: UInt64) -> Double {
        let secs = now > startedAtNanos ? Double(now - startedAtNanos) / 1e9 : 0
        return secs <= 0 ? 0 : Double(bytes) * 8 / secs / 1000
    }

    public var kbps: Double {
        // A lazily started run (first chunk on RX notify) stamps startedAtNanos
        // just after that chunk's receivedAtNanos, so a one-chunk run ends
        // before it starts. Unsigned subtraction would trap; report 0 instead.
        guard endedAtNanos > startedAtNanos else { return 0 }
        let secs = Double(endedAtNanos - startedAtNanos) / 1e9
        return secs <= 0 ? 0 : Double(bytes) * 8 / secs / 1000
    }
    public var meanLatencyMillis: Double {
        latenciesNanos.isEmpty ? 0 :
            Double(latenciesNanos.reduce(0, +)) / Double(latenciesNanos.count) / 1e6
    }
}
