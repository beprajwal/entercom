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

/// Transport whose events are driven by the test. Records every send;
/// `failSends` makes every `send` throw; `hold(_:)` parks sends to one link
/// until `release(_:)`. Mutable state is guarded by `lock`, hence
/// `@unchecked Sendable`.
final class ScriptedTransport: Transport, @unchecked Sendable {
    let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation
    private let lock = NSLock()
    private var _failSends = false
    private var _sent: [(link: LinkID, frame: Data)] = []
    private var _emittedFrames = 0
    private var held: Set<LinkID> = []
    private var parked: [LinkID: [CheckedContinuation<Void, Never>]] = [:]

    init() {
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
    }

    var failSends: Bool {
        get { lock.withLock { _failSends } }
        set { lock.withLock { _failSends = newValue } }
    }

    /// Every frame handed to `send` (and not failed), in order.
    var sent: [(link: LinkID, frame: Data)] { lock.withLock { _sent } }

    /// `.frame` events emitted so far — what the messenger should handle.
    var emittedFrames: Int { lock.withLock { _emittedFrames } }

    /// Sent frames carrying `msgId`, by link.
    func sent(msgId: UInt64) -> [LinkID] {
        sent.filter { MeshSim.msgId(of: $0.frame) == msgId }.map(\.link)
    }

    func emit(_ event: TransportEvent) {
        lock.withLock {
            if case .frame = event { _emittedFrames += 1 }
            continuation.yield(event)
        }
    }

    /// Sends to `link` block until `release(link)`.
    func hold(_ link: LinkID) { lock.withLock { _ = held.insert(link) } }

    func release(_ link: LinkID) {
        let waiting = lock.withLock {
            held.remove(link)
            return parked.removeValue(forKey: link) ?? []
        }
        for continuation in waiting { continuation.resume() }
    }

    func start() {}
    func stop() { continuation.finish() }

    func send(_ frame: Data, to link: LinkID) async throws {
        if lock.withLock({ _failSends }) { throw TransportError.linkLost }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let park = lock.withLock {
                guard held.contains(link) else { return false }
                parked[link, default: []].append(continuation)
                return true
            }
            if !park { continuation.resume() }
        }
        lock.withLock { _sent.append((link, frame)) }
    }
}

/// Parks every sleep of exactly `duration` until `open()`, and lets any other
/// sleep run in real time: a window a test needs to hold shut regardless of
/// how slow the machine is, instead of one it hopes will outlast the work.
final class SleepGate: @unchecked Sendable {
    private let duration: Duration
    private let lock = NSLock()
    private var isOpen = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    init(holding duration: Duration) { self.duration = duration }

    /// How many sleeps are parked right now.
    var parked: Int { lock.withLock { waiters.count } }

    func open() {
        let resumed = lock.withLock { () -> [CheckedContinuation<Void, Never>] in
            isOpen = true
            defer { waiters = [] }
            return waiters
        }
        for waiter in resumed { waiter.resume() }
    }

    func sleep(_ requested: Duration) async {
        guard requested == duration else {
            // Not Task.sleep(for:) here: through a stored closure it crashes this toolchain.
            await Messenger.realSleep(requested)
            return
        }
        await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
            let passes = lock.withLock { () -> Bool in
                if isOpen { return true }
                waiters.append(c)
                return false
            }
            if passes { c.resume() }
        }
    }
}

/// Waits until `messenger` has handled every frame its transport delivered
/// (`delivered()`) and has no relay, hello or presence pending, stable over
/// two polls in a row — instead of sleeping a fixed time before a negative
/// assertion.
func idle(_ messenger: Messenger, delivered: () -> Int) async -> Bool {
    var quietPolls = 0
    for _ in 0..<300 {
        let handled = await messenger.framesHandled
        let pending = await messenger.pendingTasks
        let quiet = handled == delivered() && pending == 0
        quietPolls = quiet ? quietPolls + 1 : 0
        if quietPolls >= 2 { return true }
        try? await Task.sleep(for: .milliseconds(10))
    }
    return false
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
        let a = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: loopA, linkUpPresenceDelay: .milliseconds(20)
        )
        let b = Messenger(
            nodeId: NodeID(2), displayName: "Bob", transport: loopB, linkUpPresenceDelay: .milliseconds(20)
        )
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

        let result = try await r.a.broadcast(.preset, payload: TextPreset.hazard.payload)
        #expect(result.attempted == 1 && result.delivered == 1)

        #expect(await r.eventsB.wait { !Self.received($0).isEmpty })
        let events = await r.eventsB.events
        guard case .received(let envelope, let from)? = events.last(where: {
            if case .received = $0 { true } else { false }
        }) else { Issue.record("no received event"); return }
        #expect(envelope.type == .preset)
        #expect(try TextPreset.decode(envelope.payload) == .hazard)
        #expect(envelope.senderId == NodeID(1))
        #expect(envelope.msgId == result.msgId)
        #expect(from.name == "Alice")
    }

    @Test func duplicateFrameIsDeliveredOnce() async throws {
        let r = Self.rig()
        r.loopA.connect()
        _ = await r.eventsB.wait(until: Self.named("Alice", 1))

        let frame = try Envelope(
            type: .preset, msgId: 99, senderId: NodeID(1), timestampMillis: wallNowMillis(), payload: TextPreset.left.payload
        ).encoded()
        r.loopB.inject(frame)
        r.loopB.inject(frame)

        #expect(await r.eventsB.wait { Self.received($0).count == 1 })
        #expect(await idle(r.b) { r.loopA.sentFrames.count + 2 })
        #expect(Self.received(await r.eventsB.events).count == 1)
    }

    @Test func garbageAndOwnEchoesAreDropped() async throws {
        let r = Self.rig()
        r.loopA.connect()
        _ = await r.eventsB.wait(until: Self.named("Alice", 1))

        r.loopB.inject(Data([0xDE, 0xAD]))
        let echo = try Envelope(
            type: .preset, msgId: 5, senderId: NodeID(2), timestampMillis: wallNowMillis(), payload: TextPreset.left.payload
        ).encoded()
        r.loopB.inject(echo)

        #expect(await idle(r.b) { r.loopA.sentFrames.count + 2 })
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
        let result = try await r.a.broadcast(.preset, payload: TextPreset.stopping.payload)
        #expect(result.attempted == 0 && result.delivered == 0)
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

    static func scripted(
        relayDelay: Duration = .zero,
        linkUpPresenceDelay: Duration = .milliseconds(20),
        presenceInterval: Duration = Messenger.presenceInterval,
        runsPresenceTimer: Bool = false,
        clock: ManualClock? = nil,
        sleep: (@Sendable (Duration) async -> Void)? = nil
    ) -> (ScriptedTransport, Messenger, EventRecorder<MessengerEvent>) {
        let t = ScriptedTransport()
        let seconds: @Sendable () -> TimeInterval = if let clock { { clock.now } } else { { ProcessInfo.processInfo.systemUptime } }
        let m = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: t,
            monotonicSeconds: seconds,
            relayDelay: { relayDelay }, presenceInterval: presenceInterval,
            linkUpPresenceDelay: linkUpPresenceDelay, runsPresenceTimer: runsPresenceTimer,
            sleep: sleep
        )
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
            type: .preset, msgId: 42, senderId: NodeID(9), timestampMillis: wallNowMillis(), payload: TextPreset.left.payload
        ).encoded()
        t.emit(.frame(l1, frame))
        t.emit(.frame(l2, frame))

        #expect(await rec.wait { Self.received($0).count == 1 })
        #expect(await idle(m) { t.emittedFrames })
        #expect(Self.received(await rec.events).count == 1)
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
        let result = try await m.broadcast(.preset, payload: TextPreset.hazard.payload)
        #expect(result.attempted == 1 && result.delivered == 0)
    }

    @Test func frameOnUnknownLinkIsIgnoredWithoutPoisoningDedup() async throws {
        let (t, m, rec) = Self.scripted()
        let l9 = LinkID("L9")
        let frame = try Envelope(
            type: .preset, msgId: 77, senderId: NodeID(9), timestampMillis: wallNowMillis(), payload: TextPreset.left.payload
        ).encoded()
        t.emit(.frame(l9, frame))
        t.emit(.linkUp(LinkInfo(id: l9, capabilities: Self.caps)))
        t.emit(.frame(l9, frame))

        #expect(await rec.wait { Self.received($0).count == 1 })
        #expect(await idle(m) { t.emittedFrames })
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

    // MARK: - Relay rules (scripted)

    static func frame(_ type: MessageType = .preset, msgId: UInt64, sender: UInt64, ttl: UInt8 = 8) throws -> Data {
        let payload = switch type {
        case .hello, .presence: Hello.payload(displayName: "N\(sender)")
        default: TextPreset.left.payload
        }
        return try Envelope(
            type: type, ttl: ttl, msgId: msgId, senderId: NodeID(sender), timestampMillis: wallNowMillis(), payload: payload
        ).encoded()
    }

    /// Raises `links` and waits until the messenger lists them all.
    static func up(_ links: [LinkID], on t: ScriptedTransport, _ m: Messenger) async -> Bool {
        for link in links { t.emit(.linkUp(LinkInfo(id: link, capabilities: caps))) }
        return await eventually {
            let peers = await m.currentPeers.map(\.link)
            return links.allSatisfy(peers.contains)
        }
    }

    // MARK: - Link identity (M2.3 §1)

    @Test func linkPeerNamesTheNodeBeforeHello() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1")
        t.emit(.linkUp(LinkInfo(id: l1, capabilities: Self.caps, peer: NodeID(9))))
        #expect(await eventually { await m.currentPeers.first { $0.link == l1 }?.nodeId == NodeID(9) })
        #expect(await m.currentPeers.first?.name == nil) // the name still comes from hello
    }

    @Test func helloNamesButDoesNotOverrideTheLinkPeer() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1")
        t.emit(.linkUp(LinkInfo(id: l1, capabilities: Self.caps, peer: NodeID(9))))
        t.emit(.frame(l1, try Self.frame(.hello, msgId: 1, sender: 8, ttl: 1)))
        #expect(await eventually { await m.currentPeers.first?.name == "N8" })
        #expect(await m.currentPeers.first?.nodeId == NodeID(9))
    }

    @Test func linkPeerRoutesTheAckDirectlyWithoutHello() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        t.emit(.linkUp(LinkInfo(id: l1, capabilities: Self.caps, peer: NodeID(9))))
        t.emit(.linkUp(LinkInfo(id: l2, capabilities: Self.caps, peer: NodeID(5))))
        #expect(await eventually { await m.currentPeers.count == 2 })
        // Node 9's own preset, on its own link, before any hello from it.
        t.emit(.frame(l1, try Self.frame(msgId: 700, sender: 9, ttl: 8)))

        #expect(await idle(m) { t.emittedFrames })
        let acks = t.sent.filter { Self.type(of: $0.frame) == .ack }
        #expect(acks.map(\.link) == [l1])
        #expect(acks.compactMap { try? Envelope.decode($0.frame).ttl } == [1])
        // And the relay doesn't go back to the originator either.
        #expect(t.sent(msgId: 700) == [l2])
    }

    // MARK: - Neighbour coverage (M2.3 §4)

    static func presence(from sender: UInt64, msgId: UInt64, neighbours: [UInt64], timestampMillis: UInt64? = nil) throws -> Data {
        try Envelope(
            type: .presence, ttl: 8, msgId: msgId, senderId: NodeID(sender), timestampMillis: timestampMillis ?? wallNowMillis(),
            payload: Presence.payload(displayName: "N\(sender)", neighbours: neighbours.map { NodeID($0) })
        ).encoded()
    }

    /// Us (node 1) with links L2, L3, L4 to nodes 2, 3, 4, all named by the radio.
    static func coverageRig(clock: ManualClock? = nil) async -> (ScriptedTransport, Messenger) {
        let (t, m, _) = Self.scripted(clock: clock)
        for n in 2...4 { t.emit(.linkUp(LinkInfo(id: LinkID("L\(n)"), capabilities: caps, peer: NodeID(UInt64(n))))) }
        _ = await eventually { await m.currentPeers.count == 3 }
        _ = await idle(m) { t.emittedFrames }
        return (t, m)
    }

    static let l2 = LinkID("L2"), l3 = LinkID("L3"), l4 = LinkID("L4")

    @Test func relaySkipsNodesTheUpstreamNeighbourCovered() async throws {
        let (t, m) = await Self.coverageRig()
        // Node 2 says it is linked to us and to node 3, and node 3 agrees.
        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 800, neighbours: [1, 3])))
        t.emit(.frame(Self.l3, try Self.presence(from: 3, msgId: 802, neighbours: [1, 2])))
        #expect(await idle(m) { t.emittedFrames })
        // Node 9's message reaches us first from node 2, which sent it to node 3 too.
        t.emit(.frame(Self.l2, try Self.frame(msgId: 801, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 801) == [Self.l4])
    }

    /// Node 2 lists node 3, but node 3's own presence doesn't list node 2:
    /// the link may be half up, or already gone on node 3's side. Only a
    /// link both ends report is trusted to have carried the message.
    @Test func aOneSidedListingIsNotCoverage() async throws {
        let (t, m) = await Self.coverageRig()
        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 890, neighbours: [1, 3])))
        t.emit(.frame(Self.l3, try Self.presence(from: 3, msgId: 891, neighbours: [1])))
        #expect(await idle(m) { t.emittedFrames })
        t.emit(.frame(Self.l2, try Self.frame(msgId: 892, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(Set(t.sent(msgId: 892)) == [Self.l3, Self.l4])
        // Nor when node 3 hasn't said anything at all.
        let (t2, m2) = await Self.coverageRig()
        t2.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 893, neighbours: [1, 3])))
        #expect(await idle(m2) { t2.emittedFrames })
        t2.emit(.frame(Self.l2, try Self.frame(msgId: 894, sender: 9, ttl: 7)))
        #expect(await idle(m2) { t2.emittedFrames })
        #expect(Set(t2.sent(msgId: 894)) == [Self.l3, Self.l4])
    }

    /// Presences can arrive out of order (different paths, relay delays):
    /// an older one must not overwrite a newer list.
    @Test func anOlderPresenceDoesNotReplaceANewerList() async throws {
        let (t, m) = await Self.coverageRig()
        let now = wallNowMillis()
        t.emit(.frame(Self.l3, try Self.presence(from: 3, msgId: 900, neighbours: [1, 2])))
        // Newest: node 2 has lost node 3. Then a stale one that still lists it.
        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 901, neighbours: [1], timestampMillis: now)))
        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 902, neighbours: [1, 3], timestampMillis: now - 5_000)))
        #expect(await idle(m) { t.emittedFrames })
        t.emit(.frame(Self.l2, try Self.frame(msgId: 903, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(Set(t.sent(msgId: 903)) == [Self.l3, Self.l4])
        // A newer one does replace it.
        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 904, neighbours: [1, 3], timestampMillis: now + 1_000)))
        #expect(await idle(m) { t.emittedFrames })
        t.emit(.frame(Self.l2, try Self.frame(msgId: 905, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 905) == [Self.l4])
    }

    @Test func replayedFirstCopyIsNotSuppressed() async throws {
        let (t, m) = await Self.coverageRig()
        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 810, neighbours: [1, 3])))
        #expect(await idle(m) { t.emittedFrames })
        // A replay goes to one link only: node 2 did not send it to node 3.
        let replayed = try Envelope(
            type: .preset, ttl: 7, flags: Envelope.replayedFlag, msgId: 811, senderId: NodeID(9),
            timestampMillis: wallNowMillis(), payload: TextPreset.left.payload
        ).encoded()
        t.emit(.frame(Self.l2, replayed))
        #expect(await idle(m) { t.emittedFrames })
        #expect(Set(t.sent(msgId: 811)) == [Self.l3, Self.l4])
    }

    @Test func unknownNeighboursAreNeverSkipped() async throws {
        let (t, m) = await Self.coverageRig()
        // No presence from node 2 at all...
        t.emit(.frame(Self.l2, try Self.frame(msgId: 820, sender: 9, ttl: 7)))
        // ...or only the old name-only form (an M2.2 build).
        t.emit(.frame(Self.l3, try Self.frame(.presence, msgId: 821, sender: 3)))
        #expect(await idle(m) { t.emittedFrames })
        t.emit(.frame(Self.l3, try Self.frame(msgId: 822, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(Set(t.sent(msgId: 820)) == [Self.l3, Self.l4])
        #expect(Set(t.sent(msgId: 822)) == [Self.l2, Self.l4])
    }

    @Test func onlyTheFirstCopysNeighbourCounts() async throws {
        let (t, m) = await Self.coverageRig()
        // Node 3 covers node 4, but the first copy comes from node 2, which covers nobody.
        t.emit(.frame(Self.l3, try Self.presence(from: 3, msgId: 830, neighbours: [1, 4])))
        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 831, neighbours: [1])))
        #expect(await idle(m) { t.emittedFrames })
        t.emit(.frame(Self.l2, try Self.frame(msgId: 832, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(Set(t.sent(msgId: 832)) == [Self.l3, Self.l4])
    }

    @Test func neighbourInfoExpiresWithTheRoster() async throws {
        let clock = ManualClock()
        let (t, m) = await Self.coverageRig(clock: clock)
        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 840, neighbours: [1, 3])))
        #expect(await idle(m) { t.emittedFrames })
        clock.advance(by: Roster.maxAge + 1)
        t.emit(.frame(Self.l2, try Self.frame(msgId: 841, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(Set(t.sent(msgId: 841)) == [Self.l3, Self.l4])
    }

    @Test func neighbourInfoIsForgottenWhenItsLinkDrops() async throws {
        let (t, m) = await Self.coverageRig()
        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 850, neighbours: [1, 3])))
        #expect(await idle(m) { t.emittedFrames })
        // Node 2 drops and comes back: what it said before may no longer hold.
        t.emit(.linkDown(Self.l2))
        t.emit(.linkUp(LinkInfo(id: Self.l2, capabilities: Self.caps, peer: NodeID(2))))
        t.emit(.frame(Self.l2, try Self.frame(msgId: 851, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(Set(t.sent(msgId: 851)) == [Self.l3, Self.l4])
    }

    @Test func presenceFromANonNeighbourIsNotCoverage() async throws {
        let (t, m) = await Self.coverageRig()
        // Node 7 (not a direct neighbour) claims node 3; a copy can't arrive *from* it anyway,
        // but its claim must not be filed under the link it came in on.
        t.emit(.frame(Self.l2, try Self.presence(from: 7, msgId: 860, neighbours: [3])))
        #expect(await idle(m) { t.emittedFrames })
        t.emit(.frame(Self.l2, try Self.frame(msgId: 861, sender: 9, ttl: 7)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(Set(t.sent(msgId: 861)) == [Self.l3, Self.l4])
    }

    @Test func presenceListsOurDirectNeighbours() async throws {
        let (t, m) = await Self.coverageRig()
        await m.tickPresence()
        let presence = try #require(t.sent.last { Self.type(of: $0.frame) == .presence })
        let decoded = try Presence.decode(try Envelope.decode(presence.frame).payload)
        #expect(decoded.name == "Alice")
        #expect(Set(decoded.neighbours ?? []) == [NodeID(2), NodeID(3), NodeID(4)])
    }

    // MARK: - Sole paths (review finding 2)

    /// BLE asks, synchronously from its own queue, whether dropping a link
    /// would cut a node off: true unless another direct neighbour's fresh
    /// presence lists that node (and it is in the roster at all).
    @Test func solePathFollowsNeighbourPresence() async throws {
        let clock = ManualClock()
        let (t, m) = await Self.coverageRig(clock: clock)
        // Nothing heard yet: every link is its node's only path, and an unknown node is unreachable.
        for n in [2, 3, 4, 9] as [UInt64] { #expect(m.isSolePath(NodeID(n)), "node \(n)") }

        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 870, neighbours: [1, 3])))
        #expect(await idle(m) { t.emittedFrames })
        #expect(!m.isSolePath(NodeID(3)))  // node 2 reaches it too
        #expect(m.isSolePath(NodeID(4)))
        #expect(m.isSolePath(NodeID(2)))   // nobody else lists node 2

        t.emit(.frame(Self.l3, try Self.presence(from: 3, msgId: 871, neighbours: [1, 2])))
        #expect(await idle(m) { t.emittedFrames })
        #expect(!m.isSolePath(NodeID(2)))

        // Node 2's link drops: what it said no longer counts.
        t.emit(.linkDown(Self.l2))
        #expect(await idle(m) { t.emittedFrames })
        #expect(m.isSolePath(NodeID(3)))

        // A stale list doesn't count either.
        clock.advance(by: Roster.maxAge + 1)
        #expect(m.isSolePath(NodeID(2)))
    }

    /// A node two hops out, listed by a neighbour and heard in the roster,
    /// isn't a sole path for a new direct link; one not in the roster is.
    @Test func solePathOfANodeBeyondOurNeighbours() async throws {
        let (t, m) = await Self.coverageRig()
        t.emit(.frame(Self.l2, try Self.presence(from: 2, msgId: 880, neighbours: [1, 7])))
        #expect(await idle(m) { t.emittedFrames })
        #expect(m.isSolePath(NodeID(7))) // listed, but never heard: not in the roster
        t.emit(.frame(Self.l2, try Self.presence(from: 7, msgId: 881, neighbours: [2])))
        #expect(await idle(m) { t.emittedFrames })
        #expect(!m.isSolePath(NodeID(7)))
    }

    /// A presence from a node that isn't a direct neighbour never makes
    /// another node look reachable around us.
    @Test func aNonNeighbourPresenceNeverReachesTheSolePathView() async throws {
        let (t, m) = await Self.coverageRig()
        #expect(m.isSolePath(NodeID(3)))
        // Node 7, heard via node 2 but not linked to us, lists node 3.
        t.emit(.frame(Self.l2, try Self.presence(from: 7, msgId: 885, neighbours: [3])))
        #expect(await idle(m) { t.emittedFrames })
        #expect(await m.currentRoster.contains { $0.nodeId == NodeID(7) })
        #expect(m.isSolePath(NodeID(3)))
        #expect(m.isSolePath(NodeID(7)))
    }

    /// Neighbours must learn quickly that we lost a link, or they would keep
    /// skipping that node on our behalf.
    @Test func linkDownSendsAPresenceWithoutThatNeighbour() async throws {
        let (t, m) = await Self.coverageRig()
        let before = t.sent.filter { Self.type(of: $0.frame) == .presence }.count
        t.emit(.linkDown(Self.l4))
        #expect(await idle(m) { t.emittedFrames })
        let presences = t.sent.filter { Self.type(of: $0.frame) == .presence }
        #expect(presences.count > before)
        let last = try #require(presences.last)
        let decoded = try Presence.decode(try Envelope.decode(last.frame).payload)
        #expect(Set(decoded.neighbours ?? []) == [NodeID(2), NodeID(3)])
    }

    @Test func relayNeverGoesBackToTheOriginator() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2"), l3 = LinkID("L3")
        #expect(await Self.up([l1, l2, l3], on: t, m))
        // L1's peer is node 9 itself...
        t.emit(.frame(l1, try Self.frame(.hello, msgId: 1, sender: 9, ttl: 1)))
        #expect(await eventually { await m.currentPeers.first { $0.link == l1 }?.nodeId == NodeID(9) })
        // ...so node 9's message relayed to us over L2 must not go back to it.
        t.emit(.frame(l2, try Self.frame(msgId: 500, sender: 9, ttl: 7)))

        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 500) == [l3])
    }

    @Test func relaySkipsEveryLinkACopyArrivedOn() async throws {
        let (t, m, _) = Self.scripted(relayDelay: .milliseconds(150))
        let l1 = LinkID("L1"), l2 = LinkID("L2"), l3 = LinkID("L3")
        #expect(await Self.up([l1, l2, l3], on: t, m))
        let frame = try Self.frame(msgId: 501, sender: 9)
        t.emit(.frame(l1, frame))
        t.emit(.frame(l2, frame)) // a duplicate during the relay wait: L2 already has it

        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 501) == [l3])
    }

    @Test func manyDuplicatesStillRelayToTheRemainingLink() async throws {
        let (t, m, rec) = Self.scripted(relayDelay: .milliseconds(150))
        let links = (1...4).map { LinkID("L\($0)") }
        #expect(await Self.up(links, on: t, m))
        let frame = try Self.frame(msgId: 502, sender: 9)
        t.emit(.frame(links[0], frame))
        t.emit(.frame(links[1], frame))
        t.emit(.frame(links[2], frame)) // second duplicate: no cancellation, only more links served

        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 502) == [links[3]]) // L4 is only reachable through us
        #expect(Self.received(await rec.events).count == 1) // still delivered locally once
    }

    @Test func oneDuplicateDoesNotCancelTheRelay() async throws {
        let (t, m, _) = Self.scripted(relayDelay: .milliseconds(150))
        let links = (1...4).map { LinkID("L\($0)") }
        #expect(await Self.up(links, on: t, m))
        let frame = try Self.frame(msgId: 503, sender: 9)
        t.emit(.frame(links[0], frame))
        t.emit(.frame(links[1], frame))

        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 503).sorted { $0.raw < $1.raw } == [links[2], links[3]])
    }

    @Test func ttlAboveDefaultIsCapped() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1, l2], on: t, m))
        t.emit(.frame(l1, try Self.frame(msgId: 504, sender: 9, ttl: 200)))
        t.emit(.frame(l1, try Self.frame(msgId: 505, sender: 9, ttl: 9)))

        #expect(await idle(m) { t.emittedFrames })
        let relayed = t.sent.filter { $0.link == l2 }.compactMap { try? Envelope.decode($0.frame) }
            .filter { $0.type == .preset }
        #expect(relayed.map(\.msgId).sorted() == [504, 505])
        #expect(relayed.allSatisfy { $0.ttl == Messenger.defaultTTL - 1 })
    }

    @Test func linkDroppedDuringRelayWaitIsSkipped() async throws {
        let (t, m, _) = Self.scripted(relayDelay: .milliseconds(150))
        let l1 = LinkID("L1"), l2 = LinkID("L2"), l3 = LinkID("L3")
        #expect(await Self.up([l1, l2, l3], on: t, m))
        t.emit(.frame(l1, try Self.frame(msgId: 506, sender: 9)))
        t.emit(.linkDown(l2))

        #expect(await idle(m) { t.emittedFrames })
        #expect(t.sent(msgId: 506) == [l3])
        #expect(await m.droppedFrames == 0)
    }

    @Test func broadcastSendsToAllLinksConcurrently() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1, l2], on: t, m))
        #expect(await idle(m) { t.emittedFrames })
        t.hold(l1) // a link stuck in backpressure must not stall the others
        let sending = Task { try await m.broadcast(.preset, payload: TextPreset.left.payload) }

        #expect(await eventually {
            t.sent.contains { $0.link == l2 && (try? Envelope.decode($0.frame))?.type == .preset }
        })
        t.release(l1)
        let result = try await sending.value
        #expect(result.attempted == 2 && result.delivered == 2)
    }

    @Test func relaySendsToAllLinksConcurrently() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2"), l3 = LinkID("L3")
        #expect(await Self.up([l1, l2, l3], on: t, m))
        #expect(await idle(m) { t.emittedFrames })
        t.hold(l1)
        t.emit(.frame(l3, try Self.frame(msgId: 507, sender: 9)))

        #expect(await eventually { t.sent(msgId: 507) == [l2] })
        t.release(l1)
        #expect(await idle(m) { t.emittedFrames })
        #expect(Set(t.sent(msgId: 507)) == [l1, l2])
    }

    @Test func linkUpsShareOneDelayedPresence() async throws {
        // The delay is held shut by the test, not by the clock: however slow
        // the machine, presence cannot go out before the hellos are checked.
        let delay = Duration.milliseconds(777)
        let gate = SleepGate(holding: delay)
        let (t, m, _) = Self.scripted(linkUpPresenceDelay: delay, sleep: { await gate.sleep($0) })
        let links = (1...3).map { LinkID("L\($0)") }
        #expect(await Self.up(links, on: t, m))

        // Hello is immediate, one per link...
        #expect(await eventually { t.sent.filter { Self.type(of: $0.frame) == .hello }.count == 3 })
        #expect(await eventually { gate.parked == 1 })
        #expect(!t.sent.contains { Self.type(of: $0.frame) == .presence })
        // ...presence comes once, later, for all three link-ups.
        gate.open()
        #expect(await idle(m) { t.emittedFrames })
        let presence = t.sent.filter { Self.type(of: $0.frame) == .presence }
        #expect(presence.count == 3)
        #expect(Set(presence.map(\.link)) == Set(links))
        #expect(Set(presence.compactMap { MeshSim.msgId(of: $0.frame) }).count == 1)
    }

    static func type(of frame: Data) -> MessageType? { try? Envelope.decode(frame).type }

    @Test func presenceTimerRunsUntilTheTransportStops() async throws {
        let interval = Duration.milliseconds(30)
        let t = ScriptedTransport()
        let m = Messenger(
            nodeId: NodeID(1), displayName: "Alice", transport: t,
            presenceInterval: interval, linkUpPresenceDelay: .zero, runsPresenceTimer: true
        )
        let runner = Task { await m.run() }
        #expect(await Self.up([LinkID("L1")], on: t, m))
        let presenceCount = { Set(t.sent.filter { Self.type(of: $0.frame) == .presence }
            .compactMap { MeshSim.msgId(of: $0.frame) }).count }
        // The link-up presence plus at least two timer ticks.
        #expect(await eventually { presenceCount() >= 3 })

        t.stop()
        await runner.value // run() returns once the transport stream ends, cancelling the timer
        try await Task.sleep(for: interval * 3) // let a tick that was mid-flight finish
        let afterStop = presenceCount()
        try await Task.sleep(for: interval * 5)
        #expect(presenceCount() == afterStop)
    }

    // MARK: - Hops and unknown types (scripted)

    static func hops(of node: UInt64, in m: Messenger) async -> Int? {
        await m.currentRoster.first { $0.nodeId == NodeID(node) }?.hops
    }

    @Test func directPeerIsOneHopWhateverTheRelayedTTL() async throws {
        let (t, m, _) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1, l2], on: t, m))
        t.emit(.frame(l1, try Self.frame(.hello, msgId: 1, sender: 9, ttl: 1)))
        #expect(await eventually { await m.currentPeers.first { $0.link == l1 }?.nodeId == NodeID(9) })
        // Node 9's message reaching us the long way round (4 hops).
        t.emit(.frame(l2, try Self.frame(msgId: 600, sender: 9, ttl: 5)))
        #expect(await idle(m) { t.emittedFrames })
        #expect(await Self.hops(of: 9, in: m) == 1)
    }

    @Test func duplicateOverAShorterPathLowersHops() async throws {
        let (t, m, _) = Self.scripted(relayDelay: .milliseconds(100))
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1, l2], on: t, m))
        t.emit(.frame(l1, try Self.frame(msgId: 601, sender: 7, ttl: 5))) // 4 hops, first
        t.emit(.frame(l2, try Self.frame(msgId: 601, sender: 7, ttl: 7))) // 2 hops, duplicate
        #expect(await idle(m) { t.emittedFrames })
        #expect(await Self.hops(of: 7, in: m) == 2)
    }

    /// A frame of a type this build doesn't know (from a newer build).
    static func unknownFrame(type: UInt8 = 9, msgId: UInt64, sender: UInt64, ttl: UInt8 = 8, timestampMillis: UInt64 = 1234) throws -> Data {
        try RawEnvelope(
            rawType: type, ttl: ttl, flags: 0, msgId: msgId, senderId: NodeID(sender),
            timestampMillis: timestampMillis, payload: Data([0xCA, 0xFE])
        ).encoded()
    }

    @Test func unknownTypesAreRelayedButNotDelivered() async throws {
        let (t, m, rec) = Self.scripted()
        let l1 = LinkID("L1"), l2 = LinkID("L2")
        #expect(await Self.up([l1, l2], on: t, m))
        let stamp = wallNowMillis()
        let frame = try Self.unknownFrame(msgId: 700, sender: 9, ttl: 6, timestampMillis: stamp)
        t.emit(.frame(l1, frame))
        t.emit(.frame(l1, frame)) // duplicate: deduplicated like any message

        #expect(await idle(m) { t.emittedFrames })
        let relayed = t.sent.filter { MeshSim.msgId(of: $0.frame) == 700 }
        #expect(relayed.map(\.link) == [l2])
        let raw = try #require(relayed.first.map { try Envelope.decodeHeader($0.frame) })
        #expect(raw.rawType == 9)
        #expect(raw.ttl == 5)
        #expect(raw.senderId == NodeID(9))
        #expect(raw.timestampMillis == stamp)
        #expect(raw.payload == Data([0xCA, 0xFE]))

        #expect(Self.received(await rec.events).isEmpty)
        #expect(await m.droppedFrames == 0)
        // Heard is heard: the sender shows in the roster (nameless until its presence).
        let entry = try #require(await m.currentRoster.first { $0.nodeId == NodeID(9) })
        #expect(entry.name == nil)
        #expect(entry.hops == 3)
    }
}
