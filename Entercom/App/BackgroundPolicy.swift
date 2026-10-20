import EntercomCore
import EntercomListen
import SwiftUI
#if os(iOS)
import UIKit
#endif

/// The app in the background (M4 locked spec §6): MPC sleeps — "never
/// meant to be used in the background" — so AUTO's traffic is on BLE at
/// once instead of after MPC's late `.notConnected`; it comes back on the
/// way to the foreground. Presence and relay duty go on in whatever wakes
/// iOS gives us (`Messenger.tickPresenceIfDue`), and sends run inside a
/// background task (`BackgroundWork`).
extension AppModel {
    /// SwiftUI's scene phase changed (iOS; the Mac stays foreground).
    func scenePhaseChanged(to phase: ScenePhase) {
        #if os(iOS)
        switch phase {
        case .background: enterBackground()
        case .active: enterForeground()
        case .inactive:
            // Control Center, a call banner, or on the way to the
            // background (locking): a duck cycle ends now, so the mics
            // restart while still in the foreground. Nothing else changes.
            if duck.isActive { Task { await duck.finishNow() } }
        @unknown default: break
        }
        #endif
    }

    private func enterBackground() {
        guard !inBackground else { return }
        inBackground = true
        EntercomLog.lifecycle.notice(
            "background: loop on air \(self.loop != nil, privacy: .public), radio \(self.transportKind.label, privacy: .public), standby \(String(describing: self.standby.state), privacy: .public)"
        )
        if let composite {
            composite.suspend(member: Self.mpcMember)
            EntercomLog.lifecycle.notice("background: MPC suspended, BLE only")
            if loop != nil {
                log("LOCKED · BLE ONLY")
                lockedApply(.radio(lockedRadio))
            }
        } else if transportKind == .mpc, loop != nil {
            EntercomLog.lifecycle.notice("background: MPC alone sleeps when locked; links drop until unlock (use AUTO)")
            log("MPC SLEEPS WHEN LOCKED · USE AUTO", urgent: true)
        }
    }

    private func enterForeground() {
        lockedApply(.unlocked)
        guard inBackground else { return }
        inBackground = false
        EntercomLog.lifecycle.notice("foreground: loop on air \(self.loop != nil, privacy: .public)")
        if let composite {
            composite.resume(member: Self.mpcMember)
            if loop != nil {
                log("UNLOCKED · \(transportKind.label)")
                lockedApply(.radio(lockedRadio))
            }
        }
        // Missed handsFree window ends while away: let standby run again,
        // and retry one stopped by a call whose `.ended` never came.
        resumeStandbyAfterWindowIfIdle()
        syncStandby()
        if let messenger { Task { await messenger.tickPresenceIfDue() } }
    }

    /// The app isn't in front (UIKit's word, so it also holds before the
    /// scene exists: a headless relaunch).
    var appIsInBackground: Bool {
        #if os(iOS)
        UIApplication.shared.applicationState == .background
        #else
        false
        #endif
    }

    /// The app is in front and unlocked.
    var appIsActive: Bool {
        #if os(iOS)
        UIApplication.shared.applicationState == .active
        #else
        true
        #endif
    }

    /// BLE state restoration is iOS-only (and needs its background modes).
    static var bleRestoresState: Bool {
        #if os(iOS)
        true
        #else
        false
        #endif
    }

    // MARK: - Standby vs. hands-free windows

    /// A command window is opening: standby gives the input up.
    func pauseStandbyForWindow() {
        standby.pause(.commandWindow)
        // If the window never got going (no phase change to watch), don't
        // leave standby paused for good.
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(3))
            self?.resumeStandbyAfterWindowIfIdle()
        }
    }

    func resumeStandbyAfterWindowIfIdle() {
        guard standby.isPaused(.commandWindow) else { return }
        switch handsFree.phase {
        case .starting, .listening, .wake: return
        case .idle, .failed: break
        }
        standby.resume(.commandWindow)
        lockedApply(.mic(lockedMic))
    }

    /// Follows the hands-free phase: when a window closes, standby resumes.
    func watchHandsFreePhase() {
        withObservationTracking {
            _ = handsFree.phase
        } onChange: { [weak self] in
            Task { @MainActor in
                self?.resumeStandbyAfterWindowIfIdle()
                self?.watchHandsFreePhase()
            }
        }
    }
}

/// A send that must finish even if the app leaves the foreground or is
/// woken only briefly (M4 locked spec §6): a UIKit background task from
/// `init` to `end()`. A no-op on macOS.
@MainActor
final class BackgroundWork {
    private let name: String
    #if os(iOS)
    private var id: UIBackgroundTaskIdentifier = .invalid
    #endif

    init(_ name: String) {
        self.name = name
        #if os(iOS)
        id = UIApplication.shared.beginBackgroundTask(withName: name) { [weak self] in
            self?.end(expired: true)
        }
        #endif
    }

    func end(expired: Bool = false) {
        #if os(iOS)
        guard id != .invalid else { return }
        if expired { EntercomLog.lifecycle.notice("background task expired: \(self.name, privacy: .public)") }
        UIApplication.shared.endBackgroundTask(id)
        id = .invalid
        #endif
    }
}
