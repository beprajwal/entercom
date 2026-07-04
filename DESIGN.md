# Entercom — Offline Bike Group Comms

Phone-only, internet-free communication for riders. Text + walkie-talkie push-to-talk (PTT) voice across a group of 2–20 riders, relayed rider-to-rider over a mesh. No cell reception required.

## Requirements

- Works with zero internet / cell coverage
- All three pairings: iOS↔iOS, iOS↔Android, Android↔Android
- Walkie-talkie-quality PTT voice (not HD, not full-duplex)
- Text + preset messages ("stopping", "hazard ahead", "puncture") with TTS playback so nobody reads while riding
- Group relay: messages hop across riders spread out beyond single-radio range
- Target per-hop range: up to ~100 m line-of-sight; group span extended via relay

## Transport landscape

| Transport | Range (outdoor LoS) | Bandwidth | iOS↔Android? | Verdict |
|---|---|---|---|---|
| BLE (GATT) | ~30–80 m (phone antennas) | ~10–50 kbps cross-platform | **Yes** | **Universal backbone** |
| BLE Coded PHY (long range) | 100–200 m | Very low | Spotty iPhone support | Bonus where available |
| Wi-Fi Aware / Wi-Fi Direct | ~50–100 m | High (voice/video capable) | No (Android-only for 3rd-party apps) | Android↔Android booster |
| MultipeerConnectivity (AWDL) | ~30–60 m | High | No (Apple-only) | iOS↔iOS booster |
| Hotspot (infra Wi-Fi) | Similar to Wi-Fi Direct | High | Yes, but pins one phone as AP | Fallback only |
| Classic Bluetooth | ~10–30 m | Medium | No (SPP blocked on iOS; no phone-to-phone voice profile) | Not usable |
| NFC | Centimeters | — | — | Pairing tap only |

**Key conclusion:** intersecting "what a third-party app can use on both platforms" leaves exactly one universal transport: **BLE GATT**. This is the same conclusion Bridgefy and Briar reached.

## The core insight: walkie-talkie quality makes voice fit BLE

BLE's low bandwidth kills HD audio — but a radio-grade vocoder like **Codec2** produces intelligible speech at **1,200–3,200 bps** (< 0.5 KB/s). That fits through BLE with headroom.

PTT is half-duplex, so a transmission is not a stream — it's a short compressed **audio blob**. Blobs are flooded through the mesh exactly like text messages: same ID, TTL, dedup, store-and-forward. **Voice and text become the same plumbing.** A rider three hops back hears "gate ahead, slowing" a second or two late — fine for walkie-talkie semantics.

Live full-duplex voice is explicitly out of scope: every mesh hop adds latency/jitter, so relayed real-time audio falls apart after one hop. This is why Sena/Cardo cost what they cost (tuned RF, dedicated antennas); two phones in jersey pockets can't replicate it, and don't need to.

## Mesh / relay model

**Controlled flooding (gossip), not routing tables.** Group topology churns constantly (surges, drop-backs, gaps), so computed routes are stale on arrival. Instead:

- Every message gets a unique ID + hop limit (TTL)
- Each phone rebroadcasts once; dedup on seen IDs
- Same model as BLE Mesh and Bridgefy

**Store-and-forward (delay-tolerant networking).** When a rider gaps out of range, neighbors hold the message and re-offer it when they drift back in. The back rider 300 m behind still gets "stopping at the gate" as it hops down the line.

**Presence layer.** Always-on BLE advertising beacons carry "who's near me", keeping the mesh graph alive even with phones pocketed.

## Stacked architecture

```
┌──────────────────────────────────────────────┐
│ App: PTT UI, presets, TTS playback, roster   │
├──────────────────────────────────────────────┤
│ Message layer: ID + TTL flood, dedup,        │
│ store-and-forward, Codec2 encode/decode      │
├──────────────────────────────────────────────┤
│ Transport abstraction (best link per peer)   │
├────────────────┬─────────────────────────────┤
│ BLE GATT       │ Opportunistic boosters:     │
│ (universal     │ MultipeerConnectivity (iOS) │
│ backbone,      │ Wi-Fi Aware (Android)       │
│ always on)     │ spin up close-range, tear   │
│                │ down after                  │
└────────────────┴─────────────────────────────┘
```

The mesh never *depends* on Wi-Fi; it just gets faster when a booster link is available (voice clips, photos, GPS pins).

## Honest caveats (mostly iOS-shaped)

- iOS BLE advertising is throttled when backgrounded → slower discovery; needs the background-audio / bluetooth entitlements and careful state-restoration work
- iOS is the bandwidth limiter on cross-platform BLE (~10–20 kbps realistic floor)
- Coded PHY (long-range BLE) support on iPhones is spotty → lean on relay, not per-hop range
- Android needs a foreground service to keep relaying with screen off
- Constant meshing drains battery → power bank becomes part of the kit
- Bodies, bikes, and wind noise degrade real-world range well below spec numbers

## Design space (for reference)

1. **Pure phone app** (this project): cheapest, hardest, ~100 m hops
2. **Phone + cheap LoRa node** (Meshtastic-style, $25–40/node): kilometers of range, same flood+TTL model, sidesteps all phone-radio limits — most reliable for big groups
3. **Hybrid**: phone mesh with optional LoRa bridge nodes

## Roadmap

1. **Spike: iOS↔Android BLE throughput/latency on real devices** ← make-or-break; see `SPIKE-01-ble-throughput.md`
2. Codec2 integration: record → encode → blob → decode → play, on both platforms
3. Message layer: flood, TTL, dedup, store-and-forward (2 devices, then 3+ for relay proof)
4. Presence/roster via BLE advertising
5. Opportunistic boosters (MPC on iOS, Wi-Fi Aware on Android)
6. Field test: real ride, pocketed phones, 3+ riders

Prior art to study: Bridgefy SDK (BLE+Wi-Fi offline mesh), Briar, Berty, BLE Mesh spec, Meshtastic.
