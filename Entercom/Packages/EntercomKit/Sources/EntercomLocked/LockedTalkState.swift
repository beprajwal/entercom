import Foundation

// The lock-screen card's data (M4 locked spec §4.1, §4.3, §7.1): what the
// Live Activity shows for the loop on air, computed by a pure reducer from
// app events, so the card, the Dynamic Island and (later) the controls all
// read one source. No UI here: the widget extension renders `OnAirContent`.

/// What never changes while one loop is on air (the Live Activity's
/// static attributes). Keys are *not* here: a key edit mid-ride must reach
/// the card, and static attributes can't change.
public struct OnAirInfo: Codable, Hashable, Sendable {
    /// A random key the app made for this activity and maps back to its
    /// loop (adopting a running activity after a relaunch matches on it).
    /// Never the loop ID: the activity's data leaves the app's sandbox
    /// (system UI, the widget extension).
    public var activityKey: String
    /// Shown on the Lock Screen (user decision: not redacted while locked).
    public var loopName: String
    /// Template name (RIDE, TREK, HOME …).
    public var template: String

    public init(activityKey: String, loopName: String, template: String) {
        self.activityKey = activityKey
        self.loopName = loopName
        self.template = template
    }
}

/// One preset key on the card.
public struct LockedKey: Codable, Hashable, Sendable {
    /// Index in the loop's six keys (what a preset intent sends).
    public var index: Int
    public var label: String
    public var urgent: Bool

    public init(index: Int, label: String, urgent: Bool) {
        self.index = index
        self.label = label
        self.urgent = urgent
    }
}

/// Which always-on mic keeps the app alive and lets TALK work locked.
public enum LockedMic: String, Codable, Hashable, Sendable {
    /// Neither: TALK from the Lock Screen needs an unlock (LA-9).
    case off
    /// MIC STANDBY (LA-8).
    case standby
    /// WAKE ON: the wake-word pipeline is the standby mic (LA-8).
    case wake
}

/// The card's one LCD line.
public struct LockedLine: Codable, Hashable, Sendable {
    public enum Tone: String, Codable, Hashable, Sendable {
        case normal
        /// An urgent preset (signal orange).
        case urgent
        /// Not delivered, no riders, mic error (orange).
        case error
    }

    public var text: String
    public var tone: Tone
    /// When it happened (the card formats the time).
    public var at: Date
    /// The card prints the time before it (`12:04 MARA · 2.1 S CLIP`);
    /// an instruction such as LA-9's has none.
    public var stamped: Bool

    public init(_ text: String, tone: Tone = .normal, at: Date, stamped: Bool = true) {
        self.text = text
        self.tone = tone
        self.at = at
        self.stamped = stamped
    }
}

/// The Live Activity's content state (≤ 4 KB with `OnAirInfo`, enforced by
/// a test). One `mode` per §7.1 state; LA-12 (stale) and LA-13 (Always-On)
/// are the system's (`isStale`, `isLuminanceReduced`), LA-14 is in-app.
public struct OnAirContent: Codable, Hashable, Sendable {
    public enum Mode: String, Codable, Hashable, Sendable {
        /// LA-1 (with LA-5, LA-6, LA-10 as its line).
        case idle
        /// LA-2: ON AIR, tap to stop, sends at the cap.
        case talking
        /// LA-3: the clip is being encoded and sent.
        case sending
        /// LA-4: a clip or preset from `speaker` is playing.
        case receiving
        /// LA-7: no direct link.
        case noPeers
        /// LA-9: TALK couldn't start the mic; TALK opens the app.
        case needsUnlock
        /// LA-11: final state, no buttons.
        case ended
    }

    /// Which buttons the card offers.
    public enum Controls: String, Codable, Hashable, Sendable {
        /// TALK · urgent key · one more.
        case all
        /// LA-2: STOP only.
        case stopOnly
        /// LA-3, LA-7: shown at 45 %, not tappable.
        case dimmed
        /// LA-9: TALK opens the app (Face ID); keys still work.
        case talkOpensApp
        /// LA-11.
        case none
    }

    public var mode: Mode
    public var controls: Controls
    /// Riders in the roster (others, not us).
    public var riders: Int
    /// The freshest rider's signal, 0…4 segments.
    public var bars: Int
    /// RADIO word: AUTO, BLE, MPC.
    public var radio: String
    public var mic: LockedMic
    public var line: LockedLine?
    /// The card's two keys: the loop's urgent key, then one more (user decision).
    public var keys: [LockedKey]
    /// Talking: since when, and when the cap sends it.
    public var talkSince: Date?
    public var talkUntil: Date?
    /// Sending: the clip's length.
    public var sendingSeconds: Double?
    /// Receiving: who (call sign), and whether it is an urgent preset.
    public var speaker: String?
    public var speakerUrgent: Bool
    /// Receiving a preset: its label (the island's urgent `HAZ`).
    public var speakerKey: String?
    /// Call signs in range, a few (the island's ON AIR moment).
    public var names: [String]
    /// The loop went on air at this time and the island shows its one ON
    /// AIR expansion; nil once that moment is over.
    public var announceAt: Date?
    public var announce: Bool { announceAt != nil }
    /// Ended: by whom (nil: we left) and when.
    public var endedBy: String?
    public var endedAt: Date?
}

/// What the app tells the reducer.
public enum LockedTalkEvent: Hashable, Sendable {
    public enum Received: Hashable, Sendable {
        case clip(seconds: Double)
        case preset(label: String, urgent: Bool, caughtUp: Bool)
    }

    public enum Refusal: String, Hashable, Sendable {
        /// TALK or a key with no direct link.
        case noRiders
        /// The mic didn't start (foreground recorder failure).
        case micError
        /// An intent ran but the loop couldn't be put on air (keychain locked).
        case loopNotReady
    }

    /// A loop went on air (a switch is a new activity: a new state).
    case onAir(radio: String, keys: [LockedKey], at: Date)
    /// The ON AIR moment is over (the island settles to compact).
    case announced
    /// Call signs in the roster, freshest first.
    case riderNames([String])
    /// The loop's keys were edited.
    case keys([LockedKey])
    case radio(String)
    /// Direct links and the roster: `peers` direct links, `riders` in the
    /// roster, the freshest one's `bars`.
    case link(peers: Int, riders: Int, bars: Int)
    case mic(LockedMic)
    case talkBegan(at: Date)
    /// Tapped again or the cap: encoding and sending.
    case talkEnded(at: Date)
    /// Shorter than 0.3 s, or dropped: back to idle, no line.
    case talkDiscarded
    case clipSent(seconds: Double, delivered: Int, attempted: Int, at: Date)
    case presetSent(msgId: UInt64, label: String, urgent: Bool, delivered: Int, attempted: Int, at: Date)
    /// ACK progress for a sent preset (may arrive before `presetSent`).
    case delivery(msgId: UInt64, acked: Int, expected: Int)
    case received(from: String, what: Received, at: Date)
    /// Playback went idle.
    case playbackIdle
    /// TALK tapped while the mic can't start (standby off, locked).
    case needsUnlock(at: Date)
    /// The app is in the foreground: an unlock happened.
    case unlocked
    case refused(Refusal, at: Date)
    /// The loop ended (`by` the starter's name) or we left (`by` nil).
    case ended(by: String?, at: Date)
}

/// The pure reducer behind `OnAirContent`.
public struct LockedTalkState: Hashable, Sendable {
    /// How long a Live Activity lives (8 h) less a margin: its stale date.
    public static let activityLifetime: TimeInterval = 7 * 3600 + 55 * 60
    /// The clip cap (`VoiceRecorder.maxSeconds`).
    public static let capSeconds: TimeInterval = 10
    /// Early ACK counts kept for presets whose `presetSent` hasn't come yet.
    static let pendingLimit = 16
    /// Call signs kept for the ON AIR moment, and their longest length.
    static let namesLimit = 4
    static let nameLength = 10
    /// LA-9's line: TALK couldn't start a mic here.
    public static let needsUnlockText = "UNLOCK TO TALK · FACE ID OPENS THE APP"

    private enum Talk: Hashable, Sendable {
        case idle
        case talking(since: Date)
        case sending(seconds: Double?)
    }

    private struct SentPreset: Hashable, Sendable {
        let msgId: UInt64
        let label: String
        let urgent: Bool
        let at: Date
    }

    private var radio = ""
    private var keys: [LockedKey] = []
    private var peers = 0
    private var riders = 0
    private var bars = 0
    private var mic: LockedMic = .off
    private var talk: Talk = .idle
    private var line: LockedLine?
    private var speaker: (name: String, urgent: Bool, key: String?)?
    private var names: [String] = []
    private var announceAt: Date?
    private var needsUnlock = false
    private var ended: (by: String?, at: Date)?
    /// The preset whose line is on the card, for its ✓ updates.
    private var linePreset: SentPreset?
    private var pendingDeliveries: [UInt64: (acked: Int, expected: Int)] = [:]
    private var pendingOrder: [UInt64] = []

    public init() {}

    public var isEnded: Bool { ended != nil }

    public static func == (a: Self, b: Self) -> Bool { a.content == b.content }
    public func hash(into hasher: inout Hasher) { hasher.combine(content) }

    /// The card's keys from the loop's six: its first urgent key, then the
    /// first other one (with no urgent key: the first two).
    public static func cardKeys(_ all: [LockedKey]) -> [LockedKey] {
        guard let urgent = all.first(where: \.urgent) else { return Array(all.prefix(2)) }
        let other = all.first { $0.index != urgent.index }
        return [urgent] + (other.map { [$0] } ?? [])
    }

    public mutating func apply(_ event: LockedTalkEvent) {
        // Final: nothing changes an ended card.
        guard ended == nil else { return }
        switch event {
        case .onAir(let radio, let keys, let at):
            self = LockedTalkState()
            self.radio = radio
            self.keys = Self.cardKeys(keys)
            announceAt = at
        case .announced:
            announceAt = nil
        case .riderNames(let all):
            names = all.prefix(Self.namesLimit).map { String($0.prefix(Self.nameLength)) }
        case .keys(let keys):
            self.keys = Self.cardKeys(keys)
        case .radio(let radio):
            self.radio = radio
        case .link(let peers, let riders, let bars):
            self.peers = max(0, peers)
            self.riders = max(0, riders)
            self.bars = min(4, max(0, bars))
        case .mic(let mic):
            self.mic = mic
            if mic != .off { needsUnlock = false }
        case .talkBegan(let at):
            needsUnlock = false
            talk = .talking(since: at)
        case .talkEnded(let at):
            guard case .talking(let since) = talk else { return }
            talk = .sending(seconds: min(Self.capSeconds, max(0, at.timeIntervalSince(since))))
        case .talkDiscarded:
            talk = .idle
        case .clipSent(let seconds, let delivered, let attempted, let at):
            talk = .idle
            linePreset = nil
            line = delivered > 0
                ? LockedLine("YOU · \(Self.seconds(seconds)) S CLIP" + Self.partial(delivered, attempted), at: at)
                : LockedLine("YOU · CLIP NOT DELIVERED", tone: .error, at: at)
        case .presetSent(let msgId, let label, let urgent, let delivered, let attempted, let at):
            let early = takePending(msgId)
            guard delivered > 0 else {
                linePreset = nil
                line = LockedLine("YOU · \(label) · NOT DELIVERED", tone: .error, at: at)
                return
            }
            let sent = SentPreset(msgId: msgId, label: label, urgent: urgent, at: at)
            linePreset = sent
            line = LockedLine("YOU · \(label)" + Self.partial(delivered, attempted), tone: urgent ? .urgent : .normal, at: at)
            if let early { line = Self.deliveryLine(sent, acked: early.acked, expected: early.expected) }
        case .delivery(let msgId, let acked, let expected):
            if let sent = linePreset, sent.msgId == msgId {
                line = Self.deliveryLine(sent, acked: acked, expected: expected)
            } else {
                notePending(msgId, acked: acked, expected: expected)
            }
        case .received(let who, let what, let at):
            linePreset = nil
            switch what {
            case .clip(let seconds):
                speaker = (who, false, nil)
                line = LockedLine("\(who) · \(Self.seconds(seconds)) S CLIP", at: at)
            case .preset(let label, let urgent, let caughtUp):
                speaker = (who, urgent, label)
                line = LockedLine("\(who)" + (caughtUp ? " · CAUGHT UP" : "") + " · \(label)",
                                  tone: urgent ? .urgent : .normal, at: at)
            }
        case .playbackIdle:
            speaker = nil
        case .needsUnlock(let at):
            needsUnlock = true
            linePreset = nil
            line = LockedLine(Self.needsUnlockText, at: at, stamped: false)
        case .unlocked:
            needsUnlock = false
        case .refused(let refusal, let at):
            linePreset = nil
            let text = switch refusal {
            case .noRiders: "NO MEMBERS"
            case .micError: "MIC ERROR"
            case .loopNotReady: "LOOP NOT READY · OPEN ENTERCOM"
            }
            line = LockedLine(text, tone: .error, at: at)
        case .ended(let by, let at):
            ended = (by, at)
            talk = .idle
            speaker = nil
            needsUnlock = false
            linePreset = nil
            line = LockedLine(by.map { "ENDED BY \($0)" } ?? "YOU LEFT", at: at)
        }
    }

    /// The Live Activity's content now.
    public var content: OnAirContent {
        let mode: OnAirContent.Mode
        var talkSince: Date?, talkUntil: Date?, sendingSeconds: Double?
        if ended != nil {
            mode = .ended
        } else if case .talking(let since) = talk {
            mode = .talking
            talkSince = since
            talkUntil = since.addingTimeInterval(Self.capSeconds)
        } else if case .sending(let seconds) = talk {
            mode = .sending
            sendingSeconds = seconds
        } else if needsUnlock {
            mode = .needsUnlock
        } else if peers == 0 {
            mode = .noPeers
        } else if speaker != nil {
            mode = .receiving
        } else {
            mode = .idle
        }
        let controls: OnAirContent.Controls = switch mode {
        case .idle, .receiving: .all
        case .talking: .stopOnly
        case .sending, .noPeers: .dimmed
        case .needsUnlock: .talkOpensApp
        case .ended: .none
        }
        return OnAirContent(
            mode: mode, controls: controls, riders: riders, bars: bars, radio: radio, mic: mic, line: line,
            keys: mode == .ended ? [] : keys, talkSince: talkSince, talkUntil: talkUntil,
            sendingSeconds: sendingSeconds, speaker: mode == .ended ? nil : speaker?.name,
            speakerUrgent: mode == .ended ? false : (speaker?.urgent ?? false),
            speakerKey: mode == .ended ? nil : speaker?.key,
            names: mode == .ended ? [] : names, announceAt: mode == .ended ? nil : announceAt,
            endedBy: ended?.by, endedAt: ended?.at
        )
    }

    // MARK: -

    private static func seconds(_ s: Double) -> String { String(format: "%.1f", s) }

    /// "" when every link took it, " · 1/2" when only some did.
    private static func partial(_ delivered: Int, _ attempted: Int) -> String {
        delivered < attempted ? " · \(delivered)/\(attempted)" : ""
    }

    private static func deliveryLine(_ sent: SentPreset, acked: Int, expected: Int) -> LockedLine {
        let tail = expected == 0 ? "NO MEMBERS" : "✓\(acked)/\(expected)"
        return LockedLine("YOU · \(sent.label) · \(tail)", tone: sent.urgent ? .urgent : .normal, at: sent.at)
    }

    private mutating func notePending(_ msgId: UInt64, acked: Int, expected: Int) {
        if pendingDeliveries.updateValue((acked, expected), forKey: msgId) == nil { pendingOrder.append(msgId) }
        while pendingOrder.count > Self.pendingLimit {
            pendingDeliveries[pendingOrder.removeFirst()] = nil
        }
    }

    private mutating func takePending(_ msgId: UInt64) -> (acked: Int, expected: Int)? {
        guard let value = pendingDeliveries.removeValue(forKey: msgId) else { return nil }
        pendingOrder.removeAll { $0 == msgId }
        return value
    }
}
