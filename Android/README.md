# Entercom for Android

The Android port of EntercomKit, module for module (spec: `docs/superpowers/specs/2026-10-20-android-design.md`). A phone running it is a full member of a loop alongside iPhones and Macs, so every wire format is byte-identical to iOS.

## Modules

| Module | Mirrors | What |
|---|---|---|
| `core` | EntercomCore | Bytes and CRC-16, the 32-byte envelope, payload codecs (text preset, hello, presence, ack, voice clip), dedup cache, roster, loop tags, the `PayloadSealer` interface; the message layer: `Messenger` (relay, reliable tier, store-and-forward, sealing, verified links, hello retry, freshness), the `Transport` seam, `LoopbackTransport`, `CompositeTransport`, `ExpiringStore` and the `EntercomLog` channels |
| `ui` | `Theme.swift`, `LoopUI.swift`, `ScreenScaffold.swift` | The Field Radio design system in Compose (spec §10): colour tokens (System / Light / Dark), Chakra Petch and Fragment Mono, spacing, and the shared components (plates, LCD, headers, scaffold, rockers, key grid, member plates, QR, camera overlays) |
| `catalog` | — | Debug-only app showing every `ui` component in every state, light and dark, plus a static T1 Talk screen for comparing against the A6 boards |
| `loop` | EntercomLoop | HKDF and AES-GCM helpers, `LoopCipher`, the loop model, invites v1/v2, loop config and loop end messages, pairing code, PBKDF2 secret, X25519 handshake and frames |

`core` and `loop` are pure JVM code (`core` on `kotlinx-coroutines-core`): no `android.*` imports (`./gradlew check` enforces it), so the host-JVM unit tests exercise exactly what ships. Crypto is JCA plus Tink for X25519 and Ed25519 (spec §4). The `ble`, `voice`, `listen` and `app` modules come in later milestones.

## Tests

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
./gradlew test      # every module
./gradlew check     # tests + the android.* import guard
```

The suites read the golden vectors in `../fixtures/` (Gradle passes the path as the `entercom.fixtures` system property): every case must match byte for byte, rejections included. Each module also carries the Swift unit tests ported one for one.

The messenger suites (`core`'s `MessengerTest`, `RelayTest`, `ReliableTest`, `HelloRetryTest`, `PropertyTest`, …) run on `kotlinx-coroutines-test` virtual time: every messenger, transport and the mesh simulator (`MeshSim`, in `core`'s test sources, sealing with the real `LoopCipher`) share one `StandardTestDispatcher`, so a relay wait or a two-minute hello back-off costs nothing and every run repeats exactly. `TestSupport.kt` has the rules: `runMeshTest` (stops every transport when the body ends), a foreground `mesh()` scope for run loops and recorders (never `backgroundScope`, whose work `advanceUntilIdle()` skips), `until { }` for waiting and `idle()` for "nothing left to happen".

One test runs on a phone rather than the host: `PayloadVectorsDeviceTest` checks `payloads.json`'s trimming cases on Android's ICU-backed regex. Pair the phone for wireless debugging, `adb connect <ip>:<port>`, then:

```bash
./gradlew :core:connectedDebugAndroidTest   # report: core/build/reports/androidTests/connected/debug/index.html
```

## Regenerating the golden vectors

The Swift tests are the source of truth. After a wire change on iOS:

```bash
cd ../Entercom/Packages/EntercomKit
ENTERCOM_WRITE_FIXTURES=1 swift test --filter Fixtures   # rewrite fixtures/*.json
git diff ../../../fixtures                              # review what moved
```

Without `ENTERCOM_WRITE_FIXTURES` the same Swift tests fail on any drift, so a change that moves bytes can't land unnoticed. `../scripts/check-fixtures.sh` regenerates, fails on a diff, then runs these suites.

## UI kit screenshots

`./gradlew :ui:check` compares every component sheet against the goldens in `ui/src/test/screenshots` (Robolectric + Roborazzi, light and dark, plus a font-scale 2.0 sheet on a 360 dp phone). The goldens are recorded on macOS and Robolectric's text rasterisation differs per host OS, so the comparison only runs on macOS; elsewhere (Linux CI) the screenshot tests render without verifying. After an intended visual change, rewrite them and review the diff:

```bash
./gradlew :ui:testDebugUnitTest -Proborazzi.record=true
```

`./gradlew :catalog:testDebugUnitTest` renders catalog pages at the boards' 412 × 915 dp phone into `catalog/build/board-shots` for side-by-side review. On a device, `adb shell am start -n com.beprajwal.entercom.catalog/.CatalogActivity --es page talk --es appearance dark` opens a page directly (`page`: plates, lcd, rows, roster, qr, camera, form, talk; `state` for talk: hold, receiving, empty).
