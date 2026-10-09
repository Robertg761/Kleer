# Foundation validation record

Recorded 2026-10-09. Scope: the first Android/Google TV foundation, not the full product or a working direct-torrent Comet build. No parity row is verified solely by source inspection, compilation, fixture HTTP success or a host JNI run.

## Artifact and final-run status

| Evidence | Current status |
| --- | --- |
| Final reviewed source revision | Pending final integration; working changes remain under review |
| Final distribution APK | Pending final native rebuild and `scripts/android-build.sh verify-build` |
| Final APK SHA-256 / size | Pending; generated as `dist/kleer-foundation-debug.apk.sha256` and `dist/foundation-build.json` |
| Packaged manifest, ABIs and 16 KiB alignment | Pending final APK inspection; exporter writes `dist/foundation-manifest.txt` and `dist/foundation-native.txt` |
| Bundled primary notices | Implemented byte-for-byte packaging check; final APK inspection pending |
| Android phone device / emulator | Workspace ARM64 Android 14/API 34 runtime provisioned at `127.0.0.1:15555`; foundation execution pending |
| Scoped Android core JNI / Keystore | `:core-bridge:connectedDebugAndroidTest` succeeded; 3/3 tests passed on `redroid14_arm64_only - 14`; full foundation still pending |
| Android TV device / emulator | Not run; no TV configuration supplied |
| Process-stop/resume foundation journey | Implemented and Kotlin-compiled; device execution pending |
| Live Comet / debrid service | Not run; no personal credentials used |
| Physical codec/HDR, audio focus, remote, casting | Not run |
| Store/cloud publication | Not performed |

Keep this table exact when completing the final build. Copy the source revision, dirty state, artifact SHA-256, commands, run time and concrete device models/API/ABIs from generated evidence. A device report only applies to the APK with its recorded SHA-256. Rebuilding creates a new artifact that needs a corresponding runtime record. Do not mark phone/TV hardware checks passed from synthetic form-factor rendering.

## Source baseline

| Component | Pin |
| --- | --- |
| Stremio Kotlin/JNI bridge | `2a8083f1026603e7c49f104473340d110902a72c` |
| Stremio core | `9a827fdd6f319ba3c22a96436c5f61292cb24ff1` |
| Toolchain/dependency versions | [Build pins](../building.md), `scripts/toolchain-downloads.json`, `gradle/libs.versions.toml`, module build files and vendored lockfiles |
| Maintained changes | `vendor/stremio-core-kotlin/KLEER_PATCHES.md` and `vendor/stremio-core/KLEER_PATCHES.md` |
| Test media | Original 125-second H.264/AAC fixture; SHA-256 `1fa22e342e472f7fe712bcb4a5486685b77c473ce7a9f36ecce138644700c6f4` |

## Reproducible commands

```sh
scripts/android-build.sh bootstrap
scripts/android-build.sh doctor
scripts/android-build.sh verify-build
ANDROID_SERIAL=PHONE_SERIAL scripts/android-build.sh verify-foundation
cp dist/foundation-device-validation.json dist/foundation-phone-validation.json
ANDROID_SERIAL=TV_SERIAL scripts/android-build.sh verify-foundation
cp dist/foundation-device-validation.json dist/foundation-tv-validation.json
```

Each runtime invocation builds instrumentation packages against the already-built native libraries. A later device-only rerun can avoid rebuilding the APK:

```sh
source scripts/android-env.sh
python3 scripts/verify-foundation.py --serial DEVICE_SERIAL --report dist/foundation-device-rerun.json
```

Use a clean disposable API 28+ device/profile. The runner refuses pre-existing Kleer/test packages or reverse port 8765, uses `adb reverse` to a host loopback server on an ephemeral port, and cleans up its own packages/mapping on success or failure. It records attempted mutations before sending them. If adb loses an install response, cleanup checks the installed APK's SHA-256 against the attempted APK before removal; reverse cleanup checks the exact target port. Different or uninspectable resources are preserved with explicit cleanup errors and recovery instructions. Its result includes the actual serial, model, API and supported ABIs. Keep these local reports private if device identifiers are sensitive. Fixtures use only synthetic protected paths/tokens; no external addon URLs or user credentials are required.

## What each layer proves

| Check | Evidence and limit |
| --- | --- |
| Python fixture tests | Addon protocol routes, protected prefixes, headers, redirects/ranges and media bytes; no Android decoding |
| Python helper tests | Explicit missing-device failure, refusal to overwrite installations/mappings, instrumentation failure detection, real force-stop command boundary, owned cleanup, artifact/notice inspection failures; device interactions are mocked |
| JVM unit tests | Kotlin/controller/projection behavior; fake-driver tests do not prove JNI |
| Host JNI tests | Real maintained native core, resource transport and persistence on Linux; not Android loading/Keystore/lifecycle |
| `NativeCoreSmokeTest` / `CoreStorageTest` | Packaged Android JNI and encrypted Keystore persistence; smoke facade reopen is not process-death evidence |
| `DirectPlaybackTest` | Real Media3 redirect decode/seek, headers, subtitles, recovery and replacement on the selected device |
| Addon and browse instrumentation | Configured installation, cold/warm intents, share/QR, TV input and touch/D-pad Compose catalog/episode/source selection |
| `FoundationJourneyTest` | Production addon/browse/core/player integration through durable pause and process restart; controller-level journey, not a full-screen UI/remote acceptance test |
| APK export inspection | Phone/leanback launcher metadata, API 28/35, ARM64/ARMv7/x86_64 ELF machines, uncompressed native ZIP and ELF LOAD alignment of at least 16 KiB, primary notice bytes |

The foundation seed phase previews/installs the protected and encoded configured addon prefix, installs the separate catalog, verifies browsing does not request media, selects Kitsu episode `kitsu:123:7`, requires Media3 to render a video frame on an Activity surface, seeks to approximately 90 seconds and pauses/stops. It waits until `CoreStorage` can decrypt the production `library_recent` record with that position/episode and the configured profile is on disk. It writes a run-scoped checkpoint without closing the process-owned facade. The host executes `am force-stop app.kleer`, requires no remaining app PID, and runs the resume phase in a new OS process. Resume checks the run token and PID/start-time identity, addon configuration, library membership and exact saved position before playing the fresh selected source.

## Checks performed during Task 6 authoring

`scripts/android-build.sh gradle :app:compileDebugAndroidTestKotlin -x :core-bridge:buildNative` passed with the new journey. `python3 -m unittest discover -s scripts/tests` passed 22 tests; `python3 -m unittest discover -s fixtures/tests` passed 6 tests. These are development checks; all three instrumentation Kotlin targets and `:app:bundleThirdPartyNotices` compiled successfully with native rebuilding excluded. The foundation journey also requires a real rendered video frame in each process; the final Kotlin compile with that assertion passed. No Android journey, final native rebuild or final APK assembly was run by the Task 6 author.

## Subsequent scoped Android execution

On 2026-10-09, the root runner completed `:core-bridge:connectedDebugAndroidTest` successfully on `redroid14_arm64_only - 14` (Android 14/API 34/ARM64, serial `127.0.0.1:15555`). The [Gradle log](../../.superpowers/evidence/sdk-aapt-fix/connected-core-green.log) ends with `BUILD SUCCESSFUL in 20s`; the controller reported exit 0. The [test XML](../../.superpowers/evidence/sdk-aapt-fix/connected-core-results.xml), timestamp `2026-10-09T15:05:05`, records 3 tests, zero failures/errors/skips: encrypted Keystore persistence, native state/restart and native host ownership/storage isolation. This supersedes the earlier attempt whose tests passed but Gradle cleanup failed. It is core instrumentation evidence only; it does not validate the final distribution APK, rendered playback, full foundation process journey, phone/TV launch acceptance or any full parity row.

The optional guest's observed kernel and Docker/module package versions are recorded in the [runtime instructions](../../scripts/android-runtime/README.md) and [provisioning report](../../.superpowers/sdd/2026-10-09-kleer-foundation/android-runtime-report.md). Host/VM downloads and the Redroid image are pinned; guest APT dependencies use mutable repositories. The entire guest is not bit-reproducible and complete preparation-script replay remains unverified.

## Outstanding acceptance

Run the full device journeys and launch the actual app on phone and TV. Verify focus restoration, controls, background/foreground transitions, process loss during playback, audio focus, system playback, subtitles/track selection and failures with actual touch/remotes. Test real Comet configured/protected manifests and direct/debrid media with authorized service access. Confirm physical decoder, HDR/audio and large-file behavior on each supported device class. A 16 KiB-aligned APK does not establish execution on a 16 KiB Android device.

Direct torrents (including native verified-piece data source, native copy helper, controlled multi-file seek/cancellation/storage tests), Usenet/archive sources, VLC/MPV/external players, next-episode continuity and complete track/timing controls remain required. Account/device linking/sync, Trakt, casting, launcher/search/frame-rate integration, profiles/restrictions, downloads, customization, calendar/notifications, EPG and the installed stable-app settings audit remain incomplete. See [all parity rows](../stremio-parity.md).
