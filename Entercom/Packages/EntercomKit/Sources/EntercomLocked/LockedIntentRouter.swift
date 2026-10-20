import Foundation
import os

// What a lock-screen tap does (M4 locked spec §4.1): the card's buttons and
// the Controls run App Intents in the app's process; each intent's
// `perform()` hops to the main actor and calls the router, which finds the
// app through `LockedTalkActions`. The intents themselves are thin (they
// live in the app and the widget extension, which both need the types);
// the decisions are here so tests can drive them with a fake.

/// What a TALK tap or a key did.
public enum LockedTalkOutcome: Equatable, Sendable {
    case talking
    case sending
    case sent
    /// Asked for the state it is already in (a stale STOP after the cap, a
    /// second TALK), a STOP right after the start, or a repeated key.
    case unchanged
    /// The mic can't start from here (standby off, locked): LA-9.
    case needsUnlock
    /// The mic should have started but didn't (the plate's recorder failed).
    case micUnavailable
    case noLoop
    /// The tap came from a card for another loop (or an earlier activity).
    case wrongLoop
    /// The loop couldn't be read yet (keychain still locked after a reboot).
    case loopNotReady
    case noRiders
    case noSuchKey
}

/// Whether the app can act on an intent once it has launched.
public enum LockedReadiness: Equatable, Sendable {
    case ready
    /// No loop on air: nothing to talk to.
    case noLoop
    /// The loop store couldn't be read.
    case notReady
}

/// The app, as the intents see it.
@MainActor
public protocol LockedTalkActions: AnyObject {
    /// Finishes a launch the intent caused (a background launch has no
    /// scene to start it) and waits until the loop store has been read.
    func prepareForIntent() async -> LockedReadiness
    /// The loop on air's card key (`OnAirInfo.activityKey`); nil: no loop.
    var activityKey: String? { get }
    /// The loop's six keys, in order.
    var loopKeys: [LockedKey] { get }
    /// Since when a clip is being cut; nil: not talking.
    var talkSince: Date? { get }
    /// Starts a clip when idle, stops and sends it when talking.
    func tapTalk() -> LockedTalkOutcome
    /// A preset key by its index in the loop's six; returns once the
    /// broadcast is done, so the process stays up for the BLE send.
    func sendKey(_ index: Int) async -> LockedTalkOutcome
    /// Just after a headless launch the radios have only started: wait a
    /// moment for a first link before a key goes out to nobody.
    func awaitFirstLinkIfJustLaunched() async
    /// An intent is about to act: the card can be re-armed from here (a
    /// `LiveActivityIntent` may start a Live Activity in the background).
    func lockedIntentWillAct()
    /// The loop store couldn't be read: LCD `LOOP NOT READY`, card line.
    func noteLoopNotReady()
}

@MainActor
public enum LockedIntentRouter {
    /// Set by the app at launch.
    public static weak var actions: (any LockedTalkActions)?
    /// The clock (tests set it).
    public static var now: () -> Date = { Date() }
    /// A STOP this soon after the start is a double tap, not a stop.
    public static let stopGrace: TimeInterval = 0.3
    /// The same key again this soon is a repeat tap.
    public static let keyDebounce: TimeInterval = 0.5

    private static let logger = Logger(subsystem: "com.beprajwal.entercom", category: "locked")
    private static var lastKeyAt: [String: Date] = [:]

    /// TALK (`on`) / STOP (`!on`) from the card, and the TALK control.
    /// Never a blind toggle: a STOP that arrives after the cap already sent
    /// the clip, or a second TALK, is `.unchanged`.
    /// - Parameter activityKey: the card's key; nil from a control.
    public static func setTalking(_ on: Bool, activityKey: String? = nil) async -> LockedTalkOutcome {
        switch await ready(activityKey: activityKey) {
        case .refused(let outcome):
            return outcome
        case .ready(let app):
            let talking = app.talkSince != nil
            guard talking != on else { return .unchanged }
            if !on, let since = app.talkSince, now().timeIntervalSince(since) < stopGrace { return .unchanged }
            return app.tapTalk()
        }
    }

    /// A key from the card (by label and urgency: a key edit or another
    /// loop never sends a different key) or the SEND A KEY control (which
    /// may fall back to the loop's urgent key when its key is gone).
    public static func sendKey(_ ref: PresetKeyRef?, fallback: Bool, activityKey: String? = nil) async -> LockedTalkOutcome {
        switch await ready(activityKey: activityKey) {
        case .refused(let outcome):
            return outcome
        case .ready(let app):
            await app.awaitFirstLinkIfJustLaunched()
            // The wait may have let the loop or its keys change: check the
            // card again and resolve the key only now.
            if let activityKey, !activityKey.isEmpty, activityKey != app.activityKey { return .wrongLoop }
            let key: LockedKey
            switch LockedKeyChoice.resolve(ref, in: app.loopKeys, fallback: fallback) {
            case .none: return .noSuchKey
            case .exact(let exact): key = exact
            case .fellBack(_, let urgent): key = urgent
            }
            let id = PresetKeyRef(key).id
            let at = now()
            if let last = lastKeyAt[id], at.timeIntervalSince(last) < keyDebounce { return .unchanged }
            lastKeyAt[id] = at
            return await app.sendKey(key.index)
        }
    }

    /// Forgets the debounce (tests).
    public static func resetForTesting() { lastKeyAt = [:] }

    // MARK: -

    private enum Gate {
        case ready(any LockedTalkActions)
        case refused(LockedTalkOutcome)
    }

    private static func ready(activityKey: String?) async -> Gate {
        guard let app = actions else {
            // A control's intent ran outside the app's process, or before
            // the app registered: nothing can be sent from here.
            logger.error("locked intent: no app to act (actions not set in this process)")
            return .refused(.noLoop)
        }
        switch await app.prepareForIntent() {
        case .ready:
            if let activityKey, !activityKey.isEmpty, activityKey != app.activityKey {
                logger.notice("locked intent: from another loop's card, refused")
                return .refused(.wrongLoop)
            }
            app.lockedIntentWillAct()
            return .ready(app)
        case .noLoop:
            return .refused(.noLoop)
        case .notReady:
            app.noteLoopNotReady()
            return .refused(.loopNotReady)
        }
    }
}
