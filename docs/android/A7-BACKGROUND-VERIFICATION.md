# A7 background controls verification

Host service implementation passes the focused and final integrated verification below on `android-a5-integration`. The A5 platform codec and app/service integration remain device-gated drafts. This record does not claim radio, headset, lock-screen System UI, microphone privacy, ColorOS, battery or process-kill results.

## Verified host checkpoints

| Area | Evidence | Result |
| --- | --- | --- |
| Typed locked actions | `f520917` | Ephemeral session key plus generation; key identity is label and urgency; no loop secrets in commands. |
| Locked reducer and control state | `ac9e90e`; `/tmp/a7-locked-reducer-final-gate.log`; `/tmp/a7-swift-locked-parity.log` | 29 Kotlin cases and the original 35 Swift cases pass. No iOS activity-expiry timer was ported. |
| Action/eligibility/session ownership | `96dd4d0`; `/tmp/a7-action-policy-final-gate.log` | 53 selected tests pass, including the existing 22 reducer tests. APK and lint pass at this checkpoint. |
| Cancellation during readiness | `/tmp/a7-pending-talk-red.log`, `/tmp/a7-action-policy-stop-green.log` | STOP and a second toggle retire pending TALK; an old completion cannot retire a replacement request. |
| Native input startup | `/tmp/a7-native-arming-red.log`, `/tmp/a7-native-arming-green.log` | Three real VoiceRecorder/StandbyMic regressions fail before the fix and pass afterward. Accepted startup reports STARTING; STOP or another toggle before Active cannot record or send after a late Active callback. |
| Service recreation | `/tmp/a7-service-generation-red.log`, `/tmp/a7-surviving-store-green.log` | Process-owned monotonic generations survive a new service owner. Old cleanup cannot invalidate its replacement or publish through its old SessionRef. |
| Actual playback idle | `ce94a08`; `/tmp/a7-playback-idle-reentry-red.log`, `/tmp/a7-playback-owner-idle-green.log` | 36 selected output/session tests pass. Idle waits for real queue/decoder completion, including Roger gaps and failed decode; retired callbacks cannot announce a newer run as idle. |
| Relay power owner | `/tmp/a7-power-red.log`, `/tmp/a7-power-green.log` | Non-reference-counted lock acquisition/release is idempotent; final close cannot reacquire. Service owns release at off-air, startup failure and destruction. |
| First service binding | `/tmp/a7-service-binding-red.log`, `/tmp/a7-service-binding-first-green.log` | Four focused cases pass: surviving store and stale tile request, current/stale silencing epochs, startup-failure power release, and the power owner. |
| Shared surface clocks/configuration | `0ad6e8f`; `/tmp/a7-service-integrated-gate.log` | Five store cases pass. Actual recording start uses elapsedRealtime separately from LCD wall stamps; old session clocks/configuration/restore cannot overwrite a replacement. Tile elapsed-clock regression proves wall-clock jumps cannot change an actual capture countdown. |
| Delayed wake model admission | `/tmp/a7-wake-admission-red.log`, `/tmp/a7-wake-admission-green.log` | Actual RED proves a model completion could first-acquire capture after backgrounding. The fix expires pending admission before callbacks, preserves only an already admitted native run, and requires a fresh visible action for the first capture. Seventeen selected service/VM cases pass. |

The service continues to consume Messenger events once. Locked surfaces observe a process-local StateFlow; no derived talking/receiving state is persisted. The existing A5 input owner is the only recorder and clip-finalization owner. A microphone foreground-service type bit, requested setting, successful read or output focus lease does not prove usable, unsilenced capture.

The relay wake lock deliberately has no arbitrary timeout: the user controls the on-air lifetime. Its local lint suppression covers this explicit held-until-off-air ownership, not unrelated lock use. Dropping the requested microphone type mask does not establish that Android removed a previously added type bit; actual input state controls microphone tags.

## Service and component completion

`/tmp/a7-service-events-red.log` records three actual assertion failures before the event/clock fix: presets promoted the microphone service type, delayed observation shifted the displayed capture start, and locked state missed the existing Messenger event path. All three pass in the final service gate. The microphone type is now promoted only by a qualified TALK/standby/wake action, and foreground type changes retain the same N1 custom views and explicit public TALK tap.

`/tmp/a7-service-reviewed-final-gate.log` passes 60 selected cases, debug APK assembly and app lint. Actual XML totals are service lifecycle11, locked service6, earbud bridge1, delayed wake admission1, power1, surface store5, Activity lifecycle3, voice/permission runtime14 and loop navigation18; all have zero failures/errors. The real service earbud bridge proves default-off creates no media owner, repeated opt-in creates one owner, unarmed buttons cannot capture, model unavailability retains the already armed voice fallback, repeated PLAY does not cut twice, PAUSE retires once, and an off-air callback cannot act on a new session. The service still uses one Messenger event consumer.

Notification/tile components are committed as `8ddbf58` after an isolated staged-snapshot gate: 33 component tests, APK and instrumentation APK assembly, and lint pass. The first integrated publication attempt exposed an unbounded compact-font fitting loop under nonresponsive legacy font metrics. A bounded fit helper and constant-metric regression fix it; native rendering separately verifies real glyph bounds. Fifty-eight native Canvas PNGs were generated under `/tmp/a7-notification-shots`, including both themes, compact48dp and expanded251dp budget cases at font scale2. Host canvases do not model OEM System UI decoration.

Media components are committed as `b17a946` after an independent clean HEAD snapshot passes 11 media cases, APK assembly and lint. The working-tree media/S1 gate (`/tmp/a7-media-green.log`) also passes the S1 comparison case. MediaSession playback state follows genuine output activity; a registered session never requests output focus or declares permanent playback. Pending button-window cancellation has separate actual RED→GREEN coverage in the Listen owner (`a97644c`): STOP before recognizer readiness cannot open a late window, preserves requested wake, and releases button-only capture.

The final serialized integrated Android gate passes (`/tmp/a8-final-integrated-android-gate.log`): check/lint, debug and release APKs, and app/voice/listen instrumentation APK assembly completed in 52 seconds across 724 tasks. Actual debug XML contains 1,524 tests in 166 suites with zero failures, errors or skips: app538, core255, loop177, BLE200, voice252, UI45, catalog9 and Listen48. The Swift gate passes 725 tests in 80 suites and the Python gate passes 5 tests. The final serialized `scripts/check-fixtures.sh` gate also passes (`/tmp/a8-final-fixture-gate-serialized.log`): genuine Swift fixture regeneration, clean hashes and Kotlin consumers show no drift. No hardware signoff is implied by these host results or instrumentation assembly.

Production source is frozen. A5 platform codec and app/service integration remain uncommitted device-gated drafts despite these passing host gates.

## Deferred device checks

Run the A7 plan's actual-device matrix after the A5 codec gate is available: foreground microphone admission and background rejection; standby/wake versus actual Active/Silenced status with no output-focus event; call/privacy/permission interruptions; screen-off relaying and wake-lock release; null-intent recovery versus force-stop; stale notification/tile commands; font scaling and OEM notification decoration; both tiles; earbud buttons with music off/on and wired/Bluetooth hardware. Record the actual foreground-service type mask after microphone consumers stop. Optional earbud support stays BETA and must not claim routing priority over another player.

Primary API references: [wake locks](https://developer.android.com/reference/android/os/PowerManager.WakeLock), [microphone foreground-service restrictions](https://developer.android.com/develop/background-work/services/fgs/service-types#microphone), [MediaSession lifecycle](https://developer.android.com/reference/android/media/session/MediaSession), and [media-button callbacks](https://developer.android.com/reference/android/media/session/MediaSession.Callback#onMediaButtonEvent(android.content.Intent)).
