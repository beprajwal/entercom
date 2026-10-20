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

    /// How long a connect may stay set up (pending, or connected but
    /// mid-GATT) before the connection manager cancels it and frees its slot.
    public static let connectTimeout: TimeInterval = 10

    /// Connects in `started` (when each began) that are older than
    /// `timeout` at `now`, in a stable order. A restored link stuck in the
    /// handshake (or a connect the far phone never answers) otherwise holds
    /// a slot of the cap forever.
    public static func staleConnects<ID: Hashable & Comparable>(
        _ started: [ID: TimeInterval], now: TimeInterval, timeout: TimeInterval = connectTimeout
    ) -> [ID] {
        started.filter { now - $0.value > timeout }.map(\.key).sorted()
    }
}
