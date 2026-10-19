import Foundation

/// A neighbour as the message layer sees it. `nodeId`/`name` stay nil until
/// that peer's hello arrives.
public struct Peer: Sendable, Equatable {
    public var link: LinkID
    public var nodeId: NodeID?
    public var name: String?

    public init(link: LinkID, nodeId: NodeID? = nil, name: String? = nil) {
        self.link = link
        self.nodeId = nodeId
        self.name = name
    }
}

public enum MessengerEvent: Sendable, Equatable {
    /// Full current peer list (direct links only), in link-up order.
    case peersChanged([Peer])
    /// A voice clip or preset, deduplicated. `from` is the direct link it
    /// arrived on — for a relayed message that is the relay, not the
    /// originator; `envelope.senderId` names the originator.
    case received(Envelope, from: Peer)
    /// Everyone heard across the mesh, nearest first. Emitted when
    /// membership, a name, hops or a signal-age segment count changes — not
    /// on every refresh of `lastHeard`.
    case rosterChanged([RosterEntry])
}

public struct BroadcastResult: Sendable, Equatable {
    public var attempted: Int
    public var delivered: Int
}

/// Flood-relay message layer: sends to every live link, deduplicates
/// inbound, exchanges link-local hellos, relays everything else while `ttl`
/// lasts, floods presence, keeps the roster, and hands typed messages up.
///
/// **Relay rule.** A new message (not a hello) with `ttl > 1` is relayed at
/// most once, with `ttl − 1`, after a random wait in `relayDelayRange`:
/// - every copy that arrives is remembered with its link (duplicates too),
///   and no link a copy came in on is sent to — that neighbour has it;
/// - the link to the originator itself (a direct peer with that node ID) is
///   never sent to;
/// - *counter-based suppression*: if `suppressionThreshold` duplicates
///   arrive during the wait, the relay is cancelled — neighbours have
///   evidently covered the area already.
///
/// Why: plain "forward once to every other link" makes a fully connected
/// group of N send (N−1)² copies of every message (25 for six riders), all
/// on the same air. With the rules above a dense group sends a handful,
/// while sparse chains — where nobody hears duplicates — still relay
/// everything.
///
/// **Forward compatibility.** Frames are decoded header-first, so a message
/// type from a newer build is still deduplicated, refreshes its sender in
/// the roster and is relayed by the same rule — it just isn't delivered.
///
/// **Ordering.** Relays wait independently random delays, and different
/// paths have different lengths, so two messages from the same sender may
/// arrive in a different order than they were sent. Nothing reorders them.
///
/// Sends to several links (broadcast or relay) go out concurrently; each
/// transport keeps its own per-link FIFO order. All delivery is best-effort:
/// no ACKs, no retries.
public actor Messenger {
    /// TTL on our own broadcasts; also the radius of the mesh in hops.
    public static let defaultTTL: UInt8 = 8
    /// How often presence is flooded (and the roster swept) by `run()`.
    public static let presenceInterval: Duration = .seconds(10)
    /// Bounds of the random wait before relaying a new message.
    public static let relayDelayRange: ClosedRange<Duration> = .milliseconds(20) ... .milliseconds(150)
    /// Duplicates heard during the relay wait that cancel the relay.
    public static let defaultSuppressionThreshold = 2
    /// Wait between a link coming up and the (single, coalesced) presence it triggers.
    public static let defaultLinkUpPresenceDelay: Duration = .milliseconds(1500)

    /// A uniformly random delay within `relayDelayRange`, at millisecond resolution.
    public static func randomRelayDelay() -> Duration {
        let low = relayDelayRange.lowerBound.components, high = relayDelayRange.upperBound.components
        let lowMs = Int(low.seconds) * 1000 + Int(low.attoseconds / 1_000_000_000_000_000)
        let highMs = Int(high.seconds) * 1000 + Int(high.attoseconds / 1_000_000_000_000_000)
        return .milliseconds(Int.random(in: lowMs...highMs))
    }

    /// Hops an envelope has travelled, from its remaining `ttl`: 1 = direct
    /// neighbour. Clamped to 1…`defaultTTL` for out-of-range ttls from
    /// foreign or older builds.
    public static func hops(ttl: UInt8) -> Int {
        let ttl = Int(ttl), maxTTL = Int(defaultTTL)
        return min(max(maxTTL - ttl + 1, 1), maxTTL)
    }

    public nonisolated let nodeId: NodeID
    public nonisolated let events: AsyncStream<MessengerEvent>
    private let continuation: AsyncStream<MessengerEvent>.Continuation

    private let transport: Transport
    private let displayName: String
    private let monotonicSeconds: @Sendable () -> TimeInterval
    private let wallClockMillis: @Sendable () -> UInt64
    private let relayDelay: @Sendable () -> Duration
    private let suppressionThreshold: Int
    private let presencePeriod: Duration
    private let linkUpPresenceDelay: Duration
    private let runsPresenceTimer: Bool

    private var peers: [LinkID: Peer] = [:]
    private var order: [LinkID] = []
    private var dedup = DedupCache()
    /// Links each recent message arrived on, so relays skip them.
    private var arrivals = ArrivalLinks()
    /// Relays waiting out their delay: msgId → duplicates heard meanwhile.
    private var pendingRelays: [UInt64: Int] = [:]
    /// A link-up presence is scheduled; further link-ups share it.
    private var linkUpPresencePending = false
    private var roster: Roster
    /// What the last `rosterChanged` showed, to suppress no-op events.
    private var publishedRoster: [RosterSignature] = []
    /// Set by the first `run()`: `transport.events` is single-consumer, so a
    /// second concurrent iteration would split events between two loops.
    private var running = false

    /// Frames dropped for failing envelope or payload decoding.
    public private(set) var droppedFrames = 0
    /// Frames taken off the transport so far. Lets tests tell when a node has
    /// caught up with everything its radio delivered.
    private(set) var framesHandled = 0
    /// Relay, hello and presence tasks spawned but not yet finished. Lets
    /// tests wait for a node to go quiet without sleeping a fixed time.
    private(set) var pendingTasks = 0

    /// - Parameters:
    ///   - monotonicSeconds: clock for dedup ageing and the roster's signal age.
    ///   - relayDelay: wait before each relay; `randomRelayDelay()` by default.
    ///   - suppressionThreshold: duplicates heard during that wait that cancel
    ///     the relay.
    ///   - presenceInterval: period of the presence timer `run()` drives.
    ///   - linkUpPresenceDelay: how long after a link comes up the coalesced
    ///     presence goes out.
    ///   - runsPresenceTimer: whether `run()` floods presence every
    ///     `presenceInterval`. Tests turn it off and call `tickPresence()`.
    public init(
        nodeId: NodeID,
        displayName: String,
        transport: Transport,
        monotonicSeconds: @escaping @Sendable () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        wallClockMillis: @escaping @Sendable () -> UInt64 = { UInt64(Date().timeIntervalSince1970 * 1000) },
        relayDelay: @escaping @Sendable () -> Duration = { Messenger.randomRelayDelay() },
        suppressionThreshold: Int = Messenger.defaultSuppressionThreshold,
        presenceInterval: Duration = Messenger.presenceInterval,
        linkUpPresenceDelay: Duration = Messenger.defaultLinkUpPresenceDelay,
        runsPresenceTimer: Bool = true
    ) {
        self.nodeId = nodeId
        self.displayName = displayName
        self.transport = transport
        self.monotonicSeconds = monotonicSeconds
        self.wallClockMillis = wallClockMillis
        self.relayDelay = relayDelay
        self.suppressionThreshold = suppressionThreshold
        self.presencePeriod = presenceInterval
        self.linkUpPresenceDelay = linkUpPresenceDelay
        self.runsPresenceTimer = runsPresenceTimer
        roster = Roster(localNode: nodeId)
        (events, continuation) = AsyncStream.makeStream(of: MessengerEvent.self)
    }

    /// Consumes transport events until the transport stops, then finishes
    /// `events`. Also drives the presence timer for exactly that long. Call
    /// once, from a long-lived Task.
    public func run() async {
        guard !running else { return }
        running = true
        let timer: Task<Void, Never>? = runsPresenceTimer ? Task {
            while true {
                do { try await Task.sleep(for: self.presencePeriod) } catch { return } // cancelled
                await self.tickPresence()
            }
        } : nil
        for await event in transport.events {
            await handle(event)
        }
        timer?.cancel()
        continuation.finish()
    }

    public var currentPeers: [Peer] { order.compactMap { peers[$0] } }

    /// The roster as of now (same content `rosterChanged` would carry).
    public var currentRoster: [RosterEntry] { roster.entries(now: monotonicSeconds()) }

    /// One presence period: sweeps the roster (publishing ageing bars and
    /// losses), then floods our presence. `run()` calls it every
    /// `presenceInterval`; tests call it directly.
    public func tickPresence() async {
        roster.sweep(now: monotonicSeconds())
        publishRosterIfChanged()
        await broadcastPresence()
    }

    /// Sends one message, with `defaultTTL`, to every live link.
    @discardableResult
    public func broadcast(_ type: MessageType, payload: Data) async throws -> BroadcastResult {
        let envelope = Envelope(
            type: type, ttl: Self.defaultTTL, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
            timestampMillis: wallClockMillis(), payload: payload
        )
        let frame = try envelope.encoded()
        _ = dedup.insertIfNew(envelope.msgId, now: monotonicSeconds())

        let targets = order
        // Best-effort tier: a failed link is reported via the count, never retried.
        let delivered = await send(frame, to: targets)
        return BroadcastResult(attempted: targets.count, delivered: delivered)
    }

    /// Sends `frame` to every link in `links` at once, so one link's
    /// backpressure doesn't hold up the rest. Returns how many succeeded.
    private func send(_ frame: Data, to links: [LinkID]) async -> Int {
        let transport = transport
        return await withTaskGroup(of: Bool.self) { group in
            for link in links {
                group.addTask { (try? await transport.send(frame, to: link)) != nil }
            }
            var delivered = 0
            for await ok in group where ok { delivered += 1 }
            return delivered
        }
    }

    // MARK: - Inbound

    private func handle(_ event: TransportEvent) async {
        switch event {
        case .linkUp(let info):
            if peers[info.id] == nil { order.append(info.id) }
            peers[info.id] = Peer(link: info.id)
            publishPeers()
            // Fire-and-forget: awaiting it inline would stall every inbound
            // frame (on all links) behind this link's BLE backpressure.
            pendingTasks += 1
            Task {
                await self.sendHello(to: info.id)
                self.taskFinished()
            }
            scheduleLinkUpPresence()
        case .linkDown(let id):
            guard peers.removeValue(forKey: id) != nil else { return }
            order.removeAll { $0 == id }
            publishPeers()
        case .frame(let link, let data):
            framesHandled += 1
            receive(data, on: link)
        }
    }

    private func receive(_ data: Data, on link: LinkID) {
        // Header-only decode, so types added by newer builds still relay.
        guard let raw = try? Envelope.decodeHeader(data) else {
            droppedFrames += 1
            return
        }
        // A frame on a link that isn't up (e.g. one racing a linkDown) is
        // ignored before the dedup insert, so it can't suppress a later valid
        // copy, and isn't counted as a decode failure.
        guard peers[link] != nil else { return }
        guard raw.senderId != nodeId else { return }
        let now = monotonicSeconds()
        let hops = hops(of: raw)
        // Every copy, duplicates included, marks its link as already served.
        arrivals.record(raw.msgId, on: link, now: now)
        // Dedup is also what stops relay loops: each node relays a msgId once.
        guard dedup.insertIfNew(raw.msgId, now: now) else {
            pendingRelays[raw.msgId]? += 1
            // A duplicate may have come a shorter way; the roster keeps the minimum.
            roster.heard(node: raw.senderId, name: nil, hops: hops, at: now)
            publishRosterIfChanged()
            return
        }

        guard let envelope = Envelope(raw) else {
            // A type from a newer build: heard and relayed, never delivered,
            // and not a decode failure.
            roster.heard(node: raw.senderId, name: nil, hops: hops, at: now)
            publishRosterIfChanged()
            relay(raw)
            return
        }

        switch envelope.type {
        case .hello:
            guard let name = try? Hello.decode(envelope.payload) else {
                droppedFrames += 1
                return
            }
            guard var peer = peers[link] else { return } // checked above; unreachable
            peer.nodeId = envelope.senderId
            peer.name = name
            peers[link] = peer
            publishPeers()
            // Link-local by definition (sent with ttl 1), so always one hop.
            roster.heard(node: envelope.senderId, name: name, hops: 1, at: now)
            publishRosterIfChanged()
            return // never forwarded
        case .presence:
            guard let name = try? Presence.decode(envelope.payload) else {
                droppedFrames += 1
                return
            }
            roster.heard(node: envelope.senderId, name: name, hops: hops, at: now)
            publishRosterIfChanged()
        case .voiceClip, .preset:
            roster.heard(node: envelope.senderId, name: nil, hops: hops, at: now)
            publishRosterIfChanged()
            let from = peers[link] ?? Peer(link: link, nodeId: envelope.senderId)
            continuation.yield(.received(envelope, from: from))
        }
        relay(raw)
    }

    /// Hops `raw` travelled: 1 if its sender is one of our direct peers
    /// (whatever way this copy came), else from its remaining ttl.
    private func hops(of raw: RawEnvelope) -> Int {
        if peers.values.contains(where: { $0.nodeId == raw.senderId }) { return 1 }
        return Self.hops(ttl: raw.ttl)
    }

    // MARK: - Relay

    /// Schedules the relay of a new `envelope`, unchanged but for
    /// `ttl − 1`, by the rule in the type's doc comment. A ttl above
    /// `defaultTTL` (never sent by us) is capped so a stray value can't
    /// widen the flood.
    private func relay(_ envelope: RawEnvelope) {
        guard envelope.ttl > 1 else { return }
        var copy = envelope
        copy.ttl = min(envelope.ttl, Self.defaultTTL) - 1
        guard let frame = try? copy.encoded() else { return }
        let msgId = envelope.msgId, sender = envelope.senderId
        let delay = relayDelay()
        pendingRelays[msgId] = 0
        // Fire-and-forget for the same reason as hello: inbound handling must
        // not wait on any link's backpressure.
        pendingTasks += 1
        Task {
            if delay > .zero { try? await Task.sleep(for: delay) }
            await self.finishRelay(msgId: msgId, sender: sender, frame: frame)
            self.taskFinished()
        }
    }

    /// After the relay wait: gives up if enough duplicates were heard, else
    /// sends to the live links that still lack the message. Targets are read
    /// now, so links that dropped or delivered a copy meanwhile are skipped.
    private func finishRelay(msgId: UInt64, sender: NodeID, frame: Data) async {
        let duplicates = pendingRelays.removeValue(forKey: msgId) ?? 0
        guard duplicates < suppressionThreshold else { return }
        let served = arrivals.links(for: msgId)
        let targets = order.filter { !served.contains($0) && peers[$0]?.nodeId != sender }
        // Best-effort: a failed hop is neither retried nor reported.
        _ = await send(frame, to: targets)
    }

    private func taskFinished() { pendingTasks -= 1 }

    // MARK: - Hello, presence, roster

    private func sendHello(to link: LinkID) async {
        let envelope = Envelope(
            type: .hello, ttl: 1, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
            timestampMillis: wallClockMillis(), payload: Hello.payload(displayName: displayName)
        )
        guard let frame = try? envelope.encoded() else { return }
        try? await transport.send(frame, to: link)
    }

    /// Presence after a link-up goes out once, `linkUpPresenceDelay` later,
    /// however many links came up meanwhile — a node joining a group of N
    /// raises N links at once, and each would otherwise flood its own presence.
    private func scheduleLinkUpPresence() {
        guard !linkUpPresencePending else { return }
        linkUpPresencePending = true
        let delay = linkUpPresenceDelay
        pendingTasks += 1
        Task {
            if delay > .zero { try? await Task.sleep(for: delay) }
            self.linkUpPresencePending = false
            await self.broadcastPresence()
            self.taskFinished()
        }
    }

    private func broadcastPresence() async {
        _ = try? await broadcast(.presence, payload: Presence.payload(displayName: displayName))
    }

    private func publishPeers() {
        continuation.yield(.peersChanged(currentPeers))
    }

    /// The parts of an entry the UI shows. `lastHeard` alone changes on every
    /// presence, so comparing whole entries would emit every 10 s per node.
    private struct RosterSignature: Equatable {
        let nodeId: NodeID
        let name: String?
        let hops: Int
        let segments: Int
    }

    private func publishRosterIfChanged() {
        let now = monotonicSeconds()
        let entries = roster.entries(now: now)
        let signature = entries.map {
            RosterSignature(nodeId: $0.nodeId, name: $0.name, hops: $0.hops, segments: $0.segments(now: now))
        }
        guard signature != publishedRoster else { return }
        publishedRoster = signature
        continuation.yield(.rosterChanged(entries))
    }
}

/// The links each recent msgId arrived on, forgotten after the same window
/// (age and count) as `DedupCache`, so it can't grow without bound.
struct ArrivalLinks: Sendable {
    private let capacity: Int
    private let maxAge: TimeInterval
    private var byMessage: [UInt64: Set<LinkID>] = [:]
    private var order: [(msgId: UInt64, firstSeen: TimeInterval)] = [] // oldest first

    init(capacity: Int = DedupCache().capacity, maxAge: TimeInterval = DedupCache().maxAge) {
        self.capacity = capacity
        self.maxAge = maxAge
    }

    var count: Int { byMessage.count }

    mutating func record(_ msgId: UInt64, on link: LinkID, now: TimeInterval) {
        var drop = 0
        while drop < order.count, now - order[drop].firstSeen > maxAge {
            byMessage[order[drop].msgId] = nil
            drop += 1
        }
        if drop > 0 { order.removeFirst(drop) }
        if byMessage[msgId] == nil {
            order.append((msgId, now))
            if order.count > capacity { byMessage[order.removeFirst().msgId] = nil }
        }
        byMessage[msgId, default: []].insert(link)
    }

    func links(for msgId: UInt64) -> Set<LinkID> { byMessage[msgId] ?? [] }
}
