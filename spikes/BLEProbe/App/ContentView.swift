import MeasureCore
import SwiftUI

struct ContentView: View {
    private enum Role { case peripheral, central }

    @State private var session = BLESession()
    @State private var role: Role = .peripheral
    @State private var chunkSize = 180
    @State private var chunkCount = 500

    var body: some View {
        Form {
            Section("Role") {
                Picker("Role", selection: $role) {
                    Text("Peripheral (receiver)").tag(Role.peripheral)
                    Text("Central (sender)").tag(Role.central)
                }.pickerStyle(.segmented)
                Button("Start") {
                    role == .peripheral ? session.startPeripheral() : session.startCentral()
                }
            }
            Section("Test run") {
                Stepper("Chunk \(chunkSize) B", value: $chunkSize, in: 20...512, step: 20)
                Stepper("Count \(chunkCount)", value: $chunkCount, in: 100...5000, step: 100)
                Button("Send test") {
                    Task { try? await session.runSendTest(count: chunkCount, size: chunkSize, gapMillis: 5) }
                }.disabled(!(role == .central && isConnected))
                // Fixed presets, same as blepeer and BLEProbeAndroid: a 3 s
                // Codec2 clip (9 x 180 B, no gap) and one 100 B text message.
                Button("Blob 1.5 KB (9 × 180 B)") {
                    Task { try? await session.runSendTest(count: 9, size: 180, gapMillis: 0) }
                }.disabled(!(role == .central && isConnected))
                Button("Text 100 B (1 × 100 B)") {
                    Task { try? await session.runSendTest(count: 1, size: 100, gapMillis: 0) }
                }.disabled(!(role == .central && isConnected))
            }
            Section("Live") {
                Text(String(describing: session.state))
                if let line = mtuLine {
                    Text(line)
                }
                Text(String(format: "%.1f kbps", session.liveKbps)).monospacedDigit()
                if let s = session.lastRun {
                    Text(String(format: "recv %d · loss %.1f%% · %.1f kbps",
                                s.received, s.lossPercent, s.kbps)).monospacedDigit()
                }
            }
            Section("Export") {
                ShareLink(item: session.csvLines.joined(separator: "\n"),
                          preview: SharePreview("bleprobe.csv"))
            }
        }
    }

    private var isConnected: Bool {
        if case .connected = session.state { return true }
        return false
    }

    private var mtuLine: String? {
        guard session.mtu > 0 else { return nil }
        guard let discoverySeconds = session.discoverySeconds else { return "MTU \(session.mtu)" }
        return String(format: "MTU %d · %.2fs to connect", session.mtu, discoverySeconds)
    }
}
