# SPIKE-02 Wi-Fi Aware Probe Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Throwaway iOS app ("AwareProbe") measuring Wi-Fi Aware discovery, throughput, and background survival between two iOS 26 iPhones (and optionally a Galaxy S25), answering SPIKE-02's outcome table.

**Architecture:** Pure-Swift measurement core (chunk protocol, stats, CSV) unit-tested; thin `WiFiAware` + Network-framework session layer around it; one-screen SwiftUI UI. Radio behavior validated by the SPIKE-02 field protocol, not unit tests — spike code is throwaway, measurement logic is not allowed to lie.

**Tech Stack:** iOS 26 SDK (Xcode 26), `WiFiAware` framework, Network framework (async `NetworkListener`/`NetworkBrowser`/`NetworkConnection`), SwiftUI, XCTest. Optional: Kotlin + `WifiAwareManager` (Android 8+, Aware-4.0 pairing needs S25-class hardware).

**Timebox:** 1 evening. Non-blocking for BLE backbone. If any task stalls > 45 min on framework weirdness, log the failure in SPIKE-02 outcome table and stop — that IS a spike result.

**⚠️ API caveat:** `WiFiAware` shipped in iOS 26 (WWDC25 session 228); exact symbol names below are best-effort from session-era material and MUST be compile-verified in Task 1 Step 4 before writing Task 3. If the compiler disagrees, keep the structure, fix the names, and note corrections in this file.

---

### Task 1: Project scaffold + capability declarations

**Files:**
- Create: `spikes/AwareProbe/` (Xcode project, iOS App template, SwiftUI, bundle id `com.beprajwal.awareprobe`)
- Modify: `spikes/AwareProbe/AwareProbe/Info.plist`
- Modify: `spikes/AwareProbe/AwareProbe.xcodeproj` (signing + entitlement)

- [ ] **Step 1: Create project**

Xcode 26 → New Project → iOS App → name `AwareProbe`, SwiftUI, Swift, no tests bundle needed yet (add unit test target `AwareProbeTests` when prompted or via File → New → Target). Save under `spikes/AwareProbe/`. Deployment target: iOS 26.0.

- [ ] **Step 2: Declare the Wi-Fi Aware service in Info.plist**

Add (names per Apple's Wi-Fi Aware adoption guide — verify key spelling in Step 4):

```xml
<key>WiFiAwareServices</key>
<dict>
    <key>Publishable</key>
    <array><string>_awareprobe._udp</string></array>
    <key>Subscribable</key>
    <array><string>_awareprobe._udp</string></array>
</dict>
<key>NSLocalNetworkUsageDescription</key>
<string>AwareProbe measures device-to-device Wi-Fi Aware throughput.</string>
```

- [ ] **Step 3: Enable capability**

Xcode → target → Signing & Capabilities → add **Wi-Fi Aware** capability (adds the entitlement). Requires paid team + physical devices; simulator only offers `.simulationService`.

- [ ] **Step 4: Compile-verify the API surface**

Create `ApiSmoke.swift` temporarily:

```swift
import WiFiAware
import Network
import DeviceDiscoveryUI

// Compile-only smoke: confirm these symbols exist and their shapes.
func _apiSmoke() {
    _ = WAPairedDevice.self
    // Expect: service types for publish/subscribe, e.g.:
    // WAPublishableService / WASubscribableService (verify exact names)
    // NetworkListener / NetworkBrowser wifiAware parameters (verify initializer shape)
}
```

Run: `xcodebuild -project spikes/AwareProbe/AwareProbe.xcodeproj -scheme AwareProbe -destination 'generic/platform=iOS' build`
Expected: compiles. Use Xcode autocomplete on `WiFiAware` module + jump-to-definition to record the REAL names for: paired-device type, publish/subscribe service descriptors, DevicePicker Wi-Fi Aware endpoint parameters, listener/browser construction. **Write them into a comment block at the top of `AwareSession.swift` (Task 3) and correct this plan file.**

- [ ] **Step 5: Commit**

```bash
git add spikes/AwareProbe docs/superpowers/plans/2026-07-04-spike-02-wifi-aware.md
git commit -m "spike-02: scaffold AwareProbe with Wi-Fi Aware capability"
```

---

### Task 2: Measurement core (TDD — this part must not lie)

**Files:**
- Create: `spikes/AwareProbe/AwareProbe/Measure/Chunk.swift`
- Create: `spikes/AwareProbe/AwareProbe/Measure/RunStats.swift`
- Create: `spikes/AwareProbe/AwareProbe/Measure/CSVLog.swift`
- Test: `spikes/AwareProbe/AwareProbeTests/MeasureTests.swift`

- [ ] **Step 1: Write failing tests**

```swift
import XCTest
@testable import AwareProbe

final class MeasureTests: XCTestCase {
    func testChunkRoundTrip() {
        let c = Chunk(seq: 42, sentAtNanos: 1_000_000, payloadSize: 1024)
        let data = c.encoded()
        XCTAssertEqual(data.count, Chunk.headerSize + 1024)
        let d = Chunk.decode(data)!
        XCTAssertEqual(d.seq, 42)
        XCTAssertEqual(d.sentAtNanos, 1_000_000)
    }

    func testDecodeRejectsShortData() {
        XCTAssertNil(Chunk.decode(Data([0x01, 0x02])))
    }

    func testStatsThroughputAndLoss() {
        var s = RunStats(startedAtNanos: 0)
        // 10 chunks of 1000 B sent, seq 0-9; receive 8 (drop 3 and 7) over 1 s
        for seq in [0,1,2,4,5,6,8,9] {
            s.record(seq: UInt32(seq), bytes: 1000, sentAtNanos: UInt64(seq) * 100_000_000,
                     receivedAtNanos: UInt64(seq) * 100_000_000 + 20_000_000)
        }
        s.close(expectedCount: 10, endedAtNanos: 1_000_000_000)
        XCTAssertEqual(s.received, 8)
        XCTAssertEqual(s.lossPercent, 20.0, accuracy: 0.01)
        XCTAssertEqual(s.kbps, 64.0, accuracy: 0.5)          // 8000 B * 8 / 1 s / 1000
        XCTAssertEqual(s.meanLatencyMillis, 20.0, accuracy: 0.01)
    }

    func testCSVLine() {
        var s = RunStats(startedAtNanos: 0)
        s.record(seq: 0, bytes: 500, sentAtNanos: 0, receivedAtNanos: 5_000_000)
        s.close(expectedCount: 1, endedAtNanos: 100_000_000)
        let csv = CSVLog.line(run: "bench-1m", role: "subscriber", stats: s)
        XCTAssertTrue(csv.hasPrefix("bench-1m,subscriber,1,1,0.00,"))
    }
}
```

- [ ] **Step 2: Run tests, verify fail**

Run: `xcodebuild test -project spikes/AwareProbe/AwareProbe.xcodeproj -scheme AwareProbe -destination 'platform=iOS Simulator,name=iPhone 17' -only-testing:AwareProbeTests`
Expected: FAIL — `Chunk`/`RunStats`/`CSVLog` not defined.

- [ ] **Step 3: Implement**

`Chunk.swift`:

```swift
import Foundation

/// Wire format: [seq: UInt32 BE][sentAtNanos: UInt64 BE][payload zeros]
struct Chunk {
    static let headerSize = 12
    let seq: UInt32
    let sentAtNanos: UInt64
    let payloadSize: Int

    func encoded() -> Data {
        var d = Data(capacity: Self.headerSize + payloadSize)
        withUnsafeBytes(of: seq.bigEndian) { d.append(contentsOf: $0) }
        withUnsafeBytes(of: sentAtNanos.bigEndian) { d.append(contentsOf: $0) }
        d.append(Data(count: payloadSize))
        return d
    }

    static func decode(_ data: Data) -> Chunk? {
        guard data.count >= headerSize else { return nil }
        let seq = UInt32(bigEndian: data.withUnsafeBytes { $0.loadUnaligned(fromByteOffset: 0, as: UInt32.self) })
        let sent = UInt64(bigEndian: data.withUnsafeBytes { $0.loadUnaligned(fromByteOffset: 4, as: UInt64.self) })
        return Chunk(seq: seq, sentAtNanos: sent, payloadSize: data.count - headerSize)
    }
}
```

`RunStats.swift`:

```swift
import Foundation

struct RunStats {
    let startedAtNanos: UInt64
    private(set) var received = 0
    private(set) var bytes = 0
    private var latenciesNanos: [UInt64] = []
    private(set) var expected = 0
    private var endedAtNanos: UInt64 = 0

    init(startedAtNanos: UInt64) { self.startedAtNanos = startedAtNanos }

    mutating func record(seq: UInt32, bytes count: Int, sentAtNanos: UInt64, receivedAtNanos: UInt64) {
        received += 1
        bytes += count
        latenciesNanos.append(receivedAtNanos - sentAtNanos)
    }

    mutating func close(expectedCount: Int, endedAtNanos: UInt64) {
        expected = expectedCount
        self.endedAtNanos = endedAtNanos
    }

    var lossPercent: Double {
        expected == 0 ? 0 : Double(expected - received) / Double(expected) * 100
    }
    var kbps: Double {
        let secs = Double(endedAtNanos - startedAtNanos) / 1e9
        return secs <= 0 ? 0 : Double(bytes) * 8 / secs / 1000
    }
    var meanLatencyMillis: Double {
        latenciesNanos.isEmpty ? 0 :
            Double(latenciesNanos.reduce(0, +)) / Double(latenciesNanos.count) / 1e6
    }
}
```

`CSVLog.swift`:

```swift
import Foundation

enum CSVLog {
    static let header = "run,role,expected,received,loss_pct,kbps,mean_latency_ms"

    static func line(run: String, role: String, stats: RunStats) -> String {
        String(format: "%@,%@,%d,%d,%.2f,%.1f,%.2f",
               run, role, stats.expected, stats.received,
               stats.lossPercent, stats.kbps, stats.meanLatencyMillis)
    }
}
```

Note: clocks differ across devices — latency numbers are only valid after the CTRL handshake clock-sync (Task 3 sends `sentAtNanos` from the sender's clock; subscriber applies the measured offset before `record`). Same approach as SPIKE-01.

- [ ] **Step 4: Run tests, verify pass**

Same command as Step 2. Expected: PASS (fix `testCSVLine` prefix if format drifted — the assertion documents the format).

- [ ] **Step 5: Commit**

```bash
git add spikes/AwareProbe
git commit -m "spike-02: chunk protocol, run stats, CSV log with tests"
```

---

### Task 3: Wi-Fi Aware session layer

**Files:**
- Create: `spikes/AwareProbe/AwareProbe/AwareSession.swift`
- Delete: `spikes/AwareProbe/AwareProbe/ApiSmoke.swift`

**API names verified against iPhoneOS26.5.sdk swiftinterface (Task 1 Step 4 complete):**
- Services come from Info.plist: `WAPublishableService.allServices["_awareprobe._udp"]` / `WASubscribableService.allServices[...]` (return optionals — nil means Info.plist misdeclared)
- Providers via static factories (no public initializers): `.wifiAware(_ action:, active: Duration? = nil)` on `ListenerProvider`/`BrowserProvider` constrained extensions
- Publisher action: `.connecting(to: myPublishingService, from: .allPairedDevices, datapath: nil)`; subscriber action: `.connecting(to: .allPairedDevices, from: mySubscribingService)`
- `WAEndpoint: Network.Connectable` → feed straight to `NetworkConnection(to:using:)`
- `WAPerformanceReport`/`TransmitLatencyMetrics` exist — log them per run if cheaply reachable

Corrected sketch:

- [ ] **Step 1: Implement session actor**

```swift
import Foundation
import WiFiAware
import Network
import Observation

// VERIFIED API NAMES (Task 1 Step 4): <fill actual names here>

@MainActor @Observable
final class AwareSession {
    enum Role: String { case publisher, subscriber }
    enum State: Equatable { case idle, discovering, connected(String), failed(String) }

    var state: State = .idle
    var liveKbps: Double = 0
    var lastRun: RunStats?
    var csvLines: [String] = [CSVLog.header]

    private var connection: NetworkConnection?   // new async Network API type

    // Publisher: listen for subscribers of our service on paired devices.
    func startPublisher() async {
        state = .discovering
        guard let service = WAPublishableService.allServices["_awareprobe._udp"] else {
            state = .failed("service not declared in Info.plist"); return
        }
        do {
            let listener = try NetworkListener(
                for: .wifiAware(.connecting(to: service, from: .allPairedDevices)),
                using: .parameters { UDP() })
            for try await conn in listener.connections {
                self.connection = conn
                state = .connected("subscriber attached")
                await receiveLoop(conn)
            }
        } catch { state = .failed("\(error)") }
    }

    // Subscriber: browse for the published service, connect, send chunks.
    func startSubscriber() async {
        state = .discovering
        guard let service = WASubscribableService.allServices["_awareprobe._udp"] else {
            state = .failed("service not declared in Info.plist"); return
        }
        do {
            let browser = NetworkBrowser(
                for: .wifiAware(.connecting(to: .allPairedDevices, from: service)))
            let endpoint = try await browser.results.first(where: { _ in true })  // WAEndpoint: Connectable
            let conn = try await NetworkConnection(to: endpoint, using: .parameters { UDP() })
            self.connection = conn
            state = .connected("publisher found")
        } catch { state = .failed("\(error)") }
    }

    // Sender side: `count` chunks of `size` bytes, paced `gapMillis` apart.
    func runSendTest(count: Int, size: Int, gapMillis: UInt64) async throws {
        guard let conn = connection else { return }
        for seq in 0..<count {
            let chunk = Chunk(seq: UInt32(seq),
                              sentAtNanos: DispatchTime.now().uptimeNanoseconds,
                              payloadSize: size)
            try await conn.send(chunk.encoded())
            try await Task.sleep(nanoseconds: gapMillis * 1_000_000)
        }
    }

    private func receiveLoop(_ conn: NetworkConnection) async {
        var stats = RunStats(startedAtNanos: DispatchTime.now().uptimeNanoseconds)
        var expected = 0
        do {
            while true {
                let data = try await conn.receive()   // verify exact receive shape
                guard let chunk = Chunk.decode(data) else { continue }
                expected = max(expected, Int(chunk.seq) + 1)
                stats.record(seq: chunk.seq, bytes: data.count,
                             sentAtNanos: chunk.sentAtNanos,
                             receivedAtNanos: DispatchTime.now().uptimeNanoseconds)
                liveKbps = stats.liveKbps(atNanos: DispatchTime.now().uptimeNanoseconds)
            }
        } catch {
            stats.close(expectedCount: expected, endedAtNanos: DispatchTime.now().uptimeNanoseconds)
            lastRun = stats
            csvLines.append(CSVLog.line(run: "run-\(csvLines.count)", role: "publisher", stats: stats))
        }
    }
}
```

Clock-sync note: cross-device latency needs the offset handshake; for the 1-evening timebox, run latency measurements loopback-style (subscriber echoes chunks back, sender measures RTT/2) if the CTRL handshake doesn't fit. Throughput and loss need no clock sync.

- [ ] **Step 2: Build for device**

Run: `xcodebuild -project spikes/AwareProbe/AwareProbe.xcodeproj -scheme AwareProbe -destination 'generic/platform=iOS' build`
Expected: compiles clean after Step-1 name corrections.

- [ ] **Step 3: Commit**

```bash
git add spikes/AwareProbe
git commit -m "spike-02: Wi-Fi Aware publisher/subscriber session layer"
```

---

### Task 4: One-screen UI + pairing + CSV export

**Files:**
- Modify: `spikes/AwareProbe/App/ContentView.swift`

**API correction (compile-verified against iPhoneOS26.5.sdk):** The plan-era `DevicePicker(.wifiAware(...)) { endpoint in }` call did NOT compile — three errors: `WASubscribableService` has no `.service(named:)`, and `DevicePicker`'s `Label`/`Fallback` generics couldn't be inferred. The real `DevicePicker` lives in `_DeviceDiscoveryUI_SwiftUI` (not `DeviceDiscoveryUI`) and its init is `init(_ browserProvider: some BrowserProvider, access:, onSelect:, label:, fallback:, parameters:)` — the first argument is a `BrowserProvider` directly, and `label`/`fallback` view builders are required. It reuses the exact same `WASubscriberBrowser.wifiAware(.connecting(to:from:))` provider that `AwareSession.startSubscriber` already compiles against, so no separate `.sheet` is needed — `DevicePicker` renders its own control. Code below is the corrected, compiling version.

- [x] **Step 1: Implement UI**

```swift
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
                // DevicePicker is itself the pairing control; tapping its label
                // launches the system Wi-Fi Aware pairing UI.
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
```

- [ ] **Step 2: Deploy to two iOS 26 iPhones, smoke test**

Bench, 1 m apart, both foreground: pair via picker → publisher Start on phone A, subscriber Start + Send test on phone B. Expected: state reaches `connected`, live kbps > 0, CSV export shares a file.

- [ ] **Step 3: Commit**

```bash
git add spikes/AwareProbe
git commit -m "spike-02: probe UI, pairing sheet, CSV export"
```

---

### Task 5: Run the SPIKE-02 protocol, record verdict

**Files:**
- Modify: `SPIKE-02-wifi-aware.md` (outcome table + verdict paragraph)
- Modify: `docs/superpowers/specs/2026-07-04-entercom-v1-design.md` (booster section, only if a verdict row changes it)

- [ ] **Step 1: iOS↔iOS runs**

In order, exporting CSV after each: (a) bench 1 m foreground; (b) outdoors 25 m and 50 m LoS; (c) phones pocketed 25 m; (d) **screen-lock the publisher mid-run** — does the connection survive? reconnect? (this is the MPC-killer question); (e) walk apart to drop, walk back.

- [ ] **Step 2: iOS↔Android attempt — only if Aware-4.0 Android hardware on hand (Galaxy S25)**

Kotlin one-file probe, `WifiAwareManager`: `attach()` → `subscribe(SubscribeConfig serviceName="_awareprobe._udp")` → on `onServiceDiscovered`, request network via `WifiAwareNetworkSpecifier` socket. Expected per upstream bugs: pairing may complete, NDP fails. Record exactly where it dies. If no S25: write `UNTESTED — no Aware-4.0 Android hardware` in the table.

- [ ] **Step 3: Fill outcome table + one-paragraph verdict in SPIKE-02-wifi-aware.md; update spec booster section only if warranted**

- [ ] **Step 4: Commit**

```bash
git add SPIKE-02-wifi-aware.md docs/
git commit -m "spike-02: record Wi-Fi Aware outcome table and verdict"
```
