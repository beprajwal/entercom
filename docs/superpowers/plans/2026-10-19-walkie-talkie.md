# Walkie-Talkie Slice Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An iPhone and a Mac exchange hold-to-talk Opus voice clips and TTS presets over a swappable transport (BLE or MultipeerConnectivity, chosen in-app), per `docs/superpowers/specs/2026-10-19-walkie-talkie-design.md`.

**Architecture:** One SwiftPM package `EntercomKit` with four library targets — `EntercomCore` (wire format, transport protocol, loopback, Messenger; Foundation only), `EntercomBLE`, `EntercomMPC`, `EntercomVoice` — each radio/audio target depending only on Core. One xcodegen project with two app targets (`Entercom` iOS, `EntercomMac` macOS) sharing every source file in `App/`.

**Tech Stack:** Swift 6 (strict concurrency), SwiftPM, Swift Testing, xcodegen 2.45, CoreBluetooth, MultipeerConnectivity, AVFoundation/AudioToolbox Opus, AVSpeechSynthesizer, SwiftUI.

**Pre-verified:** every code block below was compiled and its tests run on 2026-10-19 (Xcode 26.6, Swift 6.3.3): 40 tests green three runs in a row, package builds for iOS, both app targets build. Copy code exactly.

**Working environment (every task):**
- Repo root: `/Users/prajwalrajbasnet/projects/mine/entercom`, branch `walkie-talkie` (create it from `main` before Task 1: `git switch -c walkie-talkie`).
- Prefix every `swift`/`xcodebuild` command with `DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer`.
- Package tests: `cd Entercom/Packages/EntercomKit && swift test` (Swift Testing; works with full Xcode).
- iPhone builds must name the device, or provisioning fails with "Your team has no devices": `-destination 'platform=iOS,id=00008120-001824A63AF3C01E' -allowProvisioningUpdates`. `devicectl` uses a different ID: `9705445C-ACC2-5AF4-9593-BF3342EDF640`. Free signing team `GY9DN5AY64`. The phone must be unlocked to launch apps.
- Swift 6 gotchas already solved in the code below — keep them: `#expect` cannot wrap a mutating call (bind the result first); `NSLock.lock()` is unavailable in `async` functions (use `withLock`); `CBUUID`/`UserDefaults` statics need `nonisolated(unsafe)` or a computed property; `AVAudioConverter` input blocks need a `@unchecked Sendable` feeder class instead of captured `var`s.

**Spec refinements made while verifying:** the four "packages" in the spec's tree are four targets of one package (same dependency rules, enforced by target dependencies); the PTT countdown "ring" is a draining bar plus LCD clock, because the Field Radio language forbids rounded forms. Task 1 updates the spec to match.

## File map

```
Entercom/
├── .gitignore
├── project.yml                         xcodegen: Entercom (iOS) + EntercomMac (macOS)
├── Entercom.xcodeproj/                 generated, committed (spike convention)
├── Config/                             generated Info plists + Mac entitlements, committed
├── App/                                shared by both app targets
│   ├── EntercomApp.swift               @main, RootView, PermissionNotice
│   ├── AppModel.swift                  transport/Messenger/voice wiring, PTT, LCD lines
│   ├── Settings.swift                  TransportKind, persisted nodeId/name/transport
│   ├── Theme.swift                     Field Radio tokens, Chamfer, PlateButtonStyle
│   ├── RideView.swift                  roster, traffic LCD, preset grid, PTT plate
│   ├── SettingsSheet.swift             call sign + BLE/MPC switch
│   └── Fonts/                          Chakra Petch SemiBold/Bold, Fragment Mono (OFL)
└── Packages/EntercomKit/
    ├── .gitignore
    ├── Package.swift
    ├── Sources/EntercomCore/           Bytes, Envelope, Payloads, DedupCache, Transport, LoopbackTransport, Messenger
    ├── Sources/EntercomBLE/            Chunker, BLETransport
    ├── Sources/EntercomMPC/            MPCTransport
    ├── Sources/EntercomVoice/          OpusCodec, PlaybackQueue, VoiceRecorder, SystemAudioOutput
    └── Tests/{EntercomCoreTests,EntercomBLETests,EntercomVoiceTests}/
```

---

### Task 1: Package skeleton + Opus codec, verified on Mac and iPhone

Opus encoding is the slice's biggest platform assumption, so it is proven first, on both platforms.

**Files:**
- Create: `Entercom/Packages/EntercomKit/Package.swift`
- Create: `Entercom/Packages/EntercomKit/.gitignore`
- Create: `Entercom/Packages/EntercomKit/Sources/{EntercomCore,EntercomBLE,EntercomMPC}/Placeholder.swift` (removed in Tasks 2, 6, 8)
- Create: `Entercom/Packages/EntercomKit/Tests/{EntercomCoreTests,EntercomBLETests}/Placeholder.swift` (removed in Tasks 2, 6)
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomVoice/OpusCodec.swift`
- Test: `Entercom/Packages/EntercomKit/Tests/EntercomVoiceTests/OpusCodecTests.swift`
- Modify: `docs/superpowers/specs/2026-10-19-walkie-talkie-design.md` (two refinements)

- [ ] **Step 1: Create the package manifest**

`Entercom/Packages/EntercomKit/Package.swift`:

```swift
// swift-tools-version: 6.0
import PackageDescription

// EntercomKit — walkie-talkie slice libraries.
// Dependency direction is enforced by target dependencies:
// EntercomBLE / EntercomMPC / EntercomVoice → EntercomCore. Core imports
// Foundation only (no CoreBluetooth, MultipeerConnectivity or AVFoundation).
let package = Package(
    name: "EntercomKit",
    platforms: [.macOS(.v14), .iOS(.v17)],
    products: [
        .library(name: "EntercomCore", targets: ["EntercomCore"]),
        .library(name: "EntercomBLE", targets: ["EntercomBLE"]),
        .library(name: "EntercomMPC", targets: ["EntercomMPC"]),
        .library(name: "EntercomVoice", targets: ["EntercomVoice"]),
    ],
    targets: [
        .target(name: "EntercomCore"),
        .target(name: "EntercomBLE", dependencies: ["EntercomCore"]),
        .target(name: "EntercomMPC", dependencies: ["EntercomCore"]),
        .target(name: "EntercomVoice", dependencies: ["EntercomCore"]),
        .testTarget(name: "EntercomCoreTests", dependencies: ["EntercomCore"]),
        .testTarget(name: "EntercomBLETests", dependencies: ["EntercomBLE"]),
        .testTarget(name: "EntercomVoiceTests", dependencies: ["EntercomVoice"]),
    ]
)
```

`Entercom/Packages/EntercomKit/.gitignore`:

```
.build/
.swiftpm/
```

- [ ] **Step 2: Create placeholders so every declared target has a source file**

```bash
cd Entercom/Packages/EntercomKit
for t in EntercomCore EntercomBLE EntercomMPC; do mkdir -p Sources/$t; echo "// Placeholder: replaced by real sources in a later task." > Sources/$t/Placeholder.swift; done
for t in EntercomCoreTests EntercomBLETests; do mkdir -p Tests/$t; echo "import Testing" > Tests/$t/Placeholder.swift; done
mkdir -p Sources/EntercomVoice Tests/EntercomVoiceTests
```

- [ ] **Step 3: Write the failing test**

`Entercom/Packages/EntercomKit/Tests/EntercomVoiceTests/OpusCodecTests.swift`:

```swift
import Foundation
import Testing
@testable import EntercomVoice

@Suite struct OpusCodecTests {
    /// 1 s of a 300 Hz tone at amplitude 0.3 (RMS ≈ 0.21).
    static let tone: [Float] = (0..<16_000).map { i in
        0.3 * sin(Float(i) * 2 * .pi * 300 / 16_000)
    }

    static func rms(_ s: [Float]) -> Float {
        (s.reduce(0) { $0 + $1 * $1 } / Float(max(s.count, 1))).squareRoot()
    }

    @Test func encodesAtRoughlyTargetBitrate() throws {
        let packets = try OpusCodec.encode(Self.tone)
        let bytes = packets.reduce(0) { $0 + $1.count }
        // 20 ms packets → ~50 per second; 8 kbps → ~1,000 bytes per second.
        #expect((45...60).contains(packets.count))
        #expect((600...1_600).contains(bytes))
    }

    @Test func roundTripPreservesLengthAndEnergy() throws {
        let decoded = try OpusCodec.decode(try OpusCodec.encode(Self.tone))
        // Codec priming/padding adds or trims a little; within one packet-ish.
        #expect(abs(decoded.count - Self.tone.count) <= 1_000)
        let ratio = Self.rms(decoded) / Self.rms(Self.tone)
        #expect((0.5...1.5).contains(ratio))
    }

    @Test func emptyInputIsEmptyOutput() throws {
        #expect(try OpusCodec.encode([]).isEmpty)
        #expect(try OpusCodec.decode([]).isEmpty)
    }
}
```

- [ ] **Step 4: Run it to verify it fails**

Run: `cd Entercom/Packages/EntercomKit && swift test --filter OpusCodecTests`
Expected: compile error — `cannot find 'OpusCodec' in scope`.

- [ ] **Step 5: Implement**

`Entercom/Packages/EntercomKit/Sources/EntercomVoice/OpusCodec.swift`:

```swift
@preconcurrency import AVFoundation
import Foundation

/// Opus 16 kHz mono via Apple's built-in AudioToolbox codec (no third-party
/// dependency). Whole-clip encode/decode: PTT audio is collected while the
/// button is held and encoded once on release, so there is no streaming
/// state to carry between calls.
///
/// Packets are 20 ms (320 frames). Each Opus packet is variable-size, which
/// is why `VoiceClip` stores a length per packet.
public enum OpusCodec {
    public static let sampleRate: Double = 16_000
    public static let frameMs: UInt8 = 20
    public static let framesPerPacket: UInt32 = 320
    public static let defaultBitRate = 8_000

    public enum CodecError: Error, Equatable {
        case converterUnavailable
        case conversionFailed(String)
    }

    /// Float32, 16 kHz, mono, non-interleaved — the PCM shape on both sides.
    public static let pcmFormat = AVAudioFormat(
        commonFormat: .pcmFormatFloat32, sampleRate: sampleRate, channels: 1, interleaved: false
    )!

    static func opusFormat() -> AVAudioFormat {
        var desc = AudioStreamBasicDescription(
            mSampleRate: sampleRate, mFormatID: kAudioFormatOpus, mFormatFlags: 0,
            mBytesPerPacket: 0, mFramesPerPacket: framesPerPacket, mBytesPerFrame: 0,
            mChannelsPerFrame: 1, mBitsPerChannel: 0, mReserved: 0
        )
        return AVAudioFormat(streamDescription: &desc)!
    }

    /// Encodes mono 16 kHz samples into Opus packets.
    public static func encode(_ samples: [Float], bitRate: Int = defaultBitRate) throws -> [Data] {
        guard !samples.isEmpty else { return [] }
        let opus = opusFormat()
        guard let converter = AVAudioConverter(from: pcmFormat, to: opus) else {
            throw CodecError.converterUnavailable
        }
        converter.bitRate = bitRate

        let pcm = AVAudioPCMBuffer(pcmFormat: pcmFormat, frameCapacity: AVAudioFrameCount(samples.count))!
        pcm.frameLength = AVAudioFrameCount(samples.count)
        samples.withUnsafeBufferPointer { src in
            pcm.floatChannelData![0].update(from: src.baseAddress!, count: samples.count)
        }

        var packets: [Data] = []
        let feed = InputFeed(buffers: [pcm])
        while true {
            let out = AVAudioCompressedBuffer(
                format: opus, packetCapacity: 32, maximumPacketSize: converter.maximumOutputPacketSize
            )
            var error: NSError?
            let status = converter.convert(to: out, error: &error) { _, inputStatus in
                feed.next(inputStatus)
            }
            if status == .error {
                throw CodecError.conversionFailed(error?.localizedDescription ?? "encode")
            }
            packets.append(contentsOf: split(out))
            if status == .endOfStream { break }
        }
        return packets
    }

    /// Decodes Opus packets back to mono 16 kHz samples.
    public static func decode(_ packets: [Data]) throws -> [Float] {
        guard !packets.isEmpty else { return [] }
        let opus = opusFormat()
        guard let converter = AVAudioConverter(from: opus, to: pcmFormat) else {
            throw CodecError.converterUnavailable
        }

        var samples: [Float] = []
        let feed = InputFeed(buffers: packets.map { compressedBuffer($0, format: opus) })
        while true {
            let out = AVAudioPCMBuffer(pcmFormat: pcmFormat, frameCapacity: 4_096)!
            var error: NSError?
            let status = converter.convert(to: out, error: &error) { _, inputStatus in
                feed.next(inputStatus)
            }
            if status == .error {
                throw CodecError.conversionFailed(error?.localizedDescription ?? "decode")
            }
            if out.frameLength > 0 {
                samples.append(contentsOf: UnsafeBufferPointer(
                    start: out.floatChannelData![0], count: Int(out.frameLength)
                ))
            }
            if status == .endOfStream || (out.frameLength == 0 && feed.isDrained) { break }
        }
        return samples
    }

    /// Splits a multi-packet compressed buffer into one `Data` per packet.
    private static func split(_ buffer: AVAudioCompressedBuffer) -> [Data] {
        guard buffer.packetCount > 0, let descs = buffer.packetDescriptions else { return [] }
        let base = buffer.data.assumingMemoryBound(to: UInt8.self)
        return (0..<Int(buffer.packetCount)).map { i in
            let d = descs[i]
            return Data(bytes: base + Int(d.mStartOffset), count: Int(d.mDataByteSize))
        }
    }

    private static func compressedBuffer(_ packet: Data, format: AVAudioFormat) -> AVAudioCompressedBuffer {
        let buffer = AVAudioCompressedBuffer(format: format, packetCapacity: 1, maximumPacketSize: max(packet.count, 1))
        packet.withUnsafeBytes { raw in
            if let src = raw.baseAddress {
                buffer.data.copyMemory(from: src, byteCount: packet.count)
            }
        }
        buffer.byteLength = UInt32(packet.count)
        buffer.packetCount = 1
        buffer.packetDescriptions![0] = AudioStreamPacketDescription(
            mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(packet.count)
        )
        return buffer
    }
}

/// Hands a fixed list of buffers to `AVAudioConverter`'s input block one at
/// a time, then reports end-of-stream. The converter calls the block
/// synchronously inside `convert(to:error:withInputFrom:)`, on the calling
/// thread, so this is never touched concurrently — `@unchecked Sendable`
/// only satisfies the block's `@Sendable` signature.
private final class InputFeed: @unchecked Sendable {
    private let buffers: [AVAudioBuffer]
    private var index = 0

    init(buffers: [AVAudioBuffer]) { self.buffers = buffers }

    var isDrained: Bool { index >= buffers.count }

    func next(_ status: UnsafeMutablePointer<AVAudioConverterInputStatus>) -> AVAudioBuffer? {
        guard index < buffers.count else {
            status.pointee = .endOfStream
            return nil
        }
        status.pointee = .haveData
        defer { index += 1 }
        return buffers[index]
    }
}
```

- [ ] **Step 6: Run to verify it passes**

Run: `swift test --filter OpusCodecTests`
Expected: `✔ Test run with 3 tests in 1 suite passed`.

- [ ] **Step 7: Verify Opus on the iPhone (throwaway, not committed)**

SwiftPM tests can't run on a device ("Tool-hosted testing is unavailable on device destinations"), so build a tiny host app in the session scratch directory that runs the same round trip at launch:

```bash
W=$(mktemp -d)/OpusCheck && mkdir -p $W/App && cd $W
cat > project.yml <<EOF
name: OpusCheck
options:
  bundleIdPrefix: com.beprajwal
  deploymentTarget:
    iOS: "17.0"
packages:
  EntercomKit:
    path: /Users/prajwalrajbasnet/projects/mine/entercom/Entercom/Packages/EntercomKit
targets:
  OpusCheck:
    type: application
    platform: iOS
    sources: [App]
    dependencies:
      - package: EntercomKit
        product: EntercomVoice
    info:
      path: App/Info.plist
      properties:
        UILaunchScreen: {}
    settings:
      base:
        CODE_SIGN_STYLE: Automatic
        DEVELOPMENT_TEAM: GY9DN5AY64
        SWIFT_VERSION: "6.0"
        PRODUCT_BUNDLE_IDENTIFIER: com.beprajwal.opuscheck
EOF
cat > App/OpusCheckApp.swift <<'EOF'
import EntercomVoice
import SwiftUI

@main
struct OpusCheckApp: App {
    @State private var result = OpusCheckApp.run()
    var body: some Scene { WindowGroup { Text(result).padding() } }

    static func run() -> String {
        let tone: [Float] = (0..<16_000).map { 0.3 * sin(Float($0) * 2 * .pi * 300 / 16_000) }
        do {
            let packets = try OpusCodec.encode(tone)
            let decoded = try OpusCodec.decode(packets)
            let bytes = packets.reduce(0) { $0 + $1.count }
            let rms = (decoded.reduce(0) { $0 + $1 * $1 } / Float(max(decoded.count, 1))).squareRoot()
            let line = "OPUSCHECK OK packets=\(packets.count) bytes=\(bytes) decoded=\(decoded.count) rms=\(rms)"
            print(line); return line
        } catch {
            let line = "OPUSCHECK FAIL \(error)"
            print(line); return line
        }
    }
}
EOF
xcodegen generate -q
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer xcodebuild -project OpusCheck.xcodeproj -scheme OpusCheck \
  -destination 'platform=iOS,id=00008120-001824A63AF3C01E' -derivedDataPath build -allowProvisioningUpdates build
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer xcrun devicectl device install app \
  --device 9705445C-ACC2-5AF4-9593-BF3342EDF640 build/Build/Products/Debug-iphoneos/OpusCheck.app
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer xcrun devicectl device process launch --console \
  --terminate-existing --device 9705445C-ACC2-5AF4-9593-BF3342EDF640 com.beprajwal.opuscheck
```

Expected console line (Ctrl-C after it prints): `OPUSCHECK OK packets=51 bytes=1045 decoded=16280 rms=0.2147…` — exactly what the 14 Pro Max printed during planning on 2026-10-19 (macOS gives the same numbers).
If it prints `OPUSCHECK FAIL` or `converterUnavailable`: **stop and report** — the spec's Codec2 fallback becomes necessary and the plan must be revised.
If launch fails with "could not be unlocked": ask the user to unlock the phone and retry.

- [ ] **Step 8: Update the spec's two refinements**

In `docs/superpowers/specs/2026-10-19-walkie-talkie-design.md`:
- Under `## 1. Architecture`, after the dependency sentence, add: `The four modules are library targets of one SwiftPM package, \`Entercom/Packages/EntercomKit\`; target dependencies enforce the direction.`
- In `### Ride screen`, replace `while held, a ring counts down the 10 s cap.` with `while held, the plate turns signal orange ("ON AIR") and a bar drains over the 10 s cap beside an LCD clock (no rounded forms, per Field Radio).`

- [ ] **Step 9: Commit**

```bash
git add Entercom/Packages/EntercomKit docs/superpowers/specs/2026-10-19-walkie-talkie-design.md
git commit -m "walkie-talkie: EntercomKit skeleton + Opus codec (verified on iPhone)"
```

---

### Task 2: Wire envelope (Core)

**Files:**
- Delete: `Entercom/Packages/EntercomKit/Sources/EntercomCore/Placeholder.swift`, `Entercom/Packages/EntercomKit/Tests/EntercomCoreTests/Placeholder.swift`
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomCore/Bytes.swift`
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomCore/Envelope.swift`
- Test: `Entercom/Packages/EntercomKit/Tests/EntercomCoreTests/EnvelopeTests.swift`

The golden fixture's CRC bytes (`0x2A, 0xB8`) were computed independently in Python, not by this code; do not "fix" the fixture to match a failing implementation.

- [ ] **Step 1: Write the failing test** (and delete both Core placeholders)

`Entercom/Packages/EntercomKit/Tests/EntercomCoreTests/EnvelopeTests.swift`:

```swift
import Foundation
import Testing
@testable import EntercomCore

@Suite struct EnvelopeTests {
    static let sample = Envelope(
        type: .preset, ttl: 1, flags: 0,
        msgId: 0x0102_0304_0506_0708,
        senderId: NodeID(0x1112_1314_1516_1718),
        timestampMillis: 0x0000_018B_2C3D_4E5F,
        payload: Data([0x02])
    )

    /// Golden bytes for `sample`. This fixture is the wire contract: a future
    /// Kotlin implementation must produce exactly these bytes.
    static let golden: [UInt8] = [
        0x01, 0x02, 0x01, 0x00,                         // version, type, ttl, flags
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, // msgId
        0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, // senderId
        0x00, 0x00, 0x01, 0x8B, 0x2C, 0x3D, 0x4E, 0x5F, // timestamp
        0x00, 0x01,                                     // payloadLen
        0x2A, 0xB8,                                     // CRC-16 over bytes 0–29
        0x02,                                           // payload
    ]

    @Test func crcCheckValue() {
        #expect(CRC16.ccittFalse(Array("123456789".utf8)) == 0x29B1)
    }

    @Test func encodesGoldenBytes() throws {
        #expect([UInt8](try Self.sample.encoded()) == Self.golden)
    }

    @Test func decodesGoldenBytes() throws {
        #expect(try Envelope.decode(Data(Self.golden)) == Self.sample)
    }

    @Test func roundTripsLargePayload() throws {
        var e = Self.sample
        e.type = .voiceClip
        e.payload = Data((0..<10_000).map { UInt8($0 & 0xFF) })
        #expect(try Envelope.decode(try e.encoded()) == e)
    }

    @Test func rejectsTooShort() {
        #expect(throws: Envelope.DecodeError.tooShort) { try Envelope.decode(Data(Self.golden.prefix(31))) }
    }

    @Test func rejectsCorruptHeader() {
        var bytes = Self.golden
        bytes[5] ^= 0xFF
        #expect(throws: Envelope.DecodeError.badCRC) { try Envelope.decode(Data(bytes)) }
    }

    @Test func rejectsUnknownVersionAndType() throws {
        var v2 = Self.golden
        v2[0] = 2
        Self.fixCRC(&v2)
        #expect(throws: Envelope.DecodeError.unsupportedVersion(2)) { try Envelope.decode(Data(v2)) }

        var t9 = Self.golden
        t9[1] = 9
        Self.fixCRC(&t9)
        #expect(throws: Envelope.DecodeError.unknownType(9)) { try Envelope.decode(Data(t9)) }
    }

    @Test func rejectsLengthMismatch() {
        #expect(throws: Envelope.DecodeError.lengthMismatch) { try Envelope.decode(Data(Self.golden + [0xAA])) }
        #expect(throws: Envelope.DecodeError.lengthMismatch) { try Envelope.decode(Data(Self.golden.dropLast())) }
    }

    @Test func rejectsOversizePayload() {
        var e = Self.sample
        e.payload = Data(count: Envelope.maxPayload + 1)
        #expect(throws: Envelope.EncodeError.payloadTooLarge(Envelope.maxPayload + 1)) { try e.encoded() }
    }

    /// Recomputes the header CRC after a deliberate field edit, so a test can
    /// reach the version/type checks that sit behind the CRC check.
    static func fixCRC(_ bytes: inout [UInt8]) {
        let crc = CRC16.ccittFalse(bytes[0..<30])
        bytes[30] = UInt8(crc >> 8)
        bytes[31] = UInt8(crc & 0xFF)
    }
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `swift test --filter EnvelopeTests`
Expected: compile errors — `cannot find 'Envelope'`, `cannot find 'CRC16'`.

- [ ] **Step 3: Implement byte helpers and CRC**

`Entercom/Packages/EntercomKit/Sources/EntercomCore/Bytes.swift`:

```swift
import Foundation

/// Big-endian append helpers for building wire formats.
struct ByteWriter {
    private(set) var data = Data()

    mutating func u8(_ v: UInt8) { data.append(v) }
    mutating func u16(_ v: UInt16) { withUnsafeBytes(of: v.bigEndian) { data.append(contentsOf: $0) } }
    mutating func u64(_ v: UInt64) { withUnsafeBytes(of: v.bigEndian) { data.append(contentsOf: $0) } }
    mutating func bytes(_ d: Data) { data.append(d) }
}

/// Big-endian cursor over a byte buffer. Every read returns nil on underrun
/// instead of trapping, so malformed frames from the radio are rejected,
/// never crash the app.
struct ByteReader {
    private let bytes: [UInt8]
    private(set) var offset = 0

    init(_ data: Data) { bytes = [UInt8](data) }

    var remaining: Int { bytes.count - offset }

    mutating func u8() -> UInt8? {
        guard remaining >= 1 else { return nil }
        defer { offset += 1 }
        return bytes[offset]
    }

    mutating func u16() -> UInt16? {
        guard remaining >= 2 else { return nil }
        defer { offset += 2 }
        return UInt16(bytes[offset]) << 8 | UInt16(bytes[offset + 1])
    }

    mutating func u64() -> UInt64? {
        guard remaining >= 8 else { return nil }
        defer { offset += 8 }
        return bytes[offset..<offset + 8].reduce(0) { $0 << 8 | UInt64($1) }
    }

    mutating func bytes(_ count: Int) -> Data? {
        guard count >= 0, remaining >= count else { return nil }
        defer { offset += count }
        return Data(bytes[offset..<offset + count])
    }
}

/// CRC-16/CCITT-FALSE: poly 0x1021, init 0xFFFF, no reflection, no final XOR.
/// Check value for ASCII "123456789" is 0x29B1.
enum CRC16 {
    static func ccittFalse<C: Collection>(_ bytes: C) -> UInt16 where C.Element == UInt8 {
        var crc: UInt16 = 0xFFFF
        for byte in bytes {
            crc ^= UInt16(byte) << 8
            for _ in 0..<8 {
                crc = crc & 0x8000 != 0 ? (crc << 1) ^ 0x1021 : crc << 1
            }
        }
        return crc
    }
}
```

- [ ] **Step 4: Implement the envelope**

`Entercom/Packages/EntercomKit/Sources/EntercomCore/Envelope.swift`:

```swift
import Foundation

/// Random 64-bit device identity, generated once per install and persisted.
public struct NodeID: Hashable, Sendable, Comparable, CustomStringConvertible {
    public let raw: UInt64

    public init(_ raw: UInt64) { self.raw = raw }

    public static func random() -> NodeID { NodeID(UInt64.random(in: 1...UInt64.max)) }

    public static func < (a: NodeID, b: NodeID) -> Bool { a.raw < b.raw }

    public var description: String { String(format: "%016llx", raw) }
}

public enum MessageType: UInt8, Sendable {
    case voiceClip = 1
    case preset = 2
    case hello = 3
}

/// Wire envelope: fixed 32-byte big-endian header + opaque payload.
///
/// | off | size | field       |
/// |-----|------|-------------|
/// | 0   | 1    | version (1) |
/// | 1   | 1    | type        |
/// | 2   | 1    | ttl         |
/// | 3   | 1    | flags (0)   |
/// | 4   | 8    | msgId       |
/// | 12  | 8    | senderId    |
/// | 20  | 8    | timestamp, ms since Unix epoch (display only) |
/// | 28  | 2    | payloadLen  |
/// | 30  | 2    | CRC-16/CCITT-FALSE over bytes 0–29 |
public struct Envelope: Equatable, Sendable {
    public static let version: UInt8 = 1
    public static let headerSize = 32
    public static let maxPayload = Int(UInt16.max)

    public enum DecodeError: Error, Equatable {
        case tooShort
        case badCRC
        case unsupportedVersion(UInt8)
        case unknownType(UInt8)
        case lengthMismatch
    }

    public enum EncodeError: Error, Equatable {
        case payloadTooLarge(Int)
    }

    public var type: MessageType
    public var ttl: UInt8
    public var flags: UInt8
    public var msgId: UInt64
    public var senderId: NodeID
    public var timestampMillis: UInt64
    public var payload: Data

    public init(
        type: MessageType, ttl: UInt8 = 1, flags: UInt8 = 0, msgId: UInt64,
        senderId: NodeID, timestampMillis: UInt64, payload: Data
    ) {
        self.type = type
        self.ttl = ttl
        self.flags = flags
        self.msgId = msgId
        self.senderId = senderId
        self.timestampMillis = timestampMillis
        self.payload = payload
    }

    public func encoded() throws -> Data {
        guard payload.count <= Self.maxPayload else { throw EncodeError.payloadTooLarge(payload.count) }
        var w = ByteWriter()
        w.u8(Self.version)
        w.u8(type.rawValue)
        w.u8(ttl)
        w.u8(flags)
        w.u64(msgId)
        w.u64(senderId.raw)
        w.u64(timestampMillis)
        w.u16(UInt16(payload.count))
        w.u16(CRC16.ccittFalse(w.data))
        w.bytes(payload)
        return w.data
    }

    public static func decode(_ data: Data) throws -> Envelope {
        guard data.count >= headerSize else { throw DecodeError.tooShort }
        let header = [UInt8](data.prefix(headerSize))
        let storedCRC = UInt16(header[30]) << 8 | UInt16(header[31])
        guard CRC16.ccittFalse(header[0..<30]) == storedCRC else { throw DecodeError.badCRC }

        var r = ByteReader(data)
        let version = r.u8()!
        guard version == Self.version else { throw DecodeError.unsupportedVersion(version) }
        let rawType = r.u8()!
        guard let type = MessageType(rawValue: rawType) else { throw DecodeError.unknownType(rawType) }
        let ttl = r.u8()!
        let flags = r.u8()!
        let msgId = r.u64()!
        let sender = r.u64()!
        let timestamp = r.u64()!
        let length = Int(r.u16()!)
        _ = r.u16() // CRC, already checked
        guard r.remaining == length, let payload = r.bytes(length) else { throw DecodeError.lengthMismatch }

        return Envelope(
            type: type, ttl: ttl, flags: flags, msgId: msgId, senderId: NodeID(sender),
            timestampMillis: timestamp, payload: payload
        )
    }
}
```

- [ ] **Step 5: Run to verify it passes**

Run: `swift test --filter EnvelopeTests`
Expected: `✔ Test run with 9 tests in 1 suite passed`.

- [ ] **Step 6: Commit**

```bash
git add -A Entercom/Packages/EntercomKit
git commit -m "walkie-talkie: 32-byte envelope with CRC-16 and golden fixture"
```

---

### Task 3: Payloads — preset, hello, voice clip (Core)

**Files:**
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomCore/Payloads.swift`
- Test: `Entercom/Packages/EntercomKit/Tests/EntercomCoreTests/PayloadTests.swift`

- [ ] **Step 1: Write the failing test**

`Entercom/Packages/EntercomKit/Tests/EntercomCoreTests/PayloadTests.swift`:

```swift
import Foundation
import Testing
@testable import EntercomCore

@Suite struct PayloadTests {
    @Test func presetRoundTripAndIds() throws {
        #expect(Preset.allCases.map(\.rawValue) == [1, 2, 3, 4, 5, 6])
        for preset in Preset.allCases {
            #expect(try Preset.decode(preset.payload) == preset)
        }
        #expect(Preset.allCases.filter(\.isUrgent) == [.hazard])
    }

    @Test func presetRejectsBadPayloads() {
        #expect(throws: PayloadError.unknownPreset(7)) { try Preset.decode(Data([7])) }
        #expect(throws: PayloadError.malformed) { try Preset.decode(Data()) }
        #expect(throws: PayloadError.malformed) { try Preset.decode(Data([1, 2])) }
    }

    @Test func helloRoundTrip() throws {
        #expect(try Hello.decode(Hello.payload(displayName: "Prajwal")) == "Prajwal")
    }

    @Test func helloTruncatesOnCharacterBoundary() throws {
        // 11 × "🚲" (4 bytes each) = 44 bytes → truncated to 8 bikes = 32 bytes.
        let payload = Hello.payload(displayName: String(repeating: "🚲", count: 11))
        #expect(payload.count == 32)
        #expect(try Hello.decode(payload) == String(repeating: "🚲", count: 8))
    }

    @Test func helloRejectsOversizeAndInvalidUTF8() {
        #expect(throws: PayloadError.tooLong) { try Hello.decode(Data(count: 33)) }
        #expect(throws: PayloadError.malformed) { try Hello.decode(Data([0xFF, 0xFE])) }
    }

    @Test func voiceClipRoundTrip() throws {
        let clip = VoiceClip(packets: [Data([1, 2, 3]), Data(), Data(repeating: 9, count: 40)])
        let bytes = try clip.encoded()
        // 4-byte clip header + (2+3) + (2+0) + (2+40)
        #expect(bytes.count == 4 + 5 + 2 + 42)
        #expect(try VoiceClip.decode(bytes) == clip)
        #expect(clip.durationSeconds == 0.06)
    }

    @Test func voiceClipRejectsTruncationAndTrailingBytes() throws {
        let bytes = try VoiceClip(packets: [Data([1, 2, 3])]).encoded()
        #expect(throws: PayloadError.malformed) { try VoiceClip.decode(bytes.dropLast()) }
        #expect(throws: PayloadError.malformed) { try VoiceClip.decode(bytes + Data([0])) }
        #expect(throws: PayloadError.malformed) { try VoiceClip.decode(Data([1])) }
    }
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `swift test --filter PayloadTests`
Expected: compile errors — `cannot find 'Preset'`, `'Hello'`, `'VoiceClip'`, `'PayloadError'`.

- [ ] **Step 3: Implement**

`Entercom/Packages/EntercomKit/Sources/EntercomCore/Payloads.swift`:

```swift
import Foundation

public enum PayloadError: Error, Equatable {
    case malformed
    case unknownPreset(UInt8)
    case tooLong
}

/// Preset payload: 1 byte. Text-only on the wire; the receiver speaks it.
public enum Preset: UInt8, CaseIterable, Sendable {
    case stopping = 1
    case hazard = 2
    case puncture = 3
    case regroup = 4
    case left = 5
    case right = 6

    /// Key label on the Ride screen.
    public var label: String {
        switch self {
        case .stopping: "STOPPING"
        case .hazard: "HAZARD"
        case .puncture: "PUNCTURE"
        case .regroup: "REGROUP"
        case .left: "LEFT"
        case .right: "RIGHT"
        }
    }

    /// What the receiver's TTS says.
    public var spokenText: String {
        switch self {
        case .stopping: "Stopping"
        case .hazard: "Hazard"
        case .puncture: "Puncture"
        case .regroup: "Regroup"
        case .left: "Turning left"
        case .right: "Turning right"
        }
    }

    /// Urgent presets preempt clip playback.
    public var isUrgent: Bool { self == .hazard }

    public var payload: Data { Data([rawValue]) }

    public static func decode(_ payload: Data) throws -> Preset {
        guard payload.count == 1, let byte = payload.first else { throw PayloadError.malformed }
        guard let preset = Preset(rawValue: byte) else { throw PayloadError.unknownPreset(byte) }
        return preset
    }
}

/// Hello payload: the sender's display name, UTF-8, at most 32 bytes.
public enum Hello {
    public static let maxNameBytes = 32

    /// Truncates on a character boundary so the result stays valid UTF-8.
    public static func payload(displayName: String) -> Data {
        var name = Substring(displayName)
        while name.utf8.count > maxNameBytes { name = name.dropLast() }
        return Data(name.utf8)
    }

    public static func decode(_ payload: Data) throws -> String {
        guard payload.count <= maxNameBytes else { throw PayloadError.tooLong }
        guard let name = String(data: payload, encoding: .utf8) else { throw PayloadError.malformed }
        return name
    }
}

/// Voice clip payload:
/// `codec`(1) · `frameMs`(1) · `packetCount`(2) · per packet `len`(2) + bytes.
public struct VoiceClip: Equatable, Sendable {
    public static let codecOpus16kMono: UInt8 = 1

    public var codec: UInt8
    public var frameMs: UInt8
    public var packets: [Data]

    public init(codec: UInt8 = VoiceClip.codecOpus16kMono, frameMs: UInt8 = 20, packets: [Data]) {
        self.codec = codec
        self.frameMs = frameMs
        self.packets = packets
    }

    /// Clip duration implied by packet count × packet length.
    public var durationSeconds: Double { Double(packets.count) * Double(frameMs) / 1000 }

    public func encoded() throws -> Data {
        guard packets.count <= Int(UInt16.max),
              packets.allSatisfy({ $0.count <= Int(UInt16.max) }) else { throw PayloadError.tooLong }
        var w = ByteWriter()
        w.u8(codec)
        w.u8(frameMs)
        w.u16(UInt16(packets.count))
        for packet in packets {
            w.u16(UInt16(packet.count))
            w.bytes(packet)
        }
        return w.data
    }

    public static func decode(_ payload: Data) throws -> VoiceClip {
        var r = ByteReader(payload)
        guard let codec = r.u8(), let frameMs = r.u8(), let count = r.u16() else { throw PayloadError.malformed }
        var packets: [Data] = []
        packets.reserveCapacity(Int(count))
        for _ in 0..<count {
            guard let len = r.u16(), let bytes = r.bytes(Int(len)) else { throw PayloadError.malformed }
            packets.append(bytes)
        }
        guard r.remaining == 0 else { throw PayloadError.malformed }
        return VoiceClip(codec: codec, frameMs: frameMs, packets: packets)
    }
}
```

- [ ] **Step 4: Run to verify it passes**

Run: `swift test --filter PayloadTests`
Expected: `✔ Test run with 7 tests in 1 suite passed`.

- [ ] **Step 5: Commit**

```bash
git add Entercom/Packages/EntercomKit
git commit -m "walkie-talkie: preset, hello and voice-clip payloads"
```

---

### Task 4: Dedup cache (Core)

**Files:**
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomCore/DedupCache.swift`
- Test: `Entercom/Packages/EntercomKit/Tests/EntercomCoreTests/DedupCacheTests.swift`

- [ ] **Step 1: Write the failing test**

`Entercom/Packages/EntercomKit/Tests/EntercomCoreTests/DedupCacheTests.swift`:

```swift
import Testing
@testable import EntercomCore

@Suite struct DedupCacheTests {
    // `#expect` can't wrap a mutating call, so each insert result is bound first.

    @Test func firstSeenThenDuplicate() {
        var cache = DedupCache()
        let first = cache.insertIfNew(42, now: 0)
        let again = cache.insertIfNew(42, now: 1)
        let other = cache.insertIfNew(43, now: 1)
        #expect(first)
        #expect(!again)
        #expect(other)
    }

    @Test func evictsOldestPastCapacity() {
        var cache = DedupCache(capacity: 3, maxAge: 1_000)
        let inserted = (1...4).map { cache.insertIfNew(UInt64($0), now: 0) }
        #expect(inserted == [true, true, true, true])
        #expect(cache.count == 3)
        let oneIsNewAgain = cache.insertIfNew(1, now: 0)    // 1 was evicted
        let fourRemembered = !cache.insertIfNew(4, now: 0)  // 4 is still there
        #expect(oneIsNewAgain)
        #expect(fourRemembered)
    }

    @Test func evictsByAge() {
        var cache = DedupCache(capacity: 500, maxAge: 900)
        let first = cache.insertIfNew(7, now: 0)
        let atMaxAge = cache.insertIfNew(7, now: 900)     // exactly maxAge: still a duplicate
        let pastMaxAge = cache.insertIfNew(7, now: 900.5) // older than maxAge: forgotten
        #expect(first)
        #expect(!atMaxAge)
        #expect(pastMaxAge)
    }
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `swift test --filter DedupCacheTests`
Expected: compile error — `cannot find 'DedupCache' in scope`.

- [ ] **Step 3: Implement**

`Entercom/Packages/EntercomKit/Sources/EntercomCore/DedupCache.swift`:

```swift
import Foundation

/// Remembers recently seen message IDs so a message arriving twice (over two
/// links, or re-sent by a transport) is handed up once. Bounded by count and
/// by age, whichever bites first. Time is injected (seconds on any monotonic
/// clock) so tests control it.
public struct DedupCache: Sendable {
    public let capacity: Int
    public let maxAge: TimeInterval

    private var seenAt: [UInt64: TimeInterval] = [:]
    private var order: [UInt64] = [] // insertion order, oldest first

    public init(capacity: Int = 500, maxAge: TimeInterval = 15 * 60) {
        self.capacity = capacity
        self.maxAge = maxAge
    }

    public var count: Int { seenAt.count }

    /// Returns true and records `id` if it hasn't been seen (within limits);
    /// returns false for a duplicate.
    public mutating func insertIfNew(_ id: UInt64, now: TimeInterval) -> Bool {
        evict(now: now)
        guard seenAt[id] == nil else { return false }
        seenAt[id] = now
        order.append(id)
        if order.count > capacity {
            seenAt[order.removeFirst()] = nil
        }
        return true
    }

    private mutating func evict(now: TimeInterval) {
        var drop = 0
        while drop < order.count, let t = seenAt[order[drop]], now - t > maxAge {
            seenAt[order[drop]] = nil
            drop += 1
        }
        if drop > 0 { order.removeFirst(drop) }
    }
}
```

- [ ] **Step 4: Run to verify it passes**

Run: `swift test --filter DedupCacheTests`
Expected: `✔ Test run with 3 tests in 1 suite passed`.

- [ ] **Step 5: Commit**

```bash
git add Entercom/Packages/EntercomKit
git commit -m "walkie-talkie: msgId dedup cache (500 entries / 15 min)"
```

---

### Task 5: Transport boundary, loopback transport, Messenger (Core)

**Files:**
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomCore/Transport.swift`
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomCore/LoopbackTransport.swift`
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomCore/Messenger.swift`
- Test: `Entercom/Packages/EntercomKit/Tests/EntercomCoreTests/MessengerTests.swift`

- [ ] **Step 1: Write the failing test**

`Entercom/Packages/EntercomKit/Tests/EntercomCoreTests/MessengerTests.swift`:

```swift
import Foundation
import Testing
@testable import EntercomCore

/// Records every event from a single-consumer stream so tests can wait for
/// a condition without racing the consumer.
actor EventRecorder<Event: Sendable> {
    private(set) var events: [Event] = []

    init(_ stream: AsyncStream<Event>) {
        Task { [weak self] in
            for await event in stream { await self?.append(event) }
        }
    }

    private func append(_ event: Event) { events.append(event) }

    /// Polls until `predicate` holds over the recorded events, or 2 s pass.
    func wait(until predicate: ([Event]) -> Bool) async -> Bool {
        for _ in 0..<200 {
            if predicate(events) { return true }
            try? await Task.sleep(for: .milliseconds(10))
        }
        return predicate(events)
    }
}

@Suite struct MessengerTests {
    struct Rig {
        let loopA: LoopbackTransport
        let loopB: LoopbackTransport
        let a: Messenger
        let b: Messenger
        let eventsA: EventRecorder<MessengerEvent>
        let eventsB: EventRecorder<MessengerEvent>
    }

    static func rig() -> Rig {
        let (loopA, loopB) = LoopbackTransport.pair()
        let a = Messenger(nodeId: NodeID(1), displayName: "Alice", transport: loopA)
        let b = Messenger(nodeId: NodeID(2), displayName: "Bob", transport: loopB)
        let rig = Rig(
            loopA: loopA, loopB: loopB, a: a, b: b,
            eventsA: EventRecorder(a.events), eventsB: EventRecorder(b.events)
        )
        Task { await a.run() }
        Task { await b.run() }
        return rig
    }

    static func named(_ name: String, _ nodeId: UInt64) -> ([MessengerEvent]) -> Bool {
        { events in
            events.contains {
                if case .peersChanged(let peers) = $0 {
                    return peers.contains { $0.name == name && $0.nodeId == NodeID(nodeId) }
                }
                return false
            }
        }
    }

    static func received(_ events: [MessengerEvent]) -> [Envelope] {
        events.compactMap { if case .received(let e, _) = $0 { return e } else { return nil } }
    }

    @Test func helloExchangeNamesBothPeers() async {
        let r = Self.rig()
        r.loopA.connect()
        #expect(await r.eventsA.wait(until: Self.named("Bob", 2)))
        #expect(await r.eventsB.wait(until: Self.named("Alice", 1)))
    }

    @Test func broadcastReachesPeerWithSenderInfo() async throws {
        let r = Self.rig()
        r.loopA.connect()
        _ = await r.eventsA.wait(until: Self.named("Bob", 2))

        let result = try await r.a.broadcast(.preset, payload: Preset.hazard.payload)
        #expect(result == BroadcastResult(attempted: 1, delivered: 1))

        #expect(await r.eventsB.wait { !Self.received($0).isEmpty })
        let events = await r.eventsB.events
        guard case .received(let envelope, let from)? = events.last(where: {
            if case .received = $0 { true } else { false }
        }) else { Issue.record("no received event"); return }
        #expect(envelope.type == .preset)
        #expect(try Preset.decode(envelope.payload) == .hazard)
        #expect(envelope.senderId == NodeID(1))
        #expect(from.name == "Alice")
    }

    @Test func duplicateFrameIsDeliveredOnce() async throws {
        let r = Self.rig()
        r.loopA.connect()
        _ = await r.eventsB.wait(until: Self.named("Alice", 1))

        let frame = try Envelope(
            type: .preset, msgId: 99, senderId: NodeID(1), timestampMillis: 0, payload: Preset.left.payload
        ).encoded()
        r.loopB.inject(frame)
        r.loopB.inject(frame)

        #expect(await r.eventsB.wait { Self.received($0).count == 1 })
        try await Task.sleep(for: .milliseconds(100))
        #expect(Self.received(await r.eventsB.events).count == 1)
    }

    @Test func garbageAndOwnEchoesAreDropped() async throws {
        let r = Self.rig()
        r.loopA.connect()
        _ = await r.eventsB.wait(until: Self.named("Alice", 1))

        r.loopB.inject(Data([0xDE, 0xAD]))
        let echo = try Envelope(
            type: .preset, msgId: 5, senderId: NodeID(2), timestampMillis: 0, payload: Preset.left.payload
        ).encoded()
        r.loopB.inject(echo)

        try await Task.sleep(for: .milliseconds(100))
        #expect(await r.b.droppedFrames == 1)
        #expect(Self.received(await r.eventsB.events).isEmpty)
    }

    @Test func linkDownEmptiesPeersAndBroadcastFindsNoTargets() async throws {
        let r = Self.rig()
        r.loopA.connect()
        _ = await r.eventsA.wait(until: Self.named("Bob", 2))

        r.loopA.disconnect()
        #expect(await r.eventsA.wait { events in
            if case .peersChanged(let peers)? = events.last { return peers.isEmpty }
            return false
        })
        let result = try await r.a.broadcast(.preset, payload: Preset.stopping.payload)
        #expect(result == BroadcastResult(attempted: 0, delivered: 0))
    }

    @Test func stoppingTransportFinishesMessengerEvents() async {
        let (loopA, _) = LoopbackTransport.pair()
        let a = Messenger(nodeId: NodeID(1), displayName: "Alice", transport: loopA)
        let runner = Task { await a.run() }
        loopA.stop()
        await runner.value // returns only once the transport stream finished
        var iterator = a.events.makeAsyncIterator()
        #expect(await iterator.next() == nil)
    }
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `swift test --filter MessengerTests`
Expected: compile errors — `cannot find 'LoopbackTransport'`, `'Messenger'`, `'MessengerEvent'`.

- [ ] **Step 3: Implement the transport boundary**

`Entercom/Packages/EntercomKit/Sources/EntercomCore/Transport.swift`:

```swift
import Foundation

/// Opaque per-transport link handle. Unique within one transport instance.
public struct LinkID: Hashable, Sendable, CustomStringConvertible {
    public let raw: String
    public init(_ raw: String) { self.raw = raw }
    public var description: String { raw }
}

/// What a link can carry. Transports chunk internally, so `maxFrameBytes`
/// is the largest whole envelope accepted by `send`, not a radio MTU.
public struct LinkCapabilities: Sendable, Equatable {
    public var maxFrameBytes: Int
    public var approxKbps: Int
    public var reliable: Bool

    public init(maxFrameBytes: Int, approxKbps: Int, reliable: Bool) {
        self.maxFrameBytes = maxFrameBytes
        self.approxKbps = approxKbps
        self.reliable = reliable
    }
}

public struct LinkInfo: Sendable, Equatable {
    public var id: LinkID
    public var capabilities: LinkCapabilities

    public init(id: LinkID, capabilities: LinkCapabilities) {
        self.id = id
        self.capabilities = capabilities
    }
}

public enum TransportEvent: Sendable, Equatable {
    case linkUp(LinkInfo)
    case linkDown(LinkID)
    /// One whole envelope, already reassembled by the transport.
    case frame(LinkID, Data)
}

public enum TransportError: Error, Equatable {
    case noSuchLink
    case frameTooLarge
    case linkLost
    case stopped
}

/// The swap boundary between the message layer and a radio.
///
/// Lifecycle is one-shot: `start()` once, `stop()` once, then discard and
/// build a fresh instance (the BLE ⇄ MPC toggle does exactly that).
/// `events` is a single-consumer stream that finishes after `stop()`.
public protocol Transport: AnyObject, Sendable {
    var events: AsyncStream<TransportEvent> { get }
    func start()
    func stop()
    /// Delivers one whole envelope to the peer on `link`. Returns once the
    /// transport has handed every byte to the radio (not an end-to-end ack).
    func send(_ frame: Data, to link: LinkID) async throws
}
```

- [ ] **Step 4: Implement the loopback transport**

`Entercom/Packages/EntercomKit/Sources/EntercomCore/LoopbackTransport.swift`:

```swift
import Foundation

/// In-memory transport for tests: two ends wired back to back.
///
/// `connect()` raises a link on both ends; `disconnect()` drops it. Frames
/// sent on one end arrive as `.frame` events on the other. State is guarded
/// by one lock shared by both ends, hence `@unchecked Sendable`.
public final class LoopbackTransport: Transport, @unchecked Sendable {
    public static let capabilities = LinkCapabilities(maxFrameBytes: 1 << 20, approxKbps: 1_000_000, reliable: true)

    public let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation
    private let lock: NSLock
    private let linkID: LinkID
    private weak var peer: LoopbackTransport?
    private var connected = false
    private var stopped = false

    /// Frames this end has sent, in order — handy for test assertions.
    public private(set) var sentFrames: [Data] = []

    private init(linkID: LinkID, lock: NSLock) {
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
        self.linkID = linkID
        self.lock = lock
    }

    /// Ends `a` and `b`. Each sees the other as link "loop-a" / "loop-b".
    public static func pair() -> (LoopbackTransport, LoopbackTransport) {
        let lock = NSLock()
        let a = LoopbackTransport(linkID: LinkID("loop-b"), lock: lock)
        let b = LoopbackTransport(linkID: LinkID("loop-a"), lock: lock)
        a.peer = b
        b.peer = a
        return (a, b)
    }

    public func start() {}

    public func stop() {
        lock.lock()
        let wasConnected = connected
        connected = false
        stopped = true
        let peer = peer
        lock.unlock()
        if wasConnected {
            peer?.markDisconnected()
        }
        continuation.finish()
    }

    /// Raises the link on both ends.
    public func connect() {
        guard let peer else { return }
        lock.lock()
        connected = true
        peer.connected = true
        lock.unlock()
        continuation.yield(.linkUp(LinkInfo(id: linkID, capabilities: Self.capabilities)))
        peer.continuation.yield(.linkUp(LinkInfo(id: peer.linkID, capabilities: Self.capabilities)))
    }

    /// Drops the link on both ends.
    public func disconnect() {
        markDisconnected()
        peer?.markDisconnected()
    }

    private func markDisconnected() {
        lock.lock()
        let was = connected
        connected = false
        lock.unlock()
        if was { continuation.yield(.linkDown(linkID)) }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        let target: LoopbackTransport = try lock.withLock {
            guard !stopped else { throw TransportError.stopped }
            guard link == linkID, connected, let peer = self.peer else { throw TransportError.noSuchLink }
            sentFrames.append(frame)
            return peer
        }
        target.continuation.yield(.frame(target.linkID, frame))
    }

    /// Test hook: injects raw bytes as if the peer had sent them.
    public func inject(_ frame: Data) {
        continuation.yield(.frame(linkID, frame))
    }
}
```

- [ ] **Step 5: Implement Messenger**

`Entercom/Packages/EntercomKit/Sources/EntercomCore/Messenger.swift`:

```swift
import Foundation

/// A neighbour as the message layer sees it. `nodeId`/`name` stay nil until
/// that peer's hello arrives.
public struct Peer: Sendable, Equatable {
    public var link: LinkID
    public var nodeId: NodeID?
    public var name: String?

    public init(link: LinkID, nodeId: NodeID? = nil, name: String? = nil) {
        self.link = link
        self.nodeId = nodeId
        self.name = name
    }
}

public enum MessengerEvent: Sendable, Equatable {
    /// Full current peer list, in link-up order.
    case peersChanged([Peer])
    /// A non-hello message from a peer, deduplicated.
    case received(Envelope, from: Peer)
}

public struct BroadcastResult: Sendable, Equatable {
    public var attempted: Int
    public var delivered: Int
}

/// Single-hop message layer: sends to every live link, deduplicates
/// inbound, exchanges hellos, hands typed messages up.
///
/// Never relays — `ttl` is sent as 1. Flooding later changes only this type.
public actor Messenger {
    public nonisolated let nodeId: NodeID
    public nonisolated let events: AsyncStream<MessengerEvent>
    private let continuation: AsyncStream<MessengerEvent>.Continuation

    private let transport: Transport
    private let displayName: String
    private let monotonicSeconds: @Sendable () -> TimeInterval
    private let wallClockMillis: @Sendable () -> UInt64

    private var peers: [LinkID: Peer] = [:]
    private var order: [LinkID] = []
    private var dedup = DedupCache()

    /// Frames dropped for failing envelope or payload decoding.
    public private(set) var droppedFrames = 0

    public init(
        nodeId: NodeID,
        displayName: String,
        transport: Transport,
        monotonicSeconds: @escaping @Sendable () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        wallClockMillis: @escaping @Sendable () -> UInt64 = { UInt64(Date().timeIntervalSince1970 * 1000) }
    ) {
        self.nodeId = nodeId
        self.displayName = displayName
        self.transport = transport
        self.monotonicSeconds = monotonicSeconds
        self.wallClockMillis = wallClockMillis
        (events, continuation) = AsyncStream.makeStream(of: MessengerEvent.self)
    }

    /// Consumes transport events until the transport stops, then finishes
    /// `events`. Call once, from a long-lived Task.
    public func run() async {
        for await event in transport.events {
            await handle(event)
        }
        continuation.finish()
    }

    public var currentPeers: [Peer] { order.compactMap { peers[$0] } }

    /// Sends one message to every live link.
    @discardableResult
    public func broadcast(_ type: MessageType, payload: Data) async throws -> BroadcastResult {
        let envelope = Envelope(
            type: type, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
            timestampMillis: wallClockMillis(), payload: payload
        )
        let frame = try envelope.encoded()
        _ = dedup.insertIfNew(envelope.msgId, now: monotonicSeconds())

        let targets = order
        var delivered = 0
        for link in targets {
            do {
                try await transport.send(frame, to: link)
                delivered += 1
            } catch {
                // Best-effort tier: a failed link is reported via the count, never retried.
            }
        }
        return BroadcastResult(attempted: targets.count, delivered: delivered)
    }

    // MARK: - Inbound

    private func handle(_ event: TransportEvent) async {
        switch event {
        case .linkUp(let info):
            if peers[info.id] == nil { order.append(info.id) }
            peers[info.id] = Peer(link: info.id)
            publishPeers()
            await sendHello(to: info.id)
        case .linkDown(let id):
            guard peers.removeValue(forKey: id) != nil else { return }
            order.removeAll { $0 == id }
            publishPeers()
        case .frame(let link, let data):
            receive(data, on: link)
        }
    }

    private func receive(_ data: Data, on link: LinkID) {
        guard let envelope = try? Envelope.decode(data) else {
            droppedFrames += 1
            return
        }
        guard envelope.senderId != nodeId else { return }
        guard dedup.insertIfNew(envelope.msgId, now: monotonicSeconds()) else { return }

        switch envelope.type {
        case .hello:
            guard var peer = peers[link], let name = try? Hello.decode(envelope.payload) else {
                droppedFrames += 1
                return
            }
            peer.nodeId = envelope.senderId
            peer.name = name
            peers[link] = peer
            publishPeers()
        case .voiceClip, .preset:
            let from = peers[link] ?? Peer(link: link, nodeId: envelope.senderId)
            continuation.yield(.received(envelope, from: from))
        }
    }

    private func sendHello(to link: LinkID) async {
        let envelope = Envelope(
            type: .hello, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
            timestampMillis: wallClockMillis(), payload: Hello.payload(displayName: displayName)
        )
        guard let frame = try? envelope.encoded() else { return }
        try? await transport.send(frame, to: link)
    }

    private func publishPeers() {
        continuation.yield(.peersChanged(currentPeers))
    }
}
```

- [ ] **Step 6: Run to verify it passes, three times (async timing)**

Run: `for i in 1 2 3; do swift test --filter EntercomCoreTests 2>&1 | grep "Test run with"; done`
Expected, each time: `✔ Test run with 25 tests in 4 suites passed`.

- [ ] **Step 7: Commit**

```bash
git add Entercom/Packages/EntercomKit
git commit -m "walkie-talkie: Transport protocol, loopback transport, single-hop Messenger"
```

---

### Task 6: BLE chunker and reassembler

**Files:**
- Delete: `Entercom/Packages/EntercomKit/Sources/EntercomBLE/Placeholder.swift`, `Entercom/Packages/EntercomKit/Tests/EntercomBLETests/Placeholder.swift`
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomBLE/Chunker.swift`
- Test: `Entercom/Packages/EntercomKit/Tests/EntercomBLETests/ChunkerTests.swift`

- [ ] **Step 1: Write the failing test** (and delete both BLE placeholders)

`Entercom/Packages/EntercomKit/Tests/EntercomBLETests/ChunkerTests.swift`:

```swift
import Foundation
import Testing
@testable import EntercomBLE

@Suite struct ChunkerTests {
    static let frame = Data((0..<1_000).map { UInt8($0 % 251) })

    @Test func splitSizesAndHeaders() {
        let chunks = Chunker.split(Self.frame, frameKey: 0x0A0B, maxChunkBytes: 186)
        // 180 data bytes per chunk → ceil(1000/180) = 6 chunks
        #expect(chunks.count == 6)
        #expect(chunks.allSatisfy { $0.count <= 186 })
        #expect([UInt8](chunks[2].prefix(6)) == [0x0A, 0x0B, 0x00, 0x02, 0x00, 0x06])
    }

    @Test func emptyFrameIsOneHeaderOnlyChunk() {
        var r = Reassembler()
        let chunks = Chunker.split(Data(), frameKey: 1, maxChunkBytes: 20)
        #expect(chunks.count == 1)
        #expect(r.ingest(chunks[0], now: 0) == Data())
    }

    @Test func inOrderRoundTrip() {
        var r = Reassembler()
        let chunks = Chunker.split(Self.frame, frameKey: 7, maxChunkBytes: 100)
        var out: Data?
        for c in chunks { out = r.ingest(c, now: 0) ?? out }
        #expect(out == Self.frame)
        #expect(r.pendingFrames == 0)
    }

    @Test func outOfOrderRoundTrip() {
        var r = Reassembler()
        let chunks = Chunker.split(Self.frame, frameKey: 7, maxChunkBytes: 100)
        var out: Data?
        for c in chunks.reversed() { out = r.ingest(c, now: 0) ?? out }
        #expect(out == Self.frame)
    }

    @Test func interleavedFramesBothComplete() {
        var r = Reassembler()
        let other = Data(repeating: 0xEE, count: 300)
        let a = Chunker.split(Self.frame, frameKey: 1, maxChunkBytes: 100)
        let b = Chunker.split(other, frameKey: 2, maxChunkBytes: 100)
        var done: [Data] = []
        for i in 0..<max(a.count, b.count) {
            if i < a.count, let f = r.ingest(a[i], now: 0) { done.append(f) }
            if i < b.count, let f = r.ingest(b[i], now: 0) { done.append(f) }
        }
        #expect(done.count == 2)
        #expect(done.contains(Self.frame))
        #expect(done.contains(other))
    }

    @Test func incompleteFrameTimesOut() {
        var r = Reassembler(timeout: 5)
        let chunks = Chunker.split(Self.frame, frameKey: 3, maxChunkBytes: 100)
        for c in chunks.dropLast() { _ = r.ingest(c, now: 0) }
        #expect(r.pendingFrames == 1)
        // Last chunk arrives after the timeout: the stale partial was purged,
        // so this lone chunk starts a new partial and nothing completes.
        #expect(r.ingest(chunks.last!, now: 5.1) == nil)
        #expect(r.pendingFrames == 1)
        r.purge(now: 20)
        #expect(r.pendingFrames == 0)
    }

    @Test func malformedChunksIgnored() {
        var r = Reassembler()
        #expect(r.ingest(Data([1, 2, 3]), now: 0) == nil)                // shorter than header
        #expect(r.ingest(Data([0, 1, 0, 5, 0, 2, 9]), now: 0) == nil)    // index ≥ count
        #expect(r.ingest(Data([0, 1, 0, 0, 0, 0, 9]), now: 0) == nil)    // count 0
        #expect(r.pendingFrames == 0)
    }
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `swift test --filter ChunkerTests`
Expected: compile errors — `cannot find 'Chunker'`, `'Reassembler'`.

- [ ] **Step 3: Implement**

`Entercom/Packages/EntercomKit/Sources/EntercomBLE/Chunker.swift`:

```swift
import Foundation

/// BLE-internal framing. One envelope ("frame") is split into GATT-sized
/// chunks, each prefixed with a 6-byte header:
/// `frameKey`(2) · `index`(2) · `count`(2), big-endian.
/// Core never sees chunks — only whole reassembled frames.
enum Chunker {
    static let headerSize = 6

    /// Splits `frame` into chunks no longer than `maxChunkBytes` (header
    /// included). An empty frame still produces one header-only chunk.
    static func split(_ frame: Data, frameKey: UInt16, maxChunkBytes: Int) -> [Data] {
        precondition(maxChunkBytes > headerSize, "chunk must fit header plus data")
        let bodySize = maxChunkBytes - headerSize
        let bytes = [UInt8](frame)
        let count = max(1, (bytes.count + bodySize - 1) / bodySize)
        precondition(count <= Int(UInt16.max), "frame too large for chunk count field")

        return (0..<count).map { index in
            var chunk = Data(capacity: maxChunkBytes)
            for v in [frameKey, UInt16(index), UInt16(count)] {
                chunk.append(UInt8(v >> 8))
                chunk.append(UInt8(v & 0xFF))
            }
            let start = index * bodySize
            chunk.append(contentsOf: bytes[start..<min(start + bodySize, bytes.count)])
            return chunk
        }
    }
}

/// Rebuilds frames from chunks arriving on one link. Chunks may arrive out
/// of order and frames may interleave; a frame not completed within
/// `timeout` seconds is discarded. Time is injected for tests.
struct Reassembler {
    let timeout: TimeInterval

    private struct Partial {
        var count: Int
        var parts: [Int: Data]
        var firstSeen: TimeInterval
    }

    private var partials: [UInt16: Partial] = [:]

    init(timeout: TimeInterval = 5) {
        self.timeout = timeout
    }

    var pendingFrames: Int { partials.count }

    /// Returns the completed frame when `chunk` was its last missing piece.
    mutating func ingest(_ chunk: Data, now: TimeInterval) -> Data? {
        purge(now: now)
        let b = [UInt8](chunk)
        guard b.count >= Chunker.headerSize else { return nil }
        let key = UInt16(b[0]) << 8 | UInt16(b[1])
        let index = Int(UInt16(b[2]) << 8 | UInt16(b[3]))
        let count = Int(UInt16(b[4]) << 8 | UInt16(b[5]))
        guard count > 0, index < count else { return nil }

        var partial = partials[key] ?? Partial(count: count, parts: [:], firstSeen: now)
        // A reused key with a different count means the old frame was abandoned.
        if partial.count != count {
            partial = Partial(count: count, parts: [:], firstSeen: now)
        }
        partial.parts[index] = Data(b[Chunker.headerSize...])

        guard partial.parts.count == partial.count else {
            partials[key] = partial
            return nil
        }
        partials[key] = nil
        return (0..<partial.count).reduce(into: Data()) { $0.append(partial.parts[$1]!) }
    }

    mutating func purge(now: TimeInterval) {
        partials = partials.filter { now - $0.value.firstSeen <= timeout }
    }
}
```

- [ ] **Step 4: Run to verify it passes**

Run: `swift test --filter ChunkerTests`
Expected: `✔ Test run with 7 tests in 1 suite passed`.

- [ ] **Step 5: Commit**

```bash
git add -A Entercom/Packages/EntercomKit
git commit -m "walkie-talkie: BLE chunker/reassembler with 5 s timeout"
```

---

### Task 7: BLE transport

No unit tests: CoreBluetooth needs radios. Its pure logic (chunking) is covered by Task 6; behaviour is checked on devices in Task 12.

Link-setup rule to keep intact: the **lower node ID is always the central**. A central that reads a lower node ID from CTRL disconnects and ignores that peripheral, so each device pair ends up with exactly one link.

**Files:**
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomBLE/BLETransport.swift`

- [ ] **Step 1: Implement**

`Entercom/Packages/EntercomKit/Sources/EntercomBLE/BLETransport.swift`:

```swift
@preconcurrency import CoreBluetooth
import EntercomCore
import Foundation

/// GATT contract for the walkie-talkie slice (evolved from SPIKE-01).
///
/// `CBUUID` isn't `Sendable`, so Swift 6 rejects it as a plain static. These
/// are created once and never mutated, which is what `nonisolated(unsafe)`
/// asserts.
enum EntercomGATT {
    nonisolated(unsafe) static let service = CBUUID(string: "E5C0DE02-0001-4B45-9E10-EA75C0DE0002")
    nonisolated(unsafe) static let tx = CBUUID(string: "E5C0DE02-0002-4B45-9E10-EA75C0DE0002")   // write-without-response, central → peripheral
    nonisolated(unsafe) static let rx = CBUUID(string: "E5C0DE02-0003-4B45-9E10-EA75C0DE0002")   // notify, peripheral → central
    nonisolated(unsafe) static let ctrl = CBUUID(string: "E5C0DE02-0004-4B45-9E10-EA75C0DE0002") // read: peripheral node ID; write: central node ID
}

/// `Transport` over BLE GATT. Every device runs both roles at once.
///
/// Link setup (one link per device pair):
/// 1. Central connects, discovers the service, reads CTRL → peer node ID.
/// 2. If the peer's node ID is *lower* than ours, the peer should be the
///    central: we disconnect and ignore that peripheral for this session.
///    So the lower node ID is always central, and the pair ends up with
///    exactly one link.
/// 3. Otherwise the central writes its own node ID to CTRL, subscribes to
///    RX, and the link is up on both sides (peripheral side: on subscribe,
///    once it has the central's node ID from the CTRL write).
///
/// Frames are chunked with `Chunker` to each link's maximum write/update
/// length and reassembled per link. Sends queue per link and drain under
/// CoreBluetooth backpressure.
///
/// Concurrency: both managers deliver delegate callbacks on `queue`, and
/// every public entry point hops onto `queue`, so all mutable state is
/// confined to it. That confinement is the safety argument for
/// `@unchecked Sendable`.
public final class BLETransport: NSObject, Transport, @unchecked Sendable {
    public static let capabilities = LinkCapabilities(
        maxFrameBytes: Envelope.headerSize + Envelope.maxPayload, approxKbps: 150, reliable: false
    )

    public let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation

    private let nodeId: NodeID
    private let queue = DispatchQueue(label: "entercom.ble")
    private var central: CBCentralManager?
    private var peripheral: CBPeripheralManager?
    private var rxCharacteristic: CBMutableCharacteristic?
    private var stopped = false

    // Central-role state
    private var connecting: [UUID: CBPeripheral] = [:]
    private var ignored: Set<UUID> = []

    // Peripheral-role state: node IDs learned from CTRL writes
    private var centralNodes: [UUID: NodeID] = [:]

    private var links: [LinkID: Link] = [:]

    private enum Role {
        case central(CBPeripheral, tx: CBCharacteristic)
        case peripheral(CBCentral)
    }

    private struct Outgoing {
        var chunks: [Data]
        var next = 0
        let done: CheckedContinuation<Void, any Error>
    }

    private struct Link {
        let id: LinkID
        let role: Role
        let peerNode: NodeID
        let maxChunk: Int
        var outbox: [Outgoing] = []
        var reassembler = Reassembler()
        var nextFrameKey: UInt16 = 0
    }

    public init(nodeId: NodeID) {
        self.nodeId = nodeId
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
        super.init()
    }

    public func start() {
        queue.async { [self] in
            guard central == nil, !stopped else { return }
            central = CBCentralManager(delegate: self, queue: queue)
            peripheral = CBPeripheralManager(delegate: self, queue: queue)
        }
    }

    public func stop() {
        queue.sync {
            guard !stopped else { return }
            stopped = true
            central?.stopScan()
            for p in connecting.values { central?.cancelPeripheralConnection(p) }
            for link in links.values {
                if case .central(let p, _) = link.role { central?.cancelPeripheralConnection(p) }
                for out in link.outbox { out.done.resume(throwing: TransportError.stopped) }
            }
            peripheral?.stopAdvertising()
            peripheral?.removeAllServices()
            links.removeAll()
            connecting.removeAll()
            continuation.finish()
        }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        guard frame.count <= Self.capabilities.maxFrameBytes else { throw TransportError.frameTooLarge }
        try await withCheckedThrowingContinuation { (done: CheckedContinuation<Void, any Error>) in
            queue.async { [self] in
                guard !stopped else { return done.resume(throwing: TransportError.stopped) }
                guard var l = links[link] else { return done.resume(throwing: TransportError.noSuchLink) }
                let chunks = Chunker.split(frame, frameKey: l.nextFrameKey, maxChunkBytes: l.maxChunk)
                l.nextFrameKey &+= 1
                l.outbox.append(Outgoing(chunks: chunks, done: done))
                links[link] = l
                pump(link)
            }
        }
    }

    // MARK: - Shared helpers (on `queue`)

    private static func now() -> TimeInterval { ProcessInfo.processInfo.systemUptime }

    private static func nodeBytes(_ node: NodeID) -> Data {
        withUnsafeBytes(of: node.raw.bigEndian) { Data($0) }
    }

    private static func node(from data: Data?) -> NodeID? {
        guard let data, data.count == 8 else { return nil }
        return NodeID(data.reduce(0) { $0 << 8 | UInt64($1) })
    }

    private func linkUp(_ link: Link) {
        // A newer link to the same peer replaces any stale one.
        if let stale = links.values.first(where: { $0.peerNode == link.peerNode && $0.id != link.id }) {
            linkDown(stale.id)
        }
        links[link.id] = link
        continuation.yield(.linkUp(LinkInfo(id: link.id, capabilities: Self.capabilities)))
    }

    private func linkDown(_ id: LinkID) {
        guard let link = links.removeValue(forKey: id) else { return }
        for out in link.outbox { out.done.resume(throwing: TransportError.linkLost) }
        continuation.yield(.linkDown(id))
    }

    private func ingest(_ chunk: Data, on id: LinkID) {
        guard var link = links[id] else { return }
        let frame = link.reassembler.ingest(chunk, now: Self.now())
        links[id] = link
        if let frame { continuation.yield(.frame(id, frame)) }
    }

    /// Writes queued chunks until CoreBluetooth pushes back; resumed by the
    /// ready-to-send callbacks.
    private func pump(_ id: LinkID) {
        guard var link = links[id] else { return }
        while !link.outbox.isEmpty {
            let chunk = link.outbox[0].chunks[link.outbox[0].next]
            let accepted: Bool
            switch link.role {
            case .central(let p, let tx):
                accepted = p.canSendWriteWithoutResponse
                if accepted { p.writeValue(chunk, for: tx, type: .withoutResponse) }
            case .peripheral(let c):
                guard let rx = rxCharacteristic, let pm = peripheral else { return }
                accepted = pm.updateValue(chunk, for: rx, onSubscribedCentrals: [c])
            }
            guard accepted else { break }
            link.outbox[0].next += 1
            if link.outbox[0].next == link.outbox[0].chunks.count {
                link.outbox.removeFirst().done.resume()
            }
        }
        links[id] = link
    }

    private func restartScan() {
        guard let central, central.state == .poweredOn, !stopped else { return }
        central.stopScan()
        central.scanForPeripherals(withServices: [EntercomGATT.service])
    }

    private static func centralLinkID(_ p: CBPeripheral) -> LinkID { LinkID("ble-c-\(p.identifier.uuidString)") }
    private static func peripheralLinkID(_ c: CBCentral) -> LinkID { LinkID("ble-p-\(c.identifier.uuidString)") }
}

// MARK: - Central role

extension BLETransport: CBCentralManagerDelegate, CBPeripheralDelegate {
    public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state == .poweredOn { restartScan() }
    }

    public func centralManager(
        _ central: CBCentralManager, didDiscover p: CBPeripheral,
        advertisementData: [String: Any], rssi RSSI: NSNumber
    ) {
        let id = p.identifier
        guard !stopped, !ignored.contains(id), connecting[id] == nil,
              links[Self.centralLinkID(p)] == nil else { return }
        connecting[id] = p
        p.delegate = self
        central.connect(p)
    }

    public func centralManager(_ central: CBCentralManager, didConnect p: CBPeripheral) {
        p.discoverServices([EntercomGATT.service])
    }

    public func centralManager(_ central: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        connecting[p.identifier] = nil
        restartScan()
    }

    public func centralManager(_ central: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) {
        connecting[p.identifier] = nil
        linkDown(Self.centralLinkID(p))
        restartScan()
    }

    private func abandon(_ p: CBPeripheral, ignore: Bool = false) {
        if ignore { ignored.insert(p.identifier) }
        central?.cancelPeripheralConnection(p)
    }

    public func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil, let service = p.services?.first(where: { $0.uuid == EntercomGATT.service }) else {
            return abandon(p)
        }
        p.discoverCharacteristics([EntercomGATT.tx, EntercomGATT.rx, EntercomGATT.ctrl], for: service)
    }

    public func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard error == nil, let ctrl = service.characteristics?.first(where: { $0.uuid == EntercomGATT.ctrl }) else {
            return abandon(p)
        }
        p.readValue(for: ctrl)
    }

    private func characteristic(_ uuid: CBUUID, of p: CBPeripheral) -> CBCharacteristic? {
        p.services?.first { $0.uuid == EntercomGATT.service }?.characteristics?.first { $0.uuid == uuid }
    }

    public func peripheral(_ p: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        switch characteristic.uuid {
        case EntercomGATT.ctrl:
            guard error == nil, let peerNode = Self.node(from: characteristic.value) else { return abandon(p) }
            // Lower node ID must be central. If the peer is lower, it will
            // connect to us instead; drop this attempt for good.
            guard nodeId < peerNode else { return abandon(p, ignore: true) }
            p.writeValue(Self.nodeBytes(nodeId), for: characteristic, type: .withResponse)
        case EntercomGATT.rx:
            guard error == nil, let value = characteristic.value else { return }
            ingest(value, on: Self.centralLinkID(p))
        default:
            break
        }
    }

    public func peripheral(_ p: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == EntercomGATT.ctrl else { return }
        guard error == nil, let rx = self.characteristic(EntercomGATT.rx, of: p) else { return abandon(p) }
        p.setNotifyValue(true, for: rx)
    }

    public func peripheral(_ p: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == EntercomGATT.rx else { return }
        guard error == nil, characteristic.isNotifying,
              let tx = self.characteristic(EntercomGATT.tx, of: p),
              let ctrl = self.characteristic(EntercomGATT.ctrl, of: p),
              let peerNode = Self.node(from: ctrl.value) else { return abandon(p) }
        connecting[p.identifier] = nil
        linkUp(Link(
            id: Self.centralLinkID(p), role: .central(p, tx: tx), peerNode: peerNode,
            maxChunk: p.maximumWriteValueLength(for: .withoutResponse)
        ))
    }

    public func peripheralIsReady(toSendWriteWithoutResponse p: CBPeripheral) {
        pump(Self.centralLinkID(p))
    }
}

// MARK: - Peripheral role

extension BLETransport: CBPeripheralManagerDelegate {
    public func peripheralManagerDidUpdateState(_ pm: CBPeripheralManager) {
        guard pm.state == .poweredOn, rxCharacteristic == nil, !stopped else { return }
        let tx = CBMutableCharacteristic(
            type: EntercomGATT.tx, properties: [.writeWithoutResponse], value: nil, permissions: [.writeable]
        )
        let rx = CBMutableCharacteristic(type: EntercomGATT.rx, properties: [.notify], value: nil, permissions: [])
        let ctrl = CBMutableCharacteristic(
            type: EntercomGATT.ctrl, properties: [.read, .write], value: nil, permissions: [.readable, .writeable]
        )
        let service = CBMutableService(type: EntercomGATT.service, primary: true)
        service.characteristics = [tx, rx, ctrl]
        rxCharacteristic = rx
        pm.add(service)
    }

    public func peripheralManager(_ pm: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard error == nil else { return }
        pm.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [EntercomGATT.service]])
    }

    public func peripheralManager(_ pm: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        guard request.characteristic.uuid == EntercomGATT.ctrl else {
            return pm.respond(to: request, withResult: .requestNotSupported)
        }
        let value = Self.nodeBytes(nodeId)
        guard request.offset <= value.count else { return pm.respond(to: request, withResult: .invalidOffset) }
        request.value = value.subdata(in: request.offset..<value.count)
        pm.respond(to: request, withResult: .success)
    }

    public func peripheralManager(_ pm: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        var ctrlResult: CBATTError.Code?
        for request in requests {
            switch request.characteristic.uuid {
            case EntercomGATT.ctrl:
                if let node = Self.node(from: request.value) {
                    centralNodes[request.central.identifier] = node
                    ctrlResult = ctrlResult ?? .success
                } else {
                    ctrlResult = .invalidAttributeValueLength
                }
            case EntercomGATT.tx:
                if let value = request.value { ingest(value, on: Self.peripheralLinkID(request.central)) }
            default:
                break
            }
        }
        // CoreBluetooth expects exactly one response per batch, to the first request.
        if let ctrlResult, let first = requests.first { pm.respond(to: first, withResult: ctrlResult) }
    }

    public func peripheralManager(_ pm: CBPeripheralManager, central c: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        guard characteristic.uuid == EntercomGATT.rx,
              let peerNode = centralNodes[c.identifier], peerNode < nodeId else { return }
        linkUp(Link(
            id: Self.peripheralLinkID(c), role: .peripheral(c), peerNode: peerNode,
            maxChunk: c.maximumUpdateValueLength
        ))
    }

    public func peripheralManager(_ pm: CBPeripheralManager, central c: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        guard characteristic.uuid == EntercomGATT.rx else { return }
        centralNodes[c.identifier] = nil
        linkDown(Self.peripheralLinkID(c))
    }

    public func peripheralManagerIsReady(toUpdateSubscribers pm: CBPeripheralManager) {
        for (id, link) in links {
            if case .peripheral = link.role { pump(id) }
        }
    }
}
```

- [ ] **Step 2: Build clean**

Run: `swift build 2>&1 | grep -E "error:|warning:"; swift build | tail -1`
Expected: no error/warning lines; `Build complete!`.

- [ ] **Step 3: Commit**

```bash
git add Entercom/Packages/EntercomKit
git commit -m "walkie-talkie: dual-role BLE transport (lower node ID is central)"
```

---

### Task 8: MPC transport

**Files:**
- Delete: `Entercom/Packages/EntercomKit/Sources/EntercomMPC/Placeholder.swift`
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomMPC/MPCTransport.swift`

- [ ] **Step 1: Implement** (and delete the MPC placeholder)

`Entercom/Packages/EntercomKit/Sources/EntercomMPC/MPCTransport.swift`:

```swift
import EntercomCore
import Foundation
@preconcurrency import MultipeerConnectivity

/// `Transport` over MultipeerConnectivity (Apple-only; Wi-Fi/AWDL + BT).
///
/// Every device advertises and browses service type `entercom`, with its
/// node ID in the discovery info. Only the lower node ID invites, so a pair
/// never races two invitations; invitations are auto-accepted. One shared
/// `MCSession` (encryption required) carries all peers; each connected
/// `MCPeerID` is one link. MPC handles framing, so each envelope goes out
/// whole as one reliable message.
///
/// Concurrency: MPC calls delegates on its own private queues; every
/// callback and public entry point hops onto `queue`, which owns all
/// mutable state — the safety argument for `@unchecked Sendable`.
public final class MPCTransport: NSObject, Transport, @unchecked Sendable {
    public static let serviceType = "entercom"
    public static let capabilities = LinkCapabilities(
        maxFrameBytes: Envelope.headerSize + Envelope.maxPayload, approxKbps: 2_000, reliable: true
    )

    public let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation

    private let nodeId: NodeID
    private let queue = DispatchQueue(label: "entercom.mpc")
    private let me: MCPeerID
    private let session: MCSession
    private let advertiser: MCNearbyServiceAdvertiser
    private let browser: MCNearbyServiceBrowser
    private var peersByLink: [LinkID: MCPeerID] = [:]
    private var stopped = false

    public init(nodeId: NodeID) {
        self.nodeId = nodeId
        me = MCPeerID(displayName: nodeId.description)
        session = MCSession(peer: me, securityIdentity: nil, encryptionPreference: .required)
        advertiser = MCNearbyServiceAdvertiser(
            peer: me, discoveryInfo: ["node": nodeId.description], serviceType: Self.serviceType
        )
        browser = MCNearbyServiceBrowser(peer: me, serviceType: Self.serviceType)
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
        super.init()
        session.delegate = self
        advertiser.delegate = self
        browser.delegate = self
    }

    public func start() {
        queue.async { [self] in
            guard !stopped else { return }
            advertiser.startAdvertisingPeer()
            browser.startBrowsingForPeers()
        }
    }

    public func stop() {
        queue.sync {
            guard !stopped else { return }
            stopped = true
            advertiser.stopAdvertisingPeer()
            browser.stopBrowsingForPeers()
            session.disconnect()
            peersByLink.removeAll()
            continuation.finish()
        }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        guard frame.count <= Self.capabilities.maxFrameBytes else { throw TransportError.frameTooLarge }
        let peer: MCPeerID = try queue.sync {
            guard !stopped else { throw TransportError.stopped }
            guard let peer = peersByLink[link] else { throw TransportError.noSuchLink }
            return peer
        }
        do {
            try session.send(frame, toPeers: [peer], with: .reliable)
        } catch {
            throw TransportError.linkLost
        }
    }

    private static func linkID(_ peer: MCPeerID) -> LinkID { LinkID("mpc-\(peer.displayName)") }

    private static func node(fromHex hex: String?) -> NodeID? {
        guard let hex, let raw = UInt64(hex, radix: 16) else { return nil }
        return NodeID(raw)
    }
}

extension MPCTransport: MCNearbyServiceBrowserDelegate {
    public func browser(_ browser: MCNearbyServiceBrowser, foundPeer peer: MCPeerID, withDiscoveryInfo info: [String: String]?) {
        queue.async { [self] in
            guard !stopped, let peerNode = Self.node(fromHex: info?["node"]),
                  nodeId < peerNode,                          // lower node ID invites
                  peersByLink[Self.linkID(peer)] == nil else { return }
            browser.invitePeer(peer, to: session, withContext: nil, timeout: 10)
        }
    }

    public func browser(_ browser: MCNearbyServiceBrowser, lostPeer peer: MCPeerID) {
        // Link state comes from the session; nothing to do here.
    }
}

extension MPCTransport: MCNearbyServiceAdvertiserDelegate {
    public func advertiser(
        _ advertiser: MCNearbyServiceAdvertiser, didReceiveInvitationFromPeer peer: MCPeerID,
        withContext context: Data?, invitationHandler: @escaping (Bool, MCSession?) -> Void
    ) {
        let accept = queue.sync { !stopped }
        invitationHandler(accept, accept ? session : nil)
    }
}

extension MPCTransport: MCSessionDelegate {
    public func session(_ session: MCSession, peer: MCPeerID, didChange state: MCSessionState) {
        queue.async { [self] in
            guard !stopped else { return }
            let id = Self.linkID(peer)
            switch state {
            case .connected:
                guard peersByLink[id] == nil else { return }
                peersByLink[id] = peer
                continuation.yield(.linkUp(LinkInfo(id: id, capabilities: Self.capabilities)))
            case .notConnected:
                guard peersByLink.removeValue(forKey: id) != nil else { return }
                continuation.yield(.linkDown(id))
                // The browser won't re-report a peer it already found; restart
                // it so a peer that comes back gets invited again.
                browser.stopBrowsingForPeers()
                browser.startBrowsingForPeers()
            case .connecting:
                break
            @unknown default:
                break
            }
        }
    }

    public func session(_ session: MCSession, didReceive data: Data, fromPeer peer: MCPeerID) {
        queue.async { [self] in
            let id = Self.linkID(peer)
            guard !stopped, peersByLink[id] != nil else { return }
            continuation.yield(.frame(id, data))
        }
    }

    public func session(_ session: MCSession, didReceive stream: InputStream, withName streamName: String, fromPeer peer: MCPeerID) {}
    public func session(_ session: MCSession, didStartReceivingResourceWithName resourceName: String, fromPeer peer: MCPeerID, with progress: Progress) {}
    public func session(_ session: MCSession, didFinishReceivingResourceWithName resourceName: String, fromPeer peer: MCPeerID, at localURL: URL?, withError error: Error?) {}
}
```

- [ ] **Step 2: Build clean**

Run: `swift build 2>&1 | grep -E "error:|warning:"; swift build | tail -1`
Expected: no error/warning lines; `Build complete!`.

- [ ] **Step 3: Commit**

```bash
git add -A Entercom/Packages/EntercomKit
git commit -m "walkie-talkie: MultipeerConnectivity transport"
```

---

### Task 9: Playback queue (Voice)

**Files:**
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomVoice/PlaybackQueue.swift`
- Test: `Entercom/Packages/EntercomKit/Tests/EntercomVoiceTests/PlaybackQueueTests.swift`

Watch-out the tests encode: a real `AVAudioPlayerNode` fires its completion handler synchronously when stopped. The queue must retire the paused clip's token *before* calling `pauseClip()`, or the pause is mistaken for a natural finish and the next item skips the hazard (`urgentSpeechPreemptsClipThenClipResumes` catches this).

- [ ] **Step 1: Write the failing test**

`Entercom/Packages/EntercomKit/Tests/EntercomVoiceTests/PlaybackQueueTests.swift`:

```swift
import Testing
@testable import EntercomVoice

/// Records what the queue asked the "speaker" to do; the test decides when
/// each sound finishes.
@MainActor
final class FakeOutput: AudioOutput {
    var log: [String] = []
    var pausePosition = 0
    private var finish: (@MainActor () -> Void)?

    func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void) {
        log.append("clip\(samples.count)@\(frame)")
        finish = onFinish
    }

    func pauseClip() -> Int {
        log.append("pause")
        let stale = finish
        finish = nil
        stale?() // a real player fires its completion on stop; the queue must ignore it
        return pausePosition
    }

    func speak(_ text: String, onFinish: @escaping @MainActor () -> Void) {
        log.append("say:\(text)")
        finish = onFinish
    }

    func finishCurrent() {
        let f = finish
        finish = nil
        f?()
    }
}

@MainActor
@Suite struct PlaybackQueueTests {
    @Test func clipsPlayInArrivalOrderWithoutInterrupting() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueClip([Float](repeating: 0, count: 10))
        q.enqueueClip([Float](repeating: 0, count: 20))
        #expect(out.log == ["clip10@0"])
        out.finishCurrent()
        #expect(out.log == ["clip10@0", "clip20@0"])
        out.finishCurrent()
        #expect(q.isIdle)
    }

    @Test func normalSpeechQueuesBehindClip() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueClip([Float](repeating: 0, count: 10))
        q.enqueueSpeech("Regroup", urgent: false)
        #expect(out.log == ["clip10@0"])
        out.finishCurrent()
        #expect(out.log == ["clip10@0", "say:Regroup"])
    }

    @Test func urgentSpeechPreemptsClipThenClipResumes() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueClip([Float](repeating: 0, count: 16_000))
        q.enqueueSpeech("Regroup", urgent: false)
        out.pausePosition = 4_000
        q.enqueueSpeech("Hazard", urgent: true)
        #expect(out.log == ["clip16000@0", "pause", "say:Hazard"])
        out.finishCurrent()
        #expect(out.log.last == "clip16000@4000")
        out.finishCurrent()
        #expect(out.log.last == "say:Regroup")
        out.finishCurrent()
        #expect(q.isIdle)
    }

    @Test func urgentDuringSpeechPlaysNext() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueSpeech("Stopping", urgent: false)
        q.enqueueClip([Float](repeating: 0, count: 10))
        q.enqueueSpeech("Hazard", urgent: true)
        #expect(out.log == ["say:Stopping"])
        out.finishCurrent()
        #expect(out.log.last == "say:Hazard")
        out.finishCurrent()
        #expect(out.log.last == "clip10@0")
    }

    @Test func urgentWhenIdlePlaysImmediately() {
        let out = FakeOutput()
        let q = PlaybackQueue(output: out)
        q.enqueueSpeech("Hazard", urgent: true)
        #expect(out.log == ["say:Hazard"])
    }
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `swift test --filter PlaybackQueueTests`
Expected: compile errors — `cannot find type 'AudioOutput'`, `cannot find 'PlaybackQueue'`.

- [ ] **Step 3: Implement**

`Entercom/Packages/EntercomKit/Sources/EntercomVoice/PlaybackQueue.swift`:

```swift
import Foundation

/// The sound device, abstracted so the queue's ordering rules are testable.
@MainActor
public protocol AudioOutput: AnyObject {
    /// Plays mono 16 kHz `samples` starting at frame `from`; calls `onFinish`
    /// when playback ends (naturally or because `pauseClip` stopped it).
    func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void)
    /// Stops the current clip; returns the absolute frame index reached.
    func pauseClip() -> Int
    /// Speaks `text`; calls `onFinish` when done.
    func speak(_ text: String, onFinish: @escaping @MainActor () -> Void)
}

/// Arrival-order playback. Clips never interrupt each other; an urgent
/// utterance (hazard) pauses the current clip, plays, then the clip resumes
/// where it stopped.
@MainActor
public final class PlaybackQueue {
    private enum Item {
        case clip(samples: [Float], from: Int)
        case speech(String)
    }

    private let output: AudioOutput
    private var pending: [Item] = []
    private var current: Item?
    /// Bumped on every start; a finish callback from an older start (e.g.
    /// a clip we paused) is ignored.
    private var generation = 0

    public init(output: AudioOutput) {
        self.output = output
    }

    public var isIdle: Bool { current == nil && pending.isEmpty }

    public func enqueueClip(_ samples: [Float]) {
        pending.append(.clip(samples: samples, from: 0))
        playNextIfIdle()
    }

    public func enqueueSpeech(_ text: String, urgent: Bool) {
        guard urgent else {
            pending.append(.speech(text))
            return playNextIfIdle()
        }
        switch current {
        case .clip(let samples, _):
            // Retire the clip's token first: stopping a player fires its
            // completion synchronously, which must not count as a finish.
            current = nil
            generation += 1
            let reached = output.pauseClip()
            pending.insert(contentsOf: [.speech(text), .clip(samples: samples, from: reached)], at: 0)
        case .speech:
            pending.insert(.speech(text), at: 0) // right after the utterance in progress
        case nil:
            pending.insert(.speech(text), at: 0)
        }
        playNextIfIdle()
    }

    private func playNextIfIdle() {
        guard current == nil, !pending.isEmpty else { return }
        let item = pending.removeFirst()
        current = item
        generation += 1
        let token = generation
        let done: @MainActor () -> Void = { [weak self] in self?.finished(token) }
        switch item {
        case .clip(let samples, let from): output.playClip(samples, from: from, onFinish: done)
        case .speech(let text): output.speak(text, onFinish: done)
        }
    }

    private func finished(_ token: Int) {
        guard token == generation, current != nil else { return }
        current = nil
        playNextIfIdle()
    }
}
```

- [ ] **Step 4: Run to verify it passes**

Run: `swift test --filter PlaybackQueueTests`
Expected: `✔ Test run with 5 tests in 1 suite passed`.

- [ ] **Step 5: Commit**

```bash
git add Entercom/Packages/EntercomKit
git commit -m "walkie-talkie: FIFO playback queue with hazard preempt/resume"
```

---

### Task 10: Microphone capture and system audio output (Voice)

Hardware-bound; exercised on devices in Task 12.

**Files:**
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomVoice/VoiceRecorder.swift`
- Create: `Entercom/Packages/EntercomKit/Sources/EntercomVoice/SystemAudioOutput.swift`

- [ ] **Step 1: Implement the recorder**

`Entercom/Packages/EntercomKit/Sources/EntercomVoice/VoiceRecorder.swift`:

```swift
@preconcurrency import AVFoundation
import Foundation

/// Captures the microphone as mono 16 kHz Float32 while PTT is held.
/// Audio is collected in memory and encoded once on `stop()`.
@MainActor
public final class VoiceRecorder {
    public static let maxSeconds: Double = 10
    public static let minSeconds: Double = 0.3

    public enum RecorderError: Error {
        case converterUnavailable
    }

    private let engine = AVAudioEngine()
    private var collector: SampleCollector?

    public init() {}

    public var isRecording: Bool { collector != nil }

    public func start() throws {
        guard collector == nil else { return }
        let input = engine.inputNode
        let inputFormat = input.outputFormat(forBus: 0)
        guard let converter = AVAudioConverter(from: inputFormat, to: OpusCodec.pcmFormat) else {
            throw RecorderError.converterUnavailable
        }
        let collector = SampleCollector(
            converter: converter, maxSamples: Int(Self.maxSeconds * OpusCodec.sampleRate)
        )
        input.installTap(onBus: 0, bufferSize: 1_024, format: inputFormat) { buffer, _ in
            collector.append(buffer)
        }
        engine.prepare()
        do {
            try engine.start()
        } catch {
            input.removeTap(onBus: 0)
            throw error
        }
        self.collector = collector
    }

    /// Stops capture; returns everything recorded (capped at `maxSeconds`).
    public func stop() -> [Float] {
        guard let collector else { return [] }
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        self.collector = nil
        return collector.drain()
    }
}

/// Resamples tap buffers to 16 kHz mono and accumulates them. The tap block
/// runs on a real-time audio thread while `drain()` runs on the main actor,
/// so state is lock-guarded — hence `@unchecked Sendable`.
private final class SampleCollector: @unchecked Sendable {
    private let lock = NSLock()
    private let converter: AVAudioConverter
    private let maxSamples: Int
    private var samples: [Float] = []

    init(converter: AVAudioConverter, maxSamples: Int) {
        self.converter = converter
        self.maxSamples = maxSamples
        samples.reserveCapacity(maxSamples)
    }

    func append(_ buffer: AVAudioPCMBuffer) {
        let ratio = OpusCodec.sampleRate / buffer.format.sampleRate
        let capacity = AVAudioFrameCount(Double(buffer.frameLength) * ratio) + 32
        guard let out = AVAudioPCMBuffer(pcmFormat: OpusCodec.pcmFormat, frameCapacity: capacity) else { return }
        let feed = OneShotFeed(buffer)
        var error: NSError?
        lock.lock()
        defer { lock.unlock() }
        // `.noDataNow` (not end-of-stream) keeps the converter's resampler
        // state alive across tap buffers.
        _ = converter.convert(to: out, error: &error) { _, status in feed.next(status) }
        guard error == nil, out.frameLength > 0, samples.count < maxSamples else { return }
        let take = min(Int(out.frameLength), maxSamples - samples.count)
        samples.append(contentsOf: UnsafeBufferPointer(start: out.floatChannelData![0], count: take))
    }

    func drain() -> [Float] {
        lock.lock()
        defer { lock.unlock() }
        defer { samples = [] }
        return samples
    }
}

/// Supplies one buffer to a converter input block, then `.noDataNow`.
/// Only touched synchronously inside one `convert` call.
private final class OneShotFeed: @unchecked Sendable {
    private var buffer: AVAudioPCMBuffer?
    init(_ buffer: AVAudioPCMBuffer) { self.buffer = buffer }

    func next(_ status: UnsafeMutablePointer<AVAudioConverterInputStatus>) -> AVAudioBuffer? {
        guard let b = buffer else {
            status.pointee = .noDataNow
            return nil
        }
        buffer = nil
        status.pointee = .haveData
        return b
    }
}
```

- [ ] **Step 2: Implement the speaker output and audio setup**

`Entercom/Packages/EntercomKit/Sources/EntercomVoice/SystemAudioOutput.swift`:

```swift
@preconcurrency import AVFoundation
import Foundation

/// Real speaker: clips via `AVAudioPlayerNode`, presets via
/// `AVSpeechSynthesizer` (system voice).
@MainActor
public final class SystemAudioOutput: NSObject, AudioOutput {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let synthesizer = AVSpeechSynthesizer()
    private var clipStartFrame = 0
    private var speechDone: (@MainActor () -> Void)?

    public override init() {
        super.init()
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: OpusCodec.pcmFormat)
        synthesizer.delegate = self
    }

    public func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void) {
        let remaining = max(0, samples.count - frame)
        guard remaining > 0,
              let buffer = AVAudioPCMBuffer(pcmFormat: OpusCodec.pcmFormat, frameCapacity: AVAudioFrameCount(remaining))
        else { return onFinish() }
        buffer.frameLength = AVAudioFrameCount(remaining)
        samples.withUnsafeBufferPointer { src in
            buffer.floatChannelData![0].update(from: src.baseAddress! + frame, count: remaining)
        }
        if !engine.isRunning {
            do { try engine.start() } catch { return onFinish() }
        }
        clipStartFrame = frame
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { _ in
            Task { @MainActor in onFinish() }
        }
        player.play()
    }

    public func pauseClip() -> Int {
        var played = 0
        if let nodeTime = player.lastRenderTime, let playerTime = player.playerTime(forNodeTime: nodeTime) {
            played = max(0, Int(playerTime.sampleTime))
        }
        player.stop()
        return clipStartFrame + played
    }

    public func speak(_ text: String, onFinish: @escaping @MainActor () -> Void) {
        speechDone = onFinish
        synthesizer.speak(AVSpeechUtterance(string: text))
    }
}

extension SystemAudioOutput: AVSpeechSynthesizerDelegate {
    public nonisolated func speechSynthesizer(_ s: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        Task { @MainActor in self.finishSpeech() }
    }

    public nonisolated func speechSynthesizer(_ s: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
        Task { @MainActor in self.finishSpeech() }
    }

    private func finishSpeech() {
        let done = speechDone
        speechDone = nil
        done?()
    }
}

/// Platform audio setup and permissions.
public enum AudioSetup {
    /// iOS: record + play together, echo-cancelled voice mode, Bluetooth
    /// headphones allowed, speaker by default. macOS needs no session.
    public static func configureSession() throws {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetoothA2DP, .defaultToSpeaker])
        try session.setActive(true)
        #endif
    }

    public static func requestMicrophone() async -> Bool {
        await AVAudioApplication.requestRecordPermission()
    }
}
```

- [ ] **Step 3: Full suite (three runs) + iOS compile of the package**

```bash
for i in 1 2 3; do swift test 2>&1 | grep -E "✘|Test run with"; done
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer xcodebuild -scheme EntercomKit-Package -destination 'generic/platform=iOS' build 2>&1 | grep -E "error:|BUILD"
```

Expected: `✔ Test run with 40 tests in 7 suites passed` three times, no `✘`; `** BUILD SUCCEEDED **`.

- [ ] **Step 4: Commit**

```bash
git add Entercom/Packages/EntercomKit
git commit -m "walkie-talkie: mic capture to 16 kHz, clip/TTS output, audio session"
```

---

### Task 11: The app (iOS + macOS)

**Files:**
- Create: `Entercom/.gitignore`
- Create: `Entercom/project.yml`
- Create: `Entercom/App/Fonts/` (3 fonts + 2 licence files)
- Create: `Entercom/App/Theme.swift`, `Settings.swift`, `AppModel.swift`, `RideView.swift`, `SettingsSheet.swift`, `EntercomApp.swift`
- Generated (commit): `Entercom/Entercom.xcodeproj/`, `Entercom/Config/Info-iOS.plist`, `Entercom/Config/Info-macOS.plist`, `Entercom/Config/EntercomMac.entitlements`

- [ ] **Step 1: Ignore build output**

`Entercom/.gitignore`:

```
build/
DerivedData/
*.xcuserdatad/
```

- [ ] **Step 2: Fetch the fonts (SIL Open Font License; licences ship alongside)**

```bash
mkdir -p Entercom/App/Fonts && cd Entercom/App/Fonts
for f in chakrapetch/ChakraPetch-SemiBold.ttf chakrapetch/ChakraPetch-Bold.ttf fragmentmono/FragmentMono-Regular.ttf; do
  curl -sfLO "https://raw.githubusercontent.com/google/fonts/main/ofl/$f"
done
curl -sfL -o OFL-ChakraPetch.txt https://raw.githubusercontent.com/google/fonts/main/ofl/chakrapetch/OFL.txt
curl -sfL -o OFL-FragmentMono.txt https://raw.githubusercontent.com/google/fonts/main/ofl/fragmentmono/OFL.txt
ls
```

Expected: the five files. PostScript names (used in `Theme.swift`): `ChakraPetch-SemiBold`, `ChakraPetch-Bold`, `FragmentMono-Regular`.

- [ ] **Step 3: Project definition**

`Entercom/project.yml`:

```yaml
name: Entercom
options:
  bundleIdPrefix: com.beprajwal
  deploymentTarget:
    iOS: "17.0"
    macOS: "14.0"
packages:
  EntercomKit:
    path: Packages/EntercomKit
settingGroups:
  common:
    CODE_SIGN_STYLE: Automatic
    DEVELOPMENT_TEAM: GY9DN5AY64
    SWIFT_VERSION: "6.0"
    PRODUCT_BUNDLE_IDENTIFIER: com.beprajwal.entercom
    MARKETING_VERSION: "0.1"
    CURRENT_PROJECT_VERSION: "1"
targets:
  # iOS and macOS share every source file under App/; the two targets differ
  # only in Info.plist keys and (macOS) sandbox entitlements.
  Entercom:
    type: application
    platform: iOS
    sources:
      - path: App
    dependencies: &deps
      - package: EntercomKit
        product: EntercomCore
      - package: EntercomKit
        product: EntercomBLE
      - package: EntercomKit
        product: EntercomMPC
      - package: EntercomKit
        product: EntercomVoice
    info:
      path: Config/Info-iOS.plist
      properties:
        CFBundleDisplayName: Entercom
        UILaunchScreen: {}
        UISupportedInterfaceOrientations: [UIInterfaceOrientationPortrait]
        UIAppFonts: [ChakraPetch-SemiBold.ttf, ChakraPetch-Bold.ttf, FragmentMono-Regular.ttf]
        NSBluetoothAlwaysUsageDescription: Entercom talks to nearby riders over Bluetooth.
        NSMicrophoneUsageDescription: Entercom records your voice while you hold the talk button.
        NSLocalNetworkUsageDescription: Entercom finds nearby riders over the local network.
        NSBonjourServices: [_entercom._tcp, _entercom._udp]
        UIBackgroundModes: [bluetooth-central, bluetooth-peripheral, audio]
    settings:
      groups: [common]
  EntercomMac:
    type: application
    platform: macOS
    sources:
      - path: App
    dependencies: *deps
    info:
      path: Config/Info-macOS.plist
      properties:
        CFBundleDisplayName: Entercom
        ATSApplicationFontsPath: .
        NSBluetoothAlwaysUsageDescription: Entercom talks to nearby riders over Bluetooth.
        NSMicrophoneUsageDescription: Entercom records your voice while you hold the talk button.
        NSLocalNetworkUsageDescription: Entercom finds nearby riders over the local network.
        NSBonjourServices: [_entercom._tcp, _entercom._udp]
    entitlements:
      path: Config/EntercomMac.entitlements
      properties:
        com.apple.security.app-sandbox: true
        com.apple.security.device.bluetooth: true
        com.apple.security.device.audio-input: true
        com.apple.security.network.client: true
        com.apple.security.network.server: true
    settings:
      groups: [common]
      base:
        PRODUCT_NAME: Entercom
```

- [ ] **Step 4: Theme and settings**

`Entercom/App/Theme.swift`:

```swift
import SwiftUI

/// "Field Radio" tokens from docs/design/ui-design-language.md.
/// Signal orange means act-now and appears nowhere else.
enum Theme {
    static let olive = Color(hex: 0x39422F)        // screen surface
    static let oliveDark = Color(hex: 0x272E21)    // chassis / inset panels
    static let oliveLight = Color(hex: 0x4C5740)   // idle keys
    static let tan = Color(hex: 0xCF9B3A)          // primary action
    static let signalOrange = Color(hex: 0xBF4F24) // urgent only
    static let lcdText = Color(hex: 0xE2A83D)
    static let lcdGlass = Color(hex: 0x181510)
    static let paper = Color(hex: 0xE6DFC8)
    static let fresh = Color(hex: 0x7BB069)

    /// Operator voice: headlines, keys, body.
    static func operatorFont(_ size: CGFloat, bold: Bool = false) -> Font {
        .custom(bold ? "ChakraPetch-Bold" : "ChakraPetch-SemiBold", size: size)
    }

    /// Machine voice: LCD traffic, data readouts.
    static func machineFont(_ size: CGFloat) -> Font {
        .custom("FragmentMono-Regular", size: size)
    }
}

extension Color {
    init(hex: UInt32) {
        self.init(
            red: Double((hex >> 16) & 0xFF) / 255,
            green: Double((hex >> 8) & 0xFF) / 255,
            blue: Double(hex & 0xFF) / 255
        )
    }
}

/// Cut-metal-tag plate: top-left and bottom-right corners chamfered.
/// The product has no rounded corners anywhere.
struct Chamfer: Shape {
    var cut: CGFloat = 10

    func path(in r: CGRect) -> Path {
        Path { p in
            p.move(to: CGPoint(x: r.minX + cut, y: r.minY))
            p.addLine(to: CGPoint(x: r.maxX, y: r.minY))
            p.addLine(to: CGPoint(x: r.maxX, y: r.maxY - cut))
            p.addLine(to: CGPoint(x: r.maxX - cut, y: r.maxY))
            p.addLine(to: CGPoint(x: r.minX, y: r.maxY))
            p.addLine(to: CGPoint(x: r.minX, y: r.minY + cut))
            p.closeSubpath()
        }
    }
}

/// Physical key: a darker base edge that collapses as the key travels
/// 4 pt down on press. Depth means pressable, never decoration.
struct PlateButtonStyle: ButtonStyle {
    var fill: Color = Theme.oliveLight
    var ink: Color = Theme.paper

    func makeBody(configuration: Configuration) -> some View {
        let pressed = configuration.isPressed
        configuration.label
            .font(Theme.operatorFont(17, bold: true))
            .tracking(3)
            .foregroundStyle(ink)
            .frame(maxWidth: .infinity, minHeight: 64)
            .background(Chamfer().fill(fill))
            .background(Chamfer().fill(Theme.oliveDark).offset(y: pressed ? 0 : 4))
            .offset(y: pressed ? 4 : 0)
            .padding(.bottom, 4)
    }
}
```

`Entercom/App/Settings.swift`:

```swift
import EntercomCore
import Foundation

enum TransportKind: String, CaseIterable, Identifiable {
    case ble
    case mpc

    var id: String { rawValue }
    var label: String { self == .ble ? "BLE" : "MPC" }
}

/// Values persisted across launches in `UserDefaults`.
enum Settings {
    private static var defaults: UserDefaults { .standard }

    /// Generated on first launch, then fixed for this install.
    static var nodeId: NodeID {
        if let hex = defaults.string(forKey: "nodeId"), let raw = UInt64(hex, radix: 16) {
            return NodeID(raw)
        }
        let id = NodeID.random()
        defaults.set(id.description, forKey: "nodeId")
        return id
    }

    static var displayName: String {
        get { defaults.string(forKey: "displayName") ?? "RIDER-\(nodeId.description.suffix(4).uppercased())" }
        set { defaults.set(newValue, forKey: "displayName") }
    }

    static var transportKind: TransportKind {
        get { defaults.string(forKey: "transport").flatMap(TransportKind.init) ?? .ble }
        set { defaults.set(newValue.rawValue, forKey: "transport") }
    }
}
```

- [ ] **Step 5: App model**

`Entercom/App/AppModel.swift`:

```swift
import CoreBluetooth
import EntercomBLE
import EntercomCore
import EntercomMPC
import EntercomVoice
import Foundation
import Observation

/// One line on the traffic LCD.
struct TrafficLine: Identifiable, Equatable {
    let id = UUID()
    let text: String
    let urgent: Bool
}

/// App state and wiring: transport → Messenger → playback, and PTT/presets
/// → Messenger. Everything UI-facing lives on the main actor.
@MainActor
@Observable
final class AppModel {
    enum PTT: Equatable {
        case idle
        case recording(since: Date)
    }

    private(set) var peers: [Peer] = []
    private(set) var traffic: [TrafficLine] = []
    private(set) var ptt: PTT = .idle
    private(set) var transportKind = Settings.transportKind
    private(set) var displayName = Settings.displayName
    private(set) var microphoneDenied = false

    let nodeId = Settings.nodeId

    private var transport: Transport?
    private var messenger: Messenger?
    private var eventTask: Task<Void, Never>?
    private var capTask: Task<Void, Never>?
    private let recorder = VoiceRecorder()
    private let playback = PlaybackQueue(output: SystemAudioOutput())

    var bluetoothDenied: Bool {
        transportKind == .ble && [.denied, .restricted].contains(CBManager.authorization)
    }

    var canTalk: Bool { !peers.isEmpty }

    func launch() async {
        microphoneDenied = !(await AudioSetup.requestMicrophone())
        try? AudioSetup.configureSession()
        startTransport()
    }

    /// Applies the settings sheet; restarts the transport when anything changed.
    func apply(name: String, kind: TransportKind) {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let newName = trimmed.isEmpty ? displayName : trimmed
        guard newName != displayName || kind != transportKind else { return }
        displayName = newName
        transportKind = kind
        Settings.displayName = newName
        Settings.transportKind = kind
        startTransport()
    }

    // MARK: - Transport lifecycle

    private func startTransport() {
        transport?.stop()
        eventTask?.cancel()
        peers = []

        let transport: Transport = switch transportKind {
        case .ble: BLETransport(nodeId: nodeId)
        case .mpc: MPCTransport(nodeId: nodeId)
        }
        let messenger = Messenger(nodeId: nodeId, displayName: displayName, transport: transport)
        self.transport = transport
        self.messenger = messenger

        Task { await messenger.run() }
        eventTask = Task { [weak self] in
            for await event in messenger.events {
                self?.handle(event)
            }
        }
        transport.start()
        log("\(transportKind.label) UP · \(displayName)")
    }

    private func handle(_ event: MessengerEvent) {
        switch event {
        case .peersChanged(let peers):
            self.peers = peers
        case .received(let envelope, let from):
            let who = (from.name ?? "RIDER").uppercased()
            switch envelope.type {
            case .preset:
                guard let preset = try? Preset.decode(envelope.payload) else { return }
                playback.enqueueSpeech(preset.spokenText, urgent: preset.isUrgent)
                log("\(who) · \(preset.label)", urgent: preset.isUrgent)
            case .voiceClip:
                guard let clip = try? VoiceClip.decode(envelope.payload),
                      clip.codec == VoiceClip.codecOpus16kMono else { return }
                let seconds = String(format: "%.1f", clip.durationSeconds)
                Task {
                    let samples = try? await Task.detached { try OpusCodec.decode(clip.packets) }.value
                    guard let samples else { return self.log("\(who) · CLIP UNREADABLE") }
                    self.playback.enqueueClip(samples)
                    self.log("\(who) · \(seconds) S CLIP")
                }
            case .hello:
                break
            }
        }
    }

    // MARK: - Talk

    func pttDown() {
        guard canTalk, ptt == .idle else { return }
        do {
            try recorder.start()
        } catch {
            return log("MIC ERROR")
        }
        ptt = .recording(since: Date())
        capTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(VoiceRecorder.maxSeconds))
            guard !Task.isCancelled else { return }
            self?.pttUp()
        }
    }

    func pttUp() {
        guard case .recording = ptt else { return }
        capTask?.cancel()
        ptt = .idle
        let samples = recorder.stop()
        let seconds = Double(samples.count) / OpusCodec.sampleRate
        guard seconds >= VoiceRecorder.minSeconds, let messenger else { return }

        Task {
            do {
                let packets = try await Task.detached { try OpusCodec.encode(samples) }.value
                let payload = try VoiceClip(packets: packets).encoded()
                let result = try await messenger.broadcast(.voiceClip, payload: payload)
                let label = String(format: "YOU · %.1f S CLIP", seconds)
                log(result.delivered > 0 ? label : "\(label) · NOT DELIVERED")
            } catch {
                log("YOU · CLIP NOT DELIVERED")
            }
        }
    }

    func send(_ preset: Preset) {
        guard canTalk, let messenger else { return }
        Task {
            let result = try? await messenger.broadcast(.preset, payload: preset.payload)
            let delivered = (result?.delivered ?? 0) > 0
            log("YOU · \(preset.label)\(delivered ? "" : " · NOT DELIVERED")", urgent: preset.isUrgent)
        }
    }

    // MARK: - LCD

    private func log(_ text: String, urgent: Bool = false) {
        let stamp = Date().formatted(.dateTime.hour(.twoDigits(amPM: .omitted)).minute(.twoDigits))
        traffic.append(TrafficLine(text: "\(stamp) \(text)", urgent: urgent))
        if traffic.count > 4 { traffic.removeFirst(traffic.count - 4) }
    }
}
```

- [ ] **Step 6: Views**

`Entercom/App/RideView.swift`:

```swift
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
            Spacer(minLength: 0)
            PTTPlate(
                state: model.ptt, enabled: model.canTalk,
                onDown: { model.pttDown() }, onUp: { model.pttUp() }
            )
        }
        .padding(16)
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

/// Zone B: amber-on-black readout of the last 4 events. Not a chat feed.
struct TrafficLCD: View {
    let lines: [TrafficLine]

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(lines) { line in
                Text(line.text)
                    .foregroundStyle(line.urgent ? Theme.signalOrange : Theme.lcdText)
            }
            ForEach(0..<max(0, 4 - lines.count), id: \.self) { _ in Text(" ") }
        }
        .font(Theme.machineFont(14))
        .lineLimit(1)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(12)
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

    @State private var held = false

    var body: some View {
        TimelineView(.periodic(from: .now, by: 0.1)) { context in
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
            .background(Chamfer(cut: 16).fill(Theme.oliveDark).offset(y: held ? 0 : 4))
            .offset(y: held ? 4 : 0)
            .padding(.bottom, 4)
            .opacity(enabled || onAir ? 1 : 0.45)
        }
        .contentShape(Rectangle())
        .gesture(
            DragGesture(minimumDistance: 0)
                .onChanged { _ in
                    guard !held, enabled else { return }
                    held = true
                    onDown()
                }
                .onEnded { _ in
                    guard held else { return }
                    held = false
                    onUp()
                }
        )
    }

    private var onAir: Bool {
        if case .recording = state { true } else { false }
    }

    private func remainingSeconds(at now: Date) -> Double {
        guard case .recording(let since) = state else { return 10 }
        return max(0, 10 - now.timeIntervalSince(since))
    }
}
```

`Entercom/App/SettingsSheet.swift`:

```swift
import SwiftUI

/// Display name + BLE ⇄ MPC switch. Saving restarts the transport.
struct SettingsSheet: View {
    @State var name: String
    @State var kind: TransportKind
    let save: (String, TransportKind) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text("SETTINGS")
                .font(Theme.operatorFont(20, bold: true))
                .tracking(5)

            Text("CALL SIGN").font(Theme.operatorFont(13)).tracking(3)
            TextField("Name", text: $name)
                .font(Theme.machineFont(17))
                .padding(10)
                .background(Theme.lcdGlass)
                .foregroundStyle(Theme.lcdText)
                .textFieldStyle(.plain)

            Text("RADIO").font(Theme.operatorFont(13)).tracking(3)
            HStack(spacing: 10) {
                ForEach(TransportKind.allCases) { option in
                    Button(option.label) { kind = option }
                        .buttonStyle(PlateButtonStyle(
                            fill: kind == option ? Theme.tan : Theme.oliveLight,
                            ink: kind == option ? Theme.oliveDark : Theme.paper
                        ))
                }
            }

            Spacer()
            Button("SAVE") { save(name, kind) }
                .buttonStyle(PlateButtonStyle(fill: Theme.tan, ink: Theme.oliveDark))
        }
        .foregroundStyle(Theme.paper)
        .padding(20)
        .frame(minWidth: 320, minHeight: 420)
        .background(Theme.olive.ignoresSafeArea())
    }
}
```

`Entercom/App/EntercomApp.swift`:

```swift
import SwiftUI

@main
struct EntercomApp: App {
    @State private var model = AppModel()

    var body: some Scene {
        WindowGroup {
            RootView(model: model)
                .task { await model.launch() }
                #if os(macOS)
                .frame(minWidth: 380, minHeight: 720)
                #endif
        }
    }
}

struct RootView: View {
    let model: AppModel

    var body: some View {
        if model.microphoneDenied || model.bluetoothDenied {
            PermissionNotice(microphone: model.microphoneDenied, bluetooth: model.bluetoothDenied)
        } else {
            RideView(model: model)
        }
    }
}

/// Full-screen block when a required permission is denied.
struct PermissionNotice: View {
    let microphone: Bool
    let bluetooth: Bool
    @Environment(\.openURL) private var openURL

    var body: some View {
        VStack(spacing: 20) {
            Text("PERMISSION NEEDED")
                .font(Theme.operatorFont(22, bold: true))
                .tracking(4)
            Text(message)
                .font(Theme.operatorFont(16))
                .multilineTextAlignment(.center)
            Button("OPEN SETTINGS") { openURL(settingsURL) }
                .buttonStyle(PlateButtonStyle(fill: Theme.tan, ink: Theme.oliveDark))
                .frame(maxWidth: 260)
        }
        .foregroundStyle(Theme.paper)
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Theme.olive.ignoresSafeArea())
    }

    private var message: String {
        switch (microphone, bluetooth) {
        case (true, true): "Entercom needs the microphone and Bluetooth to talk to your group."
        case (true, false): "Entercom needs the microphone to send voice clips."
        default: "Entercom needs Bluetooth to find nearby riders."
        }
    }

    private var settingsURL: URL {
        #if os(iOS)
        URL(string: "app-settings:")!
        #else
        URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy")!
        #endif
    }
}
```

- [ ] **Step 7: Generate and build both targets**

```bash
cd Entercom && xcodegen generate -q
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer xcodebuild -project Entercom.xcodeproj -scheme EntercomMac \
  -destination 'platform=macOS' -derivedDataPath build -allowProvisioningUpdates build 2>&1 | grep -E "error:|BUILD"
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer xcodebuild -project Entercom.xcodeproj -scheme Entercom \
  -destination 'platform=iOS,id=00008120-001824A63AF3C01E' -derivedDataPath build -allowProvisioningUpdates build 2>&1 | grep -E "error:|BUILD"
```

Expected: `** BUILD SUCCEEDED **` twice. (If the phone is unavailable, `-destination 'generic/platform=iOS'` proves compilation; the device build is still needed before Task 12.)

- [ ] **Step 8: Commit**

```bash
git add Entercom
git commit -m "walkie-talkie: Entercom app for iOS + macOS (Ride screen, settings, wiring)"
```

---

### Task 12: Device checklist (iPhone ↔ Mac), BLE then MPC

Needs the user's hands for the phone. Run it with them, one item at a time.

- [ ] **Step 1: Install and launch both**

```bash
cd Entercom
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer xcrun devicectl device install app \
  --device 9705445C-ACC2-5AF4-9593-BF3342EDF640 build/Build/Products/Debug-iphoneos/Entercom.app
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer xcrun devicectl device process launch \
  --terminate-existing --device 9705445C-ACC2-5AF4-9593-BF3342EDF640 com.beprajwal.entercom
open build/Build/Products/Debug/Entercom.app
```

First launch: allow microphone and Bluetooth (and local network on iOS) on both devices. A free-team build may need Settings → General → VPN & Device Management → Trust on the phone.

- [ ] **Step 2: BLE pass** — both on BLE (default). Wait for each roster to show the other's name.

| # | Check | Pass when |
|---|---|---|
| 1 | Hold PTT ~3 s on iPhone, release | Mac plays it; Mac LCD `‹NAME› · 3.0 S CLIP`; iPhone LCD `YOU · 3.0 S CLIP` |
| 2 | Same from Mac → iPhone | iPhone plays it |
| 3 | Tap each of the 6 presets on iPhone | Mac speaks each ("Turning left", …) |
| 4 | Send an 8 s clip from Mac; tap HAZARD on Mac 2 s after release | iPhone: clip starts, pauses, "Hazard", clip resumes from where it paused |
| 5 | Hold PTT past 10 s | Auto-sends at the cap; ON AIR ends on its own |
| 6 | Walk the phone out of range, then back | Roster empties ("NO PEERS"), then refills unaided |
| 7 | Lock the iPhone; send a clip and a preset from the Mac | iPhone plays both while locked |

- [ ] **Step 3: MPC pass** — SET → RADIO: MPC → SAVE on **both** devices. The roster refills via MPC (badge shows MPC). Repeat checks 1–7. (Check 8 below covers switching mid-session.)

- [ ] **Step 4: Switch mid-session** — with clips flowing on MPC, switch both back to BLE and send a clip.

| # | Check | Pass when |
|---|---|---|
| 8 | Transport switch mid-session | Roster empties then refills on the new transport; next clip plays |

- [ ] **Step 5: Record results**

Append to `docs/superpowers/specs/2026-10-19-walkie-talkie-design.md` a `## Results (YYYY-MM-DD)` section: the 8 checks × {BLE, MPC} as PASS/FAIL with a note for every FAIL, plus anything learned (e.g. clip audio quality at 8 kbps, BLE vs MPC connect time). Any FAIL becomes a fix task before declaring the slice done.

```bash
git add docs/superpowers/specs/2026-10-19-walkie-talkie-design.md
git commit -m "walkie-talkie: on-device results (BLE + MPC)"
```

**Done** = 40 unit tests green and all 8 checks pass on both transports.
