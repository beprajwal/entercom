@preconcurrency import CoreBluetooth
import EntercomCore
import Foundation

/// GATT contract for pairing mode (M3 spec §2): its own service, so an
/// inviter can run it beside the loop's `BLETransport`.
enum PairingGATT {
    nonisolated(unsafe) static let service = CBUUID(string: "E5C0DE02-0101-4B45-9E10-EA75C0DE0002")
    /// read: the inviter's advertisement, `nonce(8) · pairingTag(4)`.
    nonisolated(unsafe) static let advert = CBUUID(string: "E5C0DE02-0102-4B45-9E10-EA75C0DE0002")
    /// write-without-response, joiner → inviter (chunked frames).
    nonisolated(unsafe) static let tx = CBUUID(string: "E5C0DE02-0103-4B45-9E10-EA75C0DE0002")
    /// notify, inviter → joiner (chunked frames).
    nonisolated(unsafe) static let rx = CBUUID(string: "E5C0DE02-0104-4B45-9E10-EA75C0DE0002")
}

/// `PairingRadio` over BLE GATT.
///
/// - Inviter (peripheral role only): publishes the pairing service, whose
///   ADVERT characteristic reads as `PairingInviter.advertisement`; a joiner
///   subscribing to RX is a link.
/// - Joiner (central role only): scans for the pairing service, connects to
///   each phone found, reads ADVERT (`discovered`) and disconnects — iOS
///   can't put 12 custom bytes in a BLE advertisement, so reading is the
///   only way. A phone is read again once its last read is `ProbeLog.ttl`
///   (15 s) old, so a new code shown on the same phone is seen.
///   `connect(to:)` reconnects to the chosen one and subscribes: that is
///   the link. If that fails before the link is up, `connectFailed`.
///
/// Frames are chunked with `Chunker` like the loop transport's, but there
/// is no link selection, cap or RSSI policy: pairing is one short exchange.
///
/// Device-only questions (no unit tests drive CoreBluetooth): whether an
/// app may advertise this service from a second `CBPeripheralManager` while
/// `BLETransport` advertises its own, and how quickly iOS reports a phone
/// that just entered pairing mode.
///
/// Concurrency: as `BLETransport`, everything is confined to `queue` —
/// hence `@unchecked Sendable`.
public final class BLEPairingRadio: NSObject, PairingRadio, @unchecked Sendable {
    public let events: AsyncStream<PairingRadioEvent>
    private let continuation: AsyncStream<PairingRadioEvent>.Continuation
    private let role: PairingRole
    private let queue = DispatchQueue(label: "entercom.ble.pair")
    private var central: CBCentralManager?
    private var peripheralManager: CBPeripheralManager?
    private var rxCharacteristic: CBMutableCharacteristic?
    private var stopped = false

    // Joiner state
    private var known: [UUID: CBPeripheral] = [:]
    /// Peripherals whose ADVERT was read (or is being read) recently.
    private var probed = ProbeLog<UUID>()
    private var chosen: UUID?
    /// Probe connections we've asked CoreBluetooth to close: their
    /// disconnect is expected, not a failure of the chosen inviter.
    private var cancelling: Set<UUID> = []

    private struct Link {
        let id: LinkID
        let send: (Data) -> Bool
        let maxChunk: Int
        var outbox: [(chunks: [Data], next: Int, done: CheckedContinuation<Void, any Error>)] = []
        var reassembler = Reassembler()
        var nextKey: UInt16 = 0
    }

    private var links: [LinkID: Link] = [:]

    public init(role: PairingRole) {
        self.role = role
        (events, continuation) = AsyncStream.makeStream(of: PairingRadioEvent.self)
        super.init()
    }

    public func start() {
        queue.async { [self] in
            guard !stopped, central == nil, peripheralManager == nil else { return }
            switch role {
            case .inviter: peripheralManager = CBPeripheralManager(delegate: self, queue: queue)
            case .joiner: central = CBCentralManager(delegate: self, queue: queue)
            }
        }
    }

    public func stop() {
        queue.sync {
            guard !stopped else { return }
            stopped = true
            central?.stopScan()
            for p in known.values { central?.cancelPeripheralConnection(p) }
            peripheralManager?.stopAdvertising()
            peripheralManager?.removeAllServices()
            for link in links.values {
                for out in link.outbox { out.done.resume(throwing: TransportError.stopped) }
            }
            links.removeAll()
            continuation.finish()
        }
    }

    public func connect(to peer: PairingPeer) {
        queue.async { [self] in
            guard !stopped, case .joiner = role else { return }
            guard let uuid = UUID(uuidString: peer.raw), let p = known[uuid] else {
                continuation.yield(.connectFailed(peer))
                return
            }
            chosen = uuid
            if cancelling.contains(uuid) {
                // The probe's disconnect is on its way: reconnect once it lands.
            } else if p.state == .connected, let rx = characteristic(PairingGATT.rx, of: p) {
                p.setNotifyValue(true, for: rx)
            } else {
                central?.connect(p)
            }
        }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        try await withCheckedThrowingContinuation { (done: CheckedContinuation<Void, any Error>) in
            queue.async { [self] in
                guard !stopped else { return done.resume(throwing: TransportError.stopped) }
                guard var l = links[link] else { return done.resume(throwing: TransportError.noSuchLink) }
                l.outbox.append((Chunker.split(frame, frameKey: l.nextKey, maxChunkBytes: l.maxChunk), 0, done))
                l.nextKey &+= 1
                links[link] = l
                pump(link)
            }
        }
    }

    // MARK: - On `queue`

    private func pump(_ id: LinkID) {
        guard var link = links[id] else { return }
        while !link.outbox.isEmpty {
            let chunk = link.outbox[0].chunks[link.outbox[0].next]
            guard link.send(chunk) else { break }
            link.outbox[0].next += 1
            if link.outbox[0].next == link.outbox[0].chunks.count { link.outbox.removeFirst().done.resume() }
        }
        links[id] = link
    }

    private func linkUp(_ link: Link, peer: PairingPeer) {
        if links[link.id] != nil { linkDown(link.id) }
        links[link.id] = link
        continuation.yield(.linkUp(link.id, peer))
    }

    private func linkDown(_ id: LinkID) {
        guard let link = links.removeValue(forKey: id) else { return }
        for out in link.outbox { out.done.resume(throwing: TransportError.linkLost) }
        continuation.yield(.linkDown(id))
    }

    private func ingest(_ chunk: Data, on id: LinkID) {
        guard var link = links[id] else { return }
        let frame = link.reassembler.ingest(chunk, now: ProcessInfo.processInfo.systemUptime)
        links[id] = link
        if let frame { continuation.yield(.frame(id, frame)) }
    }

    private func characteristic(_ uuid: CBUUID, of p: CBPeripheral) -> CBCharacteristic? {
        p.services?.first { $0.uuid == PairingGATT.service }?.characteristics?.first { $0.uuid == uuid }
    }

    private static func centralLink(_ p: CBPeripheral) -> LinkID { LinkID("ble-pair-c-\(p.identifier.uuidString)") }
    private static func peripheralLink(_ c: CBCentral) -> LinkID { LinkID("ble-pair-p-\(c.identifier.uuidString)") }
}

// MARK: - Joiner (central)

extension BLEPairingRadio: CBCentralManagerDelegate, CBPeripheralDelegate {
    public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard central.state == .poweredOn, !stopped else {
            for id in links.keys { linkDown(id) }
            return
        }
        central.scanForPeripherals(withServices: [PairingGATT.service])
    }

    public func centralManager(
        _ central: CBCentralManager, didDiscover p: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber
    ) {
        guard !stopped, chosen != p.identifier,
              probed.shouldProbe(p.identifier, now: ProcessInfo.processInfo.systemUptime) else { return }
        known[p.identifier] = p
        p.delegate = self
        central.connect(p)
    }

    public func centralManager(_ central: CBCentralManager, didConnect p: CBPeripheral) {
        p.discoverServices([PairingGATT.service])
    }

    public func centralManager(_ central: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        if chosen == p.identifier { return chosenFailed(p) }
        probed.forget(p.identifier) // let a later scan try again
    }

    public func centralManager(_ central: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) {
        if cancelling.remove(p.identifier) != nil {
            // A probe we closed; if it has since been chosen, reconnect.
            if chosen == p.identifier { central.connect(p) }
            return
        }
        let id = Self.centralLink(p)
        if links[id] != nil {
            if chosen == p.identifier { chosen = nil }
            return linkDown(id)
        }
        // The chosen inviter went away before its link came up (setup
        // failed, or it dropped us).
        if chosen == p.identifier { chosenFailed(p) }
    }

    /// `connect(to:)` didn't give a link: the guest moves on.
    private func chosenFailed(_ p: CBPeripheral) {
        chosen = nil
        probed.forget(p.identifier)
        continuation.yield(.connectFailed(PairingPeer(p.identifier.uuidString)))
    }

    public func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil, let service = p.services?.first(where: { $0.uuid == PairingGATT.service }) else {
            return central?.cancelPeripheralConnection(p) ?? ()
        }
        p.discoverCharacteristics([PairingGATT.advert, PairingGATT.tx, PairingGATT.rx], for: service)
    }

    public func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard error == nil else { return central?.cancelPeripheralConnection(p) ?? () }
        if chosen == p.identifier, let rx = characteristic(PairingGATT.rx, of: p) {
            p.setNotifyValue(true, for: rx)
        } else if let advert = characteristic(PairingGATT.advert, of: p) {
            p.readValue(for: advert)
        }
    }

    public func peripheral(_ p: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        switch characteristic.uuid {
        case PairingGATT.advert:
            if error == nil, let value = characteristic.value {
                continuation.yield(.discovered(PairingPeer(p.identifier.uuidString), advertisement: value))
            }
            // Probe done; `connect(to:)` reconnects (once this disconnect
            // has landed, see `cancelling`).
            if chosen != p.identifier {
                cancelling.insert(p.identifier)
                central?.cancelPeripheralConnection(p)
            }
        case PairingGATT.rx:
            if error == nil, let value = characteristic.value { ingest(value, on: Self.centralLink(p)) }
        default:
            break
        }
    }

    public func peripheral(_ p: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == PairingGATT.rx, error == nil, characteristic.isNotifying,
              let tx = self.characteristic(PairingGATT.tx, of: p) else { return }
        let maxChunk = p.maximumWriteValueLength(for: .withoutResponse)
        linkUp(Link(id: Self.centralLink(p), send: { [weak p] chunk in
            guard let p, p.canSendWriteWithoutResponse else { return false }
            p.writeValue(chunk, for: tx, type: .withoutResponse)
            return true
        }, maxChunk: maxChunk), peer: PairingPeer(p.identifier.uuidString))
    }

    public func peripheralIsReady(toSendWriteWithoutResponse p: CBPeripheral) {
        pump(Self.centralLink(p))
    }
}

// MARK: - Inviter (peripheral)

extension BLEPairingRadio: CBPeripheralManagerDelegate {
    public func peripheralManagerDidUpdateState(_ pm: CBPeripheralManager) {
        guard pm.state == .poweredOn, !stopped, case .inviter(let advertisement) = role else {
            rxCharacteristic = nil
            for id in links.keys { linkDown(id) }
            return
        }
        guard rxCharacteristic == nil else { return }
        let advert = CBMutableCharacteristic(
            type: PairingGATT.advert, properties: [.read], value: advertisement, permissions: [.readable]
        )
        let tx = CBMutableCharacteristic(
            type: PairingGATT.tx, properties: [.writeWithoutResponse], value: nil, permissions: [.writeable]
        )
        let rx = CBMutableCharacteristic(type: PairingGATT.rx, properties: [.notify], value: nil, permissions: [])
        let service = CBMutableService(type: PairingGATT.service, primary: true)
        service.characteristics = [advert, tx, rx]
        rxCharacteristic = rx
        pm.removeAllServices()
        pm.add(service)
    }

    public func peripheralManager(_ pm: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard error == nil, !stopped else { return }
        pm.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [PairingGATT.service]])
    }

    public func peripheralManager(_ pm: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for request in requests where request.characteristic.uuid == PairingGATT.tx {
            if let value = request.value { ingest(value, on: Self.peripheralLink(request.central)) }
        }
    }

    public func peripheralManager(_ pm: CBPeripheralManager, central c: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        guard characteristic.uuid == PairingGATT.rx, let rx = rxCharacteristic else { return }
        linkUp(Link(id: Self.peripheralLink(c), send: { [weak pm] chunk in
            pm?.updateValue(chunk, for: rx, onSubscribedCentrals: [c]) ?? false
        }, maxChunk: c.maximumUpdateValueLength), peer: PairingPeer(c.identifier.uuidString))
    }

    public func peripheralManager(_ pm: CBPeripheralManager, central c: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        guard characteristic.uuid == PairingGATT.rx else { return }
        linkDown(Self.peripheralLink(c))
    }

    public func peripheralManagerIsReady(toUpdateSubscribers pm: CBPeripheralManager) {
        for id in links.keys { pump(id) }
    }
}
