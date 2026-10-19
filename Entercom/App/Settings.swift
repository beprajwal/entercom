import EntercomCore
import Foundation

enum TransportKind: String, CaseIterable, Identifiable {
    case ble
    case mpc

    var id: String { rawValue }
    var label: String { self == .ble ? "BLE" : "MPC" }
}

/// Values persisted across launches in `UserDefaults`.
enum Settings {
    private static var defaults: UserDefaults { .standard }

    /// Generated on first launch, then fixed for this install.
    static var nodeId: NodeID {
        if let hex = defaults.string(forKey: "nodeId"), let raw = UInt64(hex, radix: 16) {
            return NodeID(raw)
        }
        let id = NodeID.random()
        defaults.set(id.description, forKey: "nodeId")
        return id
    }

    static var displayName: String {
        get { defaults.string(forKey: "displayName") ?? "RIDER-\(nodeId.description.suffix(4).uppercased())" }
        set { defaults.set(newValue, forKey: "displayName") }
    }

    static var transportKind: TransportKind {
        get { defaults.string(forKey: "transport").flatMap(TransportKind.init) ?? .ble }
        set { defaults.set(newValue.rawValue, forKey: "transport") }
    }

    static var appearance: AppearanceMode {
        get { defaults.string(forKey: "appearance").flatMap(AppearanceMode.init) ?? .system }
        set { defaults.set(newValue.rawValue, forKey: "appearance") }
    }
}
