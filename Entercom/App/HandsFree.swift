import EntercomListen
import EntercomVoice
import Foundation
import Observation

/// Hands-free input (spec §4 tiers 2 and 3) for the loop on air: one
/// `HandsFreeEngine` per active loop, its labels the loop's six keys, armed
/// by the Settings toggles — the earbud button (`EarbudTrigger` →
/// `toggleCommandWindow()`) and the "Entercom" wake word (beta).
///
/// `HandsFreeEngine` needs iOS / macOS 26 (SpeechAnalyzer); the app still
/// runs on 17 / 14, so the engine sits behind `HandsFreeBackend` and
/// everything here degrades to "unsupported" (Settings hides the rows).
///
/// Audio: the engine knows nothing of EntercomVoice's session holds, so this
/// takes one (`AudioSetup.acquire`) while the engine's mic may be live, and
/// gives it back shortly after it goes idle — playback or an earcon going
/// idle never deactivates the session under the listening mic.
@MainActor
@Observable
final class HandsFree {
    enum Phase: Equatable {
        case idle
        case starting
        /// Listening for "entercom".
        case wake
        /// A command window is open (R2).
        case listening
        case failed(String)
    }

    /// The OS has SpeechAnalyzer at all.
    static var isAvailable: Bool {
        if #available(iOS 26.0, macOS 26.0, *) { return true }
        return false
    }

    /// A command window opened: play listen-open.
    @ObservationIgnored var onWindowOpened: (() -> Void)?
    /// A command window closed.
    @ObservationIgnored var onResult: ((CommandResult) -> Void)?
    /// An earbud press is about to open a window; false refuses it (no riders).
    @ObservationIgnored var shouldOpenWindow: (() -> Bool)?

    private var backend: (any HandsFreeBackend)?
    /// A model download (or permission prompt) is running.
    private(set) var preparing = false
    private(set) var prepareError: String?

    @ObservationIgnored private let trigger = EarbudTrigger()
    /// Inputs from the app: a loop is on air, and the two toggles.
    @ObservationIgnored private var active = false
    @ObservationIgnored private var earbudOn = false
    @ObservationIgnored private var wakeOn = false
    @ObservationIgnored private var pausedForPTT = false
    /// `prepare()` ran on the current backend (permissions asked).
    @ObservationIgnored private var prepared = false
    /// Serialises start / stop work on the engine.
    @ObservationIgnored private var chain: Task<Void, Never>?
    @ObservationIgnored private var holdingSession = false
    @ObservationIgnored private var holdRelease: Task<Void, Never>?

    // MARK: State for the UI

    var phase: Phase { backend?.phase ?? .idle }
    var modelStatus: SpeechModelStatus { backend?.modelStatus ?? (Self.isAvailable ? .unknown : .unsupported) }
    /// Hands-free can run here (OS, and a model for this device / locale).
    var isSupported: Bool { Self.isAvailable && modelStatus != .unsupported }
    var speechDenied: Bool { prepared && !(backend?.speechAuthorized ?? true) }
    var isListening: Bool { phase == .listening }
    /// Live transcript of the open window.
    var heard: String { backend?.heard ?? "" }
    /// Mic level 0…1 (poll: not observable).
    var level: Float { backend?.level ?? 0 }
    /// Seconds until the open window closes by itself (poll: not observable).
    var windowRemaining: TimeInterval? {
        backend?.windowDeadline.map { max(0, $0 - ProcessInfo.processInfo.systemUptime) }
    }

    // MARK: Wiring

    /// A new engine for a new loop on air (or none: an inactive engine that
    /// Settings uses for the model status and download).
    func rebuild(labels: [String]) {
        let old = backend
        prepared = false
        let new = Self.makeBackend(labels: labels)
        new?.setCallbacks(
            opened: { [weak self] in self?.onWindowOpened?() },
            result: { [weak self] in self?.onResult?($0) }
        )
        backend = new
        if let new { watchPhase(new) }
        enqueue {
            await old?.stop()
            await new?.refreshModelStatus()
        }
    }

    /// Live key edits: the matcher and recognizer bias follow at once.
    func setLabels(_ labels: [String]) {
        guard let backend, backend.labels != labels else { return }
        backend.labels = labels
    }

    /// Applies the app's state; starts or stops wake listening and the
    /// earbud trigger to match.
    func configure(active: Bool, earbud: Bool, wake: Bool) {
        self.active = active
        earbudOn = earbud
        wakeOn = wake
        enqueue { [weak self] in await self?.reconcile() }
    }

    /// DOWNLOAD VOICE MODEL: permissions plus the one-time model install.
    func download() {
        guard !preparing else { return }
        preparing = true
        prepareError = nil
        enqueue { [weak self] in
            guard let self, let backend = self.backend else { return }
            do {
                try await backend.prepare()
                self.prepared = true
            } catch {
                self.prepareError = Self.describe(error)
            }
            self.preparing = false
            await self.reconcile()
        }
    }

    /// On-screen PTT is about to use the mic: stop the engine's (two engines
    /// on one mic fight over the input). Cancels an open window.
    /// Not queued behind `chain`: a model download there must not hold up PTT.
    func pauseForPTT() async {
        pausedForPTT = true
        trigger.stop()
        guard let backend, phase != .idle || backend.isWakeListeningEnabled else { return }
        await backend.stop()
    }

    func resumeAfterPTT() {
        guard pausedForPTT else { return }
        pausedForPTT = false
        enqueue { [weak self] in await self?.reconcile() }
    }

    /// Stops all listening (before the session category changes); the next
    /// `configure` restarts it.
    func stopAll() async {
        trigger.stop()
        await backend?.stop()
    }

    /// Closes the open window with `.cancelled` (PTT plate tapped).
    func cancelWindow() {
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

    private func reconcile() async {
        guard let backend else { return trigger.stop() }
        let wanted = active && (earbudOn || wakeOn)
        if wanted, !prepared, backend.modelStatus == .installed {
            // Model already on the device: just the permission prompts (once).
            do {
                try await backend.prepare()
                prepared = true
            } catch {
                prepareError = Self.describe(error)
            }
        }
        let ready = prepared && backend.modelStatus == .installed
        if active, earbudOn, ready, !pausedForPTT {
            if !trigger.isArmed { trigger.start { [weak self] in self?.earbudPressed() } }
        } else if trigger.isArmed {
            trigger.stop()
        }
        let wantWake = active && wakeOn && ready && !pausedForPTT
        if !active {
            if phase != .idle || backend.isWakeListeningEnabled { await backend.stop() }
        } else if wantWake != backend.isWakeListeningEnabled {
            do {
                try await backend.setWakeListening(wantWake)
            } catch {
                prepareError = Self.describe(error)
            }
        }
    }

    /// Earbud semantics: press opens a window, press while listening cancels.
    private func earbudPressed() {
        guard let backend, active else { return }
        if isListening { return backend.cancelCommandWindow() }
        guard shouldOpenWindow?() ?? true else { return }
        Task { await backend.toggleCommandWindow() }
    }

    private func watchPhase(_ b: any HandsFreeBackend) {
        withObservationTracking {
            _ = b.phase
        } onChange: { [weak self] in
            Task { @MainActor in
                guard let self, self.backend === b else { return }
                self.phaseChanged()
                self.watchPhase(b)
            }
        }
        phaseChanged()
    }

    /// Holds the session while the engine's mic may be live; releases a
    /// moment after it goes idle (the engine stops its mic asynchronously).
    private func phaseChanged() {
        if micMayBeLive {
            holdRelease?.cancel()
            holdRelease = nil
            if !holdingSession {
                holdingSession = true
                AudioSetup.acquire()
            }
        } else if holdingSession, holdRelease == nil {
            holdRelease = Task { [weak self] in
                try? await Task.sleep(for: .milliseconds(300))
                guard !Task.isCancelled, let self else { return }
                self.holdRelease = nil
                guard self.holdingSession, !self.micMayBeLive else { return }
                self.holdingSession = false
                AudioSetup.release()
            }
        }
    }

    private var micMayBeLive: Bool {
        switch phase {
        case .idle, .failed: false
        case .starting, .wake, .listening: true
        }
    }

    private static func describe(_ error: Error) -> String {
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

    private static func makeBackend(labels: [String]) -> (any HandsFreeBackend)? {
        if #available(iOS 26.0, macOS 26.0, *) { return LiveHandsFree(labels: labels) }
        return nil
    }
}

/// What `HandsFree` needs of the engine, without its OS 26 availability.
@MainActor
protocol HandsFreeBackend: AnyObject, Sendable {
    var labels: [String] { get set }
    var phase: HandsFree.Phase { get }
    var modelStatus: SpeechModelStatus { get }
    var speechAuthorized: Bool { get }
    var heard: String { get }
    var level: Float { get }
    var windowDeadline: TimeInterval? { get }
    var isWakeListeningEnabled: Bool { get }
    func setCallbacks(opened: @escaping () -> Void, result: @escaping (CommandResult) -> Void)
    func prepare() async throws
    func refreshModelStatus() async
    func setWakeListening(_ on: Bool) async throws
    func toggleCommandWindow() async
    func cancelCommandWindow()
    func stop() async
}

@available(iOS 26.0, macOS 26.0, *)
@MainActor
final class LiveHandsFree: HandsFreeBackend {
    private let engine: HandsFreeEngine

    init(labels: [String]) {
        engine = HandsFreeEngine(labels: labels)
    }

    var labels: [String] {
        get { engine.labels }
        set { engine.labels = newValue }
    }

    var phase: HandsFree.Phase {
        switch engine.state {
        case .idle: .idle
        case .starting: .starting
        case .wakeListening: .wake
        case .listening: .listening
        case .failed(let reason): .failed(reason)
        }
    }

    var modelStatus: SpeechModelStatus { engine.modelStatus }
    var speechAuthorized: Bool { engine.speechAuthorized }
    var heard: String { engine.heard }
    var level: Float { engine.level }
    var windowDeadline: TimeInterval? { engine.windowDeadline }
    var isWakeListeningEnabled: Bool { engine.isWakeListeningEnabled }

    func setCallbacks(opened: @escaping () -> Void, result: @escaping (CommandResult) -> Void) {
        engine.onWindowOpened = { _ in opened() }
        engine.onResult = { r, _ in result(r) }
    }

    func prepare() async throws { try await engine.prepare() }
    func refreshModelStatus() async { await engine.refreshModelStatus() }
    func setWakeListening(_ on: Bool) async throws { try await engine.setWakeListening(on) }
    func toggleCommandWindow() async { await engine.toggleCommandWindow() }
    func cancelCommandWindow() { engine.cancelCommandWindow() }
    func stop() async { await engine.stop() }
}
