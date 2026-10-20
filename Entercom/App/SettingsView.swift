import EntercomListen
import EntercomVoice
import SwiftUI

/// S1 Settings, full screen: CALL SIGN, LOOP (→ L5), RADIO, APPEARANCE,
/// VOICE & SOUND (earbud press, earcons, "Entercom" wake word — beta — and
/// the voice model), and the version / node footer with SOUND CREDITS.
///
/// Radio and appearance apply the moment a plate is pressed (radio restarts
/// the transport); the call sign applies on return or when leaving.
struct SettingsView: View {
    let model: AppModel
    @State private var name: String
    @State private var showCredits = false
    @FocusState private var nameFocused: Bool

    init(model: AppModel) {
        self.model = model
        _name = State(initialValue: model.displayName)
    }

    var body: some View {
        if showCredits {
            SoundCreditsView(earcons: model.earcons) { showCredits = false }
        } else {
            settings
        }
    }

    /// The shared scaffold: header on top, rows scrolling, the version /
    /// node footer and SOUND CREDITS pinned at the bottom.
    private var settings: some View {
        ScreenScaffold {
            ScreenHeader(
                title: "SETTINGS", back: leave,
                backLabel: model.settingsOrigin == .talk && model.loop != nil ? "TALK" : "BACK"
            )
        } content: {
            SectionLabel("CALL SIGN")
            LCDField(placeholder: "CALL SIGN", text: $name)
                .focused($nameFocused)
                .onSubmit(saveName)
                .onChange(of: nameFocused) { _, focused in if !focused { saveName() } }

            if let loopName = model.loop?.name {
                SectionLabel("LOOP")
                Button {
                    saveName()
                    model.loopError = nil
                    model.route = .loop
                } label: {
                    HStack {
                        Text(loopName).lineLimit(1)
                        Spacer(minLength: 8)
                        Text("›")
                    }
                    .padding(.horizontal, 16)
                }
                .buttonStyle(PlateButtonStyle())
            }

            SectionLabel("RADIO")
            HStack(spacing: 10) {
                ForEach(TransportKind.allCases) { option in
                    Button(option.label) { model.apply(name: name, kind: option) }
                        .buttonStyle(OptionPlateStyle(selected: model.transportKind == option))
                }
            }
            Text(Self.radioCaption)
                .font(Theme.machineFont(11))
                .foregroundStyle(Theme.inkMuted)
                .frame(maxWidth: .infinity, alignment: .leading)

            SectionLabel("APPEARANCE")
            HStack(spacing: 10) {
                ForEach(AppearanceMode.allCases) { option in
                    Button(option.label) { model.setAppearance(option) }
                        .buttonStyle(OptionPlateStyle(selected: model.appearance == option))
                }
            }

            SectionLabel("VOICE & SOUND")
            VoiceSoundRows(model: model, handsFree: model.handsFree)

            #if os(iOS)
            SectionLabel("LOCKED PHONE", tag: "NEW")
            LockedPhoneRows(model: model)
            #endif
        } actions: {
            footer
        }
    }

    private var footer: some View {
        // One short line: version and node, then the credits link (44 pt).
        HStack(spacing: 12) {
            Text("ENTERCOM \(Self.version) · NODE \(model.nodeId.description.suffix(4).uppercased())")
                .font(Theme.machineFont(12))
                .foregroundStyle(Theme.inkMuted)
                .lineLimit(1)
                .minimumScaleFactor(0.8)
            Spacer(minLength: 0)
            Button("SOUND CREDITS") { showCredits = true }
                .font(Theme.operatorFont(13))
                .tracking(2)
                .underline()
                .foregroundStyle(Theme.ink)
                .buttonStyle(.plain)
                .frame(minHeight: 44)
                .contentShape(Rectangle())
        }
        .frame(maxWidth: .infinity)
    }

    private func saveName() {
        model.apply(name: name, kind: model.transportKind)
        name = model.displayName
    }

    private func leave() {
        saveName()
        model.closeSettings()
    }

    /// Under RADIO (S1+): locked, MPC sleeps and only BLE carries the loop.
    static var radioCaption: String {
        #if os(iOS)
        "AUTO runs both and uses the best link per rider. Locked, only BLE keeps running."
        #else
        "AUTO runs both and uses the best link per rider."
        #endif
    }

    static var version: String {
        let info = Bundle.main.infoDictionary
        let short = info?["CFBundleShortVersionString"] as? String ?? "?"
        let build = info?["CFBundleVersion"] as? String
        return build.map { "\(short) (\($0))" } ?? short
    }
}

/// VOICE & SOUND: the three rockers and, when hands-free can run here, the
/// voice model's state with DOWNLOAD VOICE MODEL until it is installed.
/// The earbud and wake rows are hidden where the OS has no on-device
/// speech engine (before iOS / macOS 26, or a device it doesn't support);
/// the earbud row also where the press can't reach the app
/// (`MuteGestureTrigger.isSupported`).
struct VoiceSoundRows: View {
    let model: AppModel
    let handsFree: HandsFree

    var body: some View {
        VStack(spacing: 10) {
            if handsFree.isSupported && MuteGestureTrigger.isSupported {
                RockerRow(
                    title: "Earbud button opens voice", beta: true,
                    caption: Self.earbudCaption,
                    isOn: Binding(get: { model.earbudVoice }, set: { model.setEarbudVoice($0) })
                )
                if model.earbudNeedsLiveMic {
                    LCDReadout(lines: [model.wakeMode || model.standbyMode
                        ? "EARBUD · NEEDS MICROPHONE ACCESS"
                        : "EARBUD · NEEDS \(Self.liveMicSettings)"])
                }
            }
            RockerRow(
                title: "Earcons",
                caption: "Short beeps for listen, sent, roger, error and members coming and going.",
                isOn: Binding(get: { model.earconsOn }, set: { model.setEarcons($0) })
            )
            #if os(iOS)
            RockerRow(
                title: "MIC STANDBY", beta: true, tracking: 2,
                caption: Self.standbyCaption(on: model.micStandby),
                isOn: Binding(get: { model.micStandby }, set: { model.setMicStandby($0) })
            )
            #endif
            if handsFree.isSupported {
                RockerRow(
                    title: "\u{201C}Entercom\u{201D} wake word", beta: true,
                    caption: "Keeps the mic on all ride and uses more battery. Music plays on undimmed.",
                    isOn: Binding(get: { model.wakeWord }, set: { model.setWakeWord($0) })
                )
                VoiceModelRow(handsFree: handsFree)
            }
        }
    }
}

extension VoiceSoundRows {
    /// What keeps the mic live here: the press only reaches Entercom then.
    static var liveMicSettings: String {
        #if os(iOS)
        "WAKE WORD OR MIC STANDBY ON"
        #else
        "WAKE WORD ON"
        #endif
    }

    static var earbudCaption: String {
        #if os(iOS)
        let needs = "Needs the wake word or MIC STANDBY on: the press reaches Entercom only while its mic is on."
        #else
        let needs = "Needs the wake word on and the AirPods as the Mac's microphone: the press reaches Entercom only while it records from them."
        #endif
        return "Press an AirPods stem once, then say a preset or just talk. Press again to cancel. " + needs
    }

    /// S1-a: off, it also says what TALK on the Lock Screen does instead.
    static func standbyCaption(on: Bool) -> String {
        let keeps = "Keeps the mic open while a loop is on air so TALK works from the Lock Screen and the loop stays relayed while the phone sleeps. Shows the orange mic dot all ride."
        return on ? keeps : keeps + " Off: TALK on the Lock Screen reads UNLOCK TO TALK."
    }
}

#if os(iOS)
/// S1-b, LOCKED PHONE: the lock-screen card's rocker and how to add the
/// TALK control (iOS only: the Mac has no Lock Screen).
struct LockedPhoneRows: View {
    let model: AppModel

    var body: some View {
        VStack(spacing: 10) {
            RockerRow(
                title: "LOCK SCREEN CARD", tracking: 2,
                caption: "Shows the loop on the Lock Screen and in the Dynamic Island while it's on air, with TALK and two keys. Starts when a loop goes on air; clears when you leave or end it.",
                isOn: Binding(get: { model.lockScreenCard }, set: { model.setLockScreenCard($0) })
            )
            Text("Add the TALK control: Settings \u{203A} Control Center or Lock Screen \u{203A} Customize.")
                .font(Theme.machineFont(11))
                .lineSpacing(3)
                .foregroundStyle(Theme.lcdText)
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Theme.lcdGlass)
        }
    }
}
#endif

/// The on-device speech model: status, progress, and the one-time download.
struct VoiceModelRow: View {
    let handsFree: HandsFree

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("VOICE MODEL")
                    .font(Theme.operatorFont(13))
                    .tracking(3)
                Spacer(minLength: 8)
                Text(statusText)
                    .font(Theme.machineFont(13))
                    .foregroundStyle(Theme.inkMuted)
            }
            if case .downloading(let fraction) = handsFree.modelStatus {
                GeometryReader { geo in
                    ZStack(alignment: .leading) {
                        Rectangle().fill(Theme.signalUnfilled)
                        Rectangle().fill(Theme.primary).frame(width: geo.size.width * max(0, min(1, fraction)))
                    }
                }
                .frame(height: 8)
                .accessibilityLabel("Downloading voice model, \(Int(fraction * 100)) percent")
            }
            if showsDownload {
                Button(handsFree.preparing ? "DOWNLOADING…" : "DOWNLOAD VOICE MODEL") { handsFree.download() }
                    .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
                    .disabled(handsFree.preparing)
                Text("One download, best on Wi-Fi before the ride. After that, listening runs on this phone, offline.")
                    .font(Theme.operatorFont(13))
                    .foregroundStyle(Theme.inkMuted)
            }
            if handsFree.speechDenied {
                Text("Speech recognition is off for Entercom. Turn it on in Settings › Privacy › Speech Recognition.")
                    .font(Theme.operatorFont(13))
                    .foregroundStyle(Theme.inkMuted)
            }
            if let error = handsFree.prepareError {
                LCDReadout(lines: ["VOICE · \(error)"])
            }
            if case .failed(let reason) = handsFree.phase {
                LCDReadout(lines: ["LISTEN ERROR · \(reason.uppercased())"])
            }
        }
        .padding(12)
        .background(Chamfer(cut: 8).fill(Theme.panel))
    }

    private var showsDownload: Bool {
        switch handsFree.modelStatus {
        case .notInstalled, .failed: true
        case .downloading: handsFree.preparing
        default: false
        }
    }

    private var statusText: String {
        switch handsFree.modelStatus {
        case .unknown: "CHECKING…"
        case .unsupported: "NOT SUPPORTED"
        case .notInstalled: "NOT INSTALLED"
        case .downloading(let f): "DOWNLOADING \(Int(f * 100))%"
        case .installed: "INSTALLED"
        case .failed: "DOWNLOAD FAILED"
        }
    }
}

/// A setting with an ON / OFF rocker (no iOS toggles in the product). The
/// whole row is the 64 pt target.
struct RockerRow: View {
    let title: String
    var beta = false
    /// Letter spacing for an all-caps title (MIC STANDBY, LOCK SCREEN CARD).
    var tracking: CGFloat = 0
    var caption: String?
    @Binding var isOn: Bool

    var body: some View {
        Button { isOn.toggle() } label: {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 6) {
                        Text(title)
                            .font(Theme.operatorFont(16, bold: true))
                            .tracking(tracking)
                            .multilineTextAlignment(.leading)
                        if beta { PlateTag("BETA") }
                    }
                    if let caption {
                        Text(caption)
                            .font(Theme.operatorFont(12))
                            .foregroundStyle(Theme.inkMuted)
                            .multilineTextAlignment(.leading)
                    }
                }
                Spacer(minLength: 8)
                Rocker(isOn: isOn)
            }
            .foregroundStyle(Theme.ink)
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .frame(maxWidth: .infinity, minHeight: 64, alignment: .leading)
            .background(Chamfer(cut: 8).fill(Theme.panel))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityRepresentation {
            Toggle(title + (beta ? ", beta" : ""), isOn: $isOn)
        }
    }
}

/// Two-state rocker: the lit half is the state (tan ON, ink OFF).
struct Rocker: View {
    let isOn: Bool

    var body: some View {
        HStack(spacing: 0) {
            half("ON", lit: isOn, fill: Theme.primary, ink: Theme.primaryInk)
            half("OFF", lit: !isOn, fill: Theme.ink, ink: Theme.surface)
        }
        .overlay(Rectangle().stroke(Theme.keyEdge, lineWidth: 1.5))
    }

    private func half(_ text: String, lit: Bool, fill: Color, ink: Color) -> some View {
        Text(text)
            .font(Theme.machineFont(12))
            .fontWeight(lit ? .bold : .regular)
            .foregroundStyle(lit ? ink : Theme.inkMuted)
            .frame(width: 44, height: 32)
            .background(lit ? fill : Theme.surface)
    }
}

/// SOUND CREDITS: every earcon is synthesized on the device; no third-party
/// audio. Each one plays when pressed.
struct SoundCreditsView: View {
    let earcons: EarconPlayer
    let back: () -> Void

    private static let rows: [(Earcon, String, String)] = [
        (.listenOpen, "LISTEN-OPEN", "A voice window opened, or PTT"),
        (.sent, "SENT", "A preset left this phone"),
        (.roger, "ROGER", "Your clip went out; after each clip played"),
        (.error, "ERROR", "No match, nothing heard, no riders"),
        (.riderJoin, "MEMBER JOIN", "A member joined"),
        (.riderLost, "MEMBER LOST", "A member was lost"),
    ]

    var body: some View {
        ScreenScaffold {
            ScreenHeader(title: "SOUND CREDITS", back: back)
        } content: {
            LCDReadout(lines: [
                "ALL EARCONS ARE GENERATED ON THIS DEVICE.",
                "NO THIRD-PARTY AUDIO. NOTHING TO CREDIT.",
            ])
            Text("Square-wave tones and a radio-squelch tail, each under 400 ms, synthesized by Entercom itself.")
                .font(Theme.operatorFont(14))
                .foregroundStyle(Theme.inkMuted)
                .frame(maxWidth: .infinity, alignment: .leading)
            ForEach(Self.rows, id: \.0) { earcon, name, when in
                Button { earcons.play(earcon) } label: {
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(name)
                            Text(when)
                                .font(Theme.operatorFont(12))
                                .tracking(0)
                                .foregroundStyle(Theme.inkMuted)
                        }
                        Spacer(minLength: 8)
                        Text("▶")
                    }
                    .padding(.horizontal, 16)
                }
                .buttonStyle(PlateButtonStyle())
                .accessibilityHint("Plays the sound")
            }
        } actions: {
            Button("BACK TO SETTINGS", action: back)
                .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
        }
    }
}

/// One plate of a mutually exclusive option row: tan when selected.
struct OptionPlateStyle: ButtonStyle {
    let selected: Bool

    func makeBody(configuration: Configuration) -> some View {
        PlateButtonStyle(
            fill: selected ? Theme.primary : Theme.key,
            ink: selected ? Theme.primaryInk : Theme.ink
        ).makeBody(configuration: configuration)
    }
}
