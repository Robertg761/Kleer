# Google TV polish and performance review

Review date: 2026-10-11. Source: `188586fc7478740b5bab439a90d1920c1da2613f`.

This is the pre-fix review. The subsequent [TV polish fixes and verification](google-tv-polish-fixes.md) records implementation, 64 passing physical-device checks, independent source and UI reviews, final optimized measurements, motion inspection, passing live Addons acceptance and completed cleanup. It links the current APKs; the optimized release remains installed on Home, while the artifacts below remain the original comparison builds.

The [58 passing physical-device test invocations and manual playback checks](google-tv-streamer.md) establish the covered behavior. This follow-up reproduced a catalog focus-traversal defect and found visual and layout improvements despite those passing checks. The optimized build performed substantially better than the debug build in the measured navigation sequences. No application implementation changed during this review.

## Recommended improvements

| Priority | Finding | Evidence and next change |
| --- | --- | --- |
| Medium, first fix | Down can move sideways within a catalog row. | Both the independent pass and root reproduction moved from Unabomber to The Love Hypothesis in the same movie row; another Down reached the series row. Give cards consistent focus bounds and verify cross-row movement with mixed title lengths. |
| Medium | Focused buttons have detached corner outlines and weak distinction from selected controls. | Fresh captures show the geometry mismatch on Home, Explore title, Back and Choose a source. Align the button fill, border and focus scale around one shape, and distinguish current focus from a selected or primary button's mint fill. |
| Medium | The first focused catalog card loses its left outline at the row boundary. | A fresh independent capture shows the scaled card clipped against the left edge of the catalog row. Reserve room for the focus scale at row boundaries. |
| Medium | The primary detail action starts below the viewport. | On entry, Back, a large backdrop and a poster occupy the screen. One D-pad Down correctly scrolls Choose a source into view. Give TV details a layout with metadata and actions beside the artwork so the next step is visible immediately. |
| Low | Page transitions are inconsistent. | Root sections use a 180ms crossfade; details, sources and player use direct pane replacement. Add a restrained, consistent transition for browse/details/sources while preserving focus and scroll restoration. Handle the video surface separately. This is a design recommendation, not a measured animation failure. |
| Optional | Home's hero leaves little catalog content visible initially. | The large hero pushes the first poster row mostly below the fold. A shorter TV hero would expose more browsing content. |

The focus geometry mismatch is supported by [Theme.kt](../../app/src/main/java/app/kleer/ui/Theme.kt): the external outline uses a 12dp rounded rectangle, while the TV Material button retains its default capsule shape and uses a 1.03 focus scale. The cached TV Material 1.0.0 implementation confirms that default shape. The phone branch explicitly supplies the matching shape. Use one coordinated TV focus treatment, then verify selected, primary and ordinary buttons together.

The detail layout in [DetailScreens.kt](../../app/src/main/java/app/kleer/browse/DetailScreens.kt) places a 240dp backdrop and a 270dp poster row before the actions. The current TV viewport is 540dp high. This is an action-discovery issue, not an unreachable action or failed scroll.

The catalog-edge clipping is consistent with [BrowseScreens.kt](../../app/src/main/java/app/kleer/browse/BrowseScreens.kt): `CatalogShelf` uses a `LazyRow` without content padding, while `MediaCard` scales to 1.035 around its center. The capture confirms the clipped outline; this source relationship identifies a likely place to fix it, without claiming a tested patch.

The same file lets a title occupy one or two lines without reserving equal height. Before the unexpected Down movement, Unabomber's focused bounds ended at y=982 while its taller neighbor ended at y=1020. That gives spatial focus search a plausible downward candidate within the same row. Equal-height title slots and focus bounds are the first change to test; adding focus grouping alone is not a demonstrated fix.

The transition distinction is visible in [PhoneShell.kt](../../app/src/main/java/app/kleer/ui/PhoneShell.kt). Static screenshots establish layout, not how smooth an animation looks in motion.

### Fresh visual evidence

- [Home with focus](google-tv-polish-evidence/01-current.png).
- [Explore title with focus](google-tv-polish-evidence/02-hero-focus.png).
- [Details on entry](google-tv-polish-evidence/03-details-entry-stable.png).
- [Details after one D-pad Down](google-tv-polish-evidence/04-details-primary-action.png).
- [Clipped catalog-card outline in the independent pass](google-tv-polish-evidence/claude-row-edge.png).
- Root row-navigation reproduction: [before Down](google-tv-polish-evidence/root-repro/13-first-card.png), [after Down](google-tv-polish-evidence/root-repro/14-down-from-first-card.png), [after another Down](google-tv-polish-evidence/root-repro/15-next-down.png), [step record](google-tv-polish-evidence/root-repro/steps.json).

These are screenshots from the physical device. They show the same detached focus corners on multiple controls, and confirm that the detail action becomes fully visible when focused. They do not establish how those pixels look from the user's seating position.

## Performance comparison

The device is a Google TV Streamer running Android 14/API 34 with a 60Hz display. Its physical output is 3840×2160, but the existing application display override is 1920×1080 at density 320. Tests preserved that configuration and animation scales of 1.0.

| Scenario | Debug | Optimized release |
| --- | --- | --- |
| Cold first Activity draw, three runs | 2526 / 2497 / 2500ms; median 2500ms | 433 / 428 / 408ms; median 428ms |
| Warm Home rail focus, first observation | 198/461 janky frames, 42.95% | 9/696, 1.29% |
| Warm Home rail focus, repeat | 152/567, 26.81% | 6/669, 0.90% |
| Warm root-section navigation | 72/800, 9.00% | 20/837, 2.39% |
| Rail frame-time P95, repeat | 85ms | 34ms |
| Section frame-time P95 / P99 | 81 / 300ms | 27 / 69ms |

These are Android's modern `gfxinfo` janky-frame counts and reported frame-time percentiles. They are not measured input latency or average FPS. The two debug rail samples varied considerably. This is evidence of debug overhead on this device, not a before/after performance gain from new code.

The existing release configuration enables optimization and shrinking. A local ignored [Gradle init script](google-tv-polish-evidence/release-signing.gradle) signed the release APK with the existing development key so `adb install -r` could preserve app data. [Installed package flags](google-tv-polish-evidence/release-installed-package.txt) confirm that the release was not debuggable. [Its installed checksum](google-tv-polish-evidence/release-installed-sha256.txt) matches the built APK.

| Artifact | SHA-256 |
| --- | --- |
| Original debug APK | `44fa4891c26429ee454a7d874db71e307e3480920a8784a349d6dc18ed73d4ac` |
| Temporary optimized release APK | `7af3249e870871d950cf1c8e1a1ebcfcc57c61ec0f743899d1adb7df8c5f7346` |

The original debug APK was restored after the comparison. The optimized artifact received these navigation measurements, not the complete earlier instrumentation and playback batch.

### Method and limits

Cold starts used `am force-stop`, a 1.5-second settling interval, and `am start -W`, followed by a foreground check and time for content to load. All six accepted launches report COLD. `TotalTime` measures first Activity draw, not catalog readiness. An earlier launch that returned UNKNOWN and no TotalTime was excluded.

Rail measurements started on Home with Home focused. Each sample injected three cycles of four Down and four Up presses, 24 keys total. The initial debug observation followed exploratory navigation without a dedicated warmup. The debug repeat and release sequence used an eight-key focus warmup, so preparation differed from that initial observation. No Center presses occurred, so this measures focus movement rather than section changes. Section measurements started on Search and, after one warmup cycle, used three cycles through Library, Settings, Home and Search, 36 keys total. Start and end UI captures confirmed the expected selected screen and focused control. The captures do not independently establish every intermediate frame.

Each measured key was followed by a 350ms host pause. Blocking ADB commands add variable overhead, so input cadence was not exactly equal between builds. Each measurement reset `gfxinfo` first and captured the complete aggregate summary after the sequence. Screenshots and hierarchy dumps ran outside the measurement windows. No screen recorder ran during these measurements.

The few samples, fixed debug-then-release ordering and uncontrolled ART compilation/cache state make this an exploratory comparison, not a formal regression benchmark. Both post-navigation thermal readings reported status 0 and cooling-device values 0, with SoC temperature around 38°C. No throttling was observed in those snapshots. Release memory was approximately 112MiB PSS after navigation; one snapshot cannot establish a leak or its absence.

Raw frame tables retain only the latest 120 frames, while the aggregate windows contain more frames. Their header also swaps the apparent frame-start and interval labels. GPU histograms include overflow values at 4950ms, so GPU percentiles are excluded. Do not derive input latency or FPS from those fields.

[Android's performance guidance](https://developer.android.com/topic/performance/measuring-performance) recommends measuring release-like builds. The next performance work should use repeatable release navigation measurements and traces of remaining stalls. Whole-player-state collection and image-request creation are candidates to inspect, not established bottlenecks. Adding more animation before tracing a reproduced slow path would not address its cause.

### Measurement records

- [Combined experiment record](google-tv-polish-evidence/experiment.json).
- Cold launches: [debug](google-tv-polish-evidence/debug-startup.json), [release](google-tv-polish-evidence/release-startup.json).
- Rail: [debug first](google-tv-polish-evidence/warm-rail-focus.json), [debug repeat](google-tv-polish-evidence/debug-warm-rail-repeat.json), [release first](google-tv-polish-evidence/release-warm-rail-first.json), [release repeat](google-tv-polish-evidence/release-warm-rail-second.json).
- Sections: [debug](google-tv-polish-evidence/debug-warm-sections.json), [release](google-tv-polish-evidence/release-warm-sections.json).
- Raw summaries: [debug rail](google-tv-polish-evidence/debug-warm-rail-repeat-gfxinfo.txt), [release rail](google-tv-polish-evidence/release-warm-rail-second-gfxinfo.txt), [debug sections](google-tv-polish-evidence/debug-warm-sections-gfxinfo.txt), [release sections](google-tv-polish-evidence/release-warm-sections-gfxinfo.txt).
- Thermal snapshots: [debug](google-tv-polish-evidence/debug-after-thermal.txt), [release](google-tv-polish-evidence/release-after-thermal.txt).
- Harness records: [measurement helper](google-tv-polish-evidence/measure.py), [release sequence](google-tv-polish-evidence/release-check.py), [capture helper](google-tv-polish-evidence/capture.py). These preserve the commands used; the hard-coded serial belongs to this run.

## Independent UI review

Claude Code ran with `claude-opus-5-5` at the user's request and completed its independent physical-device pass on the restored debug APK. The actual assistant model identifier and successful completion are retained in the [run record](google-tv-polish-evidence/claude-run.json). It had exclusive ADB access during its pass.

Its [unedited review](google-tv-polish-evidence/opus-review/report.md) records 27 checks covering rail navigation, horizontal and vertical catalog traversal, row ends, details and return focus, Search, Library, Settings, and the Addons return path. These are manual-style injected-input checks, not another 27 instrumentation tests. The archive contains all UI XML dumps and selected screenshots; the complete raw captures remain in `.toolchains/tv-performance-2026-10-11/claude-review/`.

The reviewer reproduced successful restoration to the same catalog card and horizontal position, and restoration to Explore title after both detail Back paths. Root independently reproduced the unexpected sideways Down movement using valid `KEYCODE_DPAD_DOWN` events after a fresh launch. That issue was not covered by the earlier selected test batch.

The review's eleven numbered items are not eleven confirmed correctness defects. Returning to Home before exiting on Back, restoring the selected rail item on Left, and returning focus to Manage addons are navigation-policy recommendations. Focusing a disabled TV button is allowed behavior, though it is an awkward first destination when entering Search. The matching mint fills are observed; no mistaken activation or action occurred. Blank catalog headings deserve a fallback, while repeated provider-supplied names are a labeling choice.

Two source explanations in the unedited report need correction. Recent-search history is held in the current `BrowseUiState`; only the current query is saved through `SavedStateHandle`. Also, the outer Home and detail lists already have content padding. The confirmed first-card clipping concerns insufficient clearance for its scaled drawing at a nested row boundary.

The review also recorded [one debug catalog-scrolling window](google-tv-polish-evidence/opus-review/gfx-catalog-scroll.json), with 63/448 janky frames, 14.06%. Its helper checked the foreground through `dumpsys activity` before every key, adding device work. This differs from the rail and section scenarios above and is not a matched release comparison. Release catalog-scrolling performance was not measured in this pre-fix review.

### Search input qualification

Root reproduced the Search behavior reported by Opus: Right from the rail focuses the disabled Search button; Up enters the empty field and opens the keyboard. After Back hides the keyboard, injected arrow keys retain field focus. Root then injected Tab, which immediately moved focus out of the field. It is therefore incorrect to say exiting the app is the only way out under keyboard input. [Before Tab](google-tv-polish-evidence/root-repro/08-after-up.png), [after Tab](google-tv-polish-evidence/root-repro/09-keyboard-tab.png), [full step record](google-tv-polish-evidence/root-repro/steps.json).

This does not establish a physical-remote trap. The app's Compose Foundation 1.7.6 bytecode intercepts D-pad keys for focus movement only for nonvirtual devices supporting the D-pad source. Default ADB key events use a virtual keyboard. The public [Compose input change](https://android.googlesource.com/platform/frameworks/support/+/2dc594866d05006ae4c50cb2951e72e919f7ab52%5E%21/) and [Android input command implementation](https://android.googlesource.com/platform/frameworks/base/+/80c54abf5a10/services/core/java/com/android/server/input/InputShellCommand.java) document this distinction. [Local dependency identity](google-tv-polish-evidence/compose-input-verification.json), [verified bytecode](google-tv-polish-evidence/compose-text-field-dpad-bytecode.txt).

Keep physical-remote text-field behavior open for a handset check; do not prioritize a speculative app fix based on the virtual-key result. The initial invalid key names in the independent helper were corrected and those attempts excluded from the findings.

## Scope and cleanup

This follow-up preserves application data and TV settings. It does not clear the app, install addons, change library contents or play commercial media. The prior generated-video playback evidence remains separate. No claims are made for native 4K UI rendering, 4K/HDR playback, human-heard audio, physical handset input, TalkBack speech or a live configured Comet journey.

At the end of this pre-fix review and its root reproductions, the original debug APK was restored and Kleer was open on Home. The temporary device XML files were removed. This historical state is superseded by the [later polish validation](google-tv-polish-fixes.md). [APK restoration](google-tv-polish-evidence/restored-debug.json), [final Home](google-tv-polish-evidence/root-repro/16-final-home.png), [final state verification](google-tv-polish-evidence/final-state.json).
