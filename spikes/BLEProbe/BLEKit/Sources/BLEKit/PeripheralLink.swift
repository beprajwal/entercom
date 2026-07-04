import CoreBluetooth
import Foundation

/// Hosts the SPIKE-01 GATT service as the peripheral (advertiser) role.
///
/// Concurrency: CoreBluetooth serializes every `CBPeripheralManagerDelegate`
/// callback onto `queue`, a private dispatch queue owned by this instance.
/// `CBPeripheralManager` methods themselves are documented safe to call from
/// any thread, so public API here (`send(_:)`, `onReadyToSend`) calls
/// straight through rather than hopping queues. The one piece of state that
/// is genuinely written on the delegate queue and read from arbitrary caller
/// threads (or vice versa) — the negotiated RX characteristic and the
/// `onReadyToSend` callback — is guarded by `lock` rather than confined to a
/// single queue, because `send(_:)` must return its result synchronously to
/// the caller. This class is intentionally *not* declared `Sendable`
/// (`@unchecked` or otherwise): it is a delegate object, never handed across
/// an actor boundary, so no such conformance is needed as long as the two
/// guarded properties stay lock-protected.
public final class PeripheralLink: NSObject, CBPeripheralManagerDelegate {
    // Instance (not static) properties: a class `static let` is checked as
    // global shared state under Swift 6 strict concurrency and CBUUID isn't
    // Sendable. Per-instance storage sidesteps that without needing
    // `nonisolated(unsafe)` — these values never change after init.
    private let serviceUUID = CBUUID(nsuuid: GATT.service)
    private let txUUID = CBUUID(nsuuid: GATT.tx)
    private let rxUUID = CBUUID(nsuuid: GATT.rx)
    private let ctrlUUID = CBUUID(nsuuid: GATT.ctrl)

    private let events: @Sendable (LinkEvent) -> Void
    private let queue = DispatchQueue(label: "ble.peripheral")
    private var peripheralManager: CBPeripheralManager!

    private let lock = NSLock()
    private var _rxCharacteristic: CBMutableCharacteristic?
    private var _onReadyToSend: (() -> Void)?

    /// Called when a previously-full transmit queue drains and `send(_:)`
    /// can be retried. Safe to set from any thread.
    public var onReadyToSend: (() -> Void)? {
        get { lock.lock(); defer { lock.unlock() }; return _onReadyToSend }
        set { lock.lock(); defer { lock.unlock() }; _onReadyToSend = newValue }
    }

    private var rxCharacteristic: CBMutableCharacteristic? {
        get { lock.lock(); defer { lock.unlock() }; return _rxCharacteristic }
        set { lock.lock(); defer { lock.unlock() }; _rxCharacteristic = newValue }
    }

    public init(events: @escaping @Sendable (LinkEvent) -> Void) {
        self.events = events
        super.init()
        self.peripheralManager = CBPeripheralManager(delegate: self, queue: queue)
    }

    /// Sends a chunk on RX to all subscribed centrals.
    /// Returns `false` if CoreBluetooth's transmit queue is full — wait for
    /// `onReadyToSend` before retrying the same chunk.
    @discardableResult
    public func send(_ data: Data) -> Bool {
        guard let rx = rxCharacteristic else { return false }
        return peripheralManager.updateValue(data, for: rx, onSubscribedCentrals: nil)
    }

    // MARK: - CBPeripheralManagerDelegate

    public func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        guard peripheral.state == .poweredOn else { return }

        let tx = CBMutableCharacteristic(
            type: txUUID,
            properties: [.writeWithoutResponse],
            value: nil,
            permissions: [.writeable]
        )
        let rx = CBMutableCharacteristic(
            type: rxUUID,
            properties: [.notify],
            value: nil,
            permissions: []
        )
        let ctrl = CBMutableCharacteristic(
            type: ctrlUUID,
            properties: [.write],
            value: nil,
            permissions: [.writeable]
        )

        let service = CBMutableService(type: serviceUUID, primary: true)
        service.characteristics = [tx, rx, ctrl]

        rxCharacteristic = rx
        peripheral.add(service)
        peripheral.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [serviceUUID]])
        events(.ready)
    }

    public func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for request in requests {
            guard let value = request.value else {
                peripheral.respond(to: request, withResult: .invalidAttributeValueLength)
                continue
            }
            switch request.characteristic.uuid {
            case ctrlUUID:
                if let config = RunConfig.decode(value) {
                    events(.runConfig(config))
                    peripheral.respond(to: request, withResult: .success)
                } else {
                    peripheral.respond(to: request, withResult: .invalidAttributeValueLength)
                }
            case txUUID:
                // Defensive copy: CoreBluetooth may reuse the backing buffer after this callback returns.
                events(.chunk(Data(value), receivedAtNanos: DispatchTime.now().uptimeNanoseconds))
            default:
                peripheral.respond(to: request, withResult: .attributeNotFound)
            }
        }
    }

    public func peripheralManager(
        _ peripheral: CBPeripheralManager,
        central: CBCentral,
        didSubscribeTo characteristic: CBCharacteristic
    ) {
        guard characteristic.uuid == rxUUID else { return }
        events(.connected(peer: central.identifier.uuidString, mtu: central.maximumUpdateValueLength))
    }

    public func peripheralManager(
        _ peripheral: CBPeripheralManager,
        central: CBCentral,
        didUnsubscribeFrom characteristic: CBCharacteristic
    ) {
        guard characteristic.uuid == rxUUID else { return }
        events(.disconnected(reason: "central unsubscribed"))
    }

    public func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        onReadyToSend?()
    }
}
