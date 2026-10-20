import Foundation

/// Opaque per-transport link handle. Unique within one transport instance.
public struct LinkID: Hashable, Sendable, CustomStringConvertible {
    public let raw: String
    public init(_ raw: String) { self.raw = raw }
    public var description: String { raw }
}

/// What a link can carry. Transports chunk internally, so `maxFrameBytes`
/// is the largest whole envelope accepted by `send`, not a radio MTU.
public struct LinkCapabilities: Sendable, Equatable {
    public var maxFrameBytes: Int
    public var approxKbps: Int
    public var reliable: Bool

    public init(maxFrameBytes: Int, approxKbps: Int, reliable: Bool) {
        self.maxFrameBytes = maxFrameBytes
        self.approxKbps = approxKbps
        self.reliable = reliable
    }
}

public struct LinkInfo: Sendable, Equatable {
    public var id: LinkID
    public var capabilities: LinkCapabilities
    /// The node at the other end, when the transport learns it while
    /// raising the link (BLE: the CTRL handshake; MPC: the peer's display
    /// name). Lets the message layer know who a link reaches before any
    /// hello, and lets `CompositeTransport` merge links from several radios
    /// into one per node. Nil when the transport can't tell.
    public var peer: NodeID?

    public init(id: LinkID, capabilities: LinkCapabilities, peer: NodeID? = nil) {
        self.id = id
        self.capabilities = capabilities
        self.peer = peer
    }
}

public enum TransportEvent: Sendable, Equatable {
    case linkUp(LinkInfo)
    case linkDown(LinkID)
    /// One whole envelope, already reassembled by the transport.
    case frame(LinkID, Data)
}

public enum TransportError: Error, Equatable {
    case noSuchLink
    case frameTooLarge
    case linkLost
    case stopped
}

/// The swap boundary between the message layer and a radio.
///
/// Lifecycle is one-shot: `start()` once, `stop()` once, then discard and
/// build a fresh instance (the BLE ⇄ MPC toggle does exactly that).
/// `events` is a single-consumer stream that finishes after `stop()`.
///
/// Ordering guarantee: `linkUp(id)` is emitted before any `frame(id, _)` on
/// that link, and no `frame(id, _)` follows `linkDown(id)`.
public protocol Transport: AnyObject, Sendable {
    var events: AsyncStream<TransportEvent> { get }
    func start()
    func stop()
    /// Delivers one whole envelope to the peer on `link`. Returns once the
    /// transport has handed every byte to the radio (not an end-to-end ack).
    func send(_ frame: Data, to link: LinkID) async throws
}

/// A radio that can go quiet without being torn down (M4 locked phone):
/// `pause()` drops every link it holds (with `linkDown`s) and stops looking
/// for peers; `resume()` looks again. Unlike `stop()` both may be called any
/// number of times, in any order, before or after `start()`. MPC is one:
/// it "was never meant to be used in the background", so the app pauses it
/// when the scene goes to the background and resumes it on the way back.
public protocol SuspendableTransport: Transport {
    func pause()
    func resume()
}
