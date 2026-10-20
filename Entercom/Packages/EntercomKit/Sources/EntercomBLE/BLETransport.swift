@preconcurrency import CoreBluetooth
import EntercomCore
import Foundation

/// GATT contract for the walkie-talkie slice (evolved from SPIKE-01).
///
/// `CBUUID` isn't `Sendable`, so Swift 6 rejects it as a plain static. These
/// are created once and never mutated, which is what `nonisolated(unsafe)`
/// asserts.
enum EntercomGATT {
    nonisolated(unsafe) static let service = CBUUID(string: "E5C0DE02-0001-4B45-9E10-EA75C0DE0002")
    nonisolated(unsafe) static let tx = CBUUID(string: "E5C0DE02-0002-4B45-9E10-EA75C0DE0002")   // write-without-response, central → peripheral
    nonisolated(unsafe) static let rx = CBUUID(string: "E5C0DE02-0003-4B45-9E10-EA75C0DE0002")   // notify, peripheral → central
    nonisolated(unsafe) static let ctrl = CBUUID(string: "E5C0DE02-0004-4B45-9E10-EA75C0DE0002") // read: peripheral node ID · loop tag; write: central's
}

/// `Transport` over BLE GATT. Every device runs both roles at once.
///
/// Link setup (one link per device pair):
/// 1. Central connects, discovers the service, reads CTRL → peer node ID and
///    loop tag (`BLECtrl`: `nodeId(8) · loopTag(4)`, M3). A tag that isn't
///    one of ours (`LoopTags.accepts`) is another loop's phone: we disconnect
///    and ignore that peripheral for `ForeignPeers.ttl` (30 s; longer for a
///    phone found foreign again: 2 min, then 10 min), or until
///    our advertised tag changes (UTC midnight), so strangers never take a
///    link slot — or until that phone, as a central, writes a CTRL with our
///    tag to us (it has just joined our loop): then it is forgotten at once.
/// 2. If the peer's node ID is *lower* than ours, the peer should be the
///    central (`BLELinkRules`): we disconnect and ignore that peripheral —
///    unless it has left us without a link for `LinkSelector.lonelyAfter`
///    (its own cap may be full), in which case the connection manager
///    connects to it anyway (the lonely fallback).
/// 3. Otherwise the central writes its own node ID and tag to CTRL (the
///    peripheral refuses a foreign tag the same way), subscribes to
///    RX, and the link is up on both sides (peripheral side: on subscribe,
///    once it has the central's node ID from the CTRL write). The peripheral
///    refuses the CTRL write of a higher-ID central it already has a link
///    to; the central then gives up.
/// 4. Should a fallback link and a normal one to the same node both come up,
///    both ends keep the one with the lower node ID as central and drop the
///    other (the central of the dropped one cancels it). So a pair still
///    settles on exactly one link.
///
/// Frames are chunked with `Chunker` to each link's maximum write/update
/// length and reassembled per link. Sends queue per link and drain under
/// CoreBluetooth backpressure.
///
/// Connection manager: central-role links (including connects in progress)
/// are capped by `LinkSelector` (default 3). A discovered peer is connected
/// at once while below the cap; otherwise it's remembered. The selector
/// smooths each peer's RSSI (scan readings while unlinked, `readRSSI` once
/// linked). Every half `evaluationInterval` connected peers' RSSI is re-read
/// and the scan restarted (so iOS reports peers again with fresh RSSI), and
/// at most once per interval the selector may swap the weakest link (at
/// least `minLinkAge` old) for a peer that has been at least `hysteresisDB`
/// stronger on two evaluations in a row. Links that are some node's only path
/// (`setSolePathCheck`) are never the one dropped — checked again right
/// before cancelling. A candidate that is its node's only path is connected
/// even at the cap, up to `LinkSelector.ceiling`. Peripheral-role links
/// (lower node IDs connecting to us) aren't capped here: the other side's
/// own manager caps them.
///
/// Background (M4): the scan names our service explicitly (iOS only reports
/// a backgrounded peripheral's overflow-area UUID to such scans), and with
/// `restoresState` (iOS app) both managers carry restore identifiers so the
/// system keeps the radio state across a memory termination and relaunches
/// us into the background — see `BLERestoration` for what is reused.
///
/// Concurrency: both managers deliver delegate callbacks on `queue`, and
/// every public entry point hops onto `queue`, so all mutable state is
/// confined to it. That confinement is the safety argument for
/// `@unchecked Sendable`.
public final class BLETransport: NSObject, Transport, @unchecked Sendable {
    public static let capabilities = LinkCapabilities(
        maxFrameBytes: Envelope.headerSize + Envelope.maxPayload, approxKbps: 150, reliable: false
    )

    public let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation

    private let nodeId: NodeID
    /// Our loop's tags; nil = untagged (no loop), linking only to untagged peers.
    private let loopTags: LoopTags?
    private let queue = DispatchQueue(label: "entercom.ble")
    private var central: CBCentralManager?
    private var peripheral: CBPeripheralManager?
    private var rxCharacteristic: CBMutableCharacteristic?
    private var stopped = false
    /// Managers get restore identifiers (iOS, `bluetooth-central` /
    /// `-peripheral` background modes required).
    private let restoresState: Bool
    /// Restored connected peripherals, handshaken again once powered on.
    private var restoredForHandshake: [CBPeripheral] = []

    // Central-role state
    private var connecting: [UUID: CBPeripheral] = [:]
    /// When each entry of `connecting` began (`now()`), for `BLERestoration.staleConnects`.
    private var connectStarted: [UUID: TimeInterval] = [:]
    /// Entries of `connecting` adopted from state restoration.
    private var restoredConnects: Set<UUID> = []
    private var ignored: Set<UUID> = []
    /// Peripherals of another loop (CTRL tag mismatch): not connected again,
    /// not even as a lonely fallback, for 10 min or until our tag changes.
    private var foreign: ForeignPeers<UUID>
    /// Every peripheral seen recently, for connecting it later, and when it
    /// was last heard. Its RSSI lives in `selector`.
    private var discovered: [UUID: (peripheral: CBPeripheral, seen: TimeInterval)] = [:]
    private var selector: LinkSelector<UUID>
    private var evaluationTimer: DispatchSourceTimer?
    /// Whether a node would be cut off if our link to it dropped (set by
    /// the app from Messenger and, in AUTO, the composite). Nil: every link may go.
    private var isSolePath: (@Sendable (NodeID) -> Bool)?
    /// Whether the message layer has verified the node behind our links
    /// (`Messenger.isVerified`). Nil: any link counts (M2 behaviour).
    private var isVerified: (@Sendable (NodeID) -> Bool)?

    /// Central role: node ID of each peripheral whose CTRL we've read.
    private var peripheralNodes: [UUID: NodeID] = [:]

    // Peripheral-role state: node IDs learned from CTRL writes
    private var centralNodes: [UUID: NodeID] = [:]

    private var links: [LinkID: Link] = [:]

    private enum Role {
        case central(CBPeripheral, tx: CBCharacteristic)
        case peripheral(CBCentral)
    }

    private struct Outgoing {
        var chunks: [Data]
        var next = 0
        let done: CheckedContinuation<Void, any Error>
    }

    private struct Link {
        let id: LinkID
        let role: Role
        var isCentral: Bool { if case .central = role { true } else { false } }
        let peerNode: NodeID
        let maxChunk: Int
        var outbox: [Outgoing] = []
        var reassembler = Reassembler()
        var nextFrameKey: UInt16 = 0
    }

    /// - Parameters:
    ///   - loopTags: the loop's tags (`LoopTags(sealer:)`); nil links only
    ///     to untagged (M2 / no-loop) peers.
    ///   - selector: the central-link policy; injectable so its numbers can
    ///     change without touching CoreBluetooth code.
    ///   - restoresState: give both managers `BLERestoration`'s restore
    ///     identifiers (iOS only; ignored on macOS). Only one transport
    ///     at a time may use them, and the app must have the Bluetooth
    ///     background modes.
    public init(
        nodeId: NodeID, loopTags: LoopTags? = nil, selector: LinkSelector<UUID> = LinkSelector(),
        restoresState: Bool = false
    ) {
        self.restoresState = restoresState
        self.nodeId = nodeId
        self.loopTags = loopTags
        self.selector = selector
        foreign = ForeignPeers(tag: loopTags?.advertised())
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
        super.init()
    }

    public func start() {
        queue.async { [self] in
            guard central == nil, !stopped else { return }
            var centralOptions: [String: Any]?
            var peripheralOptions: [String: Any]?
            #if os(iOS)
            if restoresState {
                centralOptions = [CBCentralManagerOptionRestoreIdentifierKey: BLERestoration.centralIdentifier]
                peripheralOptions = [CBPeripheralManagerOptionRestoreIdentifierKey: BLERestoration.peripheralIdentifier]
            }
            #endif
            central = CBCentralManager(delegate: self, queue: queue, options: centralOptions)
            peripheral = CBPeripheralManager(delegate: self, queue: queue, options: peripheralOptions)
            startEvaluationTimer()
        }
    }

    /// Tells the connection manager which nodes it must not cut off: `check`
    /// returns true when dropping our BLE link to that node (or not opening
    /// one) would leave it unreachable — no other radio links to it and no
    /// other neighbour lists it (`Messenger.isSolePath`). Such links are
    /// pinned, such candidates admitted beyond the cap, and it is asked again
    /// right before any link is cancelled. Called on the BLE queue, so it
    /// must not block on an actor. Without one, no link is pinned.
    public func setSolePathCheck(_ check: @escaping @Sendable (NodeID) -> Bool) {
        queue.async { [self] in isSolePath = check }
    }

    /// Tells the transport which nodes the message layer has verified
    /// (`Messenger.isVerified`: in a sealed loop, the node's own hello has
    /// opened on a link to it). The CTRL node ID is only a claim, so the
    /// one-link-per-node rules — refusing a higher-ID central we already
    /// link to, not falling back to a lower-ID peripheral we already link
    /// to — count only links to verified nodes: a stranger who connected
    /// first claiming a member's ID can't keep the real member out. Called
    /// on the BLE queue; must not block. Without one, every link counts.
    public func setVerifiedCheck(_ check: @escaping @Sendable (NodeID) -> Bool) {
        queue.async { [self] in isVerified = check }
    }

    public func stop() {
        queue.sync {
            guard !stopped else { return }
            stopped = true
            evaluationTimer?.cancel()
            evaluationTimer = nil
            central?.stopScan()
            for p in connecting.values { central?.cancelPeripheralConnection(p) }
            for link in links.values {
                if case .central(let p, _) = link.role { central?.cancelPeripheralConnection(p) }
                for out in link.outbox { out.done.resume(throwing: TransportError.stopped) }
            }
            peripheral?.stopAdvertising()
            peripheral?.removeAllServices()
            links.removeAll()
            connecting.removeAll()
            discovered.removeAll()
            restoredForHandshake.removeAll()
            continuation.finish()
            // Let the managers go now: the next transport (a loop switch)
            // creates its own under the same restore identifiers, and two
            // live managers sharing one is undefined.
            central?.delegate = nil
            peripheral?.delegate = nil
            central = nil
            peripheral = nil
        }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        guard frame.count <= Self.capabilities.maxFrameBytes else { throw TransportError.frameTooLarge }
        try await withCheckedThrowingContinuation { (done: CheckedContinuation<Void, any Error>) in
            queue.async { [self] in
                guard !stopped else { return done.resume(throwing: TransportError.stopped) }
                guard var l = links[link] else { return done.resume(throwing: TransportError.noSuchLink) }
                let chunks = Chunker.split(frame, frameKey: l.nextFrameKey, maxChunkBytes: l.maxChunk)
                l.nextFrameKey &+= 1
                l.outbox.append(Outgoing(chunks: chunks, done: done))
                links[link] = l
                pump(link)
            }
        }
    }

    // MARK: - Shared helpers (on `queue`)

    private static func now() -> TimeInterval { ProcessInfo.processInfo.systemUptime }

    /// Our CTRL value now: node ID and today's tag (computed per read, so
    /// it rolls over at UTC midnight by itself).
    private func ctrlValue() -> Data { BLECtrl.encode(node: nodeId, tag: loopTags?.advertised()) }

    /// We hold a link to `node` and the message layer has verified `node`.
    private func hasVerifiedLink(to node: NodeID) -> Bool {
        links.values.contains { $0.peerNode == node } && (isVerified?(node) ?? true)
    }

    private func linkUp(_ link: Link) {
        // Re-raising an existing link ID (e.g. re-subscribe) must not overwrite
        // it silently: that would strand its queued sends. Down it first so
        // they resume with `.linkLost`.
        if links[link.id] != nil { linkDown(link.id) }
        let others = links.values.filter { $0.peerNode == link.peerNode && $0.id != link.id }
        // A fallback link and a normal one to the same node: the one with the
        // lower node ID as central stays (the other end decides the same).
        let keepCentral = BLELinkRules.keepsOurCentralLink(us: nodeId, peer: link.peerNode)
        if link.isCentral != keepCentral, others.contains(where: { $0.isCentral == keepCentral }) {
            return retire(link)
        }
        links[link.id] = link
        EntercomLog.ble.notice(
            "linkUp \(link.id.raw, privacy: .public) node \(link.peerNode.description, privacy: .public)"
        )
        // The CTRL handshake already told us who this is.
        continuation.yield(.linkUp(LinkInfo(id: link.id, capabilities: Self.capabilities, peer: link.peerNode)))
        // Up before down: over the composite, the node never looks unreachable.
        // A newer link in the same role replaces a stale one.
        for other in others { retire(other) }
    }

    /// Takes a surplus link out of use. Only a central can close the
    /// connection; a peripheral-role link is just dropped here, and its
    /// central (applying the same rule) cancels it.
    private func retire(_ link: Link) {
        if case .central(let p, _) = link.role { central?.cancelPeripheralConnection(p) }
        linkDown(link.id)
    }

    private func linkDown(_ id: LinkID) {
        guard let link = links.removeValue(forKey: id) else { return }
        EntercomLog.ble.notice("linkDown \(id.raw, privacy: .public)")
        for out in link.outbox { out.done.resume(throwing: TransportError.linkLost) }
        continuation.yield(.linkDown(id))
    }

    private func ingest(_ chunk: Data, on id: LinkID) {
        guard var link = links[id] else { return }
        let frame = link.reassembler.ingest(chunk, now: Self.now())
        links[id] = link
        if let frame { continuation.yield(.frame(id, frame)) }
    }

    /// Writes queued chunks until CoreBluetooth pushes back; resumed by the
    /// ready-to-send callbacks.
    private func pump(_ id: LinkID) {
        guard var link = links[id] else { return }
        // Looked up once, outside the loop: an early `return` mid-loop would
        // skip `links[id] = link` below after continuations were already
        // resumed, and they'd be resumed again later (a crash).
        let rx = rxCharacteristic, pm = peripheral
        while !link.outbox.isEmpty {
            let chunk = link.outbox[0].chunks[link.outbox[0].next]
            let accepted: Bool
            switch link.role {
            case .central(let p, let tx):
                accepted = p.canSendWriteWithoutResponse
                if accepted { p.writeValue(chunk, for: tx, type: .withoutResponse) }
            case .peripheral(let c):
                if let rx, let pm {
                    accepted = pm.updateValue(chunk, for: rx, onSubscribedCentrals: [c])
                } else {
                    accepted = false
                }
            }
            guard accepted else { break }
            link.outbox[0].next += 1
            if link.outbox[0].next == link.outbox[0].chunks.count {
                link.outbox.removeFirst().done.resume()
            }
        }
        links[id] = link
    }

    /// Restarts the scan now instead of at the next evaluation (every few
    /// seconds): a joiner that just put the loop on air finds its riders at
    /// once — also after the pairing radio's own scan stopped, which on iOS
    /// can leave this one's reports coalesced. No-op until powered on (the
    /// power-on starts a scan anyway).
    public func rescan() {
        queue.async { [self] in restartScan() }
    }

    private func restartScan() {
        guard let central, central.state == .poweredOn, !stopped else { return }
        central.stopScan()
        central.scanForPeripherals(withServices: [EntercomGATT.service])
    }

    // MARK: - Connection manager (on `queue`)

    /// Central links held or being set up: what the cap counts.
    private var centralPeers: [UUID: CBPeripheral] {
        var peers = connecting
        for link in links.values {
            if case .central(let p, _) = link.role { peers[p.identifier] = p }
        }
        return peers
    }

    /// Fires at half the evaluation interval, so timer jitter can't make the
    /// selector's once-per-interval gate skip every other tick.
    private func startEvaluationTimer() {
        let timer = DispatchSource.makeTimerSource(queue: queue)
        let period = selector.evaluationInterval / 2
        timer.schedule(deadline: .now() + period, repeating: period)
        timer.setEventHandler { [weak self] in self?.evaluateLinks() }
        timer.resume()
        evaluationTimer = timer
    }

    private func evaluateLinks() {
        guard !stopped, let central, central.state == .poweredOn else { return }
        let now = Self.now()
        // A new UTC day (new tags): yesterday's strangers get another look.
        foreign.note(tag: loopTags?.advertised())
        // Connections stuck mid-GATT (or restored) for over 10 s give their
        // slot back; plain pending connects stay armed (they reconnect us
        // while suspended).
        connectStarted = connectStarted.filter { connecting[$0.key] != nil }
        restoredConnects = restoredConnects.filter { connecting[$0] != nil }
        let pending = connectStarted.reduce(into: [UUID: BLERestoration.PendingConnect]()) { out, entry in
            out[entry.key] = BLERestoration.PendingConnect(
                started: entry.value, connected: connecting[entry.key]?.state == .connected,
                restored: restoredConnects.contains(entry.key)
            )
        }
        for id in BLERestoration.staleConnects(pending, now: now) {
            guard let p = connecting.removeValue(forKey: id) else { continue }
            connectStarted[id] = nil
            restoredConnects.remove(id)
            EntercomLog.ble.notice("connect timed out \(id.uuidString, privacy: .public)")
            selector.linkDown(id)
            central.cancelPeripheralConnection(p)
        }
        let held = centralPeers
        for p in held.values where p.state == .connected { p.readRSSI() }
        // Peers not heard for three intervals have probably left.
        let staleAfter = 3 * selector.evaluationInterval
        for (id, entry) in discovered where held[id] == nil && now - entry.seen > staleAfter {
            discovered[id] = nil
            selector.forget(id)
        }

        let connected = Set(held.keys)
        // Peers we're already linked to in either role aren't candidates.
        // Ones we backed off from stay in: the selector holds them back
        // until they turn lonely.
        let linkedNodes = Set(links.values.map(\.peerNode))
        let candidates = Set(discovered.keys.filter { id in
            held[id] == nil && !(peripheralNodes[id].map(linkedNodes.contains) ?? false)
        })
        var pinned: Set<UUID> = [], solePath: Set<UUID> = []
        if let isSolePath {
            for link in links.values {
                if case .central(let p, _) = link.role, isSolePath(link.peerNode) { pinned.insert(p.identifier) }
            }
            for id in candidates {
                if let node = peripheralNodes[id], isSolePath(node) { solePath.insert(id) }
            }
        }
        switch selector.evaluate(now: now, connected: connected, candidates: candidates, pinned: pinned, solePath: solePath) {
        case .connect(let id)?:
            connectDiscovered(id)
        case .swap(let drop, let add)?:
            if cancelIfDroppable(held[drop]) { connectDiscovered(add) }
        case .disconnect(let id)?:
            cancelIfDroppable(held[id])
        case nil:
            break
        }
        // Re-reports every peer in range with fresh RSSI (iOS coalesces
        // repeat discoveries within one scan).
        restartScan()
    }

    /// Cancels the central link or connect to `p` — unless, by now, its node
    /// has turned out to be someone's only path (the evaluation's pinning
    /// may be up to a presence period old). Returns whether it was cancelled.
    @discardableResult
    private func cancelIfDroppable(_ p: CBPeripheral?) -> Bool {
        guard let p else { return false }
        if let isSolePath, let node = peripheralNodes[p.identifier], isSolePath(node) { return false }
        central?.cancelPeripheralConnection(p)
        return true
    }

    private func connectDiscovered(_ id: UUID) {
        guard let p = discovered[id]?.peripheral, connecting[id] == nil else { return }
        connecting[id] = p
        connectStarted[id] = Self.now()
        p.delegate = self
        central?.connect(p)
    }

    private static func centralLinkID(_ p: CBPeripheral) -> LinkID { LinkID("ble-c-\(p.identifier.uuidString)") }
    private static func peripheralLinkID(_ c: CBCentral) -> LinkID { LinkID("ble-p-\(c.identifier.uuidString)") }
}

// MARK: - Central role

extension BLETransport: CBCentralManagerDelegate, CBPeripheralDelegate {
    /// CoreBluetooth drops every connection on Bluetooth power-off/reset
    /// without per-connection `didDisconnect` callbacks, so central-role links
    /// and pending connects are torn down here. Scanning resumes on power-on.
    public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard central.state == .poweredOn else {
            for id in centralPeers.keys { selector.linkDown(id) }
            connecting.removeAll()
            let ids = links.values.compactMap { link -> LinkID? in
                if case .central = link.role { link.id } else { nil }
            }
            for id in ids { linkDown(id) }
            return
        }
        rehandshakeRestored()
        restartScan()
    }

    /// Restored connected peripherals: the handshake again on the kept
    /// connection (see `BLERestoration`). Runs once powered on.
    private func rehandshakeRestored() {
        let restored = restoredForHandshake
        restoredForHandshake = []
        for p in restored where p.state == .connected && !stopped {
            EntercomLog.lifecycle.notice("ble restore: handshake again \(p.identifier.uuidString, privacy: .public)")
            connecting[p.identifier] = p
            connectStarted[p.identifier] = Self.now()
            restoredConnects.insert(p.identifier)
            p.discoverServices([EntercomGATT.service])
        }
    }

    #if os(iOS)
    /// Relaunched by the system (or created while it still kept state for
    /// our identifier): adopt what it preserved. Called before
    /// `centralManagerDidUpdateState`.
    public func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        let restored = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] ?? []
        let scanning = (dict[CBCentralManagerRestoredStateScanServicesKey] as? [CBUUID])?.map(\.uuidString) ?? []
        EntercomLog.lifecycle.notice(
            "ble restore central: \(restored.count) peripheral(s), scan \(scanning, privacy: .public)"
        )
        guard !stopped else { return }
        let byId = Dictionary(restored.map { ($0.identifier, $0) }, uniquingKeysWith: { first, _ in first })
        let plan = BLERestoration.plan(restored.map { (id: $0.identifier, state: Self.restorationState($0.state)) })
        let now = Self.now()
        for id in plan.rehandshake + plan.awaitConnect {
            guard let p = byId[id] else { continue }
            p.delegate = self
            discovered[id] = (p, now)
        }
        for id in plan.awaitConnect {
            connecting[id] = byId[id]
            connectStarted[id] = now
            restoredConnects.insert(id)
        }
        restoredForHandshake = plan.rehandshake.compactMap { byId[$0] }
        for id in plan.forget { if let p = byId[id] { central.cancelPeripheralConnection(p) } }
        EntercomLog.lifecycle.notice(
            "ble restore plan: \(plan.rehandshake.count) handshake, \(plan.awaitConnect.count) pending, \(plan.forget.count) forgotten"
        )
    }
    #endif

    static func restorationState(_ state: CBPeripheralState) -> BLERestoration.PeripheralState {
        switch state {
        case .connected: .connected
        case .connecting: .connecting
        case .disconnecting: .disconnecting
        case .disconnected: .disconnected
        @unknown default: .disconnected
        }
    }

    public func centralManager(
        _ central: CBCentralManager, didDiscover p: CBPeripheral,
        advertisementData: [String: Any], rssi RSSI: NSNumber
    ) {
        let id = p.identifier
        guard !stopped, !foreign.contains(id, now: Self.now()) else { return }
        // CoreBluetooth reports 127 when RSSI isn't available.
        if RSSI.intValue != 127 { selector.observe(id, rssi: RSSI.intValue, from: .scan) }
        discovered[id] = (p, Self.now())
        // Peers we backed off from are only reconnected by an evaluation, once lonely.
        guard !ignored.contains(id), connecting[id] == nil, links[Self.centralLinkID(p)] == nil,
              selector.admits(connectedCount: centralPeers.count) else { return }
        connectDiscovered(id)
    }

    public func centralManager(_ central: CBCentralManager, didConnect p: CBPeripheral) {
        p.discoverServices([EntercomGATT.service])
    }

    public func centralManager(_ central: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        connecting[p.identifier] = nil
        selector.linkDown(p.identifier)
        restartScan()
    }

    public func centralManager(_ central: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) {
        connecting[p.identifier] = nil
        selector.linkDown(p.identifier)
        linkDown(Self.centralLinkID(p))
        restartScan()
    }

    /// Another loop's phone: not connected again for a while (`foreign`).
    private func markForeign(_ p: CBPeripheral, ctrl: Data? = nil) {
        EntercomLog.ble.notice("markForeign \(p.identifier.uuidString, privacy: .public)")
        foreign.insert(p.identifier, node: BLECtrl.decode(ctrl)?.node, now: Self.now())
        discovered[p.identifier] = nil
        selector.forget(p.identifier)
    }

    /// A central with our tag wrote CTRL: that phone is in our loop now (a
    /// rider who just joined, refused a moment ago under its old loop's
    /// tag). Forget its foreign marks — by identifier and by node — and lift
    /// `ignored` only where it was foreign (`ForeignPeers.forgetJoined`).
    private func forgetForeign(_ id: UUID, node: NodeID) {
        let before = foreign.count
        ForeignPeers.forgetJoined(id, node: node, foreign: &foreign, ignored: &ignored)
        if foreign.count != before {
            EntercomLog.ble.notice("foreign cleared for node \(node.description, privacy: .public)")
        }
    }

    private func abandon(_ p: CBPeripheral, ignore: Bool = false) {
        if ignore { ignored.insert(p.identifier) }
        central?.cancelPeripheralConnection(p)
    }

    public func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil, let service = p.services?.first(where: { $0.uuid == EntercomGATT.service }) else {
            return abandon(p)
        }
        p.discoverCharacteristics([EntercomGATT.tx, EntercomGATT.rx, EntercomGATT.ctrl], for: service)
    }

    public func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard error == nil, let ctrl = service.characteristics?.first(where: { $0.uuid == EntercomGATT.ctrl }) else {
            return abandon(p)
        }
        p.readValue(for: ctrl)
    }

    private func characteristic(_ uuid: CBUUID, of p: CBPeripheral) -> CBCharacteristic? {
        p.services?.first { $0.uuid == EntercomGATT.service }?.characteristics?.first { $0.uuid == uuid }
    }

    public func peripheral(_ p: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        switch characteristic.uuid {
        case EntercomGATT.ctrl:
            guard error == nil else { return abandon(p) }
            let now = Self.now()
            // Lower node ID should be central. If the peer is lower, it will
            // connect to us instead: back off — unless it hasn't for too long
            // and we still have no verified link to it (the lonely fallback).
            let decision = BLELinkRules.onCtrlRead(
                characteristic.value, us: nodeId, tags: loopTags, lonely: selector.isLonely(p.identifier, now: now),
                verifiedLink: hasVerifiedLink(to:)
            )
            EntercomLog.ble.notice(
                "ctrl read \(p.identifier.uuidString, privacy: .public): \(String(describing: decision), privacy: .public)"
            )
            switch decision {
            case .malformed:
                return abandon(p)
            case .foreignLoop:
                // Another loop's phone: leave it alone for a while.
                markForeign(p, ctrl: characteristic.value)
                return abandon(p)
            case .backOff(let peerNode):
                peripheralNodes[p.identifier] = peerNode
                selector.deferToPeer(p.identifier, now: now)
                return abandon(p, ignore: true)
            case .proceed(let peerNode):
                peripheralNodes[p.identifier] = peerNode
            }
            p.writeValue(ctrlValue(), for: characteristic, type: .withResponse)
        case EntercomGATT.rx:
            guard error == nil, let value = characteristic.value else { return }
            ingest(value, on: Self.centralLinkID(p))
        default:
            break
        }
    }

    public func peripheral(_ p: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == EntercomGATT.ctrl else { return }
        // The peripheral refused our tag: another loop after all (or a day
        // skew beyond a day). Ignored like a foreign CTRL read.
        if (error as? CBATTError)?.code == .insufficientAuthorization {
            markForeign(p)
            return abandon(p)
        }
        guard error == nil, let rx = self.characteristic(EntercomGATT.rx, of: p) else { return abandon(p) }
        p.setNotifyValue(true, for: rx)
    }

    public func peripheral(_ p: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == EntercomGATT.rx else { return }
        guard error == nil, characteristic.isNotifying,
              let tx = self.characteristic(EntercomGATT.tx, of: p),
              let ctrl = self.characteristic(EntercomGATT.ctrl, of: p),
              let peerNode = BLECtrl.decode(ctrl.value)?.node else { return abandon(p) }
        connecting[p.identifier] = nil
        selector.linkUp(p.identifier, now: Self.now())
        linkUp(Link(
            id: Self.centralLinkID(p), role: .central(p, tx: tx), peerNode: peerNode,
            maxChunk: p.maximumWriteValueLength(for: .withoutResponse)
        ))
    }

    /// The peer's `stop()` removed our service (it switched transport), but a
    /// peripheral manager can't drop the connection itself. Cancelling here
    /// triggers didDisconnect → linkDown → rescan.
    public func peripheral(_ p: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        EntercomLog.ble.notice(
            "didModifyServices \(p.identifier.uuidString, privacy: .public): \(invalidatedServices.map(\.uuid.uuidString), privacy: .public)"
        )
        if invalidatedServices.contains(where: { $0.uuid == EntercomGATT.service }) { abandon(p) }
    }

    public func peripheral(_ p: CBPeripheral, didReadRSSI RSSI: NSNumber, error: Error?) {
        guard error == nil, RSSI.intValue != 127 else { return }
        selector.observe(p.identifier, rssi: RSSI.intValue, from: .read)
        discovered[p.identifier] = (p, Self.now())
    }

    public func peripheralIsReady(toSendWriteWithoutResponse p: CBPeripheral) {
        pump(Self.centralLinkID(p))
    }
}

// MARK: - Peripheral role

extension BLETransport: CBPeripheralManagerDelegate {
    /// As on the central side, power-off/reset drops every subscriber and the
    /// published service without per-connection callbacks. Clearing
    /// `rxCharacteristic` lets the power-on path below re-publish the service.
    public func peripheralManagerDidUpdateState(_ pm: CBPeripheralManager) {
        guard pm.state == .poweredOn else {
            rxCharacteristic = nil
            centralNodes.removeAll()
            let ids = links.values.compactMap { link -> LinkID? in
                if case .peripheral = link.role { link.id } else { nil }
            }
            for id in ids { linkDown(id) }
            return
        }
        guard rxCharacteristic == nil, !stopped else { return }
        let tx = CBMutableCharacteristic(
            type: EntercomGATT.tx, properties: [.writeWithoutResponse], value: nil, permissions: [.writeable]
        )
        let rx = CBMutableCharacteristic(type: EntercomGATT.rx, properties: [.notify], value: nil, permissions: [])
        let ctrl = CBMutableCharacteristic(
            type: EntercomGATT.ctrl, properties: [.read, .write], value: nil, permissions: [.readable, .writeable]
        )
        let service = CBMutableService(type: EntercomGATT.service, primary: true)
        service.characteristics = [tx, rx, ctrl]
        rxCharacteristic = rx
        // Power cycles re-run this setup; without clearing, the old service
        // would be published twice.
        pm.removeAllServices()
        pm.add(service)
    }

    #if os(iOS)
    /// Relaunched by the system: the published service and its subscribers
    /// were kept, but not the node IDs their CTRL writes told the old
    /// process. Nothing is adopted: `peripheralManagerDidUpdateState`
    /// (called next) replaces the service with a fresh one, so the far
    /// ends' centrals drop their stale links and handshake again.
    public func peripheralManager(_ pm: CBPeripheralManager, willRestoreState dict: [String: Any]) {
        let services = dict[CBPeripheralManagerRestoredStateServicesKey] as? [CBMutableService] ?? []
        let subscribers = services.flatMap { $0.characteristics ?? [] }
            .compactMap { ($0 as? CBMutableCharacteristic)?.subscribedCentrals?.count }.reduce(0, +)
        EntercomLog.lifecycle.notice(
            "ble restore peripheral: \(services.count) service(s), \(subscribers) subscriber(s); republishing"
        )
    }
    #endif

    public func peripheralManager(_ pm: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard error == nil, !stopped else { return }
        pm.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [EntercomGATT.service]])
    }

    public func peripheralManager(_ pm: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        guard request.characteristic.uuid == EntercomGATT.ctrl else {
            return pm.respond(to: request, withResult: .requestNotSupported)
        }
        let value = ctrlValue()
        guard request.offset <= value.count else { return pm.respond(to: request, withResult: .invalidOffset) }
        request.value = value.subdata(in: request.offset..<value.count)
        pm.respond(to: request, withResult: .success)
    }

    public func peripheralManager(_ pm: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        var ctrlResult: CBATTError.Code?
        for request in requests {
            switch request.characteristic.uuid {
            case EntercomGATT.ctrl:
                // A higher-ID central is a lonely fallback: refused if we
                // already hold a verified link to that node (one link per pair).
                let decision = BLELinkRules.onCtrlWrite(
                    request.value, us: nodeId, tags: loopTags, verifiedLink: hasVerifiedLink(to:)
                )
                EntercomLog.ble.notice(
                    "ctrl write \(request.central.identifier.uuidString, privacy: .public): \(String(describing: decision), privacy: .public)"
                )
                switch decision {
                case .accept(let node):
                    centralNodes[request.central.identifier] = node
                    ctrlResult = ctrlResult ?? .success
                    forgetForeign(request.central.identifier, node: node)
                case .foreignLoop:
                    // Another loop's central: refused, so it gives up the link.
                    ctrlResult = .insufficientAuthorization
                case .duplicate:
                    ctrlResult = .unlikelyError
                case .malformed:
                    ctrlResult = .invalidAttributeValueLength
                }
            case EntercomGATT.tx:
                if let value = request.value { ingest(value, on: Self.peripheralLinkID(request.central)) }
            default:
                break
            }
        }
        // CoreBluetooth expects exactly one response per batch, to the first request.
        if let ctrlResult, let first = requests.first { pm.respond(to: first, withResult: ctrlResult) }
    }

    public func peripheralManager(_ pm: CBPeripheralManager, central c: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        guard characteristic.uuid == EntercomGATT.rx, let peerNode = centralNodes[c.identifier] else { return }
        linkUp(Link(
            id: Self.peripheralLinkID(c), role: .peripheral(c), peerNode: peerNode,
            maxChunk: c.maximumUpdateValueLength
        ))
    }

    public func peripheralManager(_ pm: CBPeripheralManager, central c: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        guard characteristic.uuid == EntercomGATT.rx else { return }
        centralNodes[c.identifier] = nil
        linkDown(Self.peripheralLinkID(c))
    }

    public func peripheralManagerIsReady(toUpdateSubscribers pm: CBPeripheralManager) {
        for (id, link) in links {
            if case .peripheral = link.role { pump(id) }
        }
    }
}
