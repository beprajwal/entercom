import SwiftUI

/// Display name + radio (AUTO / BLE / MPC), saved together (restarts the transport),
/// and appearance, applied the moment a plate is pressed.
struct SettingsSheet: View {
    @State var name: String
    @State var kind: TransportKind
    @Binding var appearance: AppearanceMode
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
                        .buttonStyle(OptionPlateStyle(selected: kind == option))
                }
            }

            Text("APPEARANCE").font(Theme.operatorFont(13)).tracking(3)
            HStack(spacing: 10) {
                ForEach(AppearanceMode.allCases) { option in
                    Button(option.label) { appearance = option }
                        .buttonStyle(OptionPlateStyle(selected: appearance == option))
                }
            }

            Spacer()
            Button("SAVE") { save(name, kind) }
                .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
        }
        .foregroundStyle(Theme.ink)
        .padding(20)
        .frame(minWidth: 320, minHeight: 500)
        .background(Theme.surface.ignoresSafeArea())
        // A sheet is its own presentation; make it follow the setting too.
        .preferredColorScheme(appearance.colorScheme)
    }
}

/// One plate of a mutually exclusive option row: tan when selected.
private struct OptionPlateStyle: ButtonStyle {
    let selected: Bool

    func makeBody(configuration: Configuration) -> some View {
        PlateButtonStyle(
            fill: selected ? Theme.primary : Theme.key,
            ink: selected ? Theme.primaryInk : Theme.ink
        ).makeBody(configuration: configuration)
    }
}
