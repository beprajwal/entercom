import BLEKit
import Dispatch
import Foundation
import MeasureCore

// blepeer — SPIKE-01 macOS CLI harness for the BLE GATT chunk protocol.
// `blepeer peripheral [--csv PATH]` advertises and receives runs (TX writes).
// `blepeer central --size N --count N --gap MS [--csv PATH]` scans, connects,
// writes a RunConfig, then sends `count` chunks of `size` bytes paced by
// `gap` ms — and also records anything the peripheral notifies back on RX.
//
// Clock caveat (same as SPIKE-02's AwareSession): the central and peripheral
// roles here almost always run on two different physical devices with
// independent, unsynchronized monotonic clocks (DispatchTime.now()'s
// uptimeNanoseconds is per-device). RunStats.record() clamps negative
// deltas to 0 rather than trapping, but the resulting meanLatencyMillis is
// meaningless across devices — only throughput (kbps/liveKbps) and loss
// (lossPercent) are trustworthy for a real two-device run. Latency numbers
// only mean something when both roles run in the same process/machine.
//
// Terminator protocol (reused verbatim from SPIKE-02's AwareSession): seq
// == UInt32.max is reserved — never a data sequence number. A chunk with
// that seq is a run terminator whose sentAtNanos field is repurposed to
// carry the sender's true chunk count; payloadSize is 0. Senders write it
// 3x ~50ms apart for redundancy. Receivers grace-drain for 200ms after the
// first terminator (BLE, like UDP, can reorder/duplicate), recording any
// data chunks that land during the drain and ignoring duplicate
// terminators, then close the run with expectedCount = the terminator's
// count and endedAtNanos = the last DATA chunk's arrival (not the
// terminator's, so drain time doesn't dilute throughput).
//
// Adaptation from AwareSession: there LinkEvents arrive via an async
// receive loop (`await conn.receive()`); here they arrive via a callback
// closure off a CoreBluetooth delegate queue. So the grace drain below is a
// `DispatchQueue.asyncAfter` callback guarded by a generation counter,
// rather than a `Task.sleep` raced against further `receive()` calls.

// MARK: - Shared state queue
//
// All mutable orchestration state (run trackers, timestamps, MTU) hops
// through this single serial queue — LinkEvent callbacks are re-dispatched
// onto it immediately, and scheduled grace-drain closes run on it too. That
// serial execution is the only synchronization primitive used here; nothing
// in this file takes a lock. Types whose state is only ever touched from
// this queue are marked `@unchecked Sendable` with a comment explaining
// that discipline, rather than being provably safe under arbitrary
// concurrent access.
let stateQueue = DispatchQueue(label: "blepeer.state")

func eprint(_ s: String) {
    FileHandle.standardError.write((s + "\n").data(using: .utf8)!)
}

func timestamp() -> String {
    let f = DateFormatter()
    f.dateFormat = "HH:mm:ss.SSS"
    return f.string(from: Date())
}

func nowNanos() -> UInt64 { DispatchTime.now().uptimeNanoseconds }

func usage() -> Never {
    eprint("""
    Usage:
      blepeer peripheral [--csv PATH]
      blepeer central --size N --count N --gap MS [--csv PATH]
    """)
    exit(1)
}

// MARK: - CSV sink

/// Appends `line` to `path`, writing the CSVLog header first if the file is
/// new. No-op if `path` is nil (stdout-only mode).
func appendCSVLine(_ line: String, to path: String?) {
    guard let path else { return }
    if !FileManager.default.fileExists(atPath: path) {
        FileManager.default.createFile(atPath: path, contents: (CSVLog.header + "\n").data(using: .utf8))
    }
    guard let handle = FileHandle(forWritingAtPath: path) else {
        eprint("warning: could not open \(path) for append")
        return
    }
    handle.seekToEndOfFile()
    handle.write((line + "\n").data(using: .utf8)!)
    try? handle.close()
}

// MARK: - Receive-side run tracker
//
// Mirrors AwareSession.receiveLoop's terminator/grace-drain state machine
// (SPIKE-02), adapted from an async loop to a closure-driven state machine
// since LinkEvent.chunk arrives via callback, not `await`. Every method
// here must only be called from `stateQueue` — that serialization is the
// entire safety argument for `@unchecked Sendable`.
final class ReceiveTracker: @unchecked Sendable {
    private let role: String
    private let csvPath: String?

    private var stats: RunStats?
    private var maxSeqExpected = 0
    private var lastDatagramNanos: UInt64 = 0
    private var lastPublishNanos: UInt64 = 0
    private var terminatorCount: Int?
    private var mtu = 0
    private var runIndex = 0
    // Bumped every time a run starts or closes, so a grace-drain close
    // scheduled for a run that has since been superseded (new .runConfig
    // arrived, or the run already closed) becomes a safe no-op instead of
    // corrupting whatever run is active by the time it fires.
    private var generation = 0

    init(role: String, csvPath: String?) {
        self.role = role
        self.csvPath = csvPath
    }

    func setMTU(_ mtu: Int) {
        self.mtu = mtu
    }

    /// Starts (or restarts) a run. A previous run still in progress — or
    /// sitting in its grace drain — is closed and logged first, so
    /// back-to-back runs never silently discard their predecessor; bumping
    /// `generation` then makes its pending scheduled close a no-op.
    func startRun() {
        if stats != nil {
            closeRun(expectedGeneration: generation)
        }
        generation += 1
        runIndex += 1
        let now = nowNanos()
        stats = RunStats(startedAtNanos: now)
        maxSeqExpected = 0
        lastDatagramNanos = now
        lastPublishNanos = 0
        terminatorCount = nil
    }

    func handleChunk(_ data: Data, receivedAtNanos: UInt64) {
        guard let chunk = Chunk.decode(data) else { return }

        if chunk.seq == UInt32.max {
            // Terminator: sentAtNanos carries the sender's true chunk
            // count. A terminator with no run in progress (or a duplicate
            // once one is already scheduled) is ignored.
            guard stats != nil, terminatorCount == nil else { return }
            terminatorCount = Int(chunk.sentAtNanos)
            let expectedGeneration = generation
            stateQueue.asyncAfter(deadline: .now() + .milliseconds(200)) { [weak self] in
                self?.closeRun(expectedGeneration: expectedGeneration)
            }
            return
        }

        // Lazy-start: the peripheral role gets an explicit trigger to start
        // a run (a .runConfig event, from the CTRL write) before any data
        // chunk arrives. The central role's RX receive direction has no
        // such signal — CentralLink never emits .runConfig — so it starts a
        // run on the first data chunk instead.
        if stats == nil {
            startRun()
        }

        lastDatagramNanos = receivedAtNanos
        maxSeqExpected = max(maxSeqExpected, Int(chunk.seq) + 1)
        stats?.record(seq: chunk.seq, bytes: data.count, sentAtNanos: chunk.sentAtNanos, receivedAtNanos: receivedAtNanos)

        // Live throughput readout, throttled to once/second.
        if receivedAtNanos &- lastPublishNanos >= 1_000_000_000 {
            let kbps = stats?.liveKbps(atNanos: receivedAtNanos) ?? 0
            eprint(String(format: "[%@] %@ live: %.1f kbps", timestamp(), role, kbps))
            lastPublishNanos = receivedAtNanos
        }
    }

    /// Connection dropped before a terminator arrived: fall back to the
    /// max(seq)+1 heuristic (blind to tail loss) rather than silently
    /// discarding a run in progress.
    func handleDisconnect() {
        guard stats != nil, terminatorCount == nil else { return }
        closeRun(expectedGeneration: generation, endedAtNanosOverride: nowNanos())
    }

    private func closeRun(expectedGeneration: Int, endedAtNanosOverride: UInt64? = nil) {
        guard expectedGeneration == generation, var s = stats else { return }
        let expected = terminatorCount ?? maxSeqExpected
        let endedAt = endedAtNanosOverride ?? lastDatagramNanos
        s.close(expectedCount: expected, endedAtNanos: endedAt)
        stats = nil
        terminatorCount = nil
        generation += 1 // any still-pending scheduled close for this run is now stale

        guard s.received > 0 else { return } // suppress zero-data runs
        let label = "run\(runIndex)-mtu\(mtu)"
        let line = CSVLog.line(run: label, role: role, stats: s)
        print(line)
        appendCSVLine(line, to: csvPath)
    }
}

// MARK: - Peripheral role

final class PeripheralRunner: @unchecked Sendable {
    private let tracker: ReceiveTracker
    private var link: PeripheralLink!
    private var readyAtNanos: UInt64 = 0

    init(csvPath: String?) {
        tracker = ReceiveTracker(role: "peripheral", csvPath: csvPath)
    }

    func start() {
        link = PeripheralLink { [weak self] event in
            guard let self else { return }
            stateQueue.async { self.handle(event) }
        }
    }

    private func handle(_ event: LinkEvent) {
        switch event {
        case .ready:
            readyAtNanos = nowNanos()
            eprint("[\(timestamp())] ready, advertising")
        case .connected(let peer, let mtu):
            tracker.setMTU(mtu)
            let deltaSecs = readyAtNanos > 0 ? Double(nowNanos() - readyAtNanos) / 1e9 : 0
            eprint("[\(timestamp())] connected peer=\(peer) mtu=\(mtu) (\(String(format: "%.2f", deltaSecs))s after ready)")
        case .runConfig(let config):
            eprint("[\(timestamp())] run config: chunkSize=\(config.chunkSize) count=\(config.count) gapMillis=\(config.gapMillis)")
            tracker.startRun()
        case .chunk(let data, let receivedAtNanos):
            tracker.handleChunk(data, receivedAtNanos: receivedAtNanos)
        case .disconnected(let reason):
            eprint("[\(timestamp())] disconnected: \(reason)")
            tracker.handleDisconnect()
        }
    }
}

// MARK: - Central role

final class CentralRunner: @unchecked Sendable {
    private let tracker: ReceiveTracker
    private let size: Int
    private let count: Int
    private let gapMs: Int
    private var link: CentralLink!
    private var readyAtNanos: UInt64 = 0
    private let sendQueue = DispatchQueue(label: "blepeer.send")
    private let readySemaphore = DispatchSemaphore(value: 0)

    init(size: Int, count: Int, gapMs: Int, csvPath: String?) {
        self.size = size
        self.count = count
        self.gapMs = gapMs
        tracker = ReceiveTracker(role: "central", csvPath: csvPath)
    }

    func start() {
        link = CentralLink { [weak self] event in
            guard let self else { return }
            stateQueue.async { self.handle(event) }
        }
        link.onReadyToSend = { [weak self] in self?.readySemaphore.signal() }
    }

    private func handle(_ event: LinkEvent) {
        switch event {
        case .ready:
            readyAtNanos = nowNanos()
            eprint("[\(timestamp())] ready, scanning")
        case .connected(let peer, let mtu):
            tracker.setMTU(mtu)
            let deltaSecs = readyAtNanos > 0 ? Double(nowNanos() - readyAtNanos) / 1e9 : 0
            eprint("[\(timestamp())] connected peer=\(peer) mtu=\(mtu) (\(String(format: "%.2f", deltaSecs))s after ready)")
            if size > mtu {
                eprint("warning: --size \(size) exceeds negotiated MTU \(mtu); writes may fail or fragment")
            }
            beginSend()
        case .runConfig:
            break // CTRL writes only flow central->peripheral; central never receives this event
        case .chunk(let data, let receivedAtNanos):
            tracker.handleChunk(data, receivedAtNanos: receivedAtNanos)
        case .disconnected(let reason):
            eprint("[\(timestamp())] disconnected: \(reason)")
            tracker.handleDisconnect()
        }
    }

    /// Runs the send side on a background queue so pacing sleeps and
    /// backpressure waits never block `stateQueue` (which must keep
    /// processing incoming RX chunk events concurrently with a send).
    /// `self` is captured directly (not individual properties) — safe
    /// because `CentralRunner` is `@unchecked Sendable` by the same
    /// serial-queue-confinement discipline as `ReceiveTracker`, even though
    /// this closure itself runs on `sendQueue`, not `stateQueue`: `link`,
    /// `size`/`count`/`gapMs`, and `readySemaphore` are only ever touched
    /// from `sendQueue` after `beginSend` is first called once per process.
    private func beginSend() {
        sendQueue.async { [self] in
            link.writeConfig(RunConfig(chunkSize: size, count: count, gapMillis: gapMs))
            // CTRL is a with-response write, but CentralLink exposes no
            // completion hook for it — give it time to land so the
            // peripheral's .runConfig handler (which starts its RunStats)
            // wins the race against the first data chunk.
            Thread.sleep(forTimeInterval: 0.15)

            func writeBlocking(_ data: Data) {
                while !link.writeChunk(data) {
                    // Timed wait, not indefinite: if the link drops mid-send
                    // (peripheralIsReady never fires again until reconnect),
                    // this retries writeChunk periodically instead of
                    // hanging the send thread forever.
                    _ = readySemaphore.wait(timeout: .now() + 0.5)
                }
            }

            let startNanos = nowNanos()
            var bytesSent = 0
            for i in 0..<count {
                let chunk = Chunk(seq: UInt32(i), sentAtNanos: nowNanos(), payloadSize: size)
                let encoded = chunk.encoded()
                writeBlocking(encoded)
                bytesSent += encoded.count
                if gapMs > 0 {
                    Thread.sleep(forTimeInterval: Double(gapMs) / 1000.0)
                }
            }

            // Terminator x3, 50ms apart (plain radio-write redundancy —
            // same rationale as AwareSession's UDP terminator).
            let terminator = Chunk(seq: .max, sentAtNanos: UInt64(count), payloadSize: 0)
            for _ in 0..<3 {
                writeBlocking(terminator.encoded())
                Thread.sleep(forTimeInterval: 0.05)
            }

            let elapsedSecs = Double(nowNanos() - startNanos) / 1e9
            print("sent \(count) chunks (\(bytesSent) bytes) in \(String(format: "%.2f", elapsedSecs)) s")
        }
    }
}

// MARK: - Entry point

// Kept alive for the process lifetime; nothing else roots the runner once
// `main` below returns control to RunLoop.main.run(). Assigned exactly once
// on the main thread before any event can fire, then never reassigned —
// `nonisolated(unsafe)` documents that as the safety argument in place of a
// lock.
nonisolated(unsafe) var activeRunner: AnyObject?

func flagValue(_ name: String, in args: [String]) -> String? {
    guard let idx = args.firstIndex(of: name), idx + 1 < args.count else { return nil }
    return args[idx + 1]
}

let arguments = CommandLine.arguments
guard arguments.count > 1 else { usage() }

let mode = arguments[1]
let csvPath = flagValue("--csv", in: arguments)

switch mode {
case "peripheral":
    let runner = PeripheralRunner(csvPath: csvPath)
    activeRunner = runner
    runner.start()
case "central":
    guard
        let sizeStr = flagValue("--size", in: arguments), let size = Int(sizeStr),
        let countStr = flagValue("--count", in: arguments), let count = Int(countStr),
        let gapStr = flagValue("--gap", in: arguments), let gapMs = Int(gapStr)
    else {
        usage()
    }
    let runner = CentralRunner(size: size, count: count, gapMs: gapMs, csvPath: csvPath)
    activeRunner = runner
    runner.start()
default:
    usage()
}

RunLoop.main.run()
