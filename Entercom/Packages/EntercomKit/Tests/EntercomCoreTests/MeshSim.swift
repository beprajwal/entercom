import Foundation
@testable import EntercomCore

/// Monotonic seconds that move only when a test says so, so presence ticks
/// and signal age never depend on real time. `now` is read from Messenger's
/// actor and written by the test thread: guarded by `lock`, hence
/// `@unchecked Sendable`.
final class ManualClock: @unchecked Sendable {
    private let lock = NSLock()
    private var _now: TimeInterval = 0

    var now: TimeInterval { lock.withLock { _now } }

    /// Wall-clock milliseconds that move with `now`, from the real time the
    /// clock was made: what a messenger stamps and ages origin timestamps by.
    let wallBaseMillis = wallNowMillis()
    var wallMillis: UInt64 { wallBaseMillis + UInt64(now * 1000) }

    func advance(by seconds: TimeInterval) {
        lock.withLock { _now += seconds }
    }
}

/// The simulated air between nodes: an undirected set of links between node
/// numbers. All adjacency and every transport's stream are touched only
/// under `lock`, and link events are yielded under it too (yield never
/// blocks), so the `Transport` ordering contract — linkUp before frames, no
/// frame after linkDown — holds even when tests and messengers race.
/// Hence `@unchecked Sendable`.
///
/// `linkDelay` gives each directed link an airtime: a frame is delivered
/// that long after the previous frame on the same link was, so each link
/// stays FIFO while different links overlap. Waiting happens outside the
/// lock; a link that drops meanwhile loses the frame (`noSuchLink`).
final class SimRadio: @unchecked Sendable {
    /// One delivered frame, in global delivery order.
    struct Transmission: Sendable {
        let from: Int
        let to: Int
        let frame: Data
    }

    private let lock = NSLock()
    private let linkDelay: @Sendable (_ from: Int, _ to: Int) -> Duration
    private var tails: [Directed: Task<Void, Error>] = [:]
    private var inFlightLocked = 0
    private var transmissionsLocked: [Transmission] = []

    private struct Directed: Hashable { let from: Int, to: Int }

    init(linkDelay: @escaping @Sendable (_ from: Int, _ to: Int) -> Duration = { _, _ in .zero }) {
        self.linkDelay = linkDelay
    }

    /// Every frame delivered so far, across all links, in delivery order.
    var transmissions: [Transmission] { lock.withLock { transmissionsLocked } }

    /// Frames accepted by `send` but still waiting out their link delay.
    var inFlight: Int { lock.withLock { inFlightLocked } }
    /// Weak: each transport owns its radio, not the other way round, so a
    /// test holding only transports keeps the radio alive without a cycle.
    private var weakTransports: [Int: WeakTransport] = [:]
    private var links: Set<Pair> = []

    private struct WeakTransport { weak var value: SimTransport? }

    private struct Pair: Hashable {
        let low: Int, high: Int
        init(_ a: Int, _ b: Int) { (low, high) = (min(a, b), max(a, b)) }
        func other(than node: Int) -> Int { node == low ? high : low }
        func contains(_ node: Int) -> Bool { low == node || high == node }
    }

    static let capabilities = LinkCapabilities(maxFrameBytes: 1 << 20, approxKbps: 1_000, reliable: true)

    func makeTransport(node: Int) -> SimTransport {
        let transport = SimTransport(node: node, radio: self)
        lock.withLock { weakTransports[node] = WeakTransport(value: transport) }
        return transport
    }

    /// Raises a link between `a` and `b` on both nodes. No-op if already up
    /// or if either node has stopped.
    func connect(_ a: Int, _ b: Int) {
        lock.withLock {
            let pair = Pair(a, b)
            guard a != b, !links.contains(pair),
                  let ta = weakTransports[a]?.value, let tb = weakTransports[b]?.value, !ta.stopped, !tb.stopped else { return }
            links.insert(pair)
            // Node i is `NodeID(i)` in `MeshSim`, so links name their peer as a real radio would.
            ta.continuation.yield(.linkUp(LinkInfo(
                id: SimTransport.link(to: b), capabilities: Self.capabilities, peer: NodeID(UInt64(b))
            )))
            tb.continuation.yield(.linkUp(LinkInfo(
                id: SimTransport.link(to: a), capabilities: Self.capabilities, peer: NodeID(UInt64(a))
            )))
        }
    }

    /// Drops the link between `a` and `b` on both nodes.
    func disconnect(_ a: Int, _ b: Int) {
        lock.withLock { dropLocked(Pair(a, b)) }
    }

    /// Direct neighbours of `node`, ascending.
    func neighbours(of node: Int) -> [Int] {
        lock.withLock { links.filter { $0.contains(node) }.map { $0.other(than: node) }.sorted() }
    }

    fileprivate func send(_ frame: Data, from node: Int, to link: LinkID) async throws {
        guard let target = SimTransport.node(of: link) else { throw TransportError.noSuchLink }
        let delay = linkDelay(node, target)
        if delay == .zero {
            try lock.withLock { try deliverLocked(frame, from: node, to: target) }
            return
        }
        let flight: Task<Void, Error> = try lock.withLock {
            try checkLocked(from: node, to: target)
            let key = Directed(from: node, to: target)
            let previous = tails[key]
            inFlightLocked += 1
            let flight = Task {
                defer { self.lock.withLock { self.inFlightLocked -= 1 } }
                _ = await previous?.result
                try? await Task.sleep(for: delay)
                try self.lock.withLock { try self.deliverLocked(frame, from: node, to: target) }
            }
            tails[key] = flight
            return flight
        }
        try await flight.value
    }

    private func checkLocked(from node: Int, to target: Int) throws {
        guard let source = weakTransports[node]?.value, !source.stopped else { throw TransportError.stopped }
        guard links.contains(Pair(node, target)), weakTransports[target]?.value != nil else {
            throw TransportError.noSuchLink
        }
    }

    private func deliverLocked(_ frame: Data, from node: Int, to target: Int) throws {
        try checkLocked(from: node, to: target)
        guard let destination = weakTransports[target]?.value else { throw TransportError.noSuchLink }
        destination.receivedLocked.append(frame)
        transmissionsLocked.append(Transmission(from: node, to: target, frame: frame))
        destination.continuation.yield(.frame(SimTransport.link(to: node), frame))
    }

    fileprivate func stop(_ node: Int) {
        lock.withLock {
            guard let transport = weakTransports[node]?.value, !transport.stopped else { return }
            for pair in links where pair.contains(node) { dropLocked(pair) }
            transport.stopped = true
            transport.continuation.finish()
        }
    }

    fileprivate func receivedFrames(of node: Int) -> [Data] {
        lock.withLock { weakTransports[node]?.value?.receivedLocked ?? [] }
    }

    private func dropLocked(_ pair: Pair) {
        guard links.remove(pair) != nil else { return }
        weakTransports[pair.low]?.value?.continuation.yield(.linkDown(SimTransport.link(to: pair.high)))
        weakTransports[pair.high]?.value?.continuation.yield(.linkDown(SimTransport.link(to: pair.low)))
    }
}

/// One node's view of the simulated radio; holds any number of links.
/// Link IDs name the neighbour ("node-3"). Its mutable fields are owned by
/// `radio` and only touched under the radio's lock, hence `@unchecked Sendable`.
final class SimTransport: Transport, @unchecked Sendable {
    let node: Int
    let events: AsyncStream<TransportEvent>
    fileprivate let continuation: AsyncStream<TransportEvent>.Continuation
    private let radio: SimRadio
    fileprivate var stopped = false
    fileprivate var receivedLocked: [Data] = []

    fileprivate init(node: Int, radio: SimRadio) {
        self.node = node
        self.radio = radio
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
    }

    static func link(to node: Int) -> LinkID { LinkID("node-\(node)") }

    static func node(of link: LinkID) -> Int? {
        guard link.raw.hasPrefix("node-") else { return nil }
        return Int(link.raw.dropFirst("node-".count))
    }

    /// Every frame delivered to this node, in arrival order, including ones
    /// its Messenger later drops as duplicates.
    var receivedFrames: [Data] { radio.receivedFrames(of: node) }

    func start() {}
    func stop() { radio.stop(node) }

    func send(_ frame: Data, to link: LinkID) async throws {
        try await radio.send(frame, from: node, to: link)
    }
}

/// N real `Messenger`s on a simulated radio with a shared manual clock,
/// zero relay delay (unless given), a 20 ms link-up presence delay and the
/// automatic presence timer off.
/// Nodes are numbered from 1; node i has `NodeID(i)` and name "Ni".
final class MeshSim: Sendable {
    struct Node: Sendable {
        let number: Int
        let nodeId: NodeID
        let name: String
        let transport: SimTransport
        let messenger: Messenger
        let events: EventRecorder<MessengerEvent>
    }

    let clock = ManualClock()
    let radio: SimRadio
    let nodes: [Node]

    /// - Parameters:
    ///   - relayDelay: node number → its next relay wait.
    ///   - linkDelay: airtime of the directed link from → to.
    ///   - replayPacing: gap between replayed frames.
    ///   - ackWindow: how long each node gathers ACKs into one envelope.
    init(
        count: Int,
        relayDelay: @escaping @Sendable (_ node: Int) -> Duration = { _ in .zero },
        linkDelay: @escaping @Sendable (_ from: Int, _ to: Int) -> Duration = { _, _ in .zero },
        replayPacing: Duration = Messenger.defaultReplayPacing,
        ackWindow: Duration = .zero
    ) {
        let clock = clock
        let radio = SimRadio(linkDelay: linkDelay)
        self.radio = radio
        nodes = (1...count).map { i in
            let transport = radio.makeTransport(node: i)
            let messenger = Messenger(
                nodeId: NodeID(UInt64(i)), displayName: "N\(i)", transport: transport,
                monotonicSeconds: { clock.now },
                wallClockMillis: { clock.wallMillis },
                relayDelay: { relayDelay(i) },
                // Short link-up presence delay and no real timer: tests drive ticks themselves.
                linkUpPresenceDelay: .milliseconds(20), runsPresenceTimer: false,
                replayPacing: replayPacing, ackWindow: ackWindow, ackJitter: { .zero }
            )
            return Node(
                number: i, nodeId: NodeID(UInt64(i)), name: "N\(i)",
                transport: transport, messenger: messenger, events: EventRecorder(messenger.events)
            )
        }
        for node in nodes {
            Task { await node.messenger.run() }
        }
    }

    subscript(_ number: Int) -> Node { nodes[number - 1] }

    func connect(_ a: Int, _ b: Int) { radio.connect(a, b) }
    func disconnect(_ a: Int, _ b: Int) { radio.disconnect(a, b) }
    func advance(by seconds: TimeInterval) { clock.advance(by: seconds) }

    /// Waits until every messenger's link list matches the radio's
    /// adjacency, so a broadcast reaches all current neighbours.
    func settle() async -> Bool {
        await eventually {
            for node in nodes {
                let peers = await node.messenger.currentPeers.compactMap { SimTransport.node(of: $0.link) }.sorted()
                if peers != radio.neighbours(of: node.number) { return false }
            }
            return true
        }
    }

    /// Waits until the whole mesh is quiet: no frame in flight, every
    /// messenger has handled every frame its radio delivered and has no
    /// relay, hello or presence pending — and that holds over two polls in a
    /// row. Used before asserting that something did *not* happen.
    func idle() async -> Bool {
        var quietPolls = 0
        for _ in 0..<300 {
            if await isQuiet() {
                quietPolls += 1
                if quietPolls >= 2 { return true }
            } else {
                quietPolls = 0
            }
            try? await Task.sleep(for: .milliseconds(10))
        }
        return false
    }

    private func isQuiet() async -> Bool {
        guard radio.inFlight == 0 else { return false }
        for node in nodes {
            let handled = await node.messenger.framesHandled
            let pending = await node.messenger.pendingTasks
            if pending > 0 || handled != node.transport.receivedFrames.count { return false }
        }
        return true
    }

    /// Every delivered frame carrying `msgId`.
    func transmissions(of msgId: UInt64) -> [SimRadio.Transmission] {
        radio.transmissions.filter { Self.msgId(of: $0.frame) == msgId }
    }

    /// The msgId field of a frame's header (bytes 4–11, big-endian), without
    /// decoding the rest.
    static func msgId(of frame: Data) -> UInt64? {
        guard frame.count >= Envelope.headerSize else { return nil }
        let bytes = [UInt8](frame[frame.startIndex + 4 ..< frame.startIndex + 12])
        return bytes.reduce(0) { $0 << 8 | UInt64($1) }
    }

    /// Stops every transport so the messengers' `run()` loops end.
    func shutdown() {
        for node in nodes { node.transport.stop() }
    }

    /// 1 – 2 – … – n
    static func line(_ n: Int) -> MeshSim {
        let sim = MeshSim(count: n)
        sim.connectLine()
        return sim
    }

    /// A line closed back on itself: n – 1.
    static func ring(_ n: Int) -> MeshSim {
        let sim = line(n)
        if n > 2 { sim.connect(n, 1) }
        return sim
    }

    func connectLine() {
        for i in 1..<max(nodes.count, 1) { connect(i, i + 1) }
    }

    func connectRing() {
        connectLine()
        if nodes.count > 2 { connect(nodes.count, 1) }
    }

    /// Every node linked to every other.
    func connectFullMesh() {
        let n = nodes.count
        guard n > 1 else { return }
        for a in 1..<n {
            for b in (a + 1)...n { connect(a, b) }
        }
    }

    /// Fewest hops from `source` to every node, by BFS over the radio's links.
    func shortestHops(from source: Int) -> [Int: Int] {
        var distance = [source: 0], queue = [source]
        while !queue.isEmpty {
            let node = queue.removeFirst()
            for next in radio.neighbours(of: node) where distance[next] == nil {
                distance[next] = distance[node]! + 1
                queue.append(next)
            }
        }
        return distance
    }

    /// Node 1 as the hub, linked to every other node.
    static func star(_ n: Int) -> MeshSim {
        let sim = MeshSim(count: n)
        for i in stride(from: 2, through: n, by: 1) { sim.connect(1, i) }
        return sim
    }
}

/// The real wall clock in milliseconds: a fresh origin timestamp for frames
/// a test makes by hand.
func wallNowMillis() -> UInt64 { UInt64(Date().timeIntervalSince1970 * 1000) }

/// Polls `condition` every 10 ms until it holds or 2 s pass — for state that
/// settles asynchronously across nodes, without sleeping a fixed time.
func eventually(_ condition: () async -> Bool) async -> Bool {
    for _ in 0..<200 {
        if await condition() { return true }
        try? await Task.sleep(for: .milliseconds(10))
    }
    return await condition()
}
