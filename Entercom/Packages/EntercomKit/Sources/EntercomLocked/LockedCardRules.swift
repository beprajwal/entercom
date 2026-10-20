import Foundation

/// When the lock-screen card is renewed (M4 locked spec §4.3): iOS ends a
/// Live Activity after 8 h, so the app requests a fresh one before that
/// (from the foreground, a lock-screen intent, or a background timer) and
/// ends the old one. `staleDate` is the backstop if renewal never runs.
public enum ActivityRenewal {
    /// Age at which a renewal is attempted.
    public static let renewAfter: TimeInterval = 7 * 3600 + 30 * 60
    /// The system's limit.
    public static let systemLimit: TimeInterval = 8 * 3600

    public static func staleDate(startedAt: Date) -> Date {
        startedAt.addingTimeInterval(LockedTalkState.activityLifetime)
    }

    public static func isDue(startedAt: Date, now: Date) -> Bool {
        now.timeIntervalSince(startedAt) >= renewAfter
    }

    /// Seconds until a renewal is due (0 when it already is).
    public static func delay(startedAt: Date, now: Date) -> TimeInterval {
        max(0, renewAfter - now.timeIntervalSince(startedAt))
    }

    /// An activity that ended at this age ran out (LCD `LOCK SCREEN CARD
    /// EXPIRED · OPEN ONCE`); younger, the rider dismissed it.
    public static func ranOut(startedAt: Date, endedAt: Date) -> Bool {
        endedAt.timeIntervalSince(startedAt) >= renewAfter
    }
}

/// Live Activity updates at most twice a second (spec §4.3): a burst of
/// reducer changes becomes one update with the latest content.
public struct UpdateThrottle: Sendable {
    public static let interval: TimeInterval = 0.5
    private var lastSent: Date?

    public init() {}

    /// Seconds to wait before sending content changed at `now`.
    public func delay(now: Date) -> TimeInterval {
        guard let lastSent else { return 0 }
        return max(0, Self.interval - now.timeIntervalSince(lastSent))
    }

    public mutating func sent(at date: Date) { lastSent = date }
}

/// The island's alert expansions (LK3): the loop going on air, an urgent
/// key received, the loop ended or left. Normal clips stay compact.
public enum LockedAlert: Equatable, Sendable {
    case onAir
    case urgent(from: String, key: String)
    case ended(by: String?)

    /// The alert, if any, for a change from `old` to `new` content.
    public static func between(_ old: OnAirContent?, _ new: OnAirContent) -> LockedAlert? {
        if new.mode == .ended {
            return old?.mode == .ended ? nil : .ended(by: new.endedBy)
        }
        if new.announce, old?.announce != true { return .onAir }
        if new.mode == .receiving, new.speakerUrgent, let who = new.speaker {
            let wasSame = old?.mode == .receiving && old?.speakerUrgent == true && old?.speaker == who
                && old?.speakerKey == new.speakerKey
            if !wasSame { return .urgent(from: who, key: new.speakerKey ?? "") }
        }
        return nil
    }
}

/// The card's and the island's words, from the content (LK1–LK3).
public enum LockedCardText {
    /// `3 MEMBERS`, `1 MEMBER`.
    public static func riders(_ n: Int) -> String { n == 1 ? "1 MEMBER" : "\(n) MEMBERS" }

    /// The line under the loop name: `RIDE · BLE`, LA-7 `RADIO BLE`,
    /// LA-2 `TAP TO STOP · SENDS AT 10 S`. The mic tag is drawn after it.
    public static func subline(template: String, content: OnAirContent) -> String {
        switch content.mode {
        case .talking: "TAP TO STOP · SENDS AT \(Int(LockedTalkState.capSeconds)) S"
        case .noPeers: "RADIO \(content.radio)"
        default: "\(template) · \(content.radio)"
        }
    }

    /// LA-8's tag: `MIC STANDBY`, `WAKE ON`, or none (not while talking).
    public static func micTag(_ content: OnAirContent) -> String? {
        guard content.mode != .talking else { return nil }
        return switch content.mic {
        case .standby: "MIC STANDBY"
        case .wake: "WAKE ON"
        case .off: nil
        }
    }

    /// The island's short tag: `STBY`, `WAKE`.
    public static func islandMicTag(_ content: OnAirContent) -> String? {
        switch content.mic {
        case .standby: "STBY"
        case .wake: "WAKE"
        case .off: nil
        }
    }

    /// `12:04` in the app's LCD format.
    public static func stamp(_ date: Date) -> String {
        date.formatted(.dateTime.hour(.twoDigits(amPM: .omitted)).minute(.twoDigits))
    }

    /// The LCD line as shown: `12:04 MARA · 2.1 S CLIP`; LA-3
    /// `SENDING · 4.2 S CLIP`; nothing yet: `ON AIR`.
    public static func lcd(_ content: OnAirContent) -> String {
        if content.mode == .sending {
            return "SENDING · " + String(format: "%.1f", content.sendingSeconds ?? 0) + " S CLIP"
        }
        guard let line = content.line else { return "ON AIR" }
        return line.stamped ? "\(stamp(line.at)) \(line.text)" : line.text
    }

    /// The going-on-air line: `12:00 ON AIR · RIDE · BLE · MARA JO DAWA`.
    public static func onAirLine(template: String, content: OnAirContent) -> String {
        let who = content.names.isEmpty ? "" : " · " + content.names.joined(separator: " ")
        let at = content.announceAt.map { stamp($0) + " " } ?? ""
        return at + "ON AIR · \(template) · \(content.radio)" + who
    }

    /// LA-11's headline: `SUNDAY RIDE HAS ENDED` / `YOU LEFT SUNDAY RIDE`.
    public static func endedTitle(loopName: String, content: OnAirContent) -> String {
        content.endedBy == nil ? "YOU LEFT \(loopName)" : "\(loopName) HAS ENDED"
    }

    /// Where a loop you left went (copy awaiting the user's confirmation:
    /// change it here only).
    public static let leftNote = "IN PAST LOOPS"

    /// LA-11's LCD line: `ENDED BY DAWA · 14:02` (the island adds
    /// `· KEY DELETED`) / `YOU LEFT · 14:02 · IN PAST LOOPS` (both).
    public static func endedLine(_ content: OnAirContent, island: Bool = false) -> String {
        let at = content.endedAt.map { " · " + stamp($0) } ?? ""
        if let by = content.endedBy { return "ENDED BY \(by)" + at + (island ? " · KEY DELETED" : "") }
        return "YOU LEFT" + at + " · " + leftNote
    }

    public static let cardClears = "CARD CLEARS IN 10 MIN"
    /// How long an ended card stays on the Lock Screen.
    public static let endedDismissal: TimeInterval = 10 * 60

    /// DI-3's compact trailing: a call sign of up to 5 characters, else `RX`.
    public static func islandCallSign(_ name: String) -> String { name.count <= 5 ? name : "RX" }

    /// DI-3 urgent: the key's first three letters (`HAZARD` → `HAZ`).
    public static func islandUrgentKey(_ label: String) -> String { String(label.prefix(3)) }

    /// LA-12: `ENTERCOM ASLEEP · OPEN TO RESUME` with `LAST 13:40`.
    public static let asleep = "ENTERCOM ASLEEP · OPEN TO RESUME"
    public static func last(_ content: OnAirContent) -> String? {
        content.line.map { "LAST " + stamp($0.at) }
    }
}
