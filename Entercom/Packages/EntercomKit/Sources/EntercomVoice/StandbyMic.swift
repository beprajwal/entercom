@preconcurrency import AVFoundation
import EntercomCore
import Foundation

/// The mic input `StandbyMic` runs: the real one is `EngineStandbyInput`
/// (an `AVAudioEngine` input tap feeding the ring, nothing else); tests
/// drive the state machine with a fake.
@MainActor
public protocol StandbyInput: AnyObject {
    /// Starts capture into `ring`. `onStopped` is called (main actor) if
    /// the engine stops under us — a route or configuration change.
    func start(feeding ring: InputRing, onStopped: @escaping @MainActor () -> Void) throws
    /// Stops capture. Idempotent.
    func stop()
}

/// How `StandbyMic` takes and gives back audio session holds (the real
/// ones are `AudioSetup`'s; tests count fakes).
public struct StandbyHolds: Sendable {
    public var acquire: @MainActor @Sendable () -> SessionHold
    public var release: @MainActor @Sendable (SessionHold) -> Void
    public var isCurrent: @MainActor @Sendable (SessionHold) -> Bool
    /// Re-activates the session after an interruption (the system leaves it
    /// inactive) while something holds it.
    public var reactivate: @MainActor @Sendable () -> Void

    public init(
        acquire: @escaping @MainActor @Sendable () -> SessionHold,
        release: @escaping @MainActor @Sendable (SessionHold) -> Void,
        isCurrent: @escaping @MainActor @Sendable (SessionHold) -> Bool,
        reactivate: @escaping @MainActor @Sendable () -> Void
    ) {
        self.acquire = acquire
        self.release = release
        self.isCurrent = isCurrent
        self.reactivate = reactivate
    }

    public static let audioSetup = StandbyHolds(
        acquire: { AudioSetup.acquire() }, release: { AudioSetup.release($0) },
        isCurrent: { AudioSetup.isCurrent($0) }, reactivate: { AudioSetup.activate() }
    )
}

/// Standby mic (M4 locked spec §4.2): keeps one silent input engine running
/// while a loop is on air and MIC STANDBY is on, so
///
/// - a TALK tap from the Lock Screen (or the plate) cuts a clip from audio
///   that is already flowing (`beginClip` / `endClip`, via `InputRing`:
///   300 ms pre-roll, 10 s cap) — iOS refuses to *start* a recording from
///   the background, and
/// - the audio I/O keeps the process running while the phone is locked, so
///   presence, relays, ACKs and replays carry on.
///
/// It is never run alongside the wake-word pipeline (that one is the
/// standby mic when WAKE is on) nor during a hands-free command window or
/// a category change: the app `pause(_:)`s it — the engine stops, the
/// session hold stays, so it can start again from the background — and
/// `resume(_:)`s it.
///
/// **Audio rules.** The session category is the app's, set at launch and
/// only re-applied with every engine stopped (standby implies
/// `mixWithOthers`, like WAKE, or the rider's music would stay ducked all
/// ride); this never touches it. Mode stays `.default`. The session is held
/// (`StandbyHolds`, `AudioSetup` epochs) for as long as standby is wanted;
/// a media-services reset voids the hold (`sessionHoldsWereReset`).
/// Pauses are counted by reason, so a command window ending can't restart
/// the engine in the middle of a category change. The tap
/// block is built by a `nonisolated` factory (`EngineStandbyInput`): a
/// closure written in a main-actor method would trap (SIGTRAP) when the
/// engine calls it on its own thread.
@MainActor
public final class StandbyMic {
    public enum State: Equatable, Sendable {
        /// Not wanted (no loop on air, setting off, WAKE on).
        case off
        /// Mic live; clips can be cut.
        case running
        /// Wanted, but stopped for something else that needs the input (a
        /// hands-free window, a session category change). The hold stays.
        case paused
        /// A call or Siri took the session; restarts when it ends. The hold stays.
        case interrupted
        /// The engine wouldn't start; retried on the next `setWanted(true)`,
        /// `resume(_:)` or interruption end.
        case failed(String)
    }

    /// Why the engine is paused (it runs only with none).
    public enum PauseReason: Hashable, Sendable {
        /// The session category is being re-applied (every engine stopped).
        case sessionChange
        /// A hands-free command window has the input.
        case commandWindow
        /// Media services were reset: wait for the app to re-apply the
        /// category (`resume(.mediaReset)`).
        case mediaReset
        /// The plate's recorder has the input (standby wasn't live when PTT
        /// was pressed): no retry may start a second engine under it.
        case ptt
        /// A received clip or preset plays ducked (`DuckCycle`): the
        /// category is `.duckOthers` until the queue goes idle.
        case duck
    }

    public private(set) var state: State = .off
    /// The clip being cut, if any.
    public private(set) var clip: InputRing.Mark?
    public let ring: InputRing
    /// When our own speaker sounded during the clip, on the ring's clock,
    /// cut out of it like a command window's clip (a hazard read out while
    /// the rider talks is not sent back to the loop).
    private var ownAudio = OwnAudioTimeline()
    /// Polled every `ownAudioPoll` while a clip is cut, if set.
    public var isOwnAudioPlaying: (() -> Bool)?
    public var ownAudioPoll: Duration = .milliseconds(50)
    private var ownAudioTask: Task<Void, Never>?

    private let input: any StandbyInput
    private let holds: StandbyHolds
    private var hold: SessionHold?
    private var wanted = false
    private var pauses: Set<PauseReason> = []
    private var paused: Bool { !pauses.isEmpty }
    private var interrupted = false
    /// A restart is in progress: re-activating the session runs
    /// `AudioSetup.onActivated`, which may call `recover()` again — that
    /// nested call is skipped, so one restart starts one engine.
    private var restarting = false

    /// Set once in `init`, read in `deinit`.
    nonisolated(unsafe) private var interruptionObserver: (any NSObjectProtocol)?

    /// - Parameter observesInterruptions: follow `AVAudioSession`
    ///   interruptions itself (iOS; tests drive them by hand).
    public init(
        input: (any StandbyInput)? = nil, ring: InputRing = InputRing(), holds: StandbyHolds = .audioSetup,
        observesInterruptions: Bool = true
    ) {
        self.input = input ?? EngineStandbyInput()
        self.ring = ring
        self.holds = holds
        #if os(iOS)
        if observesInterruptions {
            interruptionObserver = NotificationCenter.default.addObserver(
                forName: AVAudioSession.interruptionNotification, object: nil, queue: .main
            ) { [weak self] note in
                let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
                Task { @MainActor in
                    switch raw.flatMap(AVAudioSession.InterruptionType.init(rawValue:)) {
                    case .began?: self?.interruptionBegan()
                    case .ended?: self?.interruptionEnded()
                    default: break
                    }
                }
            }
        }
        #endif
    }

    deinit {
        if let interruptionObserver { NotificationCenter.default.removeObserver(interruptionObserver) }
    }

    /// The mic is live and a clip can be cut now.
    public var isLive: Bool { state == .running }
    /// Whether this holds an audio session hold.
    public var holdsSession: Bool { hold != nil }

    /// A loop is on air with MIC STANDBY on (and WAKE off): run; otherwise
    /// stop. With `retry` (the app is in the foreground) a standby that is
    /// wanted but stopped — a failed start, or an interruption whose
    /// `.ended` never came (iOS doesn't always send it) — is started again.
    public func setWanted(_ on: Bool, retry: Bool = false) {
        if on, wanted {
            if retry { recover() }
            return
        }
        guard on != wanted else { return }
        wanted = on
        if on {
            EntercomLog.standby.notice("standby wanted")
            startIfAllowed()
        } else {
            EntercomLog.standby.notice("standby off")
            cancelClip()
            interrupted = false
            input.stop()
            releaseHold()
            state = .off
        }
    }

    /// Wanted but stopped (failed, or still marked interrupted): try again
    /// now — the app is in the foreground, or the session was just
    /// re-activated, so any interruption is over. Pauses still hold it.
    public func recover() {
        guard !restarting, wanted, !paused, Self.isFailed(state) || state == .interrupted else { return }
        restarting = true
        defer { restarting = false }
        EntercomLog.standby.notice("standby recovering from \(String(describing: self.state), privacy: .public)")
        if interrupted {
            interrupted = false
            holds.reactivate()
        }
        startIfAllowed()
    }

    /// Stops the engine for something else that needs the input; the hold
    /// stays, so `resume(_:)` can start it again even from the background.
    public func pause(_ reason: PauseReason) {
        let wasPaused = paused
        guard pauses.insert(reason).inserted, !wasPaused else { return }
        guard wanted else { return }
        input.stop()
        if state == .running || Self.isFailed(state) { state = .paused }
        EntercomLog.standby.notice("standby paused (\(String(describing: reason), privacy: .public))")
    }

    /// Lifts one pause; the engine starts again once none is left.
    public func resume(_ reason: PauseReason) {
        guard pauses.remove(reason) != nil, !paused, wanted else { return }
        EntercomLog.standby.notice("standby resumed")
        startIfAllowed()
    }

    public func isPaused(_ reason: PauseReason) -> Bool { pauses.contains(reason) }

    /// A call or Siri began: the system stopped the engine and deactivated
    /// the session. A clip being cut keeps what the ring got so far.
    public func interruptionBegan() {
        // Latched only while wanted: a stale latch would keep a later
        // standby from ever starting.
        guard wanted, !interrupted else { return }
        interrupted = true
        input.stop()
        state = .interrupted
        EntercomLog.standby.notice("standby interrupted")
    }

    public func interruptionEnded() {
        guard interrupted else { return }
        interrupted = false
        guard wanted, !paused, !restarting else { return }
        restarting = true
        defer { restarting = false }
        holds.reactivate()
        EntercomLog.standby.notice("standby interruption ended")
        startIfAllowed()
    }

    /// Media services were reset: our hold is void. A new one is taken, and
    /// the engine restarted, once the app has re-applied the category and
    /// calls `resume(.mediaReset)`.
    public func sessionHoldsWereReset() {
        hold = nil
        input.stop()
        pauses.insert(.mediaReset)
        if wanted { state = .paused }
    }

    /// TALK tapped: marks the clip's start (minus the pre-roll). False when
    /// the mic isn't live (the caller shows UNLOCK TO TALK / MIC ERROR).
    @discardableResult
    public func beginClip() -> Bool {
        guard state == .running else { return false }
        clip = ring.mark()
        ownAudio.reset()
        if let isOwnAudioPlaying {
            noteOwnAudio(playing: isOwnAudioPlaying())
            let poll = ownAudioPoll
            ownAudioTask?.cancel()
            ownAudioTask = Task { [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(for: poll)
                    guard let self, self.clip != nil, let check = self.isOwnAudioPlaying else { return }
                    self.noteOwnAudio(playing: check())
                }
            }
        }
        EntercomLog.standby.notice("standby clip begin at \(self.clip?.tappedAt ?? 0)")
        return true
    }

    /// Our own audio started or stopped now (on the ring's audio clock).
    public func noteOwnAudio(playing: Bool) {
        guard clip != nil else { return }
        ownAudio.mark(playing: playing, at: ring.audioNow)
    }

    /// TALK tapped again (or the 10 s cap): the clip so far, or nil if none
    /// was begun. `skipAfterTap` frames after the tap are left out (the
    /// listen-open beep). The caller drops one shorter than 0.3 s.
    public func endClip(skipAfterTap: Int = 0) -> [Float]? {
        guard let mark = clip else { return nil }
        clip = nil
        ownAudioTask?.cancel()
        ownAudioTask = nil
        let samples = ring.cutPieces(mark, skipAfterTap: skipAfterTap).flatMap { piece in
            ownAudio.removingOwnAudio(from: piece.samples, startingAt: Double(piece.start) / InputRing.sampleRate,
                                      sampleRate: InputRing.sampleRate)
        }
        ownAudio.reset()
        EntercomLog.standby.notice("standby clip end: \(samples.count) frames")
        return samples
    }

    public func cancelClip() {
        clip = nil
        ownAudioTask?.cancel()
        ownAudioTask = nil
    }

    // MARK: -

    private static func isFailed(_ state: State) -> Bool {
        if case .failed = state { return true }
        return false
    }

    private func startIfAllowed() {
        guard wanted else { return }
        if paused { state = .paused; return }
        if interrupted { state = .interrupted; return }
        if let current = hold, !holds.isCurrent(current) { hold = nil }
        if hold == nil { hold = holds.acquire() }
        input.stop()
        ring.noteRunStart()
        do {
            try input.start(feeding: ring) { [weak self] in self?.engineStopped() }
            state = .running
            EntercomLog.standby.notice("standby running")
        } catch {
            input.stop()
            releaseHold()
            state = .failed(String(describing: error))
            EntercomLog.standby.error("standby failed to start: \(String(describing: error), privacy: .public)")
        }
    }

    /// The engine stopped under us (route / configuration change): start
    /// it again in place — the session is still active, which is what lets
    /// this work from the background.
    private func engineStopped() {
        guard wanted, state == .running else { return }
        EntercomLog.standby.notice("standby engine stopped; restarting")
        startIfAllowed()
    }

    private func releaseHold() {
        guard let current = hold else { return }
        hold = nil
        holds.release(current)
    }
}

/// `StandbyInput` on an `AVAudioEngine`: input tap → `InputRing`, no
/// output, no analyzer.
@MainActor
public final class EngineStandbyInput: StandbyInput {
    private var engine: AVAudioEngine?
    private var observer: (any NSObjectProtocol)?

    public init() {}

    public func start(feeding ring: InputRing, onStopped: @escaping @MainActor () -> Void) throws {
        stop()
        // A fresh engine per start: the input format may have changed with
        // the route.
        let engine = AVAudioEngine()
        let input = engine.inputNode
        let format = input.outputFormat(forBus: 0)
        guard format.sampleRate > 0, format.channelCount > 0 else { throw StandbyError.noInputDevice }
        input.installTap(onBus: 0, bufferSize: 2_048, format: format, block: Self.makeTap(InputRingFeeder(ring: ring)))
        engine.prepare()
        do {
            try engine.start()
        } catch {
            input.removeTap(onBus: 0)
            throw error
        }
        self.engine = engine
        observer = NotificationCenter.default.addObserver(
            forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main
        ) { [weak engine] _ in
            let running = engine?.isRunning ?? true
            Task { @MainActor in if !running { onStopped() } }
        }
    }

    public func stop() {
        if let observer { NotificationCenter.default.removeObserver(observer) }
        observer = nil
        guard let engine else { return }
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        self.engine = nil
    }

    /// Built outside main-actor isolation: AVAudioEngine calls taps on its
    /// own thread, and a closure inheriting `@MainActor` would trap there.
    private nonisolated static func makeTap(_ feeder: InputRingFeeder) -> AVAudioNodeTapBlock {
        { buffer, _ in feeder.process(buffer) }
    }
}

public enum StandbyError: Error, Equatable {
    case noInputDevice
}
