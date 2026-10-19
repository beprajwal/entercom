import EntercomCore
import EntercomLoop
import SwiftUI

// MARK: - L5 loop

/// L5 / LP2: the loop's keys, who started it and who's on it, invite,
/// leave, and — on the starter's phone only — end it for everyone.
struct LoopDetailView: View {
    let model: AppModel
    @State private var confirmLeave = false

    private var startedLine: String {
        guard let loop = model.loop, let starter = loop.starter else { return "NO STARTER ON RECORD" }
        let who = loop.isStarter ? "YOU" : starter.name.uppercased()
        return "STARTED BY \(who) · \(LoopDates.day(starter.startedAt))"
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                ScreenHeader(title: model.loop?.name ?? "LOOP", subtitle: startedLine, back: { model.route = .talk })

                if let template = model.loop?.config.template {
                    SectionLabel("TEMPLATE · \(template.id.displayName)")
                    KeyPreviewGrid(keys: template.keys)
                    Button("EDIT KEYS") { model.loopError = nil; model.route = .editKeys }
                        .buttonStyle(PlateButtonStyle())
                }

                SectionLabel("RIDERS · \(model.roster.count)")
                riders

                Button("INVITE · SHOW CODE") { model.openCode() }
                    .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))

                if let error = model.loopError {
                    LCDReadout(lines: [error])
                }

                Button("LEAVE LOOP") { confirmLeave = true }
                    .buttonStyle(OutlinePlateStyle())

                endControl
            }
            .padding(16)
            .frame(maxWidth: 520)
            .frame(maxWidth: .infinity)
        }
        .foregroundStyle(Theme.ink)
        .background(Theme.surface.ignoresSafeArea())
        .confirmationDialog(
            "LEAVE \(model.loop?.name ?? "LOOP")?", isPresented: $confirmLeave, titleVisibility: .visible
        ) {
            Button("LEAVE LOOP", role: .destructive) { model.leaveLoop() }
            Button("CANCEL", role: .cancel) {}
        } message: {
            Text("This device forgets the loop's key and stops hearing it. To come back, someone in the loop must invite you again.")
        }
    }

    /// END LOOP FOR EVERYONE for the starter; who can, for everyone else.
    @ViewBuilder private var endControl: some View {
        if let loop = model.loop {
            if loop.isStarter {
                Button("END LOOP FOR EVERYONE") { model.loopError = nil; model.route = .endConfirm }
                    .buttonStyle(PlateButtonStyle(fill: Theme.urgent, ink: Theme.urgentInk))
            } else {
                Text(loop.starter.map { "Only \($0.name.uppercased()), who started it, can end this loop for everyone." }
                     ?? "This loop has no starter on record, so nobody can end it for everyone. You can leave it.")
                    .font(Theme.operatorFont(14))
                    .foregroundStyle(Theme.inkMuted)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity)
                    .padding(.horizontal, 8)
            }
        }
    }

    @ViewBuilder private var riders: some View {
        if model.roster.isEmpty {
            Text("NO RIDERS HEARD YET")
                .font(Theme.operatorFont(15))
                .tracking(3)
                .foregroundStyle(Theme.inkMuted)
                .frame(maxWidth: .infinity, minHeight: 56)
                .background(Chamfer(cut: 6).fill(Theme.panel))
        } else {
            TimelineView(.periodic(from: .now, by: 5)) { _ in
                let now = ProcessInfo.processInfo.systemUptime
                VStack(spacing: 8) {
                    ForEach(model.roster, id: \.nodeId) { entry in
                        RiderRow(entry: entry, now: now, isStarter: entry.nodeId == model.loop?.starter?.nodeId)
                    }
                }
            }
        }
    }
}

/// One rider: call sign (tagged STARTER for the loop's starter), direct or
/// how many hops, when last heard, bars.
struct RiderRow: View {
    let entry: RosterEntry
    let now: TimeInterval
    var isStarter = false

    private var route: String { entry.hops <= 1 ? "DIRECT" : "·\(entry.hops) HOPS" }

    private var heard: String {
        let seconds = max(0, Int(now - entry.lastHeard))
        return seconds < 60 ? "HEARD \(seconds) S AGO" : "HEARD \(seconds / 60) MIN AGO"
    }

    var body: some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 8) {
                    Text((entry.name ?? "…").uppercased())
                        .font(Theme.operatorFont(16, bold: true))
                        .tracking(2)
                        .lineLimit(1)
                    if isStarter { PlateTag("STARTER") }
                }
                Text("\(route) · \(heard)")
                    .font(Theme.machineFont(12))
                    .foregroundStyle(entry.hops > 1 ? Theme.hopBadge : Theme.inkMuted)
            }
            Spacer(minLength: 0)
            SignalBars(segments: entry.segments(now: now))
        }
        .foregroundStyle(Theme.ink)
        .padding(.horizontal, 12)
        .frame(minHeight: 56)
        .background(Chamfer(cut: 6).fill(Theme.panel))
    }
}

// MARK: - Key editor

/// EDIT KEYS: pick a template or edit any of the six labels, choose the one
/// urgent key. SAVE publishes the edit to the loop.
struct KeyEditorView: View {
    let model: AppModel
    @State private var draft: KeyDraft
    @State private var choice: TemplateID

    init(model: AppModel) {
        self.model = model
        let template = model.loop?.config.template ?? .ride
        _draft = State(initialValue: KeyDraft(template))
        _choice = State(initialValue: template.id)
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                ScreenHeader(title: "EDIT KEYS", subtitle: model.loop?.name, back: { model.route = .loop })

                SectionLabel("TEMPLATE")
                TemplatePicker(selected: choice) { id in
                    choice = id
                    if let builtIn = LoopTemplate.builtIn(id) { draft = KeyDraft(builtIn) }
                }

                SectionLabel("KEYS · TAP ONE TO MAKE IT URGENT")
                KeyEditorFields(draft: $draft)
                    .onChange(of: draft) { _, new in
                        // Editing a built-in's labels makes it CUSTOM.
                        choice = new.template?.id ?? .custom
                    }

                if let error = model.loopError {
                    LCDReadout(lines: [error])
                }

                HStack(spacing: 10) {
                    Button("CANCEL") { model.route = .loop }
                        .buttonStyle(PlateButtonStyle())
                    Button("SAVE") {
                        guard let template = draft.template else { return }
                        if model.saveKeys(template) { model.route = .loop }
                    }
                    .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
                    .disabled(draft.template == nil)
                    .opacity(draft.template == nil ? 0.45 : 1)
                }
            }
            .padding(16)
            .frame(maxWidth: 520)
            .frame(maxWidth: .infinity)
        }
        .foregroundStyle(Theme.ink)
        .background(Theme.surface.ignoresSafeArea())
    }
}
