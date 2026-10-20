@testable import EntercomListen
import Foundation
import Testing

/// Stands in for `AVAudioApplication`'s input mute: like the system, every
/// change of state — a stem press or our own `setInputMuted` — is reported
/// back (later, through `deliver()`), as the real handler / notification do.
@MainActor
final class FakeInputMute: InputMuteSource {
    var isInputMuted = false
    var onChange: (@MainActor @Sendable (Bool) -> Void)?
    var observing: Bool { onChange != nil }
    var sets: [Bool] = []
    struct Refused: Error {}
    var failSet = false
    var failObserve = false
    /// Changes not yet reported.
    var pending: [Bool] = []

    func setInputMuted(_ muted: Bool) throws {
        if failSet { throw Refused() }
        sets.append(muted)
        guard muted != isInputMuted else { return }
        isInputMuted = muted
        pending.append(muted)
    }

    func observe(_ onChange: @escaping @MainActor @Sendable (Bool) -> Void) throws {
        if failObserve { throw Refused() }
        self.onChange = onChange
    }
    func stopObserving() { onChange = nil }

    /// A stem press: the system toggles the mute and tells the app.
    func press() {
        isInputMuted.toggle()
        pending.append(isInputMuted)
        deliver()
    }

    /// Reports the queued changes (presses, then the echo of our reset).
    func deliver() {
        while !pending.isEmpty {
            let muted = pending.removeFirst()
            onChange?(muted)
        }
    }
}

@MainActor
final class Clock {
    var t: TimeInterval = 100
}

@MainActor
@Suite struct MuteGestureTriggerTests {
    func make() -> (MuteGestureTrigger, FakeInputMute, Clock) {
        let source = FakeInputMute()
        let clock = Clock()
        return (MuteGestureTrigger(source: source, now: { clock.t }), source, clock)
    }

    @Test func aPressIsOnePressAndTheMicIsUnmutedAgain() {
        let (trigger, source, _) = make()
        var presses = 0
        trigger.start { presses += 1 }
        #expect(source.observing)
        source.press()
        #expect(presses == 1)
        #expect(!source.isInputMuted) // reset at once
        #expect(source.sets == [false])
    }

    @Test func theResetEchoIsNotASecondPress() {
        let (trigger, source, clock) = make()
        var presses = 0
        trigger.start { presses += 1 }
        source.press() // mute → our reset → the unmute echo, all delivered
        #expect(presses == 1)
        clock.t += 1
        source.press()
        #expect(presses == 2)
    }

    @Test func aLateEchoIsStillDropped() {
        let (trigger, source, clock) = make()
        var presses = 0
        trigger.start { presses += 1 }
        source.isInputMuted = true
        source.onChange?(true) // the press, alone
        #expect(presses == 1)
        clock.t += 5 // the echo of our reset comes much later
        source.deliver()
        #expect(presses == 1)
    }

    @Test(arguments: [0.36, 0.42, 0.5])
    func aQuickRealDoublePressCountsTwice(gap: TimeInterval) {
        let (trigger, source, clock) = make()
        var presses = 0
        trigger.start { presses += 1 }
        source.press()
        clock.t += gap // past the debounce, inside the old echo window
        source.press()
        #expect(presses == 2)
        #expect(!source.isInputMuted)
    }

    @Test func aMuteClearsAnEchoThatNeverCame() {
        let (trigger, source, clock) = make()
        var presses = 0
        trigger.start { presses += 1 }
        source.isInputMuted = true
        source.onChange?(true) // press; our reset's echo is lost
        source.pending = []
        clock.t += 1
        source.isInputMuted = true
        source.onChange?(true) // next press: a mute, so it counts…
        #expect(presses == 2)
        source.deliver() // …and only its own echo is dropped
        clock.t += 1
        source.onChange?(false) // an unmute with nothing pending is a press
        #expect(presses == 3)
    }

    @Test func eventsFromAnEarlierStartAreDropped() {
        let (trigger, source, clock) = make()
        var presses = 0
        trigger.start { presses += 1 }
        let old = source.onChange
        trigger.start { presses += 1 }
        clock.t += 1
        old?(true)
        #expect(presses == 0)
        source.press()
        #expect(presses == 1)
    }

    @Test func aFailedResetStillCountsThePressAndExpectsNoEcho() {
        let (trigger, source, clock) = make()
        var presses = 0
        trigger.start { presses += 1 }
        source.failSet = true
        source.press() // muted, and our reset is refused
        #expect(presses == 1)
        #expect(source.isInputMuted)
        clock.t += 1
        source.press() // the unmute press is a press, not an echo
        #expect(presses == 2)
    }

    @Test func aRefusedObserveLeavesItUnarmed() {
        let (trigger, source, _) = make()
        source.failObserve = true
        var presses = 0
        trigger.start { presses += 1 }
        #expect(!trigger.isArmed)
        source.press()
        #expect(presses == 0)
    }

    @Test func anUnmuteWithNoResetPendingIsAPress() {
        let (trigger, source, _) = make()
        var presses = 0
        trigger.start { presses += 1 }
        source.isInputMuted = true // muted behind our back, then pressed
        source.onChange?(false)
        #expect(presses == 1)
    }

    @Test func doublesAreDebounced() {
        let (trigger, source, clock) = make()
        var presses = 0
        trigger.start { presses += 1 }
        source.press()
        clock.t += 0.1
        source.press()
        #expect(presses == 1)
        #expect(!source.isInputMuted) // still never left muted
    }

    @Test func nothingWhileStoppedAndTheGestureIsReleased() {
        let (trigger, source, clock) = make()
        var presses = 0
        trigger.start { presses += 1 }
        trigger.stop()
        #expect(!trigger.isArmed)
        #expect(!source.observing)
        clock.t += 1
        source.press()
        #expect(presses == 0)
    }

    @Test func aMuteLeftOverIsResetOnStartWithoutAPress() {
        let (trigger, source, _) = make()
        source.isInputMuted = true
        var presses = 0
        trigger.start { presses += 1 }
        #expect(!source.isInputMuted)
        source.deliver()
        #expect(presses == 0)
    }

    @Test func stopLeavesTheMicUnmuted() {
        let (trigger, source, _) = make()
        trigger.start {}
        source.isInputMuted = true
        trigger.stop()
        #expect(!source.isInputMuted)
    }
}

/// The real trigger behind `HandsFree`: a press opens the window, the reset
/// echo doesn't close it, a second press does.
@MainActor
@Suite struct MuteGestureHandsFreeTests {
    @Test func pressOpensEchoIgnoredSecondPressCloses() async {
        let source = FakeInputMute()
        let clock = Clock()
        let rig = Rig()
        rig.pressTrigger = MuteGestureTrigger(source: source, now: { clock.t })
        rig.configure = { $0.granted = true }
        rig.handsFree.rebuild(labels: HandsFreeTests.keys)
        rig.handsFree.configure(active: true, earbud: true, wake: true)
        #expect(await eventually { source.observing && rig.current.phase == .wake })

        source.press()
        #expect(await eventually { rig.handsFree.isListening })
        await settle()
        #expect(rig.handsFree.isListening) // the echo did not cancel it
        #expect(rig.opens == 1)

        clock.t += 1
        source.press()
        #expect(await eventually { !rig.handsFree.isListening })
        #expect(rig.results == [.cancelled])
        #expect(!source.isInputMuted)
    }

    @Test func pttKeepsTheGestureClaimedAndIgnoresPresses() async {
        let source = FakeInputMute()
        let clock = Clock()
        let rig = Rig()
        rig.pressTrigger = MuteGestureTrigger(source: source, now: { clock.t })
        rig.configure = { $0.granted = true }
        rig.handsFree.rebuild(labels: HandsFreeTests.keys)
        rig.handsFree.configure(active: true, earbud: true, wake: true)
        #expect(await eventually { source.observing && rig.current.phase == .wake })

        await rig.handsFree.pauseForPTT()
        #expect(source.observing) // still claimed: no "cannot control" banner
        source.press()
        await settle()
        #expect(!rig.handsFree.isListening)
        #expect(rig.opens == 0)
        #expect(!source.isInputMuted)

        rig.handsFree.resumeAfterPTT()
        #expect(await eventually { rig.current.phase == .wake })
        clock.t += 1
        source.press()
        #expect(await eventually { rig.handsFree.isListening })
    }

    @Test func noPressesWhileTheEarbudIsOff() async {
        let source = FakeInputMute()
        let rig = Rig()
        rig.pressTrigger = MuteGestureTrigger(source: source)
        rig.configure = { $0.granted = true }
        rig.handsFree.rebuild(labels: HandsFreeTests.keys)
        rig.handsFree.configure(active: true, earbud: false, wake: true)
        #expect(await eventually { rig.current.phase == .wake })
        #expect(!source.observing)
        source.press()
        await settle()
        #expect(!rig.handsFree.isListening)
        #expect(rig.opens == 0)
    }
}

struct PressGateTests {
    @Test func debounces() {
        var g = PressGate(debounce: 0.35)
        let accepted = [1.0, 1.2, 1.4, 1.5].map { g.accept(at: $0) }
        #expect(accepted == [true, false, true, false])
    }
}
