# Entercom Walkie-Talkie Slice — Design Spec

Date: 2026-10-19
Status: approved (brainstorm session)
Parent: `2026-07-04-entercom-v1-design.md` (v1 spec). Evidence: `SPIKE-01-ble-throughput.md` (iOS↔Mac results).

## Summary

First buildable slice of Entercom: an iPhone and a Mac talk to each other over a swappable radio transport. Hold-to-talk voice clips (Opus) and six presets (spoken via TTS on arrival), single hop, on one multiplatform SwiftUI app. BLE and MultipeerConnectivity (MPC) both ship, one active at a time, chosen by an in-app toggle — proving the transport abstraction on real hardware.

## Context and decisions

The v1 spec is decomposed into sub-projects: 1 Core, 2 Transports, 3 Voice, 4 Group & security, 5 App, 6 Wake word (gated on SPIKE-03), 7 Field ride. This slice is a thin vertical cut through 1, 2, 3 and 5.

| Decision | Choice | Deviation from v1 spec? |
|---|---|---|
| Platform | iOS + macOS only; Android deferred (no hardware) | Yes — v1 is cross-platform; core stays platform-agnostic |
| Second test peer | The same app, built for macOS | — |
| Transports | BLE and MPC, one active at a time via toggle | Simultaneous best-link selection deferred |
| LoRa | Dropped from consideration | Yes — DESIGN.md design-space options 2/3 |
| Wire format | Fixed 32-byte binary header + opaque payload | Yes — v1 said CBOR |
| Voice codec | Opus 16 kHz mono, 8 kbps, via Apple AudioToolbox, behind a codec boundary | Yes — v1 said Codec2 3200 |
| Voice delivery | Whole clip sent on release; whole-clip playback | No |
| Hops | Single hop; TTL and dedup present, no relay | Flood deferred |

**Why Opus over Codec2:** SPIKE-01 measured 166–230 kbps on iOS, far above the 10–50 kbps cross-platform floor that motivated Codec2. Opus is built into AudioToolbox (no dependency, BSD) and available on Android, while Codec2 is LGPL-2.1, which complicates static linking into an iOS app. Opus encode → decode was verified on macOS on 2026-10-19: 8 kbps, 1 s of audio → 1,045 bytes, lowest available bitrate 6 kbps. If the iOS↔Android link floor turns out near 10 kbps, Codec2 returns as a second codec behind the same boundary.

## Out of scope

Multi-hop flooding, ACKs and retries, store-and-forward, QR pairing, group-key encryption, roster and presence beacons, earcons, button-gated voice, wake word, adaptive bitrate, Group setup and Settings screens, Android, sending audio while the iPhone is locked.

## 1. Architecture

```
Entercom/                          xcodegen project
├── App/                           one SwiftUI target, iOS + macOS
│   └── Ride screen, settings sheet, app wiring
└── Packages/
    ├── EntercomCore      pure Swift; no CoreBluetooth/MPC/AVFoundation
    │   ├── Envelope           32 B header + payload encode/decode
    │   ├── Transport          protocol, LinkInfo, TransportEvent
    │   ├── LoopbackTransport  in-memory pair, for tests
    │   └── Messenger          send to all links, inbound dedup, typed messages up
    ├── EntercomBLE       Transport over CoreBluetooth
    ├── EntercomMPC       Transport over MultipeerConnectivity
    └── EntercomVoice     capture → Opus → clip; clip → decode → playback queue; presets → TTS
```

Dependencies point downward only: App → Voice, BLE, MPC → Core. Core is tested with `swift test` over `LoopbackTransport`, no devices. The four modules are library targets of one SwiftPM package, `Entercom/Packages/EntercomKit`; target dependencies enforce the direction.

**Transport boundary.** A transport emits `linkUp(LinkInfo)`, `linkDown(LinkID)` and `frame(LinkID, Data)`, and accepts `send(frame, to: LinkID)`. `LinkInfo` carries the peer's node ID and capabilities: maximum frame size, approximate kbps, reliable or not. One frame is one whole envelope; each adapter does its own chunking and reassembly.

**Single hop.** Envelopes carry `ttl` and `msgId`, and inbound dedup is live, but `Messenger` never relays. Adding flooding later changes `Messenger` only.

**Spike code.** `spikes/` (BLEProbe, AwareProbe, MeasureCore) stays as reference. CoreBluetooth role and backpressure code from `BLEKit` is ported into `EntercomBLE`, not depended on.

## 2. Wire format

### Envelope header (32 bytes, big-endian)

| Offset | Size | Field | Notes |
|---|---|---|---|
| 0 | 1 | `version` | `1` |
| 1 | 1 | `type` | `1` voice clip, `2` preset, `3` hello |
| 2 | 1 | `ttl` | sent as `1` in this slice |
| 3 | 1 | `flags` | reserved, `0` |
| 4 | 8 | `msgId` | random; dedup key |
| 12 | 8 | `senderId` | random node ID, generated on first launch and persisted |
| 20 | 8 | `timestamp` | sender wall clock, ms since Unix epoch; display only, never used for ordering |
| 28 | 2 | `payloadLen` | ≤ 65,535 |
| 30 | 2 | `headerCRC` | CRC-16/CCITT-FALSE over bytes 0–29 |

A frame with a bad CRC, unknown `version`, unknown `type`, or a `payloadLen` that doesn't match the remaining bytes is dropped silently and counted in a debug counter.

### Payloads

- **Preset (`2`):** `presetId` (1 B). 1 stopping, 2 hazard, 3 puncture, 4 regroup, 5 left, 6 right. Hazard (2) preempts playback. The receiver maps the ID to text and speaks it.
- **Voice clip (`1`):** `codec` (1 B; `1` = Opus 16 kHz mono) · `frameMs` (1 B; `20`) · `packetCount` (2 B) · then per packet `len` (2 B) + bytes. A 10 s clip at 8 kbps is ~10 KB.
- **Hello (`3`):** `displayName`, UTF-8, ≤ 32 bytes. Sent by each side on link-up. Superseded by the roster sub-project.

### BLE chunking (adapter-internal)

Each GATT write or notification carries a 6-byte chunk header — `frameKey` (2 B), `index` (2 B), `count` (2 B) — followed by data, sized to the link's maximum write/update length. Reassembly is keyed by link and `frameKey`. Incomplete frames are discarded after 5 s. MPC sends each frame whole.

## 3. Transports

### BLE (`EntercomBLE`)

- Dual role on every device: advertise the service and scan for it simultaneously. GATT layout from SPIKE-01: `TX` write-without-response, `RX` notify, `CTRL` write.
- **Link identity and duplicates.** After connecting, the central writes its node ID to `CTRL`; the peripheral learns the peer's node ID from that write, the central from the peer's hello. If two links exist between the same pair, both sides keep the one where the lower node ID is central and drop the other.
- **Sending.** As central: `TX` writes without response, with `canSendWriteWithoutResponse` / `peripheralIsReady(toSendWriteWithoutResponse:)` backpressure. As peripheral: `RX` notifications via `updateValue`, retried on `peripheralManagerIsReady(toUpdateSubscribers:)`.
- **Drop:** rescan and reconnect automatically (proven in SPIKE-01).
- **Background:** `bluetooth-central` and `bluetooth-peripheral` modes on. Locked-iPhone receive was proven in SPIKE-01; locked-iPhone send is not a requirement for this slice.

### MPC (`EntercomMPC`)

- `MCNearbyServiceAdvertiser` + `MCNearbyServiceBrowser`, service type `entercom`, node ID in discovery info.
- Only the peer with the lower node ID sends invitations; invitations are auto-accepted.
- `MCSession` with `encryptionPreference: .required`. Frames sent with `.reliable`.
- `MCPeerID` → `LinkID`; `MCSessionState` connected/notConnected → `linkUp`/`linkDown`.

### Toggle

Switching BLE ⇄ MPC stops the active transport (all links go down) and starts the other. Core and Voice are unaware of the switch.

### Platform configuration

Both targets: `NSBluetoothAlwaysUsageDescription`, `NSMicrophoneUsageDescription`, `NSLocalNetworkUsageDescription`, `NSBonjourServices` (`_entercom._tcp`, `_entercom._udp`). iOS: `UIBackgroundModes` `bluetooth-central`, `bluetooth-peripheral`, `audio`. macOS: App Sandbox with Bluetooth, audio-input, and incoming/outgoing network entitlements.

## 4. Voice and UI

### Capture

- PTT press starts `AVAudioEngine` input → convert to 16 kHz mono Float32 → `AVAudioConverter` to Opus at 8 kbps, 20 ms packets, collected in memory.
- Release or the 10 s cap finalizes the clip and sends it as one message. Clips under 300 ms are discarded as accidental taps.
- iOS audio session: category `.playAndRecord`, mode `.default` (not `.voiceChat`, which routes like a phone call: mono call speaker at call volume — found on device), options `.allowBluetoothA2DP`, `.defaultToSpeaker`, `.duckOthers` (implies mixing, so the session can reactivate from the background while the rider's music plays). The category is set once at launch and never changed: changing it while an engine runs stops the engine and silently cuts the clip (found on device). Ducking comes from activation alone — the session is activated only while a clip/preset plays or the mic is live, and deactivated with `.notifyOthersOnDeactivation` when the playback queue goes idle (skipped while recording). If an engine configuration change stops the player (seen on its first start, and on route changes), the clip resumes where it stopped. macOS: microphone permission only.

### Playback

- Received clips are decoded whole, then enqueued. The queue is first-in, first-out; clips never interrupt each other.
- A hazard preset preempts: the current clip pauses, the hazard is spoken, the clip resumes from where it paused. Other presets queue in order.
- Presets are spoken with `AVSpeechSynthesizer` using the system voice.
- Own clips and presets are not played back locally.

### Ride screen

Follows `docs/design/ui-design-language.md` (Field Radio).

- Large PTT button; while held, the plate turns signal orange ("ON AIR") and a bar drains over the 10 s cap beside an LCD clock (no rounded forms, per Field Radio).
- Six-key preset grid.
- Status strip: active transport, connected peer names, link indicator.
- Last-heard line: "‹name› · 3 s clip · 12:04" or "‹name› · HAZARD"; outgoing failures show "not delivered".
- Settings sheet: BLE ⇄ MPC toggle, display name.

## 5. Error handling

| Case | Behaviour |
|---|---|
| No link | PTT and presets disabled; status strip shows "no peers" |
| Link drops mid-send | Send fails; last-heard line shows "not delivered"; no retry |
| Partial BLE frame | Discarded after 5 s; nothing plays |
| Bad CRC / unknown version or type / length mismatch | Dropped silently; debug counter incremented |
| Duplicate `msgId` | Dropped; dedup holds 500 IDs or 15 min, whichever is reached first |
| Microphone or Bluetooth permission denied | Full-screen notice with a link to Settings |
| Opus decode failure | Clip skipped and logged |

## 6. Testing

**Unit (`swift test`, no devices):**

- Envelope encode/decode round trips; a golden byte fixture (also the reference for a future Kotlin implementation); CRC, version, type and length rejection.
- Dedup: capacity and age eviction.
- `Messenger` over `LoopbackTransport`: link up/down, send to all links, dedup across links, hello handling.
- BLE chunker, extracted as pure logic: split/reassemble round trip, out-of-order chunks, 5 s timeout, interleaved frames from two senders.
- Voice clip format round trip.
- Opus encode → decode of a fixed tone: decoded sample count and signal energy within tolerance.
- Playback queue ordering and hazard preempt/resume, against a fake audio player.

**On device (manual checklist), iPhone ↔ Mac, first over BLE, then over MPC:**

1. PTT clip each direction plays intact.
2. Each of the six presets is spoken on the other side.
3. Hazard arriving mid-clip interrupts, then the clip resumes.
4. Holding past 10 s auto-sends at the cap.
5. Link drop (walk out of range) and automatic reconnect.
6. Toggle transport mid-session; talking works on the new transport.
7. iPhone locked: receives clips and presets.

The first plan task verifies Opus encode/decode on the iPhone itself before anything builds on it.

**Done** = unit tests green and the device checklist passes on both transports.
