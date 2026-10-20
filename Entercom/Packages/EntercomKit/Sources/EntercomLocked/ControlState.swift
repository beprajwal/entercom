import Foundation

/// What the Controls show (M4 locked spec §4.4, §7.3 C-1…C-3): written by
/// the app on every change that matters to a control, read by the widget
/// extension's value providers through the App Group. Holds no loop ID:
/// the loop name and key labels are shown on the Lock Screen anyway.
public struct ControlState: Codable, Hashable, Sendable {
    /// A key the rider just pressed on a control (C-2's brief pressed state).
    public struct Pressed: Codable, Hashable, Sendable {
        public var index: Int
        /// `SENT ✓1/3`, `NOT DELIVERED`, `NO MEMBERS`.
        public var value: String
        public var until: Date

        public init(index: Int, value: String, until: Date) {
            self.index = index
            self.value = value
            self.until = until
        }
    }

    /// The loop on air; nil: NO LOOP.
    public var loopName: String?
    /// A clip is being cut (C-1 on).
    public var talking: Bool
    /// When the cap sends it.
    public var talkUntil: Date?
    /// The loop's six keys (the PRESET control's picker), in order.
    public var keys: [LockedKey]
    public var pressed: Pressed?

    public init(loopName: String? = nil, talking: Bool = false, talkUntil: Date? = nil,
                keys: [LockedKey] = [], pressed: Pressed? = nil) {
        self.loopName = loopName
        self.talking = talking
        self.talkUntil = talkUntil
        self.keys = keys
        self.pressed = pressed
    }

    public static let noLoop = ControlState()

    /// How long C-2's pressed state shows.
    public static let pressedFor: TimeInterval = 3

    public static let noLoopValue = "NO LOOP"

    /// C-1's value while off: the loop's name, or NO LOOP.
    public var talkValue: String { loopName ?? Self.noLoopValue }

    public static func defaultKey(_ keys: [LockedKey]) -> LockedKey? {
        keys.first(where: \.urgent) ?? keys.first
    }

    /// What a SEND A KEY control configured with `ref` shows (C-2): the key
    /// it will send, and its value — the loop's name, `SENT ✓1/3` just
    /// after a press, `REGROUP GONE` when its key was edited away and the
    /// urgent key stands in, or NO LOOP.
    public func presetDisplay(_ ref: PresetKeyRef?, now: Date) -> PresetDisplay {
        guard loopName != nil else {
            return PresetDisplay(label: ref?.label ?? "KEY", urgent: ref?.urgent ?? true, value: Self.noLoopValue,
                                 pressed: false, sends: nil)
        }
        switch LockedKeyChoice.resolve(ref, in: keys, fallback: true) {
        case .none:
            return PresetDisplay(label: ref?.label ?? "KEY", urgent: ref?.urgent ?? true, value: Self.noLoopValue,
                                 pressed: false, sends: nil)
        case .exact(let key):
            if let pressed, pressed.index == key.index, pressed.until > now {
                return PresetDisplay(label: key.label, urgent: key.urgent, value: pressed.value, pressed: true, sends: key)
            }
            return PresetDisplay(label: key.label, urgent: key.urgent, value: talkValue, pressed: false, sends: key)
        case .fellBack(let gone, let key):
            return PresetDisplay(label: key.label, urgent: key.urgent, value: "\(gone) GONE", pressed: false, sends: key)
        }
    }

    /// The pressed value from the card's line after a send of `label`:
    /// `YOU · HAZARD · ✓1/3` → `SENT ✓1/3`.
    public static func sentValue(line: LockedLine?, label: String) -> String {
        let prefix = "YOU · \(label)"
        guard let text = line?.text, text.hasPrefix(prefix) else { return "SENT" }
        let tail = text.dropFirst(prefix.count)
        guard tail.hasPrefix(" · ") else { return "SENT" }
        let rest = String(tail.dropFirst(3))
        return rest.hasPrefix("✓") ? "SENT \(rest)" : rest
    }
}

/// `ControlState` in the App Group's defaults.
public struct ControlStateStore: Sendable {
    public static let appGroup = "group.com.beprajwal.entercom"
    static let key = "controlState"

    public let suiteName: String

    public init(suiteName: String = ControlStateStore.appGroup) {
        self.suiteName = suiteName
    }

    private var defaults: UserDefaults? { UserDefaults(suiteName: suiteName) }

    public func load() -> ControlState {
        guard let data = defaults?.data(forKey: Self.key),
              let state = try? JSONDecoder().decode(ControlState.self, from: data) else { return .noLoop }
        return state
    }

    public func save(_ state: ControlState) {
        guard let data = try? JSONEncoder().encode(state) else { return }
        defaults?.set(data, forKey: Self.key)
    }
}

/// What C-2 shows.
public struct PresetDisplay: Equatable, Sendable {
    public var label: String
    public var urgent: Bool
    public var value: String
    public var pressed: Bool
    /// The key a press sends now; nil: none (NO LOOP).
    public var sends: LockedKey?

    public init(label: String, urgent: Bool, value: String, pressed: Bool, sends: LockedKey?) {
        self.label = label
        self.urgent = urgent
        self.value = value
        self.pressed = pressed
        self.sends = sends
    }
}

/// Which key a tap sends, by label: an index would send a different key
/// after a key edit or a loop switch.
public enum LockedKeyChoice: Equatable, Sendable {
    case exact(LockedKey)
    /// The configured key is gone; the loop's urgent key stands in.
    case fellBack(from: String, to: LockedKey)
    case none

    /// - Parameters:
    /// A key matches on its label *and* its urgency, so an urgent `OK` and
    /// a plain `OK` (possible in loops saved before labels had to differ)
    /// are never confused.
    ///
    /// - Parameters:
    ///   - ref: the key asked for; nil or an empty label: the urgent key.
    ///   - fallback: a missing key falls back to the urgent key (the
    ///     control) instead of refusing (the card, which is redrawn on
    ///     every key edit, so a missing key is a stale tap).
    public static func resolve(_ ref: PresetKeyRef?, in keys: [LockedKey], fallback: Bool) -> LockedKeyChoice {
        guard let ref, !ref.label.isEmpty else { return ControlState.defaultKey(keys).map(Self.exact) ?? .none }
        if let key = keys.first(where: { $0.label == ref.label && $0.urgent == ref.urgent }) { return .exact(key) }
        guard fallback, let urgent = ControlState.defaultKey(keys) else { return .none }
        return .fellBack(from: ref.label, to: urgent)
    }
}

/// The key a SEND A KEY control is configured with, kept whole in the
/// configuration's entity ID (`U:HAZARD`, `N:STOPPING`) so it still knows
/// its label and urgency when the loop no longer has that key.
public struct PresetKeyRef: Hashable, Sendable {
    public var label: String
    public var urgent: Bool

    public init(label: String, urgent: Bool) {
        self.label = label
        self.urgent = urgent
    }

    public init(_ key: LockedKey) { self.init(label: key.label, urgent: key.urgent) }

    public var id: String { (urgent ? "U:" : "N:") + label }

    public init?(id: String) {
        guard id.count > 2 else { return nil }
        let prefix = id.prefix(2)
        guard prefix == "U:" || prefix == "N:" else { return nil }
        self.init(label: String(id.dropFirst(2)), urgent: prefix == "U:")
    }
}
