# M4 Locked — Send While the iPhone Is Locked — Design Spec

Date: 2026-10-20
Status: decided (§10, 2026-10-20) · Phase A groundwork (non-UI) in progress; card, island, controls and Settings UI await design approval
Parent: `2026-10-19-walkie-talkie-design.md` (M1), `2026-10-19-m2.3-links-design.md` (AUTO radio), `2026-10-19-m3-loops-design.md` (loops, session holds, hands-free). Milestone **M4 · Full app**. Issue: #32 (send while iPhone is locked).

## Summary

A rider with the phone in a pocket or on the handlebar, locked, must (a) keep hearing clips and presets and (b) **send** a clip and presets without unlocking. Receiving while locked already works (M1 checklist item 7). Sending does not: iOS refuses to *start* a recording from the background, the app is suspended between Bluetooth events, and MultipeerConnectivity dies the moment the app leaves the foreground.

Apple offers exactly one lock-screen talk surface that needs no unlock and activates the mic from the background: the **PushToTalk framework**. Its entitlement is **not available to a free personal team** (§1.1), so it cannot be built on team GY9DN5AY64 today. The recommendation is therefore two phases behind one seam:

- **Phase A (free team, now): "Standby mic + lock-screen card + controls."** Keep a silent mic engine running while a loop is on air (the wake-word pipeline minus the analyzer), so the app is never suspended, the mesh keeps relaying, and a tap on a **Live Activity** button (Lock Screen, Dynamic Island) or a **Control** (Lock Screen corners, Control Center, Action Button) starts a clip from audio that is already flowing. Tap to talk, tap to stop, 10 s cap. Presets are one tap. The mesh goes BLE-only while locked.
- **Phase B (paid Apple Developer Program): Apple PushToTalk.** System press-and-hold Talk button on the Lock Screen, system chimes, the system activates the mic for us, hands-free accessory buttons. Our BLE mesh stays the transport (no server, no APNs). Phase A's card and controls stay as the receive/preset surface.

If PushToTalk never becomes available, Phase A **is** the product.

## 0. What happens today when the phone locks (as built)

- `UIBackgroundModes` = `bluetooth-central`, `bluetooth-peripheral`, `audio` (`Entercom/project.yml`). No Live Activities, no widget extension, no App Group, no state restoration identifiers (`BLETransport.start()` creates both managers without options).
- **Audio.** `AudioSetup.configureSession` sets `.playAndRecord` once at launch (`.duckOthers`, or `.mixWithOthers` with the wake word on) and never again while an engine runs. Session *activation* is reference-counted by holds (`AudioSetup.acquire/release`); the last release deactivates. Receiving while locked works because a clip arriving over BLE wakes the app, `SystemAudioOutput` takes a hold and activates the session for playback (allowed: the session is mixable), plays, releases.
- **Sending while locked.** `AppModel.pttDown` only runs from the plate; `RootView.onChange(scenePhase)` calls `pttUp()` on leaving the foreground. `VoiceRecorder.start()` starts a fresh `AVAudioEngine` input — Apple: "it is not possible to start a recording from the background" (§1.3) — so even a hypothetical background trigger would get `AUIOClient_StartIO failed`. With **WAKE ON** the hands-free pipeline keeps the mic live all ride ("needs the `audio` background mode to survive a locked screen", `HandsFreeEngine` doc) — the only path that sends while locked today, and it is BETA.
- **Mesh.** With the screen locked the app runs only while audio I/O is active or for ~10 s after a CoreBluetooth delegate callback (§1.5). `Messenger`'s 10 s presence timer, relay holds, ACK windows and replays run only in those windows. MPC: "never meant to be used in the background" and deprecated in Xcode 27 (§1.6); `CompositeTransport` falls over to BLE only after MPC reports `.notConnected`, which "can take a long time" (`MPCTransport` doc).
- **Earbud button** (BETA, `EarbudTrigger`): needs Now Playing ownership, which a mixable session rarely gets; unproven on device.

## 1. Facts that bound the design (Apple, current)

### 1.1 Entitlements vs. the free team

Apple's capability matrix (columns ADP / ADEP / "Apple Developer" — free account holders who "can't distribute apps") [S1]:

| Capability | Paid (ADP) | Free personal team |
|---|---|---|
| Background modes | yes | **yes** |
| App groups | yes | **yes** |
| Data protection, Keychain sharing | yes | yes |
| **Push to Talk** | yes | **no** |
| Push notifications | yes | no |
| Network extensions (Local Push Connectivity) | yes | no |
| Live Activities, widgets, controls, App Intents | no capability needed | **yes** (`NSSupportsLiveActivities` plist key only) |

So on GY9DN5AY64: Live Activities, Controls, App Intents and an App Group are available now; PushToTalk needs the $99 program. Apple's own setup steps for PTT also add the Push Notifications capability [S2], which a free team cannot sign either.

### 1.2 PushToTalk framework (`PTChannelManager`, iOS 16+)

- "A person can only join a channel when a PTT app is running in the foreground — with explicit user interaction" [S2]; `PTChannelError.appNotForeground` otherwise [S4]. Join when the loop goes on air (always a foreground action). "The framework uses shared system resources, so only one PTT channel can be active on the system at a time" (`channelLimitReached` if another PTT app holds it).
- System UI: "a blue pill will appear in the status bar" (the Dynamic Island on phones that have one); tapping it shows "the name of the Push To Talk channel ... and an image provided by the app"; "I can transmit audio to the channel by pressing and holding the Talk button"; "The PushToTalk system UI can also be accessed from the Lock Screen"; Leave button in the system UI [S3]. Press-and-hold, works locked, no Face ID.
- Transmit: "Start PTT transmissions from the system UI or by calling `requestBeginTransmitting`. Begin transmission when the app is running in the foreground or following a characteristic change from a CoreBluetooth device" [S2][S5]. Then `didBeginTransmittingFrom` (`.userRequest` / `.developerRequest` / `.handsfreeButton`), then **`didActivate audioSession`**: "wait for the framework to call `channelManager(_:didActivate:)` ... This allows for recording audio even if the app is in the background." "Let the system activate and deactivate the audio session." "you should still configure your audio session's category to play and record when your app launches" [S3]. "The system provides built-in sound effects to indicate that the microphone is in an activated or deactivated state. Don't provide sound effects for these events." After `didEndTransmitting` / `didDeactivate` "the system then returns the app to a suspended state if it's running in the background. Use `beginBackgroundTask` to request additional runtime" [S2].
- Receive: designed around an APNs `pushtotalk` push (ephemeral token per channel) or Local Push Connectivity (Network Extension, managed networks) [S2]. Neither applies to us. The in-process alternative: `setActiveRemoteParticipant(_:channelUUID:)` — "When you receive incoming audio from a remote participant, set the participant value, which updates the system user interface and blocks transmission by the local user. When the user stops speaking, set the active participant to nil" [S6]. Whether calling it outside a push also activates the audio session is not documented → **spike B1**. Our own activation for playback already works while locked (§0), so receive does not depend on it.
- `PTTransmissionMode.fullDuplex` lets the rider begin transmitting while receiving [S2] — we queue whole clips, so no reason to let the system block the Talk button. `setAccessoryButtonEventsEnabled` (iOS 17) maps wired-headset/CarPlay play-pause to begin/end transmission [S7]. `PushToTalkTransmissionIntent` (iOS 17.4) lets a Control / Action Button / Shortcut begin a transmission, run in the app's process [S8][S9].
- App Store note: Zello reports Apple requiring PTT apps to use the framework from iOS 26 [S10] — relevant only once Entercom is distributed.

### 1.3 Starting the microphone from the background

- Apple engineer: "In general, it is not possible to start a recording from the background. One alternative would be to implement the `AudioRecordingIntent` protocol" [S11]. `AudioRecordingIntent` (iOS 18): "you must start a Live Activity when you begin the audio recording and keep it active as long as you record audio. If you don't start a Live Activity, the audio recording stops" [S12]. Field reports: `setActive` from an `AudioRecordingIntent` on the Lock Screen fails with 561015905 "Session activation failed" (iOS 26) and "Live Activity start failed: Target is not foreground"; forwarding to the app prompts Face ID [S13][S14]. Consensus: a cold start from the background does not work; an **already active** session can keep recording and engines on it can be restarted (our `HandsFreeEngine` relies on this after interruptions).
- Conclusion: without PushToTalk, the mic must **already be running** when the rider taps. That is the standby mic (§3).

### 1.4 Live Activities and Controls

- Live Activity buttons (`LiveActivityIntent`, iOS 17) run "in the app's process" [S15]; the app is launched in the background if needed; they do not foreground the app. "On a locked device, buttons and toggles are inactive and the system doesn't perform actions unless a person authenticates and unlocks their device" [S15] — on Face ID phones the Lock Screen is "unlocked" after a passive glance (open padlock), so the card works on the handlebar when Face ID recognises the rider and **not** in a pocket or behind dark goggles. Only `Button` and `Toggle` exist: **no press-and-hold** → tap to talk, tap to stop. A third-party card fades to black after 5–7 s of taps (no keep-awake) [S16].
- Limits: start only from the foreground (or a `LiveActivityIntent`); update from the background is fine; content ≤ 4 KB; Lock Screen card may be truncated above 160 pt; 8 h maximum, then up to 4 h more on the Lock Screen; Always-On shows `isLuminanceReduced`; the user can switch Live Activities off per app [S17].
- Controls (`ControlWidget`, iOS 18): "Perform your app's actions from Control Center, the Lock Screen, and the Action button." They run **locked by default** — "For added privacy, require device authentication before a control performs its action, as well as redact the text in a control when the device is locked" is opt-in [S18]. The intent runs in the widget-extension process unless it conforms to `LiveActivityIntent`, `AudioPlaybackIntent`, `ForegroundContinuableIntent`, `PushToTalkTransmissionIntent` or sets `openAppWhenRun`, in which case "the system performs the app intent in the app's process" [S15]. State for the control's value comes from a shared store (App Group) and refreshes when `perform()` returns or via `ControlCenter.shared.reloadAllControls()`.
- Devices on hand: iPhone 14 Pro Max (Dynamic Island, no Action Button), iPhone 13 (neither). Action Button = iPhone 15 Pro and later; Lock Screen corner controls and Control Center exist on both.

### 1.5 CoreBluetooth in the background

- `bluetooth-central`: "the system wakes up your app when any of the `CBCentralManagerDelegate` or `CBPeripheralDelegate` delegate methods are invoked"; "Upon being woken up, an app has around 10 seconds"; scanning: "your app must explicitly scan for one or more services by specifying them in the `serviceUUIDs` parameter" (we do), duplicates coalesced, "it may take longer to discover an advertising peripheral" [S19][S20].
- `bluetooth-peripheral`: "the local name of peripheral is not advertised" (we advertise none); "All service UUIDs ... are placed in a special 'overflow' area; they can be discovered only by an iOS device that is explicitly scanning for them" (we scan for `EntercomGATT.service`, so iPhone↔iPhone works with both locked; **Android cannot read the overflow area** — an issue for #34, noted there); "the frequency at which your peripheral device sends advertising packets may decrease" [S19].
- State preservation/restoration: with `CBCentralManagerOptionRestoreIdentifierKey` / `CBPeripheralManagerOptionRestoreIdentifierKey` the system keeps connections, subscriptions and the advertised data alive after it terminates the app for memory, and relaunches it into the background (`willRestoreState` first; launch options `UIApplicationLaunchOptionsBluetoothCentralsKey`) [S19]. "Apps should be session based" — a loop on air is the session.

### 1.6 MultipeerConnectivity

Apple DTS: "Multipeer Connectivity was never meant to be used in the background"; "officially deprecated in Xcode 27 beta"; other networking APIs work in the background but "don't work when the app is suspended" [S21]. Locked = BLE only. (Replacing MPC with Network framework is a separate M-later item; it doesn't change this spec.)

## 2. Options compared

| # | Option | Works locked, no unlock | Mic from background | Receives | Free team | Verdict |
|---|---|---|---|---|---|---|
| 1 | Apple PushToTalk (`PTChannelManager`) | yes: system Talk button, Lock Screen, press-and-hold | yes, system-activated | our BLE + `setActiveRemoteParticipant` | **no** | Phase B |
| 2 | Live Activity buttons (`LiveActivityIntent`) | after a Face ID glance; fades after ~6 s | no (needs a running mic) | n/a (display) | yes | Phase A surface |
| 3 | Controls + Action Button (`ControlWidget`) | yes (locked by default) | no (same) | n/a | yes, iOS 18 | Phase A surface |
| 4 | Wake word / hands-free (built) | yes | mic already live | yes | yes, iOS 26 | Phase A, as is (WAKE) |
| 4b | Earbud media button (BETA) | yes if Now Playing | mic already live | yes | yes | unproven; stays BETA |
| 5 | Cold mic start via `AudioRecordingIntent` | no (reports: fails locked) | no | n/a | yes, iOS 18 | rejected |
| 6 | **Standby mic** (silent input engine while on air) | enables 2, 3, 4b | makes it unnecessary | yes, app never suspended | yes | **Phase A core** |

Option 6 is the enabler: with the mic engine running, a tap from 2 or 3 is "cut a clip from the live input", not "start recording", and the audio I/O keeps the process alive for relay duty. Its costs — the orange mic indicator all ride, battery — are the costs WAKE already pays minus the recogniser.

## 3. Recommendation and phasing

**Phase A — free team, build now.** Order: A0 spikes (one evening) → A1 → A2 → A3 → A4.

- **A0 Spikes** (device, before any plan task): (1) `StandbyMic` running, phone locked 20 min on BLE: clips and presets still received, our presence still seen by the other phone with 4 bars, battery per hour; (2) a Control tap while locked (no Face ID) reaches a `LiveActivityIntent` in the app process and a clip cut from the standby input goes out; (3) same from the Live Activity button after a Face ID glance, and whether it is refused in a pocket; (4) engine restart with the session already active after a call ends.
- **A1 Mesh alive while locked** (§6): BLE restore identifiers + relaunch, MPC pause on background, presence on wake, background task around sends.
- **A2 Standby mic** (§4.2) + Settings rocker.
- **A3 Lock-screen card** (Live Activity) and Dynamic Island (§4.3, §7).
- **A4 Controls**: TALK, PRESET (§4.4, §7). iOS 18 API, availability-gated (deployment target stays 17, or raised to 18 — §10).

**Phase B — paid program.** `PTTBridge` (§5) behind the same `LockedTalk` seam; the card and controls stay. Earcons for talk start/stop are muted when the system chimes.

**Fallback.** No PushToTalk: Phase A ships; the Lock Screen talk surface is the card + corner control; press-and-hold exists only on the plate.

## 4. Architecture (Phase A)

```
App (iOS)                              EntercomWidgets (widget extension, iOS 17/18)
┌───────────────────────────────┐      ┌───────────────────────────────┐
│ AppModel                      │      │ OnAirActivity (Live Activity) │
│  ├ LockedTalk  (coordinator)  │◄─────│   Lock Screen / Dynamic Island│
│  │  ├ StandbyMic / HandsFree  │intents│ TalkControl, PresetControl    │
│  │  ├ OnAirActivityPublisher  │─────►│   (ControlWidget, iOS 18)     │
│  │  └ ControlStateStore ──────┼─App Group UserDefaults──────────────│
│  ├ Messenger / radios         │      └───────────────────────────────┘
│  └ scenePhase → BackgroundPolicy
└───────────────────────────────┘
EntercomKit: new target EntercomLocked (Foundation + ActivityKit/AppIntents, iOS only)
  OnAirAttributes · ContentState · LockedTalkState (pure reducer) · ControlState · intents
```

### 4.1 Seam: `LockedTalk`

`Entercom/App/LockedTalk.swift` — one coordinator the surfaces call into, so Phase B replaces the mic path without touching the card or controls:

- `tapTalk()` — idle → start a clip (standby: `beginClip()` on the running input; Phase B: `requestBeginTransmitting` only in the foreground, otherwise the system UI); talking → `stopTalk()`.
- `stopTalk()` — cut the clip (≥ 0.3 s), encode, `broadcast`, update the card with the delivery note; auto at the 10 s cap (`capTask` as today).
- `send(keyIndex)` — `AppModel.send(PresetKey)`; the card's line follows `.delivery` events.
- `state` → `LockedTalkState` (pure, `EntercomLocked`): the one source for the plate, the card and the controls. Inputs: loop on air / name / keys, `canTalk`, `ptt`, `roster` bars, last LCD line, receiving (`PlaybackQueue` not idle + who), delivery updates, standby/wake, ended/left, needsUnlock. Output: `ContentState` (≤ 4 KB, enforced by a test).

Intents (`EntercomLocked`, target membership app + extension): `TalkIntent: LiveActivityIntent` (toggle), `PresetIntent: LiveActivityIntent` with `@Parameter keyIndex`, both resolved through a static `LockedTalk.current` hook set by `AppModel` (the intent runs in the app's process; if the app isn't running the system launches it in the background, `launch()` loads the library and puts the active loop back on air, radios included — the loop key is `AfterFirstUnlock`, readable while locked). `perform()` awaits the broadcast before returning so the process stays alive for the BLE send and the card reload carries the result.

### 4.2 Standby mic (`EntercomVoice/StandbyMic.swift`, or a mode of `ListenPipeline`)

- Pull the tap + 16 kHz ring buffer out of `ListenPipeline` into `EntercomVoice/InputRing.swift` (iOS 17, no SpeechAnalyzer), used by both. `StandbyMic` = one `AVAudioEngine` with that tap, no analyzer, no output. Holds the session (`AudioSetup.acquire`) while running, like `HandsFree`.
- Runs whenever a loop is on air and the setting is on (not only when locked: avoids engine churn at every lock/unlock and the first-start configuration-change silence). With WAKE on, the hands-free pipeline *is* the standby mic (it already keeps the ring); `StandbyMic` is never run alongside it (one input engine, as `pauseForPTT` enforces today).
- PTT in standby — plate and lock surfaces alike — reads from the ring: `beginClip()` marks the audio time (minus 300 ms pre-roll, so the first syllable isn't lost to tap latency), `endClip()` cuts to the mark + 10 s cap. `VoiceRecorder` stays for standby-off foreground PTT. The listen-open beep is still trimmed by audio time (`OwnAudioTimeline`).
- Echo: our own playback while a clip is being cut is handled as the hands-free window does (`OwnAudioTimeline` cut) — a hazard read out mid-clip is not sent back.
- Session category is unchanged (`.playAndRecord`, set at launch, never changed while an engine runs). Standby keeps the session active all ride, so ducking must be off: standby implies `mixWithOthers` like WAKE (`wakeMode` → `mixMode = wake || standby`, re-applied through `reapplySession`).
- Settings S1: rocker **MIC STANDBY** (BETA) under VOICE & SOUND, default OFF; note text in §7.4. Open question: default per template (§10).

### 4.3 Lock-screen card (Live Activity)

- Widget extension target `EntercomWidgets` (xcodegen `app-extension`, `NSExtensionPointIdentifier com.apple.widgetkit-extension`, embedded in the iOS app only); `NSSupportsLiveActivities: true` in `Info-iOS.plist`; App Group `group.com.beprajwal.entercom` on both targets (free team: yes).
- `OnAirAttributes` (static: loopId hex, loop name, template, the six key labels + urgent index) and `ContentState` (§4.1). Requested when a loop goes on air in the foreground (`activate(route:)`), updated from `LockedTalk.state` changes (coalesced to ≤ 2/s), ended with a final state on leave / end / switch (`dismissalPolicy: .after(now + 10 min)` for an end, `.immediate` for a switch). Relaunch: `Activity<OnAirAttributes>.activities` on `launch()` → adopt or end stale ones.
- 8 h limit: `staleDate` = start + 7 h 55 m; when `activityStateUpdates` reports ended/dismissed with the loop still on air, re-request on the next foreground (`sceneBecameActive`) or inside the next `TalkIntent` (`LiveActivityIntent` may start one from the background). LCD line "LOCK SCREEN CARD EXPIRED · OPEN ONCE".
- Disabled by the user (`ActivityAuthorizationInfo().areActivitiesEnabled == false`): LCD "LOCK SCREEN CARD OFF IN SETTINGS", once per loop activation.

### 4.4 Controls (iOS 18)

- `TalkControl` (`ControlWidgetToggle`, kind `com.beprajwal.entercom.talk`): `isOn` = talking; label TALK / ON AIR; `ControlValueProvider.currentValue()` reads `ControlState` from the App Group (written by `ControlStateStore` on every `LockedTalkState` change, followed by `ControlCenter.shared.reloadAllControls()` — rate-limited to state changes that affect the control). Intent `TalkIntent` (runs in-app).
- `PresetControl` (`ControlWidgetButton`, `AppIntentControlConfiguration` so the rider picks which key; default the urgent one): label = key label.
- Text redaction when locked is left **off** for the loop name (a call sign on the Lock Screen is acceptable; §10). No authentication required (that is the point).
- Action Button: assign the TALK control (iPhone 15 Pro+; not on hand — untested).

### 4.5 Files to touch

| Area | Files |
|---|---|
| Project | `Entercom/project.yml` (widget target, App Group entitlement on iOS app + extension, `NSSupportsLiveActivities`, `UIApplicationDelegateAdaptor` launch options), `Entercom/Config/Info-iOS.plist`, new `Entercom/Config/EntercomWidgets.entitlements`, `Entercom/Config/Entercom-iOS.entitlements` |
| Package | `Package.swift`: target `EntercomLocked` (deps Core; ActivityKit/AppIntents behind `#if canImport`), tests `EntercomLockedTests`; `EntercomVoice/InputRing.swift`, `EntercomVoice/StandbyMic.swift`; `EntercomListen/ListenPipeline.swift` (use `InputRing`) |
| App | `App/LockedTalk.swift` (new), `App/AppModel.swift` (ptt via `LockedTalk`, background policy, activity publisher), `App/AppModel+Loop.swift` (activate/leave/end → card start/end), `App/EntercomApp.swift` (scenePhase → `BackgroundPolicy`; `AppDelegate` for BLE launch options), `App/Settings.swift` + `App/SettingsView.swift` (MIC STANDBY, LOCK SCREEN CARD), `App/TalkView.swift` (radio line `· STANDBY`, plate state from `LockedTalkState`) |
| Widgets | `Entercom/Widgets/EntercomWidgets.swift` (bundle), `OnAirActivity.swift` (card + island views), `TalkControl.swift`, `PresetControl.swift`, `Widgets/Theme` (Field Radio tokens duplicated: fonts must be bundled in the extension too) |
| Radios | `EntercomBLE/BLETransport.swift` (restore identifiers, `willRestoreState`, `restoreConnections`), `EntercomCore/CompositeTransport.swift` (`suspend(member:)` / `resume`), `EntercomMPC/MPCTransport.swift` (`pause()`/`resume()` tearing sessions down with `linkDown`), `EntercomCore/Messenger.swift` (`tickPresenceIfDue()`) |

## 5. Audio session under PushToTalk (Phase B)

- `App/PTTBridge.swift` (iOS 16+, `#if canImport(PushToTalk)`): `PTChannelManager.channelManager(delegate:restorationDelegate:)` created in `launch()` ("create a channel manager upon launching your app, otherwise the system tears down channels"); `requestJoinChannel(channelUUID: UUID(loopId), descriptor: PTChannelDescriptor(name: loop.name, image: mark))` when a loop goes on air (foreground); `setTransmissionMode(.fullDuplex)`; `leaveChannel` on leave / end / switch; `PTChannelRestorationDelegate` answers from `LoopLibrary` (never blocks). Errors → §8.
- **Session ownership.** `AudioSetup` gains `owner: SessionOwner` = `.app` (today) | `.system` (a PTT channel is joined). In `.system`, `acquire`/`release` keep counting holds but **never call `setActive`**; the category rule is unchanged (set once at launch; PTT asks for `.playAndRecord` at launch, which we already do).
  - Transmit: `didBeginTransmittingFrom` → `LockedTalk` enters talking (plate ON AIR, card TALKING) but the mic starts only in `didActivate` (`VoiceRecorder.start()` or the standby ring mark if standby is on); `didEndTransmitting` → stop, encode, broadcast inside `beginBackgroundTask`; `didDeactivate` → release holds without deactivating. System-sourced starts (`.userRequest`, `.handsfreeButton`) play no listen-open / roger earcon (the system chimes); `.developerRequest` (our plate, foreground) likewise, for consistency.
  - Receive: before `playback.enqueueClip/enqueueSpeech`, `await bridge.willPlay(from: name)` → `setActiveRemoteParticipant(PTParticipant(name: callSign, image: nil))` and, if spike B1 shows the system activates the session, wait for `didActivate`; otherwise activate ourselves as today. `playbackDidBecomeIdle` → `setActiveRemoteParticipant(nil)`. Half-duplex blocking is avoided by `.fullDuplex`.
  - Interruptions: unchanged (`SystemAudioOutput`, `HandsFreeEngine` already handle `.began/.ended`); `callActive` on begin → LCD "CALL IN PROGRESS".
- Standby mic under PTT: optional (PTT activates the mic itself). Keep it for relay liveness only if A0 shows the mesh needs it; otherwise STANDBY turns itself off when a channel is joined.
- The plate: a press on the plate in the foreground calls `requestBeginTransmitting` (so the system UI and chimes agree); release → `stopTransmitting`.

## 6. Keeping the mesh alive while locked

- **BLE only while locked.** `BackgroundPolicy` (App): on `scenePhase == .background` with a loop on air → `composite.suspend(member: mpc)` (MPC tears its sessions down with `linkDown`s, so `CompositeTransport` falls to BLE at once instead of waiting for MPC's late `.notConnected`); on `.active` → `resume` (advertise/browse again, re-invite). RADIO = MPC alone + locked → LCD "MPC SLEEPS WHEN LOCKED · USE AUTO".
- **Stay alive.** With STANDBY or WAKE on, audio I/O keeps the process running: timers, relays, ACKs and replays run normally. With both off, the app is suspended between BLE events; it is woken (~10 s) by every inbound frame (notify as central, write as peripheral), connection and disconnection, and advertising/discovery events. `Messenger.tickPresenceIfDue()` is called from `BLETransport` on every wake (via `events`), so our presence goes out on the neighbours' 10 s cadence even when our own timer slept. Relay holds (20–150 ms), ACK windows (≤ 600 ms) and link-up replays fit in a wake window. Sends from an intent run inside `perform()`; sends from `pttUp` while backgrounded are wrapped in `UIApplication.beginBackgroundTask`.
- **Restoration.** Restore identifiers `com.beprajwal.entercom.central` / `.peripheral`; `willRestoreState` re-adopts connected peripherals (re-discover services if needed, read CTRL again — the link identity comes from the handshake, not from memory) and republishes nothing (the peripheral manager's service and subscribers are restored by the system). `AppDelegate.application(_:didFinishLaunchingWithOptions:)` with `UIApplicationLaunchOptionsBluetoothCentralsKey` → `launch()` runs headless: loop on air restarts the radios; the Live Activity is re-adopted; no UI.
- **Advertising while locked.** Service UUID moves to the overflow area; iPhones scanning for it still find us; discovery is slower; expect joins while both phones are locked to take tens of seconds (A0 measures). iPhone↔Mac: the Mac scans explicitly, fine. Android (#34): cannot see a locked iPhone's advert; a locked iPhone must be the *central* to an Android peripheral — note for the Android transport design.
- **Relay duty.** Unchanged rules; what changes is when we run. Standby on: full duty. Standby off: duty in wake windows only — adequate for presets (store-and-forward catches up) and marginal for voice (best-effort). The card shows which (`MIC STANDBY` tag).
- **Battery.** BLE background: small (connection events, coalesced scans). Standby mic: engine + session, no analyzer — expected well under WAKE's ≤ 6 %/h SPIKE-03 budget; A0 measures both over 1 h locked. Live Activity updates: cheap at ≤ 2/s, and only on changes. Always-On display: the card renders in reduced luminance, no animation.

## 7. UI states to design

Field Radio language throughout: all caps, Chakra Petch for operator words, Fragment Mono for LCD lines, chamfered plates, signal orange only for TALKING / HAZARD / lost. Loop, never group. Content below is the full copy per state; the designer lays it out.

### 7.1 Lock Screen card (Live Activity, ≤ 160 pt)

Fixed zones: **top-left** Entercom mark + loop name; **top-right** riders count + 4 signal segments (the loop's freshest rider); **middle** one LCD line (amber on black, newest traffic); **bottom** button row: TALK (tan) · urgent key (orange) · first non-urgent key (tan). Buttons are tap-only.

| ID | State | Copy | Buttons |
|---|---|---|---|
| LA-1 | Idle on air | `SUNDAY RIDE` · `3 RIDERS ▮▮▮▮` · LCD `12:04 MARA · 2.1 S CLIP` | TALK · HAZARD · STOPPING |
| LA-2 | Talking (tap to stop) | band turns orange: `ON AIR · 07.3 S` with the draining 10 s bar; sub-line `TAP TO STOP · SENDS AT 10 S` | STOP (orange) only |
| LA-3 | Sending | `SENDING · 4.2 S CLIP` (≤ 2 s) → LA-1 with LCD `YOU · 4.2 S CLIP` | dimmed |
| LA-4 | Receiving from X | speaker glyph; LCD `MARA · 3.1 S CLIP`; preset `MARA · REGROUP`; urgent `MARA · HAZARD` in orange | TALK stays enabled |
| LA-5 | Preset sent, delivery ticks | LCD `YOU · HAZARD · ✓1/3` → `✓3/3` live; `YOU · HAZARD · NO RIDERS` | as LA-1 |
| LA-6 | Not delivered | LCD `YOU · CLIP NOT DELIVERED` (orange) | as LA-1 |
| LA-7 | No peers / link lost | `NO PEERS · SEARCHING` instead of riders; LCD last line; `RADIO BLE` | all dimmed (45 %) |
| LA-8 | Standby / wake tag | small mic glyph + `MIC STANDBY` or `WAKE ON` next to the radio word | — |
| LA-9 | Needs unlock | LCD `UNLOCK TO TALK` (tap when the mic couldn't start: standby off) | TALK opens the app via `widgetURL` (Face ID) |
| LA-10 | Caught up | LCD `MARA · CAUGHT UP · REGROUP` | as LA-1 |
| LA-11 | Loop ended / left (final) | `SUNDAY RIDE HAS ENDED` · `ENDED BY ANA · 14:02` / `YOU LEFT · 14:02`; no buttons | none |
| LA-12 | Stale (app not running) | `isStale`: `ENTERCOM ASLEEP · OPEN TO RESUME` | TALK → opens app |
| LA-13 | Always-On (reduced luminance) | LA-1/4 with flat colours, no bars animation, LCD line only | same |
| LA-14 | Card off / expired (in-app only) | LCD on Talk screen: `LOCK SCREEN CARD OFF IN SETTINGS` / `LOCK SCREEN CARD EXPIRED · OPEN ONCE` | — |

Phase B adds no card state: the system Talk UI is Apple's. LA-2 then also appears for transmissions started from the system UI (`ON AIR · FROM LOCK SCREEN`).

### 7.2 Dynamic Island (iPhone 14 Pro Max)

| ID | Presentation | Content |
|---|---|---|
| DI-1 | Compact, idle | leading: Entercom mark (olive/tan); trailing: `3` + mini segment bars |
| DI-2 | Compact, talking | leading: orange mic; trailing: `07.3` countdown |
| DI-3 | Compact, receiving | leading: speaker; trailing: `MARA` (≤ 5 chars, else `RX`) ; urgent: orange `HAZ` |
| DI-4 | Compact, no peers | leading: mark greyed; trailing: `—` |
| DI-5 | Minimal | mark; orange dot while talking / urgent |
| DI-6 | Expanded | leading: mark + `SUNDAY RIDE`; trailing: `3 RIDERS ▮▮▮▮`; center: LCD line; bottom: TALK · HAZARD · STOPPING (LA-1…LA-9 states apply) |
| DI-7 | Limited width (two activities) | leading only: mark; trailing empty |

### 7.3 Controls (Lock Screen corners, Control Center, Action Button)

| ID | Control | Off / idle | On / active | No loop |
|---|---|---|---|---|
| C-1 | TALK toggle | symbol `mic`, title `TALK`, value `SUNDAY RIDE` (hidden when locked by the system) | symbol `mic.fill` orange tint, `ON AIR`, value `07 S` | `TALK`, value `NO LOOP`, tap does nothing but reload |
| C-2 | PRESET button (configurable) | symbol `exclamationmark.triangle` for the urgent key, `text.bubble` otherwise; title = key label `HAZARD` | brief pressed state | `NO LOOP` |
| C-3 | Gallery preview | C-1 off with `SUNDAY RIDE`; C-2 `HAZARD` | — | — |

### 7.4 In-app

| ID | Screen | Content |
|---|---|---|
| S1-a | Settings › VOICE & SOUND | rocker **MIC STANDBY** `BETA` — "Keeps the mic open while a loop is on air so TALK works from the Lock Screen and the loop stays relayed while the phone sleeps. Shows the orange mic dot all ride." |
| S1-b | Settings › LOCKED PHONE (new group) | rocker **LOCK SCREEN CARD** (default ON) — "Shows the loop on the Lock Screen with TALK and two keys."; static line: "Add the TALK control: Settings › Control Center or Lock Screen › Customize." |
| T1-a | Talk header radio line | `RIDE · AUTO · STANDBY` / `· WAKE ON` |
| T1-b | PTT plate | unchanged; in standby the plate still reads HOLD TO TALK; Phase B: `ON AIR · FROM LOCK SCREEN` when the system started the transmission |
| T1-c | LCD lines | `LOCKED · BLE ONLY` on lock with MPC/AUTO; `MPC SLEEPS WHEN LOCKED · USE AUTO`; `TALK UI BUSY · ANOTHER PTT APP` (B); `CALL IN PROGRESS` (B) |
| P-1 | PTT system UI assets (B) | channel image: Entercom mark on olive, square; channel name = loop name; participant name = call sign |

## 8. Error handling

| Case | Behaviour |
|---|---|
| Tap TALK, standby off, session inactive (mic can't start) | Card LA-9 `UNLOCK TO TALK`; error earcon; nothing sent; the next tap opens the app |
| Tap TALK with no peers | Error earcon (if session active), LCD/card `NO RIDERS`; same rule as the plate |
| Clip shorter than 0.3 s (double tap) | Discarded silently, card back to LA-1 |
| Broadcast fails / 0 links took it | LA-6 `NOT DELIVERED`, error earcon |
| Intent runs but the app can't put the loop on air (keychain not yet readable) | `perform()` returns an error result; card `OPEN ENTERCOM`; LCD `LOOP NOT READY` |
| Live Activities disabled by the user | LCD line once per activation; controls still work |
| Live Activity start fails (device limit) | LCD `LOCK SCREEN CARD UNAVAILABLE`; retry on next activation |
| 8 h reached | Re-request on next foreground or next intent; LCD `LOCK SCREEN CARD EXPIRED · OPEN ONCE` |
| App killed by the system | BLE restoration relaunches it headless; card adopted or ended; standby restarts only if allowed in the background (A0 item 4) else LA-12 |
| Phone locked with RADIO = MPC | LCD `MPC SLEEPS WHEN LOCKED · USE AUTO`; links drop until unlock |
| Audio interruption (call, Siri) while talking | Clip ends at the interruption (sent if ≥ 0.3 s); standby resumes after `.ended` |
| Media services reset | Existing `mediaServicesWereReset` path; standby restarted by `reapplySession` |
| PTT (B): `channelLimitReached` | LCD `TALK UI BUSY · ANOTHER PTT APP`; Phase A surfaces remain |
| PTT (B): `callActive` on begin | LCD `CALL IN PROGRESS`; plate returns to idle |
| PTT (B): `appNotForeground` on join | Join is only attempted from foreground activation; on relaunch rely on restoration |

## 9. Testing

**Unit (`swift test`, no device):**
- `LockedTalkState` reducer: every §7.1 state from events (on air, talking since/cap, receiving, delivery ticks, no peers, standby/wake, ended/left, stale, needsUnlock); encoded `ContentState` < 4 KB with 32-byte name and six 16-byte labels.
- `ControlState` round trip through a `UserDefaults` suite; TALK on/off and no-loop values.
- Intents against a fake `LockedTalkActions`: `TalkIntent` toggles, `PresetIntent` maps `keyIndex` to the active loop's key, both refuse when no loop.
- `InputRing`: pre-roll cut, 10 s cap, `beginClip`/`endClip` by audio time, echo cut against `OwnAudioTimeline`.
- `CompositeTransport.suspend(member:)`/`resume`: logical links fall to BLE with no `linkDown` while BLE holds the peer; `linkDown` when BLE doesn't; resume re-raises.
- `Messenger.tickPresenceIfDue()`: at most one presence per interval regardless of wake count (simulator clock).
- `AudioSetup.owner == .system` (B): holds counted, `setActive` never called (fake session shim), `release` to zero doesn't deactivate.
- BLE: pure restoration mapping (`willRestoreState` dictionary → links to re-adopt) extracted like `BLELinkRules`.

**Device checklist (iPhone 14 Pro Max ↔ iPhone 13, AUTO):**
1. Lock A; B sends a clip and a preset → A plays both; A's card shows LA-4 then LA-1; B's `✓1/1`.
2. Lock both for 10 min, no traffic → both rosters still 4 bars; then B sends → A plays it.
3. A locked, standby on: tap TALK on the card after a Face ID glance → LA-2 → tap STOP → B plays it, A's card LA-3 → LA-1 with `YOU · n S CLIP`.
4. Same via the Lock Screen corner control with Face ID covered (pocket) → works without unlock.
5. A locked, standby off: tap TALK → LA-9 `UNLOCK TO TALK`; unlock → app opens.
6. Tap HAZARD on the card while B plays a clip → B's clip pauses, HAZARD spoken, resumes; A's `✓1/1`.
7. Lock A on Wi-Fi: LCD `LOCKED · BLE ONLY`; no LOST/JOINED on B; unlock → MPC back without churn.
8. Walk B out of range with A locked → A's card LA-7; walk back → links return (time it), card LA-1.
9. Force-quit vs. system kill: with A locked, simulate memory pressure (or wait) → A relaunches on B's traffic; card adopted; B's preset plays.
10. A on a call: tap TALK → nothing sent; after the call, standby back (orange dot), TALK works.
11. 1 h locked, standby on vs. off: battery % and whether B's roster ever shows A at 2 bars.
12. Always-On: card readable, no animation.
13. Phase B (paid team): the blue pill / island shows `SUNDAY RIDE`; press-and-hold Talk on the Lock Screen → B plays; B's clip → A's system UI names MARA; system chimes only (no listen-open/roger); call active → `CALL IN PROGRESS`.

**Done** = unit green, items 1–12 pass on both phones (13 when a paid team exists).

## 10. Decisions (user, 2026-10-20)

The user's answers override the text above where they differ.

1. **Free team first: Phase A now.** PushToTalk (Phase B) comes later, when a paid program exists. *(Was: pay for the Apple Developer Program now?)*
2. **MIC STANDBY is off by default**, an opt-in **BETA**, one global setting (not per template or per loop). *(Was: standby default.)*
3. **The card shows exactly 3 buttons:** TALK, the loop's urgent key, and one more (the first non-urgent key; with no urgent key, the first two keys). *(Was: which keys on the card.)*
4. **The loop name and call signs are shown while locked** (no redaction). *(Was: loop name on the Lock Screen.)*
5. **NEW: the Live Activity (card + Dynamic Island) starts automatically whenever a loop is on air, even with standby off**, and ends when the loop is left or ended. **LOCK SCREEN CARD defaults ON.** With standby (and WAKE) off, TALK on the card shows LA-9 `UNLOCK TO TALK`; the keys still send.
6. **Keep iOS 17 as the deployment target.** Controls (iOS 18) are gated with `#available` / `@available(iOS 18, *)`. *(Was: minimum iOS.)*

Still open (not answered yet):

- Tap-to-talk semantics on the card (tap start / tap stop with the 10 s cap is what the groundwork assumes; a fixed 5 s burst is the alternative).
- Earbud button (BETA) under standby: keep trying, or drop tier 2 on iOS in favour of the controls.
- Android (#34): a locked iPhone is invisible to Android scanners (overflow area); require the iPhone to connect as central, or revisit with the Android transport design.

## 11. Implementation notes (Phase A groundwork)

Corrections found while building the non-UI groundwork:

- **Restoration can't "republish nothing".** §6 says the restored peripheral manager's service and subscribers are adopted as they are. They can't be used: the node IDs that the subscribers' CTRL writes told the old process died with it, so a subscribed central has no node and its link can't be raised. The relaunched transport replaces the service with a fresh one, so the far ends' centrals see it invalidated and handshake again. Restored *connected* peripherals (central role) are handshaken again on the kept connection; restored pending connects stay pending (`BLERestoration`).
- **Key labels can't be static attributes.** §4.3 puts the six key labels in `OnAirAttributes`, but keys are edited mid-ride (EDIT KEYS, a received loop config) and static attributes never change. The card's keys are in the content state; the static part is loop ID, name and template only.
- **"Every wake via BLE events" needs no BLE plumbing.** `TransportEvent` carries only link and frame events; instead `Messenger.run()` checks `tickPresenceIfDue()` on every transport event it handles (any radio), plus the timer as a backstop. Its interval is measured on the wall clock: `systemUptime` stops while a locked phone sleeps between wakes.
- **Restore identifiers and loop switches.** Only one manager per restore identifier may exist; a loop switch rebuilds the transport. A stopped `BLETransport` now drops its managers at once so the next one can take the identifiers.
- **Echo in standby clips.** `OwnAudioTimeline` (and `TranscriptSegment`) moved to EntercomVoice so the standby mic cuts our own audio out of its clips by audio time, as the command window does; the listen-open beep after the tap is skipped by frames.
- **Activity key, not loop ID.** `OnAirInfo` carries a random per-loop key (`activityKey`); the app maps it back to the loop. The loop ID never leaves the app in the activity's data.
- **Interruptions without `.ended`.** iOS doesn't always send it; a wanted standby that is stopped (interrupted or failed) is retried on every foreground sync and after the session is re-activated, never during a plate press (pause reason `.ptt`).

## Sources

- [S1] Apple Developer Account Help — Supported capabilities (iOS): https://developer.apple.com/help/account/reference/supported-capabilities-ios/ (table columns ADP / ADEP / Apple Developer; Push to Talk, Push notifications, Network extensions unchecked for "Apple Developer"; Background modes, App groups checked)
- [S2] Creating a Push to Talk app: https://developer.apple.com/documentation/pushtotalk/creating-a-push-to-talk-app
- [S3] WWDC22 10117 "Enhance voice communication with Push to Talk" (transcript): https://developer.apple.com/videos/play/wwdc2022/10117/ · https://nonstrict.eu/wwdcindex/wwdc2022/10117/
- [S4] `PTChannelError.Code`: https://developer.apple.com/documentation/pushtotalk/ptchannelerror-swift.struct/code
- [S5] `requestBeginTransmitting(channelUUID:)`: https://developer.apple.com/documentation/pushtotalk/ptchannelmanager/requestbegintransmitting(channeluuid:)
- [S6] `setActiveRemoteParticipant(_:channelUUID:completionHandler:)`: https://developer.apple.com/documentation/pushtotalk/ptchannelmanager/setactiveremoteparticipant(_:channeluuid:completionhandler:)
- [S7] `setAccessoryButtonEventsEnabled`: https://developer.apple.com/documentation/pushtotalk/ptchannelmanager/setaccessorybuttoneventsenabled(_:channeluuid:completionhandler:)
- [S8] `PushToTalkTransmissionIntent` (iOS 17.4): https://developer.apple.com/documentation/appintents/pushtotalktransmissionintent
- [S9] Apple DTS on PTT restrictions (foreground join, Controls + `PushToTalkTransmissionIntent`): https://developer.apple.com/forums/thread/773981
- [S10] Zello on Apple's PTT framework requirement from iOS 26: https://blog.zello.com/what-to-know-about-apples-ptt-framework-and-zello
- [S11] Apple engineer: starting a recording from the background: https://developer.apple.com/forums/thread/771457
- [S12] `AudioRecordingIntent` (iOS 18): https://developer.apple.com/documentation/appintents/audiorecordingintent
- [S13] `AudioRecordingIntent` setActive fails on the Lock Screen (iOS 26): https://developer.apple.com/forums/thread/836958
- [S14] Unable to trigger `AudioRecordingIntent` from background: https://developer.apple.com/forums/thread/815725
- [S15] Adding interactivity to widgets and Live Activities: https://developer.apple.com/documentation/widgetkit/adding-interactivity-to-widgets-and-live-activities
- [S16] Live Activity buttons and Lock Screen fade: https://developer.apple.com/forums/thread/826260
- [S17] Displaying live data with Live Activities: https://developer.apple.com/documentation/activitykit/displaying-live-data-with-live-activities
- [S18] Creating controls to perform actions across the system: https://developer.apple.com/documentation/widgetkit/creating-controls-to-perform-actions-across-the-system
- [S19] Core Bluetooth background processing (archive): https://developer.apple.com/library/archive/documentation/NetworkingInternetWeb/Conceptual/CoreBluetooth_concepts/CoreBluetoothBackgroundProcessingForIOSApps/PerformingTasksWhileYourAppIsInTheBackground.html
- [S20] `scanForPeripherals(withServices:options:)`: https://developer.apple.com/documentation/corebluetooth/cbcentralmanager/scanforperipherals(withservices:options:)
- [S21] Apple DTS on MPC in the background and its deprecation: https://developer.apple.com/forums/thread/836124
- [S22] Configuring background execution modes: https://developer.apple.com/documentation/xcode/configuring-background-execution-modes
