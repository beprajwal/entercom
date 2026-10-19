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

    var body: some View {
        if model.microphoneDenied || model.bluetoothDenied {
            PermissionNotice(microphone: model.microphoneDenied, bluetooth: model.bluetoothDenied)
        } else {
            RideView(model: model)
        }
    }
}

/// Full-screen block when a required permission is denied.
struct PermissionNotice: View {
    let microphone: Bool
    let bluetooth: Bool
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
                .buttonStyle(PlateButtonStyle(fill: Theme.tan, ink: Theme.oliveDark))
                .frame(maxWidth: 260)
        }
        .foregroundStyle(Theme.paper)
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Theme.olive.ignoresSafeArea())
    }

    private var message: String {
        switch (microphone, bluetooth) {
        case (true, true): "Entercom needs the microphone and Bluetooth to talk to your group."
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
