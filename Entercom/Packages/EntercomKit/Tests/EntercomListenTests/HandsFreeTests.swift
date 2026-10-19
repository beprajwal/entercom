import Foundation
import Observation
import Testing
@testable import EntercomListen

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
    func start(title: String, onPress: @escaping () -> Void) { self.onPress = onPress }
    func stop() { onPress = nil }
    func press() { onPress?() }
}

@MainActor
final class Rig {
    let trigger = FakeTrigger()
    var backends: [FakeBackend] = []
    var holds = 0
    var acquires = 0
    var results: [CommandResult] = []
    var opens = 0
    var ownAudio = false
    var configure: (FakeBackend) -> Void = { _ in }
    lazy var handsFree: HandsFree = {
        let h = HandsFree(
            trigger: trigger,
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

    @Test func aPresetHeardWhileOurOwnAudioPlaysIsNotResent() async {
        let rig = Rig()
        rig.configure = { $0.granted = true }
        rig.handsFree.rebuild(labels: Self.keys)
        rig.handsFree.configure(active: true, earbud: true, wake: false)
        #expect(await eventually { rig.trigger.isArmed })
        rig.trigger.press()
        #expect(await eventually { rig.handsFree.isListening })

        // An urgent preset arrives and is read out while the window is open;
        // the mic matches "HAZARD" off the speaker.
        rig.ownAudio = true
        rig.current.close(with: .preset("HAZARD"))
        #expect(rig.results == [.cancelled])
        #expect(rig.current.isEcho?() == true) // the engine ignores what it hears, too

        // The rider saying it with nothing playing is sent.
        rig.ownAudio = false
        rig.trigger.press()
        #expect(await eventually { rig.handsFree.isListening })
        rig.current.close(with: .preset("HAZARD"))
        #expect(rig.results == [.cancelled, .preset("HAZARD")])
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
        rig.handsFree.configure(active: true, earbud: true, wake: false)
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

private func check(_ gate: inout EchoGate, ownAudioPlaying: Bool, at t: TimeInterval) -> Bool {
    gate.isEcho(ownAudioPlaying: ownAudioPlaying, at: t)
}

@Suite struct EchoGateTests {
    @Test func echoWhileOwnAudioPlaysAndForTheTailAfter() {
        var gate = EchoGate(tail: 0.8)
        #expect(!check(&gate, ownAudioPlaying: false, at: 0))
        #expect(check(&gate, ownAudioPlaying: true, at: 1))
        #expect(check(&gate, ownAudioPlaying: true, at: 2))
        #expect(check(&gate, ownAudioPlaying: false, at: 2.5)) // results trail the audio
        #expect(!check(&gate, ownAudioPlaying: false, at: 2.9))
    }
}
