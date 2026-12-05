import EntercomVoice
import Foundation
import Observation

/// Hands-free input (spec §4 tiers 2 and 3) for the loop on air: one engine
/// (`HandsFreeBackend`, in the app `HandsFreeEngine`) per active loop, its
/// labels the loop's six keys, armed by the Settings toggles — the earbud
/// press (`MuteGestureTrigger` → `toggleCommandWindow()`) and the "Entercom"
/// wake word (beta).
///
/// **Earbud.** The press reaches the app only while its mic is live (it is
/// the press-to-mute gesture), so the trigger is armed only with WAKE or
/// MIC STANDBY configured (Settings says so when neither is). It stays
/// armed through PTT, which has the mic then: a press is ignored instead
/// of leaving the stem unclaimed (macOS: "cannot control" banner).
///
/// `HandsFreeEngine` needs iOS / macOS 26 (SpeechAnalyzer); the app still
/// runs on 17 / 14, so the engine sits behind `HandsFreeBackend` and
/// everything here degrades to "unsupported" (Settings hides the rows). The
/// protocol is also the seam the tests drive with a fake.
///
/// **Session holds.** The engine knows nothing of EntercomVoice's holds, so
/// this takes one (`acquireSession`) *synchronously before* anything that
/// may start the mic — a wake start, a window open — and gives it back
/// shortly after the engine is idle again (or the start failed), so
/// playback or an earcon going idle never deactivates the session under the
/// listening mic, not even while the mic is still starting.
///
/// **Ordering.** Start / stop work on the engine runs one at a time on
/// `chain`; a model download or a permission prompt does not (it can take
/// minutes and must not hold up a stop). Three things act at once instead:
/// a rebuild stops the old engine immediately, `pauseForPTT()` stops the
/// mic for PTT, and `stopAll()` (before a session category change) stops
/// everything and keeps it stopped until `resume()`. After every start the
/// coordinator re-checks those and stops the engine again if one happened
/// meanwhile, so a start in flight can't leave the mic on behind them.
/// `stopAll(keepingTrigger: true)` (a ducked run of clips) stops the mic the
/// same way but leaves the earbud trigger armed, so the remote-command
/// target isn't dropped and re-added per run: a press meanwhile starts
/// nothing (the mic may not run) — it is remembered once, reported through
/// `onPressWhileSuspended`, and handled as a normal press after `resume()`.
/// A plain `stopAll()`, a loop or toggle turned off, or a rebuild drops it.
///
/// **Echo.** Our own audio (`isOwnAudioPlaying`: a clip or a preset read
/// out, an earcon) is stamped on the mic's audio clock by the engine, which
/// drops the words heard in it and cuts it out of window clips (see
/// `OwnAudioTimeline`), so a hazard read out by the speaker while a window
/// is open is not sent back to the loop. Results are not second-guessed by
/// arrival time here: a rider's "entercom hazard" right after a roger is a
/// real command and goes out.
///
/// **Permissions.** Mic and speech prompts appear only from a user action:
/// `download()` (DOWNLOAD VOICE MODEL) or `requestPermissions()` (a
/// hands-free toggle turned on). Putting a loop on air only adopts
/// permissions already granted.
@MainActor
@Observable
public final class HandsFree {
    public enum Phase: Equatable, Sendable {
        case idle
        case starting
        /// Listening for "entercom".
        case wake
        /// A command window is open (R2).
        case listening
        case failed(String)
    }

    /// The OS has SpeechAnalyzer at all.
    public static var isAvailable: Bool {
        if #available(iOS 26.0, macOS 26.0, *) { return true }
        return false
    }

    /// A command window opened: play listen-open.
    @ObservationIgnored public var onWindowOpened: (() -> Void)?
    /// A command window closed.
    @ObservationIgnored public var onResult: ((CommandResult) -> Void)?
    /// An earbud press arrived while `stopAll(keepingTrigger: true)` holds the
    /// mic off (once per suspension): end the suspension so the press can
    /// open its window. The press itself is handled after `resume()`.
    @ObservationIgnored public var onPressWhileSuspended: (() -> Void)?
    /// An earbud press is about to open a window; false refuses it (no members).
    @ObservationIgnored public var shouldOpenWindow: (() -> Bool)?
    /// Our own audio is sounding (see the type's doc on echo).
    @ObservationIgnored public var isOwnAudioPlaying: (() -> Bool)?

    private var backend: (any HandsFreeBackend)?
    /// A model download (or permission prompt) is running.
    public private(set) var preparing = false
    public private(set) var prepareError: String?

    @ObservationIgnored private let trigger: any PressTrigger
    @ObservationIgnored private let makeBackend: ([String]) -> (any HandsFreeBackend)?
    @ObservationIgnored private let acquireSession: () -> Void
    @ObservationIgnored private let releaseSession: () -> Void
    /// How long after the engine went idle the session hold is given back
    /// (the engine stops its mic asynchronously).
    @ObservationIgnored public var holdReleaseDelay: Duration = .milliseconds(300)

    /// Inputs from the app: a loop is on air, and the two toggles.
    @ObservationIgnored private var active = false
    @ObservationIgnored private var earbudOn = false
    @ObservationIgnored private var wakeOn = false
    @ObservationIgnored private var standbyOn = false
    @ObservationIgnored private var pausedForPTT = false
    /// `stopAll()` ran and `resume()` hasn't: nothing may start.
    @ObservationIgnored private var suspended = false
    /// The suspension is a `stopAll(keepingTrigger: true)` (and no plain
    /// `stopAll()` since): the earbud trigger stays armed through it.
    @ObservationIgnored private var keepingTrigger = false
    /// A press came in during a kept-trigger suspension; `resume()` handles it.
    @ObservationIgnored private var pendingPress = false
    /// Permissions were asked (or found granted) on this run.
    @ObservationIgnored private var prepared = false
    @ObservationIgnored private var chain: Task<Void, Never>?
    @ObservationIgnored private var holdingSession = false
    @ObservationIgnored private var holdRelease: Task<Void, Never>?
    /// Mic starts in flight (wake start, window open), by id.
    @ObservationIgnored private var starts: [Int: Task<Void, Never>] = [:]
    @ObservationIgnored private var nextStart = 0

    public init(
        trigger: any PressTrigger,
        acquireSession: @escaping () -> Void,
        releaseSession: @escaping () -> Void,
        makeBackend: @escaping ([String]) -> (any HandsFreeBackend)?
    ) {
        self.trigger = trigger
        self.acquireSession = acquireSession
        self.releaseSession = releaseSession
        self.makeBackend = makeBackend
    }

    // MARK: State for the UI

    public var phase: Phase { backend?.phase ?? .idle }
    public var modelStatus: SpeechModelStatus {
        backend?.modelStatus ?? (Self.isAvailable ? .unknown : .unsupported)
    }
    /// Hands-free can run here (OS, and a model for this device / locale).
    public var isSupported: Bool { Self.isAvailable && modelStatus != .unsupported }
    public var speechDenied: Bool { prepared && !(backend?.speechAuthorized ?? true) }
    public var isListening: Bool { phase == .listening }
    /// Live transcript of the open window.
    public var heard: String { backend?.heard ?? "" }
    /// Mic level 0…1 (poll: not observable).
    public var level: Float { backend?.level ?? 0 }
    /// Seconds until the open window closes by itself (poll: not observable).
    public var windowRemaining: TimeInterval? {
        backend?.windowDeadline.map { max(0, $0 - ProcessInfo.processInfo.systemUptime) }
    }
    /// A mic start is in flight (a wake start or a command window opening,
    /// before its phase shows it): the duck cycle leaves the mic alone.
    public var hasMicStartInFlight: Bool { !starts.isEmpty }
    /// Whether this holds an audio session hold (tests, diagnostics).
    public var holdsSession: Bool { holdingSession }

    // MARK: Wiring

    /// A new engine for a new loop on air (or none: an inactive engine that
    /// Settings uses for the model status and download). The old engine is
    /// stopped now — not behind `chain` — and anything it still reports is
    /// dropped.
    public func rebuild(labels: [String]) {
        let old = backend
        prepared = false
        pendingPress = false
        let new = makeBackend(labels)
        if let new { wire(new) }
        backend = new
        if let old { Task { await old.stop() } }
        if let new {
            watchPhase(new)
            enqueue { await new.refreshModelStatus() }
        } else {
            phaseChanged()
        }
    }

    /// Live key edits: the matcher and recognizer bias follow at once.
    public func setLabels(_ labels: [String]) {
        guard let backend, backend.labels != labels else { return }
        backend.labels = labels
    }

    /// Applies the app's state; starts or stops wake listening and the
    /// earbud trigger to match. `standby`: MIC STANDBY's own mic is live
    /// (the earbud press needs a live mic, WAKE's or standby's). Never
    /// prompts for a permission.
    public func configure(active: Bool, earbud: Bool, wake: Bool, standby: Bool = false) {
        self.active = active
        earbudOn = earbud
        wakeOn = wake
        standbyOn = standby
        if !active || !earbud { pendingPress = false }
        enqueue { [weak self] in await self?.reconcile() }
    }

    /// DOWNLOAD VOICE MODEL: permissions plus the one-time model install.
    public func download() {
        guard let backend, !preparing else { return }
        Task { await prepare(backend) }
    }

    /// A hands-free toggle was turned on: ask for mic + speech now (a user
    /// action) if the model is already here; otherwise DOWNLOAD asks.
    public func requestPermissions() {
        guard let backend, !preparing, !prepared, backend.modelStatus == .installed else { return }
        Task { await prepare(backend) }
    }

    /// On-screen PTT is about to use the mic: stop the engine's (two engines
    /// on one mic fight over the input). Cancels an open window. Not queued
    /// behind `chain`; waits only for a mic start already in flight, which
    /// then stops again.
    public func pauseForPTT() async {
        pausedForPTT = true // the earbud stays claimed; presses are ignored
        await waitForStarts()
        guard pausedForPTT, let backend, phase != .idle || backend.isWakeListeningEnabled else { return }
        await backend.stop()
    }

    public func resumeAfterPTT() {
        guard pausedForPTT else { return }
        pausedForPTT = false
        enqueue { [weak self] in await self?.reconcile() }
    }

    /// Stops all listening before the session category changes, and keeps
    /// it stopped until `resume()`: runs on `chain` behind any start in
    /// flight there, so none can restart the mic afterwards. `keepingTrigger`:
    /// the earbud trigger stays armed (see the type's doc on ordering); once
    /// a plain `stopAll()` has run in the same suspension it stays disarmed.
    public func stopAll(keepingTrigger keep: Bool = false) async {
        keepingTrigger = suspended ? keepingTrigger && keep : keep
        suspended = true
        if !keepingTrigger {
            pendingPress = false
            trigger.stop()
        }
        await enqueue { [weak self] in
            guard let self else { return }
            await self.waitForStarts()
            await self.backend?.stop()
        }.value
    }

    /// After `stopAll()`: listening may start again (per `configure`).
    public func resume() {
        guard suspended else { return }
        suspended = false
        keepingTrigger = false
        enqueue { [weak self] in
            guard let self else { return }
            await self.reconcile()
            // Behind the reconcile, so the engine is back before the window.
            if self.pendingPress {
                self.pendingPress = false
                self.openWindowFromPress()
            }
        }
    }

    /// Media services were reset: every session hold is void
    /// (`AudioSetup.resetHolds()`); forget ours without giving it back.
    public func sessionHoldsWereReset() {
        holdRelease?.cancel()
        holdRelease = nil
        holdingSession = false
    }

    /// Closes the open window with `.cancelled` (PTT plate tapped).
    public func cancelWindow() {
        backend?.cancelCommandWindow()
    }

    // MARK: Internals

    @discardableResult
    private func enqueue(_ work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        let previous = chain
        let task = Task { @MainActor in
            await previous?.value
            await work()
        }
        chain = task
        return task
    }

    /// Callbacks hold the engine weakly and act only while it is current: a
    /// replaced engine's late window or result is dropped.
    private func wire(_ b: any HandsFreeBackend) {
        b.setCallbacks(
            opened: { [weak self, weak b] in
                guard let self, let b, self.backend === b else { return }
                self.onWindowOpened?()
            },
            result: { [weak self, weak b] result in
                guard let self, let b, self.backend === b else { return }
                self.deliver(result)
            },
            isEcho: { [weak self] in self?.isOwnAudioPlaying?() ?? false }
        )
    }

    private func deliver(_ result: CommandResult) {
        onResult?(result)
    }

    private func prepare(_ backend: any HandsFreeBackend) async {
        preparing = true
        prepareError = nil
        do {
            try await backend.prepare()
            prepared = true // permissions are app-wide, whichever engine asked
        } catch {
            prepareError = Self.describe(error)
        }
        preparing = false
        if let current = self.backend, current !== backend { await current.refreshModelStatus() }
        enqueue { [weak self] in await self?.reconcile() }
    }

    /// Nothing may start now (rebuilt meanwhile, PTT, a session change, the
    /// loop or the toggle gone).
    private func mayRun(_ b: any HandsFreeBackend) -> Bool {
        backend === b && active && !pausedForPTT && !suspended
    }

    private func reconcile() async {
        guard let backend else { return trigger.stop() }
        if !prepared, backend.modelStatus == .installed, backend.adoptGrantedPermissions() {
            prepared = true // granted earlier: no prompt
        }
        let ready = prepared && backend.modelStatus == .installed
        // Not `mayRun`: through PTT the gesture stays claimed (presses ignored).
        if active, !suspended || keepingTrigger, earbudOn, ready, wakeOn || standbyOn {
            if !trigger.isArmed { trigger.start { [weak self] in self?.earbudPressed() } }
        } else {
            pendingPress = false
            if trigger.isArmed { trigger.stop() }
        }
        let wantWake = mayRun(backend) && wakeOn && ready
        if !active || suspended {
            if phase != .idle || backend.isWakeListeningEnabled { await backend.stop() }
        } else if wantWake != backend.isWakeListeningEnabled {
            if wantWake {
                await startMic(on: backend) { try await backend.setWakeListening(true) }
            } else {
                do { try await backend.setWakeListening(false) } catch { prepareError = Self.describe(error) }
            }
        }
    }

    /// Takes the session hold first (synchronously), runs `start`, then
    /// stops the engine again if it may no longer run, and gives the hold
    /// back unless the mic is live (a failed start included).
    private func startMic(on b: any HandsFreeBackend, wake: Bool = true,
                          _ start: @escaping @MainActor () async throws -> Void) async {
        takeHold()
        nextStart += 1
        let id = nextStart
        let task = Task { @MainActor [weak self] in
            do {
                try await start()
            } catch {
                self?.prepareError = Self.describe(error)
            }
            guard let self else { return }
            if !self.mayRun(b) || (wake && !self.wakeOn) { await b.stop() }
        }
        starts[id] = task
        await task.value
        starts[id] = nil
        phaseChanged()
    }

    private func waitForStarts() async {
        for task in Array(starts.values) { await task.value }
    }

    /// Earbud semantics: press opens a window, press while listening cancels.
    private func earbudPressed() {
        guard backend != nil else { return }
        if suspended, keepingTrigger {
            // The mic may not run: remember the press once (not while PTT has
            // the mic: ignored as ever) and let the app end the suspension.
            guard active, !pausedForPTT, !pendingPress else { return }
            pendingPress = true
            onPressWhileSuspended?()
            return
        }
        pendingPress = false // this press is the one that counts
        openWindowFromPress()
    }

    private func openWindowFromPress() {
        guard let backend, mayRun(backend) else { return }
        if isListening { return backend.cancelCommandWindow() }
        guard shouldOpenWindow?() ?? true else { return }
        Task { await startMic(on: backend, wake: false) { await backend.toggleCommandWindow() } }
    }

    private func watchPhase(_ b: any HandsFreeBackend) {
        withObservationTracking {
            _ = b.phase
        } onChange: { [weak self, weak b] in
            Task { @MainActor in
                guard let self, let b, self.backend === b else { return }
                self.phaseChanged()
                self.watchPhase(b)
            }
        }
        phaseChanged()
    }

    private func takeHold() {
        holdRelease?.cancel()
        holdRelease = nil
        guard !holdingSession else { return }
        holdingSession = true
        acquireSession()
    }

    /// Holds the session while the engine's mic may be live; releases a
    /// moment after it goes idle (the engine stops its mic asynchronously).
    private func phaseChanged() {
        if micMayBeLive {
            takeHold()
        } else if holdingSession, holdRelease == nil, starts.isEmpty {
            holdRelease = Task { [weak self] in
                guard let delay = self?.holdReleaseDelay else { return }
                try? await Task.sleep(for: delay)
                guard !Task.isCancelled, let self else { return }
                self.holdRelease = nil
                guard self.holdingSession, !self.micMayBeLive, self.starts.isEmpty else { return }
                self.holdingSession = false
                self.releaseSession()
            }
        }
    }

    private var micMayBeLive: Bool {
        switch phase {
        case .idle, .failed: false
        case .starting, .wake, .listening: true
        }
    }

    static func describe(_ error: Error) -> String {
        switch error as? ListenError {
        case .microphoneDenied: "MICROPHONE DENIED"
        case .speechDenied: "SPEECH RECOGNITION DENIED"
        case .modelUnsupported: "NOT SUPPORTED ON THIS DEVICE"
        case .modelNotInstalled: "MODEL NOT INSTALLED"
        case .sessionNotConfigured: "AUDIO SESSION NOT READY"
        case .noInputDevice: "NO MICROPHONE"
        default: error.localizedDescription.uppercased()
        }
    }
}

/// What `HandsFree` needs of the engine, without its OS 26 availability.
@MainActor
public protocol HandsFreeBackend: AnyObject, Sendable {
    var labels: [String] { get set }
    var phase: HandsFree.Phase { get }
    var modelStatus: SpeechModelStatus { get }
    var speechAuthorized: Bool { get }
    var heard: String { get }
    var level: Float { get }
    var windowDeadline: TimeInterval? { get }
    var isWakeListeningEnabled: Bool { get }
    /// `isEcho`: our own audio is sounding — ignore what is heard.
    func setCallbacks(opened: @escaping () -> Void, result: @escaping (CommandResult) -> Void,
                      isEcho: @escaping () -> Bool)
    /// Permissions (prompting) plus the model install.
    func prepare() async throws
    /// True when mic and speech are already granted; never prompts.
    func adoptGrantedPermissions() -> Bool
    func refreshModelStatus() async
    func setWakeListening(_ on: Bool) async throws
    func toggleCommandWindow() async
    func cancelCommandWindow()
    func stop() async
}

/// A button-press source: `MuteGestureTrigger`, or a fake in tests.
@MainActor
public protocol PressTrigger: AnyObject {
    var isArmed: Bool { get }
    func start(onPress: @escaping () -> Void)
    func stop()
}

@available(iOS 26.0, macOS 26.0, *)
extension HandsFreeEngine: HandsFreeBackend {
    public var phase: HandsFree.Phase {
        switch state {
        case .idle: .idle
        case .starting: .starting
        case .wakeListening: .wake
        case .listening: .listening
        case .failed(let reason): .failed(reason)
        }
    }

    public func setCallbacks(opened: @escaping () -> Void, result: @escaping (CommandResult) -> Void,
                             isEcho: @escaping () -> Bool) {
        onWindowOpened = { _ in opened() }
        onResult = { r, _ in result(r) }
        self.isEcho = isEcho
    }
}
