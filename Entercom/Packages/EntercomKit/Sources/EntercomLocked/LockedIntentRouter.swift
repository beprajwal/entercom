import Foundation

// What a lock-screen tap does (M4 locked spec §4.1): the card's buttons and
// the Controls run App Intents in the app's process; each intent's
// `perform()` hops to the main actor and calls the router, which finds the
// app through `LockedTalkActions`. The intents themselves are thin (they
// live in the app and the widget extension, which both need the types);
// the routing is here so tests can drive it with a fake.

/// What a TALK tap or a key did.
public enum LockedTalkOutcome: Equatable, Sendable {
    case talking
    case sending
    case sent
    /// Asked for the state it is already in (a toggle set to its value).
    case unchanged
    /// The mic can't start from here (standby off, locked): LA-9.
    case needsUnlock
    case noLoop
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
    /// A clip is being cut.
    var isTalking: Bool { get }
    /// TALK: idle → start a clip; talking → stop and send it.
    func tapTalk() -> LockedTalkOutcome
    /// A preset key by its index in the loop's six; returns once the
    /// broadcast is done, so the process stays up for the BLE send.
    func sendKey(_ index: Int) async -> LockedTalkOutcome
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

    /// The card's TALK / STOP.
    public static func talk() async -> LockedTalkOutcome {
        switch await ready() {
        case .refused(let outcome): outcome
        case .ready(let app): app.tapTalk()
        }
    }

    /// The TALK control: `on` is the value the toggle asks for.
    public static func setTalking(_ on: Bool) async -> LockedTalkOutcome {
        switch await ready() {
        case .refused(let outcome): outcome
        case .ready(let app): app.isTalking == on ? .unchanged : app.tapTalk()
        }
    }

    /// A key on the card or the PRESET control.
    public static func sendKey(_ index: Int) async -> LockedTalkOutcome {
        switch await ready() {
        case .refused(let outcome): outcome
        case .ready(let app): await app.sendKey(index)
        }
    }

    // MARK: -

    private enum Gate {
        case ready(any LockedTalkActions)
        case refused(LockedTalkOutcome)
    }

    private static func ready() async -> Gate {
        guard let app = actions else { return .refused(.noLoop) }
        switch await app.prepareForIntent() {
        case .ready:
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
