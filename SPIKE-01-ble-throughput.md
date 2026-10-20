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

## Results — iPhone 14 Pro Max ↔ MacBook (2026-10-19)

Bench at 1 m unless noted. 180 B chunks, 5 ms gap, write-without-response (central→peripheral) on TX. Negotiated MTU **512** both directions (far above the ~185 the plan assumed). Latency column in the CSVs is meaningless cross-device (unsynced clocks) — throughput and loss are the trustworthy numbers.

| Metric | iOS↔Mac | iOS↔Android | Verdict (iOS↔Mac) |
|---|---|---|---|
| Sustained throughput, iPhone→Mac (iPhone central) | 218–232 kbps, 0% loss (5 runs × 500) | UNTESTED | **Pass** |
| Sustained throughput, Mac→iPhone (iPhone peripheral) | 166 kbps, 0% loss | UNTESTED | **Pass** |
| 1.5 KB blob (9×180 B, no gap) | 9/9, ≤ 0.2 s* | UNTESTED | **Pass** |
| Text message (1×100 B) | 1/1, ≤ 0.13 s* | UNTESTED | **Pass** |
| Discovery→connected, foreground | 1.2–2.7 s (one run hit one "failed to encrypt" retry, recovered unaided) | UNTESTED | **Pass** |
| Discovery, iPhone screen locked (iPhone peripheral) | 10.1 s; then 500/500, 0% loss, 145 kbps while locked | UNTESTED | **Pass** |
| Range, indoors same floor, several interior walls, ~10–15 m | 5000/5000 both runs, 0% loss; avg 182–218 kbps, worst 1 s window ~53 kbps; never dropped | UNTESTED | Pass for indoor; **outdoor ≥ 50 m untested** |
| Range, through a floor | Dropped on reaching the ground floor from the first floor (stairwell, floor slab + walls between) | UNTESTED | Floor/slab is the limiter indoors |
| Link survival walking apart/together | Dropped downstairs; reconnected on its own ~90 s later once outside, roughly below the laptop's room — back to 218–252 kbps immediately, no app interaction | UNTESTED | **Pass** (reconnects unaided) |

\* Upper bound: the receiver's run clock starts on the CTRL config write, and the sender sleeps 150 ms after that write before the first data chunk — so most of this is harness padding, not air time.

Not yet run: iPhone-as-central while locked (Send test needs a tap, so it needs a timer/auto-send), outdoor LoS distances, pocket/body blocking, ride-by. The drop walk carried no data on the way out, so the throughput fall-off curve before the drop wasn't captured.

### Verdict (interim)

For iOS↔Apple-peer, BLE GATT clears every throughput/latency/discovery bar by 10×+ margins, including with the iPhone locked — the backgrounded-peripheral make-or-break holds. Headroom is large enough that Codec2 3200 needs no downgrade. **Proceed toward the mesh layer on the iOS side**, but the primary question (iOS↔Android) remains open until Android hardware exists; iOS↔Android is where MTU and connection-interval limits will actually bite.

## Results — Android (SPIKE-01b, 2026-10-20)

**Verdict (iPhone 14 Pro Max ↔ realme C51, Android 15, 1 m): PASS.** Both role assignments carry 186–229 kbps with 0% loss at MTU 512 on 2M PHY — ~18× the 10 kbps bar; blob and text well inside their latency bars. Android-as-central discovery is Marginal (5.5 s vs 5 s). The pure-phone concept holds cross-platform. Not run: locked iPhone, locked Android, walk-away/range. Design consequence for the Android port: never rely on Android *finding* a locked/backgrounded iPhone — keep Android advertising so the iPhone (which can scan for our service UUID in the background) connects as central; treat Android-central→iPhone as foreground-only until a locked-iPhone test says otherwise.

Android probe: `spikes/BLEProbeAndroid` (Kotlin, package `com.beprajwal.bleprobe`), same GATT contract, chunk format, terminator and CSV as BLEProbe/blepeer. Android device: realme C51 (RMX3830), Android 15, Unisoc T612. Bench at ~1 m, 180 B chunks, 5 ms gap for SEND TEST. Android central requests MTU 517, `CONNECTION_PRIORITY_HIGH` and 2M PHY; Android↔Mac negotiated **ATT MTU 517 (512 B payload), 2M PHY** both ways.

| Metric | Android↔Mac | iOS↔Android | Verdict (Android↔Mac) |
|---|---|---|---|
| Throughput, Mac central → Android peripheral (TX write-without-response) | 160–178 kbps, 0% loss (3 × 500)† | iPhone central → realme: **228.6 kbps**, 0% loss (1 × 500) | **Pass** |
| Throughput, Android peripheral → Mac central (RX notify) | 159–198 kbps, 0% loss (5 × 500) | realme notify → iPhone central: 149–191 kbps sender-side (2 × 500); iPhone receive CSV lost to an app restart | **Pass** |
| Throughput, Android central → Mac peripheral (TX write-without-response) | 174–178 kbps, 0% loss (3 × 500); sender-side 175–179 kbps | realme central → iPhone peripheral: **186–190 kbps**, 0% loss (3 × 500) | **Pass** |
| 1.5 KB blob (9×180 B, no gap) | Mac→Android 9/9, ≤ 0.18–0.27 s*; Android central→Mac 9/9, 0.07–0.08 s§; Android notify→Mac 9/9, ~0.07–0.09 s‡ | iPhone→realme 9/9 in 0.18–0.27 s; realme→iPhone 9/9 | **Pass** |
| Text message (1×100 B) | Mac→Android 1/1, ≤ 0.15–0.18 s*; Android central→Mac 1/1, 0.045 s§; Android notify→Mac 3/3 delivered (no timing‡) | iPhone→realme 1/1 in 0.12–0.15 s; realme→iPhone 1/1 | **Pass** |
| Discovery→connected, foreground | Mac central finds Android: 1.7–2.6 s; Android central finds Mac: 6.0 s (5 s of it in connectGatt → link up; one run) | realme central finds iPhone in 0.1 s, connected in 5.5 s (link up 3.9 s); iPhone finds realme: not timed | **Pass** (Mac central); **Marginal** (Android central, 1 run) |
| Discovery / throughput, iPhone screen locked | n/a | NOT RUN (user call, 2026-10-20) | Open risk: locked iPhone's service UUID moves to the overflow area Android can't filter on |
| Discovery / throughput, Android screen locked (foreground service keeps the link) | UNTESTED | UNTESTED | — |
| Range / walk-away, reconnect unaided | UNTESTED | UNTESTED | — |

\* Same upper bound as the iOS↔Mac table: the receiver's clock starts on the CTRL write and blepeer sleeps 150 ms before the first chunk. The Android sender waits for the CTRL write response instead of sleeping, so Android-as-sender blob/text numbers will read lower than iOS/Mac-as-sender ones for the same air time.
† A first run at 79 kbps was excluded: the Android side was sending notifications at the same time (auto mode on), so the link carried both directions.
‡ Notify direction: the receiver (central) starts its clock on the first chunk, so this excludes the first chunk's air time. A one-chunk text therefore has no duration, only delivery.
§ The Android sender waits for the CTRL write response, not a fixed 150 ms, so this is close to true air time from CTRL receipt to the last chunk.

**Bug found and fixed:** a one-chunk notify run (Android TEXT → a Mac or iPhone central) crashed the receiver. A lazily started run stamps `startedAtNanos` after the chunk's `receivedAtNanos`, and `RunStats.kbps` then underflowed a UInt64 (blepeer exit 133, SIGTRAP). `MeasureCore.RunStats.kbps` now returns 0 when the run ends before it starts. Both blepeer and BLEProbe iOS were rebuilt with the fix.

**Advertising gotcha:** while the Entercom Mac app was running, it advertised its own service (`E5C0DE02-…`). macOS put that UUID in the advert as an incomplete list and dropped blepeer's `E5C0DE01-…`, so Android couldn't find the probe until that app quit. One advert per Mac radio: quit other BLE apps before probing. A related problem is likely on a backgrounded iPhone: iOS moves service UUIDs into the Apple "overflow area" when the app is not foreground, and Android's service-UUID scan filter can't match it. **Android central + locked iPhone peripheral is the pairing most likely to fail**, so test it on purpose.

Latency column in the Android CSV is 0: cross-device clocks are unsynced (the same caveat as above).

### Device test script: iPhone ↔ realme

Both apps show one screen. On iOS, the iPhone app is **BLEProbe**: pick a role, then press **Start**. On Android, the realme app is **BLEProbe**: press **PERIPHERAL** or **CENTRAL**, and **STOP** to switch roles. Data always flows central → peripheral on TX. The Android app can also send as peripheral (notify on RX); the iPhone peripheral cannot send. Keep **Auto** unticked on the realme for the bench runs; it fires a SEND TEST every 10 s and would mix both directions.

Bench, 1 m, both screens on:

1. **iPhone central → Android peripheral.** realme: STOP, then PERIPHERAL. iPhone: Central (sender), then Start. Wait for "connected" on both. Write down the iPhone's "MTU … · Xs to connect".
   iPhone: tap **Send test** (500 × 180) three times, ~10 s apart. Then tap **Blob 1.5 KB** twice and **Text 100 B** twice.
   Read the realme's "last run" line (recv/expected · loss · kbps · seconds).
2. **Android peripheral → iPhone central (notify).** Same connection. On the realme, tap SEND TEST twice, then BLOB and TEXT. Read the iPhone's "recv … · loss … · kbps" line.
3. **Android central → iPhone peripheral.** realme: STOP. iPhone: kill and reopen the app, choose Peripheral (receiver), then Start. realme: CENTRAL. Wait for "connected"; note "Xs to connect" on the realme.
   realme: tap SEND TEST three times, then BLOB twice and TEXT twice. Read the iPhone's line.

Locked:

4. Repeat step 3, but lock the iPhone before pressing CENTRAL on the realme. If the realme never connects within 90 s, that's the iOS overflow-area limitation: record it as a fail and the most important finding.
   If it does connect, tick **Auto** on the realme. The iPhone stays locked and keeps receiving a 500-chunk run every 10 s. Unlock after a minute and read the iPhone's last run.
5. Repeat step 1 with the realme locked (power button) and **Auto** ticked. The realme peripheral keeps notifying the iPhone every 10 s. Read the iPhone's numbers.

Walk-away (Auto ticked on whichever side is sending):

6. Leave one phone on a table. Walk the other away outdoors with line of sight. Note the live kbps every ~10 m until it reads 0 and the state shows "disconnected". Then walk back and note the distance where "connected" returns without touching either app.

Collect the numbers:

- realme: `adb -s <device> pull /sdcard/Android/data/com.beprajwal.bleprobe/files/bleprobe.csv`, plus `adb logcat -s BLEProbe` for the event log (every closed run is also logged as `CSV …`).
- iPhone: Export → share the CSV.

The `run…-mtuN` label carries the negotiated max write/notify payload (ATT MTU − 3, capped at 512) on both platforms.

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
