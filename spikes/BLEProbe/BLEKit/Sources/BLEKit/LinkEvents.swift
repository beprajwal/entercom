import Foundation

/// Shared vocabulary emitted by both `PeripheralLink` and `CentralLink`.
///
/// Events carry only Sendable value types (never CoreBluetooth reference
/// types like `CBPeripheral`/`CBCentral`) so they can cross freely from the
/// CoreBluetooth delegate queue to whatever thread/actor is listening.
public enum LinkEvent: Sendable {
    case ready                      // radio powered on, role configured
    case connected(peer: String, mtu: Int)
    case runConfig(RunConfig)       // CTRL write received (peripheral side)
    case chunk(Data, receivedAtNanos: UInt64)
    case disconnected(reason: String)
}
