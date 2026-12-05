@testable import EntercomListen
import EntercomVoice
import Foundation
import Observation
import Testing

/// Stands in for `HandsFreeEngine`. Mirrors its awkward bit: `stop()` while
/// a wake start is in flight doesn't stop that start — it still ends with
/// the mic live (`phase == .wake`) — so the coordinator must stop it again.
@MainActor
@Observable
final class FakeBackend: HandsFreeBackend {
    var labels: [String]
    var phase: HandsFree.Phase = .idle
    var modelStatus: SpeechModelStatus = .installed
    var speechAuthorized = true
    var heard = ""
    var level: Float = 0
    var windowDeadline: TimeInterval?
    var isWakeListeningEnabled = false

    /// Permissions granted before (no prompt needed).
    @ObservationIgnored var granted = false
    @ObservationIgnored var prepareCount = 0
    @ObservationIgnored var stopCount = 0
    @ObservationIgnored var log: [String] = []
    /// Suspend `prepare()` / a wake start until `release()`.
    @ObservationIgnored var gatePrepare = false
    @ObservationIgnored var gateStart = false
    @ObservationIgnored var startError: Error?
    @ObservationIgnored private var waiters: [CheckedContinuation<Void, Never>] = []
    @ObservationIgnored var opened: (() -> Void)?
    @ObservationIgnored var result: ((CommandResult) -> Void)?
    @ObservationIgnored var isEcho: (() -> Bool)?

    init(labels: [String]) { self.labels = labels }

    var waiting: Bool { !waiters.isEmpty }

    func release() {
        let w = waiters
        waiters = []
        for c in w { c.resume() }
    }

    private func hold() async { await withCheckedContinuation { waiters.append($0) } }

    func setCallbacks(opened: @escaping () -> Void, result: @escaping (CommandResult) -> Void,
                      isEcho: @escaping () -> Bool) {
        self.opened = opened
        self.result = result
        self.isEcho = isEcho
    }

    func prepare() async throws {
        prepareCount += 1
        log.append("prepare")
        if gatePrepare { await hold() }
    }

    func adoptGrantedPermissions() -> Bool { granted }
    func refreshModelStatus() async {}

    func setWakeListening(_ on: Bool) async throws {
        log.append("wake \(on)")
        isWakeListeningEnabled = on
        guard on else { phase = .idle; return }
        if gateStart { await hold() }
        if let startError {
            phase = .failed("start")
            throw startError
        }
        phase = .wake // even if stop() ran meanwhile, like the engine
    }

    func toggleCommandWindow() async {
        log.append("toggle")
        if gateStart { await hold() }
        phase = .listening
        opened?()
    }

    func cancelCommandWindow() {
        log.append("cancel")
        phase = isWakeListeningEnabled ? .wake : .idle
        result?(.cancelled)
    }

    func stop() async {
        stopCount += 1
        log.append("stop")
        isWakeListeningEnabled = false
        phase = .idle
    }

    /// The engine closes a window with `r`.
    func close(with r: CommandResult) {
        phase = isWakeListeningEnabled ? .wake : .idle
        result?(r)
    }
}

@MainActor
final class FakeTrigger: PressTrigger {
    private var onPress: (() -> Void)?
    var isArmed: Bool { onPress != nil }
    private(set) var startCount = 0
    func start(onPress: @escaping () -> Void) { startCount += 1; self.onPress = onPress }
    func stop() { onPress = nil }
    func press() { onPress?() }
}

@MainActor
final class Rig {
    let trigger = FakeTrigger()
    /// Set before first use to drive the coordinator with a real trigger.
    var pressTrigger: (any PressTrigger)?
    var backends: [FakeBackend] = []
    var holds = 0
    var acquires = 0
    var results: [CommandResult] = []
    var opens = 0
    var ownAudio = false
    var configure: (FakeBackend) -> Void = { _ in }
    lazy var handsFree: HandsFree = {
        let h = HandsFree(
            trigger: pressTrigger ?? trigger,
            acquireSession: { [unowned self] in self.holds += 1; self.acquires += 1 },
            releaseSession: { [unowned self] in self.holds -= 1 },
            makeBackend: { [unowned self] labels in
                let b = FakeBackend(labels: labels)
                self.configure(b)
                self.backends.append(b)
                return b
            }
        )
        h.holdReleaseDelay = .zero
        h.onResult = { [unowned self] in self.results.append($0) }
        h.onWindowOpened = { [unowned self] in self.opens += 1 }
        h.isOwnAudioPlaying = { [unowned self] in self.ownAudio }
        return h
    }()

    var current: FakeBackend { backends.last! }
}

/// Lets queued main-actor tasks run.
@MainActor
func settle(_ rounds: Int = 50) async {
    for _ in 0..<rounds { await Task.yield() }
}

/// Waits (bounded) until `condition` holds.
@MainActor
func eventually(_ condition: () -> Bool) async -> Bool {
    for _ in 0..<2_000 {
        if condition() { return true }
        await Task.yield()
    }
    return condition()
}

@MainActor
@Suite struct HandsFreeTests {
    static let keys = ["STOPPING", "HAZARD", "REGROUP", "PUNCTURE", "LEFT", "RIGHT"]

    @Test func aRebuildStopsTheOldEngineAtOnceEvenDuringADownload() async {
        let rig = Rig()
        rig.configure = { $0.gatePrepare = true; $0.modelStatus = .notInstalled }
        rig.handsFree.rebuild(labels: Self.keys)
        let old = rig.current
        rig.handsFree.download()
        #expect(await eventually { old.waiting }) // the download is in progress
        old.phase = .wake // e.g. still listening on the old loop

        rig.handsFree.rebuild(labels: ["A", "B", "C", "D", "E", "F"])
        #expect(await eventually { old.stopCount == 1 }) // not queued behind the download
        let new = rig.current
        #expect(new !== old)

        // The old engine's late window and result go nowhere.
        old.opened?()
        old.result?(.preset("HAZARD"))
        #expect(rig.opens == 0)
        #expect(rig.results.isEmpty)
        new.result?(.preset("A"))
        #expect(rig.results == [.preset("A")])
        old.release()
    }

    @Test func aRebuildDuringAWakeStartStopsTheOldEngineAndKeepsItsMicOff() async {
        let rig = Rig()
        rig.configure = { $0.granted = true; $0.gateStart = true }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.configure(active: true, earbud: false, wake: true)
        let old = rig.current
        #expect(await eventually { old.waiting }) // the chain is busy with the start
        rig.handsFree.rebuild(labels: ["A", "B", "C", "D", "E", "F"])
        #expect(await eventually { old.stopCount == 1 }) // at once, not behind the start
        old.release() // the start completes after the stop (mic live again)…
        #expect(await eventually { old.stopCount == 2 }) // …so it is stopped again
        #expect(old.phase == .idle)
        rig.current.release()
    }

    @Test func theEngineIsToldWhenOurOwnAudioPlays() async {
        // Echo is filtered in the engine, by audio time (OwnAudioTimeline):
        // the coordinator only hands it the "own audio is sounding" check.
        let rig = Rig()
        rig.configure = { $0.granted = true }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.ownAudio = true
        #expect(rig.current.isEcho?() == true)
        rig.ownAudio = false
        #expect(rig.current.isEcho?() == false)
    }

    @Test func aPresetSaidRightAfterOurAudioEndsIsDelivered() async {
        // "entercom hazard" right after a roger: the engine's audio-time
        // filter already dropped any echo words; a match that arrives is
        // the rider's and must go out.
        let rig = Rig()
        rig.handsFree.rebuild(labels: Self.keys)
        rig.ownAudio = true // the roger…
        rig.ownAudio = false // …ended a moment ago
        rig.current.close(with: .preset("HAZARD"))
        #expect(rig.results == [.preset("HAZARD")])
    }

    @Test func aClipIsNotTreatedAsEcho() async {
        let rig = Rig()
        rig.handsFree.rebuild(labels: Self.keys)
        rig.ownAudio = true
        rig.current.result?(.clip([0, 0]))
        #expect(rig.results == [.clip([0, 0])])
    }

    @Test func puttingALoopOnAirNeverPrompts() async {
        let rig = Rig()
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.configure(active: true, earbud: true, wake: true)
        await settle()
        #expect(rig.current.prepareCount == 0)
        #expect(!rig.trigger.isArmed)
        #expect(!rig.current.isWakeListeningEnabled)

        // The rider turns a toggle on: now it may ask.
        rig.handsFree.requestPermissions()
        #expect(await eventually { rig.current.phase == .wake })
        #expect(rig.current.prepareCount == 1)
        #expect(rig.trigger.isArmed)
    }

    @Test func permissionsGrantedEarlierAreAdoptedWithoutAPrompt() async {
        let rig = Rig()
        rig.configure = { $0.granted = true }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.configure(active: true, earbud: false, wake: true)
        #expect(await eventually { rig.current.phase == .wake })
        #expect(rig.current.prepareCount == 0)
    }

    @Test func noModelNoPromptFromAToggle() async {
        let rig = Rig()
        rig.configure = { $0.modelStatus = .notInstalled }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.requestPermissions()
        await settle()
        #expect(rig.current.prepareCount == 0) // DOWNLOAD VOICE MODEL asks
    }

    @Test func theHoldIsTakenBeforeTheWakeStartAndGivenBackIfItFails() async {
        struct Boom: Error {}
        let rig = Rig()
        rig.configure = { $0.granted = true; $0.gateStart = true; $0.startError = Boom() }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.configure(active: true, earbud: false, wake: true)
        #expect(await eventually { rig.current.waiting })
        #expect(rig.current.phase == .idle) // the engine hasn't said anything yet…
        #expect(rig.holds == 1) // …and the session is already held
        rig.current.release()
        #expect(await eventually { rig.holds == 0 })
        #expect(rig.handsFree.prepareError != nil)
    }

    @Test func theHoldIsTakenBeforeAnEarbudWindowOpens() async {
        let rig = Rig()
        rig.configure = { $0.granted = true }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.configure(active: true, earbud: true, wake: false, standby: true)
        #expect(await eventually { rig.trigger.isArmed })
        rig.current.gateStart = true
        rig.trigger.press()
        #expect(await eventually { rig.current.waiting })
        #expect(rig.holds == 1)
        rig.current.release()
        #expect(await eventually { rig.handsFree.isListening })
        rig.current.close(with: .silence)
        #expect(await eventually { rig.holds == 0 })
        #expect(rig.acquires == 1)
    }

    @Test func theEarbudIsArmedOnlyWhileAMicIsLive() async {
        let rig = Rig()
        rig.configure = { $0.granted = true }
        rig.handsFree.rebuild(labels: Self.keys)
        // Neither WAKE nor STANDBY: the press would never reach us.
        rig.handsFree.configure(active: true, earbud: true, wake: false)
        await settle()
        #expect(!rig.trigger.isArmed)
        rig.handsFree.configure(active: true, earbud: true, wake: true)
        #expect(await eventually { rig.trigger.isArmed })
        rig.handsFree.configure(active: true, earbud: true, wake: false)
        #expect(await eventually { !rig.trigger.isArmed })
    }

    @Test func stopAllWaitsForAWakeStartInFlightAndKeepsTheMicOff() async {
        let rig = Rig()
        rig.configure = { $0.granted = true; $0.gateStart = true }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.configure(active: true, earbud: false, wake: true)
        let b = rig.current
        #expect(await eventually { b.waiting })

        var stopped = false
        Task { await rig.handsFree.stopAll(); stopped = true }
        await settle()
        #expect(!stopped) // behind the start
        b.release()
        #expect(await eventually { stopped })
        #expect(b.phase == .idle)
        #expect(!b.isWakeListeningEnabled)

        // A configure meanwhile (library change) starts nothing until resume.
        rig.handsFree.configure(active: true, earbud: false, wake: true)
        await settle()
        #expect(b.phase == .idle)
        b.gateStart = false
        rig.handsFree.resume()
        #expect(await eventually { b.phase == .wake })
    }

    // MARK: Kept-trigger suspension (a ducked run in mix mode, issue #60)

    private func armedEarbudRig(wake: Bool = true) async -> Rig {
        let rig = Rig()
        rig.configure = { $0.granted = true }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.configure(active: true, earbud: true, wake: wake, standby: !wake)
        _ = await eventually { rig.trigger.isArmed && (!wake || rig.current.phase == .wake) }
        return rig
    }

    @Test func aKeptTriggerSuspensionStopsTheMicButKeepsTheEarbudArmed() async {
        let rig = await armedEarbudRig()
        await rig.handsFree.stopAll(keepingTrigger: true)
        #expect(rig.trigger.isArmed)
        #expect(rig.current.phase == .idle)
        #expect(!rig.current.isWakeListeningEnabled)
    }

    @Test func aPlainStopAllStillDisarmsTheEarbud() async {
        let rig = await armedEarbudRig()
        await rig.handsFree.stopAll()
        #expect(!rig.trigger.isArmed)
        #expect(rig.current.phase == .idle)
    }

    @Test func aPlainStopAllDuringAKeptSuspensionDisarmsIt() async {
        let rig = await armedEarbudRig()
        await rig.handsFree.stopAll(keepingTrigger: true)
        await rig.handsFree.stopAll()
        #expect(!rig.trigger.isArmed)
        // And a kept one afterwards does not bring it back.
        await rig.handsFree.stopAll(keepingTrigger: true)
        rig.handsFree.configure(active: true, earbud: true, wake: true)
        await settle()
        #expect(!rig.trigger.isArmed)
    }

    @Test func theTriggerIsNotRestartedAcrossAKeptSuspendResumeCycle() async {
        let rig = await armedEarbudRig()
        #expect(rig.trigger.startCount == 1)
        for _ in 0..<3 {
            await rig.handsFree.stopAll(keepingTrigger: true)
            rig.handsFree.resume()
            #expect(await eventually { rig.current.phase == .wake })
        }
        #expect(rig.trigger.startCount == 1)
        #expect(rig.trigger.isArmed)
    }

    @Test func aReconcileDuringAKeptSuspensionDoesNotDisarmTheEarbud() async {
        let rig = await armedEarbudRig()
        await rig.handsFree.stopAll(keepingTrigger: true)
        rig.handsFree.configure(active: true, earbud: true, wake: true)
        await settle()
        #expect(rig.trigger.isArmed)
        #expect(rig.current.phase == .idle) // the mic stays off
    }

    @Test func aPressDuringAKeptSuspensionWaitsForTheResumeAndOpensOneWindow() async {
        let rig = await armedEarbudRig()
        var hooks = 0
        rig.handsFree.onPressWhileSuspended = { hooks += 1 }
        await rig.handsFree.stopAll(keepingTrigger: true)
        rig.current.log.removeAll()
        rig.trigger.press()
        rig.trigger.press()
        await settle()
        #expect(hooks == 1)
        #expect(rig.opens == 0)
        #expect(!rig.current.log.contains("toggle"))
        #expect(rig.current.phase == .idle)
        rig.handsFree.resume()
        #expect(await eventually { rig.handsFree.isListening })
        #expect(rig.opens == 1)
        #expect(rig.current.log.filter { $0 == "toggle" }.count == 1)
        await settle()
        #expect(rig.opens == 1)
    }

    @Test func aPendingPressIsDroppedWhenTheWindowIsRefusedAtResume() async {
        let rig = await armedEarbudRig()
        rig.handsFree.shouldOpenWindow = { false }
        await rig.handsFree.stopAll(keepingTrigger: true)
        rig.trigger.press()
        rig.handsFree.resume()
        await settle()
        #expect(rig.opens == 0)
        #expect(!rig.current.log.contains("toggle"))
        // It is not replayed by a later resume either.
        rig.handsFree.shouldOpenWindow = { true }
        await rig.handsFree.stopAll(keepingTrigger: true)
        rig.handsFree.resume()
        await settle()
        #expect(rig.opens == 0)
    }

    @Test func aPendingPressIsDroppedWhenAPlainStopAllIntervenes() async {
        let rig = await armedEarbudRig()
        await rig.handsFree.stopAll(keepingTrigger: true)
        rig.trigger.press()
        await rig.handsFree.stopAll()
        rig.handsFree.resume()
        #expect(await eventually { rig.current.phase == .wake })
        await settle()
        #expect(rig.opens == 0)
        #expect(!rig.current.log.contains("toggle"))
    }

    @Test func aPendingPressIsDroppedWhenTheLoopGoesInactiveOrTheEarbudOff() async {
        for (active, earbud) in [(false, true), (true, false)] {
            let rig = await armedEarbudRig()
            await rig.handsFree.stopAll(keepingTrigger: true)
            rig.trigger.press()
            rig.handsFree.configure(active: active, earbud: earbud, wake: true)
            await settle()
            rig.handsFree.configure(active: true, earbud: true, wake: true)
            rig.handsFree.resume()
            await settle()
            #expect(rig.opens == 0, "active \(active) earbud \(earbud)")
            #expect(!rig.current.log.contains("toggle"))
        }
    }

    @Test func aPendingPressIsDroppedByARebuild() async {
        let rig = await armedEarbudRig()
        await rig.handsFree.stopAll(keepingTrigger: true)
        rig.trigger.press()
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.resume()
        await settle()
        #expect(rig.opens == 0)
        #expect(rig.backends.allSatisfy { !$0.log.contains("toggle") })
    }

    @Test func aPressDuringPTTWhileKeptIsStillIgnored() async {
        let rig = await armedEarbudRig()
        var hooks = 0
        rig.handsFree.onPressWhileSuspended = { hooks += 1 }
        await rig.handsFree.pauseForPTT()
        await rig.handsFree.stopAll(keepingTrigger: true)
        rig.trigger.press()
        rig.handsFree.resume()
        await settle()
        #expect(hooks == 0)
        #expect(rig.opens == 0)
    }

    @Test func pttWaitsForAWakeStartInFlightAndTheMicStaysOff() async {
        let rig = Rig()
        rig.configure = { $0.granted = true; $0.gateStart = true }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.configure(active: true, earbud: false, wake: true)
        let b = rig.current
        #expect(await eventually { b.waiting })

        var paused = false
        Task { await rig.handsFree.pauseForPTT(); paused = true }
        await settle()
        #expect(!paused)
        b.release()
        #expect(await eventually { paused })
        #expect(b.phase == .idle) // the recorder may start now

        b.gateStart = false
        rig.handsFree.resumeAfterPTT()
        #expect(await eventually { b.phase == .wake })
    }

    @Test func aHoldResetForgetsTheHoldWithoutReleasingIt() async {
        let rig = Rig()
        rig.configure = { $0.granted = true }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.configure(active: true, earbud: false, wake: true)
        #expect(await eventually { rig.current.phase == .wake })
        #expect(rig.handsFree.holdsSession)
        rig.handsFree.sessionHoldsWereReset()
        #expect(!rig.handsFree.holdsSession)
        await rig.handsFree.stopAll()
        await settle()
        #expect(rig.holds == 1) // never released: the counter was zeroed elsewhere
    }
}

@Suite struct OwnAudioTimelineTests {
    static func seg(_ words: [(String, Double, Double)], final: Bool = true) -> TranscriptSegment {
        TranscriptSegment(text: words.map(\.0).joined(separator: " "), start: words.first?.1 ?? 0,
                          end: words.last?.2 ?? 0, isFinal: final,
                          words: words.map { .init($0.0, start: $0.1, end: $0.2) })
    }

    @Test func wordsInsideOurAudioAreDroppedHoweverLateTheyArrive() {
        var t = OwnAudioTimeline(margin: 0.25)
        t.mark(playing: true, at: 10)  // a hazard read out from 10 s…
        t.mark(playing: false, at: 11.5) // …to 11.5 s on the mic's clock
        // Its final result arrives later (at arrival nothing plays): the
        // words are judged by their audio times.
        #expect(t.filter(Self.seg([("hazard", 10.4, 10.9)])) == nil)
        #expect(t.filter(Self.seg([("hazard", 11.6, 12.0)])) == nil) // within the margin
        let riders = Self.seg([("regroup", 13, 13.5)])
        #expect(t.filter(riders) == riders)
    }

    @Test func theSlackIsLongerAfterOurAudioThanBefore() {
        var t = OwnAudioTimeline() // 0.25 s before, 0.5 s after
        t.mark(playing: true, at: 10)
        t.mark(playing: false, at: 11)
        #expect(t.filter(Self.seg([("hazard", 9.6, 9.7)])) != nil)  // 0.3 s before: the rider
        #expect(t.filter(Self.seg([("hazard", 9.7, 9.8)])) == nil)  // 0.2 s before: ours
        #expect(t.filter(Self.seg([("hazard", 11.4, 11.6)])) == nil) // 0.4 s after: ring-out
        #expect(t.filter(Self.seg([("hazard", 11.6, 11.9)])) != nil) // 0.6 s after: the rider
        let samples = (0..<60).map(Float.init) // 6 s from 8 s at 10 Hz
        let cut = t.removingOwnAudio(from: samples, startingAt: 8, sampleRate: 10)
        // Cut from 9.75 (index 17, rounded down) to 11.5 (index 35).
        #expect(cut == Array(samples[0..<17]) + Array(samples[35..<60]))
    }

    @Test func aMixedSegmentKeepsOnlyTheRidersWords() {
        var t = OwnAudioTimeline(margin: 0.1)
        t.mark(playing: true, at: 5)
        t.mark(playing: false, at: 6)
        let mixed = Self.seg([("hazard", 5.2, 5.6), ("entercom", 7, 7.4), ("left", 7.5, 7.8)])
        let kept = t.filter(mixed)
        #expect(kept?.words.map(\.text) == ["entercom", "left"])
        #expect(kept?.text == "entercom left")
        #expect(kept?.start == 7)
    }

    @Test func anOpenIntervalCoversEverythingAfterItsStart() {
        var t = OwnAudioTimeline(margin: 0.1)
        t.mark(playing: true, at: 3)
        #expect(t.isPlaying)
        #expect(t.filter(Self.seg([("stopping", 50, 51)])) == nil)
        #expect(t.filter(Self.seg([("stopping", 1, 2)])) != nil)
    }

    @Test func aSegmentWithoutWordTimesIsJudgedWhole() {
        var t = OwnAudioTimeline(margin: 0)
        t.mark(playing: true, at: 2)
        t.mark(playing: false, at: 3)
        let volatile = TranscriptSegment(text: "hazard", start: 2.5, end: 2.8, isFinal: false)
        #expect(t.filter(volatile) == nil)
        let later = TranscriptSegment(text: "hazard", start: 4, end: 4.3, isFinal: false)
        #expect(t.filter(later) == later)
    }

    @Test func ourAudioIsCutOutOfAWindowsClip() {
        var t = OwnAudioTimeline(margin: 0)
        // A 4 s window clip from audio time 10 at 10 Hz (40 samples); a
        // received clip played from 11 to 12.
        t.mark(playing: true, at: 11)
        t.mark(playing: false, at: 12)
        let samples = (0..<40).map(Float.init)
        let cut = t.removingOwnAudio(from: samples, startingAt: 10, sampleRate: 10)
        #expect(cut == Array(samples[0..<10]) + Array(samples[20..<40]))
        // Nothing of ours: untouched.
        #expect(OwnAudioTimeline().removingOwnAudio(from: samples, startingAt: 10, sampleRate: 10) == samples)
        // Playing through the end of the window: only the rider's start stays.
        var open = OwnAudioTimeline(margin: 0)
        open.mark(playing: true, at: 13)
        #expect(open.removingOwnAudio(from: samples, startingAt: 10, sampleRate: 10) == Array(samples[0..<30]))
    }

    @Test func aNewPipelineStartsAFreshClock() {
        var t = OwnAudioTimeline(margin: 0)
        t.mark(playing: true, at: 100)
        t.reset(playingNow: false)
        #expect(t.filter(Self.seg([("hazard", 100, 101)])) != nil)
        t.reset(playingNow: true)
        #expect(t.filter(Self.seg([("hazard", 0.2, 0.5)])) == nil)
    }
}
