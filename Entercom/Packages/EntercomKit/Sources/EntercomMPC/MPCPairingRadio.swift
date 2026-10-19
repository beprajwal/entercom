import EntercomCore
import Foundation
@preconcurrency import MultipeerConnectivity

/// `PairingRadio` over MultipeerConnectivity (M3 spec §2), on its own
/// service type so it runs beside the loop's `MPCTransport`.
///
/// - Inviter: advertises `pair=<hex advertisement>` (nonce · pairingTag) in
///   its discovery info and accepts every invitation into a fresh session:
///   the handshake, not MPC, decides who is admitted.
/// - Joiner: browses, reports each advertisement (`discovered`), and on
///   `connect(to:)` invites that peer into a fresh session.
///
/// The peer name is random per instance ("pair-" + 8 hex digits), so it
/// says nothing about the device and never collides with the loop
/// transport's `MCPeerID`. Display names are chosen by the peer, so a decoy
/// can copy the inviter's: peers are told apart per `MCPeerID` instance
/// (`PairingPeerNames`), never by display name. Needs
/// `_entercom-pair._tcp` / `._udp` in `NSBonjourServices`.
///
/// Concurrency: as `MPCTransport`: every callback and entry point hops
/// onto `queue`, which owns all mutable state — hence `@unchecked Sendable`.
public final class MPCPairingRadio: NSObject, PairingRadio, @unchecked Sendable {
    public static let serviceType = "entercom-pair"
    static let infoKey = "pair"

    public let events: AsyncStream<PairingRadioEvent>
    private let continuation: AsyncStream<PairingRadioEvent>.Continuation
    private let role: PairingRole
    private let queue = DispatchQueue(label: "entercom.mpc.pair")
    private let me: MCPeerID
    private var advertiser: MCNearbyServiceAdvertiser?
    private var browser: MCNearbyServiceBrowser?
    /// Every peer seen, under a name unique to its `MCPeerID` instance.
    private var names = PairingPeerNames<MCPeerID>()
    private var links: [LinkID: (peer: MCPeerID, session: MCSession, up: Bool)] = [:]
    private var stopped = false

    public init(role: PairingRole) {
        self.role = role
        me = MCPeerID(displayName: "pair-" + String(format: "%08x", UInt32.random(in: .min ... .max)))
        (events, continuation) = AsyncStream.makeStream(of: PairingRadioEvent.self)
        super.init()
        switch role {
        case .inviter(let advertisement):
            let advertiser = MCNearbyServiceAdvertiser(
                peer: me, discoveryInfo: [Self.infoKey: Self.hex(advertisement)], serviceType: Self.serviceType
            )
            advertiser.delegate = self
            self.advertiser = advertiser
        case .joiner:
            let browser = MCNearbyServiceBrowser(peer: me, serviceType: Self.serviceType)
            browser.delegate = self
            self.browser = browser
        }
    }

    public func start() {
        queue.async { [self] in
            guard !stopped else { return }
            advertiser?.startAdvertisingPeer()
            browser?.startBrowsingForPeers()
        }
    }

    public func stop() {
        queue.sync {
            guard !stopped else { return }
            stopped = true
            advertiser?.stopAdvertisingPeer()
            browser?.stopBrowsingForPeers()
            for link in links.values { link.session.disconnect() }
            links.removeAll()
            continuation.finish()
        }
    }

    public func connect(to peer: PairingPeer) {
        queue.async { [self] in
            guard !stopped, case .joiner = role, let browser else { return }
            guard let mc = names.instance(named: peer) else {
                continuation.yield(.connectFailed(peer))
                return
            }
            let id = linkID(mc)
            if let old = links.removeValue(forKey: id) {
                if old.up { continuation.yield(.linkDown(id)) }
                old.session.disconnect()
            }
            let session = makeSession()
            links[id] = (mc, session, false)
            browser.invitePeer(mc, to: session, withContext: nil, timeout: 15)
        }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        let (session, peer): (MCSession, MCPeerID) = try queue.sync {
            guard !stopped else { throw TransportError.stopped }
            guard let current = links[link], current.up else { throw TransportError.noSuchLink }
            return (current.session, current.peer)
        }
        do {
            try session.send(frame, toPeers: [peer], with: .reliable)
        } catch {
            throw TransportError.linkLost
        }
    }

    /// MPC encryption stays `.required` here, unlike `MPCTransport`: pairing
    /// frames are not sealed by a loop key (there is none yet). The PAKE
    /// handshake protects the invite end to end on its own, so DTLS is
    /// defence in depth for a one-off exchange whose latency matters little.
    private func makeSession() -> MCSession {
        let session = MCSession(peer: me, securityIdentity: nil, encryptionPreference: .required)
        session.delegate = self
        return session
    }

    /// On `queue`.
    private func name(_ peer: MCPeerID) -> PairingPeer { names.name(for: peer, displayName: peer.displayName) }

    /// On `queue`.
    private func linkID(_ peer: MCPeerID) -> LinkID { LinkID("mpc-pair-\(name(peer).raw)") }

    static func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }

    static func data(hex: String?) -> Data? {
        guard let hex, hex.count % 2 == 0, hex.allSatisfy(\.isHexDigit) else { return nil }
        var bytes: [UInt8] = []
        var index = hex.startIndex
        while index < hex.endIndex {
            let next = hex.index(index, offsetBy: 2)
            bytes.append(UInt8(hex[index..<next], radix: 16)!)
            index = next
        }
        return Data(bytes)
    }
}

extension MPCPairingRadio: MCNearbyServiceBrowserDelegate {
    public func browser(_ browser: MCNearbyServiceBrowser, foundPeer peer: MCPeerID, withDiscoveryInfo info: [String: String]?) {
        queue.async { [self] in
            guard !stopped, let advertisement = Self.data(hex: info?[Self.infoKey]) else { return }
            continuation.yield(.discovered(name(peer), advertisement: advertisement))
        }
    }

    public func browser(_ browser: MCNearbyServiceBrowser, lostPeer peer: MCPeerID) {}
}

extension MPCPairingRadio: MCNearbyServiceAdvertiserDelegate {
    public func advertiser(
        _ advertiser: MCNearbyServiceAdvertiser, didReceiveInvitationFromPeer peer: MCPeerID,
        withContext context: Data?, invitationHandler: @escaping (Bool, MCSession?) -> Void
    ) {
        let session: MCSession? = queue.sync {
            guard !stopped else { return nil }
            let id = linkID(peer)
            if let old = links.removeValue(forKey: id) {
                if old.up { continuation.yield(.linkDown(id)) }
                old.session.disconnect()
            }
            let session = makeSession()
            links[id] = (peer, session, false)
            return session
        }
        invitationHandler(session != nil, session)
    }
}

extension MPCPairingRadio: MCSessionDelegate {
    public func session(_ session: MCSession, peer: MCPeerID, didChange state: MCSessionState) {
        queue.async { [self] in
            guard !stopped else { return }
            let id = linkID(peer)
            guard let current = links[id], current.session === session else { return }
            switch state {
            case .connected:
                guard !current.up else { return }
                links[id]?.up = true
                continuation.yield(.linkUp(id, name(peer)))
            case .notConnected:
                links[id] = nil
                if current.up {
                    continuation.yield(.linkDown(id))
                } else if case .joiner = role {
                    // Our invitation failed or timed out: the guest moves on.
                    continuation.yield(.connectFailed(name(peer)))
                }
                session.disconnect()
            case .connecting:
                break
            @unknown default:
                break
            }
        }
    }

    public func session(_ session: MCSession, didReceive data: Data, fromPeer peer: MCPeerID) {
        queue.async { [self] in
            guard !stopped else { return }
            let id = linkID(peer)
            guard let current = links[id], current.session === session, current.up else { return }
            continuation.yield(.frame(id, data))
        }
    }

    public func session(_ session: MCSession, didReceive stream: InputStream, withName streamName: String, fromPeer peer: MCPeerID) {}
    public func session(_ session: MCSession, didStartReceivingResourceWithName resourceName: String, fromPeer peer: MCPeerID, with progress: Progress) {}
    public func session(_ session: MCSession, didFinishReceivingResourceWithName resourceName: String, fromPeer peer: MCPeerID, at localURL: URL?, withError error: Error?) {}
}

/// Names for pairing peers that are unique per instance (`MCPeerID`), so
/// two peers showing the same display name — a decoy copying the inviter's
/// — are never confused: `displayName#n`, n counting instances seen.
struct PairingPeerNames<Instance: Hashable> {
    private var names: [Instance: PairingPeer] = [:]
    private var instances: [PairingPeer: Instance] = [:]
    private var count = 0

    /// This instance's name, made on first sight.
    mutating func name(for instance: Instance, displayName: String) -> PairingPeer {
        if let name = names[instance] { return name }
        count += 1
        let name = PairingPeer("\(displayName)#\(count)")
        names[instance] = name
        instances[name] = instance
        return name
    }

    func instance(named name: PairingPeer) -> Instance? { instances[name] }
}
