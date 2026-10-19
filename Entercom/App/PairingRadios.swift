import EntercomBLE
import EntercomCore
import EntercomLoop
import EntercomMPC
import Foundation

/// BLE and MPC pairing radios behind one `PairingRadio`, so a single
/// `PairingHost` (one `PairingInviter`: one attempt counter, one single-use
/// code) or `PairingGuest` serves both. Two hosts would each hold their own
/// copy of the inviter, and the code could then admit one joiner per radio.
///
/// Link ids are already unique per radio (`ble-pair-…`, `mpc-pair-…`);
/// peers are prefixed with the member index so `connect(to:)` reaches the
/// radio that found them. Each member's events are forwarded by one task, so
/// the per-link ordering contract (`linkUp` before `frame`) holds.
///
/// `tap` sees every inbound frame before it is forwarded: the joiner's L4
/// uses it to show "BUSY · RETRYING" (the guest retries silently).
final class CompositePairingRadio: PairingRadio, @unchecked Sendable {
    let events: AsyncStream<PairingRadioEvent>
    private let continuation: AsyncStream<PairingRadioEvent>.Continuation
    private let members: [any PairingRadio]
    private let tap: @Sendable (Data) -> Void
    private let lock = NSLock()
    private var owners: [LinkID: Int] = [:]
    private var forwarders: [Task<Void, Never>] = []
    private var started = false
    private var stopped = false

    init(_ members: [any PairingRadio], tap: @escaping @Sendable (Data) -> Void = { _ in }) {
        self.members = members
        self.tap = tap
        (events, continuation) = AsyncStream.makeStream(of: PairingRadioEvent.self)
    }

    /// Both radios for one role.
    static func both(_ role: PairingRole, tap: @escaping @Sendable (Data) -> Void = { _ in }) -> CompositePairingRadio {
        CompositePairingRadio([BLEPairingRadio(role: role), MPCPairingRadio(role: role)], tap: tap)
    }

    func start() {
        let go: Bool = lock.withLock {
            guard !started, !stopped else { return false }
            started = true
            return true
        }
        guard go else { return }
        for (index, member) in members.enumerated() {
            let task = Task { [weak self] in
                for await event in member.events { self?.forward(event, from: index) }
            }
            lock.withLock { forwarders.append(task) }
            member.start()
        }
    }

    func stop() {
        let tasks: [Task<Void, Never>]? = lock.withLock {
            guard !stopped else { return nil }
            stopped = true
            defer { forwarders = []; owners = [:] }
            return forwarders
        }
        guard let tasks else { return }
        for member in members { member.stop() }
        for task in tasks { task.cancel() }
        continuation.finish()
    }

    func connect(to peer: PairingPeer) {
        guard let (index, raw) = Self.split(peer), members.indices.contains(index) else { return }
        members[index].connect(to: PairingPeer(raw))
    }

    func send(_ frame: Data, to link: LinkID) async throws {
        guard let index = lock.withLock({ owners[link] }) else { throw TransportError.noSuchLink }
        try await members[index].send(frame, to: link)
    }

    private func forward(_ event: PairingRadioEvent, from index: Int) {
        if lock.withLock({ stopped }) { return }
        switch event {
        case .discovered(let peer, let advertisement):
            continuation.yield(.discovered(Self.prefixed(peer, index), advertisement: advertisement))
        case .linkUp(let link, let peer):
            lock.withLock { owners[link] = index }
            continuation.yield(.linkUp(link, peer.map { Self.prefixed($0, index) }))
        case .linkDown(let link):
            lock.withLock { owners[link] = nil }
            continuation.yield(.linkDown(link))
        case .frame(let link, let data):
            tap(data)
            continuation.yield(.frame(link, data))
        case .connectFailed(let peer):
            continuation.yield(.connectFailed(Self.prefixed(peer, index)))
        }
    }

    private static func prefixed(_ peer: PairingPeer, _ index: Int) -> PairingPeer {
        PairingPeer("\(index)|\(peer.raw)")
    }

    private static func split(_ peer: PairingPeer) -> (Int, String)? {
        guard let bar = peer.raw.firstIndex(of: "|"), let index = Int(peer.raw[..<bar]) else { return nil }
        return (index, String(peer.raw[peer.raw.index(after: bar)...]))
    }
}
