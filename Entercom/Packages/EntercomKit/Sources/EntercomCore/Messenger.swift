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
/// inbound, exchanges link-local hellos, forwards everything else once to
/// every other link while `ttl` lasts, floods presence, keeps the roster, and
/// hands typed messages up.
///
/// All delivery is best-effort: no ACKs, no retries.
public actor Messenger {
    /// TTL on our own broadcasts; also the radius of the mesh in hops.
    public static let defaultTTL: UInt8 = 8
    /// How often presence is flooded (and the roster swept) by `run()`.
    public static let presenceInterval: Duration = .seconds(10)
    /// Random 0–50 ms delay before relaying, so neighbours that heard the
    /// same message don't all transmit at once.
    public static func randomJitter() -> Duration { .milliseconds(Int.random(in: 0...50)) }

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
    private let jitter: @Sendable () -> Duration
    private let runsPresenceTimer: Bool

    private var peers: [LinkID: Peer] = [:]
    private var order: [LinkID] = []
    private var dedup = DedupCache()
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

    /// - Parameters:
    ///   - monotonicSeconds: clock for dedup ageing and the roster's signal age.
    ///   - jitter: delay before each relay; `randomJitter()` by default.
    ///   - runsPresenceTimer: whether `run()` floods presence every
    ///     `presenceInterval`. Tests turn it off and call `tickPresence()`.
    public init(
        nodeId: NodeID,
        displayName: String,
        transport: Transport,
        monotonicSeconds: @escaping @Sendable () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        wallClockMillis: @escaping @Sendable () -> UInt64 = { UInt64(Date().timeIntervalSince1970 * 1000) },
        jitter: @escaping @Sendable () -> Duration = { Messenger.randomJitter() },
        runsPresenceTimer: Bool = true
    ) {
        self.nodeId = nodeId
        self.displayName = displayName
        self.transport = transport
        self.monotonicSeconds = monotonicSeconds
        self.wallClockMillis = wallClockMillis
        self.jitter = jitter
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
                do { try await Task.sleep(for: Self.presenceInterval) } catch { return } // cancelled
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
        var delivered = 0
        for link in targets {
            do {
                try await transport.send(frame, to: link)
                delivered += 1
            } catch {
                // Best-effort tier: a failed link is reported via the count, never retried.
            }
        }
        return BroadcastResult(attempted: targets.count, delivered: delivered)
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
            // Presence right away, rather than at the next tick, so the
            // newcomer (and everyone behind it) sees us within a second.
            Task {
                await self.sendHello(to: info.id)
                await self.broadcastPresence()
            }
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
        guard let envelope = try? Envelope.decode(data) else {
            droppedFrames += 1
            return
        }
        // A frame on a link that isn't up (e.g. one racing a linkDown) is
        // ignored before the dedup insert, so it can't suppress a later valid
        // copy, and isn't counted as a decode failure.
        guard peers[link] != nil else { return }
        guard envelope.senderId != nodeId else { return }
        // Dedup is also what stops relay loops: each node forwards a msgId once.
        guard dedup.insertIfNew(envelope.msgId, now: monotonicSeconds()) else { return }
        let now = monotonicSeconds()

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
            roster.heard(node: envelope.senderId, name: name, hops: Self.hops(ttl: envelope.ttl), at: now)
            publishRosterIfChanged()
        case .voiceClip, .preset:
            roster.heard(node: envelope.senderId, name: nil, hops: Self.hops(ttl: envelope.ttl), at: now)
            publishRosterIfChanged()
            let from = peers[link] ?? Peer(link: link, nodeId: envelope.senderId)
            continuation.yield(.received(envelope, from: from))
        }
        relay(envelope, arrivedOn: link)
    }

    // MARK: - Relay

    /// Forwards `envelope` once, unchanged but for `ttl − 1`, to every live
    /// link except the one it came in on. A ttl above `defaultTTL` (never
    /// sent by us) is capped so a stray value can't widen the flood.
    private func relay(_ envelope: Envelope, arrivedOn link: LinkID) {
        guard envelope.ttl > 1 else { return }
        var copy = envelope
        copy.ttl = min(envelope.ttl, Self.defaultTTL) - 1
        guard let frame = try? copy.encoded() else { return }
        let delay = jitter()
        // Fire-and-forget for the same reason as hello: inbound handling must
        // not wait on any link's backpressure. Targets are read after the
        // jitter, so links that dropped meanwhile are skipped.
        Task {
            if delay > .zero { try? await Task.sleep(for: delay) }
            await self.send(frame, toAllExcept: link)
        }
    }

    private func send(_ frame: Data, toAllExcept excluded: LinkID) async {
        for link in order where link != excluded {
            // Best-effort: a failed hop is neither retried nor reported.
            try? await transport.send(frame, to: link)
        }
    }

    // MARK: - Hello, presence, roster

    private func sendHello(to link: LinkID) async {
        let envelope = Envelope(
            type: .hello, ttl: 1, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
            timestampMillis: wallClockMillis(), payload: Hello.payload(displayName: displayName)
        )
        guard let frame = try? envelope.encoded() else { return }
        try? await transport.send(frame, to: link)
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
