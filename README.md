<p align="center">
  <img src="docs/brand/entercom-banner.png" alt="Entercom — offline group radio for riders, phone to phone" width="100%">
</p>

# Entercom

Offline, internet-free group comms for cyclists. Riders talk to each other over a phone-to-phone radio link: hold-to-talk voice clips and one-tap presets ("HAZARD", "STOPPING", "LEFT"…) that the receiving phone speaks aloud. No accounts, no servers, no cell signal needed.

**Status:** building milestone **M1 · Walkie-talkie slice** — an iPhone and a Mac talking over Bluetooth LE or MultipeerConnectivity, single hop. Android is deferred until there's hardware to test on. Track progress on the [project board](https://github.com/users/beprajwal/projects/2) and [milestones](https://github.com/beprajwal/entercom/milestones).

## How it works

```
App (SwiftUI, iOS + macOS)        Ride screen: roster, traffic LCD, presets, PTT
  │
  ├── EntercomVoice   mic → 16 kHz → Opus 8 kbps clip; decode → playback queue; presets → TTS
  ├── EntercomBLE     Transport over BLE GATT (dual role, chunked frames)
  ├── EntercomMPC     Transport over MultipeerConnectivity
  │
  └── EntercomCore    32-byte envelope + payloads, dedup, Transport protocol, Messenger
```

- **Swappable radio.** The message layer only sees *links* that carry whole *frames*. BLE and MPC are interchangeable behind one `Transport` protocol (toggle in Settings); each adapter does its own chunking.
- **Voice that fits a phone radio.** Opus at 8 kbps makes a 10 s clip ~10 KB — a fraction of a second per hop at the ~150–230 kbps measured over BLE.
- **Wire format is fixed and tested.** A golden byte fixture pins the 32-byte header, so a future Kotlin implementation can match it exactly.

## Repository layout

| Path | What |
|---|---|
| `Entercom/` | The app: xcodegen `project.yml`, `App/` (shared iOS + macOS sources), `Packages/EntercomKit/` (Core, BLE, MPC, Voice) |
| `docs/superpowers/specs/` | Design specs — v1 vision and the current walkie-talkie slice |
| `docs/superpowers/plans/` | Implementation plans, task by task |
| `docs/design/` | "Field Radio" UI design language + interactive HTML prototype |
| `docs/brand/` | Logo (diagonal relay mark, SVG), README banner, social card, app icon master, and `render.swift` that regenerates every raster |
| `DESIGN.md` | Transport landscape and why BLE is the backbone |
| `SPIKE-0*.md`, `spikes/` | Feasibility spikes and their probe apps |
| `Android/` | The Android port (Gradle, Kotlin): pure-JVM `core` and `loop` modules so far, mirroring EntercomCore and EntercomLoop |
| `fixtures/` | Golden vectors (JSON) written by the Swift tests and checked by both the Swift and the Kotlin suites, so both platforms pin the same wire bytes |
| `scripts/check-fixtures.sh` | Regenerates `fixtures/` from Swift, fails on drift, then runs the Kotlin suites |

## Build and run

Requirements: Xcode 26+, [xcodegen](https://github.com/yonaskolb/XcodeGen) (`brew install xcodegen`).

```bash
# Unit tests (no devices needed)
cd Entercom/Packages/EntercomKit && swift test

# Generate the Xcode project, then build the Mac app
cd Entercom && xcodegen generate
xcodebuild -project Entercom.xcodeproj -scheme EntercomMac -destination 'platform=macOS' -derivedDataPath build build
open build/Build/Products/Debug/Entercom.app

# iPhone (name the device, or provisioning fails with a free team)
xcodebuild -project Entercom.xcodeproj -scheme Entercom \
  -destination 'platform=iOS,id=<device UDID>' -derivedDataPath build -allowProvisioningUpdates build
```

If `xcode-select` points at the Command Line Tools, prefix commands with `DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer`. Signing uses `DEVELOPMENT_TEAM` in `Entercom/project.yml` — change it to your own team.

Two devices on the same transport find each other automatically; each shows the other's call sign in the roster. Hold the big plate to talk.

### Android

Requirements: JDK 17 and the Android SDK command-line tools (platform 35); no Android Studio, no NDK.

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
cd Android && ./gradlew test     # JVM unit tests, every module, against fixtures/
./gradlew check                  # also fails if core or loop imports android.*
```

After a change to a Swift wire format, regenerate the golden vectors and review the diff: `ENTERCOM_WRITE_FIXTURES=1 swift test --filter Fixtures` in `Entercom/Packages/EntercomKit`, or `scripts/check-fixtures.sh` to regenerate, check and run both suites.

## Spike results so far

| Spike | Result |
|---|---|
| [SPIKE-01](SPIKE-01-ble-throughput.md) BLE throughput, iPhone ↔ Mac | **Pass** on every bar: 218–232 kbps, 0% loss, MTU 512, connects in 1.2–2.7 s, works with the iPhone locked, reconnects unaided. iPhone ↔ Android still untested. |
| [SPIKE-02](SPIKE-02-wifi-aware.md) Wi-Fi Aware booster | Blocked: the entitlement needs a paid Apple Developer account. |
| SPIKE-03 wake word in wind | Not started; only gates the hands-free tier. |

## Roadmap

1. **M1 · Walkie-talkie slice** — iPhone ↔ Mac, PTT + presets, BLE/MPC *(in progress)*
2. **M2 · Multi-hop mesh** — flood relay, ACKs, store-and-forward, K-nearest scatternet, roster
3. **M3 · Group & security** — QR pairing, AES-GCM with a group key
4. **M4 · Full v1 app** — remaining screens, earcons, button-gated voice
5. **M5 · Field ride** — 3+ riders on bikes
6. **Android** — same wire format, blocked on hardware
