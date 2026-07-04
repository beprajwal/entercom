import SwiftUI
import MeasureCore
import WiFiAware
import Network
import DeviceDiscoveryUI
import _DeviceDiscoveryUI_SwiftUI

// AwareProbe — one-screen probe UI (Task 4).
//
// DevicePicker verified against the iPhoneOS26.5 SDK swiftinterfaces (grep
// `wifiAware`, `DevicePicker`, `DevicePairingView` in DeviceDiscoveryUI.framework
// and _DeviceDiscoveryUI_SwiftUI.framework):
//  - DevicePicker lives in the separate `_DeviceDiscoveryUI_SwiftUI` module
//    (which `@_exported import`s DeviceDiscoveryUI), not in DeviceDiscoveryUI
//    itself — hence the extra import above.
//  - Real shape:
//      public init<Provider>(_ browserProvider: Provider,
//                             access: DDDevicePairingAccess = .default,
//                             onSelect: @escaping (Provider.Endpoint) -> Void,
//                             @ViewBuilder label: () -> Label,
//                             @ViewBuilder fallback: () -> Fallback,
//                             parameters: (() -> NWParameters)? = nil)
//        where Provider : Network.BrowserProvider
//    There is no `.wifiAware(...)` static factory *on DevicePicker itself* —
//    the forum-era `DevicePicker(.wifiAware(...))` snippet doesn't match this
//    SDK. Instead `.wifiAware(_:active:)` is the same WASubscriberBrowser
//    factory AwareSession.swift already uses (declared in
//    `extension Network.BrowserProvider where Self == WASubscriberBrowser`),
//    and the WASubscriberBrowser it produces is what gets passed as
//    DevicePicker's `browserProvider:` argument.
//  - DevicePicker itself renders as the tappable control (via its `label`
//    builder), so there's no separate "Button" + ".sheet" — passing
//    `label: { Text("Pair device…") }` IS the button.
//  - There's a mirror-image `DevicePairingView(_ listenerProvider:...)` for
//    the listening/publishing side, but this spike only wires the
//    subscriber-side picker below — establishing OS-level pairing trust is
//    what makes `.allPairedDevices` (used by both startPublisher and
//    startSubscriber in AwareSession) find anything, regardless of which
//    role this device ends up running as.

struct ContentView: View {
    @State private var session = AwareSession()
    @State private var role: AwareSession.Role = .publisher
    @State private var chunkSize = 1024
    @State private var chunkCount = 500

    private static let serviceName = "_awareprobe._udp"

    var body: some View {
        Form {
            pairingSection
            roleSection
            testRunSection
            liveSection
            exportSection
        }
    }

    // MARK: - Pairing

    /// Wi-Fi Aware devices must be paired (Bluetooth-style trust) before the
    /// `.allPairedDevices` browsing/listening in AwareSession finds anything.
    /// This picker is what actually establishes that trust relationship.
    private var pairingBrowser: WASubscriberBrowser? {
        WASubscribableService.allServices[Self.serviceName].map {
            WASubscriberBrowser.wifiAware(.connecting(to: .allPairedDevices, from: $0))
        }
    }

    private var pairingSection: some View {
        Section("Pairing") {
            if let pairingBrowser {
                DevicePicker(pairingBrowser, onSelect: { (_: WAEndpoint) in
                    // Selecting an endpoint here only establishes OS-level
                    // pairing; AwareSession does its own browse/listen after
                    // Start below, so the picked endpoint itself is unused.
                }) {
                    Text("Pair device…")
                } fallback: {
                    Text("Wi-Fi Aware pairing unavailable")
                }
            } else {
                Text("Service not declared in Info.plist")
            }
        }
    }

    // MARK: - Role

    private var roleSection: some View {
        Section("Role") {
            Picker("Role", selection: $role) {
                Text("Publisher (receiver)").tag(AwareSession.Role.publisher)
                Text("Subscriber (sender)").tag(AwareSession.Role.subscriber)
            }
            .pickerStyle(.segmented)
            Button("Start") {
                Task {
                    switch role {
                    case .publisher: await session.startPublisher()
                    case .subscriber: await session.startSubscriber()
                    }
                }
            }
        }
    }

    // MARK: - Test run

    private var testRunSection: some View {
        Section("Test run") {
            Stepper("Chunk size: \(chunkSize) B", value: $chunkSize, in: 256...8192, step: 256)
            Stepper("Count: \(chunkCount)", value: $chunkCount, in: 100...5000, step: 100)
            Button("Send test") {
                Task {
                    try? await session.runSendTest(count: chunkCount, size: chunkSize, gapMillis: 5)
                }
            }
            .disabled(role != .subscriber)
        }
    }

    // MARK: - Live

    private var liveSection: some View {
        Section("Live") {
            // First question on any device: does this hardware do Wi-Fi Aware at all?
            Text(WACapabilities.supportedFeatures.isEmpty
                 ? "Wi-Fi Aware: UNSUPPORTED on this device"
                 : "Wi-Fi Aware: \(WACapabilities.supportedFeatures.count) features · max \(WACapabilities.maximumConnectableDevices) peers")
                .font(.footnote)
            Text(stateDescription)
            Text(String(format: "%.1f kbps", session.liveKbps))
                .monospacedDigit()
            if let lastRun = session.lastRun {
                Text(
                    "recv \(lastRun.received)/\(lastRun.expected) · loss "
                    + String(format: "%.1f", lastRun.lossPercent) + "% · "
                    + String(format: "%.1f", lastRun.kbps) + " kbps"
                )
                .monospacedDigit()
            }
        }
    }

    private var stateDescription: String {
        switch session.state {
        case .idle: "idle"
        case .discovering: "discovering…"
        case .connected(let peer): "connected to \(peer)"
        case .failed(let reason): "failed: \(reason)"
        }
    }

    // MARK: - Export

    private var exportSection: some View {
        Section("Export") {
            ShareLink(
                item: session.csvLines.joined(separator: "\n"),
                preview: SharePreview("awareprobe.csv")
            )
        }
    }
}
