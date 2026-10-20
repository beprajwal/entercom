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

    /// MIC STANDBY (M4 locked, beta): keeps the mic open while a loop is on
    /// air so TALK works from the Lock Screen and the loop stays relayed
    /// while the phone sleeps. Off unless the rider opts in (user decision).
    /// No Settings row yet: the screen awaits design approval.
    static var micStandby: Bool {
        get { defaults.object(forKey: "micStandby") as? Bool ?? false }
        set { defaults.set(newValue, forKey: "micStandby") }
    }

    /// LOCK SCREEN CARD (M4 locked): the loop's Live Activity whenever a
    /// loop is on air. On unless the rider turns it off (user decision).
    /// No Settings row yet.
    static var lockScreenCard: Bool {
        get { defaults.object(forKey: "lockScreenCard") as? Bool ?? true }
        set { defaults.set(newValue, forKey: "lockScreenCard") }
    }

    /// The lock-screen card's activity key and the loop it stands for (hex),
    /// so a relaunched app can tell which loop a running activity shows.
    /// Only this device's defaults see the loop ID; the activity carries the key.
    static var lockedActivity: (key: String, loopHex: String)? {
        get {
            guard let pair = defaults.stringArray(forKey: "lockedActivity"), pair.count == 2 else { return nil }
            return (pair[0], pair[1])
        }
        set { defaults.set(newValue.map { [$0.key, $0.loopHex] }, forKey: "lockedActivity") }
    }

    /// "Entercom" wake word (input tier 3, beta): keeps the mic live all ride.
    static var wakeWord: Bool {
        get { defaults.object(forKey: "wakeWord") as? Bool ?? false }
        set { defaults.set(newValue, forKey: "wakeWord") }
    }
}
