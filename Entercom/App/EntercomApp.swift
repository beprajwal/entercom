import EntercomCore
import SwiftUI
#if os(iOS)
import UIKit
#endif

/// The one `AppModel`, reachable before any view exists: a headless
/// relaunch (BLE state restoration) runs `launch()` from the app delegate,
/// and a lock-screen intent finds it through `LockedIntentRouter.actions`.
@MainActor
enum AppHost {
    static let model = AppModel()
}

#if os(iOS)
/// UIKit entry points SwiftUI has no equivalent for (M4 locked spec §6).
final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication, didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]?
    ) -> Bool {
        let centrals = options?[.bluetoothCentrals] as? [String] ?? []
        let peripherals = options?[.bluetoothPeripherals] as? [String] ?? []
        EntercomLog.lifecycle.notice(
            "launch: state \(String(describing: application.applicationState.rawValue), privacy: .public), ble centrals \(centrals, privacy: .public), peripherals \(peripherals, privacy: .public)"
        )
        // Relaunched by CoreBluetooth into the background: no scene, no
        // view, so `.task` never runs. Put the loop back on air now — its
        // transport re-creates the managers under the restore identifiers
        // and `willRestoreState` adopts what the system kept.
        if !centrals.isEmpty || !peripherals.isEmpty {
            EntercomLog.lifecycle.notice("headless relaunch for Bluetooth restoration")
            Task { @MainActor in await AppHost.model.launch() }
        }
        return true
    }
}
#endif

@main
struct EntercomApp: App {
    #if os(iOS)
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    #endif
    private let model = AppHost.model

    var body: some Scene {
        WindowGroup {
            RootView(model: model)
                .task { await model.launch() }
                #if os(macOS)
                .frame(minWidth: 380, minHeight: 720)
                #endif
        }
    }
}

struct RootView: View {
    let model: AppModel
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        Group {
            if model.microphoneDenied || model.bluetoothDenied {
                PermissionNotice(
                    microphone: model.microphoneDenied, bluetooth: model.bluetoothDenied,
                    useMPC: { model.apply(name: model.displayName, kind: .mpc) }
                )
            } else if model.loopLoad != .ready {
                LoopLoadView(model: model)
            } else {
                screen
            }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active {
                // The user may have just granted Bluetooth in Settings; a
                // failed save is retried; the phone is unlocked now.
                model.sceneBecameActive()
            } else if phase == .background {
                // Leaving the foreground can swallow the plate's touch-up:
                // a press begun in the foreground ends here. A clip begun
                // from the Lock Screen keeps running to its own STOP or
                // the 10 s cap. `.inactive` (Control Center, a banner)
                // ends nothing: the press may continue, the cap bounds it.
                model.sceneEnteredBackground()
            }
            // Background: MPC sleeps, traffic on BLE (M4 locked spec §6).
            model.scenePhaseChanged(to: phase)
        }
        .preferredColorScheme(model.appearance.colorScheme)
        #if os(macOS)
        // scenePhase barely changes on macOS; app activation is the cue.
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            model.sceneBecameActive()
        }
        #endif
    }
}

extension RootView {
    /// The navigation state machine's current screen (see `Route`).
    @ViewBuilder private var screen: some View {
        let openSettings = { model.openSettings() }
        switch model.screen {
        case .noLoop: NoLoopView(model: model, openSettings: openSettings)
        case .startLoop: StartLoopView(model: model)
        case .join: JoinView(model: model)
        case .showCode: ShowCodeView(model: model)
        case .talk: TalkView(model: model, openSettings: openSettings)
        case .loop: LoopDetailView(model: model)
        case .editKeys: KeyEditorView(model: model)
        case .myLoops: MyLoopsView(model: model)
        case .endConfirm: EndLoopConfirmView(model: model)
        case .loopEnded(let id): LoopEndedView(model: model, loopId: id)
        case .pastLoop(let id): PastLoopView(model: model, loopId: id)
        case .settings: SettingsView(model: model)
        }
    }
}

/// Full-screen block when a required permission is denied.
struct PermissionNotice: View {
    let microphone: Bool
    let bluetooth: Bool
    /// Switches the radio to MPC, which needs no Bluetooth permission.
    let useMPC: () -> Void
    @Environment(\.openURL) private var openURL

    var body: some View {
        VStack(spacing: 20) {
            Text("PERMISSION NEEDED")
                .font(Theme.operatorFont(22, bold: true))
                .tracking(4)
            Text(message)
                .font(Theme.operatorFont(16))
                .multilineTextAlignment(.center)
            Button("OPEN SETTINGS") { openURL(settingsURL) }
                .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
                .frame(maxWidth: 260)
            if bluetooth && !microphone {
                Button("USE MPC", action: useMPC)
                    .buttonStyle(PlateButtonStyle())
                    .frame(maxWidth: 260)
            }
        }
        .foregroundStyle(Theme.ink)
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Theme.surface.ignoresSafeArea())
    }

    private var message: String {
        switch (microphone, bluetooth) {
        case (true, true): "Entercom needs the microphone and Bluetooth to talk to your loop."
        case (true, false): "Entercom needs the microphone to send voice clips."
        default: "Entercom needs Bluetooth to find nearby riders."
        }
    }

    private var settingsURL: URL {
        #if os(iOS)
        URL(string: "app-settings:")!
        #else
        URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy")!
        #endif
    }
}
