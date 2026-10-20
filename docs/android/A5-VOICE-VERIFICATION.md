# Android A5 voice verification

## Result — 2026-10-21

The integrated A4/A5 working tree passes the host gate. Service/Activity voice integration and the refactored Android codec backend remain reviewed drafts until actual bidirectional codec verification can run on the phone. Pure voice components have independent reviewed commits. Issue #73 and interop item 11 remain open.

Counts include the first A6 shared-copy/call-sign work and live Messenger name update; they are not additional A5 tests.

| Gate | Observed result |
|---|---|
| `Android/gradlew -p Android check :app:assembleDebug :voice:assembleDebugAndroidTest :app:assembleDebugAndroidTest --console=plain` | PASS; lint, pure import guards and APK builds pass |
| Debug JVM tests | 1,223; zero failures/errors/skips: app294/core255/loop177/ble200/voice244/ui44/catalog9 |
| `swift test --package-path Entercom/Packages/EntercomKit` | PASS; 724 tests in 79 suites |
| `scripts/check-fixtures.sh` | PASS; genuine Swift fixtures regenerated without drift; Kotlin suites pass |

Logs: `/tmp/a5-full-integrated-android-gate.log`, `/tmp/a5-integrated-swift-gate.log`, `/tmp/a5-integrated-fixture-gate.log`. Focused final app gate: `/tmp/a5-talk-ui-reviewed-final-gate.log`; full voice feedback gate: `/tmp/a5-voice-feedback-full-green.log`. Independent source reviews covered each component and service/hold integration. Demonstrated callback races have regressions.

## Requirements to tests

| Requirement | Evidence |
|---|---|
| Runtime codec/decode-only support | `VoiceCapabilityTest`; actual discovery/configuration, no model/build allowlist or verification flag |
| Bounded cancellable codec operations | `CodecPumpTest`, `Pcm16Test`, `CodecBuffersTest`, `SerializedCodecPortTest`; 20ms TOC checks, wire/PCM limits, four outstanding frames, serialization and finally cleanup |
| Shared audio clock and cuts | `SampleRingTest`, `InputRingTest`; synchronized Long frame indices, 300ms pre-roll, frozen observed-frame cuts, cap includes pre-roll |
| One input/system silencing | `AudioRecordWorkerTest`, `StreamingDecimate3Test`, `InputStatusTest`; typed 16→48kHz fallback, stateful FIR, append gate closed before status publication, stale snapshot/read rejection |
| Retained minimum/cap/echo | `StandbyMicTest`, `VoiceRecorderTest`, `OwnAudioTimelineTest`; 4,800 retained samples after filtering, 160,000 maximum, one retirement token, no old-press restart on unsilence |
| FIFO/urgent/bounded playback | `PlaybackQueueTest`, `VoiceSessionTest`; one decode worker, ordinary preset barrier, urgent bypass, bounded encoded/decoded pending memory, rendered cursor resume, old-loop cancellation |
| Genuine earcon vectors | Swift `FixturesEarconsTests`; Kotlin `EarconVectorsTest`, `EarconSynthTest`; twelve 16/48kHz cases and 55,040 samples |
| Actual event/cue policy | Recorder listen-open after arming, roger before accepted encoding, error for short retained cuts/encode failures; preset cue uses actual broadcast result; member cues use membership set differences |
| Own traffic/truthful sends | `VoiceSessionTest`, `VoiceIntegrationTest`, `TalkReducerTest`; no own playback, exceptions produce no sent-success line, zero recipients use `NO MEMBERS`, LCD diagnostics |
| Rendered completion/resources | `AudioTrackOutputTest`; writes are not completion, unsigned playback head supplies cursor, terminal follows release |
| Offline speech/failure cleanup | `SpeechOutputTest`, `AndroidSpeechAdapterTest`; installed offline voice selection, bounded initialization/utterance, unique IDs, missing-voice guidance and explicit settings action |
| Focus/sounding/roger | `AudioFocusTest`, `SystemAudioOutputTest`, `EarconPlayerTest`, `RogerAfterClipsTest`; queue lease across clips/roger/gaps, separate cue lease, transient suspension, permanent flush, no sounding flag during focus-only gaps |
| Service lifetime/shutdown | `VoiceIntegrationTest`, `OnAirServiceTest`, shutdown regressions; one event consumer/voice owner, visible-action/permission guard before first microphone FGS promotion, await codec finally before dispatcher disposal |
| Hold interaction | `PttPlateTest`, `TalkVoiceStateTest`, native `TalkVoiceInteractionTest`; lift sends once; cancel/disposal/background abandon; first hold survives startup; permission result never restarts an old gesture; presets remain enabled |

## Android-specific behavior

One AudioRecord feeds the shared ring; PTT does not open another microphone. Capture requests no output focus. System silencing comes from that recorder's configuration callback/snapshot, not amplitude or playback focus. Streaming conversion preserves FIR history across reads and resets across independently observed input runs.

There is no Swift DuckCycle or iOS session hold. Queue/cue outputs share transient focus with navigation/speech attributes. Duck requests suspend speech; gain resumes the same loop, restarting TTS because it has no stable sample cursor. Healthy capture is not marked interrupted merely because playback focus changed. Own-audio exclusion follows the microphone frame clock.

TTS checks installed/offline metadata before selecting a voice. Missing data shows `DOWNLOAD OFFLINE VOICE`; initialization failures, engine errors and timeouts release the queue. Voice installation/settings require an explicit tap. Primary references: [Voice](https://developer.android.com/reference/android/speech/tts/Voice), [TextToSpeech](https://developer.android.com/reference/android/speech/tts/TextToSpeech), [audio focus](https://developer.android.com/media/optimize/audio-focus).

## Device evidence and pending work

A3 established genuine bidirectional Android/Swift Opus fixture decoding on the realme. Its full codec run passed five of six probes. The unchanged ten-second timing assertion failed: encode1,481ms/decode1,949ms against <1s. The 8kbps VBR tone was6,645 bytes. Assertions were not weakened/skipped or replaced by an allowlist. Existing tone/noise checks remain10%/25%, with corrected Swift frame-slack bounds.

That evidence belongs to the A3 backend. The new bounded MediaCodec backend has compiled but **has not run on the phone**. `voice/android/AndroidCodecBackend.kt`, the `OpusCodec.kt` replacement and dependent app integration stay uncommitted/unmerged pending actual bidirectional verification. Host fakes do not establish this gate.

On2026-10-21, `adb devices -l` had no connected device. mDNS advertised `adb-0A53C21134209011-XM721X` at192.168.100.3:46871; connection attempts returned Host is down, timed out, or most recently Connection refused. Restarting ADB discovery found no attached phone. Old port44251 is stale. Latest phone installation remains pending; preserve app data and the saved AARAB name.

Pending actual observations:

- Run both genuine fixture directions against the new backend; record firmware, codec names and authentic fixture hashes before the encoder integration commit.
- Run built capture/track/speech/gesture instrumentation; compilation is not audible playback, privacy/call behavior or acoustic quality evidence.
- Complete interop11 at1m: both directions, minimum/cap, release-to-play latency, FIFO, urgent resume, roger, old-loop silence and delivery tails.
- Measure music duck/restoration, media routes/headsets, reconnect, independent capture silencing/recovery, permission revoke/regrant, offline TTS and resource disposal.

A6–A8 host implementation and review subsequently completed. The final integration passes 1,524 Android tests (166 suites, zero failures/errors/skips), full check/lint, debug and release APK assembly and app/voice/listen device-test APK assembly. Full Swift passes 725 tests in 80 suites; report tests pass five Python cases; the serialized fixture regeneration/drift/consumer check passes. See the A6, A7 and A8 verification records and `/tmp/a8-final-integrated-android-gate.log`.

The independently committed foundations were also verified without any uncommitted encoder/app integration: 1,432 Android tests in 147 suites pass with zero failures/errors/skips, full check/lint, both APK variants and all three device-test APK builds (`/tmp/a8-independent-head-final-gate.log`, 48 seconds, 657 tasks). This separate snapshot prevents a working-tree-only dependency from concealing a broken committed base.

Keep #73 open until mandatory device evidence exists, and retain the A3 timing failure honestly.
