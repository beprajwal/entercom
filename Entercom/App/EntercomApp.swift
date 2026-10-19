import SwiftUI

@main
struct EntercomApp: App {
    @State private var model = AppModel()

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
    @State private var showSettings = false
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
        .sheet(isPresented: $showSettings) {
            SettingsSheet(
                name: model.displayName, kind: model.transportKind,
                appearance: Binding(get: { model.appearance }, set: { model.setAppearance($0) }),
                loopName: model.loop?.name,
                openLoop: {
                    showSettings = false
                    model.loopError = nil
                    model.route = .loop
                }
            ) { name, kind in
                model.apply(name: name, kind: kind)
                showSettings = false
            }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active {
                // The user may have just granted Bluetooth in Settings.
                model.refreshPermissions()
            } else {
                // Leaving the foreground can swallow the touch-up; don't
                // keep recording with nobody holding the plate.
                model.pttUp()
            }
        }
        .preferredColorScheme(model.appearance.colorScheme)
        #if os(macOS)
        // scenePhase barely changes on macOS; app activation is the cue.
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            model.refreshPermissions()
        }
        #endif
    }
}

extension RootView {
    /// The navigation state machine's current screen (see `Route`).
    @ViewBuilder private var screen: some View {
        let openSettings = { showSettings = true }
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
