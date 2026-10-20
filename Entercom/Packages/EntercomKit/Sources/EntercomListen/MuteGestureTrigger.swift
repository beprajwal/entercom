@preconcurrency import AVFAudio
import Foundation
import os

/// AirPods stem press → "open a command window" (spec §4 input tier 2),
/// through the iOS 17 / macOS 14 **press to mute** gesture.
///
/// While an app records from the AirPods' own mic (the hands-free profile),
/// a stem press is no longer play / pause: the system turns it into an
/// input-mute toggle for the app doing the recording (`AVAudioApplication`).
/// Each toggle is one press here: the app maps it to
/// `HandsFreeEngine.toggleCommandWindow()` (open, or cancel while
/// listening), and the mute is put straight back to *unmuted*, so our mic
/// never actually stays muted. Our own reset comes back as one more state
/// change (the echo): the first unmute after a reset is dropped, however
/// late it comes; the next mute clears that expectation.
///
/// **Where it works.** macOS 14+: the Mac records from the AirPods mic when
/// they are the input device, and an app with no handler registered gets
/// the system's "cannot control the microphone" banner instead — the
/// handler is what claims the press. **Not on iOS with our session**: it
/// allows Bluetooth A2DP only (`.allowBluetoothA2DP`, no `.allowBluetooth`),
/// so the AirPods stay a stereo *output* and the phone records from its own
/// mic; the press then stays play / pause and goes to the Now Playing app,
/// which a mixable session never is. Hence `isSupported` is false there.
/// The iOS source below is kept for the day the session allows HFP input.
///
/// Arm it only while our mic is live (WAKE, MIC STANDBY, or a window open):
/// with no mic running the press is an ordinary media key and goes to the
/// Now Playing app.
@MainActor
public final class MuteGestureTrigger: PressTrigger {
    /// The press can reach us with this app's audio setup (see the type's doc).
    /// **Shelved (2026-10-20):** false everywhere. On a Mac recording from the
    /// AirPods mic, audioaccessoryd's `toggleInputMute` for our app fails with
    /// `'what'` (2003329396) and plays the reject chime with the "cannot
    /// control the microphone" banner — with the handler registered, and with
    /// voice processing on. The handler never sees a press. See issue #66.
    public static var isSupported: Bool { false }

    /// Accessories may report one click twice; closer presses count once.
    public static let debounce: TimeInterval = 0.35
    /// How long after a reset the mute state is logged again (device test:
    /// does the system commit the mute after our reset?).
    static let resetCheckDelay: Duration = .milliseconds(250)

    private let source: any InputMuteSource
    private let now: () -> TimeInterval
    private var onPress: (() -> Void)?
    private var gate = PressGate(debounce: MuteGestureTrigger.debounce)
    /// A reset succeeded and its echo (an unmute) hasn't come back yet.
    private var resetPending = false
    /// Bumped by every `start()`: events from an earlier one are dropped.
    private var generation = 0

    public init(source: (any InputMuteSource)? = nil,
                now: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }) {
        self.source = source ?? SystemInputMute()
        self.now = now
    }

    public var isArmed: Bool { onPress != nil }

    /// Claims the gesture (macOS: registers the mute handler) and starts
    /// reporting presses. A muted state left over is reset first.
    public func start(onPress: @escaping () -> Void) {
        stop()
        generation += 1
        let current = generation
        do {
            try source.observe { [weak self] muted in self?.stateChanged(muted, generation: current) }
        } catch {
            Self.log.error("earbud: mute gesture unavailable: \(error.localizedDescription, privacy: .public)")
            return
        }
        self.onPress = onPress
        if source.isInputMuted { reset() }
    }

    /// Lets go of the gesture, leaving the mic unmuted.
    public func stop() {
        guard onPress != nil else { return }
        onPress = nil
        resetPending = false
        if source.isInputMuted { try? source.setInputMuted(false) }
        source.stopObserving()
    }

    /// One mute state change from the system (a press, or our reset's
    /// echo), from the `start()` numbered `generation`.
    func stateChanged(_ muted: Bool, generation: Int) {
        guard generation == self.generation, let onPress else { return }
        if !muted, resetPending {
            resetPending = false
            return
        }
        resetPending = false
        if muted { reset() }
        guard gate.accept(at: now()) else { return }
        onPress()
    }

    /// Puts the mute back to off; the unmute it causes is expected.
    private func reset() {
        do {
            try source.setInputMuted(false)
            resetPending = true
        } catch {
            Self.log.error("earbud: unmute failed: \(error.localizedDescription, privacy: .public)")
        }
        Self.log.info("earbud: after reset muted=\(self.source.isInputMuted, privacy: .public)")
        Task { [weak self, source] in
            try? await Task.sleep(for: Self.resetCheckDelay)
            guard self != nil else { return }
            Self.log.info("earbud: \(Self.resetCheckDelay) after reset muted=\(source.isInputMuted, privacy: .public)")
        }
    }

    private static let log = Logger(subsystem: "com.beprajwal.entercom", category: "audio")
}

/// The app's input mute: `SystemInputMute`, or a fake in tests.
@MainActor
public protocol InputMuteSource: AnyObject {
    var isInputMuted: Bool { get }
    func setInputMuted(_ muted: Bool) throws
    /// Starts reporting mute state changes, on the main actor.
    func observe(_ onChange: @escaping @MainActor @Sendable (Bool) -> Void) throws
    func stopObserving()
}

/// `AVAudioApplication`'s input mute. macOS: the mute handler (registering
/// it is what claims the press; it returns true, we "muted"). iOS: the
/// state change notification (the system mutes by itself there).
@MainActor
public final class SystemInputMute: InputMuteSource {
    #if !os(macOS)
    private var observer: (any NSObjectProtocol)?
    #endif

    public init() {}

    public var isInputMuted: Bool { AVAudioApplication.shared.isInputMuted }

    public func setInputMuted(_ muted: Bool) throws {
        try AVAudioApplication.shared.setInputMuted(muted)
    }

    public func observe(_ onChange: @escaping @MainActor @Sendable (Bool) -> Void) throws {
        stopObserving()
        #if os(macOS)
        try AVAudioApplication.shared.setInputMuteStateChangeHandler(Self.makeHandler(onChange))
        #else
        observer = NotificationCenter.default.addObserver(
            forName: AVAudioApplication.inputMuteStateChangeNotification, object: nil, queue: nil,
            using: Self.makeObserver(onChange)
        )
        #endif
    }

    public func stopObserving() {
        #if os(macOS)
        try? AVAudioApplication.shared.setInputMuteStateChangeHandler(nil)
        #else
        if let observer { NotificationCenter.default.removeObserver(observer) }
        observer = nil
        #endif
    }

    // Built outside main-actor isolation: the system calls these on its own
    // queues, and a closure inheriting `@MainActor` would trap under Swift
    // 6's runtime check. They hop to the main actor.

    #if os(macOS)
    /// What the mute handler answers. True: we accept the "mute" (and
    /// undo it at once). Flip to false to try refusing it on the device.
    nonisolated static let returnsAccepted = true

    private nonisolated static func makeHandler(
        _ action: @escaping @MainActor @Sendable (Bool) -> Void
    ) -> @Sendable (Bool) -> Bool {
        { muted in
            Task { @MainActor in action(muted) }
            return returnsAccepted
        }
    }
    #else
    private nonisolated static func makeObserver(
        _ action: @escaping @MainActor @Sendable (Bool) -> Void
    ) -> @Sendable (Notification) -> Void {
        { note in
            let muted = (note.userInfo?[AVAudioApplication.muteStateKey] as? NSNumber)?.boolValue
            Task { @MainActor in action(muted ?? AVAudioApplication.shared.isInputMuted) }
        }
    }
    #endif
}

/// Debounce for button presses (pure, testable).
public struct PressGate: Sendable {
    public let debounce: TimeInterval
    private var last: TimeInterval = -.infinity

    public init(debounce: TimeInterval) { self.debounce = debounce }

    public mutating func accept(at t: TimeInterval) -> Bool {
        guard t - last >= debounce else { return false }
        last = t
        return true
    }
}
