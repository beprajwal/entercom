import Foundation
import Dispatch
import MeasureCore
import WiFiAware
import Network
import Observation

// AwareProbe — Wi-Fi Aware session layer (Task 3).
//
// Supersedes ApiSmoke.swift (Task 1 Step 4), whose job — compile-checking the
// WiFiAware API surface against the iPhoneOS26.5.sdk swiftinterface — is done.
// Corrections it found there, still true here:
//  - WAPublishableService.allServices / WASubscribableService.allServices are
//    dictionaries keyed by service name, populated from the app's Info.plist
//    WiFiAwareServices declaration. A nil lookup means the service name is
//    missing/misdeclared there — not a transient runtime failure to retry.
//  - WAPublisherListener / WASubscriberBrowser have NO public initializer.
//    They're built via a static `wifiAware(_:active:)` factory declared in a
//    constrained protocol extension:
//      extension Network.ListenerProvider where Self == WAPublisherListener {
//        static func wifiAware(_ action: WAPublisherListener.Action, active: Duration? = nil) -> Self
//      }
//    (mirrored for WASubscriberBrowser / Network.BrowserProvider). So the
//    call is `WAPublisherListener.wifiAware(action)`, not `WAPublisherListener(action)`.
//  - WAPublisherListener.Action.connecting takes an optional `datapath:`
//    parameter after `from:` (default nil) — unused here.
//  - WAEndpoint : Network.Connectable, and is WASubscriberBrowser's
//    associated `Endpoint` type — it's what a NetworkBrowser<WASubscriberBrowser>
//    hands back, and what a NetworkConnection dials.
//
// Network.framework async API shapes actually used below (verified against
// System/Library/Frameworks/Network.framework/Modules/Network.swiftmodule/
// arm64e-apple-ios.swiftinterface in the same SDK — grep for NetworkListener,
// NetworkConnection, NetworkBrowser, ProtocolStackBuilder, UDP, receive, send
// to re-derive these):
//  - UDP : DatagramProtocol : MessageProtocol : OneToOneProtocol.
//  - NetworkListener(for:using:) throws; `using:` is a
//    @ProtocolStackBuilder<UDP> closure — just `{ UDP() }` here (no TLS/IP
//    customization needed). The OneToOneProtocol overload of
//    `listener.run(_:)` is `async throws -> Void` and invokes its handler
//    once per accepted NetworkConnection<UDP>; the call does not return
//    until the listener itself stops (cancellation/error), so it's the
//    thing that keeps the publisher "running".
//  - NetworkBrowser(for:) is a plain (non-throwing) init over a
//    BrowserProvider. `browser.run<Return>(_:)` hands the handler batches of
//    discovered `[Provider.Endpoint]` and keeps re-invoking it until the
//    handler returns `.finish(value)` (vs. `.continue` to keep browsing);
//    `run(...) async throws -> Return` then yields that value — used here
//    to grab the first WAEndpoint and stop browsing.
//  - NetworkConnection<UDP>(to: any Connectable, using: { UDP() }) is a
//    plain (non-throwing) init for a OneToOneProtocol; no explicit start()
//    call is needed (that method only exists for MultiplexProtocol, e.g.
//    QUIC).
//  - NetworkChannel send/receive for ApplicationProtocol : DatagramProtocol:
//      func send<Content: DataProtocol>(_ content: Content, metadata:...) async throws
//      func receive() async throws -> ApplicationProtocol.Message<Data>
//    where `Message<T> = (content: T, metadata: Self.Metadata)`. Each
//    `receive()` call yields exactly one UDP datagram — this is why the
//    receive loop below calls it once per iteration rather than reading a
//    byte stream: Chunk.decode expects a whole chunk per call.
//
// UDP is a datagram protocol, so payload sizes must stay under the path's
// real MTU or the OS will fragment/drop. The UI's chunk-size picker already
// caps at 8 KB, comfortably under Wi-Fi Aware's NAN datapath MTU — that
// ceiling exists precisely because datagram framing is the point of using
// UDP here (vs. TCP/QUIC stream framing, which would hide chunk boundaries).
//
// Latency caveat: sentAtNanos/receivedAtNanos come from independent devices'
// uptimeNanoseconds clocks, which are not synchronized against each other.
// RunStats.record() clamps negative deltas to 0 rather than trapping, but
// the resulting meanLatencyMillis is not meaningful for a real cross-device
// run — only throughput (kbps/liveKbps) and loss (lossPercent) can be
// trusted there. Latency numbers only become meaningful same-device
// (loopback) or once a future RTT/2 echo protocol or clock-sync step exists.

@MainActor
@Observable
final class AwareSession {
    enum Role: String { case publisher, subscriber }

    enum State: Equatable {
        case idle
        case discovering
        case connected(String)
        case failed(String)
    }

    enum SessionError: Error {
        case notConnected
    }

    private static let serviceName = "_awareprobe._udp"

    var state: State = .idle
    var liveKbps: Double = 0
    var lastRun: RunStats?
    var csvLines: [String] = [CSVLog.header]

    private var role: Role = .publisher
    private var connection: NetworkConnection<UDP>?

    func startPublisher() async {
        role = .publisher
        guard let service = WAPublishableService.allServices[Self.serviceName] else {
            state = .failed("service not declared in Info.plist")
            return
        }
        state = .discovering
        do {
            let listener = try NetworkListener(
                for: WAPublisherListener.wifiAware(.connecting(to: service, from: .allPairedDevices)),
                using: { UDP() }
            )
            try await listener.run { connection in
                self.connection = connection
                self.state = .connected("subscriber")
                await self.receiveLoop(connection)
            }
        } catch {
            state = .failed(String(describing: error))
        }
    }

    func startSubscriber() async {
        role = .subscriber
        guard let service = WASubscribableService.allServices[Self.serviceName] else {
            state = .failed("service not declared in Info.plist")
            return
        }
        state = .discovering
        do {
            let browser = NetworkBrowser(
                for: WASubscriberBrowser.wifiAware(.connecting(to: .allPairedDevices, from: service))
            )
            let endpoint = try await browser.run { endpoints -> NetworkBrowser<WASubscriberBrowser>.RunResult<WAEndpoint> in
                guard let first = endpoints.first else { return .continue }
                return .finish(first)
            }
            let connection = NetworkConnection(to: endpoint, using: { UDP() })
            self.connection = connection
            state = .connected("publisher")
            await receiveLoop(connection)
        } catch {
            state = .failed(String(describing: error))
        }
    }

    func runSendTest(count: Int, size: Int, gapMillis: UInt64) async throws {
        guard let connection else { throw SessionError.notConnected }
        for seq in 0..<UInt32(count) {
            let chunk = Chunk(seq: seq, sentAtNanos: DispatchTime.now().uptimeNanoseconds, payloadSize: size)
            try await connection.send(chunk.encoded())
            if gapMillis > 0 {
                try await Task.sleep(nanoseconds: gapMillis * 1_000_000)
            }
        }
    }

    private func receiveLoop(_ conn: NetworkConnection<UDP>) async {
        var stats = RunStats(startedAtNanos: DispatchTime.now().uptimeNanoseconds)
        var expected = 0
        loop: while true {
            do {
                let message = try await conn.receive()
                guard let chunk = Chunk.decode(message.content) else { continue loop }
                let now = DispatchTime.now().uptimeNanoseconds
                expected = max(expected, Int(chunk.seq) + 1)
                stats.record(
                    seq: chunk.seq,
                    bytes: message.content.count,
                    sentAtNanos: chunk.sentAtNanos,
                    receivedAtNanos: now
                )
                liveKbps = stats.liveKbps(atNanos: now)
            } catch {
                break loop
            }
        }
        stats.close(expectedCount: expected, endedAtNanos: DispatchTime.now().uptimeNanoseconds)
        lastRun = stats
        csvLines.append(CSVLog.line(run: "run-\(csvLines.count)", role: role.rawValue, stats: stats))
    }
}
