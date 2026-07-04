# Spike 01 — iOS↔Android BLE Throughput & Reliability

Everything in DESIGN.md assumes BLE GATT can carry Codec2 voice blobs cross-platform. Validate that first, on real hardware, before building any mesh code.

## Scope note (2026-07-05)

No Android hardware or toolchain available — Android side **parked, primary iOS↔Android question stays open**. Interim reduction: **iPhone ↔ macOS** peer over the same GATT contract (CoreBluetooth is API-identical on macOS; Mac side needs no signing and is fully automatable). This validates protocol code, MTU negotiation, chunked throughput, and rough range (walk the phone away from the Mac). Phone↔phone radio behavior and Android numbers come later when hardware exists. iPhone on hand: 14 Pro Max (BLE background modes work on free personal team — no paid-account gate, unlike SPIKE-02).

## Question to answer

Can two phones (worst case: iPhone central/peripheral ↔ Android) sustain a BLE GATT link that delivers a 3-second Codec2 PTT blob within acceptable time, at rider-realistic distances, with the apps backgrounded?

## Pass / fail thresholds

A 3 s PTT clip at Codec2 3200 bps ≈ **1.2 KB** (+ framing, say 1.5 KB).

| Metric | Pass | Marginal | Fail |
|---|---|---|---|
| Sustained app-level throughput | ≥ 10 kbps | 4–10 kbps (drop to Codec2 1200) | < 4 kbps |
| 1.5 KB blob delivery time | ≤ 2 s | 2–5 s | > 5 s |
| Text message (100 B) latency | ≤ 500 ms | 0.5–2 s | > 2 s |
| Discovery→connected (foreground) | ≤ 5 s | 5–15 s | > 15 s |
| Discovery, iOS app backgrounded | ≤ 30 s | 30–90 s | > 90 s |
| Usable range, phones handheld outdoors | ≥ 50 m | 20–50 m | < 20 m |
| Link survival while walking apart/together | reconnects unaided | manual retry | drops permanently |

If iOS↔Android lands in "fail", the pure-phone concept is dead as spec'd → revisit design space option 2/3 (LoRa companion).

## Test matrix

Pairings: iPhone↔Android (primary), Android↔Android and iPhone↔iPhone (baselines).
For iOS↔Android, test **both role assignments** (iPhone as central vs. peripheral — behavior differs meaningfully).

Conditions, in order:
1. Bench, 1 m, both apps foreground — protocol correctness + max throughput
2. Outdoors LoS: 10 / 25 / 50 / 75 / 100 m, foreground
3. Phones in jerseys/pockets, bodies between, 25 m
4. iOS app backgrounded (screen locked): discovery + throughput
5. Both backgrounded, walk apart until drop, walk back — reconnect behavior
6. (Stretch) actual slow ride-by at ~15 km/h

## What to measure and how

Send numbered, timestamped chunks; receiver logs arrival time and gaps. Log to CSV on-device, compare clocks via a sync handshake at session start. Capture per-run: negotiated **MTU**, **connection interval**, PHY (1M/2M/Coded), RSSI, chunk loss, effective kbps.

Throughput levers to exercise:
- Request max MTU (Android: 517; iOS grants ~185 typically — this is the cross-platform limiter)
- Android: `requestConnectionPriority(CONNECTION_PRIORITY_HIGH)`
- Prefer **write-without-response** (central→peripheral) and **notifications** (peripheral→central); measure both directions
- Try 2M PHY where both sides support it (Android↔Android only, most likely)

## Scaffold

Two throwaway apps, one shared GATT contract:

**GATT service** (custom UUID):
- `TX` characteristic — write-without-response, chunked payload in
- `RX` characteristic — notify, chunked payload out
- `CTRL` characteristic — handshake: clock sync, MTU report, test-run config (chunk size, count, pacing)

**Android** (Kotlin): `BluetoothLeAdvertiser` + `BluetoothGattServer` for peripheral role; `BluetoothLeScanner` + `BluetoothGatt` for central. Foreground service. On-screen live stats + CSV export.

**iOS** (Swift): `CBPeripheralManager` / `CBCentralManager`. Include `bluetooth-central` + `bluetooth-peripheral` background modes; test with and without.

Keep UI to one screen: role toggle, start test, live kbps/RSSI/MTU, export button.

## Timebox

2–3 evenings: one for the apps, one for bench + outdoor runs, one buffer for the iOS-backgrounded weirdness that will inevitably appear.

## Deliverable

Fill results into the table above; decision at the bottom: **proceed to mesh layer / adjust codec+expectations / pivot to LoRa hybrid.**
