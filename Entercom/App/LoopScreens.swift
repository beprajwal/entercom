import EntercomCore
import EntercomLoop
import SwiftUI

// MARK: - L1 no loop

/// L1: no loop on this device. The radios are off until one is started or
/// joined.
struct NoLoopView: View {
    let model: AppModel
    let openSettings: () -> Void

    var body: some View {
        VStack(spacing: 16) {
            Spacer(minLength: 0)
            Image("LaunchMark")
                .resizable()
                .scaledToFit()
                .frame(width: 88, height: 88)
                .accessibilityHidden(true)
            Text("ENTERCOM")
                .font(Theme.operatorFont(28, bold: true))
                .tracking(6)
                .foregroundStyle(Theme.ink)
            LCDReadout(lines: [
                "NO LOOP ON AIR",
                "CALL SIGN · \(model.displayName.uppercased())",
                model.hasOtherLoops ? "RADIOS OFF · SWITCH, START OR JOIN" : "RADIOS OFF · START OR JOIN A LOOP",
            ])
            Spacer(minLength: 0)
            if model.hasOtherLoops {
                Button("MY LOOPS · \(model.library.saved.count) SAVED") { model.loopError = nil; model.route = .myLoops }
                    .buttonStyle(PlateButtonStyle())
            }
            Button("START A LOOP") { model.openStart() }
                .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
            Button(Self.joinLabel) { model.openJoin() }
                .buttonStyle(PlateButtonStyle())
            Button("SETTINGS", action: openSettings)
                .buttonStyle(LinkButtonStyle())
        }
        .padding(16)
        .frame(maxWidth: 520)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Theme.surface.ignoresSafeArea())
    }

    /// No camera on the Mac: it joins with the code.
    static var joinLabel: String {
        #if os(iOS)
        "JOIN BY QR"
        #else
        "JOIN BY CODE"
        #endif
    }
}

// MARK: - L2 start a loop

/// L2: name the loop and say what it's for; the template sets its keys.
/// From LP5 "START A NEW LOOP LIKE THIS" it starts with that loop's name,
/// template and keys (a new loop all the same: new key, new starter).
struct StartLoopView: View {
    let model: AppModel
    @State private var name: String
    @State private var choice: TemplateID
    @State private var draft: KeyDraft

    init(model: AppModel) {
        self.model = model
        let template = model.startDraft?.template ?? .ride
        _name = State(initialValue: model.startDraft?.name ?? "")
        _choice = State(initialValue: template.id)
        _draft = State(initialValue: KeyDraft(template))
    }

    private var trimmedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                ScreenHeader(title: "START A LOOP", back: { model.closeStart() })

                SectionLabel("LOOP NAME")
                LCDField(placeholder: "SUNDAY RIDE", text: Binding(
                    get: { name },
                    set: { name = LoopConfig.fittingName($0.uppercased()) }
                ))

                SectionLabel("WHAT'S IT FOR?")
                TemplatePicker(selected: choice) { id in
                    choice = id
                    draft = LoopTemplate.builtIn(id).map(KeyDraft.init) ?? .customStart
                }

                SectionLabel("KEYS FOR THIS LOOP")
                if choice == .custom {
                    KeyEditorFields(draft: $draft)
                } else if let template = draft.template {
                    KeyPreviewGrid(keys: template.keys)
                }

                if let error = model.loopError {
                    LCDReadout(lines: [error])
                }

                Button("CREATE") {
                    guard let template = draft.template else { return }
                    model.createLoop(name: trimmedName, template: template)
                }
                .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
                .disabled(trimmedName.isEmpty || draft.template == nil)
                .opacity(trimmedName.isEmpty || draft.template == nil ? 0.45 : 1)
            }
            .padding(16)
            .frame(maxWidth: 520)
            .frame(maxWidth: .infinity)
        }
        .foregroundStyle(Theme.ink)
        .background(Theme.surface.ignoresSafeArea())
    }
}

// MARK: - L3 loop QR + code

/// L3: the loop's QR (the whole invite) and a one-use 12-character code for
/// the radio handshake. Pairing runs only while this screen is open.
struct ShowCodeView: View {
    let model: AppModel

    var body: some View {
        // No scrolling: the paper plate takes all the height the controls
        // don't need, and the QR grows to fill it (scans from further away,
        // easier for a rider holding a phone at arm's length).
        VStack(spacing: 12) {
            ScreenHeader(
                title: model.loop?.name ?? "LOOP", subtitle: "SCAN TO JOIN · OR TYPE THE CODE",
                back: { model.closeCode(to: model.codeOrigin) }
            )
            paperPlate
                .frame(maxHeight: .infinity)
                .layoutPriority(1)
            HStack(spacing: 10) {
                LCDReadout(lines: [joinedLine])
                actions
            }
            .fixedSize(horizontal: false, vertical: true)
            Button("START TALKING") { model.closeCode(to: .talk) }
                .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
        }
        .padding(16)
        .frame(maxWidth: 640, maxHeight: .infinity)
        .frame(maxWidth: .infinity)
        .foregroundStyle(Theme.ink)
        .background(Theme.surface.ignoresSafeArea())
    }

    private var paperPlate: some View {
        VStack(spacing: 10) {
            if let modules = model.inviteModules {
                QRCanvas(modules: modules)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            if let session = model.codeSession {
                Text(session.code.grouped)
                    .font(Theme.machineFont(28))
                    .tracking(2)
                    .lineLimit(1)
                    .minimumScaleFactor(0.6)
                    .textSelection(.enabled)
                    .accessibilityLabel(session.code.value.map(String.init).joined(separator: " "))
                TimelineView(.periodic(from: .now, by: 1)) { context in
                    Text(statusLine(session, now: context.date))
                        .font(Theme.operatorFont(13))
                        .tracking(2)
                }
            }
        }
        .foregroundStyle(Theme.paperInk)
        .padding(18)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Chamfer(cut: 14).fill(Theme.paper))
    }

    @ViewBuilder private var actions: some View {
        if let session = model.codeSession {
            if session.isSpent {
                Button("NEW CODE") { model.newCode() }
                    .buttonStyle(PlateButtonStyle())
                    .frame(width: 128)
            } else {
                Button("COPY") { Clipboard.copy(session.code.grouped) }
                    .buttonStyle(PlateButtonStyle())
                    .frame(width: 96)
            }
        }
    }

    private var joinedLine: String {
        let n = model.joinedThisVisit
        return n == 0 ? "0 JOINED · WAITING" : "\(n) JOINED"
    }

    private func statusLine(_ session: CodeSession, now: Date) -> String {
        switch session.state {
        case .preparing: return "STARTING PAIRING…"
        case .open:
            let left = max(0, Int(session.expiresAt.timeIntervalSince(now).rounded(.up)))
            return String(format: "CODE VALID %d:%02d · ONE USE", left / 60, left % 60)
        case .used: return "CODE USED · NEW CODE FOR THE NEXT"
        case .locked: return "CODE LOCKED · TOO MANY TRIES"
        case .expired: return "CODE EXPIRED"
        }
    }
}

// MARK: - Loading

/// Reading the stored loop, or reading it failed (not "no loop": retry).
struct LoopLoadView: View {
    let model: AppModel

    var body: some View {
        VStack(spacing: 16) {
            Spacer(minLength: 0)
            Text("ENTERCOM")
                .font(Theme.operatorFont(28, bold: true))
                .tracking(6)
            switch model.loopLoad {
            case .failed(let reason):
                LCDReadout(lines: ["CAN'T READ THE LOOP", reason, "NOTHING WAS DELETED"])
                Spacer(minLength: 0)
                Button("TRY AGAIN") { Task { await model.loadLoop() } }
                    .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
            default:
                LCDReadout(lines: ["READING LOOP…"])
                Spacer(minLength: 0)
            }
        }
        .foregroundStyle(Theme.ink)
        .padding(16)
        .frame(maxWidth: 520)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Theme.surface.ignoresSafeArea())
    }
}
