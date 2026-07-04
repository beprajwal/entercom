# Spike 02 — Wi-Fi Aware (iOS 26 `WiFiAware` framework)

Time-box: **1 evening. Non-blocking** — BLE backbone design proceeds regardless of outcome. This spike only decides whether Wi-Fi Aware can be a booster (and eventually the cross-platform high-bandwidth booster).

## Context (verified 2026-07-04)

- iOS 26 added the `WiFiAware` framework (WWDC25 session 228): third-party device-to-device Wi-Fi, open standard, theoretically interoperable with Android's Wi-Fi Aware (API since Android 8).
- **Known-bad, per Apple dev forums thread 790195:** iOS↔Android pairing partially completes but NDP (data path) fails — iPhone doesn't respond to Android subscribers. Open Apple bugs: FB19568037, FB19570341, FB19683706.
- Android Aware-4.0 pairing hardware support near-zero: Galaxy S25 yes; Pixel 9 / Xiaomi 14 / S23 Ultra no.
- Requires Wi-Fi Aware Specification 4.0 on both ends; iOS 26+ on iPhone.

## Finding (2026-07-05): paid developer account required

Device deployment blocked with a free/Personal team: Xcode refuses to provision — *"Personal development teams … do not support the Wi-Fi Aware capability."* The `com.apple.developer.wifi-aware` entitlement requires the paid Apple Developer Program. No workaround (dropping the entitlement produces runtime `EntitlementMissing` failures). Probe app is code-complete and builds; device runs parked until a paid account is available. Note for DESIGN.md: this also raises the distribution floor for any Wi-Fi Aware booster in the real app — BLE backbone (SPIKE-01) has no such gate.

## Questions to answer

1. **iOS↔iOS** (primary — booster value vs MultipeerConnectivity):
   - Discovery + connect time? Throughput? Range outdoors?
   - Background behavior: does a session survive screen lock / app background? (MPC's fatal flaw — if Aware does better, it replaces MPC as the iOS booster.)
2. **iOS↔Android** (secondary, expectation: fail):
   - Reproduce forum findings on available hardware. Does pairing complete? Does NDP establish?
   - Only attempt if an Aware-4.0-capable Android device (e.g. Galaxy S25) is on hand — otherwise skip, note untested.
3. **API ergonomics:** does `WiFiAware` fit the transport-abstraction interface (connect/send/receive/teardown per peer)?

## Pass / fail

| Outcome | Consequence |
|---|---|
| iOS↔iOS works, survives backgrounding | Aware replaces MPC as iOS booster in design |
| iOS↔iOS works foreground-only | Aware = MPC-equivalent; keep MPC decision open, pick whichever API is nicer |
| iOS↔Android NDP establishes | Huge: promote to cross-platform booster track, add follow-up spike for real throughput matrix |
| iOS↔Android fails (expected) | Confirm booster stays platform-siloed; recheck each iOS point release |

## Method

Minimal SwiftUI app: `DevicePicker(.wifiAware(...))` pairing flow, publish/subscribe roles, send timestamped chunks (reuse SPIKE-01 measurement approach: MTU-ish chunk size, CSV log, throughput + latency). Android side (if S25 available): `WifiAwareManager` publish/subscribe + socket over NDP.

## Deliverable

Fill outcome table; one-paragraph verdict appended here. Update design spec booster section if any row changes.
