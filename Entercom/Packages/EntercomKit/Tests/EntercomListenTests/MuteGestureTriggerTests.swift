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
    /// Changes not yet reported.
    var pending: [Bool] = []

    func setInputMuted(_ muted: Bool) throws {
        sets.append(muted)
        guard muted != isInputMuted else { return }
        isInputMuted = muted
        pending.append(muted)
    }

    func observe(_ onChange: @escaping @MainActor @Sendable (Bool) -> Void) throws { self.onChange = onChange }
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

    @Test func aLateEchoIsStillDroppedInsideTheWindow() {
        let (trigger, source, clock) = make()
        var presses = 0
        trigger.start { presses += 1 }
        source.isInputMuted = true
        source.onChange?(true) // the press, alone
        #expect(presses == 1)
        clock.t += MuteGestureTrigger.echoWindow / 2
        source.deliver() // the echo of our reset arrives a little later
        #expect(presses == 1)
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
