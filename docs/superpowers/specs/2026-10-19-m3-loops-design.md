# M3 Loops & Security — Design Spec

Date: 2026-10-19
Status: approved direction (screens L1–L5 + Loop templates board approved; "loop" naming; template per loop; any member may edit)
Milestone **M3 · Loops & security**. Issues: #26 (QR pairing + loop key), #27 (AES-GCM), #47 (templates + text presets), #28 (loop setup screens — the Settings screen part stays M4).

## Summary

A **loop** is the set of people who can hear each other. Someone starts a loop (name + template), shows its QR; others scan it (or paste the invite code on a Mac) and join. Every payload is encrypted with the loop's key, so phones outside the loop can't read anything — and don't relay it. Presets come from the loop's template and travel as short text, so RIDE, TREK, HOME and CUSTOM loops all work on the same wire.

## 1. Loop model

| Field | Size | Notes |
|---|---|---|
| `loopId` | 16 B random | identity of the loop |
| `key` | 32 B random | AES-256-GCM key; never leaves the device except in the invite |
| `name` | ≤ 32 B UTF-8 | e.g. "SUNDAY RIDE" |
| `template` | id (1 B) + 6 keys | RIDE / TREK / HOME / CUSTOM; each key = label ≤ 16 B + urgent flag; exactly one urgent |
| `configVersion` | UInt32 + editor NodeID | last-writer-wins: higher version, then higher NodeID |

- One active loop per device in M3. Storage: key in the Keychain (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, so it works while locked after first unlock); the rest as JSON in Application Support, written atomically with `.completeFileProtectionUntilFirstUserAuthentication`.
- **The store never drops the key.** `save` of the same loop (a config edit) leaves the Keychain item alone; a new loop's key is added (add, or `SecItemUpdate` in place) *before* the JSON is rewritten, and other loops' keys are deleted only after the JSON names the new loop. `load` returns "no loop" only when the JSON file doesn't exist or the key is definitely missing (`errSecItemNotFound`); any other file or keychain error is rethrown and nothing is deleted.
- **macOS:** the data-protection keychain (`kSecUseDataProtectionKeychain`) needs a signed build with an application-identifier entitlement (team signing / provisioning profile); unsigned or ad-hoc builds get `errSecMissingEntitlement` (-34018). Unit tests use an in-memory key storage.
- Leaving deletes the key and the config.
- With no loop, transports don't start; the app shows L1.

## 2. Invite (QR + paste code)

- Invite payload (binary): `version(1)=1 · loopId(16) · key(32) · configVersion(4) · editor(8) · nameLen(1) · name · template(1) · 6 × (flags(1) · len(1) · label)`.
- **QR:** `entercom://join/<base64url(payload)>`, generated with CoreImage `CIQRCodeGenerator`, error correction M, shown on a paper plate (L3).
- **Scan:** iOS `AVCaptureSession` + `AVCaptureMetadataOutput` (`.qr`); camera usage string. The QR carries the whole invite — no handshake needed.
- **Short code (user decision: short, readable, typeable):** L3 shows a 12-character Crockford base32 code (`K7QM-4XRD-P2`, 60 bits), **valid 10 minutes, single use**, regenerated each time L3 opens. The code does **not** carry the key; it authorises a radio handshake:
  1. Inviter's device enters *pairing mode* and draws a random **8-byte per-code nonce**: `pairingTag = first 4 B of HMAC-SHA256(Kc, "entercom-pair")` where `Kc = PBKDF2-HMAC-SHA256(code, salt "entercom-pair-v1" · nonce, iterations 600 000, 32 B)` via CommonCrypto `CCKeyDerivationPBKDF` (CryptoKit has no scrypt; no third-party crypto) — deliberately slow (~100–200 ms on a phone) so offline guessing is impractical. It advertises/accepts links carrying `nonce · pairingTag` (12 B; BLE CTRL value / MPC discovery info) alongside its normal loop traffic. The nonce makes each code's PBKDF2 unique, so no precomputation carries over between codes.
  2. Joiner types the code, starts a pairing-only transport, reads `nonce` from each advertising phone, derives `Kc`/`pairingTag` for (code, nonce) and picks the phone whose tag matches.
  3. Joiner → inviter: `PAIR1 = ephemeral X25519 pub A`. Inviter → joiner: `PAIR2 = ephemeral pub B · AES-GCM(Kp, invite)` with `Kp = HKDF-SHA256(ikm: X25519(a,B), salt: Kc, info: "entercom-pair" · A · B)`. Joiner decrypts with the same `Kp`; success proves both knew the code. Nothing is saved yet: **L4 shows a confirm** built from `LoopPreview` — "JOIN SUNDAY RIDE (RIDE)?" with the six key labels. On JOIN the joiner saves the loop and sends PAIR3; on cancel it sends nothing (the inviter's session times out). Joiner → inviter: `PAIR3 = HMAC(Kp, "ok")`; the inviter then invalidates the code.
  4. Wrong code → decryption fails; the inviter allows **5 attempts** per code (each PAIR2 is charged up front; a correct PAIR3 consumes the code), then locks it.
  5. **State follows disclosure.** The invite leaves the inviter in PAIR2, so: **one handshake in flight** per code — a PAIR1 while a session is pending gets `busy` (not charged); a pending session stops blocking after **15 s** (an impostor never sends PAIR3). Sessions are keyed by `A · B`, so a replayed PAIR1 can't collide with an honest one. *Locked* and *expired* only stop new handshakes: a session that started in time already holds the invite, so its PAIR3 is accepted until a newer session replaces it (the honest 5th attempt succeeds; a PAIR3 just after the 10 minutes succeeds). PAIR3 fails only for *used* or an unknown session. The inviter exposes `joinedCount` so L3 can show "1 JOINED".
  - Security (threat model: bystanders): a passive listener can't open PAIR2 (needs the ECDH secret). It *can* test code guesses offline against the advertised 32-bit `pairingTag` (with the nonce) — a filter, not a confirmation (~2^28 codes share any tag) — at 600 000 PBKDF2 rounds per guess over 2^60 codes (~2^79 HMACs to sweep): infeasible within the code's 10 minutes, or at all for a bystander; an active impostor must know the code at handshake time (1 in 2^60 guess); offline guessing after capturing a failed impostor run costs 2^60 PBKDF2 evaluations. Not a formal PAKE; documented trade-off accepted for usability.
  - macOS joins with the code (no camera needed); it can also start loops and show the QR + code.
- Joining = storing the loop; the normal transport starts; the joiner's hello/presence appear for others as usual.

## 3. Encryption

- Envelope header (32 B) stays in clear — relays need ttl/msgId/sender — and is used as **AAD** (with `ttl` zeroed, since relays change it).
- **Key separation.** The loop key (the one in the invite) is a root key: `encKey = HKDF-SHA256(loopKey, salt: ∅, info: "entercom-enc-v1")` seals payloads and `tagKey = HKDF-SHA256(loopKey, salt: ∅, info: "entercom-tag-v1")` derives loop tags. The invite still carries the root key.
- Payload on the wire: `loopTag(4) · nonce(12) · ciphertext · tag(16)` (CryptoKit `AES.GCM` under `encKey`). **Epoch loop tag:** `loopTag(day) = first 4 B of HMAC-SHA256(tagKey, "entercom-loop-tag" · day)`, `day` = UTC days since 1970 as a big-endian UInt32. The sender uses the day of the header timestamp; a receiver accepts yesterday's, today's and tomorrow's tag (`LoopCipher.currentTags(now:)`, clock skew around midnight) — lets a receiver reject other loops without trying to decrypt. Residual linkability: within one UTC day the tag is constant, so a bystander can still follow "the same loop" for up to a day (and across midnight, if it also sees both tags together); across days it can't link tags without the key. Accepted (threat model: bystanders).
- **Freshness (replay of old frames).** The header timestamp (bytes 20–27, ms) is authenticated. `open(_:header32:now:)` rejects authentic frames stamped more than **14 min** ago (`maxAge`, injectable — just under Core's 15-min dedup window) or more than **2 min** in the future, with `stale`. A captured frame replayed later is either still in dedup or too old to open. Integration must keep: store-and-forward replay inside this window (today `reliableMaxOriginAge` = 10 min + 30 s skew), Core's reliable dedup ≥ 15 min, and the general dedup able to remember ≥ 14 min of msgIds (its 500-entry cap can evict sooner on a busy mesh — size it up or key dedup by age, so an authentic frame can't be replayed within its window once evicted).
- **All** message types are encrypted (hello and presence carry names; ACKs carry msgIds). Overhead: 32 B per message.
- Frames with a foreign loop tag or failing authentication are dropped, counted, **not relayed**, and never touch the roster.
- Nonces are random 96-bit and every member encrypts under the same `encKey`. NIST SP 800-38D limits random-nonce GCM to 2^32 messages per key; a loop sending a few messages a second together is decades away from that.
- Transports: MPC adds `loop=<hex loopTag>` (today's tag, `currentTags(now:)[0]`; re-advertise at UTC midnight) to discovery info and only invites/accepts peers whose tag is any of `currentTags(now:)`. BLE: the CTRL handshake value becomes `nodeId(8) · loopTag(4)` with the same accept rule; a mismatch disconnects and ignores that peripheral for the session. Strangers' phones therefore never use up BLE link slots.
- Threat model (unchanged from v1): privacy from bystanders, not targeted adversaries. A leaked invite = leaked loop; leave and start a new one.

## 4. Templates and text presets (#47)

- Preset payload (inside encryption): `flags(1: bit0 urgent) · label(UTF-8 ≤ 16 B)`. Receivers speak the label (lower-cased sentence form for TTS) and treat `urgent` as preempting.
- Built-in templates: RIDE (STOPPING, **HAZARD**, REGROUP, PUNCTURE, LEFT, RIGHT), TREK (WAIT UP, **HELP**, WATER, REST, WHICH WAY?, ALL GOOD), HOME (DINNER, **HELP**, COME HERE, ON MY WAY, CALL ME, DOOR), CUSTOM (user-edited six, one urgent).
- **Loop config message** (new type 6, reliable, stored/replayed like presets): the full config (name, template, keys, version, editor). Any member can edit keys/template/name (L5 → EDIT KEYS); it bumps `configVersion` and floods. Receivers apply it if newer (LWW), via `LoopConfig.applying(_:sentBy:)`, and drop it (counted) unless **`editor == envelope senderId`** (the header is authenticated, so a member can't publish under another NodeID to win ties) and the version is **at most current + 1000** (one member can't freeze edits by publishing UInt32.max). Integration passes the envelope's `senderId`; store-and-forward replays keep it. The app's key grid and urgent colour follow the active config.
- Copy: "Ride screen" → **Talk screen**; header shows the loop name.

## 5. Screens (approved designs)

L1 no loop · L2 start a loop (name + WHAT'S IT FOR? picker) · L3 loop QR + grouped code + COPY · L4 scan (iOS) / paste code (both), then confirm "JOIN <NAME> (<TEMPLATE>)?" before saving · L5 loop: template + EDIT KEYS, riders (direct / hops / last heard + bars), INVITE, LEAVE LOOP · key editor (CUSTOM or editing any template: six labels ≤ 16 chars, pick the urgent one). Talk screen header = loop name.

## 6. Testing

Unit: invite encode/decode golden + base32 round trip; tamper/short/unknown-version rejection; AEAD round trip; wrong key / wrong loop tag / modified header (non-ttl) rejected; ttl change still authenticates; relays drop foreign-loop frames (simulator: two loops in one mesh never deliver or relay each other's frames); config LWW (concurrent edits converge); text preset encode/decode incl. urgent and 16-byte limit with UTF-8 boundary.
Device: phone A starts a RIDE loop, phone B scans and joins, Mac pastes the code; presets/clips flow; a fourth device in a different loop nearby hears nothing and takes no BLE slot; editing keys on B updates A and the Mac; leave loop on the Mac → it stops hearing.

## 7. Integration (M3 part A: protocol + radios)

As built on branch `m3-integration`:

- **Where sealing lives.** Core defines `PayloadSealer` (`overhead`, `seal(payload:header32:)`, `open(_:header32:now:)`, `tags(now:)`) and `PayloadSealError` (foreignLoop / authFailed / malformed / stale); Core stays Foundation-only. `LoopCipher` conforms in EntercomLoop (`LoopCipherError` is a typealias of `PayloadSealError`). `Messenger(sealer:)`: nil = M2 plaintext.
- **Messenger.** Seals hello, presence, ACK, preset, clip and config against the final header (payloadLen = plaintext + 32). Every inbound frame is opened right after the header decode, before dedup, arrivals, roster or relay; a failure is counted in `sealFailures[reason]` and dropped, so a forged copy can't burn a genuine msgId. Relays and replays forward the sealed bytes (only ttl, CRC, replayed flag change). `maxPayload` = 65 535 − 32.
- **Freshness.** Shared and reliable dedup remember msgIds **17 min** (cipher `maxAge` 14 min + 2 min future skew + margin), shared cap **16 384** (~16 msg/s for the whole window; only frames that opened are inserted, so strangers can't flush it). Store-and-forward stays at ≤ 10 min + 30 s by origin. Checked by `SealerConformanceTests`.
- **Text presets.** `TextPreset` (flags · label) lives in Core; EntercomLoop adds `init(PresetKey)`. The 1-byte `Preset` is gone. `MessageType.loopConfig = 6` is reliable (acked, stored, replayed) and delivered as `.received`; the app applies it with `LoopConfig.applying(_:sentBy: envelope.senderId)`.
- **Radios.** `LoopTags` (Core) holds the tags and the accept rule (tagged radio: tag ∈ `tags(now:)`; untagged: untagged peers only). BLE CTRL = `nodeId(8) · tag(4)`; a foreign tag on read → disconnect, ignored for the session (also as a lonely-fallback candidate); a foreign central's CTRL write is refused (`insufficientAuthorization`). MPC: discovery info `loop=<8 hex>`, invitation context = the inviter's tag (4 B), both checked; the advertiser is recreated when the advertised tag changes (checked every 60 s).
- **Pairing on the radios.** `PairingRadio` (Core) is a separate BLE service (`E5C0DE02-0101-…`, ADVERT read / TX / RX) or MPC service type `entercom-pair`. Frames: `kind(1) · body`, kinds PAIR1 = 1, PAIR2 = 2, PAIR3 = 3, **REFUSED = 4** (one reason byte), so a joiner retries `busy` (every 2 s, fresh ephemeral key) and gives up on anything else. `PairingHost` / `PairingGuest` (EntercomLoop) drive `PairingInviter` / `PairingJoiner`; PBKDF2 per advertised nonce runs off the actor.
- **Tests.** The simulator seals by default (real `LoopCipher`), so the relay, reliable and property suites run on sealed traffic; the property test also runs plaintext. Two loops on one air never deliver or relay each other's frames; concurrent config edits across a partition converge.

## Out of scope

Multiple simultaneous loops, member removal/key rotation, short-code PAKE pairing, invite expiry.
