import Testing
@testable import EntercomVoice

/// One timeline for every fake, so the tests can check the order across them.
@MainActor
final class DuckLog {
    var events: [String] = []
}

/// The speaker: logs to the shared timeline; the test finishes sounds.
@MainActor
final class DuckFakeOutput: AudioOutput {
    let log: DuckLog
    var pausePosition = 0
    private var finish: (@MainActor () -> Void)?

    init(log: DuckLog) { self.log = log }

    var isSounding: Bool { finish != nil }

    func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void) {
        log.events.append("play clip\(samples.count)@\(frame)")
        finish = onFinish
    }

    func pauseClip() -> Int {
        log.events.append("pause")
        let stale = finish
        finish = nil
        stale?() // a real player fires its completion on stop
        return pausePosition
    }

    func speak(_ text: String, onFinish: @escaping @MainActor () -> Void) {
        log.events.append("say \(text)")
        finish = onFinish
    }

    func stopSpeaking() {
        log.events.append("stopSpeaking")
        let stale = finish
        finish = nil
        stale?()
    }

    func playbackDidBecomeIdle() {
        log.events.append("engine stop")
    }

    func finishCurrent() {
        let f = finish
        finish = nil
        f?()
    }
}

@MainActor
final class FakeDuckSession: DuckSession {
    struct Refused: Error {}
    let log: DuckLog
    var ducking = false
    var failSetDucking = false
    var failActivate = false
    var holds = 0
    var epoch = 0

    init(log: DuckLog) { self.log = log }

    func setDucking(_ on: Bool) throws {
        if failSetDucking { log.events.append("category refused"); throw Refused() }
        ducking = on
        log.events.append(on ? "category duck" : "category mix")
    }

    func activate() throws {
        if failActivate { log.events.append("activate refused"); throw Refused() }
        log.events.append("activate")
    }

    func deactivate(notifyOthers: Bool) throws {
        log.events.append(notifyOthers ? "deactivate notify" : "deactivate")
    }

    func acquireHold() -> SessionHold {
        holds += 1
        return SessionHold(epoch: epoch)
    }

    func releaseHold(_ hold: SessionHold) {
        if hold.epoch == epoch, holds > 0 { holds -= 1 }
    }
}

@MainActor
final class FakeDuckEngines: DuckEngines {
    let log: DuckLog
    var mayDuck = true
    var micBusy = false
    var otherOutputBusy = false
    var paused = false
    var keepAlive = false
    var keepAlives = 0
    var restoreFailures = 0
    var stoppedOther = 0
    /// Runs inside `pauseMics` after the engines stop (a PTT press racing it).
    var duringPause: (() -> Void)?

    init(log: DuckLog) { self.log = log }

    func pauseMics() async {
        await Task.yield() // the hands-free stop is async
        paused = true
        log.events.append("mics paused")
        duringPause?()
    }

    func resumeMics() {
        paused = false
        log.events.append("mics resumed")
    }

    func stopOtherOutput() {
        stoppedOther += 1
        otherOutputBusy = false
        log.events.append("earcon stopped")
    }

    func cycleStarted() {
        keepAlive = true
        keepAlives += 1
    }

    func cycleEnded() { keepAlive = false }

    func restoreFailed() {
        restoreFailures += 1
        log.events.append("reapply requested")
    }
}

/// Holds a chain task until the test opens it.
@MainActor
final class Gate {
    var open = false

    func wait() async {
        while !open { try? await Task.sleep(for: .milliseconds(2)) }
    }
}

/// The earcon player under `RogerAfterClips`: a roger "sounds" (and counts
/// as another output for the cycle) until the test ends it.
@MainActor
final class FakeRogerEarcons: RogerEarcons {
    let log: DuckLog
    let engines: FakeDuckEngines
    var isEnabled = true

    init(log: DuckLog, engines: FakeDuckEngines) {
        self.log = log
        self.engines = engines
    }

    func play(_ earcon: Earcon) {
        log.events.append("earcon \(earcon)")
        engines.otherOutputBusy = true
    }

    func end() { engines.otherOutputBusy = false }
}

@MainActor
@Suite struct DuckCycleTests {
    let log = DuckLog()
    let output: DuckFakeOutput
    let session: FakeDuckSession
    let engines: FakeDuckEngines
    let chain = SerialChain()
    let cycle: DuckCycle
    let queue: PlaybackQueue

    init() {
        output = DuckFakeOutput(log: log)
        session = FakeDuckSession(log: log)
        engines = FakeDuckEngines(log: log)
        cycle = DuckCycle(inner: output, session: session, chain: chain)
        cycle.isEnabled = { true }
        cycle.engines = engines
        cycle.tail = .milliseconds(30)
        cycle.quietPoll = .milliseconds(5)
        cycle.quietWait = .milliseconds(200)
        queue = PlaybackQueue(output: cycle)
    }

    private func clip(_ n: Int) -> [Float] { [Float](repeating: 0, count: n) }

    /// Lets queued tasks and timers run until `condition` holds. The timeout
    /// only bounds a genuine hang: a loaded CI runner can starve the whole
    /// process for seconds, and a deadline that passes during the stall
    /// would end the wait before the queued work gets to run.
    private func until(_ condition: () -> Bool, timeout: Duration = .seconds(30)) async {
        let clock = ContinuousClock()
        let deadline = clock.now + timeout
        while !condition(), clock.now < deadline {
            try? await Task.sleep(for: .milliseconds(2))
        }
    }

    @Test func enginesStopThenCategoryThenPlayThenRestoreThenResume() async {
        queue.enqueueClip(clip(10))
        #expect(log.events.isEmpty) // waits for the mics and the category
        #expect(cycle.phase == .ducking)
        await until { cycle.phase == .ducked }
        #expect(log.events == ["mics paused", "category duck", "deactivate", "activate", "play clip10@0"])
        #expect(session.holds == 1)
        output.finishCurrent()
        #expect(cycle.phase == .tail)
        await until { cycle.phase == .idle }
        #expect(log.events == [
            "mics paused", "category duck", "deactivate", "activate", "play clip10@0",
            "engine stop", "category mix", "deactivate notify", "activate", "mics resumed",
        ])
        #expect(!session.ducking)
        #expect(session.holds == 0)
        #expect(!engines.paused)
    }

    @Test func backToBackItemsDuckOnceAndRestoreOnce() async {
        queue.enqueueClip(clip(10))
        queue.enqueueSpeech("HAZARD", urgent: false)
        await until { cycle.phase == .ducked }
        output.finishCurrent()
        #expect(log.events.last == "say HAZARD")
        queue.enqueueClip(clip(20))
        output.finishCurrent()
        output.finishCurrent()
        await until { cycle.phase == .idle }
        #expect(log.events.filter { $0 == "category duck" }.count == 1)
        #expect(log.events.filter { $0 == "category mix" }.count == 1)
        #expect(log.events.filter { $0.hasPrefix("mics") } == ["mics paused", "mics resumed"])
        #expect(log.events.filter { $0.hasPrefix("play") || $0.hasPrefix("say") }
            == ["play clip10@0", "say HAZARD", "play clip20@0"])
    }

    @Test func aClipDuringTheTailKeepsTheCycle() async {
        cycle.tail = .milliseconds(200)
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        output.finishCurrent()
        #expect(cycle.phase == .tail)
        queue.enqueueClip(clip(20)) // within the tail: no restore, no second duck
        #expect(cycle.phase == .ducked)
        #expect(log.events.last == "play clip20@0")
        output.finishCurrent()
        await until { cycle.phase == .idle }
        #expect(log.events.filter { $0 == "category duck" }.count == 1)
        #expect(log.events.filter { $0 == "category mix" }.count == 1)
    }

    @Test func pttRecordingPlaysUnduckedWithoutPausingMics() async {
        engines.micBusy = true
        queue.enqueueClip(clip(10))
        #expect(cycle.phase == .bypass)
        #expect(log.events == ["play clip10@0"])
        output.finishCurrent()
        #expect(cycle.phase == .idle)
        try? await Task.sleep(for: .milliseconds(60))
        #expect(log.events == ["play clip10@0", "engine stop"])
        #expect(session.holds == 0)
    }

    @Test func aPressWhileMicsPauseFallsBackToUnducked() async {
        engines.duringPause = { engines.micBusy = true }
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .bypass }
        #expect(log.events == ["mics paused", "mics resumed", "play clip10@0"])
        #expect(!session.ducking)
        #expect(session.holds == 0)
    }

    @Test func restoreWaitsForAPTTRecordingStartedWhileDucked() async {
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        engines.micBusy = true // the recorder started (foreground PTT)
        output.finishCurrent()
        try? await Task.sleep(for: .milliseconds(120))
        #expect(cycle.isActive)
        #expect(session.ducking)
        #expect(!log.events.contains("category mix"))
        engines.micBusy = false // PTT up
        await until { cycle.phase == .idle }
        #expect(Array(log.events.suffix(4)) == ["category mix", "deactivate notify", "activate", "mics resumed"])
    }

    @Test func categoryFailureFallsBackToUnduckedPlayback() async {
        session.failSetDucking = true
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .bypass }
        #expect(log.events == ["mics paused", "category refused", "mics resumed", "play clip10@0"])
        #expect(session.holds == 0)
        output.finishCurrent()
        #expect(cycle.phase == .idle)
        // The next run tries again.
        session.failSetDucking = false
        queue.enqueueClip(clip(20))
        await until { cycle.phase == .ducked }
        #expect(log.events.last == "play clip20@0")
    }

    @Test func activationFailureRevertsTheCategory() async {
        session.failActivate = true
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .bypass }
        #expect(!session.ducking)
        #expect(log.events.contains("category mix"))
        #expect(log.events.last == "play clip10@0")
        #expect(session.holds == 0)
        #expect(!engines.paused)
    }

    @Test func interruptionMidCycleStillRestores() async {
        queue.enqueueClip(clip(10))
        queue.enqueueClip(clip(20))
        await until { cycle.phase == .ducked }
        // A call: the output finishes its clip (no resume after a call),
        // the next one can't start and finishes at once, the session can't
        // be re-activated while the call lasts.
        session.failActivate = true
        output.finishCurrent()
        output.finishCurrent()
        #expect(queue.isIdle)
        await until { cycle.phase == .idle }
        #expect(!session.ducking)
        #expect(!engines.paused)
        #expect(session.holds == 0)
        #expect(log.events.suffix(4) == ["category mix", "deactivate notify", "activate refused", "mics resumed"])
        // The call ended: the next clip ducks again.
        session.failActivate = false
        queue.enqueueClip(clip(30))
        await until { cycle.phase == .ducked }
        #expect(session.ducking)
    }

    @Test func flushWhileDuckingResumesMicsWithoutDucking() async {
        queue.enqueueClip(clip(10))
        queue.flush() // the loop ended before the cycle got going
        await until { cycle.phase == .idle }
        #expect(!session.ducking)
        #expect(!log.events.contains { $0.hasPrefix("play") })
        #expect(log.events.contains("mics resumed"))
        #expect(session.holds == 0)
    }

    @Test func loopEndingWhileDuckedRestores() async {
        queue.enqueueClip(clip(10))
        queue.enqueueClip(clip(20))
        await until { cycle.phase == .ducked }
        queue.flush()
        await until { cycle.phase == .idle }
        #expect(!session.ducking)
        #expect(!engines.paused)
        #expect(!log.events.contains("play clip20@0"))
    }

    @Test func yieldForPTTResumesTheClipUnducked() async {
        output.pausePosition = 4
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        await cycle.yieldMic()
        #expect(cycle.phase == .bypass)
        #expect(Array(log.events.suffix(7)) == [
            "pause", "engine stop", "category mix", "deactivate notify", "activate", "mics resumed", "play clip10@4",
        ])
        output.finishCurrent()
        #expect(queue.isIdle)
        #expect(cycle.phase == .idle)
        #expect(session.holds == 0)
    }

    @Test func yieldWithoutACycleDoesNothing() async {
        await cycle.yieldMic()
        #expect(log.events.isEmpty)
    }

    @Test func restoreWaitsForAnEarcon() async {
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        engines.otherOutputBusy = true // the roger after the clip
        output.finishCurrent()
        try? await Task.sleep(for: .milliseconds(100))
        #expect(session.ducking)
        engines.otherOutputBusy = false
        await until { cycle.phase == .idle }
        #expect(!session.ducking)
    }

    @Test func cyclesSerializeOnTheSessionChain() async {
        // A session re-apply already on the chain runs before the duck: the
        // duck cannot start while the re-apply is still held open.
        let gate = Gate()
        var reapplied = false
        chain.enqueue {
            await gate.wait()
            reapplied = true
            log.events.append("reapply")
        }
        queue.enqueueClip(clip(10))
        try? await Task.sleep(for: .milliseconds(60))
        #expect(cycle.phase == .ducking)
        #expect(log.events.isEmpty)
        gate.open = true
        await until { cycle.phase == .ducked }
        #expect(reapplied)
        #expect(log.events.first == "reapply")
    }

    @Test func abandonForgetsTheCycleForAReapply() async {
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        queue.flush()
        #expect(cycle.phase == .tail)
        cycle.abandon()
        #expect(cycle.phase == .idle)
        #expect(session.holds == 0)
        try? await Task.sleep(for: .milliseconds(80))
        #expect(!log.events.contains("category mix")) // the re-apply sets it
    }

    @Test func disabledPassesThrough() async {
        cycle.isEnabled = { false }
        queue.enqueueClip(clip(10))
        #expect(log.events == ["play clip10@0"])
        #expect(cycle.phase == .idle)
        output.finishCurrent()
        #expect(log.events == ["play clip10@0", "engine stop"])
    }

    @Test func urgentPresetWhileDuckingReplacesTheWaitingClip() async {
        output.pausePosition = 0
        queue.enqueueClip(clip(10))
        queue.enqueueSpeech("HAZARD", urgent: true)
        await until { cycle.phase == .ducked }
        #expect(log.events.filter { $0.hasPrefix("play") || $0.hasPrefix("say") } == ["say HAZARD"])
        output.finishCurrent()
        #expect(log.events.last == "play clip10@0")
    }

    // MARK: Review fixes

    @Test func backgroundPlaysUnduckedWithoutTouchingMics() async {
        engines.mayDuck = false
        queue.enqueueClip(clip(10))
        #expect(cycle.phase == .bypass)
        #expect(log.events == ["play clip10@0"])
        #expect(!engines.keepAlive && engines.keepAlives == 0)
        output.finishCurrent()
        try? await Task.sleep(for: .milliseconds(60))
        #expect(log.events == ["play clip10@0", "engine stop"])
        #expect(cycle.phase == .idle)
    }

    @Test func goingToTheBackgroundBeforeTheDuckRunsBypassesWithoutPausing() async {
        let gate = Gate()
        chain.enqueue { await gate.wait() }
        queue.enqueueClip(clip(10))
        #expect(cycle.phase == .ducking)
        engines.mayDuck = false // locked while the duck waited on the chain
        gate.open = true
        await until { cycle.phase == .bypass }
        #expect(log.events == ["play clip10@0"])
        #expect(!engines.keepAlive)
    }

    @Test func keepAliveSpansTheWholeCycle() async {
        queue.enqueueClip(clip(10))
        #expect(engines.keepAlive)
        await until { cycle.phase == .ducked }
        #expect(engines.keepAlive)
        output.finishCurrent()
        #expect(engines.keepAlive) // the tail too
        await until { cycle.phase == .idle }
        #expect(!engines.keepAlive)
        #expect(engines.keepAlives == 1)
    }

    @Test func keepAliveEndsOnAbandon() async {
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        queue.flush()
        cycle.abandon()
        #expect(!engines.keepAlive)
    }

    @Test func windowOpeningBeforeTheDuckRunsBypassesWithoutPausing() async {
        let gate = Gate()
        chain.enqueue { await gate.wait() }
        queue.enqueueClip(clip(10))
        engines.micBusy = true // a wake-word window started opening
        gate.open = true
        await until { cycle.phase == .bypass }
        #expect(log.events == ["play clip10@0"]) // mics never paused
    }

    @Test func restoreCategoryFailureAsksForAReapply() async {
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        session.failSetDucking = true
        output.finishCurrent()
        await until { cycle.phase == .idle }
        #expect(engines.restoreFailures == 1)
        #expect(log.events.suffix(5) == ["category refused", "deactivate notify", "activate", "mics resumed", "reapply requested"])
        #expect(session.holds == 0)
    }

    @Test func yieldStopsAnEarconThatOutlastsTheWait() async {
        cycle.quietWait = .milliseconds(20)
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        engines.otherOutputBusy = true // never ends by itself
        await cycle.yieldMic()
        #expect(engines.stoppedOther == 1)
        #expect(log.events.firstIndex(of: "earcon stopped")! < log.events.lastIndex(of: "category mix")!)
        #expect(cycle.phase == .bypass)
    }

    @Test func pttReleasedDuringTheYieldStartsNothingAndTheClipResumes() async {
        output.pausePosition = 6
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        var held = true
        var began = false
        engines.otherOutputBusy = true // the yield waits a moment...
        let press = Task {
            await cycle.yieldMic(stillHeld: { held }) { began = true }
        }
        try? await Task.sleep(for: .milliseconds(20))
        held = false // ...and the rider lets go meanwhile
        engines.otherOutputBusy = false
        let started = await press.value
        #expect(!started && !began) // no recording, nothing to send
        #expect(log.events.last == "play clip10@6") // resumed, unducked
        #expect(cycle.phase == .bypass && !session.ducking && !engines.paused)
        output.finishCurrent()
        #expect(queue.isIdle && cycle.phase == .idle)
    }

    @Test func pttHeldThroughTheYieldBeginsWithTheMicsBack() async {
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        var micsBackAtBegin = false
        let started = await cycle.yieldMic(stillHeld: { true }) { micsBackAtBegin = !engines.paused }
        #expect(started && micsBackAtBegin)
    }

    @Test func yieldDuringDuckingWaitsForTheDuckThenRestores() async {
        queue.enqueueClip(clip(10))
        #expect(cycle.phase == .ducking)
        await cycle.yieldMic() // queued behind the duck on the chain
        #expect(cycle.phase == .bypass)
        #expect(log.events == [
            "mics paused", "category duck", "deactivate", "activate", "play clip10@0",
            "pause", "engine stop", "category mix", "deactivate notify", "activate", "mics resumed", "play clip10@0",
        ])
        #expect(!engines.paused && session.holds == 0)
    }

    @Test func pttPressDuringDuckingBypassesAndTheYieldIsANoOp() async {
        queue.enqueueClip(clip(10))
        engines.micBusy = true // the press itself (ptt != idle)
        let started = await cycle.yieldMic(stillHeld: { true }) {}
        #expect(started)
        #expect(cycle.phase == .bypass)
        #expect(log.events == ["play clip10@0"]) // never paused, never ducked
        #expect(!session.ducking)
    }

    @Test func abandonRacingAQueuedDuck() async {
        // A re-apply is running on the chain when a clip arrives: its duck
        // queues behind it. The re-apply flushes and abandons; the duck
        // then finds nothing to play.
        let gate = Gate()
        chain.enqueue {
            await gate.wait()
            queue.flush()
            cycle.abandon()
            log.events.append("reapply")
        }
        queue.enqueueClip(clip(10))
        #expect(cycle.phase == .ducking)
        cycle.abandon() // a ducking queued behind is left to run
        #expect(cycle.phase == .ducking)
        gate.open = true
        await until { log.events.contains("mics resumed") }
        #expect(cycle.phase == .idle)
        #expect(log.events == ["engine stop", "reapply", "mics paused", "mics resumed"]) // the flush, then the empty duck
        #expect(!session.ducking && session.holds == 0 && !engines.keepAlive)
    }

    @Test func rogerAfterClipsInTheChain() async {
        let earcons = FakeRogerEarcons(log: log, engines: engines)
        let roger = RogerAfterClips(inner: cycle, earcons: earcons)
        roger.rogerDelay = .milliseconds(10)
        let q = PlaybackQueue(output: roger)
        q.enqueueClip(clip(10))
        q.enqueueClip(clip(20))
        await until { cycle.phase == .ducked }
        output.finishCurrent()
        #expect(log.events.last == "earcon roger") // between the clips, still ducked
        await until { log.events.last == "play clip20@0" }
        earcons.end()
        #expect(cycle.phase == .ducked)
        output.finishCurrent() // the second roger: queue idles after it
        await until { cycle.phase == .tail || cycle.phase == .restoring }
        try? await Task.sleep(for: .milliseconds(100)) // tail passes; the roger still sounds
        #expect(session.ducking && cycle.isActive)
        earcons.end()
        await until { cycle.phase == .idle }
        #expect(log.events.filter { $0 == "category duck" }.count == 1)
        #expect(log.events.filter { $0 == "earcon roger" }.count == 2)
        #expect(Array(log.events.suffix(5)) == ["engine stop", "category mix", "deactivate notify", "activate", "mics resumed"])
    }

    // MARK: Leaving the foreground

    @Test func finishNowRestoresAndResumesTheClipUnducked() async {
        output.pausePosition = 3
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        await cycle.finishNow()
        #expect(cycle.phase == .bypass)
        #expect(Array(log.events.suffix(7)) == [
            "pause", "engine stop", "category mix", "deactivate notify", "activate", "mics resumed", "play clip10@3",
        ])
        #expect(!session.ducking && !engines.paused && !engines.keepAlive && session.holds == 0)
        output.finishCurrent()
        #expect(queue.isIdle && cycle.phase == .idle)
    }

    @Test func finishNowDuringTheTailRestoresWithoutWaiting() async {
        cycle.tail = .seconds(5)
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .ducked }
        output.finishCurrent()
        #expect(cycle.phase == .tail)
        await cycle.finishNow()
        #expect(cycle.phase == .idle)
        #expect(!session.ducking && !engines.paused)
        #expect(log.events.filter { $0 == "category mix" }.count == 1)
    }

    @Test func finishNowWithoutACycleDoesNothing() async {
        await cycle.finishNow()
        #expect(log.events.isEmpty)
    }

    @Test func finishNowDuringDuckingBypassesOnceInBackground() async {
        queue.enqueueClip(clip(10))
        #expect(cycle.phase == .ducking)
        engines.mayDuck = false // resign-active: the app is leaving the front
        await cycle.finishNow()
        #expect(cycle.phase == .bypass)
        #expect(log.events == ["play clip10@0"]) // never paused, never ducked
    }

    @Test func leavingTheFrontWhileMicsPauseBypasses() async {
        engines.duringPause = { engines.mayDuck = false }
        queue.enqueueClip(clip(10))
        await until { cycle.phase == .bypass }
        #expect(log.events == ["mics paused", "mics resumed", "play clip10@0"])
        #expect(!session.ducking && session.holds == 0 && !engines.keepAlive)
    }
}
