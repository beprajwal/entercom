import EntercomCore
import EntercomLoop
import SwiftUI

// M3.1 "My loops, leave & end" (spec §8): LP1 My loops, LP3 end confirm,
// LP4 has ended, LP5 past loop. LP2 is `LoopDetailView`, T1 the Talk header.

// MARK: - LP1 My loops

/// LP1: the loop on air, the saved ones (SWITCH) and PAST (→ LP5).
struct MyLoopsView: View {
    let model: AppModel

    private var saved: [SavedLoop] {
        model.library.saved
            .filter { $0.loop.loopId != model.library.activeId }
            .sorted { ($0.lastOnAir ?? $0.joinedAt) > ($1.lastOnAir ?? $1.joinedAt) }
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                ScreenHeader(title: "MY LOOPS", back: { model.closeMyLoops() })

                if let active = model.library.active {
                    SectionLabel("ON AIR")
                    OnAirCard(saved: active, riders: model.roster.count) { model.route = .talk }
                }

                if let until = model.endingUntil {
                    TimelineView(.periodic(from: .now, by: 1)) { context in
                        let left = max(0, Int(until.timeIntervalSince(context.date).rounded(.up)))
                        LCDReadout(lines: ["LOOP ENDED · STAYING ON AIR \(left) S", "SO THE END REACHES EVERYONE"])
                    }
                }

                if !saved.isEmpty {
                    SectionLabel("SAVED")
                    ForEach(saved, id: \.loop.loopId) { entry in
                        SavedLoopRow(saved: entry) { model.switchTo(entry.loop.loopId) }
                    }
                }

                if !model.library.past.isEmpty {
                    SectionLabel("PAST")
                    ForEach(model.library.past) { past in
                        PastLoopRow(past: past) { model.loopError = nil; model.route = .pastLoop(past.loopId) }
                    }
                }

                if model.library.saved.isEmpty && model.library.past.isEmpty {
                    LCDReadout(lines: ["NO LOOPS YET"])
                }

                if let error = model.loopError {
                    LCDReadout(lines: [error])
                }

                HStack(spacing: 10) {
                    Button("START A LOOP") { model.openStart() }
                        .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
                    Button("JOIN") { model.openJoin() }
                        .buttonStyle(PlateButtonStyle())
                }

                Text("One loop on air at a time. Switching keeps the others saved.")
                    .font(Theme.operatorFont(13))
                    .foregroundStyle(Theme.inkMuted)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity)
            }
            .padding(16)
            .frame(maxWidth: 520)
            .frame(maxWidth: .infinity)
        }
        .foregroundStyle(Theme.ink)
        .background(Theme.surface.ignoresSafeArea())
    }
}

/// The tan ON AIR card: name, template, riders heard. Tap → Talk.
struct OnAirCard: View {
    let saved: SavedLoop
    let riders: Int
    let open: () -> Void

    var body: some View {
        Button(action: open) {
            VStack(alignment: .leading, spacing: 4) {
                Text("ON AIR")
                    .font(Theme.operatorFont(11, bold: true))
                    .tracking(3)
                Text(saved.loop.name)
                    .font(Theme.operatorFont(22, bold: true))
                    .tracking(3)
                    .lineLimit(1)
                    .minimumScaleFactor(0.6)
                Text("\(saved.loop.template.id.displayName) · \(riders) \(riders == 1 ? "RIDER" : "RIDERS") HEARD")
                    .font(Theme.machineFont(12))
            }
            .foregroundStyle(Theme.primaryInk)
            .padding(14)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Chamfer(cut: 12).fill(Theme.primary))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityHint("Back to the Talk screen")
    }
}

/// A saved loop: name, template, last on air, SWITCH.
struct SavedLoopRow: View {
    let saved: SavedLoop
    let switchTo: () -> Void

    private var detail: String {
        let when = saved.lastOnAir.map { "LAST ON AIR \(LoopDates.day($0))" } ?? "JOINED \(LoopDates.day(saved.joinedAt))"
        return "\(saved.loop.template.id.displayName) · \(when)"
    }

    var body: some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text(saved.loop.name)
                    .font(Theme.operatorFont(16, bold: true))
                    .tracking(2)
                    .lineLimit(1)
                Text(detail)
                    .font(Theme.machineFont(12))
                    .foregroundStyle(Theme.inkMuted)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
            }
            Spacer(minLength: 0)
            Button(action: switchTo) {
                Text("SWITCH")
                    .font(Theme.operatorFont(13, bold: true))
                    .tracking(1)
                    .foregroundStyle(Theme.ink)
                    .frame(width: 84, height: 44)
                    .background(Chamfer(cut: 8).fill(Theme.key))
                    .background(Chamfer(cut: 8).fill(Theme.keyEdge).offset(y: 3))
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Switch to \(saved.loop.name)")
        }
        .foregroundStyle(Theme.ink)
        .padding(.horizontal, 12)
        .frame(minHeight: 64)
        .background(Chamfer(cut: 6).fill(Theme.panel))
    }
}

/// A past loop, greyed: how it ended. Tap → LP5.
struct PastLoopRow: View {
    let past: PastLoop
    let open: () -> Void

    var body: some View {
        Button(action: open) {
            HStack(spacing: 10) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(past.name)
                        .font(Theme.operatorFont(16, bold: true))
                        .tracking(2)
                        .lineLimit(1)
                    Text(past.summary)
                        .font(Theme.machineFont(12))
                        .lineLimit(1)
                        .minimumScaleFactor(0.8)
                }
                Spacer(minLength: 0)
                Text("›")
                    .font(Theme.operatorFont(20, bold: true))
            }
            .foregroundStyle(Theme.inkMuted)
            .padding(.horizontal, 12)
            .frame(minHeight: 56)
            .background(Chamfer(cut: 6).fill(Theme.panel.opacity(0.6)))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

extension PastLoop {
    /// "RIDE · ENDED BY ANA · 19 OCT" / "RIDE · YOU LEFT · 19 OCT".
    var summary: String {
        "\(templateId.displayName) · \(howItEnded) · \(LoopDates.day(endedAt))"
    }

    var howItEnded: String {
        switch reason {
        case .left: "YOU LEFT"
        case .endedBy(let name): startedByYou ? "ENDED BY YOU" : "ENDED BY \(name.uppercased())"
        }
    }
}

// MARK: - LP3 end confirm

/// LP3: what ending means, before the starter commits to it.
struct EndLoopConfirmView: View {
    let model: AppModel

    var body: some View {
        let name = model.loop?.name ?? "LOOP"
        ScrollView {
            VStack(spacing: 14) {
                ScreenHeader(title: "END LOOP", back: { model.route = .loop })
                Text("END \(name) FOR EVERYONE?")
                    .font(Theme.operatorFont(24, bold: true))
                    .tracking(3)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
                LCDReadout(lines: [
                    "EVERY PHONE IN THE LOOP DELETES ITS KEY.",
                    "PHONES OUT OF RANGE GET THE END WHEN",
                    "NEXT NEAR SOMEONE WHO HAS IT.",
                    "\(name) MOVES TO PAST.",
                    "THIS CAN'T BE UNDONE.",
                ])
                if let error = model.loopError {
                    LCDReadout(lines: [error])
                }
                Spacer(minLength: 12)
                Button("END LOOP") { model.endLoop() }
                    .buttonStyle(PlateButtonStyle(fill: Theme.urgent, ink: Theme.urgentInk))
                Button("KEEP IT") { model.route = .loop }
                    .buttonStyle(PlateButtonStyle())
            }
            .padding(16)
            .frame(maxWidth: 520)
            .frame(maxWidth: .infinity)
        }
        .foregroundStyle(Theme.ink)
        .background(Theme.surface.ignoresSafeArea())
    }
}

// MARK: - LP4 has ended

/// LP4: the starter ended the loop that was on air on this phone.
struct LoopEndedView: View {
    let model: AppModel
    let loopId: LoopID

    var body: some View {
        let past = model.library.past.first { $0.loopId == loopId }
        let starter: String = {
            if case .endedBy(let name)? = past?.reason { return name.uppercased() }
            return "THE STARTER"
        }()
        VStack(spacing: 16) {
            Spacer(minLength: 0)
            Text("\(past?.name ?? "THE LOOP") HAS ENDED")
                .font(Theme.operatorFont(26, bold: true))
                .tracking(3)
                .multilineTextAlignment(.center)
            LCDReadout(lines: [
                "\(past.map { LoopDates.time($0.endedAt) } ?? "--:--") ENDED BY \(starter)",
                "THE LOOP'S KEY WAS DELETED",
                "IT'S NOW UNDER PAST",
            ])
            if let error = model.loopError {
                LCDReadout(lines: [error])
            }
            Spacer(minLength: 0)
            Button("OK · MY LOOPS") { model.route = .myLoops }
                .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
        }
        .foregroundStyle(Theme.ink)
        .padding(16)
        .frame(maxWidth: 520)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Theme.surface.ignoresSafeArea())
    }
}

// MARK: - LP5 past loop

/// LP5: a loop in PAST, read-only. Its key is gone; it can seed a new loop.
struct PastLoopView: View {
    let model: AppModel
    let loopId: LoopID
    @State private var confirmRemove = false

    var body: some View {
        ScrollView {
            if let past = model.library.past.first(where: { $0.loopId == loopId }) {
                content(past)
            } else {
                ScreenHeader(title: "PAST LOOP", back: { model.route = .myLoops })
                    .padding(16)
            }
        }
        .foregroundStyle(Theme.ink)
        .background(Theme.surface.ignoresSafeArea())
    }

    private func content(_ past: PastLoop) -> some View {
        VStack(spacing: 14) {
            ScreenHeader(title: past.name, subtitle: "PAST · \(past.howItEnded)", back: { model.route = .myLoops })

            VStack(spacing: 0) {
                FactRow(label: "TEMPLATE", value: past.templateId.displayName)
                FactRow(label: "STARTED BY", value: past.startedByYou ? "YOU" : (past.starterName?.uppercased() ?? "—"))
                FactRow(label: "JOINED", value: LoopDates.day(past.joinedAt))
                FactRow(label: past.reason == .left ? "LEFT" : "ENDED", value: LoopDates.day(past.endedAt))
            }
            .background(Chamfer(cut: 6).fill(Theme.panel))

            LCDReadout(lines: ["KEY DELETED — CAN'T TALK ON IT"])

            SectionLabel("WHO WAS IN")
            MemberChips(names: ["YOU"] + past.members)

            SectionLabel("KEYS IT USED")
            KeyPreviewGrid(keys: past.keys)

            if let error = model.loopError {
                LCDReadout(lines: [error])
            }

            Button("START A NEW LOOP LIKE THIS") { model.openStart(like: past) }
                .buttonStyle(PlateButtonStyle(fill: Theme.primary, ink: Theme.primaryInk))
                .disabled(past.template == nil)
            Button("REMOVE FROM HISTORY") { confirmRemove = true }
                .buttonStyle(OutlinePlateStyle())
        }
        .padding(16)
        .frame(maxWidth: 520)
        .frame(maxWidth: .infinity)
        .confirmationDialog("REMOVE \(past.name)?", isPresented: $confirmRemove, titleVisibility: .visible) {
            Button("REMOVE FROM HISTORY", role: .destructive) { model.removeFromHistory(past.loopId) }
            Button("CANCEL", role: .cancel) {}
        } message: {
            Text("Only this record goes. The loop's key was already deleted.")
        }
    }
}

/// LABEL ··· VALUE on a panel.
struct FactRow: View {
    let label: String
    let value: String

    var body: some View {
        HStack {
            Text(label)
                .font(Theme.operatorFont(13))
                .tracking(2)
                .foregroundStyle(Theme.inkMuted)
            Spacer(minLength: 8)
            Text(value)
                .font(Theme.machineFont(14))
                .lineLimit(1)
        }
        .padding(.horizontal, 12)
        .frame(minHeight: 44)
    }
}

/// Riders as flat chips, wrapping.
struct MemberChips: View {
    let names: [String]

    var body: some View {
        let columns = [GridItem(.adaptive(minimum: 96), spacing: 8)]
        LazyVGrid(columns: columns, alignment: .leading, spacing: 8) {
            ForEach(Array(names.enumerated()), id: \.offset) { _, name in
                Text(name.uppercased())
                    .font(Theme.operatorFont(13, bold: true))
                    .tracking(1)
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
                    .padding(.horizontal, 8)
                    .frame(maxWidth: .infinity, minHeight: 36)
                    .background(Chamfer(cut: 5).fill(Theme.panel))
            }
        }
    }
}
