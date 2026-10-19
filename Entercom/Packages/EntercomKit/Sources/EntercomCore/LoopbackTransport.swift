import Foundation

/// In-memory transport for tests: two ends wired back to back.
///
/// `connect()` raises a link on both ends; `disconnect()` drops it. Frames
/// sent on one end arrive as `.frame` events on the other. All mutable state
/// (`connected`, `stopped`, `_sentFrames`, on both ends) is read and written
/// only under one lock shared by both ends; `peer` is set once in `pair()`
/// before either end is shared. Hence `@unchecked Sendable`.
///
/// Link-state changes and the events announcing them are yielded under that
/// lock, so the `Transport` ordering guarantee holds even when `connect`,
/// `send` and `disconnect` race on different threads.
public final class LoopbackTransport: Transport, @unchecked Sendable {
    public static let capabilities = LinkCapabilities(maxFrameBytes: 1 << 20, approxKbps: 1_000_000, reliable: true)

    public let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation
    private let lock: NSLock
    private let linkID: LinkID
    /// The node at the other end, reported in `linkUp` (nil if not given).
    private let peerNode: NodeID?
    private weak var peer: LoopbackTransport?
    private var connected = false
    private var stopped = false

    private var _sentFrames: [Data] = []

    /// Frames this end has sent, in order — handy for test assertions.
    public var sentFrames: [Data] { lock.withLock { _sentFrames } }

    private init(linkID: LinkID, peerNode: NodeID?, lock: NSLock) {
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
        self.linkID = linkID
        self.peerNode = peerNode
        self.lock = lock
    }

    /// Ends `a` and `b`. Each sees the other as link "loop-a" / "loop-b".
    /// Given node IDs, each end's `linkUp` names the other end's node, as a
    /// real radio that learns its peer during link setup would.
    public static func pair(_ nodeA: NodeID? = nil, _ nodeB: NodeID? = nil) -> (LoopbackTransport, LoopbackTransport) {
        let lock = NSLock()
        let a = LoopbackTransport(linkID: LinkID("loop-b"), peerNode: nodeB, lock: lock)
        let b = LoopbackTransport(linkID: LinkID("loop-a"), peerNode: nodeA, lock: lock)
        a.peer = b
        b.peer = a
        return (a, b)
    }

    public func start() {}

    public func stop() {
        lock.lock()
        let wasConnected = connected
        connected = false
        stopped = true
        let peer = peer
        lock.unlock()
        if wasConnected {
            peer?.markDisconnected()
        }
        continuation.finish()
    }

    /// Raises the link on both ends.
    public func connect() {
        guard let peer else { return }
        // `AsyncStream.Continuation.yield` never blocks (unbounded buffer), so
        // yielding under the lock is safe and orders linkUp before any frame.
        lock.withLock {
            guard !stopped, !peer.stopped else { return }
            connected = true
            peer.connected = true
            continuation.yield(.linkUp(LinkInfo(id: linkID, capabilities: Self.capabilities, peer: peerNode)))
            peer.continuation.yield(.linkUp(LinkInfo(id: peer.linkID, capabilities: Self.capabilities, peer: peer.peerNode)))
        }
    }

    /// Drops the link on both ends.
    public func disconnect() {
        markDisconnected()
        peer?.markDisconnected()
    }

    private func markDisconnected() {
        lock.withLock {
            if connected { continuation.yield(.linkDown(linkID)) }
            connected = false
        }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        try lock.withLock {
            guard !stopped else { throw TransportError.stopped }
            guard link == linkID, connected, let peer = self.peer else { throw TransportError.noSuchLink }
            _sentFrames.append(frame)
            // Under the lock so the frame can't overtake a racing linkDown.
            peer.continuation.yield(.frame(peer.linkID, frame))
        }
    }

    /// Test hook: injects raw bytes as if the peer had sent them.
    public func inject(_ frame: Data) {
        continuation.yield(.frame(linkID, frame))
    }
}
