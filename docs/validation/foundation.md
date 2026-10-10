# Foundation validation record

Recorded 2026-10-09. Scope: the first Android/Google TV foundation, not the full product or a working direct-torrent Comet build. No parity row is verified solely by source inspection, compilation, fixture HTTP success or a host JNI run.

## Artifact and final-run status

| Evidence | Current status |
| --- | --- |
| Reviewed foundation source revision | `ed08df838d2107641ebe9cecf52c298e70620ed3`, clean working tree at build; later torrent development is separate |
| Foundation distribution APK | `dist/kleer-foundation-debug.apk`; build completed 2026-10-09 at 16:03 UTC |
| APK SHA-256 / size | `cf84c1ddf1b153e558b4d731e678b01f29bae7d77d30dbcd70cdc2bfed162f02`; 112,305,239 bytes |
| Manifest, ABIs and native alignment | Phone and TV launchers, API 28/35, ARM64/ARMv7/x86_64; all six libraries passed ELF LOAD/ZIP 16 KiB and mandatory 64-bit GNU_RELRO-end alignment checks |
| Bundled primary notices | Exact source bytes checked in the exported APK; graphics-path source/license provenance also retained |
| Build checks | 48 Python helpers, 6 fixture tests, 20 real-host-JNI bridge tests, 24 playback JVM tests and 27 app JVM tests passed; no skips |
| Scoped Android core JNI / Keystore | 3/3 passed on the earlier Android 14/API 34/ARM64 runtime; this alone does not validate the final APK |
| Scoped Android addon/browse checks | Configured addon management, cold/warm link and share input, phone catalog/episode/source and Compose D-pad journeys passed on earlier snapshots |
| Android TV hardware | Not run; Compose D-pad tests are not physical Google TV acceptance |
| Rendered playback and process-stop/resume | Pending: earlier seed failed in the 64-bit-only runtime's graphics allocator; the full ARM32/ARM64 decoder experiment registered OMX, but the latest exclusive retry lost Android package-service readiness before app tests |
| Live Comet / debrid service | Not run; no personal credentials used |
| Physical codec/HDR, audio focus, remote, casting | Not run |
| Store/cloud publication | Not performed |

The matching app and three instrumentation APKs, hashes, build logs and JVM XML are retained in `.superpowers/evidence/final-foundation-ed08df8/`. The isolated runtime directory also freezes the same fixtures. Its only runner change replaces the already-completed instrumentation build with hash verification; runtime assertions, timeouts, process boundaries and ownership cleanup are unchanged. Update this record from actual subsequent results. A device report only applies to the APK with its recorded SHA-256. Rebuilding creates a new artifact that needs a corresponding runtime record. Do not mark phone/TV hardware checks passed from synthetic form-factor rendering.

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
| APK export inspection | Phone/leanback launcher metadata, API 28/35, ARM64/ARMv7/x86_64 ELF machines, uncompressed native ZIP and ELF LOAD alignment of at least 16 KiB and 64-bit GNU_RELRO-end alignment, primary notice bytes |

The foundation seed phase previews/installs the protected and encoded configured addon prefix, installs the separate catalog, verifies browsing does not request media, selects Kitsu episode `kitsu:123:7`, requires Media3 to render a video frame on an Activity surface, seeks to approximately 90 seconds and pauses/stops. It waits until `CoreStorage` can decrypt the production `library_recent` record with that position/episode and the configured profile is on disk. It writes a run-scoped checkpoint without closing the process-owned facade. The host executes `am force-stop app.kleer`, requires no remaining app PID, and runs the resume phase in a new OS process. Resume checks the run token and PID/start-time identity, addon configuration, library membership and exact saved position before playing the fresh selected source.

## Checks performed during Task 6 authoring

`scripts/android-build.sh gradle :app:compileDebugAndroidTestKotlin -x :core-bridge:buildNative` passed with the new journey. `python3 -m unittest discover -s scripts/tests` passed 22 tests; `python3 -m unittest discover -s fixtures/tests` passed 6 tests. These are development checks; all three instrumentation Kotlin targets and `:app:bundleThirdPartyNotices` compiled successfully with native rebuilding excluded. The foundation journey also requires a real rendered video frame in each process; the final Kotlin compile with that assertion passed. No Android journey, final native rebuild or final APK assembly was run by the Task 6 author.

## Subsequent scoped Android execution

On 2026-10-09, the root runner completed `:core-bridge:connectedDebugAndroidTest` successfully on `redroid14_arm64_only - 14` (Android 14/API 34/ARM64, serial `127.0.0.1:15555`). The [Gradle log](../../.superpowers/evidence/sdk-aapt-fix/connected-core-green.log) ends with `BUILD SUCCESSFUL in 20s`; the controller reported exit 0. The [test XML](../../.superpowers/evidence/sdk-aapt-fix/connected-core-results.xml), timestamp `2026-10-09T15:05:05`, records 3 tests, zero failures/errors/skips: encrypted Keystore persistence, native state/restart and native host ownership/storage isolation. This supersedes the earlier attempt whose tests passed but Gradle cleanup failed. It is core instrumentation evidence only; it does not validate the final distribution APK, rendered playback, full foundation process journey, phone/TV launch acceptance or any full parity row.

The optional guest's observed kernel and Docker/module package versions are recorded in the [runtime instructions](../../scripts/android-runtime/README.md) and [provisioning report](../../.superpowers/sdd/2026-10-09-kleer-foundation/android-runtime-report.md). Host/VM downloads and the Redroid image are pinned; guest APT dependencies use mutable repositories. The entire guest is not bit-reproducible and complete preparation-script replay remains unverified.


## Reviewed foundation build and runtime limitation

`scripts/android-build.sh verify-build` completed successfully at clean `ed08df8`; matching instrumentation assembly completed in 39 seconds. The source review covered addon stream origins, native player/history readiness, visible persistence warnings and retry behavior, and failed addon-management recovery across restart. The final APK rebuild also corrected 64-bit RELRO alignment in the core and pinned AndroidX graphics-path native library. Static alignment does not establish execution on a 16 KiB device.

Earlier Android execution passed the three surface-free `DirectPlaybackTest` methods and the scoped addon, touch and D-pad journeys. A manual launch of the previous APK displayed live Cinemeta HTTPS catalogs and poster images on the phone layout. The required foundation seed still failed before PLAYING: the 64-bit-only Redroid image's C2 video decoder could not map the YUV surface. No rendered-frame or resumed-process pass is inferred from those narrower checks.

A separate full ARM64 image (`redroid/redroid@sha256:d9ef29d08c5e7ff6d4771a9894d4df47725d9a733dc251c47bc40782cc86359a`) ran in an independent software-emulated VM clone. Actual ARM32 execution, OMX decoder binaries and OMX service registration passed. Host memory pressure during a concurrent Gradle build killed that VM before boot completion; no APK tests ran there. Both VMs are stopped pending an exclusive build-free runtime window. The original disk/control were independently checked unchanged. See the [experiment report](../../.superpowers/sdd/2026-10-09-kleer-foundation/tcg-render-report.md).

## Outstanding acceptance

Run the full device journeys and launch the actual app on phone and TV. Verify focus restoration, controls, background/foreground transitions, process loss during playback, audio focus, system playback, subtitles/track selection and failures with actual touch/remotes. Test real Comet configured/protected manifests and direct/debrid media with authorized service access. Confirm physical decoder, HDR/audio and large-file behavior on each supported device class. A 16 KiB-aligned APK does not establish execution on a 16 KiB Android device.

Direct torrents (including native verified-piece data source, native copy helper, controlled multi-file seek/cancellation/storage tests), Usenet/archive sources, VLC/MPV/external players, next-episode continuity and complete track/timing controls remain required. Account/device linking/sync, Trakt, casting, launcher/search/frame-rate integration, profiles/restrictions, downloads, customization, calendar/notifications, EPG and the installed stable-app settings audit remain incomplete. See [all parity rows](../stremio-parity.md).

## Exclusive full-image retry

A subsequent build-free TCG attempt reached actual ARM32 execution, OMX registration and `sys.boot_completed=1`, but the Android package service disappeared and new ANRs were recorded. A Bluetooth simulator SIGABRT was captured; it does not establish the cause of the framework restart. No APK was installed or tested. The clone shut down gracefully, its PID was absent, and the original disk hash remained unchanged. Rendered playback and process restart/resume remain pending. See the [bounded retry report](../../.superpowers/evidence/tcg-render-retry/report.md).
