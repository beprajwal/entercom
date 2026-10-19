import EntercomCore
import Foundation
@preconcurrency import MultipeerConnectivity

/// `Transport` over MultipeerConnectivity (Apple-only; Wi-Fi/AWDL + BT).
///
/// Every device advertises and browses service type `entercom`, with its
/// node ID in the discovery info. Only the lower node ID invites, so a pair
/// never races two invitations; invitations are auto-accepted. One shared
/// `MCSession` (encryption required) carries all peers; each connected
/// `MCPeerID` is one link. MPC handles framing, so each envelope goes out
/// whole as one reliable message.
///
/// Concurrency: MPC calls delegates on its own private queues; every
/// callback and public entry point hops onto `queue`, which owns all
/// mutable state — the safety argument for `@unchecked Sendable`.
public final class MPCTransport: NSObject, Transport, @unchecked Sendable {
    public static let serviceType = "entercom"
    public static let capabilities = LinkCapabilities(
        maxFrameBytes: Envelope.headerSize + Envelope.maxPayload, approxKbps: 2_000, reliable: true
    )

    public let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation

    private let nodeId: NodeID
    private let queue = DispatchQueue(label: "entercom.mpc")
    private let me: MCPeerID
    private let session: MCSession
    private let advertiser: MCNearbyServiceAdvertiser
    private let browser: MCNearbyServiceBrowser
    private var peersByLink: [LinkID: MCPeerID] = [:]
    private var stopped = false

    public init(nodeId: NodeID) {
        self.nodeId = nodeId
        me = MCPeerID(displayName: nodeId.description)
        session = MCSession(peer: me, securityIdentity: nil, encryptionPreference: .required)
        advertiser = MCNearbyServiceAdvertiser(
            peer: me, discoveryInfo: ["node": nodeId.description], serviceType: Self.serviceType
        )
        browser = MCNearbyServiceBrowser(peer: me, serviceType: Self.serviceType)
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
        super.init()
        session.delegate = self
        advertiser.delegate = self
        browser.delegate = self
    }

    public func start() {
        queue.async { [self] in
            guard !stopped else { return }
            advertiser.startAdvertisingPeer()
            browser.startBrowsingForPeers()
        }
    }

    public func stop() {
        queue.sync {
            guard !stopped else { return }
            stopped = true
            advertiser.stopAdvertisingPeer()
            browser.stopBrowsingForPeers()
            session.disconnect()
            peersByLink.removeAll()
            continuation.finish()
        }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        guard frame.count <= Self.capabilities.maxFrameBytes else { throw TransportError.frameTooLarge }
        let peer: MCPeerID = try queue.sync {
            guard !stopped else { throw TransportError.stopped }
            guard let peer = peersByLink[link] else { throw TransportError.noSuchLink }
            return peer
        }
        do {
            try session.send(frame, toPeers: [peer], with: .reliable)
        } catch {
            throw TransportError.linkLost
        }
    }

    private static func linkID(_ peer: MCPeerID) -> LinkID { LinkID("mpc-\(peer.displayName)") }

    private static func node(fromHex hex: String?) -> NodeID? {
        guard let hex, let raw = UInt64(hex, radix: 16) else { return nil }
        return NodeID(raw)
    }
}

extension MPCTransport: MCNearbyServiceBrowserDelegate {
    public func browser(_ browser: MCNearbyServiceBrowser, foundPeer peer: MCPeerID, withDiscoveryInfo info: [String: String]?) {
        queue.async { [self] in
            guard !stopped, let peerNode = Self.node(fromHex: info?["node"]),
                  nodeId < peerNode,                          // lower node ID invites
                  // Same instance already linked: nothing to do. A new instance
                  // under the same link (peer relaunched) is invited; `.connected`
                  // replaces the old one.
                  peersByLink[Self.linkID(peer)] !== peer else { return }
            browser.invitePeer(peer, to: session, withContext: nil, timeout: 10)
        }
    }

    public func browser(_ browser: MCNearbyServiceBrowser, lostPeer peer: MCPeerID) {
        // Link state comes from the session; nothing to do here.
    }
}

extension MPCTransport: MCNearbyServiceAdvertiserDelegate {
    public func advertiser(
        _ advertiser: MCNearbyServiceAdvertiser, didReceiveInvitationFromPeer peer: MCPeerID,
        withContext context: Data?, invitationHandler: @escaping (Bool, MCSession?) -> Void
    ) {
        let accept = queue.sync { !stopped }
        invitationHandler(accept, accept ? session : nil)
    }
}

extension MPCTransport: MCSessionDelegate {
    public func session(_ session: MCSession, peer: MCPeerID, didChange state: MCSessionState) {
        queue.async { [self] in
            guard !stopped else { return }
            let id = Self.linkID(peer)
            // The link ID is derived from the display name (the node ID), but a
            // peer that restarts its transport comes back as a *new* `MCPeerID`
            // instance with the same name. `MCPeerID` identity is per instance,
            // so compare with `===`: events for a superseded instance must not
            // touch the link now owned by its replacement.
            switch state {
            case .connected:
                if let old = peersByLink[id] {
                    guard old !== peer else { return }
                    continuation.yield(.linkDown(id)) // replaced by the new instance
                }
                peersByLink[id] = peer
                // Every Entercom peer's display name is its node ID in hex
                // (see `init`), so the link names its node without a hello.
                continuation.yield(.linkUp(LinkInfo(
                    id: id, capabilities: Self.capabilities, peer: Self.node(fromHex: peer.displayName)
                )))
            case .notConnected:
                if peersByLink[id] === peer {
                    peersByLink[id] = nil
                    continuation.yield(.linkDown(id))
                }
                // The browser won't re-report a peer it already found; restart
                // it on every `.notConnected` (including a failed or declined
                // invitation, which never had a link) so the peer is re-invited.
                browser.stopBrowsingForPeers()
                browser.startBrowsingForPeers()
            case .connecting:
                break
            @unknown default:
                break
            }
        }
    }

    public func session(_ session: MCSession, didReceive data: Data, fromPeer peer: MCPeerID) {
        queue.async { [self] in
            let id = Self.linkID(peer)
            guard !stopped, peersByLink[id] === peer else { return } // only the current instance
            continuation.yield(.frame(id, data))
        }
    }

    public func session(_ session: MCSession, didReceive stream: InputStream, withName streamName: String, fromPeer peer: MCPeerID) {}
    public func session(_ session: MCSession, didStartReceivingResourceWithName resourceName: String, fromPeer peer: MCPeerID, with progress: Progress) {}
    public func session(_ session: MCSession, didFinishReceivingResourceWithName resourceName: String, fromPeer peer: MCPeerID, at localURL: URL?, withError error: Error?) {}
}
