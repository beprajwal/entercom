import SwiftUI

// Field Radio palette
private extension Color {
    static let olive = Color(red: 0x39 / 255, green: 0x42 / 255, blue: 0x2F / 255)
    static let tan = Color(red: 0xCF / 255, green: 0x9B / 255, blue: 0x3A / 255)
    static let amber = Color(red: 0xE2 / 255, green: 0xA8 / 255, blue: 0x3D / 255)
    static let lcd = Color(red: 0x18 / 255, green: 0x15 / 255, blue: 0x10 / 255)
    static let ink = Color(red: 0x1C / 255, green: 0x1A / 255, blue: 0x14 / 255)
}

/// Rectangle with cut corners.
struct Chamfer: Shape {
    var cut: CGFloat = 8
    func path(in r: CGRect) -> Path {
        Path { p in
            p.move(to: CGPoint(x: r.minX + cut, y: r.minY))
            p.addLine(to: CGPoint(x: r.maxX - cut, y: r.minY))
            p.addLine(to: CGPoint(x: r.maxX, y: r.minY + cut))
            p.addLine(to: CGPoint(x: r.maxX, y: r.maxY - cut))
            p.addLine(to: CGPoint(x: r.maxX - cut, y: r.maxY))
            p.addLine(to: CGPoint(x: r.minX + cut, y: r.maxY))
            p.addLine(to: CGPoint(x: r.minX, y: r.maxY - cut))
            p.addLine(to: CGPoint(x: r.minX, y: r.minY + cut))
            p.closeSubpath()
        }
    }
}

struct RadioButton: ButtonStyle {
    var fill: Color = .tan
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 15, weight: .heavy, design: .monospaced))
            .foregroundStyle(Color.ink)
            .frame(maxWidth: .infinity, minHeight: 50)
            .background(Chamfer().fill(fill.opacity(configuration.isPressed ? 0.7 : 1)))
            .overlay(Chamfer().stroke(Color.black.opacity(0.35), lineWidth: 1.5))
    }
}

struct ContentView: View {
    @State private var probe = Probe()

    var body: some View {
        ScrollView {
            VStack(spacing: 12) {
                HStack {
                    Text("WAKEPROBE").font(.system(size: 20, weight: .black, design: .monospaced))
                    Spacer()
                    Text("SPIKE-03").font(.system(size: 13, weight: .bold, design: .monospaced)).opacity(0.7)
                }
                .foregroundStyle(Color.tan)

                lcdPanel

                // Condition
                HStack(spacing: 6) {
                    ForEach(Condition.allCases) { c in
                        Button(c.rawValue) { probe.condition = c }
                            .buttonStyle(RadioButton(fill: probe.condition == c ? .amber : .tan.opacity(0.45)))
                    }
                }

                Button(probe.running ? "■ STOP" : "▶ START") { probe.toggle() }
                    .buttonStyle(RadioButton(fill: probe.running ? Color(red: 0.75, green: 0.35, blue: 0.2) : .tan))

                HStack(spacing: 8) {
                    Button("FALSE WAKE") { probe.markFalse() }
                        .buttonStyle(RadioButton())
                        .disabled(probe.lastWakeMarkedFalse)
                        .opacity(probe.lastWakeMarkedFalse ? 0.5 : 1)
                    Button("MISSED") { probe.markMissed() }
                        .buttonStyle(RadioButton())
                        .disabled(!probe.running)
                        .opacity(probe.running ? 1 : 0.5)
                }

                HStack(spacing: 8) {
                    if let url = probe.csvURL {
                        ShareLink(item: url) { Text("EXPORT CSV") }
                            .buttonStyle(RadioButton())
                    }
                    Button("RESET") { probe.reset() }
                        .buttonStyle(RadioButton(fill: .tan.opacity(0.6)))
                        .disabled(probe.running)
                        .opacity(probe.running ? 0.4 : 1)
                }

                // Setup
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 6) {
                        ForEach(EngineKind.allCases) { k in
                            Button(k.rawValue) { probe.engineKind = k }
                                .buttonStyle(RadioButton(fill: probe.engineKind == k ? .amber : .tan.opacity(0.45)))
                                .disabled(probe.running)
                        }
                    }
                    Toggle(isOn: $probe.promptEnabled) {
                        Text("PROMPT KEYS (cycle the 6 RIDE words)")
                            .font(.system(size: 12, weight: .bold, design: .monospaced))
                            .foregroundStyle(Color.tan)
                    }
                    .tint(.amber)
                    Text("Wake: \(Vocab.wakeVariants.joined(separator: " · "))")
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundStyle(Color.tan.opacity(0.7))
                }
            }
            .padding(16)
        }
        .background(Color.olive.ignoresSafeArea())
        .preferredColorScheme(.dark)
    }

    private var lcdPanel: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(probe.status).font(.system(size: 11, weight: .semibold, design: .monospaced)).lineLimit(2)
            HStack {
                Text(timeString(probe.elapsed)).font(.system(size: 26, weight: .bold, design: .monospaced))
                Spacer()
                Text(probe.condition.rawValue).font(.system(size: 16, weight: .bold, design: .monospaced))
            }
            HStack(spacing: 0) {
                counter("WAKES", probe.wakes)
                counter("FALSE", probe.falseWakes)
                counter("MISSED", probe.missed)
            }
            HStack {
                Text("FALSE/H " + (probe.falsePerHour.map { String(format: "%.1f", $0) } ?? "—"))
                Spacer()
                Text("MISS " + (probe.missRate.map { String(format: "%.0f%%", $0 * 100) } ?? "—"))
            }
            .font(.system(size: 13, weight: .semibold, design: .monospaced))

            // Mic level
            GeometryReader { g in
                ZStack(alignment: .leading) {
                    Rectangle().fill(Color.amber.opacity(0.15))
                    Rectangle().fill(Color.amber)
                        .frame(width: g.size.width * CGFloat(min(1, sqrt(Double(probe.level)) * 2.2)))
                }
            }
            .frame(height: 8)

            Text("› " + (probe.transcript.isEmpty ? "…" : String(probe.transcript.suffix(90))))
                .font(.system(size: 13, design: .monospaced))
                .lineLimit(2, reservesSpace: true)

            HStack(alignment: .firstTextBaseline) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("LAST CMD").font(.system(size: 10, weight: .bold, design: .monospaced)).opacity(0.6)
                    Text(probe.lastCommand).font(.system(size: 22, weight: .black, design: .monospaced))
                }
                Spacer()
                if probe.promptEnabled {
                    VStack(alignment: .trailing, spacing: 2) {
                        Text("SAY NEXT").font(.system(size: 10, weight: .bold, design: .monospaced)).opacity(0.6)
                        Text("entercom… \(probe.promptKey.uppercased())")
                            .font(.system(size: 15, weight: .bold, design: .monospaced))
                    }
                }
            }
            Text("LATENCY " + probe.lastLatency).font(.system(size: 12, design: .monospaced))
            Text(batteryLine).font(.system(size: 12, design: .monospaced))
        }
        .foregroundStyle(Color.amber)
        .padding(14)
        .background(Chamfer(cut: 10).fill(Color.lcd))
        .overlay(Chamfer(cut: 10).stroke(probe.listeningForCommand ? Color.amber : Color.black, lineWidth: 2))
    }

    private var batteryLine: String {
        func pct(_ v: Float) -> String { v < 0 ? "—" : String(format: "%.0f%%", v * 100) }
        let rate = probe.drainPerHour.map { String(format: "%.1f%%/h", $0) } ?? "—/h (≥5 min)"
        return "BATT \(pct(probe.batteryStart)) → \(pct(probe.batteryNow)) · \(rate)"
    }

    private func counter(_ label: String, _ n: Int) -> some View {
        VStack(spacing: 0) {
            Text("\(n)").font(.system(size: 40, weight: .black, design: .monospaced))
            Text(label).font(.system(size: 11, weight: .bold, design: .monospaced)).opacity(0.7)
        }
        .frame(maxWidth: .infinity)
    }

    private func timeString(_ t: TimeInterval) -> String {
        let s = Int(t)
        return String(format: "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
    }
}
