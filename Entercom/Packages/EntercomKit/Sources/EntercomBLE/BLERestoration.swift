import Foundation

/// CoreBluetooth state preservation and restoration (M4 locked spec §6).
///
/// With a restore identifier on each manager, iOS keeps our connections,
/// pending connects, scan and published service alive when it terminates
/// the app for memory while a loop is on air, and relaunches the app into
/// the background on the next Bluetooth event (`willRestoreState` first,
/// launch options `UIApplication.LaunchOptionsKey.bluetoothCentrals` /
/// `.bluetoothPeripherals`). The app then runs `launch()` headless: the
/// loop on air goes back on air, building a `BLETransport` with
/// `restoresState: true`, which picks the restored state up.
///
/// What a relaunched transport can and can't reuse: the radio connections
/// survive, but everything learned over them — the CTRL handshake (which
/// node is at the other end, its loop tag) and the message layer's verified
/// hello — died with the old process. So a restored *connected* peripheral
/// is handshaken again on the connection the system kept (services, CTRL
/// read and write, subscribe: the far end re-raises its side of the link),
/// a restored *pending* connect stays pending, and the published service is
/// replaced by a fresh one (the far ends' centrals see it invalidated,
/// drop their links and connect again with a handshake) rather than
/// adopted with subscribers whose node IDs we no longer know.
public enum BLERestoration {
    /// Restore identifiers. One manager per identifier per process: a
    /// stopped transport releases its managers before the next is built.
    public static let centralIdentifier = "com.beprajwal.entercom.central"
    public static let peripheralIdentifier = "com.beprajwal.entercom.peripheral"

    /// A restored peripheral's connection state (`CBPeripheralState`,
    /// mirrored so the mapping is testable without CoreBluetooth objects).
    public enum PeripheralState: Sendable, Equatable {
        case disconnected
        case connecting
        case connected
        case disconnecting
    }

    /// What a relaunched transport does with the restored peripherals.
    public struct CentralPlan<ID: Hashable & Sendable>: Equatable, Sendable {
        /// Connected: run the handshake again on the kept connection, once
        /// the central is powered on.
        public var rehandshake: [ID] = []
        /// A connect the system kept pending: wait for `didConnect`.
        public var awaitConnect: [ID] = []
        /// Disconnected or disconnecting: forgotten (the scan finds them again).
        public var forget: [ID] = []
    }

    /// The plan for `restored` peripherals, in their restored order.
    /// Duplicates (the same identifier twice) count once, first wins.
    public static func plan<ID: Hashable & Sendable>(_ restored: [(id: ID, state: PeripheralState)]) -> CentralPlan<ID> {
        var plan = CentralPlan<ID>()
        var seen: Set<ID> = []
        for (id, state) in restored where seen.insert(id).inserted {
            switch state {
            case .connected: plan.rehandshake.append(id)
            case .connecting: plan.awaitConnect.append(id)
            case .disconnected, .disconnecting: plan.forget.append(id)
            }
        }
        return plan
    }

    /// How long a connection may sit in the handshake (connected, GATT
    /// not done) before the connection manager cancels it and frees its slot.
    public static let connectTimeout: TimeInterval = 10

    /// One entry of the connection manager's `connecting`.
    public struct PendingConnect: Sendable, Equatable {
        /// When it began (`now()` clock).
        public var started: TimeInterval
        /// The radio link is up (`CBPeripheralState.connected`) but our
        /// handshake hasn't finished.
        public var connected: Bool
        /// Adopted from state restoration.
        public var restored: Bool

        public init(started: TimeInterval, connected: Bool, restored: Bool) {
            self.started = started
            self.connected = connected
            self.restored = restored
        }
    }

    /// Entries older than `timeout` at `now` that are stuck mid-GATT
    /// (connected) or were restored, in a stable order. A plain pending
    /// connect to a peer out of range stays armed: it never times out on
    /// iOS, and it is what reconnects us while the app is suspended.
    public static func staleConnects<ID: Hashable & Comparable>(
        _ pending: [ID: PendingConnect], now: TimeInterval, timeout: TimeInterval = connectTimeout
    ) -> [ID] {
        pending.filter { ($0.value.connected || $0.value.restored) && now - $0.value.started > timeout }
            .map(\.key).sorted()
    }
}
