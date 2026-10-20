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
        #expect(await r.flush(r.ble, on: Self.ble9))
        try? await Task.sleep(for: .milliseconds(30))
        #expect(await r.flush(r.ble, on: Self.ble9))
        let events = await r.events.events
        #expect(!T.frames(events).contains { $0.1 == Data([0xEE]) })
        #expect(!T.ups(events).contains { $0.peer == NodeID(3) })
        #expect(r.composite.linkCount(to: NodeID(3)) == 0)
    }

    /// A pausable radio (MPC) raises its links again itself after resume:
    /// the composite re-raises nothing, so a `linkDown` still queued from
    /// the pause can't follow a re-raised link.
    @Test func aResumedPausableRadioRaisesItsOwnLinks() async {
        let r = Rig()
        #expect(await Self.upAll(r))
        r.composite.suspend(member: 0)
        #expect(r.composite.reportedLinks(member: 0).isEmpty)
        #expect(await r.events.wait { T.downs($0).contains(CompositeTransport.link(to: Self.seven)) })
        // Stale events from before the pause landed: an up and a down.
        r.mpcRadio.up(LinkID("mpc-3"), peer: NodeID(3))
        r.mpcRadio.down(Self.mpc7)
        r.mpcRadio.deliver(Data([0xEF]), on: Self.mpc9)
        #expect(await r.flush(r.ble, on: Self.ble9))
        try? await Task.sleep(for: .milliseconds(30))
        #expect(r.composite.reportedLinks(member: 0).isEmpty)

        r.composite.resume(member: 0)
        #expect(r.mpc.resumes == 1)
        #expect(await r.flush(r.ble, on: Self.ble9))
        var ups = T.ups(await r.events.events)
        #expect(ups.filter { $0.peer == Self.seven }.count == 1) // not re-raised
        #expect(!ups.contains { $0.peer == NodeID(3) })
        // MPC re-invites after resume and raises node 7 again itself.
        r.mpcRadio.up(Self.mpc7, peer: Self.seven)
        #expect(await r.flush(r.mpcRadio, on: Self.mpc7))
        ups = T.ups(await r.events.events)
        #expect(ups.filter { $0.peer == Self.seven }.count == 2)
        #expect(ups.filter { $0.peer == Self.nine }.count == 1) // never flapped
    }

    /// A plain member (no pause of its own) keeps its links through a
    /// suspension; resume re-raises the ones still up.
    @Test func resumeReRaisesAPlainMembersLinks() async {
        let r = Rig()
        #expect(await Self.upAll(r))
        r.composite.suspend(member: 1)
        #expect(await r.events.wait { T.downs($0).contains(CompositeTransport.link(to: NodeID(5))) })
        r.ble.up(LinkID("ble-4"), peer: NodeID(4))
        r.ble.down(Self.ble9)
        for _ in 0..<200 where r.composite.reportedLinks(member: 1) != [Self.ble5, LinkID("ble-4")] {
            try? await Task.sleep(for: .milliseconds(10))
        }
        #expect(r.composite.reportedLinks(member: 1) == [Self.ble5, LinkID("ble-4")])
        r.composite.resume(member: 1)
        #expect(await r.events.wait { events in
            T.ups(events).filter { $0.peer == NodeID(5) }.count == 2 && T.ups(events).contains { $0.peer == NodeID(4) }
        })
        #expect(r.composite.linkCount(to: Self.nine) == 1) // MPC only now
        r.ble.deliver(Data([0xAB]), on: Self.ble5)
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
