# Entercom v1 — Design Spec

Date: 2026-07-04
Status: approved (brainstorm session)
Parent: `DESIGN.md` (transport landscape + rationale). This spec locks the decisions DESIGN.md left open.

## Summary

Phone-only, internet-free group comms for 2–20 riders: text, preset messages with TTS, and push-to-talk (PTT) voice, relayed rider-to-rider over a BLE GATT mesh. Cross-platform (iOS + Android). Voice fits BLE because Codec2 compresses PTT clips to radio-grade blobs; voice and text share one flood pipeline.

## Locked decisions

| Area | Decision |
|---|---|
| Platform scope | Cross-platform. BLE GATT backbone. Wi-Fi Aware is a booster-layer candidate only (see SPIKE-02), non-blocking. |
| Topology | K-nearest-neighbor scatternet |
| Reliability | Tiered by message type |
| Store-and-forward | Text/presets only, 10-minute window |
| PTT | 10 s hard cap, arrival-order playback queue, hazard presets preempt |
| Codec | Codec2 3200 bps, auto-drop to 1200 on degraded links |
| Pairing | QR code, group key, no accounts, no internet |

## Architecture

```
┌──────────────────────────────────────────────┐
│ App: PTT UI, presets, TTS, roster            │
├──────────────────────────────────────────────┤
│ Message layer (platform-agnostic core):      │
│ flood + TTL + dedup, tiered delivery,        │
│ store-and-forward, Codec2 encode/decode      │
├──────────────────────────────────────────────┤
│ Transport abstraction (best link per peer)   │
├────────────────┬─────────────────────────────┤
│ BLE GATT       │ Boosters (opportunistic):   │
│ backbone       │ MPC (iOS), Wi-Fi Aware      │
│ (always on)    │ (Android now; cross-platform│
│                │ pending SPIKE-02)           │
└────────────────┴─────────────────────────────┘
```

## 1. Transport layer

**K-nearest scatternet.** Every phone runs dual-role (BLE central + peripheral) simultaneously.

- Connection manager maintains GATT links to the 2–3 strongest-RSSI neighbors.
- Link scoring re-evaluated every ~10 s; add/drop with hysteresis to prevent flapping between similar-RSSI neighbors.
- On link drop: automatic rescan + reconnect (behavior validated in SPIKE-01).

**GATT contract** (evolves SPIKE-01 scaffold), one custom service:

| Characteristic | Properties | Purpose |
|---|---|---|
| `TX` | write-without-response | chunked payload, central → peripheral |
| `RX` | notify | chunked payload, peripheral → central |
| `CTRL` | read/write | handshake: identity, MTU report, clock offset |

**Boosters** are transparent to the message layer: transport abstraction picks the best live link per peer. MPC for iOS↔iOS, Wi-Fi Aware for Android↔Android. Cross-platform Wi-Fi Aware (iOS 26 `WiFiAware` framework) is currently not production-ready (NDP data-path failures iOS↔Android, near-zero Android Aware-4.0 hardware support) — tracked in `SPIKE-02-wifi-aware.md`; if it matures, it slots in as a booster upgrade with zero mesh changes.

## 2. Message layer

Platform-agnostic core (no BLE imports), identical on both platforms.

**Envelope** (CBOR, chunked to negotiated MTU):

```
{ msgId: 8B random, senderId, type, ttl, timestamp, payload }
```

**Flood:** each node rebroadcasts once to all live links except arrival link. Default TTL 8. Dedup via seen-msgId LRU (500 entries / 15 min, whichever first).

**Tiered delivery:**

| Tier | Types | Behavior |
|---|---|---|
| Reliable | text, presets | Per-recipient ACKs flood back; sender retries until ACKed or 10-min expiry |
| Best-effort | PTT voice blobs | Flood once, no retry — stale voice is worthless |
| Fire-and-forget | presence beacons | Advertising payload, no ACK, no S&F |

**Store-and-forward:** text/presets only. Each node buffers reliable messages for 10 min; on peer rejoin (new link + roster diff), replays undelivered messages newest-first.

**Chunking errors:** receiver NACKs missing chunks once if sender still adjacent; else discard (voice) / whole-message retry via reliable tier (text).

## 3. Voice pipeline

- **Encode:** mic → Codec2 3200 bps, streamed into blob during PTT hold; blob finalized on release, then flooded. 10 s cap ≈ 4 KB blob → 2–4 s per BLE hop at realistic floor.
- **Adaptive rate:** drop to Codec2 1200 when measured link throughput falls below threshold (threshold set from SPIKE-01 data).
- **Playback:** whole-clip decode + play (no partial playback). Arrival-order queue; clips never interrupt each other. **Exception:** hazard presets ("CAR", "hazard ahead") TTS preempts immediately; interrupted clip resumes after.
- **Presets:** text-only on the wire; receiver renders via local TTS. Zero audio payload.

## 4. Product / UX (v1 scope)

**Three screens:**

1. **Ride** — large PTT button; preset grid (stopping / hazard / puncture / regroup / left / right); roster strip with per-rider freshness dot (time since last presence beacon).
2. **Group setup** — create/join via QR (group key + identity). No accounts, no internet, ever.
3. **Settings** — display name, TTS voice, audio routing.

**Audio routing:** whatever is connected — bone-conduction, earbud, speaker. No headset requirement.

**Input v1:** on-screen PTT (mounted phone). Headset media-button PTT = stretch. Voice activation out of scope.

**Security v1:** AES-GCM per-message with group key from QR pairing. Threat model: privacy from bystanders, not targeted adversaries.

## Error handling

- Link drop → auto rescan/reconnect (connection manager).
- Partial blob after timeout → NACK-once policy above.
- Duplicate msgId → drop silently.
- Rejoining peer → S&F replay (reliable tier only).

## Testing

- **Message layer:** pure-logic core, unit tests with simulated topology churn (gap-out, rejoin, partition, dup floods).
- **Codec:** Codec2 encode/decode golden-file round-trip tests, both platforms.
- **Field:** SPIKE-01 protocol conditions (bench → outdoor LoS → pocketed → backgrounded → walk-apart reconnect).

## Out of scope (v1)

Live full-duplex voice, photos/GPS pins (booster-era features), LoRa hybrid, voice activation, >20 riders.

## Roadmap

1. **SPIKE-01** — iOS↔Android BLE throughput (make-or-break; gates everything)
2. **SPIKE-02** — Wi-Fi Aware exploration (time-boxed 1 evening, non-blocking)
3. Codec2 round-trip both platforms
4. Message layer core + tests
5. Transport: scatternet connection manager
6. Presence/roster
7. App screens + TTS
8. Boosters
9. Field test: real ride, 3+ riders
