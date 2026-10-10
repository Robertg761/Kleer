# Kleer playback controls implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add persistent playback speed, video sizing, safer configurable seeking and readable playback time on Android phones and Google TV.

**Architecture:** Keep preferences in one application-owned controller snapshot and apply them to each Media3 engine and attached view. Keep seek previews separate from committed media position and native history; preserve the existing core acknowledgment, generation, torrent ownership and shutdown contracts.

**Tech Stack:** Kotlin, Compose, Media3 1.5.1, existing API 28+ Android build and fixture infrastructure. No native core schema or dependency upgrade.

**Spec:** [Android/TV design](../specs/2026-10-09-kleer-android-tv-design.md) and [parity P10/P12/P15/P16](../../stremio-parity.md). This plan does not close the outstanding [native torrent acceptance gates](2026-10-09-kleer-native-torrents.md).

## Global constraints

- Retain Android 9/API 28+, ARM64, ARMv7 and x86_64 packaging and Media3 1.5.1.
- Never alter addon descriptors, trusted import identity or native library progress to store preferences.
- No option change opens a torrent, replaces a media item, starts paused playback or bypasses acknowledged core startup.
- Controller state and preferences survive source replacement and view recreation. Engine feedback belongs to its captured generation.
- Keep actual rendered phone/TV and hardware-input evidence separate from host tests and surface-free player probes.
- Actual stable Stremio menu/control inventory remains a parity gate. Initial Kleer choices below are implementation decisions, not claims of exhaustive upstream equivalence. The [source baseline](../../validation/playback-controls.md) records what official evidence establishes and what still needs installed-app comparison.

## Review focus

1. Options chosen during metadata resolution must apply to the eventual player without unpausing it (Task 2).
2. A stale or synchronously failing engine must not overwrite replacement state or erase pending persistence errors (Task 2).
3. Unknown/live duration, near-EOF seeking and large relative offsets must not overflow or create false completion (Tasks 1–3).
4. Lost key-up, focus loss, backgrounding and direction changes must cancel held-seek work without duplicate seeks (Task 3).
5. Faster time updates must not multiply core history writes, and view changes must retain aspect/speed preferences (Tasks 2–4).

## Task 1: Validated preferences and time/seek calculations

**Files:** create `playback/src/main/java/app/kleer/playback/PlaybackPreferences.kt`, `PlaybackTime.kt` and matching JVM tests; create an app preference store and its tests under `app/src/main/java/app/kleer/player/` and `app/src/test/java/app/kleer/player/`.

**Interfaces:** `VideoFit { FIT, CROP, STRETCH }`; `TimeDisplay { ELAPSED_TOTAL, REMAINING, FINISH_TIME }`; immutable `PlaybackOptions(speed: Float = 1f, videoFit: VideoFit = FIT)` and `PlaybackPreferences(options, seekStepMs: Long = 10_000, progressiveSeeking: Boolean = true, timeDisplay = ELAPSED_TOTAL)`. Store only validated scalar settings, separately from native history.

- [ ] Record the actual baseline phone/TV settings and map any additional speed/aspect/time choices to this plan before claiming P12 parity.
- [x] Add failing validation/round-trip tests: initial speed menu presets 0.5/0.75/1/1.25/1.5/1.75/2; retain other positive finite speeds received from system playback controls (for example 1.1); steps 5/10/20/30/60 seconds; defaults for unknown/corrupt data; reject nonpositive/nonfinite speeds; report preference-write failure separately from native history failure. Use an injectable DataStore adapter for device settings, as required by the design spec.
- [x] Add failing pure tests for saturated relative-seek arithmetic and duration clamping; format m:ss/h:mm:ss and unknown total as `--:--`. Finish-time estimation uses effective speed and injected wall clock; paused/unknown-duration playback shows no misleading moving finish time.
- [x] Implement the types, calculations and injectable local store; run focused app/playback JVM tests, review and commit the bounded unit.

## Task 2: Controller and Media3 option/capability ownership

**Files:** modify `playback/.../PlaybackController.kt`, `Media3Engine.kt`, `PlaybackService.kt`, their JVM tests and focused Android player tests.

**Interfaces:** add defaulted `PlaybackRequest.options`, `PlaybackEngine.applyOptions(options)`, `PlaybackController.updatePreferences(preferences)` and `seekBy(deltaMs)`. State exposes preferences, effective speed, speed capability, seekability (`UNKNOWN/SEEKABLE/UNSEEKABLE`) and buffered position. Engine events report actual parameter/capability/discontinuity changes.

- [x] Add failing tests for options before core acknowledgment and before torrent metadata, paused preparation, direct/torrent replacement, late previous-engine feedback, subtitle reload, synchronous option failure and preservation of progress retry state.
- [x] Retain options before Media3 creation; apply speed before prepare/play and resize mode on every view attachment. Use pinned `onPlaybackParametersChanged` and command/timeline callbacks for feedback; parameter callbacks may first report an optimistic request and then a renderer correction. Keep the latest captured-generation feedback without reapplying it recursively, and guard post-call mutations against reentrant release. Menu presets do not restrict valid system-originated speeds.
- [x] Sample UI position at 500 ms while active but retain the existing five-second core-report cadence. Add tests showing the write cadence is unchanged and immediate pause/seek samples use actual media time.
- [x] Inspect the pinned MediaSession/ForwardingPlayer API and route runtime relative-seek commands through the configured policy. Do not rebuild a decoder merely to change the seek increment or assume nonexistent runtime increment setters.
- [x] Run focused controller tests and actual Media3 option/capability tests; explicitly verify pause intent, view replacement and system-originated speed changes. Review and commit.

## Task 3: Phone and TV controls with bounded seek gestures

**Files:** create `playback/.../SeekGesture.kt` and pure reducer tests; modify `app/.../player/PlayerScreens.kt`; add Compose input tests and preference wiring in `PlaybackRuntime` or its app caller.

**Interfaces:** the reducer accepts actual current position, duration/capability, direction and injected monotonic timestamps; it exposes an optional preview and emits at most one committed seek per completed gesture. Repeated input must not mutate native history while previewing.

- [x] Add failing reducer tests for a single press, repeated/held press, reversal, endpoint clamp, overflow, lost key-up, focus loss, source replacement and cancellation. Use initial hold multipliers 1× before one second, 3× from one to three seconds and 6× thereafter, with at most one preview step each 250 ms; disabling progressive seeking keeps 1×.
- [x] Implement the reducer and cancel its work on focus/lifecycle/source/disposal changes. Accumulate from preview position rather than a stale UI sample; never scale seek distance by playback speed.
- [x] Add shared speed/video-fit/time controls with visible selected values, conventional clock labels and a touch scrubber that commits on release. Expose unavailable capabilities clearly.
- [x] Handle left/right or media-seek repeat events only in the focused seek control; preserve ordinary D-pad navigation elsewhere and prevent duplicate Button/custom-key actions. Restore focus after closing a selector.
- [x] Load validated preferences before first playback and persist subsequent accepted choices; keep a failed settings save distinct from playback/history state.
- [x] Run Android touch and repeated/held D-pad event tests, including focus/window/lifecycle/source/disposal cancellation and selector focus restoration. Review and commit. All eleven synthetic input cases passed on API 34 ARM64; Media3 view replacement passed separately.
- [ ] Exercise full Activity recreation and physical touch/remote behavior during a rendered playback journey.

## Task 4: Device acceptance and parity evidence

**Files:** update `docs/validation/playback-controls.md`, `docs/stremio-parity.md` and build evidence for the exact artifact.

- [ ] Exercise speed while playing/paused/resolving, passthrough audio routes, rendered fit/crop/stretch changes, forward/backward and near-EOF seeks, held seeking, and source replacement with retained choices on phone and actual TV UI mode.
- [x] Verify external MediaSession speed/relative-seek commands follow the same policy; controller tests retain media-millisecond reports and the original five-second cadence. Modern/legacy Android session probes passed with one report per explicit seek.
- [ ] Verify encrypted history durability through a rendered playback journey and full process restart.
- [x] Build/inspect the debug APK and optimized release, retain exact source/artifact/device results, and perform independent integration review. Final results: 199 playback + 71 app JVM tests and 27 scoped Android tests passed; exact artifacts and limitations are in the validation record.
- [ ] Reconcile against the recorded stable-app controls inventory before closing P12, including additional aspect modes and whether current/ending clock displays need independent settings. Keep missing baseline controls, physical-device behavior and the existing native-torrent/rendering gates explicitly open.

Self-review: lifecycle, capability and settings ownership are assigned to Task 2; gesture and overflow cases have deterministic tests; native writes stay independent of UI sampling. Baseline inventory and rendered/system-input acceptance remain required rather than being inferred from the initial control set.
