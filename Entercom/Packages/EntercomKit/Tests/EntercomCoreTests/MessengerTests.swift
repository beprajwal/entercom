import Foundation
import Testing
@testable import EntercomCore

/// Records every event from a single-consumer stream so tests can wait for
/// a condition without racing the consumer.
actor EventRecorder<Event: Sendable> {
    private(set) var events: [Event] = []

    init(_ stream: AsyncStream<Event>) {
        Task { [weak self] in
            for await event in stream { await self?.append(event) }
        }
    }

    private func append(_ event: Event) { events.append(event) }

    /// Polls until `predicate` holds over the recorded events, or 2 s pass.
    func wait(until predicate: ([Event]) -> Bool) async -> Bool {
        for _ in 0..<200 {
            if predicate(events) { return true }
            try? await Task.sleep(for: .milliseconds(10))
        }
        return predicate(events)
    }
}

/// Transport whose events are driven by the test. `failSends` makes every
/// `send` throw. Mutable state is guarded by `lock`, hence `@unchecked Sendable`.
final class ScriptedTransport: Transport, @unchecked Sendable {
    let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation
    private let lock = NSLock()
    private var _failSends = false

    init() {
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
    }

    var failSends: Bool {
        get { lock.withLock { _failSends } }
        set { lock.withLock { _failSends = newValue } }
    }

    func emit(_ event: TransportEvent) { continuation.yield(event) }

    func start() {}
    func stop() { continuation.finish() }

    func send(_ frame: Data, to link: LinkID) async throws {
        if lock.withLock({ _failSends }) { throw TransportError.linkLost }
    }
}

@Suite struct MessengerTests {
    struct Rig {
        let loopA: LoopbackTransport
        let loopB: LoopbackTransport
        let a: Messenger
        let b: Messenger
        let eventsA: EventRecorder<MessengerEvent>
        let eventsB: EventRecorder<MessengerEvent>
    }

    static func rig() -> Rig {
        let (loopA, loopB) = LoopbackTransport.pair()
        let a = Messenger(nodeId: NodeID(1), displayName: "Alice", transport: loopA)
        let b = Messenger(nodeId: NodeID(2), displayName: "Bob", transport: loopB)
        let rig = Rig(
            loopA: loopA, loopB: loopB, a: a, b: b,
            eventsA: EventRecorder(a.events), eventsB: EventRecorder(b.events)
        )
        Task { await a.run() }
        Task { await b.run() }
        return rig
    }

    static func named(_ name: String, _ nodeId: UInt64) -> ([MessengerEvent]) -> Bool {
        { events in
            events.contains {
                if case .peersChanged(let peers) = $0 {
                    return peers.contains { $0.name == name && $0.nodeId == NodeID(nodeId) }
                }
                return false
            }
        }
    }

    static func received(_ events: [MessengerEvent]) -> [Envelope] {
        events.compactMap { if case .received(let e, _) = $0 { return e } else { return nil } }
    }

    @Test func helloExchangeNamesBothPeers() async {
        let r = Self.rig()
        r.loopA.connect()
        #expect(await r.eventsA.wait(until: Self.named("Bob", 2)))
        #expect(await r.eventsB.wait(until: Self.named("Alice", 1)))
    }

    @Test func broadcastReachesPeerWithSenderInfo() async throws {
        let r = Self.rig()
        r.loopA.connect()
        _ = await r.eventsA.wait(until: Self.named("Bob", 2))

        let result = try await r.a.broadcast(.preset, payload: Preset.hazard.payload)
        #expect(result == BroadcastResult(attempted: 1, delivered: 1))

        #expect(await r.eventsB.wait { !Self.received($0).isEmpty })
        let events = await r.eventsB.events
        guard case .received(let envelope, let from)? = events.last(where: {
            if case .received = $0 { true } else { false }
        }) else { Issue.record("no received event"); return }
        #expect(envelope.type == .preset)
        #expect(try Preset.decode(envelope.payload) == .hazard)
        #expect(envelope.senderId == NodeID(1))
        #expect(from.name == "Alice")
    }

    @Test func duplicateFrameIsDeliveredOnce() async throws {
        let r = Self.rig()
        r.loopA.connect()
        _ = await r.eventsB.wait(until: Self.named("Alice", 1))

        let frame = try Envelope(
            type: .preset, msgId: 99, senderId: NodeID(1), timestampMillis: 0, payload: Preset.left.payload
        ).encoded()
        r.loopB.inject(frame)
        r.loopB.inject(frame)

        #expect(await r.eventsB.wait { Self.received($0).count == 1 })
        try await Task.sleep(for: .milliseconds(100))
        #expect(Self.received(await r.eventsB.events).count == 1)
    }

    @Test func garbageAndOwnEchoesAreDropped() async throws {
        let r = Self.rig()
        r.loopA.connect()
        _ = await r.eventsB.wait(until: Self.named("Alice", 1))

        r.loopB.inject(Data([0xDE, 0xAD]))
        let echo = try Envelope(
            type: .preset, msgId: 5, senderId: NodeID(2), timestampMillis: 0, payload: Preset.left.payload
        ).encoded()
        r.loopB.inject(echo)

        try await Task.sleep(for: .milliseconds(100))
        #expect(await r.b.droppedFrames == 1)
        #expect(Self.received(await r.eventsB.events).isEmpty)
    }

    @Test func linkDownEmptiesPeersAndBroadcastFindsNoTargets() async throws {
        let r = Self.rig()
        r.loopA.connect()
        _ = await r.eventsA.wait(until: Self.named("Bob", 2))

        r.loopA.disconnect()
        #expect(await r.eventsA.wait { events in
            if case .peersChanged(let peers)? = events.last { return peers.isEmpty }
            return false
        })
        let result = try await r.a.broadcast(.preset, payload: Preset.stopping.payload)
        #expect(result == BroadcastResult(attempted: 0, delivered: 0))
    }

    @Test func stoppingTransportFinishesMessengerEvents() async {
        let (loopA, _) = LoopbackTransport.pair()
        let a = Messenger(nodeId: NodeID(1), displayName: "Alice", transport: loopA)
        let runner = Task { await a.run() }
        loopA.stop()
        await runner.value // returns only once the transport stream finished
        var iterator = a.events.makeAsyncIterator()
        #expect(await iterator.next() == nil)
    }

    // MARK: - Scripted-transport tests

    static let caps = LinkCapabilities(maxFrameBytes: 1 << 20, approxKbps: 1_000, reliable: true)

    static func scripted() -> (ScriptedTransport, Messenger, EventRecorder<MessengerEvent>) {
        let t = ScriptedTransport()
        let m = Messenger(nodeId: NodeID(1), displayName: "Alice", transport: t)
        let rec = EventRecorder(m.events)
        Task { await m.run() }
        return (t, m, rec)
    }

    @Test func dedupAcrossLinks() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        t.emit(.linkUp(LinkInfo(id: l1, capabilities: Self.caps)))
        t.emit(.linkUp(LinkInfo(id: l2, capabilities: Self.caps)))
        let frame = try Envelope(
            type: .preset, msgId: 42, senderId: NodeID(9), timestampMillis: 0, payload: Preset.left.payload
        ).encoded()
        t.emit(.frame(l1, frame))
        t.emit(.frame(l2, frame))

        #expect(await rec.wait { Self.received($0).count == 1 })
        try await Task.sleep(for: .milliseconds(100))
        #expect(Self.received(await rec.events).count == 1)
        _ = m
    }

    @Test func failedSendReportsNotDelivered() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1")
        t.emit(.linkUp(LinkInfo(id: l1, capabilities: Self.caps)))
        var up = false
        for _ in 0..<200 {
            if await m.currentPeers.contains(where: { $0.link == l1 }) { up = true; break }
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(up)
        t.failSends = true
        let result = try await m.broadcast(.preset, payload: Preset.hazard.payload)
        #expect(result == BroadcastResult(attempted: 1, delivered: 0))
    }

    @Test func frameOnUnknownLinkIsIgnoredWithoutPoisoningDedup() async throws {
        let (t, m, rec) = Self.scripted()
        let l9 = LinkID("L9")
        let frame = try Envelope(
            type: .preset, msgId: 77, senderId: NodeID(9), timestampMillis: 0, payload: Preset.left.payload
        ).encoded()
        t.emit(.frame(l9, frame))
        t.emit(.linkUp(LinkInfo(id: l9, capabilities: Self.caps)))
        t.emit(.frame(l9, frame))

        #expect(await rec.wait { Self.received($0).count == 1 })
        try await Task.sleep(for: .milliseconds(100))
        let events = await rec.events
        #expect(Self.received(events).count == 1)
        #expect(await m.droppedFrames == 0)
        // The delivered copy is the post-linkUp one: the early frame was ignored, not delivered.
        let linkUpIndex = events.firstIndex {
            if case .peersChanged(let peers) = $0 { return peers.contains { $0.link == l9 } }
            return false
        }
        let receivedIndex = events.firstIndex { if case .received = $0 { true } else { false } }
        #expect(linkUpIndex != nil && receivedIndex != nil && linkUpIndex! < receivedIndex!)
    }
}
