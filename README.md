# Kleer — Android / Google TV

New to Kleer? [Set up playback](#set-up-playback) to add a source addon or connect Real-Debrid on your TV, phone or computer.

**Current source status (2026-11-09):** This is still an unfinished UX remediation checkpoint, now with a [playback hardening pass](docs/validation/playback-hardening.md) (media-type detection, typed errors and automatic recovery, live streams, Kleer-rendered addon subtitles with timing, device-aware source choice, PiP/lifecycle). The app compiles again; playback and core JVM suites pass, and the app JVM tests pass except two browse test files that still depend on unimplemented ViewModel/screen APIs. None of the new playback behaviour has run on a device yet. See the [October handoff](docs/handoffs/2026-10-11-ux-checkpoint.md) for the remaining browse work. Previously validated APKs and test counts below refer to earlier snapshots.

**Earlier status (2026-10-11, local line before the PR #1 merge):** The UX remediation continuation is implemented and validated. Browse restoration/recovery, addon confirmation and labels, imports, playback behavior and accessibility changes are covered by the [23-finding acceptance map and validation record](docs/validation/ux-remediation.md). A [physical Google TV Streamer run](docs/validation/google-tv-streamer.md) passed 58 selected test invocations and manual app playback/navigation checks. Physical handset input, 4K/HDR, TalkBack speech and live configured Comet acceptance remain open.

Local work merged on 2026-11-10 adds the cinematic redesign (Manrope, full-screen title pages, two-pane source picker) and Dolby Vision fallback (profile 7 and 8 retry on the HDR10 base layer, remembered per firmware).

**Google TV pass (2026-11-11):** navigation, time to first picture and playback were measured and fixed on a physical Google TV Streamer; see the [smoothness and playback record](docs/validation/google-tv-seamless.md). Install on a TV with `ANDROID_SERIAL=<device> scripts/android-build.sh install-release`, which also compiles the app on the device.

Kleer is an early native Android media app built around a maintained Stremio Rust core, Kotlin/Compose and Media3. It implements Stremio-compatible addon installation and management, catalog browsing, source selection, direct HTTP and native torrent playback, and local library/progress storage. Playback controls include saved speed, fit/crop/stretch, configurable progressive seeking, elapsed/remaining/finish-time displays, remembered audio/subtitle languages, and caption appearance. Focused player menus also offer a sleep timer, phone touch lock, and picture in picture on supported phones. Continue Watching can refresh and reuse the last chosen provider, with manual source recovery; series have explicit next-episode navigation. Library removal has Undo, and search keeps recent queries in session memory.

The earlier UX remediation artifact is [kleer-foundation-debug.apk](dist/ux-remediation/kleer-foundation-debug.apk), with [SHA-256](dist/ux-remediation/kleer-foundation-debug.apk.sha256) and [build evidence](dist/ux-remediation/foundation-build.json). That checkpoint passed 369 JVM tests and 96 Android test invocations, including both phases of a fresh-process Library Undo journey. Eighteen host-native prerequisite tests were skipped; Android JNI/storage checks passed separately. The selected Android batch used an API 36 x86_64 emulator. Earlier [playback validation](docs/validation/playback-controls.md) remains a historical record.

**This is not full Stremio parity or the completed Comet install-and-watch milestone.** Accounts/sync, other engines, casting, profiles, downloads, Usenet and the remaining [parity checklist](docs/stremio-parity.md) are required future work. The [foundation](docs/validation/foundation.md) and [torrent](docs/validation/torrents.md) records retain their separate test results and outstanding journeys.

Current TV builds are [kleer-tv-release.apk](dist/tv-polish/kleer-tv-release.apk), [release SHA-256](dist/tv-polish/kleer-tv-release.apk.sha256), and the companion [debug APK](dist/tv-polish/kleer-tv-debug.apk). The final debug build passed all 64 selected physical-device checks; 369 JVM tests passed with 18 skips. The [TV polish fixes and verification](docs/validation/google-tv-polish-fixes.md) records navigation, layout, transitions, card outlines and safer TV Addons entry, including the independent reviews that found the last two issues. It also records final optimized measurements, motion inspection, passing live Addons acceptance and completed cleanup. The optimized release remains installed on Home. The [earlier review](docs/validation/google-tv-polish.md) preserves the baseline findings and measurements.

## Desktop app and release builds

`desktop/` builds Kleer for Linux, Windows and Apple Silicon Macs from these same sources (Compose Multiplatform, playback through
libmpv); see [desktop/README.md](desktop/README.md). On this workstation, `desktop/scripts/install.sh` builds and
installs it.

On Apple Silicon Macs, [update-enabled builds](desktop/README.md#updating-kleer-on-a-mac) can install signed
updates from **Settings → App updates**. Install the first such build manually from the release disk image.

GitHub Actions ([release.yml](.github/workflows/release.yml)) builds the TV APK and the desktop app for Linux, Windows and
Apple Silicon Macs. Like Sonder, the version lives in `app/build.gradle.kts` (`val kleerVersion = "X.Y.Z"`): a push to main whose
version has no release yet publishes release `vX.Y.Z` with all of them, its notes taken from
[RELEASE_NOTES.md](RELEASE_NOTES.md). So shipping a release is raising the version and updating the notes on main. The
Android app checks the latest release once a day (Settings → App updates) and downloads, verifies and installs a newer APK
itself, with Android asking to confirm. Running the workflow by hand builds the same files as artifacts. The APK is signed with the workspace debug key held in the `KLEER_SIGNING_KEYSTORE` secret, so it
installs over local builds. The Android job lays out the toolchains with `scripts/ci-toolchains.sh` instead of the
aarch64-only bootstrap.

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
adb -s YOUR_DEVICE_SERIAL install dist/ux-remediation/kleer-foundation-debug.apk
adb -s YOUR_DEVICE_SERIAL shell am start -n app.kleer/.MainActivity
```

## Set up playback

Use the welcome screen on a new installation or find **Set up playback** under **Addons** in Settings. You can choose **Browse first** and come back later. Already use Kleer on another device? Sign in to sync your addons.

- **On Android TV or Google TV**, choose **Set up with your phone**. Connect your phone to the same trusted home network and scan the QR code with its camera. Choose **Real-Debrid** or **Addon link** in the browser. Keep the code open until the transfer finishes. The one-time page uses unencrypted local HTTP. You can also choose **Set up on this TV**.
- **With Real-Debrid**, choose **Connect Real-Debrid** on a phone or computer. Select **Get my token**, sign in to Real-Debrid, copy the API token and return to Kleer. Choose **Paste token**, then **Connect**. Kleer checks the token with Real-Debrid and shares it with Comet to find playback sources. Connecting replaces an earlier Comet setup.
- **With an addon link**, finish setup on the addon's website and copy the full installation link. Choose **Use a setup link**, paste the `https://` or `stremio://` link and select **Preview addon**. Links sent from a phone open the preview automatically. Check that the addon provides **Streams**, then choose **Install** if you trust it. Keep configured links private because they can include credentials.

Catalog addons such as Cinemeta provide titles to browse. Source addons provide ways to play them. If you started from a movie or episode with no playable sources, choose **Check sources again** to return to it.

**Settings → Your files → Open torrent** accepts magnets and torrent documents. Routine app diagnostics redact transport URLs. Synthetic fixture tests do not verify live Comet or Real-Debrid service availability, account authorization or hardware decoding.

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
