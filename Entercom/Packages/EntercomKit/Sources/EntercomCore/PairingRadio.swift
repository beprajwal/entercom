import Foundation

/// A device seen by a pairing radio, opaque to everything above it (a BLE
/// peripheral UUID, an MPC peer). Unique within one radio instance.
public struct PairingPeer: Hashable, Sendable, CustomStringConvertible {
    public let raw: String
    public init(_ raw: String) { self.raw = raw }
    public var description: String { raw }
}

/// Which side of short-code pairing a radio is on (M3 spec §2).
public enum PairingRole: Sendable, Equatable {
    /// Shows the code: advertises `advertisement` (`PairingInviter
    /// .advertisement`: nonce · pairingTag, 12 B) and accepts links.
    case inviter(advertisement: Data)
    /// Typed the code: discovers advertisements and connects to the match.
    case joiner
}

public enum PairingRadioEvent: Sendable, Equatable {
    /// Joiner: a nearby inviter and what it advertises.
    case discovered(PairingPeer, advertisement: Data)
    /// A link is up (inviter: a joiner connected; joiner: `connect` worked).
    case linkUp(LinkID, PairingPeer?)
    /// Joiner: `connect(to:)` this peer failed before any link came up.
    case connectFailed(PairingPeer)
    case linkDown(LinkID)
    /// One whole pairing frame (see `PairingFrame` in EntercomLoop).
    case frame(LinkID, Data)
}

/// A radio in pairing mode: carries a handful of short frames between an
/// inviter and a joiner, separate from the loop's own transport (its own
/// BLE service / MPC service type), so an inviter can pair while it keeps
/// talking to its loop. The handshake itself (`PairingHost`,
/// `PairingGuest`) lives in EntercomLoop; radios only move bytes.
///
/// Same lifecycle and ordering contract as `Transport`: `start()` once,
/// `stop()` once; `linkUp(id)` before any `frame(id, _)`; nothing on a link
/// after its `linkDown`.
public protocol PairingRadio: AnyObject, Sendable {
    var events: AsyncStream<PairingRadioEvent> { get }
    func start()
    func stop()
    /// Joiner: opens a link to a discovered inviter. Ignored by an inviter.
    func connect(to peer: PairingPeer)
    func send(_ frame: Data, to link: LinkID) async throws
}
