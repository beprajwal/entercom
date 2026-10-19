import SwiftUI

/// Display name + BLE ⇄ MPC switch. Saving restarts the transport.
struct SettingsSheet: View {
    @State var name: String
    @State var kind: TransportKind
    let save: (String, TransportKind) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text("SETTINGS")
                .font(Theme.operatorFont(20, bold: true))
                .tracking(5)

            Text("CALL SIGN").font(Theme.operatorFont(13)).tracking(3)
            TextField("Name", text: $name)
                .font(Theme.machineFont(17))
                .padding(10)
                .frame(minHeight: 64)
                .background(Theme.lcdGlass)
                .foregroundStyle(Theme.lcdText)
                .textFieldStyle(.plain)

            Text("RADIO").font(Theme.operatorFont(13)).tracking(3)
            HStack(spacing: 10) {
                ForEach(TransportKind.allCases) { option in
                    Button(option.label) { kind = option }
                        .buttonStyle(PlateButtonStyle(
                            fill: kind == option ? Theme.tan : Theme.oliveLight,
                            ink: kind == option ? Theme.oliveDark : Theme.paper
                        ))
                }
            }

            Spacer()
            Button("SAVE") { save(name, kind) }
                .buttonStyle(PlateButtonStyle(fill: Theme.tan, ink: Theme.oliveDark))
        }
        .foregroundStyle(Theme.paper)
        .padding(20)
        .frame(minWidth: 320, minHeight: 420)
        .background(Theme.olive.ignoresSafeArea())
    }
}
