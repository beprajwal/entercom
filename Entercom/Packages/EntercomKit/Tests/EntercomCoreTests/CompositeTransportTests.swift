import Foundation
import Testing
@testable import EntercomCore

/// One radio under a `CompositeTransport`, driven by the test: links come
/// and go on command, sends are recorded, and sends to links in `failing`
/// throw. Mutable state is guarded by `lock`, hence `@unchecked Sendable`.
final class FakeRadio: Transport, @unchecked Sendable {
    let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation
    private let lock = NSLock()
    private var _sent: [(link: LinkID, frame: Data)] = []
    private var _failing: Set<LinkID> = []
    private var _started = 0
    private var _stopped = 0
    let caps: LinkCapabilities

    init(caps: LinkCapabilities = LinkCapabilities(maxFrameBytes: 1 << 20, approxKbps: 100, reliable: false)) {
        self.caps = caps
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
    }

    var sent: [(link: LinkID, frame: Data)] { lock.withLock { _sent } }
    /// Every start and stop, in order.
    var calls: [String] { lock.withLock { _calls } }
    private var _calls: [String] = []
    /// Runs inside `start()`, before it returns.
    var onStart: (@Sendable () -> Void)?
    var started: Int { lock.withLock { _started } }
    var stopped: Int { lock.withLock { _stopped } }

    func fail(_ link: LinkID) { lock.withLock { _ = _failing.insert(link) } }

    func up(_ link: LinkID, peer: NodeID?) { continuation.yield(.linkUp(LinkInfo(id: link, capabilities: caps, peer: peer))) }
    func down(_ link: LinkID) { continuation.yield(.linkDown(link)) }
    func deliver(_ data: Data, on link: LinkID) { continuation.yield(.frame(link, data)) }

    func start() {
        lock.withLock {
            _started += 1
            _calls.append("start")
        }
        onStart?()
    }

    func stop() {
        lock.withLock {
            _stopped += 1
            _calls.append("stop")
        }
        continuation.finish()
    }

    func send(_ frame: Data, to link: LinkID) async throws {
        try lock.withLock {
            if _failing.contains(link) { throw TransportError.linkLost }
            _sent.append((link, frame))
        }
    }
}

/// Spec §5.1: several radios between two nodes are one link to Messenger.
@Suite struct CompositeTransportTests {
    struct Rig {
        let mpc = FakeRadio(caps: LinkCapabilities(maxFrameBytes: 1 << 20, approxKbps: 2_000, reliable: true))
        let ble = FakeRadio()
        let composite: CompositeTransport
        let events: EventRecorder<TransportEvent>

        init() {
            composite = CompositeTransport([(mpc, priority: 2), (ble, priority: 1)])
            events = EventRecorder(composite.events)
            composite.start()
        }
    }

    static let nine = NodeID(9)
    static let logical = CompositeTransport.link(to: nine)
    static let mpcLink = LinkID("mpc-9"), bleLink = LinkID("ble-9")

    static func ups(_ events: [TransportEvent]) -> [LinkInfo] {
        events.compactMap { if case .linkUp(let info) = $0 { return info } else { return nil } }
    }

    static func downs(_ events: [TransportEvent]) -> [LinkID] {
        events.compactMap { if case .linkDown(let id) = $0 { return id } else { return nil } }
    }

    static func frames(_ events: [TransportEvent]) -> [(LinkID, Data)] {
        events.compactMap { if case .frame(let link, let data) = $0 { return (link, data) } else { return nil } }
    }

    /// Delivers a marker frame on `radio` and waits until it comes out, so
    /// every event the radio emitted before it has been handled too.
    static func flush(_ r: Rig, via radio: FakeRadio, on link: LinkID) async -> Bool {
        let marker = Data(UUID().uuidString.utf8)
        radio.deliver(marker, on: link)
        return await r.events.wait { frames($0).contains { $0.1 == marker } }
    }

    /// Raises node 9 on BLE, then on MPC, each fully handled before the
    /// next: each radio is pumped independently, so without the flushes the
    /// composite could see them in either order.
    static func upBoth(_ r: Rig) async -> Bool {
        r.ble.up(bleLink, peer: nine)
        guard await flush(r, via: r.ble, on: bleLink) else { return false }
        r.mpc.up(mpcLink, peer: nine)
        return await flush(r, via: r.mpc, on: mpcLink)
    }

    @Test func logicalLinkIsNamedAfterTheNode() {
        #expect(CompositeTransport.link(to: NodeID(0xAB)) == LinkID("node-00000000000000ab"))
    }

    @Test func twoRadiosToOneNodeAreOneLink() async {
        let r = Rig()
        r.ble.up(Self.bleLink, peer: Self.nine)
        r.mpc.up(Self.mpcLink, peer: Self.nine)
        #expect(await Self.flush(r, via: r.ble, on: Self.bleLink))
        #expect(await Self.flush(r, via: r.mpc, on: Self.mpcLink))
        let ups = Self.ups(await r.events.events)
        #expect(ups.map(\.id) == [Self.logical])
        #expect(ups.first?.peer == Self.nine)
        #expect(r.composite.linkCount(to: Self.nine) == 2)
    }

    /// What BLE's connection manager asks in AUTO: would this node still be
    /// reached if BLE dropped its link? Counts the other radios only.
    @Test func linkCountExcludingOneRadio() async {
        let r = Rig()
        #expect(await Self.upBoth(r))
        #expect(r.composite.linkCount(to: Self.nine, excludingMember: 1) == 1) // MPC still there
        r.mpc.down(Self.mpcLink)
        #expect(await Self.flush(r, via: r.ble, on: Self.bleLink))
        #expect(r.composite.linkCount(to: Self.nine, excludingMember: 1) == 0)
        #expect(r.composite.linkCount(to: Self.nine, excludingMember: 0) == 1)
    }

    @Test func framesFromEitherRadioArriveOnTheLogicalLink() async {
        let r = Rig()
        r.ble.up(Self.bleLink, peer: Self.nine)
        r.mpc.up(Self.mpcLink, peer: Self.nine)
        r.ble.deliver(Data([1]), on: Self.bleLink)
        r.mpc.deliver(Data([2]), on: Self.mpcLink)
        #expect(await r.events.wait { Self.frames($0).count == 2 })
        let frames = Self.frames(await r.events.events)
        #expect(frames.allSatisfy { $0.0 == Self.logical })
        #expect(Set(frames.map(\.1)) == [Data([1]), Data([2])])
    }

    @Test func droppingOneRadioKeepsTheLinkAndTraffic() async throws {
        let r = Rig()
        #expect(await Self.upBoth(r))
        r.mpc.down(Self.mpcLink)
        #expect(await Self.flush(r, via: r.ble, on: Self.bleLink))
        r.ble.deliver(Data([7]), on: Self.bleLink)
        #expect(await r.events.wait { Self.frames($0).contains { $0.1 == Data([7]) } })
        #expect(Self.downs(await r.events.events).isEmpty)

        try await r.composite.send(Data([8]), to: Self.logical)
        #expect(r.ble.sent.map(\.link) == [Self.bleLink])
        #expect(r.mpc.sent.isEmpty)

        // The radio coming back is invisible too: no second linkUp.
        r.mpc.up(Self.mpcLink, peer: Self.nine)
        #expect(await Self.flush(r, via: r.mpc, on: Self.mpcLink))
        #expect(Self.ups(await r.events.events).count == 1)
        #expect(Self.downs(await r.events.events).isEmpty)
    }

    @Test func droppingBothRadiosDownsTheLinkOnce() async throws {
        let r = Rig()
        #expect(await Self.upBoth(r))
        r.mpc.down(Self.mpcLink)
        #expect(await Self.flush(r, via: r.ble, on: Self.bleLink))
        r.ble.down(Self.bleLink)
        #expect(await r.events.wait { Self.downs($0) == [Self.logical] })
        // Nothing follows linkDown on that link (frames on dead links are dropped).
        r.ble.deliver(Data([3]), on: Self.bleLink)
        r.ble.up(LinkID("ble-5"), peer: NodeID(5))
        #expect(await Self.flush(r, via: r.ble, on: LinkID("ble-5")))
        let events = await r.events.events
        let afterDown = events.drop { if case .linkDown = $0 { false } else { true } }
        #expect(!Self.frames(Array(afterDown)).contains { $0.0 == Self.logical })
        #expect(Self.downs(events) == [Self.logical])
        #expect(r.composite.linkCount(to: Self.nine) == 0)
        await #expect(throws: TransportError.noSuchLink) { try await r.composite.send(Data([1]), to: Self.logical) }
    }

    @Test func sendPrefersTheHigherPriorityRadio() async throws {
        let r = Rig()
        #expect(await Self.upBoth(r)) // lower priority comes up first
        try await r.composite.send(Data([1]), to: Self.logical)
        try await r.composite.send(Data([2]), to: Self.logical)
        #expect(r.mpc.sent.map(\.frame) == [Data([1]), Data([2])])
        #expect(r.ble.sent.isEmpty)
    }

    /// Equal priorities: the link up longest wins, and a radio that
    /// re-raises its link goes to the back.
    @Test func equalPrioritiesPreferTheLinkUpLongest() async throws {
        let a = FakeRadio(), b = FakeRadio()
        let composite = CompositeTransport([(a, priority: 1), (b, priority: 1)])
        let events = EventRecorder(composite.events)
        composite.start()
        defer { composite.stop() }
        let aLink = LinkID("a-9"), bLink = LinkID("b-9")
        func flush(_ radio: FakeRadio, _ link: LinkID) async -> Bool {
            let marker = Data(UUID().uuidString.utf8)
            radio.deliver(marker, on: link)
            return await events.wait { Self.frames($0).contains { $0.1 == marker } }
        }
        b.up(bLink, peer: Self.nine)
        #expect(await flush(b, bLink))
        a.up(aLink, peer: Self.nine)
        #expect(await flush(a, aLink))
        try await composite.send(Data([1]), to: Self.logical)
        #expect(b.sent.map(\.link) == [bLink])
        #expect(a.sent.isEmpty)

        // b drops and comes back: a has been up longest now.
        b.down(bLink)
        b.up(bLink, peer: Self.nine)
        #expect(await flush(b, bLink))
        try await composite.send(Data([2]), to: Self.logical)
        #expect(a.sent.map(\.link) == [aLink])
        #expect(b.sent.count == 1)
        #expect(Self.ups(await events.events).count == 1) // never a logical flap
    }

    @Test func failedSendFailsOverToTheOtherRadioOnce() async throws {
        let r = Rig()
        #expect(await Self.upBoth(r))
        r.mpc.fail(Self.mpcLink)
        try await r.composite.send(Data([1]), to: Self.logical)
        #expect(r.ble.sent.map(\.frame) == [Data([1])])

        r.ble.fail(Self.bleLink)
        await #expect(throws: TransportError.linkLost) { try await r.composite.send(Data([2]), to: Self.logical) }
        #expect(r.ble.sent.count == 1)
    }

    @Test func singleRadioSendErrorIsRethrown() async throws {
        let r = Rig()
        r.ble.up(Self.bleLink, peer: Self.nine)
        #expect(await Self.flush(r, via: r.ble, on: Self.bleLink))
        r.ble.fail(Self.bleLink)
        await #expect(throws: TransportError.linkLost) { try await r.composite.send(Data([1]), to: Self.logical) }
    }

    @Test func unidentifiedLinksAreHeldBack() async {
        let r = Rig()
        let anon = LinkID("mpc-anon")
        r.mpc.up(anon, peer: nil)
        r.mpc.deliver(Data([1]), on: anon)
        r.mpc.down(anon)
        r.ble.up(Self.bleLink, peer: Self.nine)
        #expect(await Self.flush(r, via: r.ble, on: Self.bleLink))
        let events = await r.events.events
        #expect(Self.ups(events).map(\.id) == [Self.logical])
        #expect(Self.frames(events).allSatisfy { $0.0 == Self.logical })
        #expect(Self.downs(events).isEmpty)
    }

    @Test func distinctNodesAreDistinctLinks() async {
        let r = Rig()
        r.ble.up(LinkID("ble-a"), peer: NodeID(1))
        r.ble.up(LinkID("ble-b"), peer: NodeID(2))
        #expect(await r.events.wait { Self.ups($0).count == 2 })
        #expect(Set(Self.ups(await r.events.events).map(\.id))
            == [CompositeTransport.link(to: NodeID(1)), CompositeTransport.link(to: NodeID(2))])
    }

    @Test func startAndStopReachEveryRadioAndFinishEvents() async {
        let r = Rig()
        #expect(r.mpc.started == 1 && r.ble.started == 1)
        r.composite.stop()
        #expect(r.mpc.stopped == 1 && r.ble.stopped == 1)
        await #expect(throws: TransportError.stopped) { try await r.composite.send(Data([1]), to: Self.logical) }
    }

    /// `stop()` racing `start()`: once stop has run, no radio may be started
    /// (it would keep running with nobody to stop it). Here stop is issued
    /// from another thread while the first radio is being started.
    @Test func stopDuringStartLeavesNoRadioRunning() {
        let mpc = FakeRadio(), ble = FakeRadio()
        let composite = CompositeTransport([(mpc, priority: 2), (ble, priority: 1)])
        let stopped = DispatchSemaphore(value: 0)
        mpc.onStart = {
            DispatchQueue.global().async {
                composite.stop()
                stopped.signal()
            }
            Thread.sleep(forTimeInterval: 0.05) // let the stop run, if it can
        }
        composite.start()
        stopped.wait()
        for radio in [mpc, ble] {
            // Whatever was started was stopped afterwards.
            #expect(radio.calls.last != "start", "\(radio.calls)")
        }
        #expect(ble.calls.filter { $0 == "start" }.count <= ble.calls.filter { $0 == "stop" }.count)
    }

    /// MPC flaps (down, up) while BLE holds node 9: frames on the BLE leg keep
    /// arriving on the logical link throughout, sends keep going out, and
    /// Messenger sees no linkDown.
    @Test func bleFramesFlowThroughAnMPCFlap() async throws {
        let r = Rig()
        #expect(await Self.upBoth(r))
        r.ble.deliver(Data([1]), on: Self.bleLink)
        r.mpc.down(Self.mpcLink)
        r.ble.deliver(Data([2]), on: Self.bleLink)
        #expect(await Self.flush(r, via: r.ble, on: Self.bleLink))
        try await r.composite.send(Data([10]), to: Self.logical) // MPC down: BLE
        r.mpc.up(Self.mpcLink, peer: Self.nine)
        #expect(await Self.flush(r, via: r.mpc, on: Self.mpcLink))
        r.ble.deliver(Data([3]), on: Self.bleLink)
        #expect(await r.events.wait { Self.frames($0).contains { $0.1 == Data([3]) } })
        try await r.composite.send(Data([11]), to: Self.logical) // MPC back: MPC
        let frames = Self.frames(await r.events.events).filter { [Data([1]), Data([2]), Data([3])].contains($0.1) }
        #expect(frames.map(\.1) == [Data([1]), Data([2]), Data([3])])
        #expect(frames.allSatisfy { $0.0 == Self.logical })
        #expect(Self.downs(await r.events.events).isEmpty)
        #expect(Self.ups(await r.events.events).count == 1)
        #expect(r.ble.sent.map(\.frame) == [Data([10])])
        #expect(r.mpc.sent.map(\.frame) == [Data([11])])
    }

    @Test func stopFinishesTheEventStream() async {
        let mpc = FakeRadio(), ble = FakeRadio()
        let composite = CompositeTransport([(mpc, priority: 2), (ble, priority: 1)])
        composite.start()
        let drained = Task { for await _ in composite.events {}; return true }
        composite.stop()
        #expect(await drained.value)
    }

    /// End to end: Messenger on top sees one peer and no flap while a radio drops.
    @Test func messengerSeesOneSteadyPeerAcrossARadioDrop() async throws {
        let mpcAir = SimRadio(), bleAir = SimRadio()
        func node(_ i: Int) -> (CompositeTransport, Messenger, EventRecorder<MessengerEvent>) {
            let c = CompositeTransport([(mpcAir.makeTransport(node: i), priority: 2), (bleAir.makeTransport(node: i), priority: 1)])
            let m = Messenger(
                nodeId: NodeID(UInt64(i)), displayName: "N\(i)", transport: c,
                linkUpPresenceDelay: .milliseconds(20), runsPresenceTimer: false
            )
            let rec = EventRecorder(m.events)
            c.start()
            Task { await m.run() }
            return (c, m, rec)
        }
        let (c1, m1, rec1) = node(1)
        let (c2, _, rec2) = node(2)
        defer { c1.stop(); c2.stop() }
        mpcAir.connect(1, 2)
        bleAir.connect(1, 2)
        #expect(await eventually { await m1.currentPeers.map(\.name) == ["N2"] })

        mpcAir.disconnect(1, 2)
        try await m1.broadcast(.preset, payload: TextPreset.hazard.payload)
        #expect(await rec2.wait { $0.contains { if case .received = $0 { true } else { false } } })
        // Node 1 never lost node 2: every peer list it published after the first named one had it.
        let lists = await rec1.events.compactMap { if case .peersChanged(let p) = $0 { return p } else { return nil } }
        #expect(lists.drop { $0.isEmpty }.allSatisfy { $0.count == 1 })

        bleAir.disconnect(1, 2)
        #expect(await eventually { await m1.currentPeers.isEmpty })
    }
}
