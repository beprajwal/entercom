import EntercomCore
import EntercomLoop
import SwiftUI

/// Talk screen, zones top → bottom by falling glance frequency and rising
/// thumb reach: A roster · B traffic LCD · C preset keys · D PTT plate.
/// The header names the loop; the keys are its template. Never scrolls.
struct TalkView: View {
    @Bindable var model: AppModel
    let openSettings: () -> Void

    var body: some View {
        VStack(spacing: 14) {
            header
            RosterStrip(roster: model.roster)
            TrafficLCD(lines: model.traffic)
            PresetGrid(keys: model.presetKeys, enabled: model.canTalk) { model.send($0) }
            PTTPlate(
                state: model.ptt, enabled: model.canTalk,
                onDown: { model.pttDown() }, onUp: { model.pttUp() }
            )
        }
        .padding(16)
        // The screen never scrolls, so cap text growth where it still fits.
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .background(Theme.surface.ignoresSafeArea())
    }

    /// T1: LOOPS (with the saved count) → My loops; the loop's name and
    /// "TEMPLATE · RADIO" → the loop (LP2); SET → settings.
    private var header: some View {
        HStack(spacing: 10) {
            Button { model.loopError = nil; model.route = .myLoops } label: {
                VStack(spacing: 0) {
                    Text("LOOPS")
                        .font(Theme.operatorFont(12, bold: true))
                        .tracking(1)
                    Text("\(model.library.saved.count)")
                        .font(Theme.machineFont(13))
                }
                .foregroundStyle(Theme.ink)
                .frame(width: 64, height: 44)
                .background(Chamfer(cut: 8).fill(Theme.key))
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("My loops, \(model.library.saved.count) saved")

            Button { model.loopError = nil; model.route = .loop } label: {
                VStack(alignment: .leading, spacing: 2) {
                    Text(model.loop?.name ?? "ENTERCOM")
                        .font(Theme.operatorFont(20, bold: true))
                        .tracking(4)
                        .lineLimit(1)
                        .minimumScaleFactor(0.6)
                        .foregroundStyle(Theme.ink)
                    Text("\(model.loop?.template.id.displayName ?? "") · \(model.transportKind.label)")
                        .font(Theme.machineFont(12))
                        .foregroundStyle(Theme.inkMuted)
                }
                .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityHint("Shows the loop, its riders, invite and leave")

            Button("SET", action: openSettings)
                .buttonStyle(PlateButtonStyle())
                .frame(width: 72)
        }
    }
}

/// Zone A: one plate per rider reachable across the mesh: call sign, then
/// four signal-age bars (fresh 4, tan 2, orange 1 = lost rider), and a
/// `·N` badge when the rider is more than one hop away.
struct RosterStrip: View {
    let roster: [RosterEntry]

    var body: some View {
        HStack(spacing: 8) {
            if roster.isEmpty {
                Text("NO PEERS")
                    .font(Theme.operatorFont(15))
                    .tracking(3)
                    .foregroundStyle(Theme.inkMuted)
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .background(Chamfer(cut: 6).fill(Theme.panel))
            } else {
                // Segment counts age without events; redraw every 5 s.
                TimelineView(.periodic(from: .now, by: 5)) { _ in
                    let now = ProcessInfo.processInfo.systemUptime
                    HStack(spacing: 8) {
                        ForEach(roster, id: \.nodeId) { entry in
                            RosterPlate(entry: entry, segments: entry.segments(now: now))
                        }
                        Spacer(minLength: 0)
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .clipped()
    }
}

struct RosterPlate: View {
    let entry: RosterEntry
    let segments: Int

    private var fill: Color {
        switch segments {
        case 4...: Theme.signalFresh
        case 2...: Theme.signalStale
        default: Theme.signalLost
        }
    }

    var body: some View {
        HStack(spacing: 6) {
            Text((entry.name ?? "…").uppercased())
                .font(Theme.operatorFont(15))
                .tracking(2)
                .lineLimit(1)
            if entry.hops > 1 {
                Text("·\(entry.hops)")
                    .font(Theme.machineFont(11))
                    .foregroundStyle(Theme.hopBadge)
            }
            HStack(spacing: 2) {
                ForEach(0..<4, id: \.self) { i in
                    Rectangle()
                        .fill(i < segments ? fill : Theme.signalUnfilled)
                        .frame(width: 3, height: 18)
                }
            }
        }
        .foregroundStyle(Theme.ink)
        .padding(.horizontal, 10)
        .frame(minHeight: 44)
        .background(Chamfer(cut: 6).fill(Theme.panel))
    }
}

/// Zone B: amber-on-black readout filling the free height, newest line at
/// the bottom; older lines rise and are clipped off the top. Not a chat
/// feed and never scrolls.
struct TrafficLCD: View {
    let lines: [TrafficLine]

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(lines) { line in
                Text(line.text)
                    .foregroundStyle(line.urgent ? Theme.lcdUrgent : Theme.lcdText)
            }
        }
        .font(Theme.machineFont(14))
        .lineLimit(1)
        .padding(12)
        .frame(maxWidth: .infinity, minHeight: 96, maxHeight: .infinity, alignment: .bottomLeading)
        .clipped()
        .background(Theme.lcdGlass)
        .overlay(Rectangle().stroke(Theme.lcdBorder, lineWidth: 3))
    }
}

/// Zone C: 3 × 2 preset keys from the loop's template. The urgent key is
/// the only orange one.
struct PresetGrid: View {
    let keys: [PresetKey]
    let enabled: Bool
    let send: (PresetKey) -> Void

    private var rows: [[PresetKey]] { [Array(keys.prefix(3)), Array(keys.dropFirst(3).prefix(3))] }

    var body: some View {
        VStack(spacing: 10) {
            ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                HStack(spacing: 10) {
                    ForEach(Array(row.enumerated()), id: \.offset) { _, key in
                        Button(key.label) { send(key) }
                            .buttonStyle(PlateButtonStyle(
                                fill: key.urgent ? Theme.urgent : Theme.key,
                                ink: key.urgent ? Theme.urgentInk : Theme.ink
                            ))
                    }
                }
            }
        }
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.45)
    }
}

/// Zone D: hold to talk. While held: orange "ON AIR" plate with the 10 s
/// cap draining as a bar and counting on an LCD clock.
struct PTTPlate: View {
    let state: AppModel.PTT
    let enabled: Bool
    let onDown: () -> Void
    let onUp: () -> Void

    /// Resets itself when the gesture ends *or* is cancelled (system alert,
    /// incoming call), which a DragGesture's `onEnded` alone would miss.
    @GestureState private var pressing = false

    var body: some View {
        TimelineView(.animation(minimumInterval: 0.1, paused: !onAir)) { context in
            let remaining = remainingSeconds(at: context.date)
            VStack(spacing: 6) {
                Text(onAir ? "ON AIR" : (enabled ? "HOLD TO TALK" : "NO PEERS"))
                    .font(Theme.operatorFont(24, bold: true))
                    .tracking(5)
                if onAir {
                    Text(String(format: "%04.1f S", remaining))
                        .font(Theme.machineFont(16))
                    GeometryReader { geo in
                        Rectangle()
                            .fill(onAir ? Theme.urgentInk : Theme.pttInk)
                            .frame(width: geo.size.width * remaining / 10)
                    }
                    .frame(height: 6)
                    .padding(.horizontal, 24)
                }
            }
            .foregroundStyle(onAir ? Theme.urgentInk : Theme.pttInk)
            .frame(maxWidth: .infinity, minHeight: 112)
            .background(Chamfer(cut: 16).fill(onAir ? Theme.urgent : Theme.pttFill))
            .background(Chamfer(cut: 16).fill(Theme.keyEdge).offset(y: pressed ? 0 : 4))
            .offset(y: pressed ? 4 : 0)
            .padding(.bottom, 4)
            .opacity(enabled || onAir ? 1 : 0.45)
        }
        .contentShape(Rectangle())
        .gesture(
            DragGesture(minimumDistance: 0).updating($pressing) { _, s, _ in s = true }
        )
        .onChange(of: pressing) { _, isDown in
            if isDown {
                if enabled { onDown() }
            } else {
                onUp()
            }
        }
    }

    private var pressed: Bool { pressing && (enabled || onAir) }

    private var onAir: Bool {
        if case .recording = state { true } else { false }
    }

    private func remainingSeconds(at now: Date) -> Double {
        guard case .recording(let since) = state else { return 10 }
        return max(0, 10 - now.timeIntervalSince(since))
    }
}
