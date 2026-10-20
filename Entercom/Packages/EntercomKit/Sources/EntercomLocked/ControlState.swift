import Foundation

/// What the Controls show (M4 locked spec §4.4, §7.3 C-1…C-3): written by
/// the app on every change that matters to a control, read by the widget
/// extension's value providers through the App Group. Holds no loop ID:
/// the loop name and key labels are shown on the Lock Screen anyway.
public struct ControlState: Codable, Hashable, Sendable {
    /// A key the rider just pressed on a control (C-2's brief pressed state).
    public struct Pressed: Codable, Hashable, Sendable {
        public var index: Int
        /// `SENT ✓1/3`, `NOT DELIVERED`, `NO RIDERS`.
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

    /// The key a PRESET control sends: its configured index, else the
    /// loop's urgent key, else the first.
    public func key(at index: Int?) -> LockedKey? {
        if let index, let key = keys.first(where: { $0.index == index }) { return key }
        return Self.defaultKey(keys)
    }

    public static func defaultKey(_ keys: [LockedKey]) -> LockedKey? {
        keys.first(where: \.urgent) ?? keys.first
    }

    /// C-2's value for the key at `index`: pressed just now → its result;
    /// otherwise the loop's name, or NO LOOP.
    public func keyValue(index: Int, now: Date) -> (text: String, pressed: Bool) {
        guard loopName != nil else { return (Self.noLoopValue, false) }
        if let pressed, pressed.index == index, pressed.until > now { return (pressed.value, true) }
        return (talkValue, false)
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
