import BLEKit
import Dispatch
import Foundation
import MeasureCore
import Observation

// BLESession — SPIKE-01 BLE GATT throughput/latency probe, UI-facing session.
//
// Receive-side state machine (terminator handling, grace-drain, zero-data
// suppression) mirrors blepeer's `ReceiveTracker` verbatim (see
// BLEKit/Sources/blepeer/main.swift), adapted from a GCD-serial-queue
// design to @MainActor isolation: `LinkEvent`s arrive on CoreBluetooth's
// private delegate queue via `PeripheralLink`/`CentralLink`'s `events`
// closure and are re-dispatched onto MainActor with `Task { @MainActor in
// ... }`, capturing `self` weakly — the standard, compiler-sanctioned way
// to bridge a non-Sendable delegate callback into actor-isolated state
// (LinkEvent itself is Sendable, so only the closure's capture of `self`
// is in play, and a weak capture of a non-Sendable class is permitted in a
// `@Sendable` closure). The 200ms grace-drain timer reuses the same
// `DispatchQueue.main.asyncAfter` + `Task { @MainActor in ... }` hop.
//
// Terminator protocol (reused verbatim from SPIKE-02/blepeer): seq ==
// UInt32.max is reserved — never a data sequence number. A chunk with that
// seq is a run terminator whose `sentAtNanos` field is repurposed to carry
// the sender's true chunk count; `payloadSize` is 0. Senders write it 3x
// ~50ms apart for redundancy. Receivers grace-drain for 200ms after the
// first terminator (BLE, like UDP, can reorder/duplicate), recording any
// data chunks that land during the drain and ignoring duplicate
// terminators, then close the run with expectedCount = the terminator's
// count and endedAtNanos = the last DATA chunk's arrival (not the
// terminator's, so drain time doesn't dilute throughput).
//
// Clock caveat (same as SPIKE-02/blepeer): the central and peripheral
// roles here almost always run on two different physical devices with
// independent, unsynchronized monotonic clocks (DispatchTime.now()'s
// uptimeNanoseconds is per-device). RunStats.record() clamps negative
// deltas to 0 rather than trapping, but the resulting meanLatencyMillis is
// meaningless across devices — only throughput (kbps/liveKbps) and loss
// (lossPercent) are trustworthy for a real two-device run.
@MainActor
@Observable
final class BLESession {
    enum State: Equatable {
        case idle
        case advertising
        case scanning
        case connected(peer: String)
        case failed(String)
    }

    enum SessionError: Error {
        case notConnected
        case alreadyRunning
    }

    private enum Role: String {
        case peripheral = "peripheral-ios"
        case central = "central-ios"
    }

    var state: State = .idle
    var mtu: Int = 0
    var liveKbps: Double = 0
    var lastRun: RunStats?
    var csvLines: [String] = [CSVLog.header]
    /// Delta between the radio's `.ready` event and the first `.connected`
    /// event — the spec's discovery-time metric.
    var discoverySeconds: Double?

    private var role: Role?
    private var peripheralLink: PeripheralLink?
    private var centralLink: CentralLink?
    private var sendWorker: SendWorker?
    private var isSending = false

    // Receive-tracker state — mirrors blepeer's `ReceiveTracker` fields.
    private var stats: RunStats?
    private var maxSeqExpected = 0
    private var lastDatagramNanos: UInt64 = 0
    private var lastLiveKbpsPublishNanos: UInt64 = 0
    private var terminatorCount: Int?
    private var runIndex = 0
    // Bumped every time a run starts or closes, so a grace-drain close
    // scheduled for a run that has since been superseded becomes a safe
    // no-op instead of corrupting whatever run is active by the time it
    // fires.
    private var generation = 0
    private var readyAtNanos: UInt64 = 0

    private static func nowNanos() -> UInt64 { DispatchTime.now().uptimeNanoseconds }

    // MARK: - Role start

    /// Starts the peripheral (receiver/advertiser) role. No-op if a role is
    /// already active — call `startPeripheral()`/`startCentral()` once per
    /// session.
    func startPeripheral() {
        guard peripheralLink == nil, centralLink == nil else { return }
        role = .peripheral
        peripheralLink = PeripheralLink { [weak self] event in
            Task { @MainActor in
                self?.handle(event)
            }
        }
    }

    /// Starts the central (sender/scanner) role. No-op if a role is
    /// already active.
    func startCentral() {
        guard peripheralLink == nil, centralLink == nil else { return }
        role = .central
        centralLink = CentralLink { [weak self] event in
            Task { @MainActor in
                self?.handle(event)
            }
        }
    }

    // MARK: - Send test (central only)

    /// Writes the run config then paces `count` chunks of `size` bytes,
    /// `gapMillis` apart, off the main actor (see `SendWorker`). Throws if
    /// not connected as central, or if a send is already in flight.
    func runSendTest(count: Int, size: Int, gapMillis: Int) async throws {
        guard role == .central, case .connected = state, let link = centralLink else {
            throw SessionError.notConnected
        }
        guard !isSending else { throw SessionError.alreadyRunning }
        isSending = true
        defer { isSending = false }

        let worker = SendWorker(link: link)
        sendWorker = worker
        await withCheckedContinuation { continuation in
            worker.run(count: count, size: size, gapMillis: gapMillis) {
                continuation.resume()
            }
        }
        sendWorker = nil
    }

    // MARK: - Event handling

    private func handle(_ event: LinkEvent) {
        switch event {
        case .ready:
            readyAtNanos = Self.nowNanos()
            state = role == .peripheral ? .advertising : .scanning
        case .connected(let peer, let negotiatedMTU):
            mtu = negotiatedMTU
            discoverySeconds = readyAtNanos > 0 ? Double(Self.nowNanos() - readyAtNanos) / 1e9 : nil
            state = .connected(peer: peer)
        case .runConfig:
            // Peripheral only (CTRL write received): start the run
            // explicitly rather than lazily on first chunk.
            startRun()
        case .chunk(let data, let receivedAtNanos):
            handleChunk(data, receivedAtNanos: receivedAtNanos)
        case .disconnected(let reason):
            handleDisconnect()
            // Both link roles keep advertising/resume scanning
            // automatically on disconnect, so this is a transient status —
            // a fresh `.connected` follows once the peer reconnects.
            state = .failed(reason)
        }
    }

    // MARK: - Receive tracker (mirrors blepeer's ReceiveTracker)

    /// Starts (or restarts) a run. A previous run still in progress — or
    /// sitting in its grace drain — is closed and logged first, so
    /// back-to-back runs never silently discard their predecessor; bumping
    /// `generation` then makes its pending scheduled close a no-op.
    private func startRun() {
        if stats != nil {
            closeRun(expectedGeneration: generation)
        }
        generation += 1
        runIndex += 1
        let now = Self.nowNanos()
        stats = RunStats(startedAtNanos: now)
        maxSeqExpected = 0
        lastDatagramNanos = now
        lastLiveKbpsPublishNanos = 0
        terminatorCount = nil
    }

    private func handleChunk(_ data: Data, receivedAtNanos: UInt64) {
        guard let chunk = Chunk.decode(data) else { return }

        if chunk.seq == UInt32.max {
            // Terminator: sentAtNanos carries the sender's true chunk
            // count. A terminator with no run in progress (or a duplicate
            // once one is already scheduled) is ignored.
            guard stats != nil, terminatorCount == nil else { return }
            terminatorCount = Int(chunk.sentAtNanos)
            let expectedGeneration = generation
            DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(200)) { [weak self] in
                Task { @MainActor in
                    self?.closeRun(expectedGeneration: expectedGeneration)
                }
            }
            return
        }

        // Lazy-start: the peripheral role gets an explicit trigger to start
        // a run (a `.runConfig` event) before any data chunk arrives. The
        // central role's RX receive direction has no such signal —
        // `CentralLink` never emits `.runConfig` — so it starts a run on
        // the first data chunk instead.
        if stats == nil {
            startRun()
        }

        lastDatagramNanos = receivedAtNanos
        maxSeqExpected = max(maxSeqExpected, Int(chunk.seq) + 1)
        stats?.record(seq: chunk.seq, bytes: data.count, sentAtNanos: chunk.sentAtNanos, receivedAtNanos: receivedAtNanos)

        // Live throughput readout, throttled to 250ms (blepeer throttles
        // to 1s for stderr logging; the UI can afford a snappier refresh).
        if receivedAtNanos &- lastLiveKbpsPublishNanos >= 250_000_000 {
            liveKbps = stats?.liveKbps(atNanos: receivedAtNanos) ?? 0
            lastLiveKbpsPublishNanos = receivedAtNanos
        }
    }

    /// Connection dropped before a terminator arrived: fall back to the
    /// max(seq)+1 heuristic (blind to tail loss) rather than silently
    /// discarding a run in progress.
    private func handleDisconnect() {
        guard stats != nil, terminatorCount == nil else { return }
        closeRun(expectedGeneration: generation, endedAtNanosOverride: Self.nowNanos())
    }

    private func closeRun(expectedGeneration: Int, endedAtNanosOverride: UInt64? = nil) {
        guard expectedGeneration == generation, var s = stats else { return }
        let expected = terminatorCount ?? maxSeqExpected
        let endedAt = endedAtNanosOverride ?? lastDatagramNanos
        s.close(expectedCount: expected, endedAtNanos: endedAt)
        stats = nil
        terminatorCount = nil
        generation += 1 // any still-pending scheduled close for this run is now stale
        liveKbps = 0

        guard s.received > 0 else { return } // suppress zero-data runs
        lastRun = s
        let label = "run\(runIndex)-mtu\(mtu)"
        csvLines.append(CSVLog.line(run: label, role: role?.rawValue ?? "unknown", stats: s))
    }
}

// MARK: - SendWorker

/// Runs the paced send loop (central role) off the main actor. Mirrors
/// blepeer's `CentralRunner.beginSend`: writeChunk backpressure via a timed
/// semaphore keyed off `CentralLink.onReadyToSend`, confined to `queue`
/// after `run(...)` is first called — that queue confinement is the entire
/// safety argument for `@unchecked Sendable`, exactly as in blepeer.
/// (`CentralLink` itself is not `Sendable` by design — it's a delegate
/// object never meant to cross an actor boundary directly — so the send
/// loop that touches it lives in this queue-confined helper rather than in
/// a `Task.detached` closure on `BLESession`.)
private final class SendWorker: @unchecked Sendable {
    private let link: CentralLink
    private let queue = DispatchQueue(label: "blesession.send")
    private let readySemaphore = DispatchSemaphore(value: 0)

    init(link: CentralLink) {
        self.link = link
        let semaphore = readySemaphore
        link.onReadyToSend = { semaphore.signal() }
    }

    func run(count: Int, size: Int, gapMillis: Int, completion: @escaping @Sendable () -> Void) {
        queue.async { [self] in
            link.writeConfig(RunConfig(chunkSize: size, count: count, gapMillis: gapMillis))
            // CTRL is a with-response write, but CentralLink exposes no
            // completion hook for it — give it time to land so the
            // peripheral's .runConfig handler (which starts its RunStats)
            // wins the race against the first data chunk.
            Thread.sleep(forTimeInterval: 0.15)

            func writeBlocking(_ data: Data) {
                while !link.writeChunk(data) {
                    // Timed wait, not indefinite: if the link drops mid-send
                    // (onReadyToSend never fires again until reconnect),
                    // this retries writeChunk periodically instead of
                    // hanging the send thread forever.
                    _ = readySemaphore.wait(timeout: .now() + 0.5)
                }
            }

            for i in 0..<count {
                let chunk = Chunk(seq: UInt32(i), sentAtNanos: DispatchTime.now().uptimeNanoseconds, payloadSize: size)
                writeBlocking(chunk.encoded())
                if gapMillis > 0 {
                    Thread.sleep(forTimeInterval: Double(gapMillis) / 1000.0)
                }
            }

            // Terminator x3, 50ms apart (plain radio-write redundancy —
            // same rationale as blepeer/AwareSession's terminator).
            let terminator = Chunk(seq: .max, sentAtNanos: UInt64(count), payloadSize: 0)
            for _ in 0..<3 {
                writeBlocking(terminator.encoded())
                Thread.sleep(forTimeInterval: 0.05)
            }

            completion()
        }
    }
}
