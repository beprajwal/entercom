import Foundation

/// In-memory transport for tests: two ends wired back to back.
///
/// `connect()` raises a link on both ends; `disconnect()` drops it. Frames
/// sent on one end arrive as `.frame` events on the other. State is guarded
/// by one lock shared by both ends, hence `@unchecked Sendable`.
public final class LoopbackTransport: Transport, @unchecked Sendable {
    public static let capabilities = LinkCapabilities(maxFrameBytes: 1 << 20, approxKbps: 1_000_000, reliable: true)

    public let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation
    private let lock: NSLock
    private let linkID: LinkID
    private weak var peer: LoopbackTransport?
    private var connected = false
    private var stopped = false

    /// Frames this end has sent, in order — handy for test assertions.
    public private(set) var sentFrames: [Data] = []

    private init(linkID: LinkID, lock: NSLock) {
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
        self.linkID = linkID
        self.lock = lock
    }

    /// Ends `a` and `b`. Each sees the other as link "loop-a" / "loop-b".
    public static func pair() -> (LoopbackTransport, LoopbackTransport) {
        let lock = NSLock()
        let a = LoopbackTransport(linkID: LinkID("loop-b"), lock: lock)
        let b = LoopbackTransport(linkID: LinkID("loop-a"), lock: lock)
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
        lock.lock()
        connected = true
        peer.connected = true
        lock.unlock()
        continuation.yield(.linkUp(LinkInfo(id: linkID, capabilities: Self.capabilities)))
        peer.continuation.yield(.linkUp(LinkInfo(id: peer.linkID, capabilities: Self.capabilities)))
    }

    /// Drops the link on both ends.
    public func disconnect() {
        markDisconnected()
        peer?.markDisconnected()
    }

    private func markDisconnected() {
        lock.lock()
        let was = connected
        connected = false
        lock.unlock()
        if was { continuation.yield(.linkDown(linkID)) }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        let target: LoopbackTransport = try lock.withLock {
            guard !stopped else { throw TransportError.stopped }
            guard link == linkID, connected, let peer = self.peer else { throw TransportError.noSuchLink }
            sentFrames.append(frame)
            return peer
        }
        target.continuation.yield(.frame(target.linkID, frame))
    }

    /// Test hook: injects raw bytes as if the peer had sent them.
    public func inject(_ frame: Data) {
        continuation.yield(.frame(linkID, frame))
    }
}
