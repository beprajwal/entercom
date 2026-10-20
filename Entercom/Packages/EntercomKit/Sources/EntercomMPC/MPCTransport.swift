import EntercomCore
import Foundation
@preconcurrency import MultipeerConnectivity

/// `Transport` over MultipeerConnectivity (Apple-only; Wi-Fi/AWDL + BT).
///
/// Every device advertises and browses service type `entercom`, with its
/// node ID in the discovery info. Only the lower node ID invites, so a pair
/// never races two invitations; invitations are auto-accepted. Each connected
/// `MCPeerID` is one link, and its `linkUp` names the peer's node
/// (`LinkInfo.peer`, parsed from the display name) so `CompositeTransport`
/// can merge it with a BLE link to the same node. MPC handles framing, so
/// each envelope goes out whole as one reliable message.
///
/// Session per peer connection attempt: the inviter creates a fresh
/// `MCSession` (encryption required) for every invitation it sends, and the
/// acceptor creates a fresh one for every invitation it accepts. A session
/// only ever holds that one peer and is thrown away (`disconnect()`) when the
/// peer goes `.notConnected` or the attempt is superseded. Why: re-inviting a
/// dropped peer into a long-lived shared session is unreliable in MPC (it
/// sticks in `.connecting`, then fails), so links never came back after a
/// drop. A brand-new session per attempt has no leftover state for that peer.
///
/// Stale links: after an out-of-range drop MPC can take a long time to report
/// `.notConnected`, so the old session still looks connected when the peer
/// comes back. The browser does report `lostPeer` and later `foundPeer`, so a
/// peer found again after being lost (or found as a new `MCPeerID` instance,
/// i.e. relaunched) has its old session torn down (`linkDown`) and is invited
/// afresh. The acceptor always replaces its session for that peer when a new
/// invitation arrives, following the inviter's lead. Either way each
/// attempt emits at most one `linkUp` and, if it was up, exactly one
/// `linkDown` before any replacement's `linkUp`, which is the pairing
/// `CompositeTransport` counts on.
///
/// Loops (M3 spec §3): the discovery info also carries `loop=<hex tag>`
/// (today's tag) and every invitation carries the inviter's tag as its
/// context. A peer is invited, and an invitation accepted, only when that
/// tag is one of ours (`LoopTags.accepts`), so other loops' phones never
/// get a session. Discovery info is fixed per advertiser, so a timer checks
/// once a minute and restarts advertising with the new tag when the UTC day
/// changes (peers still accept yesterday's tag meanwhile).
///
/// Background (M4): "Multipeer Connectivity was never meant to be used in
/// the background" (Apple DTS). `pause()` stops advertising and browsing and
/// tears every session down with a `linkDown` each, so the app's traffic is
/// on BLE at once instead of after MPC's late `.notConnected`; `resume()`
/// advertises and browses again (peers are re-invited as they're found).
///
/// Concurrency: MPC calls delegates on its own private queues; every
/// callback and public entry point hops onto `queue`, which owns all
/// mutable state — the safety argument for `@unchecked Sendable`.
public final class MPCTransport: NSObject, SuspendableTransport, @unchecked Sendable {
    public static let serviceType = "entercom"
    public static let capabilities = LinkCapabilities(
        maxFrameBytes: Envelope.headerSize + Envelope.maxPayload, approxKbps: 2_000, reliable: true
    )

    public let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation

    /// One connection attempt to one peer: its own session, and whether it
    /// reached `.connected` (and so emitted `linkUp`).
    private final class PeerLink {
        let peer: MCPeerID
        let session: MCSession
        var up = false

        init(peer: MCPeerID, session: MCSession) {
            self.peer = peer
            self.session = session
        }
    }

    /// How often the advertised tag is checked for a UTC day change.
    static let tagCheckInterval: TimeInterval = 60

    private let nodeId: NodeID
    /// Our loop's tags; nil = untagged (no loop), linking only to untagged peers.
    private let loopTags: LoopTags?
    private let queue = DispatchQueue(label: "entercom.mpc")
    private let me: MCPeerID
    private var advertiser: MCNearbyServiceAdvertiser
    /// The tag in the current advertiser's discovery info.
    private var advertisedTag: UInt32?
    private var tagTimer: DispatchSourceTimer?
    private let browser: MCNearbyServiceBrowser
    /// The current attempt (pending or up) per link. Session callbacks that
    /// don't belong to the current attempt's session are stale and ignored.
    private var links: [LinkID: PeerLink] = [:]
    /// Links whose current peer instance the browser reported lost; a later
    /// `foundPeer` for them means the old session is stale.
    private var lost: Set<LinkID> = []
    private var browseRestartPending = false
    private var stopped = false
    private var started = false
    /// `pause()`d: no advertising, browsing, invitations or sessions.
    private var paused = false

    /// - Parameter loopTags: the loop's tags (`LoopTags(sealer:)`); nil
    ///   links only to untagged (M2 / no-loop) peers.
    public init(nodeId: NodeID, loopTags: LoopTags? = nil) {
        self.nodeId = nodeId
        self.loopTags = loopTags
        me = MCPeerID(displayName: nodeId.description)
        advertisedTag = loopTags?.advertised()
        advertiser = MCNearbyServiceAdvertiser(
            peer: me, discoveryInfo: MPCDiscovery.info(node: nodeId, tag: advertisedTag), serviceType: Self.serviceType
        )
        browser = MCNearbyServiceBrowser(peer: me, serviceType: Self.serviceType)
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
        super.init()
        advertiser.delegate = self
        browser.delegate = self
    }

    public func start() {
        queue.async { [self] in
            guard !stopped, !started else { return }
            started = true
            startTagTimer()
            guard !paused else { return }
            advertiser.startAdvertisingPeer()
            browser.startBrowsingForPeers()
        }
    }

    public func pause() {
        queue.async { [self] in
            guard !stopped, !paused else { return }
            paused = true
            EntercomLog.mpc.notice("paused: \(self.links.count) session(s) torn down")
            advertiser.stopAdvertisingPeer()
            browser.stopBrowsingForPeers()
            for id in Array(links.keys) { tearDown(id) }
            lost.removeAll()
        }
    }

    public func resume() {
        queue.async { [self] in
            guard !stopped, paused else { return }
            paused = false
            EntercomLog.mpc.notice("resumed")
            guard started else { return }
            advertiser.startAdvertisingPeer()
            browser.startBrowsingForPeers()
        }
    }

    /// Re-advertises with the new tag once the UTC day has changed.
    private func startTagTimer() {
        guard loopTags != nil else { return }
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + Self.tagCheckInterval, repeating: Self.tagCheckInterval)
        timer.setEventHandler { [weak self] in self?.refreshAdvertisedTag() }
        timer.resume()
        tagTimer = timer
    }

    private func refreshAdvertisedTag() {
        guard !stopped, let tag = loopTags?.advertised(), tag != advertisedTag else { return }
        advertiser.stopAdvertisingPeer()
        advertiser.delegate = nil
        advertisedTag = tag
        advertiser = MCNearbyServiceAdvertiser(
            peer: me, discoveryInfo: MPCDiscovery.info(node: nodeId, tag: tag), serviceType: Self.serviceType
        )
        advertiser.delegate = self
        if !paused { advertiser.startAdvertisingPeer() }
    }

    public func stop() {
        queue.sync {
            guard !stopped else { return }
            stopped = true
            tagTimer?.cancel()
            tagTimer = nil
            advertiser.stopAdvertisingPeer()
            browser.stopBrowsingForPeers()
            for link in links.values { link.session.disconnect() }
            links.removeAll()
            lost.removeAll()
            continuation.finish()
        }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        guard frame.count <= Self.capabilities.maxFrameBytes else { throw TransportError.frameTooLarge }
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

    // MARK: - Queue-confined helpers (call only on `queue`)

    /// A fresh session for one connection attempt; the transport is its delegate.
    ///
    /// No MPC encryption (`.none`): this transport only runs with a loop on
    /// air, and every frame on it is a Messenger envelope whose payload
    /// `LoopCipher` seals (hellos included) and whose header it
    /// authenticates. DTLS on top adds nothing for the payload and costs a
    /// handshake on every connect — seconds on a fresh link, the slow peer
    /// link seen after a QR join. What stays visible either way to someone
    /// on the same radio is what BLE shows too: envelope headers (node IDs,
    /// message types, sizes, timing). Both ends must agree: a peer still on
    /// a `.required` build won't connect over MPC (BLE still links it).
    private func makeSession() -> MCSession {
        let session = MCSession(peer: me, securityIdentity: nil, encryptionPreference: .none)
        session.delegate = self
        return session
    }

    /// Drops the current attempt on `id`, emitting `linkDown` if it was up,
    /// and disconnects its session (its later callbacks are then stale).
    private func tearDown(_ id: LinkID) {
        guard let link = links.removeValue(forKey: id) else { return }
        if link.up { continuation.yield(.linkDown(id)) }
        link.session.disconnect()
    }

    /// The browser won't re-report a peer it already found; restarting it
    /// re-reports every visible peer so a dropped or failed one is invited
    /// again. Delayed (and coalesced) so repeatedly failing invitations
    /// can't spin a tight loop.
    private func scheduleBrowseRestart() {
        guard !browseRestartPending else { return }
        browseRestartPending = true
        queue.asyncAfter(deadline: .now() + 1) { [self] in
            browseRestartPending = false
            guard !stopped, !paused else { return }
            browser.stopBrowsingForPeers()
            browser.startBrowsingForPeers()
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
            guard !stopped, !paused, MPCDiscovery.invitee(us: nodeId, info: info, tags: loopTags) != nil else { return }
            let id = Self.linkID(peer)
            // Same instance, not lost since: the attempt is in flight or the
            // link is healthy (a browse restart re-reports every visible peer,
            // including healthy ones, so this must not tear them down).
            if let current = links[id], current.peer === peer, !lost.contains(id) { return }
            // Otherwise the old session is stale (peer was lost and came back,
            // MPC hasn't noticed yet) or belongs to a superseded instance
            // (peer relaunched): replace it with a fresh attempt.
            lost.remove(id)
            tearDown(id)
            let session = makeSession()
            links[id] = PeerLink(peer: peer, session: session)
            EntercomLog.mpc.notice("invite \(id.raw, privacy: .public)")
            browser.invitePeer(peer, to: session, withContext: MPCDiscovery.context(tag: advertisedTag), timeout: 10)
        }
    }

    public func browser(_ browser: MCNearbyServiceBrowser, lostPeer peer: MCPeerID) {
        queue.async { [self] in
            guard !stopped else { return }
            let id = Self.linkID(peer)
            // Only the current instance; losing a superseded one says nothing
            // about the link its replacement holds. The link itself stays up
            // until the session says otherwise or the peer is found again.
            if links[id]?.peer === peer { lost.insert(id) }
        }
    }
}

extension MPCTransport: MCNearbyServiceAdvertiserDelegate {
    public func advertiser(
        _ advertiser: MCNearbyServiceAdvertiser, didReceiveInvitationFromPeer peer: MCPeerID,
        withContext context: Data?, invitationHandler: @escaping (Bool, MCSession?) -> Void
    ) {
        // The inviter only invites when it has no usable link, so a new
        // invitation supersedes whatever session this side still holds.
        let session: MCSession? = queue.sync {
            // Another loop's invitation (or an untagged one while we have a loop).
            guard !stopped, !paused, MPCDiscovery.acceptsInvitation(context: context, tags: loopTags) else {
                return nil
            }
            let id = Self.linkID(peer)
            lost.remove(id)
            tearDown(id)
            let session = makeSession()
            links[id] = PeerLink(peer: peer, session: session)
            return session
        }
        EntercomLog.mpc.notice(
            "invitation \(Self.linkID(peer).raw, privacy: .public): \(session != nil ? "accepted" : "refused", privacy: .public)"
        )
        invitationHandler(session != nil, session)
    }
}

extension MPCTransport {
    static func describe(_ state: MCSessionState) -> String {
        switch state {
        case .notConnected: "notConnected"
        case .connecting: "connecting"
        case .connected: "connected"
        @unknown default: "unknown(\(state.rawValue))"
        }
    }
}

extension MPCTransport: MCSessionDelegate {
    public func session(_ session: MCSession, peer: MCPeerID, didChange state: MCSessionState) {
        queue.async { [self] in
            guard !stopped else { return }
            let id = Self.linkID(peer)
            // Each session carries exactly one peer, so (session, link ID)
            // identifies the attempt. Callbacks from a session that is no
            // longer the current one for this link (torn down or superseded)
            // must not touch the link.
            guard let current = links[id], current.session === session else { return }
            EntercomLog.mpc.notice(
                "state \(id.raw, privacy: .public): \(Self.describe(state), privacy: .public)"
            )
            switch state {
            case .connected:
                guard !current.up else { return }
                current.up = true
                // Every Entercom peer's display name is its node ID in hex
                // (see `init`), so the link names its node without a hello
                // (CompositeTransport keys its logical links on `peer`).
                continuation.yield(.linkUp(LinkInfo(
                    id: id, capabilities: Self.capabilities, peer: Self.node(fromHex: peer.displayName)
                )))
            case .notConnected:
                // Dropped, or the invitation failed/was declined (never up).
                tearDown(id)
                scheduleBrowseRestart()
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
            // Only the current, up attempt: keeps linkUp before frames and
            // no frames after linkDown.
            guard !stopped, let current = links[id], current.session === session, current.up else { return }
            continuation.yield(.frame(id, data))
        }
    }

    public func session(_ session: MCSession, didReceive stream: InputStream, withName streamName: String, fromPeer peer: MCPeerID) {}
    public func session(_ session: MCSession, didStartReceivingResourceWithName resourceName: String, fromPeer peer: MCPeerID, with progress: Progress) {}
    public func session(_ session: MCSession, didFinishReceivingResourceWithName resourceName: String, fromPeer peer: MCPeerID, at localURL: URL?, withError error: Error?) {}
}

/// MPC's share of the loop-tag wire format (M3 spec §3).
public enum MPCDiscovery {
    /// Discovery info: `node=<hex node ID>` and, with a loop, `loop=<hex tag>`.
    public static func info(node: NodeID, tag: UInt32?) -> [String: String] {
        var info = ["node": node.description]
        if let tag { info["loop"] = LoopTags.hex(tag) }
        return info
    }

    public static func tag(of info: [String: String]?) -> UInt32? { LoopTags.parse(hex: info?["loop"]) }

    /// Invitation context: the inviter's tag, 4 bytes big-endian (nil untagged).
    public static func context(tag: UInt32?) -> Data? { tag.map(LoopTags.bytes) }

    public static func tag(fromContext context: Data?) -> UInt32? { LoopTags.tag(from: context) }

    /// The browser's rule for a found peer: the node to invite, or nil. Only
    /// the lower node ID invites (so a pair never races two invitations),
    /// and only a peer showing one of our current tags (`LoopTags.accepts`).
    public static func invitee(us: NodeID, info: [String: String]?, tags: LoopTags?, now: Date = Date()) -> NodeID? {
        guard let hex = info?["node"], let raw = UInt64(hex, radix: 16) else { return nil }
        let peer = NodeID(raw)
        guard us < peer, LoopTags.accepts(peerTag: tag(of: info), ours: tags, now: now) else { return nil }
        return peer
    }

    /// The advertiser's rule for an invitation: its context must carry one
    /// of our current tags (none, for an untagged radio).
    public static func acceptsInvitation(context: Data?, tags: LoopTags?, now: Date = Date()) -> Bool {
        LoopTags.accepts(peerTag: tag(fromContext: context), ours: tags, now: now)
    }
}
