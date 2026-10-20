import EntercomCore
import EntercomListen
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
            if listening {
                ListeningLCD(handsFree: model.handsFree, keys: model.presetKeys)
            } else {
                TrafficLCD(lines: model.traffic)
            }
            PresetGrid(keys: model.presetKeys, enabled: model.canTalk && !listening) { model.send($0) }
            PTTPlate(
                state: model.ptt, enabled: model.canTalk,
                listening: listening ? { model.handsFree.windowRemaining } : nil,
                onDown: { model.pttDown() }, onUp: { model.pttUp() },
                onCancel: { model.handsFree.cancelWindow() }
            )
        }
        .padding(16)
        // The screen never scrolls, so cap text growth where it still fits.
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .background(Theme.surface.ignoresSafeArea())
    }

    /// R2: a hands-free command window is open.
    private var listening: Bool { model.handsFree.isListening }

    private var radioLine: String {
        "\(model.loop?.template.id.displayName ?? "") · \(model.transportKind.label)"
    }

    /// T1-a: the open mic after the radio. STANDBY in orange: the standby
    /// mic is live; WAKE ON in amber: the hands-free pipeline is the
    /// standby mic. Never both.
    private var micTag: (text: String, color: Color)? {
        if model.handsFree.phase == .wake { return ("WAKE ON", Theme.hopBadge) }
        if model.lockedMicShown == .standby { return ("STANDBY", Theme.urgent) }
        return nil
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
                    HStack(spacing: 4) {
                        Text(radioLine + (micTag == nil ? "" : " ·"))
                            .foregroundStyle(Theme.inkMuted)
                        if let micTag {
                            EntercomGlyph(kind: .mic, color: micTag.color, filled: true)
                                .frame(width: 10, height: 10)
                            Text(micTag.text)
                                .foregroundStyle(micTag.color)
                        }
                    }
                    .font(Theme.machineFont(12))
                    .lineLimit(1)
                    .accessibilityElement(children: .combine)
                }
                .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityHint("Shows the loop, its riders, invite and leave")

            Button(action: openSettings) {
                Image(systemName: "gearshape.fill")
                    .font(.system(size: 22, weight: .semibold))
            }
            .buttonStyle(PlateButtonStyle())
            .frame(width: 72)
            .accessibilityLabel("Settings")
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
                Text("NO MEMBERS")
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
    /// R2: a voice window is open; returns the seconds until it closes.
    var listening: (() -> TimeInterval?)?
    let onDown: () -> Void
    let onUp: () -> Void
    /// Pressing the plate while listening cancels the window.
    var onCancel: () -> Void = {}

    /// Resets itself when the gesture ends *or* is cancelled (system alert,
    /// incoming call), which a DragGesture's `onEnded` alone would miss.
    @GestureState private var pressing = false

    var body: some View {
        TimelineView(.animation(minimumInterval: 0.1, paused: !onAir && listening == nil)) { context in
            let remaining = remainingSeconds(at: context.date)
            VStack(spacing: 6) {
                Text(title)
                    .font(Theme.operatorFont(24, bold: true))
                    .tracking(5)
                if let listening, !onAir {
                    Text(String(format: "PRESS AGAIN TO CANCEL · %.1f S", listening() ?? 0))
                        .font(Theme.machineFont(13))
                } else if onAir {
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
            .opacity(enabled || onAir || listening != nil ? 1 : 0.45)
        }
        .contentShape(Rectangle())
        .gesture(
            DragGesture(minimumDistance: 0).updating($pressing) { _, s, _ in s = true }
        )
        .onChange(of: pressing) { _, isDown in
            if isDown {
                if listening != nil, !onAir {
                    onCancel()
                } else if enabled {
                    onDown()
                }
            } else {
                onUp()
            }
        }
    }

    private var pressed: Bool { pressing && (enabled || onAir || listening != nil) }

    private var title: String {
        if onAir { return "ON AIR" }
        if listening != nil { return "LISTENING" }
        return enabled ? "HOLD TO TALK" : "NO MEMBERS"
    }

    private var onAir: Bool {
        if case .recording = state { true } else { false }
    }

    private func remainingSeconds(at now: Date) -> Double {
        guard case .recording(let since) = state else { return 10 }
        return max(0, 10 - now.timeIntervalSince(since))
    }
}

/// R2 Listening, in zone B while a voice window is open: what to say (the
/// loop's six keys), the free-speech fallback, a live mic meter and the live
/// transcript.
struct ListeningLCD: View {
    let handsFree: HandsFree
    let keys: [PresetKey]

    private static let segments = 24

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("♪ LISTEN-OPEN · SAY A PRESET")
                .foregroundStyle(Theme.lcdText)
            Text(keys.prefix(3).map(\.label).joined(separator: " · "))
            Text(keys.dropFirst(3).prefix(3).map(\.label).joined(separator: " · "))
            Text("…or just talk — it goes out as a clip.")
                .foregroundStyle(Theme.lcdText.opacity(0.7))
            TimelineView(.animation(minimumInterval: 0.05)) { _ in
                meter(lit: Self.lit(handsFree.level))
            }
            .accessibilityHidden(true)
            Spacer(minLength: 0)
            Text("> " + (handsFree.heard.isEmpty ? "…" : handsFree.heard.uppercased()))
                .lineLimit(2)
                .accessibilityLabel(handsFree.heard.isEmpty ? "Nothing heard yet" : "Heard \(handsFree.heard)")
        }
        .font(Theme.machineFont(14))
        .foregroundStyle(Theme.lcdText)
        .lineLimit(1)
        .padding(12)
        .frame(maxWidth: .infinity, minHeight: 96, maxHeight: .infinity, alignment: .topLeading)
        .clipped()
        .background(Theme.lcdGlass)
        .overlay(Rectangle().stroke(Theme.lcdBorder, lineWidth: 3))
    }

    /// RMS → lit segments; speech RMS sits around 0.02…0.3, so a square-root
    /// curve spreads it across the bar.
    private static func lit(_ level: Float) -> Int {
        Int((min(1, (level * 3).squareRoot()) * Float(segments)).rounded())
    }

    private func meter(lit: Int) -> some View {
        HStack(spacing: 2) {
            ForEach(0..<Self.segments, id: \.self) { i in
                Rectangle()
                    .fill(i < lit ? Theme.lcdText : Theme.lcdText.opacity(0.15))
                    .frame(height: 10)
            }
        }
    }
}
