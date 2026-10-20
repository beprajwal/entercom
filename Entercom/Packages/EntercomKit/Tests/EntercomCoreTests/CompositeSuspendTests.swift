import Foundation
import Testing
@testable import EntercomCore

/// A `FakeRadio` that also counts `pause()` / `resume()` (MPC in AUTO).
final class PausableRadio: SuspendableTransport, @unchecked Sendable {
    let radio: FakeRadio
    private let lock = NSLock()
    private var _pauses = 0
    private var _resumes = 0

    init(_ radio: FakeRadio) { self.radio = radio }

    var events: AsyncStream<TransportEvent> { radio.events }
    var pauses: Int { lock.withLock { _pauses } }
    var resumes: Int { lock.withLock { _resumes } }

    func start() { radio.start() }
    func stop() { radio.stop() }
    func send(_ frame: Data, to link: LinkID) async throws { try await radio.send(frame, to: link) }
    func pause() { lock.withLock { _pauses += 1 } }
    func resume() { lock.withLock { _resumes += 1 } }
}

/// M4 locked spec §6: MPC is suspended when the app goes to the background,
/// so traffic is on BLE at once.
@Suite struct CompositeSuspendTests {
    typealias T = CompositeTransportTests

    struct Rig {
        let mpcRadio = FakeRadio(caps: LinkCapabilities(maxFrameBytes: 1 << 20, approxKbps: 2_000, reliable: true))
        let mpc: PausableRadio
        let ble = FakeRadio()
        let composite: CompositeTransport
        let events: EventRecorder<TransportEvent>

        init() {
            mpc = PausableRadio(mpcRadio)
            composite = CompositeTransport([(mpc, priority: 2), (ble, priority: 1)])
            events = EventRecorder(composite.events)
            composite.start()
        }

        /// Waits until every event `radio` emitted so far has been handled.
        func flush(_ radio: FakeRadio, on link: LinkID) async -> Bool {
            let marker = Data(UUID().uuidString.utf8)
            radio.deliver(marker, on: link)
            return await events.wait { T.frames($0).contains { $0.1 == marker } }
        }

        /// Waits until the composite has handled MPC's events up to the
        /// point where it reports exactly `links` (a suspended radio's
        /// events produce nothing on the logical stream to wait for).
        func mpcReports(_ links: Set<LinkID>) async -> Bool {
            for _ in 0..<200 {
                if composite.reportedLinks(member: 0) == links { return true }
                try? await Task.sleep(for: .milliseconds(10))
            }
            return false
        }
    }

    static let nine = NodeID(9), seven = NodeID(7)
    static let mpc9 = LinkID("mpc-9"), ble9 = LinkID("ble-9"), mpc7 = LinkID("mpc-7"), ble5 = LinkID("ble-5")

    /// Node 9 on both radios, node 7 on MPC only, node 5 on BLE only.
    static func upAll(_ r: Rig) async -> Bool {
        r.ble.up(ble9, peer: nine)
        r.ble.up(ble5, peer: NodeID(5))
        guard await r.flush(r.ble, on: ble5) else { return false }
        r.mpcRadio.up(mpc9, peer: nine)
        r.mpcRadio.up(mpc7, peer: seven)
        return await r.flush(r.mpcRadio, on: mpc7)
    }

    @Test func suspendingMPCFallsToBLEWithoutAFlap() async throws {
        let r = Rig()
        #expect(await Self.upAll(r))
        try await r.composite.send(Data([1]), to: CompositeTransport.link(to: Self.nine))
        #expect(r.mpcRadio.sent.map(\.link) == [Self.mpc9])

        r.composite.suspend(member: 0)
        #expect(r.composite.isSuspended(member: 0))
        #expect(r.mpc.pauses == 1)
        // Node 9 stays up (BLE still reaches it) and its sends go over BLE now.
        try await r.composite.send(Data([2]), to: CompositeTransport.link(to: Self.nine))
        #expect(r.ble.sent.map(\.link) == [Self.ble9])
        #expect(r.composite.linkCount(to: Self.nine) == 1)
        // Node 7 had MPC alone: down at once, without waiting for MPC.
        #expect(await r.events.wait { T.downs($0) == [CompositeTransport.link(to: Self.seven)] })
        #expect(await r.flush(r.ble, on: Self.ble9))
        #expect(T.downs(await r.events.events) == [CompositeTransport.link(to: Self.seven)])
    }

    @Test func aSuspendedRadiosFramesAndLinksDoNotCount() async {
        let r = Rig()
        #expect(await Self.upAll(r))
        r.composite.suspend(member: 0)
        // MPC hasn't noticed yet: it still delivers, and raises a new link.
        r.mpcRadio.deliver(Data([0xEE]), on: Self.mpc9)
        r.mpcRadio.up(LinkID("mpc-3"), peer: NodeID(3))
        #expect(await r.mpcReports([Self.mpc9, Self.mpc7, LinkID("mpc-3")]))
        #expect(await r.flush(r.ble, on: Self.ble9))
        let events = await r.events.events
        #expect(!T.frames(events).contains { $0.1 == Data([0xEE]) })
        #expect(!T.ups(events).contains { $0.peer == NodeID(3) })
        #expect(r.composite.linkCount(to: NodeID(3)) == 0)
    }

    @Test func resumeReRaisesLinksThatLivedThroughIt() async {
        let r = Rig()
        #expect(await Self.upAll(r))
        r.composite.suspend(member: 0)
        #expect(await r.events.wait { T.downs($0).contains(CompositeTransport.link(to: Self.seven)) })
        // While suspended, MPC reports node 3 up and node 9's link down.
        r.mpcRadio.up(LinkID("mpc-3"), peer: NodeID(3))
        r.mpcRadio.down(Self.mpc9)
        #expect(await r.mpcReports([Self.mpc7, LinkID("mpc-3")]))

        r.composite.resume(member: 0)
        #expect(!r.composite.isSuspended(member: 0))
        #expect(r.mpc.resumes == 1)
        // Node 7 and node 3 come (back) up; node 9 never flapped, and its
        // MPC link (gone meanwhile) isn't re-raised.
        #expect(await r.events.wait { events in
            T.ups(events).filter { $0.peer == Self.seven }.count == 2 && T.ups(events).contains { $0.peer == NodeID(3) }
        })
        let ups = T.ups(await r.events.events)
        #expect(ups.filter { $0.peer == Self.seven }.count == 2)
        #expect(ups.filter { $0.peer == NodeID(3) }.count == 1)
        #expect(ups.filter { $0.peer == Self.nine }.count == 1)
        #expect(r.composite.linkCount(to: Self.nine) == 1)
        #expect(r.composite.linkCount(to: Self.seven) == 1)
        // Frames from MPC count again.
        r.mpcRadio.deliver(Data([0xAB]), on: Self.mpc7)
        #expect(await r.events.wait { T.frames($0).contains { $0.1 == Data([0xAB]) } })
    }

    @Test func suspendAndResumeAreIdempotent() async {
        let r = Rig()
        r.composite.resume(member: 0) // never suspended
        #expect(r.mpc.resumes == 0)
        r.composite.suspend(member: 0)
        r.composite.suspend(member: 0)
        #expect(r.mpc.pauses == 1)
        r.composite.resume(member: 0)
        r.composite.resume(member: 0)
        #expect(r.mpc.resumes == 1)
        // Out of range, or after stop: nothing happens.
        r.composite.suspend(member: 5)
        r.composite.stop()
        r.composite.suspend(member: 0)
        #expect(r.mpc.pauses == 1)
    }

    /// A plain `Transport` member can be suspended too (its links just stop
    /// counting): BLE alone suspended leaves node 5 down.
    @Test func aPlainMemberCanBeSuspended() async {
        let r = Rig()
        #expect(await Self.upAll(r))
        r.composite.suspend(member: 1)
        #expect(await r.events.wait { T.downs($0) == [CompositeTransport.link(to: NodeID(5))] })
        #expect(r.composite.linkCount(to: Self.nine) == 1)
    }
}
