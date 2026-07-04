import CoreBluetooth
import Foundation

/// Connects to the SPIKE-01 GATT service as the central (scanner/sender) role.
///
/// Concurrency: same approach as `PeripheralLink`. CoreBluetooth serializes
/// every `CBCentralManagerDelegate`/`CBPeripheralDelegate` callback onto
/// `queue`, a private dispatch queue owned by this instance, and
/// `CBCentralManager`/`CBPeripheral` methods are safe to call from any
/// thread. The discovered peripheral/characteristics and the
/// `onReadyToSend` callback are written on the delegate queue but read from
/// arbitrary caller threads via `writeChunk`/`writeConfig`, so they are
/// guarded by `lock`. Not declared `Sendable` (checked or unchecked) — it's
/// a delegate object, never sent across an actor boundary.
public final class CentralLink: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    // Instance (not static) properties: a class `static let` is checked as
    // global shared state under Swift 6 strict concurrency and CBUUID isn't
    // Sendable. Per-instance storage sidesteps that without needing
    // `nonisolated(unsafe)` — these values never change after init.
    private let serviceUUID = CBUUID(nsuuid: GATT.service)
    private let txUUID = CBUUID(nsuuid: GATT.tx)
    private let rxUUID = CBUUID(nsuuid: GATT.rx)
    private let ctrlUUID = CBUUID(nsuuid: GATT.ctrl)

    private let events: @Sendable (LinkEvent) -> Void
    private let queue = DispatchQueue(label: "ble.central")
    private var centralManager: CBCentralManager!

    private let lock = NSLock()
    private var _peripheral: CBPeripheral?
    private var _txCharacteristic: CBCharacteristic?
    private var _ctrlCharacteristic: CBCharacteristic?
    private var _onReadyToSend: (() -> Void)?

    /// Called when a previously-blocked `writeChunk(_:)` can be retried
    /// (mirrors `peripheralIsReady(toSendWriteWithoutResponse:)`). Safe to
    /// set from any thread.
    public var onReadyToSend: (() -> Void)? {
        get { lock.lock(); defer { lock.unlock() }; return _onReadyToSend }
        set { lock.lock(); defer { lock.unlock() }; _onReadyToSend = newValue }
    }

    private var peripheral: CBPeripheral? {
        get { lock.lock(); defer { lock.unlock() }; return _peripheral }
        set { lock.lock(); defer { lock.unlock() }; _peripheral = newValue }
    }

    private var txCharacteristic: CBCharacteristic? {
        get { lock.lock(); defer { lock.unlock() }; return _txCharacteristic }
        set { lock.lock(); defer { lock.unlock() }; _txCharacteristic = newValue }
    }

    private var ctrlCharacteristic: CBCharacteristic? {
        get { lock.lock(); defer { lock.unlock() }; return _ctrlCharacteristic }
        set { lock.lock(); defer { lock.unlock() }; _ctrlCharacteristic = newValue }
    }

    public init(events: @escaping @Sendable (LinkEvent) -> Void) {
        self.events = events
        super.init()
        self.centralManager = CBCentralManager(delegate: self, queue: queue)
    }

    /// Writes a chunk to TX without response. Returns `false` when
    /// CoreBluetooth's write queue is full or the link isn't connected yet —
    /// wait for `onReadyToSend` before retrying the same chunk.
    @discardableResult
    public func writeChunk(_ data: Data) -> Bool {
        guard let peripheral = peripheral, let tx = txCharacteristic else { return false }
        guard peripheral.canSendWriteWithoutResponse else { return false }
        peripheral.writeValue(data, for: tx, type: .withoutResponse)
        return true
    }

    /// Writes the run configuration to CTRL with response (handshake before a run).
    public func writeConfig(_ config: RunConfig) {
        guard let peripheral = peripheral, let ctrl = ctrlCharacteristic else { return }
        peripheral.writeValue(config.encoded(), for: ctrl, type: .withResponse)
    }

    private func startScanning() {
        centralManager.scanForPeripherals(withServices: [serviceUUID])
    }

    private func resetConnectionState() {
        peripheral = nil
        txCharacteristic = nil
        ctrlCharacteristic = nil
    }

    // MARK: - CBCentralManagerDelegate

    public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard central.state == .poweredOn else { return }
        startScanning()
        events(.ready)
    }

    public func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        central.stopScan()
        self.peripheral = peripheral
        peripheral.delegate = self
        central.connect(peripheral)
    }

    public func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        peripheral.discoverServices([serviceUUID])
    }

    public func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        resetConnectionState()
        events(.disconnected(reason: error?.localizedDescription ?? "failed to connect"))
        startScanning()
    }

    public func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        resetConnectionState()
        events(.disconnected(reason: error?.localizedDescription ?? "peripheral disconnected"))
        startScanning()
    }

    // MARK: - CBPeripheralDelegate

    public func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let services = peripheral.services else { return }
        for service in services where service.uuid == serviceUUID {
            peripheral.discoverCharacteristics([txUUID, rxUUID, ctrlUUID], for: service)
        }
    }

    public func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard let characteristics = service.characteristics else { return }
        for characteristic in characteristics {
            switch characteristic.uuid {
            case txUUID:
                txCharacteristic = characteristic
            case rxUUID:
                peripheral.setNotifyValue(true, for: characteristic)
            case ctrlUUID:
                ctrlCharacteristic = characteristic
            default:
                break
            }
        }
    }

    public func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard characteristic.uuid == rxUUID, error == nil, characteristic.isNotifying else { return }
        events(.connected(
            peer: peripheral.identifier.uuidString,
            mtu: peripheral.maximumWriteValueLength(for: .withoutResponse)
        ))
    }

    public func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == rxUUID, error == nil, let value = characteristic.value else { return }
        events(.chunk(value, receivedAtNanos: DispatchTime.now().uptimeNanoseconds))
    }

    public func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        onReadyToSend?()
    }
}
