# Entercom for Android

The Android port of EntercomKit, module for module (spec: `docs/superpowers/specs/2026-10-20-android-design.md`). A phone running it is a full member of a loop alongside iPhones and Macs, so every wire format is byte-identical to iOS.

## Modules

| Module | Mirrors | What |
|---|---|---|
| `core` | EntercomCore | Bytes and CRC-16, the 32-byte envelope, payload codecs (text preset, hello, presence, ack, voice clip), dedup cache, roster, loop tags, the `PayloadSealer` interface |
| `loop` | EntercomLoop | HKDF and AES-GCM helpers, `LoopCipher`, the loop model, invites v1/v2, loop config and loop end messages, pairing code, PBKDF2 secret, X25519 handshake and frames |

Both are pure JVM code: no `android.*` imports (`./gradlew check` enforces it), so the host-JVM unit tests exercise exactly what ships. Crypto is JCA plus Tink for X25519 and Ed25519 (spec §4). The `ble`, `voice`, `listen` and `app` modules come in later milestones.

## Tests

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
./gradlew test      # every module
./gradlew check     # tests + the android.* import guard
```

The suites read the golden vectors in `../fixtures/` (Gradle passes the path as the `entercom.fixtures` system property): every case must match byte for byte, rejections included. Each module also carries the Swift unit tests ported one for one.

## Regenerating the golden vectors

The Swift tests are the source of truth. After a wire change on iOS:

```bash
cd ../Entercom/Packages/EntercomKit
ENTERCOM_WRITE_FIXTURES=1 swift test --filter Fixtures   # rewrite fixtures/*.json
git diff ../../../fixtures                              # review what moved
```

Without `ENTERCOM_WRITE_FIXTURES` the same Swift tests fail on any drift, so a change that moves bytes can't land unnoticed. `../scripts/check-fixtures.sh` regenerates, fails on a diff, then runs these suites.
