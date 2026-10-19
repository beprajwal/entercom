import Foundation
#if canImport(MediaPlayer)
import MediaPlayer
#endif

/// Headset / AirPods button → "open a command window" (spec §4 input tier 2).
///
/// A click on the AirPods stem or a wired headset button arrives as a
/// remote command (play, pause or toggle play/pause, depending on the
/// accessory and what the system thinks is playing). All three are treated
/// as one *press*; the app maps a press to `HandsFreeEngine.toggleCommandWindow()`
/// (open, or cancel while listening).
///
/// When it works: the system routes remote commands to the current **Now
/// Playing** app, so Entercom must hold an *active* audio session (with the
/// `audio` background mode it keeps working with the screen locked) and
/// publishes Now Playing info while armed. Caveat: if another app is playing
/// non-mixable audio (the rider's music), that app is Now Playing and gets the
/// press instead — Entercom's session is mixable by design, so the button is
/// only reliably ours when nothing else is playing.
///
/// **Device test pending.** iOS rarely (if ever) makes an app with a
/// *mixable* session the Now Playing app — `.mixWithOthers` and
/// `.duckOthers` sessions are both mixable — so presses may never arrive
/// even with nothing else playing. Hence the Settings row is BETA and off
/// by default. If the device test confirms it, the fallback is a
/// non-mixable session while armed (which would stop the rider's music),
/// or dropping tier 2 on iOS.
///
/// macOS: the same MediaPlayer API exists (keyboard media keys, headsets);
/// on platforms without MediaPlayer this is a no-op.
@MainActor
public final class EarbudTrigger {
    /// Accessories sometimes deliver two commands for one click; presses
    /// closer together than this count once.
    public static let debounce: TimeInterval = 0.35

    private var onPress: (() -> Void)?
    private var gate = PressGate(debounce: EarbudTrigger.debounce)
    private let now: () -> TimeInterval
    #if canImport(MediaPlayer)
    private var targets: [(MPRemoteCommand, Any)] = []
    #endif

    public init(now: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }) {
        self.now = now
    }

    public var isArmed: Bool { onPress != nil }

    /// Starts receiving button presses. The audio session must be active
    /// for presses to reach the app (iOS).
    public func start(title: String = "Entercom", onPress: @escaping () -> Void) {
        stop()
        self.onPress = onPress
        #if canImport(MediaPlayer)
        let center = MPRemoteCommandCenter.shared()
        let handler = Self.makeHandler { [weak self] in self?.press() }
        for command in [center.togglePlayPauseCommand, center.playCommand, center.pauseCommand] {
            command.isEnabled = true
            targets.append((command, command.addTarget(handler: handler)))
        }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = [MPMediaItemPropertyTitle: title]
        #if os(macOS)
        MPNowPlayingInfoCenter.default().playbackState = .playing
        #endif
        #endif
    }

    public func stop() {
        onPress = nil
        #if canImport(MediaPlayer)
        for (command, target) in targets { command.removeTarget(target) }
        targets = []
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        #endif
    }

    /// A press from any source (also handy for an on-screen button or tests).
    public func press() {
        guard let onPress, gate.accept(at: now()) else { return }
        onPress()
    }

    #if canImport(MediaPlayer)
    /// Built outside main-actor isolation: MediaPlayer may invoke handlers
    /// off the main thread, and a closure inheriting `@MainActor` isolation
    /// would trap under Swift 6's runtime check. It acknowledges at once
    /// and hops to the main actor.
    private nonisolated static func makeHandler(
        _ action: @escaping @MainActor @Sendable () -> Void
    ) -> (MPRemoteCommandEvent) -> MPRemoteCommandHandlerStatus {
        { _ in
            Task { @MainActor in action() }
            return .success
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
