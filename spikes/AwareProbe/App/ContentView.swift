import SwiftUI
import WiFiAware
import DeviceDiscoveryUI
import MeasureCore

struct ContentView: View {
    @State private var session = AwareSession()
    @State private var role: AwareSession.Role = .publisher
    @State private var chunkSize = 1024
    @State private var chunkCount = 500

    var body: some View {
        Form {
            Section("Pairing") {
                // DevicePicker (from _DeviceDiscoveryUI_SwiftUI) is itself the
                // pairing control: it renders `label`, and tapping it launches
                // the system Wi-Fi Aware pairing UI. Real init takes a
                // BrowserProvider directly (NOT `.wifiAware(...)` as the first
                // arg — that plan-era guess was wrong), plus onSelect/label/
                // fallback. Reuse the exact subscriber browser provider that
                // AwareSession.startSubscriber already compiles against.
                if let service = WASubscribableService.allServices["_awareprobe._udp"] {
                    DevicePicker(
                        WASubscriberBrowser.wifiAware(.connecting(to: .allPairedDevices, from: service)),
                        onSelect: { endpoint in print("paired:", endpoint) },
                        label: { Text("Pair device…") },
                        fallback: { Text("Wi-Fi Aware unavailable") }
                    )
                } else {
                    Text("Service not declared in Info.plist")
                }
            }
            Section("Role") {
                Picker("Role", selection: $role) {
                    Text("Publisher (receiver)").tag(AwareSession.Role.publisher)
                    Text("Subscriber (sender)").tag(AwareSession.Role.subscriber)
                }.pickerStyle(.segmented)
                Button("Start") {
                    Task { role == .publisher ? await session.startPublisher()
                                              : await session.startSubscriber() }
                }
            }
            Section("Test run") {
                Stepper("Chunk \(chunkSize) B", value: $chunkSize, in: 256...8192, step: 256)
                Stepper("Count \(chunkCount)", value: $chunkCount, in: 100...5000, step: 100)
                Button("Send test") {
                    Task { try? await session.runSendTest(count: chunkCount, size: chunkSize, gapMillis: 5) }
                }.disabled(role == .publisher)
            }
            Section("Live") {
                Text(String(describing: session.state))
                Text(String(format: "%.1f kbps", session.liveKbps)).monospacedDigit()
                if let s = session.lastRun {
                    Text(String(format: "recv %d · loss %.1f%% · %.1f kbps",
                                s.received, s.lossPercent, s.kbps)).monospacedDigit()
                }
            }
            Section("Export") {
                ShareLink(item: session.csvLines.joined(separator: "\n"),
                          preview: SharePreview("awareprobe.csv"))
            }
        }
    }
}
