# Frontend audit fixes and cinematic refresh

Implemented in the existing checkout on 2026-10-10, against baseline `72f46eede01b8689bbf4542410d8388308213496`. The user approved a modern charcoal-and-mint direction with cinematic artwork, clear controls, convenient navigation, and smooth transitions.

The refresh includes an artwork-led Home spotlight, Continue Watching progress, restrained secondary actions, phone bottom navigation and a compact landscape rail, library filters, responsive library/detail actions, and short destination/artwork/focus transitions. Large-text phone navigation uses two rows so destination names remain readable. Search dismisses the keyboard on submission and has a Clear action. The player keeps its full viewport, overlays scrollable controls, supports hide/reveal and immersive display, and keeps controls visible for keyboard, TV, and accessibility use. External pause/stop, playback failure, and completion reveal controls.

## Audit remediation

| Audit finding | Implementation and evidence |
| --- | --- |
| 1. Cached Home/details/sources disappear | Preserve matching snapshots and explicitly reconcile the current source after commands. Cached-state JVM regressions pass; repeated Home navigation was also checked on-device. |
| 2. Async video attachment race | The controller retains the mounted PlayerView through startup and source replacement, with identity-aware detach. Five real Media3 attachment tests pass. |
| 3. Landscape controls consume video | Full-size video with bounded controls over it. The old APK fails the actual viewport regression; the updated layout passes at 640×288 dp. |
| 4. Unreadable player text | Explicit shared foreground colors and both Material content-color providers. Inspected on the real Android UI. |
| 5. Idle display sleeps | Visible active PlayerView owns keepScreenOn and clears it on release/inactive state. The old APK fails the flag test and the new one passes. |
| 6. Watched history suppresses episode resume | Watched history uses the native cumulative count; current unfinished progress uses canResume independently. Core projection and selection regressions pass. |
| 7. Imports routed into addon metadata | Private imported IDs reopen through the registry-backed import controller. Registry lookup, failure, and cancellation tests pass. |
| 8. Failed addon preview loses input | The draft remains editable and retryable in memory. Invalid/network failures have unit coverage. Failed install confirmation also preserves the reviewed preview and draft for retry. |
| 9. Addon flow lost on recreation | The controller is Activity-owned through ViewModel. Actual portrait-to-landscape recreation retained the masked draft and review/install action; before/after XML is saved. |
| 10. QR Close clipped | Reserve an unweighted Close action; scroll the QR content independently. Android constrained-height dismissal test passes. |
| 11. Notification cannot reopen player | Session activity intent targets the current player. The active media-session dump includes its PendingIntent; tapping the system media card returned to MainActivity/player. A fresh Activity with no browse identity has a safe Home exit. |
| 12. Ambiguous imported file names | Retain sanitized relative paths instead of basenames. Duplicate basename and unsafe-label tests pass. |
| 13. Persistence warnings unannounced | Shared warning container exposes a polite live region; the integration test checks that semantic and retry/recovery behavior. |
| 14. Seek endpoints mismatch | Gesture input and drawing share the same rounded 12 dp inset. Both exact endpoint and outer-padding clamp tests pass. |
| 15. Missing heading navigation | Shared CinemaText and addon headings now expose heading semantics. Actual TalkBack traversal is not claimed. |

Additional review caught and fixed focus requests before overlay attachment, hidden recovery controls, an incorrect title during imported playback, and notification return without the former browse model. Visual inspection at 200% text size found clipped navigation labels, leading to the adaptive layout and explicit text-overflow regression tests.

## Verification

- **JVM:** 299 tests executed successfully: app 83, playback 199, core bridge 17. Another 18 core bridge tests were skipped by their existing native-host prerequisites. [Suite counts and timestamps](frontend-polish-evidence/jvm-results.json).
- **Android:** 33 distinct targeted checks passed on the disposable API 34 ARM64 runtime. Includes phone/TV browse, source origins, player input, real Media3 view attachment, player viewport/screen-awake/recovery, QR dismissal, persistence semantics, and responsive navigation.
- **Build:** Debug app and instrumentation APKs build successfully with one Gradle worker and a 768 MiB JVM heap. Native rebuild tasks were excluded; unchanged native outputs were reused. [Final UI build](frontend-polish-evidence/final-ui-build.log), [JVM/build run](frontend-polish-evidence/final-build.log).
- **Review:** Focused independent source review followed by root review and `git diff --check`.
- **Visual/manual:** Home, Home reselection, Details, Library, landscape player, addon recreation, notification return, and large-text layouts. The media notification pause and body return were exercised on Android.

Key device logs: [player layout](frontend-polish-evidence/player-layout-green.txt), [input and accessibility](frontend-polish-evidence/input-accessibility-green.txt), [browse and layout](frontend-polish-evidence/browse-layout-final.txt), [real attachment](frontend-polish-evidence/video-attachment-green.txt), [final responsive checks](frontend-polish-evidence/responsive-final.txt).

The original player APK fails both new viewport/screen-awake checks: [baseline failure evidence](frontend-polish-evidence/player-layout-red.txt). During development, instrumentation also exposed an overlay focus-order error, which was corrected. Subsequent input failures were traced to Android's first-use fullscreen tutorial taking window focus. The tutorial was acknowledged in the disposable test environment before rerunning; [system-window evidence](frontend-polish-evidence/fullscreen-system-prompt-focus.txt). Product focus-loss protection remains enabled. The navigation check was also corrected after measurement showed a 128 px paragraph allocation around a 72 px rendered label: it now checks visible line bounds, complete text, and ellipsis instead of treating unused paragraph width as clipped glyphs. The diagnostic and earlier attempts are retained.

## Preview

![Home](frontend-polish-evidence/final-home-portrait.png)

![Library](frontend-polish-evidence/final-library.png)

![Large-text navigation](frontend-polish-evidence/final-large-text.png)

![Landscape player controls](frontend-polish-evidence/final-player-landscape.png)

## Artifact and boundaries

The development APK is exported to `dist/kleer-frontend-polish-debug.apk`, with its SHA-256 and source inventory alongside it. It is a debug build, not a store release. No commits, publishing, new accounts, casting service, or download backend were introduced.

The software-rendered runtime still displays black video while fixture playback time advances. Its real Media3 attachment checks pass; this does not establish hardware video rendering. Physical phone/Google TV decoding, HDR, actual remote hardware, TalkBack announcements, API 35 edge-to-edge behavior, live configured Comet/debrid playback, and frame-time profiling remain unverified. The imported Home route and watched-state edge cases have boundary regression tests; a fresh end-to-end torrent resume journey was not run here.

After the resource constraint, work used one helper at a time, no helper builds, serialized single-worker Gradle, and runtime shutdown between build/test cycles. The disposable VM required its missing Binder module after a guest kernel update. Its repair was confined to the guest. Temporary app/test packages, display/font overrides, test notification setup, fixture reverse port/server, and the VM are cleaned up after validation.
