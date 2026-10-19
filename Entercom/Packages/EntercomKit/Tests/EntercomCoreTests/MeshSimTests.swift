import Foundation
import Testing
@testable import EntercomCore

/// Proves the simulator itself before relay tests lean on it.
@Suite struct MeshSimTests {
    static func linkUps(_ events: [TransportEvent]) -> [LinkID] {
        events.compactMap { if case .linkUp(let info) = $0 { return info.id } else { return nil } }
    }

    static func linkDowns(_ events: [TransportEvent]) -> [LinkID] {
        events.compactMap { if case .linkDown(let id) = $0 { return id } else { return nil } }
    }

    static func frames(_ events: [TransportEvent]) -> [(LinkID, Data)] {
        events.compactMap { if case .frame(let link, let data) = $0 { return (link, data) } else { return nil } }
    }

    @Test func connectAndDisconnectRaiseLinkEventsOnBothNodes() async {
        let radio = SimRadio()
        let t1 = radio.makeTransport(node: 1), t2 = radio.makeTransport(node: 2)
        let e1 = EventRecorder(t1.events), e2 = EventRecorder(t2.events)

        radio.connect(1, 2)
        #expect(await e1.wait { Self.linkUps($0) == [SimTransport.link(to: 2)] })
        #expect(await e2.wait { Self.linkUps($0) == [SimTransport.link(to: 1)] })

        radio.connect(1, 2) // already connected: no duplicate linkUp
        radio.disconnect(1, 2)
        #expect(await e1.wait { Self.linkDowns($0) == [SimTransport.link(to: 2)] })
        #expect(await e2.wait { Self.linkDowns($0) == [SimTransport.link(to: 1)] })
        #expect(Self.linkUps(await e1.events).count == 1)
    }

    static func linkPeers(_ events: [TransportEvent]) -> [NodeID?] {
        events.compactMap { event -> NodeID?? in
            if case .linkUp(let info) = event { return .some(info.peer) } else { return nil }
        }
    }

    @Test func linkUpNamesThePeerNode() async {
        let radio = SimRadio()
        let t1 = radio.makeTransport(node: 1), t2 = radio.makeTransport(node: 2)
        let e1 = EventRecorder(t1.events), e2 = EventRecorder(t2.events)
        radio.connect(1, 2)
        #expect(await e1.wait { Self.linkPeers($0) == [NodeID(2)] })
        #expect(await e2.wait { Self.linkPeers($0) == [NodeID(1)] })
    }

    @Test func loopbackLinkUpNamesThePeerNodeWhenGiven() async {
        let (a, b) = LoopbackTransport.pair(NodeID(1), NodeID(2))
        let ea = EventRecorder(a.events), eb = EventRecorder(b.events)
        a.connect()
        #expect(await ea.wait { Self.linkPeers($0) == [NodeID(2)] })
        #expect(await eb.wait { Self.linkPeers($0) == [NodeID(1)] })

        let (c, d) = LoopbackTransport.pair()
        let ec = EventRecorder(c.events)
        c.connect()
        #expect(await ec.wait { Self.linkPeers($0) == [nil] })
        withExtendedLifetime(d) {} // ends hold each other weakly
    }

    @Test func framesCrossOnlyConnectedPairs() async throws {
        let radio = SimRadio()
        let t1 = radio.makeTransport(node: 1), t2 = radio.makeTransport(node: 2)
        _ = radio.makeTransport(node: 3)
        let e2 = EventRecorder(t2.events)
        radio.connect(1, 2)

        try await t1.send(Data([0xAB]), to: SimTransport.link(to: 2))
        #expect(await e2.wait { events in
            Self.frames(events).map(\.0) == [SimTransport.link(to: 1)] && Self.frames(events).map(\.1) == [Data([0xAB])]
        })
        #expect(t2.receivedFrames == [Data([0xAB])])

        await #expect(throws: TransportError.noSuchLink) {
            try await t1.send(Data([0x01]), to: SimTransport.link(to: 3))
        }
        radio.disconnect(1, 2)
        await #expect(throws: TransportError.noSuchLink) {
            try await t1.send(Data([0x02]), to: SimTransport.link(to: 2))
        }
        #expect(t2.receivedFrames == [Data([0xAB])])
    }

    @Test func stoppedTransportDropsItsLinks() async {
        let radio = SimRadio()
        let t1 = radio.makeTransport(node: 1), t2 = radio.makeTransport(node: 2)
        let e2 = EventRecorder(t2.events)
        radio.connect(1, 2)
        t1.stop()
        #expect(await e2.wait { Self.linkDowns($0) == [SimTransport.link(to: 1)] })
        #expect(radio.neighbours(of: 2).isEmpty)
    }

    @Test func topologies() {
        let line = MeshSim.line(4)
        defer { line.shutdown() }
        #expect((1...4).map { line.radio.neighbours(of: $0) } == [[2], [1, 3], [2, 4], [3]])

        let ring = MeshSim.ring(4)
        defer { ring.shutdown() }
        #expect((1...4).map { ring.radio.neighbours(of: $0) } == [[2, 4], [1, 3], [2, 4], [1, 3]])

        let star = MeshSim.star(4)
        defer { star.shutdown() }
        #expect((1...4).map { star.radio.neighbours(of: $0) } == [[2, 3, 4], [1], [1], [1]])
    }

    @Test func messengersSeeTheirNeighboursOverTheSimulatedRadio() async {
        let sim = MeshSim.line(3)
        defer { sim.shutdown() }
        #expect(await eventually { await sim[2].messenger.currentPeers.compactMap(\.name).sorted() == ["N1", "N3"] })
        #expect(await eventually { await sim[1].messenger.currentPeers.compactMap(\.name) == ["N2"] })
    }

    @Test func manualClockOnlyMovesWhenAdvanced() {
        let sim = MeshSim(count: 1)
        defer { sim.shutdown() }
        #expect(sim.clock.now == 0)
        sim.advance(by: 10)
        sim.advance(by: 0.5)
        #expect(sim.clock.now == 10.5)
    }
}
