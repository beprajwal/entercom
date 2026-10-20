# Entercom for Android

The Android port of EntercomKit, module for module (spec: `docs/superpowers/specs/2026-10-20-android-design.md`). A phone running it is a full member of a loop alongside iPhones and Macs, so every wire format is byte-identical to iOS.

## Modules

| Module | Mirrors | What |
|---|---|---|
| `core` | EntercomCore | Bytes and CRC-16, the 32-byte envelope, payload codecs (text preset, hello, presence, ack, voice clip), dedup cache, roster, loop tags, the `PayloadSealer` interface; the message layer: `Messenger` (relay, reliable tier, store-and-forward, sealing, verified links, hello retry, freshness), the `Transport` seam, `LoopbackTransport`, `CompositeTransport`, `ExpiringStore` and the `EntercomLog` channels |
| `ui` | `Theme.swift`, `LoopUI.swift`, `ScreenScaffold.swift` | The Field Radio design system in Compose (spec §10): colour tokens (System / Light / Dark), Chakra Petch and Fragment Mono, spacing, and the shared components (plates, LCD, headers, scaffold, rockers, key grid, member plates, QR, camera overlays) |
| `catalog` | — | Debug-only app showing every `ui` component in every state, light and dark, plus a static T1 Talk screen for comparing against the A6 boards |
| `loop` | EntercomLoop | HKDF and AES-GCM helpers, `LoopCipher`, the loop model, invites v1/v2, loop config and loop end messages, pairing code, PBKDF2 secret, X25519 handshake and frames, host/guest state machines, immutable loop library and transactional format-2 store |
| `ble` | EntercomBLE | BLE transport, CTRL handshake, link selection, foreign-device memory and chunk queues; pure rules behind `BleRadio`/`PairingPort`, with one shared Android GATT server, advertiser and throttled scanner for isolated loop/pairing leases |
| `voice` | EntercomVoice | Bounded codec operations, shared ring/capture, retained-sample recorder, ordered/urgent playback, rendered AudioTrack cursor, offline speech, deterministic Swift earcons and shared audio focus |
| `app` | AppModel / loop screens | `OnAirService` owns the loop library, Messenger and pairing; start, QR/code/URL confirmation, saved loops, key editing, leave/end, roster, LCD, preset keys and TTS. The A5 working tree adds service-owned hold-to-talk and voice settings; its backend integration awaits device verification. |

`core` and `loop` are pure JVM code (`core` on `kotlinx-coroutines-core`): no `android.*` imports (`./gradlew check` enforces it), so the host-JVM unit tests exercise exactly what ships. Crypto is JCA plus Tink for X25519 and Ed25519 (spec §4). The `ble` and `voice` modules keep their rules pure and isolate platform imports under `android` packages. `listen` arrives with wake phrases in A8.

The [A5 verification record](../docs/android/A5-VOICE-VERIFICATION.md) separates the passing host gate from pending codec/device evidence. Android capture uses one input and no focus lease; queued outputs/cues share transient focus, and offline speech checks installed voice metadata before selection.

## Tests

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
./gradlew test      # every module
./gradlew check     # tests + the android.* import guard
```

The suites read the golden vectors in `../fixtures/` (Gradle passes the path as the `entercom.fixtures` system property): every case must match byte for byte, rejections included. Each module also carries the Swift unit tests ported one for one.

The messenger suites (`core`'s `MessengerTest`, `RelayTest`, `ReliableTest`, `HelloRetryTest`, `PropertyTest`, …) run on `kotlinx-coroutines-test` virtual time: every messenger, transport and the mesh simulator (`MeshSim`, in `core`'s test sources, sealing with the real `LoopCipher`) share one `StandardTestDispatcher`, so a relay wait or a two-minute hello back-off costs nothing and every run repeats exactly. `TestSupport.kt` has the rules: `runMeshTest` (stops every transport when the body ends), a foreground `mesh()` scope for run loops and recorders (never `backgroundScope`, whose work `advanceUntilIdle()` skips), `until { }` for waiting and `idle()` for "nothing left to happen".

Device probes run on the paired phone: `core` has three payload/grapheme tests using Android ICU; `voice` has the six A3 Opus probes plus A5 capture, track and speech probes. Run `adb devices -l` first, connect the current wireless debugging port, and select one device:

```bash
ANDROID_SERIAL='<device serial>' ./gradlew :core:connectedDebugAndroidTest
ANDROID_SERIAL='<device serial>' ./gradlew :voice:connectedDebugAndroidTest
# Reports: <module>/build/reports/androidTests/connected/debug/index.html
```


AGP 9.4.1 can report a failed connected run after all tests pass when the selected serial is an IP address with a colon: its result lookup does not decode the escaped colon. Select the phone's mDNS serial from the device list instead (quote spaces and parentheses). This workaround was verified with a successful core run; do not change the test assertions or dependency versions.

The realme passed the three core device tests. Its Opus run passed five of six probes, and the committed Android fixture decodes successfully on the Mac. The ten-second timing probe remains a real failure: encode 1,481 ms, decode 1,949 ms, against unchanged <1 s assertions. The steady tone is 6,645 bytes at the configured 8 kbps VBR target. See the A3 execution notes for profiling and the documented size-tolerance correction.

## Install and logs

From the repository root, use `make install-android ADB_CONNECT=<ip>:<port>` for the app. The helper builds and selects the APK only inside `Android/app`; it cannot accidentally install the component catalog. Select the catalog explicitly with `ANDROID_MODULE=catalog ANDROID_APP_ID=com.beprajwal.entercom.catalog`.

Open START A LOOP to choose a name and six keys. INVITE · SHOW CODE displays an offline QR and a grouped one-use code. COPY copies the full `entercom://join/…` URL. START TALKING returns to the radio; LOOPS opens the saved-loop library, and the loop name opens its details.

To join, choose JOIN A LOOP and type the grouped code or paste the full invite URL in the same field. TURN ON CAMERA explicitly requests camera access; camera denial leaves code/URL entry usable, with OPEN SETTINGS for recovery. QR, pasted URL and external invite links show the loop name/template/six keys for confirmation before saving membership. Keep phones nearby for short-code pairing. These paths require no Internet or Google services.

Switching saves the new selection before replacing the radio runtime. LEAVE forgets only this phone's membership. Only the signing-key holder can END for everyone: phones that receive the signed ending delete their key, while this phone relays it for up to 30 seconds. Phones out of range may retain the loop. Past history contains no secret keys; removing history preserves ended-loop tombstones.

The public format-2 index is `filesDir/loops.json`. Per-loop AES-GCM wrapped key blobs live under `noBackupFilesDir/loop-keys`; signing seeds are separate, and invites/index never contain them. Writes install new keys before atomically replacing the index and remove orphans afterward. Missing/inaccessible/corrupt secrets are distinct recovery states; access errors never silently reset the library. The index and blobs are excluded from backup and transfer. See the Android design spec for API 33/34 application unlock guards and API 35 unlocked-required signing wrappers.

A4 host tests include pairing/library/store fault paths, shared BLE ownership, QR decoding, service/navigation recreation and native screen renders. Device signoff is separate: persistent start/switch/restart, code and QR joins both directions, shared scan-response discovery beside live traffic, config propagation, signed end/leave and lock/Keystore recovery remain the checklist in A4 Task 15. A host fake or rendered camera fixture does not establish those hardware results.

Capture the app's channels with:

```bash
adb -s '<device serial>' logcat -v time -s Entercom.ble:V Entercom.messenger:V Entercom.lifecycle:V
```

## Opus fixture round trip

`fixtures/opus.json` contains genuine Swift-encoded packets; the realme instrumentation test checks their length, RMS and tone pitch. `fixtures/opus-android.json` contains genuine realme-encoded packets, checked by Swift's `OpusCodecTests.decodesTheRealmesPackets`. No fixture is synthesized to stand in for a device run.

Gradle normally uninstalls a library test APK after a connected run, removing its external files. To retrieve a fresh Android fixture, install the built test APK and run its writer directly before pulling:

```bash
adb -s '<device serial>' install -r voice/build/outputs/apk/androidTest/debug/voice-debug-androidTest.apk
adb -s '<device serial>' shell am instrument -w -r \
  -e class 'com.beprajwal.entercom.voice.OpusCodecDeviceTest#writesAndroidFixture' \
  com.beprajwal.entercom.voice.test/androidx.test.runner.AndroidJUnitRunner
adb -s '<device serial>' pull \
  /sdcard/Android/data/com.beprajwal.entercom.voice.test/files/opus-android.json ../fixtures/opus-android.json
cd ../Entercom/Packages/EntercomKit
swift test --filter OpusCodecTests
```

Commit the pulled file only after reverse decoding succeeds. Re-run the complete device suite separately; a passing fixture subset does not hide an open timing failure.

## Regenerating the golden vectors

The Swift tests are the source of truth. After a wire change on iOS:

```bash
cd ../Entercom/Packages/EntercomKit
ENTERCOM_WRITE_FIXTURES=1 swift test --filter Fixtures   # rewrite Swift-owned fixtures/*.json
git diff ../../../fixtures                              # review what moved
```

Without `ENTERCOM_WRITE_FIXTURES` the same Swift tests fail on any drift, so a change that moves bytes can't land unnoticed. `../scripts/check-fixtures.sh` regenerates, fails on a diff, then runs these suites.

## UI kit screenshots

`./gradlew :ui:check` compares every component sheet against the goldens in `ui/src/test/screenshots` (Robolectric + Roborazzi, light and dark, plus a font-scale 2.0 sheet on a 360 dp phone). The goldens are recorded on macOS and Robolectric's text rasterisation differs per host OS, so the comparison only runs on macOS; elsewhere (Linux CI) the screenshot tests render without verifying. After an intended visual change, rewrite them and review the diff:

```bash
./gradlew :ui:testDebugUnitTest -Proborazzi.record=true
```

`./gradlew :catalog:testDebugUnitTest` renders catalog pages at the boards' 412 × 915 dp phone into `catalog/build/board-shots` for side-by-side review. On a device, `adb shell am start -n com.beprajwal.entercom.catalog/.CatalogActivity --es page talk --es appearance dark` opens a page directly (`page`: plates, lcd, rows, roster, qr, camera, form, talk; `state` for talk: hold, receiving, empty).


The app's loop screens render with `:app:testDebugUnitTest --tests '*LoopBoardShotsTest' --tests '*LibraryBoardShotsTest'`; output is `app/build/loop-board-shots`. These include both themes and 360 dp/font-scale 2 cases. Rendered system bars, camera frames and keyboard space are host fixtures, not device measurements.
