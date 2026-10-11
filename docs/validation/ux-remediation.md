# UX remediation validation

Continuation of [the 2026-10-11 checkpoint](../handoffs/2026-10-11-ux-checkpoint.md), starting at `0f5282f`. The accepted scope is the [23-finding UX audit](../audits/2026-10-10-ux-review/report.html) and [remediation plan](../superpowers/plans/2026-10-10-ux-remediation.md).

The 23-finding implementation is complete, with the device/service limits below. The final build and selected test batches passed. Commit `616c61e` contains the completed implementation and its validation evidence.

A subsequent [physical Google TV Streamer run](google-tv-streamer.md) passed 58 selected test invocations, rendered the generated video through the MediaTek decoder, and exercised TV navigation, pause, seek and Back in the installed app. The record below preserves the earlier emulator run and its scope.

The later [TV polish fixes and verification](google-tv-polish-fixes.md) covers additional focus, layout, transition, card-outline and TV Addons-entry improvements, with 64 passing physical-device checks, final optimized measurements, motion inspection and passing live Addons acceptance. Current TV builds are the [optimized APK](../../dist/tv-polish/kleer-tv-release.apk) and [debug APK](../../dist/tv-polish/kleer-tv-debug.apk). Cleanup is complete, and the optimized release remains installed on Home.

Remediation checkpoint APK: [kleer-foundation-debug.apk](../../dist/ux-remediation/kleer-foundation-debug.apk), [SHA-256](../../dist/ux-remediation/kleer-foundation-debug.apk.sha256). The APK hash is `44fa4891c26429ee454a7d874db71e307e3480920a8784a349d6dc18ed73d4ac`.

## Build and JVM verification

The final serialized app build passed app/core/playback JVM checks and assembled the app and instrumentation APKs. The results are 126 app tests, 34 executed core tests and 209 playback tests, all passing. Eighteen host-native prerequisite tests were skipped. Android JNI/storage tests separately exercise the native library on the emulator. See [suite totals](ux-continuation-evidence/jvm-results.json) and [final build log](ux-continuation-evidence/final-verification-build.log).

The Python suites passed 6 fixture tests and 55 helper tests, with 4 helper skips. [Fixture log](ux-continuation-evidence/fixture-tests.log), [helper log](ux-continuation-evidence/helper-tests.log).

The APK passes signature verification, manifest inspection, native ABI/alignment checks and bundled notice/dependency verification. Build evidence names baseline commit `0f5282f` and explicitly records an uncommitted working tree. [APK record](ux-continuation-evidence/apk-build.json), [signature](ux-continuation-evidence/apk-signature.txt), [source hashes](ux-continuation-evidence/source-sha256.json), [rebuilt native hashes](ux-continuation-evidence/native-sha256.json).

## Changes and acceptance map

| Finding | Implemented behavior | Tests and evidence scope |
| --- | --- | --- |
| browse-01 | Restore Library membership from retained native metadata; keep Undo until restoration succeeds. | LibraryRestoreTest, BrowseViewModelTest, separate-process LibraryUndoRestartTest. |
| browse-02 | Source picker opens provider setup, then returns to the same title/episode and refreshes sources. | SourceSetupJourneyTest plus a manual native fixture journey: install the configured synthetic Comet manifest, return to S1 E7, and refresh to three playable sources. Live configured Comet remains open. |
| browse-03 | Removing an addon requires confirmation naming that addon, with Keep focused first. | AddonManagementTest. |
| browse-04 | Render declared catalog options and enforce selection limits; serialize multiple values separately. | CoreBrowseProjectionTest, BrowseViewModelTest, BrowseAccessibilityTest. |
| browse-05 | Use native next-page availability and show the end of the catalog. | BrowseViewModelTest, BrowseAccessibilityTest. |
| browse-06 | Use request-specific loading states for catalogs, search, details and sources. | CoreFacadeTest, BrowseViewModelTest, BrowseAccessibilityTest. |
| browse-07 | Distinguish initial search, absent providers, empty results and filter exclusions; offer recovery actions. | BrowseAccessibilityTest. |
| browse-08 | Edit safe local labels in encrypted addon preferences; show labels in provider actions and browse selectors. | AddonLabelTest and AddonLabelInputTest; UI editor tests; native AddonInstallTest closes/reopens the core and reorders addons. This is not label persistence across OS process death. |
| playback-01 | Confirm saved-import removal, free registry capacity, retain retry after partial native failure. | Registry and controller tests cover 16/17 capacity and retry; ImportsScreenTest uses fake service boundaries; ImportActivityJourneyTest covers native removal of one saved import. |
| playback-02 | Always offer source refresh; refresh automatically after failed playback while preserving position and episode. | PlaybackBackTest simulates EXPIRED and verifies same-episode reload with 60-second position; BrowseViewModelTest covers reload. No live HTTP 403/new URL/media-resume claim. |
| playback-03 | Replay starts at zero; leaving an ended player does not export EOF as resume position. | PlaybackControllerTest, PlaybackInputTest, old-behavior mutation check. |
| playback-04 | Show metadata waiting status and elapsed time; bound cooperative startup/metadata waiting and offer retry/change/cancel. | Controller and fake-session UI tests cover timeout/retry; native ImportActivityJourneyTest covers blocked metadata cancellation. |
| playback-05 | Offer recognized nonempty video files with type/size labels; reject explicit nonvideo selections. | Mixed-file filtering/rejection in ImportFileLabelsTest and TorrentSelectionTest; native import fixture contains video only. |
| playback-06 | Release keepScreenOn when paused, including sleep-timer pause. | PlayerLayoutTest. Physical display sleep remains outside emulator evidence. |
| playback-07 | TV controls hide when idle; Back closes the current menu, then the overlay, then leaves playback. | PlaybackInputTest. Physical remote acceptance remains open. |
| A11Y-01 | Current player settings have visible selection, radio semantics and initial remote focus. | PlaybackInputTest verifies selected defaults and remote focus, plus audio/subtitle selection semantics. |
| A11Y-02 | Synopsis expansion uses measured text overflow. | BrowseAccessibilityTest at 200% font scale. |
| A11Y-03 | SavedStateHandle restores query/catalog/title/episode/resume intent; shell supplies the saved-state factory. | BrowseViewModelTest plus retained Android task restoration after actual process death: source route, title, episode and submitted query restored. Catalog-extra restoration has JVM coverage. |
| A11Y-04 | Repeated actions identify their title or provider. | BrowseAccessibilityTest, AddonManagementTest. |
| A11Y-05 | Meaningful result/error/status changes use polite live regions; elapsed clocks do not. | Import, player and persistence tests assert live-region semantics; browse live regions are code-reviewed. TalkBack speech remains open. |
| A11Y-06 | Returning to details restores focus for each launch action, with a fallback when the action disappears. | BrowseAccessibilityTest covers four saved-title launch actions with D-pad input. Disappeared-action fallback and later episode/season combinations are code-reviewed. |
| A11Y-07 | Visible and system Back share the QR/configuration, confirmation/editor, preview/loading and leave hierarchy. | AddonManagementTest. |
| UX-01 | Show playable sources first; unavailable provider groups start collapsed. | Unit ordering and UI availability/collapse checks. These do not measure initial-viewport placement on every screen size. |

## Android verification

The disposable emulator passed 3 native core/storage checks and 22 Media3 integration checks. Their module test APKs are unchanged during the app UI corrections. [Native results](ux-continuation-evidence/core-native-results.json), [Media3 results](ux-continuation-evidence/media3-results.json).

The final selected app batch passed all 69 tests across 14 classes, running each class in a fresh target process. With native/core and Media3 checks and both phases of Library Undo, this is 96 passing Android test invocations. The manual task-restoration check is additional. [Final app batch](ux-continuation-evidence/ui-final-results.json), [combined results and APK mapping](ux-continuation-evidence/android-results.json), [final test build](ux-continuation-evidence/final-test-fixture-build.log). This is the selected remediation batch, not every instrumentation class in the repository.

## Process and task restoration

LibraryUndoRestartTest seeds the real native library, waits for encrypted disk persistence, then ends the app process. A second instrumentation process removes the saved title through the Library UI and uses Undo without loading catalogs, metadata or sources. Title, S1 E7, watched state, 45,000ms position and 125,000ms duration remain intact. Both phases passed. [Phase results](ux-continuation-evidence/undo-results.json), [seed log](ux-continuation-evidence/undo-seed.txt), [fresh-process log](ux-continuation-evidence/undo-resume.txt).

The manual task test submitted `ux_restore_7`, opened saved episode `kitsu:123:7`, installed the synthetic configured Comet provider through source setup, and returned to three playable sources. After Home, Android reported STOPPED with saved instance state. `am kill app.kleer` removed PID 4949 while task 377 remained. Opening that exact Recents card created PID 5798 in task 377, restored the source route, and fetched the matching metadata and episode sources. Back returned to details with Resume; Search retained its query and results. [Process/task record](ux-continuation-evidence/task-restoration.json), [restored sources](ux-continuation-evidence/sources-after-process.png), [details](ux-continuation-evidence/details-after-process.png), [search](ux-continuation-evidence/search-after-process.png).

These checks establish persisted state and navigation. They do not claim 45 seconds of decoded video, live-service authorization or physical TV acceptance.

## Regression evidence

- [Addon label API red compilation](ux-continuation-evidence/addon-label-red.log).
- [Import startup timeout red test](ux-continuation-evidence/import-startup-red.log).
- [Two restoration failure regressions before their fixes](ux-continuation-evidence/browse-restoration-red.log).
- [Saved-import cleanup retention regression before the ordering fix](ux-continuation-evidence/import-removal-red-eof-green.log). The same run passed the restored EOF fix.
- [EOF sensitivity check](ux-continuation-evidence/eof-old-behavior-red.log). Temporarily returning the ended position made the targeted test fail; the original implementation was restored before further builds.

Independent reviews caught the stale catalog selector, failed metadata restoration dead-end, old restoration overtaking newer navigation, and lost import cleanup retry after reopening. Device tests then exposed focus requests before lazy/dialog controls attached and a seek-watchdog clock mismatch. The fixes received [scoped review](ux-continuation-evidence/device-fixes-review.md).

The first three Android batches remain recorded as failed. They also exposed test-only issues with uncomposed lazy rows, touch activation of TV buttons, an oversized layout fixture and a 10ms polling interval that prevented Espresso from idling. The corrected tests retain their behavior, visibility, focus and selection assertions. [First batch](ux-continuation-evidence/ui-first-results.json), [second batch](ux-continuation-evidence/ui-second-results.json), [third batch](ux-continuation-evidence/ui-third-results.json). The third batch passed every class except one TV Back assertion that raced the phone emulator's input-method dismissal. Its [input log](ux-continuation-evidence/ui-third-ime.txt) records Back going to the keyboard. The test now waits for the focused dialog window to report the keyboard hidden, then sends exactly one Back.

## Reproduction

Build with the emulator stopped, using the pinned prerequisites described in [building.md](../building.md):

```sh
scripts/android-build.sh gradle \
  :app:testDebugUnitTest :core-bridge:testDebugUnitTest :playback:testDebugUnitTest \
  :app:assembleDebug :app:assembleDebugAndroidTest \
  -x :core-bridge:buildNative -x :playback:buildTorrentJni \
  --max-workers=1 -Dorg.gradle.jvmargs=-Xmx768m
```

The exclusions reuse native outputs that this continuation rebuilt from source. A fresh checkout must build those outputs first. On the disposable emulator, start `fixtures/server.py` on port 18765, reverse that port and install the app plus test APKs. Run each class from the final results separately, stopping the target process between classes:

```sh
adb -s emulator-5580 shell am force-stop app.kleer
adb -s emulator-5580 shell am instrument -w -r \
  -e fixtureBase http://127.0.0.1:18765 \
  -e class app.kleer.addons.AddonManagementTest \
  app.kleer.test/androidx.test.runner.AndroidJUnitRunner
```

For LibraryUndoRestartTest, use fresh disposable app data, supply `-e undoPhase seed -e undoRun UNIQUE_TOKEN`, force-stop the app and prove process exit, then run `-e undoPhase resume` with the same token and preserved data. The test checks process identity itself. Manual task restoration uses `am kill` after backgrounding, preserving the task, rather than force-stop.

## Environment and limits

This run uses an x86_64 Linux host. The old checkout's ignored binaries and toolchains were absent. Java 17, API 35, NDK r27c, Rust 1.85.1 and Gradle 8.9 were provisioned under `.toolchains`, with existing host SDK executables linked into that directory. All three core native ABIs are rebuilt from the pinned repository sources. Gradle runs are serialized; the Android emulator is stopped during builds.

The disposable runtime is an API 36 x86_64 emulator using KVM and software graphics. This differs from the previous API 34 ARM64 virtual runtime. Emulator results do not establish physical Google TV input, hardware decoding, physical display sleep, TalkBack speech, live configured Comet acceptance, or PiP dismissal behavior. The metadata timeout bounds cooperative waits; native session release retains its cancellation-safety rules.

The test packages, reverse mapping and temporary device XML were removed. The disposable emulator and fixture server are stopped. [Cleanup record](ux-continuation-evidence/cleanup.json).
