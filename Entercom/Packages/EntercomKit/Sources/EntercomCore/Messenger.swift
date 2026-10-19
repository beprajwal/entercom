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
    /// Full current peer list, in link-up order.
    case peersChanged([Peer])
    /// A non-hello message from a peer, deduplicated.
    case received(Envelope, from: Peer)
}

public struct BroadcastResult: Sendable, Equatable {
    public var attempted: Int
    public var delivered: Int
}

/// Single-hop message layer: sends to every live link, deduplicates
/// inbound, exchanges hellos, hands typed messages up.
///
/// Never relays — `ttl` is sent as 1. Flooding later changes only this type.
public actor Messenger {
    public nonisolated let nodeId: NodeID
    public nonisolated let events: AsyncStream<MessengerEvent>
    private let continuation: AsyncStream<MessengerEvent>.Continuation

    private let transport: Transport
    private let displayName: String
    private let monotonicSeconds: @Sendable () -> TimeInterval
    private let wallClockMillis: @Sendable () -> UInt64

    private var peers: [LinkID: Peer] = [:]
    private var order: [LinkID] = []
    private var dedup = DedupCache()
    /// Set by the first `run()`: `transport.events` is single-consumer, so a
    /// second concurrent iteration would split events between two loops.
    private var running = false

    /// Frames dropped for failing envelope or payload decoding.
    public private(set) var droppedFrames = 0

    public init(
        nodeId: NodeID,
        displayName: String,
        transport: Transport,
        monotonicSeconds: @escaping @Sendable () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        wallClockMillis: @escaping @Sendable () -> UInt64 = { UInt64(Date().timeIntervalSince1970 * 1000) }
    ) {
        self.nodeId = nodeId
        self.displayName = displayName
        self.transport = transport
        self.monotonicSeconds = monotonicSeconds
        self.wallClockMillis = wallClockMillis
        (events, continuation) = AsyncStream.makeStream(of: MessengerEvent.self)
    }

    /// Consumes transport events until the transport stops, then finishes
    /// `events`. Call once, from a long-lived Task.
    public func run() async {
        guard !running else { return }
        running = true
        for await event in transport.events {
            await handle(event)
        }
        continuation.finish()
    }

    public var currentPeers: [Peer] { order.compactMap { peers[$0] } }

    /// Sends one message to every live link.
    @discardableResult
    public func broadcast(_ type: MessageType, payload: Data) async throws -> BroadcastResult {
        let envelope = Envelope(
            type: type, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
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
            Task { await self.sendHello(to: info.id) }
        case .linkDown(let id):
            guard peers.removeValue(forKey: id) != nil else { return }
            order.removeAll { $0 == id }
            publishPeers()
        case .frame(let link, let data):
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
        guard dedup.insertIfNew(envelope.msgId, now: monotonicSeconds()) else { return }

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
        case .presence:
            break // Not surfaced; feeds the roster once relay lands.
        case .voiceClip, .preset:
            let from = peers[link] ?? Peer(link: link, nodeId: envelope.senderId)
            continuation.yield(.received(envelope, from: from))
        }
    }

    private func sendHello(to link: LinkID) async {
        let envelope = Envelope(
            type: .hello, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
            timestampMillis: wallClockMillis(), payload: Hello.payload(displayName: displayName)
        )
        guard let frame = try? envelope.encoded() else { return }
        try? await transport.send(frame, to: link)
    }

    private func publishPeers() {
        continuation.yield(.peersChanged(currentPeers))
    }
}
