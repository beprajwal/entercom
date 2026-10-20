import Testing
@testable import EntercomVoice

/// A mic input driven by the test: counts starts / stops, can refuse to
/// start, and can report the engine stopping under it.
@MainActor
final class FakeStandbyInput: StandbyInput {
    struct Refused: Error {}
    var starts = 0
    var stops = 0
    var running = false
    var refuse = false
    var onStopped: (@MainActor () -> Void)?

    func start(feeding ring: InputRing, onStopped: @escaping @MainActor () -> Void) throws {
        if refuse { throw Refused() }
        starts += 1
        running = true
        self.onStopped = onStopped
    }

    func stop() {
        if running { stops += 1 }
        running = false
    }

    /// A route change stopped the engine.
    func engineStopsUnderUs() {
        running = false
        onStopped?()
    }
}

/// Session holds counted like `AudioSetup`'s, with epochs.
@MainActor
final class FakeHolds {
    var holds = 0
    var epoch = 0
    var reactivations = 0

    var standby: StandbyHolds {
        StandbyHolds(
            acquire: { [self] in holds += 1; return SessionHold(epoch: epoch) },
            release: { [self] hold in if hold.epoch == epoch, holds > 0 { holds -= 1 } },
            isCurrent: { [self] in $0.epoch == epoch },
            reactivate: { [self] in reactivations += 1 }
        )
    }

    func reset() { holds = 0; epoch += 1 }
}

/// M4 locked spec §4.2: the standby mic's state machine.
@MainActor
@Suite struct StandbyMicTests {
    let input = FakeStandbyInput()
    let holds = FakeHolds()
    let mic: StandbyMic

    init() {
        mic = StandbyMic(input: input, ring: InputRing(seconds: 3, preRollSeconds: 0.1, capSeconds: 1),
                         holds: holds.standby, observesInterruptions: false)
    }

    @Test func offByDefaultAndRunsOnlyWhileWanted() {
        #expect(mic.state == .off)
        #expect(!mic.isLive && !mic.holdsSession)
        mic.setWanted(true)
        #expect(mic.state == .running)
        #expect(input.running && holds.holds == 1)
        mic.setWanted(true) // no churn
        #expect(input.starts == 1 && holds.holds == 1)
        mic.setWanted(false)
        #expect(mic.state == .off)
        #expect(!input.running && holds.holds == 0)
    }

    @Test func aClipIsCutFromTheRingWithPreRollAndCap() throws {
        #expect(!mic.beginClip()) // off: nothing to cut from
        mic.setWanted(true)
        mic.ring.append([Float](repeating: 1, count: 3_200))
        #expect(mic.beginClip())
        mic.ring.append([Float](repeating: 2, count: 8_000))
        let clip = try #require(mic.endClip())
        #expect(clip.count == 1_600 + 8_000)
        #expect(clip.prefix(1_600).allSatisfy { $0 == 1 }) // the 0.1 s pre-roll
        #expect(mic.clip == nil)
        #expect(mic.endClip() == nil) // ended once
        // Capped at 1 s from the start.
        #expect(mic.beginClip())
        mic.ring.append([Float](repeating: 3, count: 32_000))
        #expect(mic.endClip()?.count == 16_000)
        // The beep after the tap is skipped.
        #expect(mic.beginClip())
        mic.ring.append([Float](repeating: 4, count: 4_000))
        #expect(mic.endClip(skipAfterTap: 1_000)?.count == 1_600 + 3_000)
    }

    @Test func pausedForAnotherInputKeepsTheHold() {
        mic.setWanted(true)
        mic.pause(.commandWindow)
        #expect(mic.state == .paused)
        #expect(!input.running)
        #expect(holds.holds == 1) // so it can restart from the background
        #expect(!mic.beginClip())
        mic.pause(.commandWindow)
        mic.resume(.commandWindow)
        #expect(mic.state == .running)
        #expect(input.starts == 2 && holds.holds == 1)
        mic.resume(.commandWindow) // once
        #expect(input.starts == 2)
    }

    /// A command window ending in the middle of a category change must not
    /// start the engine before the category is set.
    @Test func pausesAreCountedByReason() {
        mic.setWanted(true)
        mic.pause(.commandWindow)
        mic.pause(.sessionChange)
        mic.resume(.commandWindow)
        #expect(mic.state == .paused)
        #expect(!input.running)
        #expect(mic.isPaused(.sessionChange) && !mic.isPaused(.commandWindow))
        mic.resume(.sessionChange)
        #expect(mic.state == .running)
    }

    @Test func wantedWhilePausedStartsOnResume() {
        mic.pause(.sessionChange)
        mic.setWanted(true)
        #expect(mic.state == .paused)
        #expect(input.starts == 0)
        mic.resume(.sessionChange)
        #expect(mic.state == .running)
    }

    @Test func anInterruptionStopsItAndItsEndRestartsIt() {
        mic.setWanted(true)
        mic.ring.append([Float](repeating: 1, count: 3_200))
        #expect(mic.beginClip())
        mic.ring.append([Float](repeating: 2, count: 4_800))
        mic.interruptionBegan()
        #expect(mic.state == .interrupted)
        #expect(!input.running && holds.holds == 1)
        // The clip ends at the interruption: what the ring got is kept.
        #expect(mic.endClip()?.count == 1_600 + 4_800)
        mic.interruptionEnded()
        #expect(holds.reactivations == 1)
        #expect(mic.state == .running)
        #expect(input.starts == 2)
    }

    @Test func theEngineStoppingUnderItRestartsInPlace() {
        mic.setWanted(true)
        input.engineStopsUnderUs()
        #expect(mic.state == .running)
        #expect(input.starts == 2 && holds.holds == 1)
    }

    @Test func aFailedStartReleasesTheHoldAndIsRetried() {
        input.refuse = true
        mic.setWanted(true)
        guard case .failed = mic.state else { Issue.record("expected failed"); return }
        #expect(holds.holds == 0)
        input.refuse = false
        mic.setWanted(true) // retried while failed
        #expect(mic.state == .running)
        #expect(holds.holds == 1)
    }

    @Test func aMediaResetVoidsTheHoldAndResumeTakesANewOne() {
        mic.setWanted(true)
        holds.reset() // AudioSetup.resetHolds()
        mic.sessionHoldsWereReset()
        #expect(mic.state == .paused)
        #expect(!input.running)
        #expect(mic.isPaused(.mediaReset))
        mic.resume(.mediaReset)
        #expect(mic.state == .running)
        #expect(holds.holds == 1)
        mic.setWanted(false)
        #expect(holds.holds == 0)
    }

    @Test func turningItOffDropsAClipInProgress() {
        mic.setWanted(true)
        #expect(mic.beginClip())
        mic.setWanted(false)
        #expect(mic.endClip() == nil)
        mic.pause(.commandWindow)
        mic.resume(.commandWindow)
        #expect(mic.state == .off) // not wanted: resume starts nothing
        #expect(input.starts == 1)
    }
}
