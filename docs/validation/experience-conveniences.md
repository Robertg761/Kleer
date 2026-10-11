# Everyday watching refinements

This pass extends the approved charcoal-and-mint refresh with conveniences supported by the existing native Android architecture. Work remains in the existing checkout, with one helper at a time, no helper builds, and serialized single-worker builds. Android runtime and Gradle are not run together.

## Changes

- Home puts Continue Watching first. Resume refreshes metadata and sources, then reuses the last explicitly chosen provider when it has a supported source. The preference stores only an opaque provider identity. Missing, failed, or slow sources recover to manual selection. Navigation cancels pending preparation and results are consumed once.
- Series show season/episode labels and an explicit Next episode action. Ordering excludes specials and future releases; no per-episode watched history is invented. Start over preserves zero position through manual fallback.
- Library removal can be undone. Removal and restoration are serialized so a fast Undo cannot reach the core first. Remove from Continue Watching uses the native rewind command and retains library membership; active progress is stopped and acknowledged first.
- Search has session-only recent queries, a Clear action, type filters, and optional catalog controls. Artwork has a visible fallback and catalogs have static loading placeholders.
- Everyday playback controls stay on the video. Playback settings and Audio & subtitles open separate, rounded, scrollable menus with focus restoration and a fixed Close/Back footer. Settings include a cancellable sleep timer and a phone touch lock with a visible unlock action.
- Audio/subtitle languages and caption size/appearance persist through the existing preference store. Manual track selection survives unrelated speed or picture changes. Explicit Automatic actions clear the corresponding override. Late external subtitles remain selectable without unexpectedly reloading playback.
- Supported phones offer manual picture in picture with system transport controls and no application overlays in the miniature video.
- Resuming an already-created, buffering player preserves its buffering state instead of incorrectly returning to source resolution.

## Verification

The final [build](experience-conveniences-evidence/release-build.log) succeeded. [JVM results](experience-conveniences-evidence/jvm-results.json) contain **334 passing tests**: 105 app, 207 playback, and 22 core bridge, plus 18 existing native-host prerequisite skips. The Undo regression deliberately delays removal and verifies that restoration waits for it.

**55 distinct Android checks passed across batches**, with an unresolved combined-run timeout detailed below. The [result inventory](experience-conveniences-evidence/android-results.json) records individual passing test identities.

| Check | Result | Evidence |
| --- | --- | --- |
| Native resume, start-over, clear-progress, browse and source selection | 4 passed | [Native journey log](experience-conveniences-evidence/release-browse-android.txt) |
| Real Media3 language/track selection, captions, controls, view attachment and preparation | 23 passed | [Media3 log](experience-conveniences-evidence/release-media3-android.txt) |
| Full player/input/layout/preference/navigation/recovery UI batch | 27 passed, 1 recovery timeout | [Full UI log](experience-conveniences-evidence/release-ui-android.txt) |
| Recovery check alone | Passed | [Isolated log](experience-conveniences-evidence/persistence-release-isolated.txt) |
| Input checks followed by recovery | 16 passed | [Input group log](experience-conveniences-evidence/persistence-after-input.txt) |
| Layout/preferences followed by recovery | 9 passed | [Layout group log](experience-conveniences-evidence/persistence-after-layout.txt) |
| Navigation followed by recovery | 3 passed | [Navigation group log](experience-conveniences-evidence/persistence-after-navigation.txt) |

The full UI batch times out waiting for the profile-storage warning to disappear after the fake core reports that its errors cleared. Waiting for the actual Compose node to disappear, instead of asserting immediately after core acknowledgement, did **not** resolve this combined-run failure. The same test passes alone and after each preceding class group. Read-only review found no demonstrated production-state defect or specific contaminating test. This remains an unresolved test-stability limitation; these results do not establish that the full UI suite is consistently green.

Two browse checks initially assumed a catalog card was already composed below the hero on a 640×360 screen. The same checks passed at 1280×720; the test now scrolls the outer catalog into view before selecting it. No product layout was changed for this test assumption.

Real subtitle selection checks exposed an existing Media3 integration defect: MergingMediaPeriod adds numeric prefixes to format IDs, so exact comparison against addon IDs failed. The fix assigns owned configuration IDs and maps them after removing only numeric merge prefixes. Lookup, selection indicators, and duplicate filtering share the mapping. Real tests assert both exported selection and the underlying selected text track/override, not merely successful media reload.

The earlier [frontend audit and cinematic refresh](frontend-polish.md) remains part of this checkout.

## Manual review

The final APK was installed in the disposable API 34 ARM64 Android runtime. At 420×840 and normal font size, manual checks confirmed artwork loading, readable navigation, library removal followed by Undo restoring the saved title, and recent searches appearing after a query is cleared. The rounded player menu keeps its Close footer visible; tapping it returns to the player. Compact 640×360 dismissal, focus restoration, and navigation/font-size coverage are exercised by the instrumented tests.

- [Home](experience-conveniences-evidence/final-home.png), [title details](experience-conveniences-evidence/final-details.png), and [recent searches](experience-conveniences-evidence/final-recent-search.png).
- [Removed library entry with Undo](experience-conveniences-evidence/final-library-removed.png) and [restored entry](experience-conveniences-evidence/final-library-restored.png).
- [Final player settings menu](experience-conveniences-evidence/final-player-settings.png).

Picture-in-picture entry, Android system controls, and expansion back to the player were observed during this pass: [pinned activity state](experience-conveniences-evidence/pip-activity.txt), [system controls](experience-conveniences-evidence/pip-system-controls.png), and [return to player](experience-conveniences-evidence/pip-return.png). Attempts to exercise system dismissal did not reliably dismiss the pinned activity, so dismiss-to-pause is **not** claimed as manually verified.

## Development artifact

[Kleer experience debug APK](../../dist/kleer-experience-debug.apk) — 158,034,555 bytes, signed with the Android development certificate; this is a development build, not a production release.

SHA-256: `198fedf611cb479d74b32d40b3d18229683ada49025f5d02b1dd3bae418e8fd4`.

The [provenance record](../../dist/kleer-experience-debug.provenance.json) identifies the base commit, dirty checkout, resource limits, and verification boundaries. All 167 captured source files match the final build input. All 12 packaged native libraries match the previously audited APK byte-for-byte; unchanged native tasks were excluded from the build. APK v2 signature verification, native library inspection, bundled notice checks, and `git diff --check` passed. The previous frontend-polish APK remains available separately.

## Boundaries

Recent searches are deliberately held only in session memory. Next episode is explicit; autoplay and intro skipping remain deferred. An external subtitle discovered after preparation still requires explicit selection, avoiding an unsolicited playback reload.

The visible video surface remained black and buffering at position zero in this software runtime, even though the controlled fixture media was requested. Installing the previous frontend-polish APK and opening the same source reproduced that state: [baseline capture](experience-conveniences-evidence/baseline-video-after-wait.png) and [final capture](experience-conveniences-evidence/final-player-portrait.png). This comparison does not identify the cause or prove physical-device playback. Passing Media3 integration tests is not evidence of visible full-player rendering here.

Physical phone/TV decoding, HDR, actual remote hardware, TalkBack announcements, and frame-time profiling still require device verification. No measured claim about animation smoothness is made.

## Cleanup

The disposable runtime's display size/density, font scale, and immersive confirmation setting were restored. The fixture port reverse and all three test/app packages were removed. The Android VM and this task's fixture server are stopped; [cleanup output](experience-conveniences-evidence/cleanup.txt) records the restored settings. No user browser or unrelated process was stopped.
