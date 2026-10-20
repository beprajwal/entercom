# Android on-device wake verification

Implementation and host tests are independent of physical acceptance. Physical measurements below are **NOT MEASURED — device session deferred**. BETA stays off by default. No provider/model allowlist exists. A model being installed, an intent extra, or a JVM fake does not establish shared-source honor.

## Current evidence

- Pure matcher, wake, command window and echo recipes come from `FixturesListenTests.swift`; `fixtures/listen.json` is generated with `ENTERCOM_WRITE_FIXTURES=1`.
- Kotlin host suites cover strict local model evidence, API33 download scheduling versus actual installation, starts-only timing uncertainty, shared capture leases, actual AudioRecordWorker startup/unsilence run boundaries, overflow, cancellation, stale callbacks and synchronous lifecycle reentry.
- Android recognizer uses only `createOnDeviceSpeechRecognizer`. No generic/network recognizer, second app recorder or fabricated model progress is used.
- RecognitionPart timestamps are starts only. Segments without complete trustworthy intervals remain Estimated; they cannot pass said-to-chirp timing or same-breath clipping bars.

## Source discrimination prerequisite

Use a realme C51 with the selected English model installed via explicit Settings download. Record a real speaker saying `entercom hazard regroup` as raw 16k mono signed PCM16 little-endian in `Android/listen/src/androidTest/assets/pipe-probe.pcm`. Do not synthesize a stand-in or check in invented samples. Generate `pipe-probe.json` from actual bytes:

```bash
python3 -c 'import pathlib,hashlib,json; p=pathlib.Path("Android/listen/src/androidTest/assets/pipe-probe.pcm"); b=p.read_bytes(); assert len(b)%2==0; p.with_suffix(".json").write_text(json.dumps(dict(sampleRate=16000,channels=1,encoding="PCM16LE",phrase="entercom hazard regroup",frames=len(b)//2,sha256=hashlib.sha256(b).hexdigest()),indent=2)+"\n")'
```

No probe PCM/metadata is currently checked in because no genuine recording was supplied. Its instrumentation assumption explicitly reports NOT MEASURED. Verify offline/airplane mode, grant RECORD_AUDIO normally, and keep the app visibly eligible for capture. Run `:listen:connectedDebugAndroidTest` with class `com.beprajwal.entercom.listen.RecognizerPipeProbeTest` and `probeMode=pipe`: speaker stays silent; expected phrase must come from the recording. The pure discriminator accepts the declared whole-word wake spellings (including `intercom`/`enter calm`) while still requiring the recorded remainder. It does not accept substring wakes such as `superintercom`. Repeat `probeMode=live` and `operatorAttested=true` while saying the distinct phrase `left puncture stopping`: the pipe contains silence and no normalized speech may appear. Even a partial `left` or `left puncture`, another target-word variant, or unrelated recognized speech fails this silent-source trial; an unrelated recognizer failure cannot count as silence/source-honor success. App AudioRecord simultaneously appends to the shared ring; source discrimination, rather than app recorder count alone, detects provider-owned mic use. Record provider package/version separately with device/OS/build SHA, selected language and exact intent settings.

Inspect `dumpsys media.audio_flinger`/active recording configurations as diagnostics. They supplement phrase discrimination. The writer signals EOF with `AudioPipe.finishInput()`, closing only its write side. The local readable descriptor remains valid until provider termination/final cleanup; this avoids closing an intent PFD before a slow provider has duplicated/drained it. Cancellation still closes both endpoints to unblock IO. This descriptor ordering is build-checked, with an instrumentation assertion for read validity, but actual provider drain/EOF behavior remains NOT MEASURED. Repeat 50 descriptor/session teardown cycles and verify cancel/EOF/stale callbacks. If ignored/unsupported, stop recognition and retain presets/direct PTT; investigate Vosk behind the same seam only from actual evidence. Missing hardware or model does not justify adding a fallback.

## Field protocol

Charge to >=90%, no charging during the run, fixed mount/headset route. Prepare model on Wi-Fi, then airplane mode. Run REST20/WALK20/CYCLE20/WIND20 prompted wakes spanning all six RIDE keys. Cycling observation means ~20km/h in an appropriate quiet location; indoor dictation cannot be counted as cycling. Label misses and false wakes explicitly. Include free speech containing preset labels, same-breath wake+key and wake+free speech to inspect first syllable retention, delayed received clip/TTS/cue echo, route/call interruptions and restart gaps. Run 1–2 hours of conversation for false wakes and a screen-off locked battery session with A7 background prerequisites. Keep direct PTT recovery checks when wake/model/permission is unavailable.

CSV export is opt-in only and contains these columns:

```text
time_ms,condition,event,expected,actual,latency_ms,said_to_chirp_ms,battery_percent,timing_quality
```

Times are monotonic. Conditions REST/WALK/CYCLE/WIND label attempted trials; event `wake` is a true wake, `missed` an attempted wake with no result. Conversation exposure uses condition CONVERSATION with start/stop rows and false events. A command row's expected/actual are the operator's target key and delivered key. Battery rows every five minutes include discharging values; `actual=charging` or any battery counter increase invalidates the run. For latency use timing_quality=measured only with synchronized observed spoken-word-end and audible chirp; adapter callback latency stays in latency_ms, coarse estimates remain Estimated. Never export transcripts/audio by default or include loop keys/private member data.

```bash
python3 scripts/android/wake-report.py /tmp/entercom-realme-wake.csv
python3 -m unittest scripts/android/test_wake_report.py
```

The helper reports counts/denominators/exposure and PASS/MARGINAL/FAIL or NOT MEASURED. False wakes <1/h; miss rate <15% separately per REST/WALK/CYCLE/WIND; six-key accuracy >=90%; measured said→chirp p95 <=700ms (a conservative report convention); screen-off drain <=6%/h; still works locked. Marginal false 1–3/h, misses15–30%, accuracy75–90%, latency700–1200ms, battery6–12%. Absence of observations/zero denominators never passes; counter resets/charging are INVALID. Locked working and source honor require separate observed evidence.

## Pending physical evidence

Pipe honor, provider lifecycle, installed model behavior on realme, same-breath clipping, false wakes, all four miss conditions, six-key field accuracy, audible latency, locked continuity and battery drain: **NOT MEASURED — device session deferred**. A8 issue #76 remains the field follow-up. No statement here claims a successful outdoor or locked experiment.

Primary platform references: [SpeechRecognizer](https://developer.android.com/reference/android/speech/SpeechRecognizer), [RecognitionPart](https://developer.android.com/reference/android/speech/RecognitionPart), [RecognizerIntent](https://developer.android.com/reference/android/speech/RecognizerIntent). The Android-only plan supersedes SPIKE-03's historical Porcupine suggestion; Vosk requires an actual measured need and separate dependency/model/license review.
