# Playback controls baseline and validation

Playback preferences, controller/Media3 option wiring, seek calculations and application settings coordination are implemented. Phone/TV selectors, touch/remote seeking and independent settings warnings are implemented. The final changed-module run passed **199 playback + 71 app JVM tests** and **27 Android integration tests**, with no failures or skips. The exact development APK is recorded below. Rendered-video, physical-device and installed stable-app comparisons remain open; no complete P12 parity claim is made.

## Official baseline

On October 9, 2026, the official download page advertises Android Mobile **2.3.2** and Android TV **1.10.4**. These website versions are the comparison baseline; the installed apps and Google Play rollout have not been inspected. [Official downloads](https://www.stremio.com/downloads)

Official release notes establish these feature families:

- The rewritten Android mobile app added an aspect-ratio control in 2.1.1. Exact current modes and their persistence remain unverified. [Update 59](https://blog.stremio.com/stremio-tech-update-59-android-mobile-update-and-tvos-beta/)
- Android TV 1.10.2 added progressive seeking, seek-duration settings and estimated ending time in the player clock. The numerical choices, acceleration thresholds, preview behavior and independent clock settings are not specified. [Update 79](https://blog.stremio.com/stremio-tech-update-79-stremio-android-tv-android-mobile-updated/)
- An earlier TV release disabled ExoPlayer speed adjustment during audio passthrough. Current engine/output behavior needs testing; the historical restriction is not a reason to disable speed universally. [Update 21](https://blog.stremio.com/stremio-tech-update-21-stremio-web-release-android-tv-update-stremio-on-iphone-and-more/)
- The original TV launch documented a 20-second seek default. This supports offering 20 seconds as a choice; it does not establish the current default. [TV launch](https://blog.stremio.com/stremio-for-android-tv-now-in-google-play-store/)

Shared translations at revision `bdcd2371deea468c988f1257e36f015590112ce5` contain fit, crop, stretch and Original labels. Shared strings do not prove which native platform exposes them. Original's semantics remain unknown and must be audited before claiming aspect-mode parity. [Pinned strings](https://github.com/Stremio/stremio-translations/blob/bdcd2371deea468c988f1257e36f015590112ce5/en-US.json#L229-L233)

No current official native phone/TV UI or MediaSession implementation revision was established by the source inventory. Desktop/web code and third-party native projects are not substitutes for observing the stable Android apps.

## Kleer implementation choices

The [implementation plan](../superpowers/plans/2026-10-09-kleer-playback-controls.md) starts with 0.5–2× speed menu presets, fit/crop/stretch, 5/10/20/30/60-second seek choices and a 10-second default. Other positive finite rates received from system controls also survive source changes; a preset menu is not the full valid speed domain. Its held-seek acceleration and time-display modes are Kleer decisions, not verified upstream menu values. The DataStore adapter retains device preferences independently of native playback history. Application startup awaits its process-owned coordinator, and later accepted controller choices are serialized to storage. Coordinator races, Android selectors and actual Android DataStore save/close/reopen passed their separate tests; a complete process-restart playback journey remains open.

The final tests cover speed/capability feedback, paused and resolving playback, source/view replacement, history-report cadence, settings errors, synthetic touch/held-key input and system transport commands within their stated boundaries. Required evidence remains open for rendered aspect changes, physical remote behavior, audio passthrough, real playback across process restart, and separate phone/TV installed-app comparisons.

## Preference and time calculations

The 31 focused tests passed after an observed revised RED run (27 expected failures, 4 passes). Coverage includes real-file DataStore close/reopen, field-wise corrupt-value defaults, malformed-file recovery, awaited write completion, read/write errors, cancellation propagation, custom positive finite speed retention, saturated seeks and precise finish-time arithmetic. The complete changed-module regression run passed **132 playback + 51 app JVM tests**, with zero failures/errors/skips. Existing native core source is unchanged and was not rebuilt for this unit. Evidence is retained under `.superpowers/evidence/playback-preferences-{revised-red,green,regression}/`; independent staged source review accepted the exact integrated hashes.

These checks validate helpers and storage, not application startup loading, device menu behavior, rendered video, system controls or persisted user choices through a real playback journey. The previously exported torrent development APK does not contain these new preference files.

## Controller and settings integration checkpoint

The frozen pre-UI Android checkpoint built successfully and passed **197 playback + 71 app JVM tests**, with zero failures/errors/skips. It includes 44 deterministic seek-gesture cases, controller option/capability and reentrancy checks, and 16 settings-coordinator cases plus four observed RED/GREEN startup-race regressions. The coordinator reads the current controller snapshot directly before applying a saved value; delayed flow notifications cannot overwrite a newer choice. Settings read/save failures remain independent of native history errors.

Exact source hashes, build output, XML and three matching APKs are in `.superpowers/evidence/p12-controls-ui-red/`. This checkpoint deliberately retains missing UI behavior and a known invalid remote-speed rejection problem for Android regression reproduction. It is not a distribution artifact. Device results will be recorded separately; JVM success does not establish MediaSession IPC, Android input routing, rendered video or physical TV behavior.

## Android integration findings and corrections

The second frozen Android run completed 19 passes and five failures, with two cases unstarted after a process crash. All ten focused Media3 control cases passed: initial/resolving options, view replacement, pause intent, custom speed/pitch, live seek increments, absolute/relative history reporting, subtitle/session retention, stale wrappers, and safe modern/legacy nonfinite-speed rejection. An existing native-torrent system-stop regression exposed a separate raw Media3 stop snapshot with IDLE plus loading=true; the session adapter now normalizes that invalid combination before constructing its state. The final unchanged three-case native/session run passed, including the previously crashing stop case.

Seven of the original nine input cases passed, as did the independent settings-warning and existing persistence-surface cases. The two remaining original input failures were traced to Android/Compose test dispatch assumptions: direct DecorView focus dispatch does not update actual window focus or notify ViewTreeObserver, and Compose tracks pressed key codes before delivering preview callbacks. Corrected fixtures use a real focusable dialog and explicitly re-arm Compose after malformed UP events while preserving the same preview/seek/report assertions and timeouts. Separate regressions reproduced a real duplicate initial-DOWN bug after cancellation/expiry; the adapter now treats an already-seen initial tuple as a no-op.

Historical evidence: `.superpowers/evidence/p12-second-device-snapshot/runtime-20261010T003613Z/`. The final frozen run below passed all 26 previous cases plus one real Android DataStore save/close/reopen case. These remain synthetic Android input and surface-free player checks, not physical TV or rendered-video acceptance.

## Single-process preference packaging

DataStore 1.1.7's unused native shared counter fails the project's 64-bit 16 KiB RELRO inspection. Kleer's production factory uses FileStorage's default SingleProcessCoordinator (coroutine mutex and JVM atomic counter); only the separate MultiProcessCoordinator loads this JNI. The app excludes `libdatastore_shared_counter.so` on all ABIs while retaining the pinned dependency and production persistence code. The app and playback service share one process. Future multiprocess DataStore use requires restoring a compliant counter library; this packaging choice does not support that API.

The final rebuilt debug/release APKs passed native inspection with 12 native entries each and no shared-counter library. The Android save/close/reopen case passed using the production store factory without that library. Static package alignment does not establish runtime acceptance on a physical 16 KiB device.

## Final frozen build and Android run

The build completed successfully with 199 playback and 71 app JVM tests passing, zero failures/errors/skips, and debug, test and optimized unsigned release APKs assembled. Exact build output, XML, source hashes and APKs are retained under `.superpowers/evidence/p12-final-device-snapshot/`. Independent integration review accepted the source without Critical or Important findings; its final evidence reconciliation is retained under `.superpowers/sdd/2026-10-09-kleer-playback-controls/p12-integration-review.md`.

| Artifact | Bytes | SHA-256 |
| --- | ---: | --- |
| Delivered debug APK, `dist/kleer-playback-development-debug.apk` | 158034555 | `92f035129caf014ccdc65112b093bacae3ab73e0d1fcee8b4110dc9d7b54e332` |
| Playback instrumentation APK | 135593454 | `eb1d701590e93b7dbf4ee5057b923747ad484f8242348d56420d03db785e3eb4` |
| App instrumentation APK | 4762865 | `d8f773935055c812b469a11928bca05e199494481e210967128ece5890b2dae4` |
| Optimized unsigned release, inspected but not installed | 109927017 | `e3ab73a7d990e60461f80b0ce11a135f342beda964582f922f03910286f19a35` |

Both application variants retain API 28 minimum/API 35 target, phone and Leanback launchers, and ARM64/ARMv7/x86_64 libraries. Native inspection passed 64-bit ELF LOAD/RELRO 16 KiB, ARMv7 LOAD 4 KiB and all-ABI ZIP 16 KiB alignment. Pinned torrent libraries and bundled notices matched their inventories. The debug APK's v2 signature verified. These are packaging checks; only the matching debug/test artifacts ran on Android.

The runtime record is `.superpowers/evidence/p12-final-device-snapshot/runtime-20261010T004613Z/`. The original KVM-hosted Android image reported API 34, ARM64 only and 4096-byte pages. Each phase ran once, with fresh owned package data between phases and no retries or changed assertions during execution.

| Android phase | Passed |
| --- | ---: |
| Media3 options, capabilities and modern/legacy session controls | 10 |
| Native torrent/session stop, buffering and subtitle regressions | 3 |
| Original Compose input, selectors and clocks | 9 |
| Duplicate initial-DOWN cancellation/expiry regressions | 2 |
| Independent settings/history warnings | 1 |
| Existing persistence-error surfaces | 1 |
| Production DataStore save, owner close and same-file reopen | 1 |
| **Total** | **27** |

All 27 started and produced terminal PASS results: no failures, skips, unstarted cases, crashes or timeouts. Native fixture caches and preference-test files were inspected before cleanup; the three owned packages were removed, mappings were empty, and graceful shutdown was confirmed by actual VM PID absence.

The player probes use unattached PlayerViews and therefore do not demonstrate rendered frames. Compose cases use synthetic input, controlled controller engines and core snapshots; they do not establish physical TV behavior or native history durability. The DataStore test closes/reopens a production store file within instrumentation, not the entire application across process death. No valid active-app screenshot was captured; the recorded focus-transition image is explicitly rejected as UI evidence. Physical phone/Google TV, 16 KiB runtime, codecs/HDR/passthrough, live Comet and complete stable-app parity acceptance remain open.
