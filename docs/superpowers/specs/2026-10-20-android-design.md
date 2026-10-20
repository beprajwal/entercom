# Android — Design Spec

Date: 2026-10-20
Status: draft for review (architecture + phasing; A1 plan in `docs/superpowers/plans/2026-10-20-android-a1.md`)
Parents: `2026-10-19-walkie-talkie-design.md` (M1 wire format), `2026-10-19-m2.1-relay-design.md`, `2026-10-19-m2.2-reliable-design.md`, `2026-10-19-m2.3-links-design.md`, `2026-10-19-m3-loops-design.md`, `2026-10-20-m4-locked-design.md`. Evidence: `SPIKE-01-ble-throughput.md` (SPIKE-01b, iPhone ↔ realme pass), `spikes/BLEProbeAndroid`. Milestone **Android**. Issue: #34.

## Summary

An Android app that is a full member of an Entercom loop: same 32-byte envelope, same sealing, same relay / ACK / store-and-forward rules, same loop invites and pairing, same Opus clips, same earcons, and a Compose UI in the Field Radio language. The radio is **BLE only**. A Kotlin port of EntercomKit, module for module, proven against JSON test vectors exported from the Swift tests so both code bases pin the same bytes. Target hardware: realme C51 (RMX3830, Android 15, Unisoc T612). minSdk 33.

## Decisions

| Decision | Choice | Why |
|---|---|---|
| Transport | **BLE only** now. The transport layer is a `Transport` interface behind a `CompositeTransport`, exactly as on iOS, so a second radio slots in later (§13) | User decision 2026-10-20. Wi-Fi Aware: the realme C51 lacks `android.hardware.wifi.aware` and iOS 26's `WiFiAware` needs a paid-account entitlement. MPC is Apple-only |
| Wire format | Fixed; byte-identical to iOS. Android must pass the same golden fixtures | Interop in one loop with iPhones and the Mac |
| Roles on BLE | Dual role. Android always advertises (so a locked iPhone, which scans by service UUID, can connect as central); Android scans and connects as central by the same lower-ID-is-central rule as iOS | SPIKE-01b verdict: a locked iPhone's service UUID sits in the overflow area Android can't filter on |
| Modules | Kotlin modules mirroring EntercomKit: `core`, `loop`, `voice`, `ble`, `listen`, `app` | Same seams, same tests, same names |
| Crypto | JCA for AES-GCM, HMAC, PBKDF2, SHA-256; **Tink** (`tink-android`, pure Java `subtle` classes) for X25519 and Ed25519; HKDF written by us (RFC 5869, 40 lines) | **Decided (user, 2026-10-20): Tink approved.** API 33's JCA has no raw-key X25519/Ed25519; see §4 |
| Opus | **MediaCodec** (`c2.android.opus.encoder` / `c2.android.opus.decoder`, both present on the realme), **no NDK**. 16 kHz mono in, the iOS packetisation (20 ms / 320 frames, 8 kbps), CSD/OpusHead stripped on encode and synthesised on decode, verified against the Opus golden fixtures both ways. A phone without an encoder is decode-only with a `VOICE SEND UNSUPPORTED` state — never a libopus fallback | **Decided (user, 2026-10-20).** Byte-compatibility plan in §5 |
| Audio | `AudioAttributes` navigation-guidance speech + transient-may-duck focus; the OS ducks other apps | Replaces the iOS `DuckCycle`; Android's focus model does the ducking for us |
| Background | Foreground service, `connectedDevice` type always while a loop is on air, `microphone` type added for standby/wake; battery-optimisation exemption requested; partial wake lock while on air | Android 14+ FGS rules; Doze; realme background killing |
| Lock screen | Ongoing notification with TALK + two keys (lock-screen visible), Quick Settings TALK tile; TALK is **tap to start / tap to stop with the 10 s cap**, as on the iOS card | **Decided (user, 2026-10-20).** Android's equivalents of the Live Activity and Control |
| Earbud / media button | `MediaSession` media-button trigger stays **BETA, off by default**, matching iOS (shelved there, #66) | **Decided (user, 2026-10-20)** |
| Locked iPhone discovery | Rely on the **~25–30 s lonely fallback** (M2.3 §3): the locked iPhone connects to the always-advertising Android as central. **No overflow-area scan-filter work** | **Decided (user, 2026-10-20).** §2.3.1 |
| Wake word | **On-device `SpeechRecognizer` first (BETA)** (segmented session, API 33) behind a `Recogniser` interface; Vosk only as a fallback if the realme's recogniser proves poor; ship without it if SPIKE-03 fails on Android | **Decided (user, 2026-10-20).** §2.5 |
| UI | Jetpack Compose, no Material components; Field Radio tokens, Chakra Petch + Fragment Mono bundled, `CutCornerShape` plates, System / Light / Dark | Mirror the iOS screens |
| QR scanning | **ZXing** `core` (offline, no GMS) over CameraX; ZXing `QRCodeWriter` for the plate | **Decided (user, 2026-10-20)** |
| Battery optimisation | Exemption asked on the **first "on air"**, preceded by an explanation screen (P1-b) | **Decided (user, 2026-10-20).** §7 |
| Project | `Android/` at the repo root, `applicationId` and package `com.beprajwal.entercom` | **Decided (user, 2026-10-20)** |
| Distribution | adb sideload only; no Play signing | **Decided (user, 2026-10-20)** |
| Toolchain | JDK 17 (Homebrew), Android SDK 35/36 at `/opt/homebrew/share/android-commandlinetools`, Gradle 9.8, AGP 9.x built-in Kotlin, adb over Wi-Fi, no Android Studio, **no NDK** | As the spike |

## 1. Architecture

```
Android/                                 Gradle project, applicationId com.beprajwal.entercom
├── app/            Compose UI, AppModel, foreground service, notification, QS tile, settings
├── listen/         wake word + command window on an on-device recogniser     → voice, core
├── voice/          MediaCodec Opus, AudioRecord/AudioTrack, TTS, earcons, queue → core
├── ble/            Transport over android.bluetooth GATT; pairing radio       → core
├── loop/           LoopCipher, invites, pairing handshake, loop library/store → core
└── core/           envelope, payloads, dedup, roster, Messenger, Transport, LoopTags, sealer interface
```

Dependencies point downward only, enforced by Gradle module dependencies. `core`, `loop` and the pure half of `voice` import nothing from `android.*` (a Gradle check task greps for `import android` and fails the build), so their unit tests run on the host JVM in seconds and the mesh simulator runs there too. `ble`, `listen`, the Android half of `voice` and `app` are the only modules that touch the platform; their logic is kept in pure classes (`LinkSelector`, `BLELinkRules`, `Chunker`, `PlaybackQueue`, `LockedTalkState`) exactly as on iOS, with the platform callbacks feeding them.

All modules are `com.android.library` (the app is `com.android.application`) so one AGP 9 built-in Kotlin compiles everything and no separate Kotlin Gradle plugin version has to be kept in step. JUnit 4 + `kotlin.test` + `kotlinx-coroutines-test`, as the spike.

### 1.1 Threading and coroutine model (Swift → Kotlin)

| Swift (EntercomKit) | Kotlin (Android) |
|---|---|
| `actor Messenger` | `class Messenger` whose state is confined to one `CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))`; every public suspend entry point `withContext`s onto it |
| `AsyncStream<TransportEvent>` (single consumer, finishes after `stop()`) | `Channel<TransportEvent>(UNLIMITED)` exposed as `ReceiveChannel`; closed by `stop()` |
| `MessengerEvent` stream | `ReceiveChannel<MessengerEvent>` (a `Channel(UNLIMITED)`, single consumer, closed when `run()` ends — Swift's stream finishes too and yields from synchronous code); the app wraps it with `receiveAsFlow()` if it wants a `Flow` |
| Injectable `sleep`, `relayDelay`, clocks | No injectable sleeper: the messenger waits with plain `delay()` on its own dispatcher, and tests inject a `StandardTestDispatcher`, whose virtual time replaces the Swift `VirtualScheduler` (it fires the earliest wait only once nothing else is runnable). Clocks are lambdas, `monotonicSeconds: () -> Double` and `wallClockMillis: () -> Long` (as A1's `Roster`/`DedupCache` take seconds); `core`'s default monotonic clock is `System.nanoTime() / 1e9`, and `app` passes `SystemClock.elapsedRealtime()`. Durations are `Long` milliseconds (`delay`'s unit), relay delay and ACK jitter `() -> Long` |
| `nonisolated` lock-backed queries (`isVerified`, `isSolePath`) | A `ReachabilityView` as in Swift: a lock-guarded copy written by the Messenger on every change, read from any thread; counters are `@Volatile`, `pendingTasks` an `AtomicInteger` |
| `DispatchQueue("entercom.ble")` confining CoreBluetooth | One `HandlerThread("entercom.ble")` → `Handler`; every GATT / scan / advertise callback and every public call `post`s onto it. All BLE state lives on that thread |
| `@MainActor` audio and playback classes | `Dispatchers.Main.immediate`; `AudioRecord` read loop on its own thread feeding the `InputRing` |
| `Task` cancellation | structured `Job`s; a stopped transport cancels its scope |
| Monotonic time `systemUptime` (stops in sleep) | `SystemClock.elapsedRealtime()` (keeps counting through deep sleep — the M4 "presence interval on the wall clock" workaround is unnecessary) |

### 1.2 Transport boundary and the composite

`core` defines exactly the iOS seam:

```kotlin
data class LinkId(val raw: String)
data class LinkCapabilities(val maxFrameBytes: Int, val approxKbps: Int, val reliable: Boolean)
data class LinkInfo(val id: LinkId, val capabilities: LinkCapabilities, val peer: NodeId?)
sealed interface TransportEvent { LinkUp(info); LinkDown(id); Frame(id, bytes) }
interface Transport { val events: ReceiveChannel<TransportEvent>; fun start(); fun stop(); suspend fun send(frame: ByteArray, to: LinkId) }
interface SuspendableTransport : Transport { fun pause(); fun resume() }
```

`CompositeTransport` is ported from `EntercomCore/CompositeTransport.swift` in A2 (one logical link per node, preferred member, failover on send error, `suspend(member:)`/`resume`, `linkCount(to:excludingMember:)`), even though BLE is its only member for now. The app always wires the composite, never `BLETransport` directly, so adding Wi-Fi Aware later (§13) changes no app or Messenger code. Ordering guarantee (`LinkUp` before any `Frame`, nothing after `LinkDown`) is a documented contract tested by `LoopbackTransport` tests.

## 2. Port inventory

Byte-compatibility points are the things a fixture pins; everything else is behaviour the ported tests pin.

### 2.1 `core` ← EntercomCore

| Swift | Kotlin | Byte-compatibility points |
|---|---|---|
| `NodeID` (UInt64, random 1…max, hex description) | `NodeId(val raw: ULong)`; generated once, persisted as 16 lower-case hex digits in SharedPreferences with checked synchronous commit (A3) | 8 B big-endian everywhere; `%016x` hex |
| `Bytes.swift`: `ByteWriter`, `ByteReader`, `CRC16` | `Bytes.kt` | CRC-16/CCITT-FALSE poly 0x1021 init 0xFFFF no reflect no xorout; check `"123456789"` → 0x29B1; readers return null on underrun, never throw |
| `Envelope`, `RawEnvelope`, `MessageType` 1–7 | `Envelope`, `RawEnvelope`, `MessageType` | 32-byte header: version(1)=1 · type(1) · ttl(1) · flags(1) · msgId(8) · senderId(8) · timestampMs(8) · payloadLen(2) · crc(2, over bytes 0–29); flags bit 0 = replayed; `decodeHeader` accepts unknown types; errors tooShort / badCRC / unsupportedVersion / unknownType / lengthMismatch; `maxPayload` 65 535; `header(payloadLength:)` for the sealer |
| `TextPreset` | same | `flags(1, bit0 urgent) · label UTF-8 1…16 B`, trim on a character boundary; `spokenText` sentence case |
| `Hello` | same | name UTF-8 ≤ 32 B; sealed form `recipient(8) · name` |
| `Presence` | same | `nameLen(1) · name · count(1) · nodeId(8)×count`; decode also accepts the bare-name form; reads at most 16 neighbours, byte count must still match |
| `Ack` | same | `count(1) · msgId(8)×count`, count 1…32 |
| `VoiceClip` | same | `codec(1)=1 · frameMs(1)=20 · packetCount(2) · (len(2) · bytes)×count`; trailing bytes rejected |
| `DedupCache` | same | behaviour: capacity + age, O(1) amortised |
| `Roster`, `RosterEntry` | same | `maxAge` 300 s, `freshAge` 15 s, 64 entries, segments 4/2/1, stable-hops grace |
| `LoopTags`, `PayloadSealer`, `PayloadSealError` | `LoopTags`, `PayloadSealer` interface | tag = 4 B big-endian; accept rule: tagged radio takes tags ∈ current, untagged only untagged |
| `Transport`, `LinkInfo`, `TransportEvent`, `LoopbackTransport`, `CompositeTransport` | same | — |
| `PairingRadio`, `PairingPeer`, `PairingRole`, `PairingRadioEvent` | same | advertisement 12 B (`nonce(8) · pairingTag(4)`) |
| `Messenger` (1 620 lines) | `Messenger` | relays and replays forward the sealed bytes unchanged but for ttl, CRC and the replayed flag; hello ttl 1; own broadcasts ttl 8; all constants below |
| `ExpiringStore`, `Log` | same / `android.util.Log` behind an interface in core | — |

Messenger constants that must match (all injectable, as on iOS): `defaultTTL` 8 · `presenceInterval` 10 s · `relayDelayRange` 20–150 ms · `linkUpPresenceDelay` 1.5 s · `replayPacing` 10 ms · hello retry 1 s × 10 attempts, back-off cap 30 s, give-up 120 s, quiet 2.5 s, answer 2 s · `ackWindow` 300 ms + jitter 0–300 ms · `reliableRetention` 10 min, `reliableCapacity` 200, skew 30 s → `reliableMaxOriginAge` 10.5 min · `liveMaxOriginAge` 2 min · dedup 17 min / 16 384, reliable dedup 17 min / 2 048 · expected recipients = roster segments ≥ 2. Rules to port verbatim from the specs: served-link pruning and the relay hold; never back to the originator; neighbour-coverage suppression (symmetric, timestamp-ordered lists); ACK routing (direct ttl 1 vs flood ttl hops + 1, batched); holders and per-link replay generations; reliable dedup and origin-age expiry; replayed flag; verified links (sealed hello addressed to us, `unverifiedFrames`, `rejectedHellos`); presence high-water mark; the ttl-1 dedup-burn upgrade; `staleFrames`; `tickPresenceIfDue()` on every transport event.

### 2.2 `loop` ← EntercomLoop

| Swift | Kotlin | Byte-compatibility points |
|---|---|---|
| `LoopCipher` | `LoopCipher : PayloadSealer` | `encKey = HKDF-SHA256(loopKey, salt ∅, info "entercom-enc-v1", 32)`, `tagKey = … "entercom-tag-v1"`; `tag(day) = HMAC-SHA256(tagKey, "entercom-loop-tag" · day BE u32)[0..4]`, day = floor(unixSeconds / 86 400) clamped ≥ 0; `currentTags` = today, yesterday, tomorrow; sealed payload `tag(4) · nonce(12) · ct · mac(16)` under AES-256-GCM with AAD = header32 with byte 2 = 0, byte 3 &= ~1, bytes 30–31 = 0; `maxAge` 14 min, `maxFutureSkew` 2 min, checked after authentication; constant-time tag compare |
| `Loop`, `LoopID`, `TemplateID` 1–4, `PresetKey`, `LoopTemplate`, `LoopConfig`, `LoopStarter` | same | templates RIDE / TREK / HOME / CUSTOM with the built-in labels and urgent index 1; 6 keys, labels 1…16 B, exactly one urgent, labels unique ignoring case (decoding dedups with ` 2`, ` 3`…); name ≤ 32 B |
| `LoopInvite`, `Base64URL`, `ConfigWire`, `WireWriter/Reader` | same | v1: `01 · loopId(16) · key(32) · version(4) · editor(8) · nameLen(1) · name · template(1) · 6×(flags(1) · len(1) · label)`; v2 inserts `starterKey(32) · starterNode(8) · startedAtMs(8) · nameLen(1) · name` after the key; strict (truncation, trailing bytes, unknown version/template, invalid config all rejected); URL `entercom://join/<base64url, no padding>` |
| `LoopConfigMessage`, `LoopConfig.merge/applying` | same | type 6 payload = invite tail from `configVersion`; LWW higher version, then higher editor, then encoded bytes; `editor == senderId`; version jump ≤ 1000 |
| `LoopEndMessage`, `Loop.verifyEnd` | same | type 7 payload `loopId(16) · endedAtMs(8) · sig(64)`; Ed25519 over `"entercom-loop-end" · loopId · endedAtMs`; rejections malformed / noStarter / wrongLoop / badSignature |
| `PairingCode` | same | 12 Crockford base32 chars = 60 bits; parse forgives case, spaces, dashes, O→0, I/L→1; grouped `XXXX-XXXX-XXXX` |
| `PairingSecret` | same | `Kc = PBKDF2-HMAC-SHA256(code ASCII, "entercom-pair-v1" · nonce(8), 600 000, 32)`; `pairingTag = HMAC-SHA256(Kc, "entercom-pair")[0..4]`; advertisement `nonce · tag` |
| `PairingCrypto`, `PairingInviter`, `PairingJoiner`, `PairingSession` | same | PAIR1 = A (32); PAIR2 = B(32) · AES-GCM(Kp, invite) as `nonce(12) · ct · tag(16)` with no AAD; PAIR3 = HMAC-SHA256(Kp, "ok"); `Kp = HKDF-SHA256(ikm = X25519(a,B), salt = Kc, info = "entercom-pair" · A · B, 32)`; validity 10 min, 5 attempts, pending timeout 15 s, sessions keyed `A · B` |
| `PairingFrame`, `PairingHost`, `PairingGuest` | same | `kind(1) · body`: 1 PAIR1, 2 PAIR2, 3 PAIR3, 4 REFUSED + reason byte (busy 1, expired 2, locked 3, used 4, malformed 5, authFailed 6); guest timeouts 10 s link-up, 20 s PAIR2, 10 min overall; ≤ 2 concurrent / 16 total PBKDF2 derivations, 8 peers per nonce |
| `LoopLibrary`, `SavedLoop`, `PastLoop` | same | behaviour only |
| `LoopStore` (Keychain + `loops.json`) | `LoopStore` over `filesDir/loops.json` + per-loop key blobs wrapped by an Android Keystore AES-GCM key | Same save-order safety: new/changed key blobs written before the JSON, orphans deleted after, `load` drops a loop only when its blob is definitely missing. JSON format 2 fields kept so a backup is readable on either platform (not a goal, but free) |
| `QRImage` (CoreImage) | ZXing `core` `QRCodeWriter`, EC level M | QR contents = the URL |

### 2.3 `ble` ← EntercomBLE

| Swift | Kotlin | Compatibility points |
|---|---|---|
| `EntercomGATT` | `EntercomGatt` | service `E5C0DE02-0001-4B45-9E10-EA75C0DE0002`; TX `…0002` write-without-response central → peripheral; RX `…0003` notify; CTRL `…0004` read + write; CCCD `00002902-0000-1000-8000-00805F9B34FB` |
| `BLECtrl` | same | `nodeId(8) · tag(4)` (12 B) or bare `nodeId(8)` when untagged; anything else malformed |
| `Chunker`, `Reassembler` | same | chunk header `frameKey(2) · index(2) · count(2)` BE; per-link key counter; 5 s partial timeout; reused key with another count restarts |
| `BLELinkRules` (`centralIsExpected`, `acceptsCentral`, `keepsOurCentralLink`, `onCtrlRead`, `onCtrlWrite`) | same, pure | lower node ID is central; foreign tag → central disconnects + `ForeignPeers`; peripheral refuses a foreign CTRL write with **ATT error 0x08 insufficient authorization** (`BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION`), which the iOS central reads as `CBATTError.insufficientAuthorization` |
| `ForeignPeers`, `ProbeLog` | same, pure | bans 30 s → 2 min → 10 min; cleared by tag change or a CTRL write with our tag; probe TTL 15 s |
| `LinkSelector` | same, pure | cap 3, ceiling cap + 2, α 0.3 smoothing, ≥ 6 dB on 2 consecutive evaluations, 45 s min link age, lonely after 25 s, sole-path admission |
| `BLETransport` | `BleTransport` on `entercom.ble` thread | §2.3.1 |
| `BLEPairingRadio` | `BlePairingRadio` | pairing service `E5C0DE02-0101-…`, ADVERT `…0102` read, TX `…0103`, RX `…0104`; same chunking |
| `BLERestoration` | not needed | Android keeps the process alive with the FGS; there is no state restoration. A process death is a restart: the service is `START_STICKY` and re-raises the radios from the saved library |

#### 2.3.1 `BleTransport` link rules on Android

Peripheral role (always on while a loop is on air):
- `BluetoothGattServer` with TX / RX (+ CCCD) / CTRL. CTRL **read** answers `BLECtrl.encode(ourNode, advertisedTag)`; CTRL **write** goes through `BLELinkRules.onCtrlWrite` → `GATT_SUCCESS` and remember `centralNodes[device]`, or raw ATT `0x08` (foreign), raw ATT `0x0E` unlikely error (duplicate), or `GATT_INVALID_ATTRIBUTE_LENGTH` (malformed).
- The link comes up on the CCCD enable write **if** that device's CTRL write was accepted; a subscribe without a CTRL write is answered but raises no link (the iOS central always writes CTRL first).
- Per-device MTU from `onMtuChanged`; chunk size = `min(attMtu − 3, 512)` (iOS caps at 512 too). The iOS central negotiates MTU before subscribing, so the link's chunk size is final at link-up. A central that never negotiates runs at 20 B chunks — slow but correct.
- Sending: `notifyCharacteristicChanged(device, rx, false, chunk)` one in flight per device, next on `onNotificationSent` (the spike's semaphore pattern, moved onto the BLE thread as a per-link outbox); `BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY` → retry after the next `onNotificationSent`.
- Advertising: legacy connectable advertisement, service UUID only, no name (21 of 31 bytes). `ADVERTISE_MODE_BALANCED` on air, `LOW_LATENCY` for the first 30 s after radio start, then balanced mode. Link loss does not reset this burst. The Unisoc stack stops a legacy advertisement when a central connects: restart it in `onConnectionStateChange` (spike learning) so several centrals can connect. At UTC midnight, do not restart advertising: it carries no tag. CTRL computes the current tag per read; the manager tick updates `ForeignPeers.note(tag)`.
- Several centrals at once (two iPhones + a Mac): allowed; each is its own link. Cap on peripheral-role links is the peers' concern, as on iOS.

Central role:
- Scan with a `ScanFilter.setServiceUuid(service)`; `SCAN_MODE_LOW_POWER` steady, `BALANCED` for the first 30 s after start, followed by one restart to `LOW_POWER`. Link loss does not restart the still-running filtered scan; mode-change restarts are throttled (at most one per minute, with a conservative four starts in a rolling 30 s including power cycles). **Do not** restart scans to refresh RSSI as iOS does: Android reports every advertisement (`CALLBACK_TYPE_ALL_MATCHES`) and throttles apps that start more than 5 scans in 30 s. A filtered scan keeps running with the screen off; an unfiltered one does not.
- Adapter maps use Bluetooth addresses. iPhone address rotation creates fresh RSSI/deferred observations and may shorten an address ban; foreign-memory clearing also matches the node ID. This is recorded behavior, not a stable-address assumption.
- Candidate RSSI feeds `LinkSelector` from scan results while unlinked and from `readRemoteRssi()` every 5 s (half the 10 s evaluation interval) while linked, as on iOS.
- Connect: `connectGatt(ctx, false, cb, TRANSPORT_LE)` → `requestMtu(517)` → on `onMtuChanged`: `requestConnectionPriority(HIGH)`, `setPreferredPhy(2M, 2M)`, `discoverServices()` → read CTRL → `BLELinkRules.onCtrlRead` → proceed: write CTRL (`WRITE_TYPE_DEFAULT`, check `onCharacteristicWrite` status: `GATT_INSUFFICIENT_AUTHORIZATION` = the peripheral refused us, mark it foreign; duplicate ATT 0x0E only abandons this attempt) → `setCharacteristicNotification(rx, true)` + CCCD enable → link up. Back-off / foreign: `disconnect()`, `close()`, record in `ignored` / `ForeignPeers`.
- Sending: `writeCharacteristic(tx, chunk, WRITE_TYPE_NO_RESPONSE)` one in flight, next on `onCharacteristicWrite` (API 33 returns a status code; `ERROR_GATT_WRITE_REQUEST_BUSY` → wait for the callback). One outstanding GATT operation per `BluetoothGatt` is the Android rule; the per-link outbox serialises CTRL writes, CCCD writes, RSSI reads and data chunks.
- Every `BluetoothGatt` is `close()`d on disconnect or failure (leaking them exhausts the stack's client slots: the Unisoc stack has few).
- `LinkCapabilities(maxFrameBytes = 32 + 65 535, approxKbps = 150, reliable = false)` as iOS.

Locked iPhone (the SPIKE-01b risk):
- An iPhone that is locked still scans for our service UUID and connects to the Android peripheral. If the iPhone's node ID is lower it is the central anyway (normal case, no delay). If it is higher, it reads our lower ID, backs off, and after **25 s** without a link to us connects as a **lonely fallback** (M2.3 §3), which our peripheral accepts (`acceptsCentral`: higher-ID central taken when we hold no verified link to that node). The target is a link within about 30 s with no change to the iOS rules; the A3 locked-phone interop measurement remains a device check.
- Decided (user, 2026-10-20): this fallback is the design. No work on Apple's overflow area (manufacturer-data scan filters on the hashed service-UUID bit): the derivation is reverse-engineered and undocumented, and the fallback already links the pair. Interop item 6 measures the time.

### 2.4 `voice` ← EntercomVoice

| Swift | Kotlin | Compatibility points |
|---|---|---|
| `OpusCodec` (AudioToolbox, 16 kHz mono Float32, 20 ms = 320 frames, 8 kbps) | `OpusCodec` over `MediaCodec` (`audio/opus`), see §5 | Standard Opus packets, one per 20 ms frame, 16 kHz mono input, 8 kbps; codec-config buffers stripped on encode, OpusHead CSD synthesised on decode; decoder output resampled to 16 kHz so the rest of the pipeline is sample-identical to iOS; `VoiceClip.codec` 1, `frameMs` 20; `canEncode` false → decode-only + `VOICE SEND UNSUPPORTED`. iOS-encoded packets must decode here and vice versa (fixture §3, instrumentation test on the realme) |
| `VoiceRecorder` (`AVAudioEngine`) | `VoiceRecorder` over `AudioRecord` (`VOICE_RECOGNITION` source, 16 kHz mono PCM16 → Float, 48 kHz + resample fallback) | min 0.3 s, max 10 s |
| `InputRing`, `StandbyMic`, `OwnAudioTimeline`, `TranscriptSegment`, `SampleRing` | same (pure + an Android mic feeder) | 14 s ring at 16 kHz, 0.3 s pre-roll, 10 s cap; echo cut of our own playback by audio time |
| `PlaybackQueue`, `AudioOutput` | same, pure | FIFO; urgent preempts, paused clip resumes at the frame reached |
| `SystemAudioOutput` (`AVAudioEngine` + `AVSpeechSynthesizer`) | `AudioTrack` (Float PCM, 16 kHz, `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` / `CONTENT_TYPE_SPEECH`) + `android.speech.tts.TextToSpeech` with the same attributes and an utterance-progress listener for `onFinish` | own clips and presets are never played back locally |
| `DuckCycle`, `AudioSetup`, `SerialChain` | `AudioFocus` (§6) — far smaller | — |
| `EarconSynth`, `Earcon` | same, pure | identical segments, sample rate, square-wave harmonics (k = 1, 3, 5, 7 below 0.4 × rate), 5 ms ramps, SplitMix64 seed 0xE17EC0DE noise, 0.5 target peak, 0.6 gain on the join/lost ticks; fixture samples compared at 1e-4 (libm `sin` differs in the last ulp across platforms) |
| `EarconPlayer`, `RogerAfterClips` | same | — |

### 2.5 `listen` ← EntercomListen

| Swift | Kotlin |
|---|---|
| `WakeWordDetector` (variants list, 1 s audio-time dedup, 2 s debounce) | same, pure |
| `KeyMatcher` (exact + sound-alike skeleton, 0.7 / 0.15) | same, pure; fixture of SPIKE-03 mis-hearings |
| `CommandWindow`, `CommandListener`, `ListenPipeline`, `HandsFree`, `HandsFreeEngine` | same, over a `Recogniser` interface |
| `SpeechModel` (SpeechAnalyzer asset) | `Recogniser` implementations: (1) `SpeechRecognizer.createOnDeviceSpeechRecognizer()` with `EXTRA_SEGMENTED_SESSION` (API 33) and a bias list of "entercom" + the six labels via `EXTRA_BIASING_STRINGS`; (2) Vosk small English model (≈ 40 MB, Apache-2.0) with a grammar of the seven words for the command window. On-device recognition on the realme needs Google's speech services and a one-time model download, as the iOS asset does |
| `MuteGestureTrigger` (AirPods press) | `MediaSession` media-button callback (headset hook / play-pause): press = listen-open, as tier 2 of the v1 spec. Android's `MediaSession` gets the button without owning Now Playing, so it is sturdier than on iOS — still BETA and off by default (Decisions) |
| `ListenPermissions` | `RECORD_AUDIO` only (no speech permission on Android) |

Decided (user, 2026-10-20): build A8 on (1) first, as BETA — no model to ship, same transcript-matching logic as iOS, the realme has GMS. Vosk only as a fallback if the realme's recogniser proves poor (false wakes or misses past the SPIKE-03 bars). Porcupine is kept out (commercial licence for custom keywords). If neither passes, v1 ships with tiers 1 and 2 only.

### 2.6 Lock-screen surfaces ← EntercomLocked

`LockedTalkState` (pure reducer), `ControlState`, `LockedCardRules`, `LockedIntentRouter`, `CoalescingFeed` port into `app` unchanged in logic; the outputs drive a notification, a tile and a `MediaSession` instead of a Live Activity, a Control and an earbud trigger (§9).

## 3. Cross-platform test vectors

A5 execution (2026-10-21): `earcons.json` now contains twelve genuine Swift 16/48 kHz cases (55,040 samples), consumed by Kotlin. Complete fixture regeneration/drift checking passes; see [A5 verification](../../android/A5-VOICE-VERIFICATION.md).

**Source of truth: the Swift tests.** A `FixtureWriter` in each Swift test target writes `fixtures/<name>.json` at the repo root when run with `ENTERCOM_WRITE_FIXTURES=1 swift test --filter Fixtures`; the same Swift tests always *read* the files back and assert against them, so a Swift change that moves bytes fails its own suite until the fixture is regenerated and reviewed in the diff. The Kotlin suites read the same files (`$rootDir/../fixtures`, via a Gradle `test.resources.srcDir`). Fixtures are checked in; CI (`swift test` on the Mac, `./gradlew test` on the Mac) consumes, never regenerates. Bytes are lower-case hex strings; the schema is `{ "name", "generatedBy", "cases": [ { "id", ...inputs, "expect": {...} | "error": "<name>" } ] }`.

| File | Cases |
|---|---|
| `messenger.json` | every `Messenger` constant (ms and s as integers); `hops(ttl:)` for ttl 0…9, 200, 255; `helloRetryWaits` for 1 000, 20 and 5 000 ms; the relay rule on a preset sealed under the simulator's loop key with a fixed nonce: relayed (ttl 7), replayed (ttl 7 + flag) and capped-from-200 copies, all still opening |
| `mesh-graphs.json` | the 41 graphs `PropertyTests` draws (30 sealed, 10 plaintext, 1 repeat), edges sorted, with each graph's seed and message count (504 over the sealed set), so the Kotlin property suite runs the same meshes |
| `crc16.json` | `"123456789"` → 0x29B1, empty, 30 random headers |
| `envelope.json` | the M1 golden sample; one envelope per type 1–7 with ttl 8, replayed flag, 0-byte and 65 535-byte payloads; `decodeHeader` on type 200; error cases tooShort / badCRC / unsupportedVersion / unknownType / lengthMismatch (both directions) |
| `payloads.json` | text preset (plain, urgent, 16-byte UTF-8 boundary, 17-byte error, empty error); hello (ASCII, multibyte trimmed to 32, bound form); presence (new form 0 / 3 / 16 / 20 neighbours, bare form, bad count); ack (1, 32, 0 error, 33 error, length error); voice clip (3 packets, 0 packets, trailing-byte error) |
| `loop-tags.json` | root key → `encKey`, `tagKey`; tags for days 0, 20 741, 2^32 − 1; `currentTags` at 2026-10-20T23:59:59Z and 00:00:00Z |
| `loop-cipher.json` | seal with a fixed nonce (CryptoKit accepts an explicit `AES.GCM.Nonce`): key, header32, plaintext → sealed; open cases: ok, ttl changed, replayed bit set, CRC changed (ok), byte 4 changed (authFailed), foreign tag, stale by age, stale by future, too short (malformed) |
| `invite.json` | v1 golden (`InviteTests.golden`), v2 golden (`StarterInviteTests.golden`), URL + base64url, every template, multibyte labels, rejection cases (version 3, each truncation length, trailing byte, template 9, two urgent, no urgent, 17-byte label, 33-byte starter name, bad UTF-8) |
| `loop-config.json` | type 6 payload, merge triples (commutativity), `applying` accept / editorMismatch / versionJump |
| `loop-end.json` | fixed Ed25519 seed → public key; `signedBytes`; payload with an RFC 8032 (deterministic) signature — CryptoKit's own signatures are randomised, so the pinned ones are computed with OpenSSL and checked with CryptoKit; forged (member key), tampered byte, wrong loop, v1 (noStarter) |
| `pairing.json` | PBKDF2 with 1 000 iterations (fast) and the 600 000 production case: Kc, tag; advertisement split; fixed X25519 private keys a, b → A, B, shared, Kp; PAIR2 with a fixed GCM nonce; PAIR3; PairingFrame encodings incl. all REFUSED reasons; PairingCode parse table (`k7qm-4xrd p2ab`, `O`/`I`/`L` fixes, bad chars, wrong length) |
| `ble.json` | Committed and consumed by Kotlin: `BLECtrl` 8 B / 12 B / malformed; chunker sizes 20, 182, 512 including empty frames; reassembly order cases |
| `earcons.json` | all six earcons at 16 kHz: sample count, peak, and the full sample array (≈ 4 k floats each) compared at 1e-4; 48 kHz roger length |
| `opus.json` | an iOS-encoded 1 s 440 Hz tone and 1 s of speech-like noise as `VoiceClip` packets, with the source PCM's RMS; Committed and actually decoded on the realme to 16 000 ± 320 samples, RMS within 10 % for tone / 25 % for noise and a 440 ± 4 Hz tone peak. `opus-android.json` is committed from the realme and actually decoded by `OpusCodecTests` on the Mac with ±1,000-sample slack and the same RMS/pitch bars; the separate ten-second timing assertion remains open |
| `key-matcher.json` | the SPIKE-03 mis-hearing table ("hajjad" → HAZARD, "write" → RIGHT, "lift" → LEFT, "re group" → REGROUP, ambiguous → null) for every built-in template |
| `roster.json`, `dedup.json` | scripted event sequences with expected snapshots (optional; the ported unit tests cover them) |

The **mesh simulator** (`MeshSim`, `SimTransport`, `SimRadio`, `VirtualScheduler`) is ported to Kotlin over `kotlinx-coroutines-test` virtual time in A2, with the relay, reliable, freshness, sealing, property and loop-mesh suites ported test for test. Both simulators seal with the real `LoopCipher`, so a Kotlin Messenger that passes them is byte-compatible with iOS relays.

## 4. Crypto on API 33

| Primitive | Provider | Notes |
|---|---|---|
| AES-256-GCM, 96-bit nonce, 128-bit tag, AAD | JCA `Cipher.getInstance("AES/GCM/NoPadding")`, `GCMParameterSpec(128, nonce)`, `updateAAD` | Conscrypt, hardware AES. Output is `ct ‖ tag`; split the last 16 bytes to match the CryptoKit layout. Explicit nonces for fixtures and PAIR2 |
| HMAC-SHA256, SHA-256 | JCA `Mac("HmacSHA256")`, `MessageDigest("SHA-256")` | — |
| HKDF-SHA256 | **ours** (`Hkdf.kt`, RFC 5869 extract + expand), tested with the RFC 5869 vectors | Android 13 has no HKDF in JCA (`javax.crypto.KDF` is Java 24). Tink's `Hkdf.computeHkdf` is the cross-check in tests |
| PBKDF2-HMAC-SHA256 | JCA `SecretKeyFactory("PBKDF2WithHmacSHA256")`, `PBEKeySpec(code.toCharArray(), salt, 600_000, 256)` | Codes are ASCII, so the char/UTF-8 question doesn't arise. Expect 0.3–0.8 s on the T612: run on `Dispatchers.Default`, at most 2 at once (as `PairingGuest`) |
| X25519 | **Tink** `com.google.crypto.tink.subtle.X25519` (`generatePrivateKey`, `publicFromPrivate`, `computeSharedSecret`) — raw 32-byte keys, RFC 7748 little-endian u-coordinate, same as CryptoKit `rawRepresentation` | JCA `XDH` exists on API 33 but only with X.509 / PKCS#8 encodings; wrapping raw keys in DER is avoidable noise. Rejects the all-zero shared secret as CryptoKit does |
| Ed25519 (pure, no prehash) | **Tink** `Ed25519Sign(seed32)` / `Ed25519Verify(pub32)` | CryptoKit's `Curve25519.Signing.PrivateKey.rawRepresentation` is the 32-byte seed; Tink takes the same. Tink signs deterministically (RFC 8032); CryptoKit signs with fresh randomness (found in A1), so `loop-end.json` pins RFC 8032 bytes that Tink must reproduce and CryptoKit must verify |
| CSPRNG | `java.security.SecureRandom` | node IDs, msgIds, nonces, loop keys, pairing nonces |
| Base64url, no padding | `java.util.Base64.getUrlEncoder().withoutPadding()` / `getUrlDecoder()` (API 26+) | decoder rejects lengths ≡ 1 mod 4 as iOS does |
| Constant-time compare | `MessageDigest.isEqual` | loop tags, pairing tags, session IDs |
| Key storage | Android Keystore AES-256-GCM wrapping keys, no per-operation user authentication; separate versioned ciphertext blobs in `noBackupFilesDir/loop-keys/<loopId>[.starter].key`, index `filesDir/loops.json`; same-directory temporary files and atomic replacement | Credential-encrypted storage is readable after first unlock, matching `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`; Keystore keys never leave the device. `androidx.security:security-crypto` is deprecated and not used. BouncyCastle is not added (Android's bundled BC is deprecated; a second copy needs provider renaming) |

A4 uses `entercom.loop.wrap.v1` for ordinary loop keys and `entercom.starter.wrap.v1` for signing seeds. The latter requires an unlocked device on API 35+, using `setUnlockedDeviceRequired(true)`. On API 33/34 signing blobs use the ordinary wrapper and an explicit `KeyguardManager.isDeviceLocked` guard; this is an application policy, not hardware enforcement. Android documents key-loss and other bugs in unlocked-required keys on API 34 and earlier, fixed in Android 15 ([official API warning](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder#setUnlockedDeviceRequired(boolean))). Blob mode remains fixed across OS upgrades; previously created mode-0 signing blobs retain the application unlock guard. Missing wrapping aliases beside dependent ciphertext are recovery errors and never cause regeneration. Authentication failures/malformed blobs are corruption; temporary access errors preserve files. Index and wrapped secrets are excluded from backup and device transfer; existing app-wide exclusion rules already cover `loops.json`, and `noBackupFilesDir` is always excluded ([Android backup documentation](https://developer.android.com/identity/data/autobackup)).


Dependency: `com.google.crypto.tink:tink-android:1.17.0` (Apache-2.0, pure Java in the parts we use, no GMS). It is the one third-party crypto library on either platform; the iOS rule "no third-party crypto" was a CryptoKit-availability argument that does not hold on Android. Approved by the user (2026-10-20, §15).

## 5. Opus

A5 execution: the pure bounded/cancellable pump and runtime capability seams pass host tests. The refactored Android backend/adapter and dependent app integration remain drafts until genuine bidirectional device verification. The A3 fixture evidence and unchanged realme timing failure are recorded separately in [A5 verification](../../android/A5-VOICE-VERIFICATION.md); no hardware allowlist or approval flag is introduced.

iOS settings (from `OpusCodec.swift`): `kAudioFormatOpus`, 16 000 Hz, mono, 320 frames per packet (20 ms), `AVAudioConverter.bitRate = 8 000`, Float32 PCM in and out, whole-clip encode on release, decode whole clip then play. Packets are standard Opus (SILK wideband at 8 kbps).

**Decided (user, 2026-10-20): `MediaCodec`, no NDK.** The user checked the realme: `c2.android.opus.encoder` and `c2.android.opus.decoder` are both present (AOSP software codecs, in every build since Android 10 unless a vendor strips them; the decoder is mandatory since API 21).

Byte-compatibility plan — what travels is a `VoiceClip` of standard Opus packets, one per 20 ms frame, exactly as iOS produces them:

- **Encode.** `MediaCodecList.findEncoderForFormat(MediaFormat.createAudioFormat("audio/opus", 16_000, 1))`; `KEY_BIT_RATE = 8_000`, `KEY_PCM_ENCODING = ENCODING_PCM_16BIT` (Float32 from the ring → PCM16), `KEY_MAX_INPUT_SIZE = 640`. Input buffers carry **exactly 320 samples (640 bytes)** each with presentation time `index × 20 000 µs`, EOS on the last; the AOSP encoder frames at 20 ms. Output: the first buffer carries `BUFFER_FLAG_CODEC_CONFIG` (OpusHead · codec delay · seek pre-roll, the Android CSD layout) — **dropped**; every following buffer is one Opus packet → one `VoiceClip` packet. A debug assertion parses each packet's TOC byte (config bits 3–7 → frame duration, bits 0–1 → frame count) and requires 20 ms × 1 frame, so a codec that framed differently fails loudly in the spike rather than silently on iPhones. Bitrate and VBR are the codec's defaults under `KEY_BIT_RATE`; complexity is left at its default (AOSP uses 10) and does not affect the wire.
- **Decode.** Configure `audio/opus` with synthesised CSD: `csd-0` = OpusHead (19 bytes: `"OpusHead"` · version 1 · channels 1 · pre-skip u16 LE 0 · input rate u32 LE 16 000 · output gain i16 LE 0 · mapping family 0), `csd-1` = codec delay 8 B LE 0 ns, `csd-2` = seek pre-roll 8 B LE 0 ns — so no samples are trimmed. Each `VoiceClip` packet is one input buffer at `index × 20 000 µs`, EOS after the last; outputs are concatenated. The AOSP decoder emits **48 kHz** regardless of OpusHead (read `KEY_SAMPLE_RATE` from the output format rather than assuming); a small FIR low-pass + decimate by 3 brings it to **16 kHz Float32**, so `PlaybackQueue`, `OwnAudioTimeline` and the echo cut work on the same sample counts as iOS. Expected length for N packets: N × 320 ± one frame (encoder look-ahead is inside the packets; pre-skip 0 means the decoder trims nothing — the first ~6 ms of a clip from iOS, which AudioToolbox already accounts for, play as silence at worst).
- **Golden fixtures (§3).** `opus.json` (iOS-encoded) decoded on the realme in an instrumentation test: 16 000 ± 320 samples, RMS within 10 % for tone / 25 % for noise, spectral peak at 440 ± 4 Hz. `opus-android.json` (realme-encoded, TOC-checked) decodes on the Mac with ±1,000-sample slack and the same RMS/pitch bars. Both directions are the contract; fixture failures block engineering encoder integration until fixed; runtime capability is codec discovery/configuration plus packet validation, with no device allowlist.
- **No encoder** (`findEncoderForFormat` → null, or configure throws): `OpusCodec.canEncode = false`. The Talk plate shows **`VOICE SEND UNSUPPORTED`** (T1 state; PTT disabled, presets unaffected), Settings › VOICE shows the reason, clips still play. Never a libopus / NDK fallback.
- **Threads.** `MediaCodec` is driven synchronously on the voice thread (whole-clip encode on release, whole-clip decode on arrival, as iOS); instances are created per clip and released — the AOSP software codecs start in a few ms, and holding one open across clips costs a codec slot while the phone is locked.

Spike in A3 (before any UI depends on voice): the two fixture tests above on the realme, plus a 10 s clip configured at 8 kbps. The size probe scales the one-second 600…1,600 B VBR tolerance to **6,000…16,000 B**, with 498…502 code-0 20 ms packets and source length/RMS/peak checks; encode and decode each retain a <1 s timing assertion. The realme measured **6,645 B** for the steady tone: VBR legitimately compresses it below 10 KB. CBR was tested but emitted padded code-3 packets, conflicting with the required wire guard, so defaults and the 8,000 bps target remain. The first run's **2,063 / 2,120 ms** encode/decode timing is an open performance result, not a passed gate; see the A3 execution notes for the packet evidence and profiling.

## 6. Audio focus, ducking and routing

A5 execution: one AudioRecord feeds a synchronized Long-frame ring and has no output-focus lease. Independent recorder silencing closes the append gate before publishing status. Queued track/TTS output and cues share transient focus; actual sounding excludes silent focus-held gaps. Host tests cover interruption/retirement and stale callback races; physical routes, music restoration and calls remain pending.

iOS rule (M1 §4, M4): `.playAndRecord` set once, session activated only while a clip/preset plays or the mic is live, `.duckOthers` from activation, `.mixWithOthers` whenever a mic runs all ride (`DuckCycle` switches between the two around each run of the queue).

Android equivalents — simpler, because focus and ducking are per request, not per session:
- **Playback (clips, presets, earcons):** `AudioAttributes(USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, CONTENT_TYPE_SPEECH)`; request `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` when the `PlaybackQueue` leaves idle, abandon when it goes idle (`playbackDidBecomeIdle`). Android 8+ ducks the other app's stream automatically and restores it on abandon; a navigation-guidance stream routes to A2DP, a connected headset or the speaker, never the call earpiece (the iOS `.voiceChat` lesson). No `DuckCycle` is needed, standby mic or not: a running `AudioRecord` does not stop another app's music, and ducking applies only while we hold focus.
- **Focus loss:** `AUDIOFOCUS_LOSS_TRANSIENT` (a call) pauses the queue (`pauseClip`), resumes on `AUDIOFOCUS_GAIN`; `AUDIOFOCUS_LOSS` flushes. A clip being recorded ends at a call (sent if ≥ 0.3 s), as on iOS.
- **Capture:** `AudioRecord` with `VOICE_RECOGNITION`, 16 kHz mono PCM16, buffer ≥ 100 ms; `AudioManager.MODE_NORMAL` (never `MODE_IN_COMMUNICATION`). Capture needs no focus. On the standby/wake path the `AudioRecord` runs all ride on a dedicated thread feeding `InputRing`; a PTT clip is cut from the ring by audio time (`beginClip`/`endClip`) exactly as iOS standby does — this is the *only* recorder on Android (no separate `VoiceRecorder` engine), since starting the mic from the notification while the screen is off is allowed by a microphone-type FGS.
- **TTS:** `TextToSpeech` with the same attributes; `QUEUE_ADD` through our own `PlaybackQueue`, one utterance at a time, `UtteranceProgressListener.onDone/onError` → `onFinish`. Offline voices depend on the installed engine (Google TTS has downloadable offline voices; realme ships it). Settings shows "DOWNLOAD OFFLINE VOICE" guidance when `isLanguageAvailable` reports network-only.
- **Volume:** navigation guidance follows the media volume; the Settings screen keeps the iOS note that clips play at media volume.
- **Route changes** (headset unplug, A2DP connect): `AudioTrack` keeps playing on the new route; `AudioManager.ACTION_HEADSET_PLUG` / `BluetoothA2dp` state are logged only.

## 7. Background and the foreground service

- **`OnAirService`** (FGS) runs while a loop is on air: `foregroundServiceType="connectedDevice|microphone"` in the manifest; started with `connectedDevice` when the loop goes on air (a foreground action), `microphone` added via `startForeground(id, notification, CONNECTED_DEVICE | MICROPHONE)` only when standby / wake is on **and the app is in the foreground at that moment** (Android 14 refuses a microphone FGS started from the background). Permissions: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_CONNECT`, `BLUETOOTH_ADVERTISE`, `RECORD_AUDIO`, `POST_NOTIFICATIONS`, `WAKE_LOCK`, `CAMERA` (join), `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.
- The service owns the radios, the Messenger and the audio graph (the equivalent of `AppModel`'s background half); the Activity binds to it and renders state. Killing the Activity leaves the loop on air; stopping the loop stops the service. `START_STICKY` so a process death relaunches it; in A3 a cold relaunch without an in-memory loop stops itself; A4 adds library reload and active-loop recovery (the iOS BLE-restoration path, without the restoration). Node identity is persisted in SharedPreferences using checked commit, independently of the future control-state store.
- **Doze.** With the screen off for a while Android defers timers and ignores wake locks for apps that are not exempt from battery optimisation. BLE GATT callbacks still arrive, so (a) `tickPresenceIfDue()` on every transport event (ported) keeps presence going on the neighbours' cadence, (b) the app asks once for the battery-optimisation exemption on the **first "on air"** — an explanation screen first (P1-b: why the loop needs it, what it costs), then the system dialog (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) — and holds a `PARTIAL_WAKE_LOCK` tagged `entercom:onair` while on air so relay holds, ACK windows and replays run on time, (c) Settings shows the exemption state. Decided (user, 2026-10-20). Measured in A7: 1 h locked, presence seen by an iPhone at 4 bars throughout.
- **realme / ColorOS.** The vendor kills background apps aggressively. Settings › BATTERY has a one-time checklist: "Allow background activity", "Auto-launch", lock the app in Recents, battery optimisation OFF — with deep links where ColorOS exposes them (`com.coloros.safecenter` intents are undocumented; fall back to opening App info). Recorded as a risk; the FGS + exemption is the supported path.
- **Bluetooth off / permission revoked:** `BluetoothAdapter.ACTION_STATE_CHANGED` → radios stop and restart; a permission notice screen like the iOS one.
- **Android 14 lets the user swipe away an FGS notification** (connectedDevice type is not exempt). The service keeps running; the notification is re-posted on the next state change. The notification therefore carries no state the app can't rebuild.

## 8. Pairing over BLE on Android

Same protocol, both roles, over `BlePairingRadio`:
- **Inviter** (L3 shows QR + code): a second `BluetoothGattServer` service (`E5C0DE02-0101-…`) in the same server as the loop service, ADVERT read answers `nonce · pairingTag`, RX notify / TX write, chunked; a joiner subscribing to RX is a link. The pairing service is added to the same advertisement only if it fits (two 128-bit UUIDs don't fit a 31-byte legacy advert) → **advertise the pairing service UUID in the scan response** instead; iOS joiners scan by the pairing UUID and iOS reports scan-response UUIDs. Host-tested shared advertisement planning is implemented; actual Unisoc scan-response discovery beside live loop traffic remains A4 Task 15 device evidence.
- **Joiner** (L4 typed code): scan for the pairing UUID, connect to each phone found, read ADVERT (`ProbeLog` 15 s), disconnect; derive Kc per nonce off the main thread; `connect(to:)` the match, subscribe, PAIR1 → PAIR2 → L4 confirm → PAIR3. Guest state machine ported verbatim.
- **QR join:** CameraX `ImageAnalysis` + ZXing `core` `QRCodeReader` (offline, no GMS); the `entercom://join/` URL opens the confirmation flow from in-app paste or any camera app via an intent-filter (scheme `entercom`, host `join`). Paste / type the invite text is also offered (the Mac path).
- **QR show:** ZXing `QRCodeWriter`, EC level M, rendered on the paper plate.
- Both pairing roles share a process-owned physical GATT server, advertiser and scanner with the loop transport. Platform work is serialized on the hub's BLE executor; endpoint callbacks recheck session generations when delivered to loop/pairing lanes. Pairing can run while another saved loop remains on air; confirmation persists membership before replacing that runtime. Releasing a pairing lease never shuts down the loop lease.

## 9. Lock-screen and hands-off surfaces (Android-native)

| iOS (M4) | Android |
|---|---|
| Live Activity card (LA-1…LA-14) | **Ongoing FGS notification** `N1`: custom `RemoteViews` (collapsed: loop name · members · bars · LCD line; expanded: + three action buttons TALK · urgent key · first other key), `VISIBILITY_PUBLIC` so it shows on the lock screen, `setOngoing`, `IMPORTANCE_LOW` channel (no sound), updated ≤ 2/s from `LockedTalkState`. Tap TALK = start, tap again = stop (10 s cap), the same semantics as the iOS card. Actions are `PendingIntent`s to the service (`FOREGROUND_SERVICE_IMMEDIATE`), no unlock needed because the service is already allowed to record (§7) |
| Dynamic Island | none (status-bar icon: mark; orange while on air) |
| Controls (TALK toggle, PRESET button) | **Quick Settings tiles** `Q1 TALK` (`TileService`, state active while talking, subtitle loop name / NO LOOP) and `Q2 URGENT KEY`; `isLocked` → still perform (no `unlockAndRun`), as iOS controls run locked by default. Tiles are added by the user from the QS editor; Settings has the "ADD THE TALK TILE" line |
| Earbud trigger (BETA, shelved on iOS: #66) | `MediaSession` with `MEDIA_BUTTON` callback: single press = listen-open / tap-to-talk; works on wired and Bluetooth headsets without Now Playing ownership. **BETA, off by default** (Settings rocker), matching iOS — decided (user, 2026-10-20) |
| App Group + `ControlState` | `DataStore` in the app process; tiles and the notification are in the same process, so no shared store |
| `BackgroundPolicy` (MPC off while locked) | no equivalent (BLE only) |

## 10. UI

- **Compose**, single Activity, `Navigation` with the same screen IDs as iOS; edge-to-edge; portrait.
- **Theme:** `Theme.kt` carries the exact `Theme.swift` tokens as light/dark pairs (surface E6DFC8/39422F, panel D6CEB4/272E21, keyEdge A39B80/272E21, key C9C1A6/4C5740, ink 272E21/E6DFC8, inkMuted 55584A/9A9885, primary CF9B3A, pttFill 39422F/CF9B3A, pttInk E6DFC8/272E21, urgent BF4F24, urgentInk FFFFFF/E6DFC8, paper E6DFC8, lcdGlass 181510, lcdText E2A83D, lcdUrgent BF4F24, signal fresh 3F6B30/7BB069, stale 9A6F1E/CF9B3A, lost BF4F24, unfilled BDB59A/39422F, hopBadge 6E5119/E2A83D). System / Light / Dark from Settings (`isSystemInDarkTheme()` when System). Fonts: Chakra Petch SemiBold/Bold and Fragment Mono Regular bundled in `res/font` (OFL, the same files as `Entercom/App/Fonts`). Plates: `CutCornerShape` 5–18 dp, zero rounded corners, 3–4 dp press travel via a pressed-offset modifier, 64 dp minimum targets, rocker switches, LCD panel with scanlines (a `drawWithContent` overlay). Main actions pinned to the bottom (`ScreenScaffold` with a bottom action slot), as on iOS.
- **Copy:** identical strings to iOS (all caps operator words, "loop", "members"); one `Strings.kt` mirroring the iOS copy so the two apps read the same.

### 10.1 Screens and states to design (boards before implementation)

Design in the design canvas, Field Radio style, one board per row; approve before the matching milestone starts.

| Board | Screen | States |
|---|---|---|
| T1 | Talk | idle on air · hold-to-talk (ON AIR, draining bar, LCD clock) · standby tap-to-talk · receiving (clip / preset / urgent) · delivery ticks `✓n/m` · NO MEMBERS · caught up · not delivered · LOCKED · BLE ONLY hint absent (BLE-only, no radio line) · header: LOOPS plate, loop name + template, SET |
| L1 | No loop | first launch · with saved/past loops (MY LOOPS) |
| L2 | Start a loop | name · template picker (RIDE / TREK / HOME / CUSTOM) · prefilled from a past loop |
| L3 | Show invite | QR plate · grouped code · COPY · "n JOINED" · code expired / locked · regenerate |
| L4 | Join | camera scan (permission, scanning, decoded) · type code (searching, connecting, wrong code, busy, expired) · paste invite · confirm "JOIN name (template)?" with six keys |
| LP1 | My loops | on-air card · saved (SWITCH) · past (greyed) · end-grace countdown · empty |
| LP2 | Loop | members (direct / hops / bars / STARTER tag) · template + EDIT KEYS · INVITE · LEAVE · END FOR EVERYONE (starter only) · "Only NAME can end" |
| LP3 / LP4 / LP5 | End confirm · Ended · Past loop | as iOS |
| K1 | Key editor | six labels, urgent pick, validation errors (length, duplicate, two urgent) |
| S1 | Settings | call sign · APPEARANCE System/Light/Dark · EARCONS · MIC STANDBY (BETA) · WAKE (BETA, voice model download) · LOCK SCREEN (notification keys, "ADD THE TALK TILE") · BATTERY (exemption state, realme checklist) · ABOUT (sound credits, fonts, Tink/ZXing licences) · VOICE (Opus encoder present / `VOICE SEND UNSUPPORTED` reason, earbud button BETA rocker off by default) |
| P1 | Permissions notice | Bluetooth off · BT permissions denied · mic denied · notifications denied · camera denied · battery optimisation on — each with the system-settings button; P1-b the battery-exemption explanation shown before the system dialog on the first "on air"; T1 state `VOICE SEND UNSUPPORTED` (no Opus encoder) |
| N1 | Notification | collapsed and expanded for LA-1 idle, LA-2 talking, LA-3 sending, LA-4 receiving, LA-5 delivery, LA-6 not delivered, LA-7 no peers, LA-8 standby/wake tag, LA-10 caught up, LA-11 ended/left (final, no actions), LA-12 asleep; lock-screen rendering |
| Q1 / Q2 | Quick Settings tiles | TALK inactive / active / NO LOOP; URGENT KEY; tile gallery preview |
| I1 | App icon, splash | adaptive icon from `docs/brand`, status-bar icon (mark, monochrome) |

## 11. Interop test plan (iPhone 14 Pro Max + iPhone 13 + Mac + realme, one loop)

A5 execution: host gate passes (1,223 Android debug tests; Swift724/79; fixture drift clean). Item11 is still pending actual device evidence. A compiled instrumentation APK is not interop signoff; see [A5 verification](../../android/A5-VOICE-VERIFICATION.md).

Run at the end of A3 and again at A5/A7; bench at 1 m unless noted.

1. **Join by pasted invite** (A3): Mac shows L3; paste the invite text on the realme; realme appears in every roster with 4 bars within 15 s, name correct.
2. **Presets both ways** (A3): each of the six keys realme → iPhone (spoken) and iPhone → realme (spoken); the sender's LCD reaches `✓n/n`.
3. **Relay through Android** (A3): iPhone A ↔ realme ↔ Mac with A and the Mac out of each other's range (two rooms): a preset from A is spoken on the Mac; `hops` 2 on both rosters; the realme's roster shows both at 1 hop.
4. **Store-and-forward** (A3): quit the app on the realme, send two presets from A, reopen → both spoken, A's lines go to `✓`.
5. **Foreign loop** (A3): a fourth device in another loop takes no link (`ForeignPeers`), realme logs the ban.
6. **Locked iPhone** (A3): lock the iPhone whose node ID is higher than the realme's; the pair links within 35 s (lonely fallback), presets flow; repeat with the lower-ID iPhone (links at once). Lock the realme (screen off, FGS on): same.
7. **Pairing by code** (A4): realme shows the code, iPhone types it → joins; iPhone shows the code, realme types it → joins; five valid PAIR1 disclosures without confirmation exhaust the host quota → locked; unrelated wrong codes fail tag matching and do not charge that quota; a decoy phone showing another code is skipped.
8. **Pairing by QR** (A4): realme scans the iPhone's QR; iPhone scans the realme's.
9. **Config edit** (A4): EDIT KEYS on the realme updates the iPhone and the Mac; and the reverse.
10. **End / leave** (A4): the starter (iPhone) ends → realme shows LP4, key gone; the realme as starter ends → iPhones show LP4; a forged end from a member is ignored everywhere.
11. **Voice** (A5): clips both ways, intact, ≤ 1 s from release to playback start at 1 m; 10 s cap; urgent preset interrupts and the clip resumes; roger after clips; earcons sound alike on both platforms.
12. **Background** (A7): both phones locked 30 min, no traffic → 4 bars throughout; then a preset each way; battery %/h on the realme; realme killed by the system → relaunched by `START_STICKY`, back in the roster without a tap.
13. **Walk-away** (A7): outdoors, realme ↔ iPhone, note the drop distance and the unaided reconnect.
14. **Notification / tile** (A7): TALK from the lock-screen notification sends a clip; urgent key from the QS tile is spoken on the iPhone; earbud button opens a clip.
15. **Wake word** (A8): SPIKE-03 bars on the realme.

## 12. Milestones

A5 host implementation and reviewed drafts have passed the full host gate; the refactored encoder integration commit/merge still requires actual bidirectional fixture verification. Other A6–A8 host work continues independently. This checkpoint does not close #73 or change the device completion criteria below.

Each produces a working, testable increment, its own PR(s), and a GitHub issue under the **Android** milestone.

| # | Milestone | Deliverable | Done when |
|---|---|---|---|
| A1 (#69) | **Core codecs + crypto + golden vectors** | `Android/` Gradle project; `core` (bytes, CRC, envelope, payloads, dedup, roster, loop tags, sealer interface, transport interfaces, loopback) and `loop` (HKDF, LoopCipher, loop model, invites, config/end messages, pairing code/secret/crypto/inviter/joiner/frames); Swift `FixtureWriter` + `fixtures/*.json`; Kotlin suites consume them | `swift test` and `./gradlew test` green on the Mac; every fixture file has a Kotlin consumer |
| A2 (#70) | **Messenger + mesh simulator** | `Messenger`, `CompositeTransport`, `MeshSim` on virtual time; relay / reliable / freshness / sealing / property / loop-mesh / composite suites ported | the ported suites pass with the same bounds as Swift (full mesh of 6 = 5 transmissions, ring = 6, tail = 4; ACK bounds; 504-message property test) |
| A3 (#71) | **BLE transport + first interop** | `ble` module (`BleTransport`, chunker, link rules, selector, foreign peers), `OnAirService` skeleton, a debug Talk screen (presets only, paste-invite join, roster, LCD); `MediaCodec` Opus spike on the realme: `opus.json` decoded, `opus-android.json` produced and checked on the Mac | Merge gate: host tests, lint/import guard, app and device-test APK builds, Swift tests and fixture drift checks pass. Device completion is separate: interop items 1–6 pass with measured results; it does not block merging or A4/A5. |
| A4 (#72) | **Loops: pairing, library, screens** | `BlePairingRadio`, host/guest, QR show/scan, `LoopStore` over Keystore, `LoopLibrary`; screens L1–L5, LP1–LP5, K1 (after boards) | Host merge gate: JVM suites, lint/import guards, app/instrumentation APK builds, Swift regressions and fixture drift pass. Device signoff: measured interop 7–10 plus persistence/shared-advertiser/lock probes in A4 Task 15; pending device evidence does not block merge or A5–A8. |
| A5 (#73) | **Voice** | `voice` module: `MediaCodec` Opus (CSD handling, 48 → 16 kHz, TOC check, decode-only path + `VOICE SEND UNSUPPORTED`), `InputRing` + `AudioRecord` feeder, `PlaybackQueue`, `AudioTrack` output, TTS, earcons, audio focus; T1 hold-to-talk | interop 11 passes; `opus.json` (instrumentation) and `earcons.json` consumed; `opus-android.json` passes on the Mac |
| A6 (#74) | **Full UI** | Compose theme, all boards implemented (T1 complete, S1, P1, I1), System/Light/Dark, copy parity | screen-by-screen review against the boards on the realme |
| A7 (#75) | **Background, notification, tiles, earbud** | FGS types, wake lock + exemption, Doze test, realme checklist, N1, Q1/Q2, `MediaSession`, `LockedTalkState` port | interop 12–14 pass; 1 h locked at 4 bars |
| A8 (#76) | **Wake word (BETA)** | `listen` module on `SpeechRecognizer` on-device (Vosk fallback), `WakeWordDetector` + `KeyMatcher` + command window | SPIKE-03 bars on the realme, or an explicit decision to ship without |

Dependencies: A2 needs A1; A3 needs A2 (the Messenger drives the hello handshake that verifies links); A4 and A5 need A3 and can run in parallel; A6 needs boards; A7 needs A5; A8 last.

## 13. Future work: a second radio (Wi-Fi Aware) behind the composite

Recorded per the user's decision (2026-10-20): Android ships **BLE-only**. Later, Wi-Fi Aware may be added as an optional second link behind `CompositeTransport`, exactly as MPC sits beside BLE on iOS: phones that both support it use it between themselves (higher bandwidth, preferred member), everyone else falls back to BLE, and relaying keeps it one loop — a message from an Aware-only pair reaches a BLE-only phone through any member that has both. Nothing in the Messenger or the app changes; the composite already merges several radios into one logical link per node and prefers the better one.

Not implemented now because: the realme C51 lacks `android.hardware.wifi.aware` (no test device), and iOS 26's `WiFiAware` framework needs a paid-account entitlement (SPIKE-02). What the transport layer keeps ready for it: `Transport` / `SuspendableTransport` interfaces, `LinkInfo.peer` identity from the radio, `CompositeTransport.linkCount(to:excludingMember:)` for the BLE sole-path check, and the BLE verified-link rule counting per node, not per radio. When it comes: an `AwareTransport` publishes/subscribes a service named by the loop tag (as MPC's discovery info), carries whole frames over its socket (no chunking), and reports `LinkInfo.reliable = true`.

## 14. Risks

Measured A3 codec timing remains an open performance issue: ten-second encode1,481ms/decode1,949ms against unchanged <1s assertions. The new backend has not yet been measured on the phone. Preserve this distinction from packet/fixture interoperability and from BLE release-to-play latency.

| Risk | Mitigation |
|---|---|
| Locked iPhone invisible to the Android central (overflow area) | Android always advertises; lonely fallback links in ≤ ~30 s (measured in interop 6). Decided: no overflow-area scan work |
| Unisoc BT stack: few concurrent GATT clients, notification throughput with several centrals, legacy advert stops on connect, scan-response support | `close()` every `BluetoothGatt`; restart advertising on connect; measure 3 centrals in A3; pairing UUID in the scan response verified in A4 |
| Android scan throttling (5 starts / 30 s) and screen-off scan rules | one long-running filtered scan; never restart to refresh RSSI |
| Doze defers timers; vendor kills the process | FGS + wake lock + exemption; `tickPresenceIfDue` on events; `START_STICKY`; A7 one-hour test; ColorOS checklist |
| Android 14 users can dismiss the FGS notification | service survives; re-post on the next state change |
| PBKDF2 600 000 iterations slow on the T612 | off the main thread, 2 at once, progress on L4 ("CHECKING CODE") |
| `MediaCodec` Opus encoder frames other than 20 ms × 1, or absent on another phone | TOC-byte assertion in the spike and a debug check in production; `canEncode` false → decode-only + `VOICE SEND UNSUPPORTED` |
| `MediaCodec` decoder output rate / pre-skip handling differs between builds | read the output format's sample rate; synthesised CSD with pre-skip 0; fixture bars (length ± one frame, RMS, 440 Hz peak) run on the realme |
| Opus packet interop AudioToolbox ↔ AOSP codec | `opus.json` / `opus-android.json` both ways before A5 |
| `AudioRecord` at 16 kHz on the device | 48 kHz capture + resample fallback |
| Offline TTS voice missing | Settings guidance; presets still show on the LCD |
| Raw X25519/Ed25519 keys on API 33 | Tink (pure Java); JCA fallback with DER wrappers |
| Clock skew (a realme without network time) | the iOS freshness rules apply; `staleFrames` → "CHECK YOUR CLOCK" LCD hint |
| Earcon samples not bit-identical across libm | fixtures compared at 1e-4 |
| Kotlin/AGP 9 built-in Kotlin vs a serialization plugin | fixtures read with Gson in tests only; no Kotlin compiler plugins |
| Wake word on-device model availability on the realme | `isOnDeviceRecognitionAvailable` gate; Vosk only if the recogniser proves poor; may ship without |
| Battery-exemption prompt refused by the user | explanation screen first; Settings keeps the state and the ColorOS checklist; the loop still works in wake windows, as iOS with standby off |

## 15. Decisions on the open questions (user, 2026-10-20)

All answered; the Decisions table carries them. None remain open.

1. **Crypto:** Tink approved as the one third-party crypto library (X25519, Ed25519).
2. **Opus:** `MediaCodec`, no NDK install. Both AOSP Opus codecs are present on the realme. Byte-compatibility plan in §5: 16 kHz mono in, the iOS packetisation (20 ms / 320 frames, 8 kbps), CSD/OpusHead stripped on encode and synthesised on decode, verified against the Opus golden fixtures in both directions. A phone without an encoder is decode-only with a clear `VOICE SEND UNSUPPORTED` state — never an NDK fallback.
3. **Notification TALK:** tap to start / tap to stop with the 10 s cap, as on iOS.
4. **Earbud / media button:** stays BETA, off by default, matching iOS (shelved there, #66).
5. **Wake word:** on-device `SpeechRecognizer` first (BETA); Vosk only as a fallback if the realme's recogniser is poor.
6. **Project:** `Android/` at the repo root, `com.beprajwal.entercom`.
7. **Battery-optimisation prompt:** on the first "on air", with an explanation screen first.
8. **QR scanning:** ZXing.
9. **Locked iPhone:** rely on the ~25–30 s lonely fallback; no overflow-area scan work.
10. **Distribution:** adb sideload only.

## Environment

```
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools   # platforms/android-35, build-tools 35/36; no NDK
cd Android && ./gradlew test                                          # JVM unit tests, every module
./gradlew :voice:connectedDebugAndroidTest                            # Opus fixtures on the realme (A3/A5)
./gradlew :app:installDebug && adb shell am start -n com.beprajwal.entercom/.MainActivity
```


### A4 end-confirmation copy follow-up for Apple

Android LP3 now states the actual delivery scope: phones that hear the signed ending delete their key; this phone stays on air for 30 seconds; phones out of range may still keep the loop. Keep this honest wording in the corresponding Apple confirmation in a follow-up. A4 does not change the Swift implementation or claim universal key deletion. Android keeps a visible KEY NOT DELETED storage-recovery error until a complete save succeeds.
