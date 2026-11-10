# Kleer — Android / Google TV

**Current source status (2026-11-09):** This is still an unfinished UX remediation checkpoint, now with a [playback hardening pass](docs/validation/playback-hardening.md) (media-type detection, typed errors and automatic recovery, live streams, Kleer-rendered addon subtitles with timing, device-aware source choice, PiP/lifecycle). The app compiles again; playback and core JVM suites pass, and the app JVM tests pass except two browse test files that still depend on unimplemented ViewModel/screen APIs. None of the new playback behaviour has run on a device yet. See the [October handoff](docs/handoffs/2026-10-11-ux-checkpoint.md) for the remaining browse work. Previously validated APKs and test counts below refer to earlier snapshots.

Kleer is an early native Android media app built around a maintained Stremio Rust core, Kotlin/Compose and Media3. It implements Stremio-compatible addon installation and management, catalog browsing, source selection, direct HTTP and native torrent playback, and local library/progress storage. Playback controls include saved speed, fit/crop/stretch, configurable progressive seeking, elapsed/remaining/finish-time displays, remembered audio/subtitle languages, and caption appearance. Focused player menus also offer a sleep timer, phone touch lock, and picture in picture on supported phones. Continue Watching can refresh and reuse the last chosen provider, with manual source recovery; series have explicit next-episode navigation. Library removal has Undo, and search keeps recent queries in session memory.

The latest local development artifact is [kleer-playback-development-debug.apk](dist/kleer-playback-development-debug.apk), with [SHA-256](dist/kleer-playback-development-debug.apk.sha256) and [build evidence](dist/playback-development-build.json). Its changed modules passed 270 JVM tests and 27 scoped Android integration tests; see [playback validation](docs/validation/playback-controls.md). Android integration used an API 34 ARM64 virtual device; physical Google TV, rendered-video and live Comet acceptance remain open.

**This is not full Stremio parity or the completed Comet install-and-watch milestone.** Accounts/sync, other engines, casting, profiles, downloads, Usenet and the remaining [parity checklist](docs/stremio-parity.md) are required future work. The [foundation](docs/validation/foundation.md) and [torrent](docs/validation/torrents.md) records retain their separate test results and outstanding journeys.

## Build and install

The supported workspace build targets Android 9/API 28+ with ARM64, ARMv7 and x86_64 in one debug APK. The included bootstrap supports the project's Arch Linux ARM64 host without root, Docker or changes to global toolchains. See [building details and pins](docs/building.md).

```sh
scripts/android-build.sh bootstrap
scripts/android-build.sh assemble
```

`assemble` builds and inspects the APK, then exports `dist/kleer-foundation-debug.apk`, its SHA-256 file, manifest dump, native ABI/alignment report and `foundation-build.json`. It does not run Android runtime checks. The generated evidence refers to the exact APK bytes; inspect the validation record for what actually passed.

To sideload on an authorized device:

```sh
source scripts/android-env.sh
adb devices -l
adb -s YOUR_DEVICE_SERIAL install dist/kleer-playback-development-debug.apk
adb -s YOUR_DEVICE_SERIAL shell am start -n app.kleer/.MainActivity
```

Open Addons, paste your complete configured manifest URL or `stremio://` installation link, preview it and select Install. A stream provider such as Comet does not provide a catalog: keep Cinemeta or install a compatible catalog separately, then browse a title and select a direct or torrent source. Settings → Your files → Open torrent accepts magnets and torrent documents. A working live Comet/debrid service, its authorization and hardware decoding have not been demonstrated by synthetic fixture tests. Keep configured links private; they may contain credentials. Routine app diagnostics redact transport URLs.

## Verify

```sh
scripts/android-build.sh verify-build
ANDROID_SERIAL=YOUR_DISPOSABLE_DEVICE_SERIAL scripts/android-build.sh verify-foundation
```

`verify-build` runs Python fixture/helper tests, JVM checks, real host JNI tests, assembly and packaging inspection. `verify-foundation` then requires an authorized API 28+ Android device and runs native/Keystore, real Media3, addon and Compose browse/input tests plus the two-process foundation journey. It fails explicitly when no device is available, after exporting the build artifact.

Use a disposable device or profile with **none** of `app.kleer`, `app.kleer.test`, `app.kleer.core.test` or `app.kleer.playback.test` installed and no existing `adb reverse tcp:8765` mapping. The runner refuses to overwrite those packages/mapping, creates an isolated host fixture server, installs its own packages, and removes only what it created. It clears only its own fresh app data before the restart test. Run phone and TV configurations separately; a test using D-pad events on a phone is not physical TV evidence.

The foundation journey installs a protected/configured synthetic stream addon and a separate catalog, browses a Kitsu episode, renders redirected header-protected video, saves at approximately 90 seconds and waits for encrypted disk persistence. The host force-stops the app and checks process exit; a fresh instrumentation process verifies addon identity/library state and resumes through the real player. It never substitutes reopening the facade for process restart. [Fixture details](fixtures/README.md) and [validation boundaries](docs/validation/foundation.md) describe the remaining device/service work.

## Source and notices

The maintained bridge starts from `2a8083f1026603e7c49f104473340d110902a72c`, paired with core `9a827fdd6f319ba3c22a96436c5f61292cb24ff1`. Local corrections are recorded in the vendored `KLEER_PATCHES.md` files; dependency pins and the upstream lockfile are retained. The debug APK includes primary MIT/Apache notices under `assets/third_party/`; the [notice inventory](THIRD_PARTY_NOTICES.md) tracks the remaining full release audit. No store/cloud publication or hosted-service entitlement is implied.
