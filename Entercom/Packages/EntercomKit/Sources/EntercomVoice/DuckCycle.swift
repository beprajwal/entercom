@preconcurrency import AVFoundation
import EntercomCore
import Foundation

/// Runs async work one piece at a time, in the order it was queued: the
/// app's session chain. Every change of the session category (a settings
/// re-apply, a media-services reset, a duck cycle's switch and restore)
/// goes through one chain, so two of them can never interleave.
@MainActor
public final class SerialChain {
    private var tail: Task<Void, Never>?

    public init() {}

    /// Queues `work` after everything queued before it.
    @discardableResult
    public func enqueue(_ work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        let previous = tail
        let task = Task { @MainActor in
            await previous?.value
            await work()
        }
        tail = task
        return task
    }
}

/// The audio session as the duck cycle drives it (the real one is
/// `SystemDuckSession`; tests record calls on a fake).
@MainActor
public protocol DuckSession: AnyObject {
    /// Sets the category options: `.duckOthers` when on, `.mixWithOthers`
    /// when off. Only ever called with every engine stopped.
    func setDucking(_ on: Bool) throws
    func activate() throws
    func deactivate(notifyOthers: Bool) throws
    /// An `AudioSetup` hold, kept for the whole cycle.
    func acquireHold() -> SessionHold
    func releaseHold(_ hold: SessionHold)
}

/// The rest of the app's audio, as the duck cycle sees it.
@MainActor
public protocol DuckEngines: AnyObject {
    /// A cycle may start now: the app is in front and unlocked. In the
    /// background, runs play unducked (see `DuckCycle` on the background).
    var mayDuck: Bool { get }
    /// A PTT recording, or a command window open or opening (any mic start
    /// in flight) owns the mic: it is never interrupted, so the clip plays
    /// unducked.
    var micBusy: Bool { get }
    /// Some other output (an earcon) is sounding: a category change now
    /// would cut it, so the cycle waits for it (briefly).
    var otherOutputBusy: Bool { get }
    /// Stops the mic engines (wake / hands-free and standby) and returns
    /// once they are stopped. They stay stopped until `resumeMics()`.
    func pauseMics() async
    func resumeMics()
    /// Stops another output (an earcon) that outlasted the wait.
    func stopOtherOutput()
    /// A cycle began (`ducking`): keep the process running (a background
    /// task) until `cycleEnded()`, so locking mid-cycle can't suspend it
    /// with the mics paused.
    func cycleStarted()
    /// The cycle is over (restored, fell back to unducked, or abandoned).
    func cycleEnded()
    /// Restoring `.mixWithOthers` threw: the category may still duck. The
    /// app re-applies the session (on the chain) to get it back.
    func restoreFailed()
}

/// Ducks the rider's music under received clips and presets in mix mode
/// (WAKE or MIC STANDBY on).
///
/// In mix mode the category is `.mixWithOthers`, so the mic can run all
/// ride without dipping the music all ride. A clip played over full-volume
/// music is hard to hear, though. The category may change only with every
/// engine stopped (a change posts AVAudioEngineConfigurationChange, which
/// stops engines and cuts clips), so around each run of the queue:
///
/// 1. `ducking`: the mic engines pause (`DuckEngines.pauseMics`); with
///    every engine stopped the options become `.duckOthers` and the session
///    is re-activated (ducking comes from activation). Then the item plays.
/// 2. `ducked`: the queue plays on; back-to-back items stay ducked (one
///    cycle per run of the queue, not per clip).
/// 3. `tail`: the queue went idle (the playback engine is stopped). After
///    `tail` with nothing new, `restoring`.
/// 4. `restoring`: options back to `.mixWithOthers`, deactivate with
///    `.notifyOthersOnDeactivation` (the music comes back up), re-activate,
///    then the mics resume.
///
/// A PTT recording or an open command window is never interrupted: if one
/// is live (or opening) when a run starts, the run plays unducked
/// (`bypass`), as before, and a restore waits until it is over.
///
/// **Background.** Cycles start only with the app in front
/// (`DuckEngines.mayDuck`); in the background or locked, runs play
/// unducked as before. Restarting a mic in the background relies on the
/// session staying active, and a restore deactivates it for a moment.
/// Background ducking stays off until a device test shows a background
/// standby / wake restart survives deactivate + activate 10 times in a
/// row. A cycle under way when the phone locks finishes under a
/// background task (`cycleStarted` / `cycleEnded`). A category change that throws
/// (background, interruption) falls back to unducked playback and is
/// logged. `yieldMic()` ends a ducked run early for a PTT press that needs
/// the standby mic: the item in progress pauses, the session is restored,
/// and the item resumes unducked where it stopped.
///
/// Every switch and restore runs on the app's session chain (`SerialChain`),
/// so neither can overlap a settings re-apply or another cycle. This is the
/// `AudioOutput` the queue talks to; it forwards to the real output.
@MainActor
public final class DuckCycle: AudioOutput {
    public enum Phase: Equatable, Sendable {
        /// No cycle. Items are forwarded as they come (a new run may start one).
        case idle
        /// This run plays unducked (the mic was busy, or ducking failed).
        case bypass
        /// Mics pausing and the category switching; the item waits.
        case ducking
        /// Ducked and playing.
        case ducked
        /// The queue went idle; restoring after `tail` unless more comes.
        case tail
        /// A restore is queued on the chain.
        case restoring
        /// `yieldMic()`: restoring early; the paused item waits.
        case yielding
    }

    private enum Item {
        case clip([Float], from: Int, finish: @MainActor () -> Void)
        case speech(String, finish: @MainActor () -> Void)
    }

    public private(set) var phase: Phase = .idle {
        didSet {
            guard phase != oldValue else { return }
            EntercomLog.audio.notice("duck: \(String(describing: oldValue), privacy: .public) → \(String(describing: self.phase), privacy: .public)")
            let was = Self.isCycle(oldValue)
            if !was, isActive { engines?.cycleStarted() }
            if was, !isActive { engines?.cycleEnded() }
        }
    }

    /// Whether a cycle is under way (the category may be `.duckOthers`, the
    /// mics paused).
    public var isActive: Bool { Self.isCycle(phase) }

    private static func isCycle(_ phase: Phase) -> Bool {
        switch phase {
        case .idle, .bypass: false
        case .ducking, .ducked, .tail, .restoring, .yielding: true
        }
    }

    /// Mix mode, on a platform with a session: cycles only then. Read when
    /// a run starts.
    public var isEnabled: () -> Bool = { false }
    /// The app's engines; none means no cycle.
    public weak var engines: (any DuckEngines)?
    /// How long the queue must stay idle before the restore.
    public var tail: Duration = .milliseconds(300)
    /// The longest wait for another output (an earcon) to finish before a
    /// category change.
    public var quietWait: Duration = .seconds(1)
    public var quietPoll: Duration = .milliseconds(20)

    private let inner: any AudioOutput
    private let session: any DuckSession
    private let chain: SerialChain
    /// The item waiting for `ducking` / `yielding` to finish.
    private var pending: Item?
    /// The item forwarded to `inner` and not yet finished.
    private var current: Item?
    /// Bumped per forward: a finish from an older one is ignored.
    private var generation = 0
    /// Bumped to void a queued restore.
    private var restoreTicket = 0
    private var tailTask: Task<Void, Never>?
    private var hold: SessionHold?

    public init(inner: any AudioOutput, session: any DuckSession, chain: SerialChain) {
        self.inner = inner
        self.session = session
        self.chain = chain
    }

    // MARK: AudioOutput

    public func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void) {
        start(.clip(samples, from: frame, finish: onFinish))
    }

    public func speak(_ text: String, onFinish: @escaping @MainActor () -> Void) {
        start(.speech(text, finish: onFinish))
    }

    public func pauseClip() -> Int {
        if case .clip(_, let from, _)? = pending {
            pending = nil
            return from
        }
        generation += 1
        current = nil
        return inner.pauseClip()
    }

    public func stopSpeaking() {
        if case .speech? = pending {
            pending = nil
            return
        }
        generation += 1
        current = nil
        inner.stopSpeaking()
    }

    public func playbackDidBecomeIdle() {
        current = nil
        inner.playbackDidBecomeIdle() // stops the playback engine
        switch phase {
        case .ducked:
            phase = .tail
            armTail()
        case .bypass:
            phase = .idle
        case .ducking, .yielding:
            pending = nil // the cycle's task finds nothing to play
        case .idle, .tail, .restoring:
            break
        }
    }

    // MARK: App

    /// A PTT press needs the standby mic now: a ducked run ends early. The
    /// item in progress pauses, the session is restored (the mics resume),
    /// and the item resumes unducked where it stopped. Returns once the
    /// mics are back (at once if no cycle is under way).
    public func yieldMic() async {
        guard isActive else { return }
        await chain.enqueue { [weak self] in await self?.yieldNow() }.value
    }

    /// The app is leaving the front (scene `.inactive`, before
    /// `.background`): end a cycle now rather than after the tail, so the
    /// mics restart while the app is still in the foreground (a background
    /// restart after deactivate / activate is the risky path). Same steps
    /// as `yieldMic()`, no PTT: an item in progress pauses, the session is
    /// restored, and the item resumes unducked. Returns once done (at once
    /// if no cycle is under way).
    public func finishNow() async {
        guard isActive else { return }
        EntercomLog.audio.notice("duck: finishing now (leaving the foreground)")
        await chain.enqueue { [weak self] in await self?.yieldNow() }.value
    }

    /// A PTT press: `yieldMic()`, then `begin` only if the press is still
    /// held (`stillHeld`). Released meanwhile, nothing starts (nothing is
    /// recorded or sent) and the clip plays on unducked. Returns whether
    /// `begin` ran.
    @discardableResult
    public func yieldMic(stillHeld: () -> Bool, begin: () -> Void) async -> Bool {
        await yieldMic()
        guard stillHeld() else {
            EntercomLog.audio.notice("duck: PTT released during the yield; nothing starts")
            return false
        }
        begin()
        return true
    }

    /// A session re-apply (on the chain, every engine stopped) takes over:
    /// it sets the category and resumes the mics itself, so the cycle only
    /// forgets its state and gives its hold back. A `ducking` still queued
    /// behind the re-apply is left to run.
    public func abandon() {
        switch phase {
        case .ducked, .tail, .restoring, .yielding:
            EntercomLog.audio.notice("duck: abandoned to a session re-apply")
            tailTask?.cancel()
            tailTask = nil
            restoreTicket += 1
            releaseHold()
            if case .yielding = phase, let item = pending {
                pending = nil
                phase = .bypass
                forward(item)
            } else {
                phase = current == nil ? .idle : .bypass
            }
        case .idle, .bypass, .ducking:
            break
        }
    }

    // MARK: Cycle

    private func start(_ item: Item) {
        switch phase {
        case .bypass, .ducked:
            forward(item)
        case .tail, .restoring:
            // More arrived before the restore: still ducked, mics still paused.
            tailTask?.cancel()
            tailTask = nil
            restoreTicket += 1
            phase = .ducked
            forward(item)
        case .ducking, .yielding:
            pending = item
        case .idle:
            guard isEnabled(), let engines else { return forward(item) }
            if !engines.mayDuck {
                EntercomLog.audio.notice("duck: app not in front: playing unducked")
                phase = .bypass
                return forward(item)
            }
            if engines.micBusy {
                EntercomLog.audio.notice("duck: mic busy (PTT or command window): playing unducked")
                phase = .bypass
                return forward(item)
            }
            pending = item
            phase = .ducking
            chain.enqueue { [weak self] in await self?.duck() }
        }
    }

    private func duck() async {
        guard phase == .ducking, let engines else { return }
        if engines.micBusy || !engines.mayDuck {
            // A command window began opening (or the app left the front)
            // while this waited on the chain: leave the mics alone.
            EntercomLog.audio.notice("duck: mic busy or app not in front before pausing: playing unducked")
            guard let item = pending else { phase = .idle; return }
            pending = nil
            return bypass(item, micsPaused: false)
        }
        EntercomLog.audio.notice("duck: pausing mics")
        await engines.pauseMics()
        await waitForQuiet()
        guard phase == .ducking else { return }
        guard let item = pending else {
            EntercomLog.audio.notice("duck: nothing left to play; mics resume")
            engines.resumeMics()
            phase = .idle
            return
        }
        pending = nil
        if engines.micBusy || engines.otherOutputBusy || !engines.mayDuck {
            // A press, a window or an earcon began, or the app left the
            // front, while the mics paused.
            EntercomLog.audio.notice("duck: mic or output busy, or app not in front, after pausing: playing unducked")
            return bypass(item)
        }
        hold = session.acquireHold()
        do {
            try session.setDucking(true)
        } catch {
            EntercomLog.audio.error("duck: setting .duckOthers failed: \(String(describing: error), privacy: .public); playing unducked")
            return bypass(item)
        }
        // Ducking comes from activation: deactivate (no I/O runs) and
        // activate again under the new options.
        do {
            try session.deactivate(notifyOthers: false)
        } catch {
            EntercomLog.audio.error("duck: deactivation failed: \(String(describing: error), privacy: .public)")
        }
        do {
            try session.activate()
        } catch {
            EntercomLog.audio.error("duck: activation failed: \(String(describing: error), privacy: .public); playing unducked")
            do {
                try session.setDucking(false)
            } catch {
                EntercomLog.audio.error("duck: reverting to .mixWithOthers failed: \(String(describing: error), privacy: .public)")
                engines.restoreFailed()
            }
            do {
                try session.activate()
            } catch {
                EntercomLog.audio.error("duck: re-activation after the revert failed: \(String(describing: error), privacy: .public)")
            }
            return bypass(item)
        }
        phase = .ducked
        forward(item)
    }

    /// Ducking didn't happen: mics back, the run plays unducked.
    private func bypass(_ item: Item, micsPaused: Bool = true) {
        releaseHold()
        if micsPaused { engines?.resumeMics() }
        phase = .bypass
        forward(item)
    }

    private func armTail() {
        tailTask?.cancel()
        let delay = tail
        tailTask = Task { [weak self] in
            try? await Task.sleep(for: delay)
            guard !Task.isCancelled, let self, self.phase == .tail else { return }
            self.tailTask = nil
            self.phase = .restoring
            self.restoreTicket += 1
            let ticket = self.restoreTicket
            self.chain.enqueue { [weak self] in self?.restore(ticket) }
        }
    }

    private func restore(_ ticket: Int) {
        guard phase == .restoring, ticket == restoreTicket else { return }
        if let engines, engines.micBusy || engines.otherOutputBusy {
            // A PTT recording (or an earcon) is live: no category change
            // under it. Still ducked; try again after another tail.
            EntercomLog.audio.notice("duck: restore waits for the mic / output")
            phase = .tail
            return armTail()
        }
        restoreSession()
        phase = .idle
    }

    /// Every engine is stopped: options back to mixing, the music back up,
    /// the session active again, then the mics.
    private func restoreSession() {
        var categoryFailed = false
        do {
            try session.setDucking(false)
        } catch {
            EntercomLog.audio.error("duck: restoring .mixWithOthers failed: \(String(describing: error), privacy: .public); re-applying the session")
            categoryFailed = true
        }
        do {
            try session.deactivate(notifyOthers: true)
        } catch {
            EntercomLog.audio.error("duck: deactivation failed: \(String(describing: error), privacy: .public)")
        }
        do {
            try session.activate()
        } catch {
            EntercomLog.audio.error("duck: re-activation failed: \(String(describing: error), privacy: .public)")
        }
        engines?.resumeMics()
        releaseHold()
        EntercomLog.audio.notice("duck: restored; mics resumed")
        if categoryFailed { engines?.restoreFailed() }
    }

    private func yieldNow() async {
        switch phase {
        case .ducked, .tail, .restoring:
            break
        case .idle, .bypass, .ducking, .yielding:
            return
        }
        tailTask?.cancel()
        tailTask = nil
        restoreTicket += 1
        pending = suspendCurrent()
        phase = .yielding
        inner.playbackDidBecomeIdle() // stops the playback engine
        await waitForQuiet()
        guard phase == .yielding else { return } // abandoned meanwhile
        if engines?.otherOutputBusy == true {
            // The press (or the move to the background) can't wait
            // longer: stop the earcon rather than change the category
            // under its engine.
            EntercomLog.audio.notice("duck: earcon outlasted the wait; stopping it for the yield")
            engines?.stopOtherOutput()
        }
        restoreSession()
        if let item = pending {
            pending = nil
            phase = .bypass
            forward(item)
        } else {
            phase = .idle
        }
    }

    /// Stops the item in progress and returns it, positioned to resume.
    private func suspendCurrent() -> Item? {
        guard let item = current else { return nil }
        generation += 1
        current = nil
        switch item {
        case .clip(let samples, _, let finish):
            let reached = inner.pauseClip()
            return .clip(samples, from: reached, finish: finish)
        case .speech(let text, let finish):
            inner.stopSpeaking()
            return .speech(text, finish: finish)
        }
    }

    private func forward(_ item: Item) {
        generation += 1
        let token = generation
        current = item
        switch item {
        case .clip(let samples, let from, let finish):
            inner.playClip(samples, from: from) { [weak self] in
                guard let self, self.generation == token else { return }
                self.current = nil
                finish()
            }
        case .speech(let text, let finish):
            inner.speak(text) { [weak self] in
                guard let self, self.generation == token else { return }
                self.current = nil
                finish()
            }
        }
    }

    private func waitForQuiet() async {
        let clock = ContinuousClock()
        let deadline = clock.now + quietWait
        while engines?.otherOutputBusy == true, clock.now < deadline {
            try? await Task.sleep(for: quietPoll)
        }
    }

    private func releaseHold() {
        guard let hold else { return }
        self.hold = nil
        session.releaseHold(hold)
    }
}

/// `DuckSession` on `AVAudioSession` and `AudioSetup`'s holds. macOS has no
/// session: everything but the holds is a no-op there.
@MainActor
public final class SystemDuckSession: DuckSession {
    public init() {}

    public func setDucking(_ on: Bool) throws {
        try AudioSetup.configureSession(mixWithOthers: !on)
    }

    public func activate() throws {
        #if os(iOS)
        try AVAudioSession.sharedInstance().setActive(true)
        #endif
    }

    public func deactivate(notifyOthers: Bool) throws {
        #if os(iOS)
        try AVAudioSession.sharedInstance().setActive(false, options: notifyOthers ? .notifyOthersOnDeactivation : [])
        #endif
    }

    public func acquireHold() -> SessionHold { AudioSetup.acquire() }

    public func releaseHold(_ hold: SessionHold) { AudioSetup.release(hold) }
}
