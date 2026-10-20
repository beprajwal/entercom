# Spike 03 — "entercom" Wake Word in Wind (on-device)

The v1 spec (§4, Voice tier 3) wants hands-free: say **"entercom"** → listen-open earcon → say a preset word ("hazard", "regroup", …) or just talk. The button-gated tier ships regardless; this spike only decides whether the wake-word tier is viable and on which engine.

## Question to answer

Can an iPhone, listening continuously **on-device only** with the screen locked, catch "entercom" reliably at rest, walking, cycling (~20 km/h) and in wind — without waking on normal conversation, without noticeable lag, and without eating the battery — and then recognise the 6 RIDE preset words?

## Pass / fail thresholds

| Metric | Pass | Marginal | Fail |
|---|---|---|---|
| False wakes per hour of normal conversation | < 1 | 1–3 | > 3 |
| Wake miss rate (word said, nothing happened) — REST | < 15% | 15–30% | > 30% |
| Wake miss rate — WALK | < 15% | 15–30% | > 30% |
| Wake miss rate — CYCLE (~20 km/h) | < 15% | 15–30% | > 30% |
| Wake miss rate — WIND | < 15% | 15–30% | > 30% |
| Grammar accuracy, 6 RIDE keys after wake | ≥ 90% | 75–90% | < 75% |
| Wake → earcon latency | ≤ 700 ms | 700–1200 ms | > 1200 ms |
| Battery drain, continuous listening, screen off | ≤ 6 %/h | 6–12 %/h | > 12 %/h |
| Keeps working with the screen locked | yes | — | no |

Miss rate = MISSED / (WAKES − FALSE + MISSED). Latency is judged on **said→chirp** (end of the spoken word on the audio clock → estimated audible chirp), which is what a rider feels; `latency_ms` (transcript match → chirp) is logged too and isolates our own overhead.

## Engine plan

1. **Apple on-device (this probe)** — free, no model to train, already licensed for "any word". Risk: it is a general transcriber, not a keyword spotter, so it is CPU-heavy (battery) and "entercom" is a nonce word (mis-hearings).
2. **Fallback: Picovoice Porcupine** custom keyword "entercom" (tiny always-on keyword spotter, very low CPU) → hand off to Apple on-device only for the 4 s command window. Trigger: battery fails (> 12 %/h) or wind/cycle miss rate fails, or false wakes fail and can't be fixed by tightening the variant list. openWakeWord is the open-source alternative if Porcupine licensing is a problem.
3. Android (later): on-device `SpeechRecognizer` / Vosk for commands; same Porcupine keyword.

## API choice (from the iOS 26.5 SDK, Xcode 26.6)

Read from `iPhoneOS.sdk/System/Library/Frameworks/Speech.framework/Modules/Speech.swiftmodule/arm64e-apple-ios.swiftinterface`:

- `final public actor SpeechAnalyzer` (iOS 26.0+): `init(modules:options:)`, `start(inputSequence:)` taking an `AsyncSequence` of `AnalyzerInput(buffer: AVAudioPCMBuffer)`, `setContext(_ AnalysisContext)`, `prepareToAnalyze(in:)`, `static bestAvailableAudioFormat(compatibleWith:)`, `finalizeAndFinishThroughEndOfInput()`. Streaming, no session time limit.
- `SpeechTranscriber(locale:transcriptionOptions:reportingOptions:attributeOptions:)` with `ReportingOption.volatileResults` / `.fastResults`, `ResultAttributeOption.audioTimeRange`; `static var isAvailable` (hardware-gated). Results: `text: AttributedString`, `range: CMTimeRange`, `isFinal`.
- `DictationTranscriber(locale:contentHints:…)` — same API over the older dictation model; `ContentHint.shortForm`, `.farField`; `ReportingOption.frequentFinalization`.
- `AnalysisContext.contextualStrings[.general]` — vocabulary bias (we pass "Entercom" + the 6 keys).
- `AssetInventory.status(forModules:)`, `assetInstallationRequest(supporting:)` → `AssetInstallationRequest.downloadAndInstall()` — the on-device model is a system asset.
- Old path for comparison: `SFSpeechRecognitionRequest.requiresOnDeviceRecognition` / `.contextualStrings`, `SFSpeechRecognizer.supportsOnDeviceRecognition` — works, but tasks end after ~1 min so continuous listening needs a restart loop with a gap where the wake word can be lost, and forgetting the flag silently sends audio to Apple's servers.

**Chosen: `SpeechAnalyzer`** — it is on-device by construction (no server mode exists), streams indefinitely (no restart gaps), gives volatile results for low latency and per-word audio time ranges for honest latency measurement. The probe lets you pick the module: **SPEECH** (`SpeechTranscriber`, default when `isAvailable`) or **DICTATION** (`DictationTranscriber` with `shortForm` + `farField` hints) — worth one A/B run each, since they may differ on the nonce word and in wind. Deployment target is iOS 26.0.

## The probe — `spikes/WakeProbe/`

One screen, Field Radio colours. `xcodegen generate` in `spikes/WakeProbe`, then build/run on device (bundle `com.beprajwal.wakeprobe`, team `GY9DN5AY64`).

- Mic → `AVAudioEngine` input tap → `AVAudioConverter` to the analyzer's format → `SpeechAnalyzer`. Audio session `.playAndRecord` / `.default`, options `.mixWithOthers`, `.allowBluetoothA2DP`, `.defaultToSpeaker`; `UIBackgroundModes: audio` keeps it running when locked.
- **Wake**: normalized transcript (volatile + final) matched as whole words against `Vocab.wakeVariants` in `App/Audio.swift` — `entercom, enter com, enter calm, inter com, intercom, enter come`. Edit that one array as you find new mis-hearings in the CSV. Debounce 2 s, plus de-duplication by audio time so a refined/final re-report of the same utterance doesn't double-fire.
- **Earcon**: two rising square tones (880 → 1320 Hz, ~200 ms) synthesized into an `AVAudioPlayerNode` on the same engine.
- **Command window**: 4 s from the chirp (+0.7 s recognizer grace). First RIDE key heard (`stopping, hazard, regroup, puncture, left, right` + small variant lists in `Vocab.rideKeys`) wins; otherwise **CLIP** (free-speech fallback; "CLIP (silence)" if nothing was heard). Words said in the same breath ("entercom hazard") count.
- **PROMPT KEYS** (on by default): the LCD shows "SAY NEXT: entercom… HAZARD", cycling through the 6 keys; each command row logs `got=… expected=… ok|MISS` so grammar accuracy needs no manual bookkeeping. Turn it off for free-talk / false-wake sessions.
- Buttons: START/STOP, **FALSE WAKE** (marks the last wake false), **MISSED** (I said it, nothing happened), condition **REST / WALK / CYCLE / WIND**, EXPORT CSV (share sheet), RESET.
- CSV, one row per event: `time, condition, event, detail, latency_ms, battery, said_to_chirp_ms`. Events: `wake`, `false`, `missed`, `command`, plus `start`, `stop`, `condition`, `battery` (every 5 min, with running %/h), `interrupt`, `route`, `error`.

## Method (1–2 outdoor sessions)

Prep (at home, **on Wi-Fi**): open WakeProbe, START once — first run downloads the speech model asset; wait for "LISTENING". Grant mic + speech permissions. Charge to ≥ 90 %. Phone placement: decide once (jersey/handlebar mount/pocket) and keep it for the whole session; note it. Airplane mode for the field runs (proves offline).

Session A — rest + walk + latency (≈ 30 min)
1. REST, PROMPT on: 20 × "entercom… <prompted key>", normal voice, ~arm's length. Tap MISSED whenever nothing chirps within ~2 s.
2. WALK, same 20 reps at walking pace.
3. Repeat 1 with the other module (SPEECH ↔ DICTATION) if time allows.

Session B — cycling + wind (≈ 45 min)
1. CYCLE at ~20 km/h on a quiet road: 20 reps (PROMPT on). Use MISSED on a mount, or count misses aloud into the free-talk and reconcile later.
2. WIND: on a windy day / exposed spot / facing into it at speed: 20 reps.
3. Locked-screen check: lock the phone, 10 reps; chirps heard = "works locked: yes".

False-wake + battery run (≈ 1–2 h, can be at home)
1. PROMPT off, screen locked, phone on the table during normal conversation / a podcast / TV. Don't say "entercom". Afterwards, every `wake` row is a false wake (tap FALSE WAKE live when you hear a chirp, or count from the CSV).
2. Same run gives battery %/h with screen off: start ≥ 90 %, nothing else running, ≥ 1 h (battery level is coarse; short runs are noise).

Export the CSV after each session (AirDrop/Files) and drop it in `spikes/WakeProbe/results/`.

## Known limitations going in

- **Model asset**: first START needs network once to download the on-device model; after that, fully offline.
- **Mic indicator**: the orange dot / Dynamic Island mic indicator is on the whole time — fine for a probe, worth noting for the product.
- **Background**: works locked only because the audio session stays active (`audio` background mode); a phone call, Siri, or another app taking exclusive audio interrupts it (logged as `interrupt`; the probe tries to restart the engine when the interruption ends).
- **Earcon heard by the mic**: the chirp goes back into the recognizer; harmless, but it can show up in the transcript.
- **No voice processing / noise suppression** enabled on the input (plain `AVAudioEngine` input). If wind fails, try `inputNode.setVoiceProcessingEnabled(true)` or a headset mic before writing the engine off.
- "intercom" is a real word — expect it to be a false-wake source in conversation; remove it from the variant list if it dominates.
- Latency is an estimate: chirp audible time = schedule time + `outputLatency` + `ioBufferDuration`; word end comes from the transcriber's `audioTimeRange` mapped onto the host clock of the first mic buffer.

## Results

_To fill in after the outdoor sessions._ Device: ______ · iOS ______ · module: SPEECH / DICTATION · placement: ______

| Metric | Result | Verdict |
|---|---|---|
| False wakes / h (conversation) | | |
| Miss rate — REST | | |
| Miss rate — WALK | | |
| Miss rate — CYCLE (~20 km/h) | | |
| Miss rate — WIND | | |
| Grammar accuracy (6 keys) | | |
| Wake → earcon (said→chirp, median / p90) | | |
| Battery %/h, screen off | | |
| Works with screen locked | | |

Notes / mis-hearings seen:

### Decision

_Ship wake word on Apple on-device / switch to Porcupine (+ Apple for commands) / drop wake-word tier for v1 (button-gated only)._

### Interim — indoor, REST, iPhone 14 Pro Max, iOS 26.5, SpeechAnalyzer (2026-10-19)

| Metric | Result | Verdict so far |
|---|---|---|
| Wake hits (word said → wake) | 35 / 35 across three sessions | Pass (indoor) |
| False wakes | 0 marked (short sessions; the 1–2 h false-wake run is still to do) | Untested |
| Said → chirp latency | 82–119 ms (median ~100 ms) | **Pass** (≤ 700 ms) |
| Wake transcription | Usually "intercom", once "enter calm" — both in the variant list | — |
| Command (6 RIDE keys) accuracy | Run 1: 0/8 (probe bug: refined results discarded) → Run 2: 11/18 (61%) → Run 3: 4/8 (silent windows) | **Not yet at 90%** |

Probe fixes made along the way: words chosen by audio time instead of wake-word text; window ends ~1.2 s after speech stops; phonetic sound-alike fallback for keys (maps "hajjad"/"ajarred" → hazard, "write" → right, "lift" → left); position fallback when volatile results carry no word timing; every result inside a command window is now logged as `partial` so the next run shows exactly what the recognizer delivered.

**Open:** command accuracy (next indoor run with `partial` logging), outdoor WALK / CYCLE / WIND sessions, 1–2 h locked false-wake + battery run. Paused by the user to keep building; resume before the wake-word tier ships (M4).
