import EntercomCore
import Foundation

/// Which radio(s) carry the mesh. AUTO runs MPC and BLE together behind
/// `CompositeTransport`: each neighbour stays one link while either radio
/// reaches it, so losing Wi-Fi on one phone doesn't drop the rider.
enum TransportKind: String, CaseIterable, Identifiable {
    case auto
    case ble
    case mpc

    var id: String { rawValue }
    var label: String {
        switch self {
        case .auto: "AUTO"
        case .ble: "BLE"
        case .mpc: "MPC"
        }
    }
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
        // Missing (first launch, or saved before AUTO existed) → AUTO; an
        // explicit BLE or MPC choice is kept.
        get { defaults.string(forKey: "transport").flatMap(TransportKind.init) ?? .auto }
        set { defaults.set(newValue.rawValue, forKey: "transport") }
    }

    static var appearance: AppearanceMode {
        get { defaults.string(forKey: "appearance").flatMap(AppearanceMode.init) ?? .system }
        set { defaults.set(newValue.rawValue, forKey: "appearance") }
    }

    /// The earbud / headset button opens a voice command window (input tier
    /// 2, beta). Off unless the rider turns it on (iOS and macOS): arming it
    /// takes over the media keys / Now Playing, and it is unproven on device
    /// (see `EarbudTrigger`).
    static var earbudVoice: Bool {
        get { defaults.object(forKey: "earbudVoice") as? Bool ?? false }
        set { defaults.set(newValue, forKey: "earbudVoice") }
    }

    /// Earcons: the short UI sounds.
    static var earcons: Bool {
        get { defaults.object(forKey: "earcons") as? Bool ?? true }
        set { defaults.set(newValue, forKey: "earcons") }
    }

    /// "Entercom" wake word (input tier 3, beta): keeps the mic live all ride.
    static var wakeWord: Bool {
        get { defaults.object(forKey: "wakeWord") as? Bool ?? false }
        set { defaults.set(newValue, forKey: "wakeWord") }
    }
}
