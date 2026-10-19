import CryptoKit
import EntercomLoop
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

/// Virtual time for the simulator: every relay wait, ACK window, replay gap
/// and link airtime is an entry here instead of a real sleep, and a driver
/// (`MeshSim`) fires the earliest entry only once the whole mesh is quiet —
/// every unfinished messenger task parked here, every transport event
/// handled. So the order things happen in depends only on the delays, never
/// on how busy the machine is. Ties fire by `tag` (node number), then in
/// the order they were scheduled.
///
/// Mutable state only under `lock`, hence `@unchecked Sendable`.
final class VirtualScheduler: @unchecked Sendable {
    private enum Action {
        case resume(CheckedContinuation<Void, Never>)
        case run(@Sendable () -> Void)
    }

    private struct Entry {
        let deadline: Duration
        let tag: Int
        let seq: UInt64
        let action: Action
        func precedes(_ other: Entry) -> Bool {
            (deadline, tag, seq) < (other.deadline, other.tag, other.seq)
        }
    }

    private let lock = NSLock()
    private var _now: Duration = .zero
    private var entries: [Entry] = []
    private var nextSeq: UInt64 = 0
    private var parkedTasks = 0
    private var activeTasks = 0
    private var holds = 0
    /// Entries popped by `fireNext` whose action hasn't been carried out yet.
    private var firing = 0
    private var _epoch: UInt64 = 0
    private var fired = 0
    private var closed = false
    private var idleDriver: CheckedContinuation<Void, Never>?

    /// Virtual time since the simulation began.
    var now: Duration { lock.withLock { _now } }
    /// Tasks currently suspended in `sleep`.
    var parked: Int { lock.withLock { parkedTasks } }
    /// Entries waiting to fire (sleeping tasks and scheduled work), or
    /// being fired right now: between popping an entry and carrying it out
    /// the mesh may look idle, but isn't.
    var pending: Int { lock.withLock { entries.count + firing } }
    /// Entries fired so far.
    var firedCount: Int { lock.withLock { fired } }
    /// Tasks started by `spawn(at:)` that haven't finished.
    var active: Int { lock.withLock { activeTasks } }
    /// Bumped by every `hold`/`release`: a quiet check made before one of
    /// them is stale, and `fireNext(ifEpoch:)` refuses to act on it.
    var epoch: UInt64 { lock.withLock { _epoch } }

    /// Stops time while a test changes the mesh from outside (e.g. raises
    /// several links), so nothing fires half-way through. Pair with `release`.
    func hold() { lock.withLock { holds += 1; _epoch += 1 } }

    func release() { lock.withLock { holds -= 1; _epoch += 1 } }

    /// Suspends the calling task for `duration` of virtual time.
    func sleep(for duration: Duration, tag: Int) async {
        await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
            let resumeNow = lock.withLock { () -> Bool in
                guard !closed else { return true }
                parkedTasks += 1
                addLocked(at: _now + duration, tag: tag, .resume(c))
                return false
            }
            if resumeNow { c.resume() }
        }
    }

    /// Runs `work` (on the driver, synchronously) at virtual time `deadline`
    /// (or now, if that has passed: `hold` while scheduling several).
    func schedule(at deadline: Duration, tag: Int, _ work: @escaping @Sendable () -> Void) {
        lock.withLock {
            guard !closed else { return }
            addLocked(at: deadline, tag: tag, .run(work))
        }
    }

    /// Starts `work` as a task at virtual time `deadline` — e.g. a test's
    /// own broadcast. It counts as busy until it finishes, so the driver
    /// doesn't move time on while it runs.
    func spawn(at deadline: Duration, tag: Int, _ work: @escaping @Sendable () async -> Void) {
        schedule(at: deadline, tag: tag) { [self] in
            lock.withLock { activeTasks += 1 }
            Task {
                await work()
                self.lock.withLock { self.activeTasks -= 1 }
            }
        }
    }

    private func addLocked(at deadline: Duration, tag: Int, _ action: Action) {
        nextSeq += 1
        entries.append(Entry(deadline: max(deadline, _now), tag: tag, seq: nextSeq, action: action))
        let driver = idleDriver
        idleDriver = nil
        driver?.resume()
    }

    /// Fires the earliest entry, moving `now` to its deadline. Returns false
    /// when there is none.
    @discardableResult
    func fireNext(ifEpoch expected: UInt64? = nil) -> Bool {
        let action: Action? = lock.withLock {
            guard holds == 0, expected.map({ $0 == _epoch }) ?? true else { return nil }
            guard let index = entries.indices.min(by: { entries[$0].precedes(entries[$1]) }) else { return nil }
            let entry = entries.remove(at: index)
            _now = entry.deadline
            fired += 1
            firing += 1
            if case .resume = entry.action { parkedTasks -= 1 }
            return entry.action
        }
        switch action {
        case .resume(let c)?: c.resume()
        case .run(let work)?: work()
        case nil: return false
        }
        // A resumed task is counted by its messenger from here on; a run
        // closure has done its work (`spawn` has counted its task).
        lock.withLock { firing -= 1 }
        return true
    }

    /// Returns once there is an entry to fire (or the scheduler is closed).
    func waitForEntries() async {
        await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
            let ready = lock.withLock { () -> Bool in
                if !entries.isEmpty || closed { return true }
                idleDriver?.resume()
                idleDriver = c
                return false
            }
            if ready { c.resume() }
        }
    }

    /// Stops for good: every sleeping task is woken (so none leaks), later
    /// sleeps return at once and scheduled work is dropped.
    func close() {
        let (sleepers, driver) = lock.withLock { () -> ([CheckedContinuation<Void, Never>], CheckedContinuation<Void, Never>?) in
            closed = true
            let sleepers = entries.compactMap { entry -> CheckedContinuation<Void, Never>? in
                if case .resume(let c) = entry.action { c } else { nil }
            }
            entries.removeAll()
            parkedTasks = 0
            defer { idleDriver = nil }
            return (sleepers, idleDriver)
        }
        for c in sleepers { c.resume() }
        driver?.resume()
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
/// stays FIFO while different links overlap. With a `VirtualScheduler` the
/// delivery is an entry on virtual time and `send` returns as soon as the
/// frame is on the air (a link that drops meanwhile loses it silently);
/// without one, the sender waits outside the lock and a link that drops
/// meanwhile loses the frame (`noSuchLink`).
final class SimRadio: @unchecked Sendable {
    /// One delivered frame, in global delivery order.
    struct Transmission: Sendable {
        let from: Int
        let to: Int
        let frame: Data
    }

    private let lock = NSLock()
    private let linkDelay: @Sendable (_ from: Int, _ to: Int) -> Duration
    private let scheduler: VirtualScheduler?
    private var tails: [Directed: Task<Void, Error>] = [:]
    /// Virtual mode: when the last frame on each directed link lands.
    private var tailDeadlines: [Directed: Duration] = [:]
    private var eventsYieldedLocked = 0
    private var inFlightLocked = 0
    private var transmissionsLocked: [Transmission] = []
    private var dropFilter: (@Sendable (_ from: Int, _ to: Int, _ frame: Data) -> Bool)?

    private struct Directed: Hashable { let from: Int, to: Int }

    /// Frames for which `filter` returns true are lost on the air (never
    /// delivered, not counted as transmissions) — a radio dropping the first
    /// frames of a fresh link, say.
    func dropFrames(where filter: @escaping @Sendable (_ from: Int, _ to: Int, _ frame: Data) -> Bool) {
        lock.withLock { dropFilter = filter }
    }

    init(
        linkDelay: @escaping @Sendable (_ from: Int, _ to: Int) -> Duration = { _, _ in .zero },
        scheduler: VirtualScheduler? = nil
    ) {
        self.linkDelay = linkDelay
        self.scheduler = scheduler
    }

    /// Transport events (link changes and frames) handed to nodes so far.
    var eventsYielded: Int { lock.withLock { eventsYieldedLocked } }

    private func yieldLocked(_ event: TransportEvent, to transport: SimTransport?) {
        guard let transport else { return }
        eventsYieldedLocked += 1
        transport.continuation.yield(event)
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
            yieldLocked(.linkUp(LinkInfo(
                id: SimTransport.link(to: b), capabilities: Self.capabilities, peer: NodeID(UInt64(b))
            )), to: ta)
            yieldLocked(.linkUp(LinkInfo(
                id: SimTransport.link(to: a), capabilities: Self.capabilities, peer: NodeID(UInt64(a))
            )), to: tb)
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
        if let scheduler {
            try lock.withLock {
                try checkLocked(from: node, to: target)
                let key = Directed(from: node, to: target)
                let lands = max(scheduler.now + delay, tailDeadlines[key] ?? .zero)
                tailDeadlines[key] = lands
                inFlightLocked += 1
                scheduler.schedule(at: lands, tag: 10_000 + node * 100 + target) {
                    self.lock.withLock {
                        self.inFlightLocked -= 1
                        try? self.deliverLocked(frame, from: node, to: target)
                    }
                }
            }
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
        if let dropFilter, dropFilter(node, target, frame) { return }
        destination.receivedLocked.append(frame)
        transmissionsLocked.append(Transmission(from: node, to: target, frame: frame))
        yieldLocked(.frame(SimTransport.link(to: node), frame), to: destination)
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
        yieldLocked(.linkDown(SimTransport.link(to: pair.high)), to: weakTransports[pair.low]?.value)
        yieldLocked(.linkDown(SimTransport.link(to: pair.low)), to: weakTransports[pair.high]?.value)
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
///
/// All waits (relay, link-up presence, ACK window, replay pacing, link
/// airtime) run on a `VirtualScheduler`, advanced by a driver task that
/// fires the next wait only once the mesh is quiet (`isQuiet`). Outcomes
/// then depend on the delays alone, not on machine load: staggered or
/// seeded delays give the same transmissions on every run. Zero delays
/// don't wait at all, so those paths still race as before.
/// Nodes are numbered from 1; node i has `NodeID(i)` and name "Ni".
///
/// Sealed by default (M3): every node is in one loop and seals every payload
/// with the real `LoopCipher`, so the relay, reliable and property tests all
/// run on sealed traffic. `sealer` gives nodes other loops, or none.
final class MeshSim: Sendable {
    /// The loop every node is in unless a test says otherwise.
    static let loopKey = SymmetricKey(data: Data(repeating: 0x5E, count: 32))
    static let loopSealer = LoopCipher(key: loopKey)

    struct Node: Sendable {
        let number: Int
        let nodeId: NodeID
        let name: String
        let transport: SimTransport
        let messenger: Messenger
        let events: EventRecorder<MessengerEvent>
    }

    let clock = ManualClock()
    let scheduler = VirtualScheduler()
    let radio: SimRadio
    let nodes: [Node]
    private let driver: Task<Void, Never>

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
        ackWindow: Duration = .zero,
        sealer: @escaping @Sendable (_ node: Int) -> (any PayloadSealer)? = { _ in MeshSim.loopSealer }
    ) {
        let clock = clock
        let scheduler = scheduler
        let radio = SimRadio(linkDelay: linkDelay, scheduler: scheduler)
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
                replayPacing: replayPacing, ackWindow: ackWindow, ackJitter: { .zero },
                sleep: { await scheduler.sleep(for: $0, tag: i) },
                sealer: sealer(i)
            )
            return Node(
                number: i, nodeId: NodeID(UInt64(i)), name: "N\(i)",
                transport: transport, messenger: messenger, events: EventRecorder(messenger.events)
            )
        }
        for node in nodes {
            Task { await node.messenger.run() }
        }
        let nodes = nodes
        driver = Task.detached {
            while !Task.isCancelled {
                guard scheduler.pending > 0 else {
                    await scheduler.waitForEntries()
                    continue
                }
                let epoch = scheduler.epoch
                if await Self.isQuiet(nodes, radio: radio, scheduler: scheduler), scheduler.fireNext(ifEpoch: epoch) {
                    continue
                } else {
                    await Task.yield()
                }
            }
        }
    }

    /// One look at the activity counters.
    private struct Snapshot: Equatable {
        var parked = 0, pending = 0, active = 0, eventsYielded = 0, eventsHandled = 0, fired = 0
    }

    private static func snapshot(_ nodes: [Node], radio: SimRadio, scheduler: VirtualScheduler) async -> Snapshot {
        var s = Snapshot()
        // Parked first: a task parking after this read shows up only in
        // `pending`, so a race can only make the mesh look busy, never quiet.
        s.parked = scheduler.parked
        s.fired = scheduler.firedCount
        s.active = scheduler.active
        for node in nodes {
            s.pending += await node.messenger.pendingTasks
            s.eventsHandled += await node.messenger.eventsHandled
        }
        s.eventsYielded = radio.eventsYielded
        return s
    }

    /// Nothing can happen until the next virtual wait ends: every messenger
    /// has taken every event its radio delivered, and every task it has
    /// running is parked on the scheduler — the same over two looks.
    private static func isQuiet(_ nodes: [Node], radio: SimRadio, scheduler: VirtualScheduler) async -> Bool {
        let first = await snapshot(nodes, radio: radio, scheduler: scheduler)
        guard first.pending + first.active == first.parked, first.eventsHandled == first.eventsYielded else { return false }
        await Task.yield()
        return await snapshot(nodes, radio: radio, scheduler: scheduler) == first
    }

    /// Per-node seeded random relay delays within `Messenger.relayDelayRange`:
    /// the same draws on every run.
    static func seededRelayDelays(seed: UInt64, in range: ClosedRange<Int> = 20...150) -> @Sendable (Int) -> Duration {
        let rngs = SeededDraws(seed: seed)
        return { node in .milliseconds(rngs.next(node: node, in: range)) }
    }

    subscript(_ number: Int) -> Node { nodes[number - 1] }

    func connect(_ a: Int, _ b: Int) { link([(a, b)]) }
    func disconnect(_ a: Int, _ b: Int) {
        scheduler.hold()
        radio.disconnect(a, b)
        scheduler.release()
    }

    /// Raises all `pairs` at one instant of virtual time.
    func link(_ pairs: [(Int, Int)]) {
        scheduler.hold()
        for (a, b) in pairs { radio.connect(a, b) }
        scheduler.release()
    }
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

    /// Waits until the whole mesh is quiet with nothing left on the virtual
    /// clock: no frame in flight, every messenger has handled every event
    /// its radio delivered and has no task pending — and that holds over two
    /// polls in a row. Used before asserting that something did *not* happen.
    func idle() async -> Bool {
        var quietPolls = 0
        for _ in 0..<5000 {
            if await isIdleNow() {
                quietPolls += 1
                if quietPolls >= 2 { return true }
            } else {
                quietPolls = 0
            }
            try? await Task.sleep(for: .milliseconds(2))
        }
        return false
    }

    private func isIdleNow() async -> Bool {
        guard radio.inFlight == 0, scheduler.pending == 0, scheduler.active == 0 else { return false }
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

    /// A frame from the air with its payload opened (with the default loop's
    /// key; a plaintext frame as is), or nil if it doesn't decode or open.
    static func opened(_ frame: Data) -> Envelope? {
        guard var raw = try? Envelope.decodeHeader(frame) else { return nil }
        if let plain = try? loopSealer.open(raw.payload, header32: frame.prefix(Envelope.headerSize), now: Date()) {
            raw.payload = plain
        }
        return Envelope(raw)
    }

    /// The msgId field of a frame's header (bytes 4–11, big-endian), without
    /// decoding the rest.
    static func msgId(of frame: Data) -> UInt64? {
        guard frame.count >= Envelope.headerSize else { return nil }
        let bytes = [UInt8](frame[frame.startIndex + 4 ..< frame.startIndex + 12])
        return bytes.reduce(0) { $0 << 8 | UInt64($1) }
    }

    /// Stops every transport so the messengers' `run()` loops end, and the
    /// virtual clock (waking anything still asleep on it).
    func shutdown() {
        for node in nodes { node.transport.stop() }
        driver.cancel()
        scheduler.close()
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
        link((1..<max(nodes.count, 1)).map { ($0, $0 + 1) })
    }

    func connectRing() {
        link((1..<max(nodes.count, 1)).map { ($0, $0 + 1) } + (nodes.count > 2 ? [(nodes.count, 1)] : []))
    }

    /// Every node linked to every other.
    func connectFullMesh() {
        let n = nodes.count
        guard n > 1 else { return }
        link((1..<n).flatMap { a in ((a + 1)...n).map { (a, $0) } })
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

/// One seeded generator per node, so each node's draws don't depend on how
/// other nodes' draws interleave with it. Guarded by `lock`, hence
/// `@unchecked Sendable`.
final class SeededDraws: @unchecked Sendable {
    private let lock = NSLock()
    private let seed: UInt64
    private var generators: [Int: SplitMix64] = [:]

    init(seed: UInt64) { self.seed = seed }

    func next(node: Int, in range: ClosedRange<Int>) -> Int {
        lock.withLock {
            var g = generators[node] ?? SplitMix64(seed: seed &* 1_000_003 &+ UInt64(node))
            defer { generators[node] = g }
            return Int.random(in: range, using: &g)
        }
    }
}

/// Small seedable generator so random runs repeat exactly.
struct SplitMix64: RandomNumberGenerator {
    private var state: UInt64
    init(seed: UInt64) { state = seed }
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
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

/// The RIDE keys as text presets, for tests that just need some preset.
extension TextPreset {
    static let stopping = TextPreset(label: "STOPPING", urgent: false)
    static let hazard = TextPreset(label: "HAZARD", urgent: true)
    static let regroup = TextPreset(label: "REGROUP", urgent: false)
    static let puncture = TextPreset(label: "PUNCTURE", urgent: false)
    static let left = TextPreset(label: "LEFT", urgent: false)
    static let right = TextPreset(label: "RIGHT", urgent: false)
}
