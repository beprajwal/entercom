<p align="center">
  <img src="docs/brand/entercom-banner.png" alt="Entercom — offline group radio for riders, phone to phone" width="100%">
</p>

# Entercom

[![CI](https://github.com/beprajwal/entercom/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/beprajwal/entercom/actions/workflows/ci.yml)

Offline, internet-free group comms for cyclists. Riders talk to each other over a phone-to-phone radio link: hold-to-talk voice clips and one-tap presets ("HAZARD", "STOPPING", "LEFT"…) that the receiving phone speaks aloud. No accounts, no servers, no cell signal needed.

**Status:** building milestone **M1 · Walkie-talkie slice** — an iPhone and a Mac talking over Bluetooth LE or MultipeerConnectivity, single hop. The Android port has merged BLE and loop management; voice passes its host gate and awaits the refactored codec's device verification. See [Android voice verification](docs/android/A5-VOICE-VERIFICATION.md). Track progress on the [project board](https://github.com/users/beprajwal/projects/2) and [milestones](https://github.com/beprajwal/entercom/milestones).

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
| `Android/` | The Android port (Gradle, Kotlin): pure rules in `core` and `loop`, BLE transport in `ble`, voice capture/playback and Opus in `voice`, the `ui` kit and `catalog`, and the service-owned loop/Talk app |
| `scripts/factory/`, `.claude/skills/factory/` | The software factory: issue queue by lane, the local gate that stands in for CI, the upkeep report, and the `/factory` skill that takes issues to reviewed pull requests |
| `fixtures/` | Golden vectors (JSON) written by the Swift tests and checked by both the Swift and the Kotlin suites, so both platforms pin the same wire bytes |
| `scripts/check-fixtures.sh` | Regenerates `fixtures/` from Swift, fails on drift, then runs the Kotlin suites |

## Build, test, release

Requirements: Xcode 26+, [xcodegen](https://github.com/yonaskolb/XcodeGen) (`brew install xcodegen`); for Android, JDK 17 (`brew install openjdk@17`) and the Android SDK command-line tools. The `Makefile` wraps everything below; `make help` lists it. It sets `DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer`, so it works even when `xcode-select` points at the Command Line Tools.

```bash
make test                       # EntercomKit unit tests (swift test, no devices needed)
make build-ios build-mac        # unsigned builds, exactly as CI runs them
make install-ios DEVICE=14pm    # build with the team, install + launch (14pm, 13, or any UDID)
make install-mac                # build with the team, copy to /Applications, open
make install-android ADB_CONNECT=192.168.1.20:5555   # adb install + launch (wireless adb)
```

Signing uses a free personal team (`DEVELOPMENT_TEAM` in `Entercom/project.yml`, or `TEAM=<id>` on the `make` line). Free-team installs expire after 7 days; install again to renew. `xcrun devicectl list devices` shows the connected phones. Two devices on the same transport find each other automatically; each shows the other's call sign in the roster. Hold the big plate to talk.

The default Android target installs `Android/app`. For the catalog use `make install-android ANDROID_MODULE=catalog ANDROID_APP_ID=com.beprajwal.entercom.catalog`; for the spike use `make install-android ANDROID_DIR=spikes/BLEProbeAndroid ANDROID_MODULE=app ANDROID_APP_ID=com.beprajwal.bleprobe`. Run `adb devices -l` first and use the current wireless debugging port; it changes between sessions. The [A3 Environment block](docs/superpowers/plans/2026-10-20-android-a3.md) documents pairing and device selection. `ANDROID_VARIANT=release` builds a release-signed APK with the local keystore (below); a phone that has the debug build must uninstall it first (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`). To go back to a lower `versionCode` (`INSTALL_FAILED_VERSION_DOWNGRADE`), use `adb install -r -d`.

### CI

**CI is manual for now.** GitHub Actions billing on this account blocks every job, so the workflows only run when started by hand (`gh workflow run ci.yml --ref <branch>`), and pushes and PRs create no runs. Check locally instead: `make test` runs the EntercomKit tests, `make ci-apple` runs everything the Apple job does, and `make build-android` runs the Android job. To switch CI back on once billing works, restore the `pull_request` / `push` triggers named at the top of each workflow file.

[`ci.yml`](.github/workflows/ci.yml) is built for every pull request and `main`. The repo is private, so macOS minutes cost 10x: a first job looks at the changed paths and the rest only run when they have to.

| Job | Runner | Runs when | What |
|---|---|---|---|
| Changes | Linux | always | classifies the changed paths; docs-only changes stop here |
| Apple | macOS 26, Xcode 26.6 | `Entercom/` changed | `swift test`, then `xcodegen` (and a check that the committed project matches `project.yml`), unsigned iOS app + widget and Mac app builds |
| Android | Linux, JDK 17 | `Android/` or `fixtures/` changed; `spikes/BLEProbeAndroid/` changed | `./gradlew assembleDebug testDebugUnitTest` per project |
| CI status | Linux | always | fails if any job that ran failed; the one check to require |

A newer push to the same PR cancels the run in progress. Dependabot opens weekly PRs for the pinned actions and the Gradle dependencies.

### Releases

```bash
make release VERSION=0.2.0      # checks main is clean and pushed, runs the tests, then tags v0.2.0 and pushes the tag
```

While CI is manual, start the release on the tag yourself: `gh workflow run release.yml --ref v0.2.0`. (Once the tag trigger is back, pushing the tag starts it.) [`release.yml`](.github/workflows/release.yml) builds and attaches to a GitHub Release:

- **Android:** a release-signed APK, installed with `adb install -r` (no Play Store).
- **macOS:** `Entercom.app`, ad-hoc signed and zipped. It is not notarized, so Gatekeeper wants right-click → Open (or Privacy & Security → Open Anyway), or `xattr -dr com.apple.quarantine Entercom.app`. Without a signing team it can't use the keychain, so loops can't be saved; use `make install-mac` for that.
- **iOS:** no IPA (it can't be signed without a paid Apple account). The release notes explain building from source with `make install-ios`.

The marketing version / `versionName` comes from the tag, the build number / `versionCode` from the workflow's run number plus `BUILD_NUMBER_OFFSET` in `release.yml`. Android won't update an app to a lower `versionCode`, so the build number must only grow. If the workflow is ever deleted and recreated, its run number restarts at 1: raise the offset past the last released build first. A final release (`v1.2.0`) lists every change since the previous final release, including those already in its `-rc` tags. The notes carry a changelog of the commits since the last tag, grouped by prefix (`app:`, `core:`, `ble:` …). Run it on a branch instead of a tag for a dry run that builds everything and publishes nothing.

Android release signing lives outside the repo: the keystore is `~/.entercom-release/entercom-release.jks` and its passwords are in `~/.entercom-release/entercom-release.env` on the maintainer's Mac. CI gets them from the `ANDROID_KEYSTORE_B64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` secrets of the `android-release` environment, which only `v*` tags may deploy to. Only a run on a `v*` tag that is on `main` uses them. A dry run from a branch signs with a throwaway keystore made in the job (its APK is named `-dryrun`), so branch code never runs next to the real key. A published APK must carry the release certificate, whose SHA-256 is pinned in `release.yml`. Gradle reads them from the environment through [`scripts/android/release.init.gradle`](scripts/android/release.init.gradle), so no build file holds them. **Losing the keystore means future APKs can't update installed ones**: members would have to uninstall and reinstall.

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
