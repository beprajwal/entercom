import EntercomCore
import EntercomLocked
import EntercomLoop
import EntercomVoice
import Foundation

/// The seam every locked-phone surface calls into (M4 locked spec §4.1):
/// the lock-screen card's buttons and, later, the Controls, through App
/// Intents that run in the app's process. Phase B (PushToTalk) replaces
/// the mic path behind it without touching the surfaces.
///
/// No UI here: the card, the Dynamic Island and the controls await design
/// approval. `content` is what they will render, from `LockedTalkState`.
@MainActor
protocol LockedTalk: AnyObject {
    /// The loop on air, for the Live Activity's static attributes.
    var onAirInfo: OnAirInfo? { get }
    /// What the card shows now.
    var lockedContent: OnAirContent { get }
    /// TALK: idle → start a clip; talking → stop and send it.
    @discardableResult func tapTalk() -> LockedTalkOutcome
    /// Stop and send the clip being cut (the card's STOP).
    func stopTalk()
    /// A preset key, by its index in the loop's six.
    @discardableResult func send(keyIndex: Int) -> LockedTalkOutcome
}

enum LockedTalkOutcome: Equatable {
    case talking
    case sending
    case sent
    /// The mic can't start from here (standby off, locked): LA-9.
    case needsUnlock
    case noLoop
    case noRiders
    case noSuchKey
}

/// Where an intent finds the app: set by `AppModel` at init. The intent
/// runs in the app's process; a background launch builds `AppHost.model`.
@MainActor
enum LockedTalkHook {
    static weak var current: (any LockedTalk)?
}

extension AppModel: LockedTalk {
    var onAirInfo: OnAirInfo? {
        guard let loop else { return nil }
        return OnAirInfo(activityKey: lockedActivityKey(for: loop), loopName: loop.name,
                         template: String(describing: loop.config.template.id).uppercased())
    }

    /// The activity key for `loop`: random, made once per loop on air, so
    /// the loop ID never leaves the app in the activity's data.
    func lockedActivityKey(for loop: Loop) -> String {
        if let stored = Settings.lockedActivity, stored.loopHex == loop.loopId.hex { return stored.key }
        let key = UUID().uuidString
        Settings.lockedActivity = (key, loop.loopId.hex)
        return key
    }

    /// The saved loop a running activity's key stands for (relaunch adoption).
    func loopId(forActivityKey key: String) -> LoopID? {
        guard let stored = Settings.lockedActivity, stored.key == key else { return nil }
        return library.saved.first { $0.loop.loopId.hex == stored.loopHex }?.loop.loopId
    }

    var lockedContent: OnAirContent { locked.content }

    func tapTalk() -> LockedTalkOutcome {
        guard loop != nil else { return .noLoop }
        if case .recording = ptt {
            stopTalk()
            return .sending
        }
        guard canTalk else {
            earcons.play(.error)
            lockedApply(.refused(.noRiders, at: Date()))
            return .noRiders
        }
        // iOS won't start a recording from the background: only a mic that
        // is already running can be cut from (standby), or restarted on a
        // session that is still active (WAKE holds it) — to check on device.
        if !appIsActive, !standby.isLive, !(wakeMode && AudioSetup.isHeld) {
            earcons.play(.error)
            lockedApply(.needsUnlock(at: Date()))
            return .needsUnlock
        }
        pttDown()
        return .talking
    }

    func stopTalk() { pttUp() }

    func send(keyIndex: Int) -> LockedTalkOutcome {
        guard loop != nil else { return .noLoop }
        guard presetKeys.indices.contains(keyIndex) else { return .noSuchKey }
        guard canTalk else {
            send(presetKeys[keyIndex]) // error earcon, NO RIDERS on the LCD and the card
            return .noRiders
        }
        send(presetKeys[keyIndex])
        return .sent
    }

    // MARK: - Feeding the reducer

    /// Applies `event` and tells the publisher if the card changed.
    func lockedApply(_ event: LockedTalkEvent) {
        let before = locked.content
        locked.apply(event)
        let after = locked.content
        if after != before { onLockedContent?(after) }
    }

    /// The loop's six keys for the card (it keeps the urgent one and one more).
    var lockedKeys: [LockedKey] {
        presetKeys.enumerated().map { LockedKey(index: $0, label: $1.label, urgent: $1.urgent) }
    }

    var lockedMic: LockedMic {
        if wakeMode, loop != nil { return .wake }
        return standby.isLive ? .standby : .off
    }

    /// Direct links, riders and the freshest rider's bars.
    func lockedLink() {
        let now = ProcessInfo.processInfo.systemUptime
        let bars = roster.map { $0.segments(now: now) }.max() ?? 0
        lockedApply(.link(peers: peers.count, riders: roster.count, bars: bars))
    }

    /// A loop went on air (or was rebuilt for a new radio): a fresh card.
    func startLockedState(for loop: Loop) {
        locked = LockedTalkState()
        // One key per loop, kept across relaunches (adoption); a new one
        // when another loop goes on air.
        _ = lockedActivityKey(for: loop)
        lockedApply(.onAir(radio: transportKind.label, keys: lockedKeys, at: Date()))
        lockedApply(.mic(lockedMic))
        lockedLink()
        EntercomLog.lifecycle.notice(
            "locked card state: loop on air, card \(self.lockScreenCard ? "on" : "off", privacy: .public), mic \(self.lockedMic.rawValue, privacy: .public)"
        )
    }
}
