import EntercomCore
import SwiftUI

/// Ride screen, zones top → bottom by falling glance frequency and rising
/// thumb reach: A roster · B traffic LCD · C preset keys · D PTT plate.
/// Never scrolls.
struct RideView: View {
    @Bindable var model: AppModel
    @State private var showSettings = false

    var body: some View {
        VStack(spacing: 14) {
            header
            RosterStrip(peers: model.peers)
            TrafficLCD(lines: model.traffic)
            PresetGrid(enabled: model.canTalk) { model.send($0) }
            PTTPlate(
                state: model.ptt, enabled: model.canTalk,
                onDown: { model.pttDown() }, onUp: { model.pttUp() }
            )
        }
        .padding(16)
        // The screen never scrolls, so cap text growth where it still fits.
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .background(Theme.olive.ignoresSafeArea())
        .sheet(isPresented: $showSettings) {
            SettingsSheet(name: model.displayName, kind: model.transportKind) { name, kind in
                model.apply(name: name, kind: kind)
                showSettings = false
            }
        }
    }

    private var header: some View {
        HStack {
            Text("ENTERCOM")
                .font(Theme.operatorFont(20, bold: true))
                .tracking(5)
                .foregroundStyle(Theme.paper)
            Text(model.transportKind.label)
                .font(Theme.machineFont(13))
                .foregroundStyle(Theme.lcdText)
                .padding(.horizontal, 6)
                .padding(.vertical, 2)
                .background(Theme.lcdGlass)
            Spacer()
            Button("SET") { showSettings = true }
                .buttonStyle(PlateButtonStyle())
                .frame(width: 72)
        }
    }
}

/// Zone A: one plate per connected rider. Link indicator = plate colour.
struct RosterStrip: View {
    let peers: [Peer]

    var body: some View {
        HStack(spacing: 8) {
            if peers.isEmpty {
                Text("NO PEERS")
                    .font(Theme.operatorFont(15))
                    .tracking(3)
                    .foregroundStyle(Theme.paper.opacity(0.6))
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .background(Chamfer(cut: 6).fill(Theme.oliveDark))
            } else {
                ForEach(peers, id: \.link) { peer in
                    HStack(spacing: 6) {
                        Rectangle().fill(Theme.fresh).frame(width: 8, height: 20)
                        Text((peer.name ?? "…").uppercased())
                            .font(Theme.operatorFont(15))
                            .tracking(2)
                            .lineLimit(1)
                    }
                    .foregroundStyle(Theme.paper)
                    .padding(.horizontal, 10)
                    .frame(minHeight: 44)
                    .background(Chamfer(cut: 6).fill(Theme.oliveDark))
                }
                Spacer(minLength: 0)
            }
        }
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
                    .foregroundStyle(line.urgent ? Theme.signalOrange : Theme.lcdText)
            }
        }
        .font(Theme.machineFont(14))
        .lineLimit(1)
        .padding(12)
        .frame(maxWidth: .infinity, minHeight: 96, maxHeight: .infinity, alignment: .bottomLeading)
        .clipped()
        .background(Theme.lcdGlass)
        .overlay(Rectangle().stroke(Theme.oliveDark, lineWidth: 3))
    }
}

/// Zone C: 3 × 2 preset keys. Hazard is the only orange key.
struct PresetGrid: View {
    let enabled: Bool
    let send: (Preset) -> Void

    private let rows: [[Preset]] = [[.stopping, .hazard, .regroup], [.puncture, .left, .right]]

    var body: some View {
        VStack(spacing: 10) {
            ForEach(rows, id: \.self) { row in
                HStack(spacing: 10) {
                    ForEach(row, id: \.self) { preset in
                        Button(preset.label) { send(preset) }
                            .buttonStyle(PlateButtonStyle(
                                fill: preset.isUrgent ? Theme.signalOrange : Theme.oliveLight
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
                            .fill(Theme.paper)
                            .frame(width: geo.size.width * remaining / 10)
                    }
                    .frame(height: 6)
                    .padding(.horizontal, 24)
                }
            }
            .foregroundStyle(Theme.paper)
            .frame(maxWidth: .infinity, minHeight: 112)
            .background(Chamfer(cut: 16).fill(onAir ? Theme.signalOrange : Theme.tan))
            .background(Chamfer(cut: 16).fill(Theme.oliveDark).offset(y: pressed ? 0 : 4))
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
