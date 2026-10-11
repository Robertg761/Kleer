# Kleer frontend audit

Kleer's native Android frontend has 15 actionable findings: 3 high priority, 10 medium priority, and 2 lower priority. The highest priorities are cached navigation that clears usable content, a race attaching the video view, and landscape layouts that leave no space for video. These should precede visual polish or additional features.

This audit reviewed the current Compose app, browse/core state boundary, playback integration, addon installation, imports, accessibility semantics, and related tests. No application source was changed.

**Evidence and scope**

- Revision: `72f46eede01b8689bbf4542410d8388308213496`.
- Fresh installation of `dist/kleer-playback-development-debug.apk` on the local Redroid API 34 ARM64 runtime. All 116 files in its source inventory matched the current workspace; the APK SHA-256 was `92f035129caf014ccdc65112b093bacae3ab73e0d1fcee8b4110dc9d7b54e332`.
- Current-run screenshots and UI hierarchies at 960×540, 640×360, and 540×960, all at 160 dpi; Settings and Imports also inspected at 360×800 with font scale 2.0. Changes to display settings were restored afterward.
- The local fixture catalog and stream addon exercised installation, search, details, source selection, and direct playback without private credentials. Live default providers were also visible; their individual availability failures are not counted as Kleer defects.
- Existing JVM suites were executed afresh: **71 app tests and 199 playback tests passed**, with zero failures, errors, or skips. [Results](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/jvm-results.json) and [run log](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/jvm-test-run.log). Native rebuild tasks were excluded; this was not a new native-build verification.

**Prioritized findings**

**1. P1 — Selecting Home again can leave it permanently loading.** Reproduced on the installed app: Home initially displayed Cinemeta titles; tapping Home cleared all shelves and showed “Loading catalogs…” with installation advice. [BrowseViewModel.kt:41](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/browse/BrowseViewModel.kt:41) clears content before dispatching a load, but [CoreFacade.kt:55](/home/robert/Projects/Kleer/core-bridge/src/main/java/app/kleer/core/CoreFacade.kt:55) suppresses identical snapshots. A cached native result therefore need not produce the emission required to restore the screen. The same clearing pattern exists for details and sources. Preserve matching cached content or reconcile from the current source snapshot instead of waiting exclusively for a new emission. Verify repeated Home selection and reopening the same title/episode through the actual shell. Evidence: screenshots 01–02; the analogous details/source cases are source-traced.

**2. P1 — The video view can miss attachment when playback initialization suspends.** Source and compiled dependency inspection confirm the race at [PlayerScreens.kt:105](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/player/PlayerScreens.kt:105). The AndroidView update callback is remembered by controller identity and observes no attachment state. If it runs before asynchronous engine creation, [PlaybackController.kt:394](/home/robert/Projects/Kleer/playback/src/main/java/app/kleer/playback/PlaybackController.kt:394) drops the attachment because the engine is null. Engine creation does not retain or reattach that view. Playback can advance with no connected video output. Retain the view until an engine is available and rebind it on engine replacement, or expose observable attachment state. Verify with a deliberately gated startup and a real PlayerView. Black video was observed while time advanced, but it persisted after recreation on this software-rendered runtime; that symptom alone does not isolate the race from runtime graphics limitations.

**3. P1 — Controls consume the entire video area on a landscape phone.** Reproduced at 640×360 mdpi: only controls remain visible. The unweighted, permanently visible controls can take 300 dp before the weighted AndroidView receives remaining space at [PlayerScreens.kt:103](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/player/PlayerScreens.kt:103). After system insets, the tested screen had only 288 dp of content height. There is no fullscreen/hide-controls path. Use a video-first layout with an overlay or collapsible controls and preserve a usable viewport under height constraints. Verify landscape, system bars, subtitles, and large fonts. Evidence: screenshots 11–13.

**4. P2 — Player time, status, and track headings render black on a dark background.** Reproduced in screenshots 11–13. [PlayerText at PlayerScreens.kt:214](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/player/PlayerScreens.kt:214) supplies no text color. [KleerTheme at Theme.kt:21](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/ui/Theme.kt:21) provides a dark scheme without a Surface/content-color provider; the shell only paints a background. The pinned phone and TV Material3 content-color defaults are black. The time readout and Audio/Subtitles headings become nearly invisible; failure/status text uses the same helper. Supply a suitable foreground or matching phone/TV Surface. Also check TV dialogs: the phone Surface there does not provide the separate TV content-color local.

**5. P2 — Visible playback does not keep the display awake.** No `keepScreenOn` or `FLAG_KEEP_SCREEN_ON` handling exists in the app/player; the current-run [window dump](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/player-window.txt) also lacks the flag during active playback. [PlayerScreens.kt:105](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/player/PlayerScreens.kt:105) creates PlayerView without this behavior, and the pinned PlayerView does not supply it. A viewer who stops interacting remains subject to the normal idle timeout. Scope display-awake ownership to visible active playback and release it appropriately. Android documents this mechanism in [Keep the screen on](https://developer.android.com/develop/background-work/background-tasks/awake/screen-on). Physical timeout and TV ambient behavior were not tested.

**6. P2 — Watched-state projection breaks subsequent episode resume and Mark unwatched.** [CoreProjection.kt:79](/home/robert/Projects/Kleer/core-bridge/src/main/java/app/kleer/core/CoreProjection.kt:79) combines `flaggedWatched` and cumulative `timesWatched` into one `watched` property. After an episode completes, native playback increments the cumulative count; switching episodes resets only the per-video flag. [BrowseViewModel.kt:97](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/browse/BrowseViewModel.kt:97) then excludes the later episode's saved position, so it starts at zero and loses Continue watching/Resume eligibility. Conversely, native Mark unwatched resets the cumulative count but leaves the playback flag, keeping an automatically completed item visibly watched. Separate title-level history from current-episode completion and resume eligibility. Verify both complete-A/partly-watch-B/resume-B and automatic-completion/Mark-unwatched journeys. Source-traced through native [player state updates](/home/robert/Projects/Kleer/vendor/stremio-core/src/models/player.rs:531) and [mark_as_watched](/home/robert/Projects/Kleer/vendor/stremio-core/src/types/library/library_item.rs:103); not replayed end to end in this run.

**7. P2 — Imported torrent Continue watching cards use the wrong route.** [BrowseScreens.kt:37](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/browse/BrowseScreens.kt:37) includes imported progress and routes every card into addon metadata. Imported `other`/`kleer-import:` entries instead need the registry-backed import selection path. Partly watching an imported torrent can therefore create a Resume card that opens “Metadata is unavailable.” Route imported entries through the imports controller, retaining their provenance. Verify a partial imported playback followed by Home resume. Source-confirmed; imports with duplicate files and torrent playback were not run in this audit.

**8. P2 — Failed addon previews erase the input needed to correct or retry them.** [AddonScreens.kt:92](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/addons/AddonScreens.kt:92) clears input before parsing. A malformed URL cannot be corrected in place; a network error leaves “try again” beside an empty field and disabled Preview button. The failed fixture deep-link case was reproduced in screenshot 16. Retain the input/request in memory for correction and retry, clearing it when the flow completes or is dismissed. Keep configured credentials out of persistent saved state. Verify both a typed typo and a temporary server failure.

**9. P2 — Activity recreation discards an addon installation in progress.** Reproduced by opening a configured fixture preview at 540×960 and changing to 960×540: its review/install card disappeared, with no input available to reopen it. [PhoneShell.kt:47](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/ui/PhoneShell.kt:47) only remembers the controller; [AddonScreens.kt:102](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/addons/AddonScreens.kt:102) consumes incoming links and cancels preview on disposal. Keep the transient flow in a ViewModel across activity recreation. Verify typed input, loading, and ready-preview states. Evidence: screenshots 14–15.

**10. P2 — The configuration QR dialog loses its Close action in landscape.** At 960×540, the current UI hierarchy contained the title, explanation, and QR, but no Close QR node. [AddonScreens.kt:195](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/addons/AddonScreens.kt:195) places a fixed 300 dp image below two text blocks in a non-scrolling Column, leaving no space for its final button. System Back remains an escape route. Reserve space for a persistent dismissal action and make the remaining content responsive/scrollable. Evidence: [hierarchy 04](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/04-configuration-qr-landscape.xml). FLAG_SECURE blocked screenshot capture, so there is no accepted image for this step; the protection was left intact.

**11. P2 — The playback notification has no return-to-player intent.** [PlaybackService.kt:65](/home/robert/Projects/Kleer/playback/src/main/java/app/kleer/playback/PlaybackService.kt:65) builds the session without `setSessionActivity`. The pinned default notification provider forwards that absent intent to its content action. The current-run [media-session dump](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/media-session.txt) confirms `launchIntent=null` while the session is active and PLAYING. Add an activity intent that restores the current player. Verify notification-body navigation after backgrounding, separately from its media buttons. Notification tapping was not manually exercised.

**12. P2 — Different torrent files can become indistinguishable choices.** [ImportsViewModel.kt:28](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/imports/ImportsViewModel.kt:28) strips all parent directories before presenting a filename. [ImportsScreen.kt:59](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/imports/ImportsScreen.kt:59) displays only that basename. `Disc1/video.mp4` and `Disc2/video.mp4` consequently produce identical options and ambiguous history labels. Preserve a sanitized relative path or disambiguate duplicate basenames with their parent directories. Verify a fixture containing duplicate basenames. Source-confirmed; screenshot 18 covers only the import entry form.

**13. P2 — Late persistence failures have no accessibility announcement.** [PersistenceWarnings.kt:27](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/ui/PersistenceWarnings.kt:27) inserts ordinary text/buttons outside the currently focused content, without a live region or equivalent notification. A screen-reader user may miss that library/addon changes could not be saved. Add a polite live region to the infrequently changing alert and test its announcement without moving focus. Android describes this behavior in its [alert semantics guidance](https://developer.android.com/develop/ui/compose/accessibility/semantics#alerts_and_pop_ups). Missing semantics are source-confirmed; actual TalkBack announcements were not tested.

**14. P3 — Seek gestures and the visible track use different coordinates.** [SeekControl.kt:259](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/player/SeekControl.kt:259) normalizes pointer position over the entire Box, while the painted track is inset by 12 dp per side at line 277. Dragging to a visible endpoint therefore does not seek to that endpoint. A 360 dp-wide control on a two-hour video has approximately four minutes of endpoint error. Share the track geometry between input and drawing, clamp outside it, and verify both visible endpoints. Source-confirmed; the existing gesture test checks an approximate interior position rather than endpoints.

**15. P3 — Visual headings are absent from accessibility navigation.** [Theme.kt:30](/home/robert/Projects/Kleer/app/src/main/java/app/kleer/ui/Theme.kt:30) changes only typography for `heading=true`; AddonText repeats the pattern. Catalog shelves, Episodes, and Settings sections therefore lack heading semantics for assistive navigation. Add `heading()` to these helpers and verify heading traversal in TalkBack. See Android's [heading semantics guidance](https://developer.android.com/develop/ui/compose/accessibility/semantics#headings). Source-confirmed; no full accessibility compliance claim is made.

**Flow coverage and current screenshots**

| Step | Surface and action | Health | Evidence |
| --- | --- | --- | --- |
| 1 | Launch Home, then select Home again | Fails on repeated navigation | 01–02 |
| 2 | Preview and install fixture addons; inspect management | Basic install works; retry and recreation fail | 03, 05, 14–16 |
| 3 | Open addon configuration QR | Close action absent in landscape; screenshot protected | 04 hierarchy |
| 4 | Search installed providers | Results and per-provider errors coexist; no global outage | 06–07 |
| 5 | Open title details | Basic details/actions render; watched/resume defects found in source | 08 |
| 6 | Select a source | Provider identity, errors, and unsupported types remain visible | 09–10 |
| 7 | Play fixture video across display sizes | Severe layout/contrast defects; video rendering acceptance unresolved | 11–13 |
| 8 | Inspect Settings at font scale 2.0 | Text wraps and content scrolls; selected navigation item can sit offscreen | 17 |
| 9 | Open Imports at font scale 2.0 | Entry form and actions remain readable | 18 |

Step 1, first Home load:

![Home with loaded catalog](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/01-home-landscape.png)

Step 1, selecting Home again:

![Home stuck on Loading catalogs after reselection](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/02-home-reselected.png)

Step 2, addon preview and management:

![Fixture catalog preview](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/03-addon-preview.png)

![Installed addon management](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/05-addon-management.png)

Step 2, configured preview before and after activity recreation:

![Configured addon preview before recreation](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/14-addon-before-recreation.png)

![Preview lost after recreation](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/15-addon-after-recreation.png)

Step 2, failed preview with no available retry:

![Addon failure with empty input and disabled Preview](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/16-addon-preview-failure.png)

Step 3 has hierarchy evidence only, because the secure QR surface prevented capture. No blank/protected image is presented as a screenshot of its content.

Step 4, search entry and independent provider results:

![Search entry and catalog choices](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/06-search-landscape.png)

![Working fixture search alongside a provider error](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/07-search-results.png)

Step 5, details:

![Fixture title details](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/08-details.png)

Step 6, source selection:

![Provider errors and unsupported source in source picker](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/09-source-picker.png)

![Fixture direct source available beneath provider errors](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/10-fixture-sources.png)

Step 7, player at 960×540, 640×360, and 540×960:

![Player with black time and track labels](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/11-player-landscape.png)

![Player controls consume the video viewport at 640 by 360](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/12-player-small-landscape.png)

![Portrait player with black text and constrained control panel](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/13-player-portrait.png)

Step 8, large-text Settings:

![Settings at 360 by 800 with font scale 2](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/17-settings-large-text.png)

Step 9, large-text Imports:

![Import entry form at 360 by 800 with font scale 2](/home/robert/Projects/Kleer/docs/audits/2026-10-10-frontend/18-imports-large-text.png)

**Strengths and test gaps**

The shared Cinema controls provide explicit colors, visible focus treatment, and a 48 dp minimum action height. Source selection preserves provider identity and distinguishes unsupported/notice content. Provider errors do not prevent healthy fixture results. The import entry form remained readable with enlarged text. The seek control already exposes progress, disabled state, and a semantic SetProgress action; persistence errors have visible retry paths.

The passing tests do not cover the full experience. Browse tests feed fresh snapshots and compose isolated screens, missing unchanged cached-state behavior through BrowseShell. Playback input tests use fake engines; direct Media3 checks attach views themselves, missing the async engine/view integration. Current UI tests do not establish screenshot contrast, landscape video space, addon rotation, QR dismissal at constrained heights, or TalkBack announcements.

Recommended fix order: resolve findings 1–5 first; correct watched/import resume routing and addon recovery next; then complete notification, import-label, and accessibility fixes. Add focused regressions at the actual failing boundary: shell navigation with unchanged snapshots, gated playback startup with a real view, constrained-height rendering, and activity recreation.

Physical Google TV, actual remote traversal/focus restoration, TalkBack/Switch Access, HDR/hardware decoding, live Comet/debrid playback, API 35 edge-to-edge behavior, process-death restoration, and performance profiling remain unverified. The software-rendered runtime's black video is not proof of a particular rendering root cause. Full accessibility compliance and smoothness cannot be inferred from these screenshots or JVM tests.

The audit installed only temporary fixture state on the disposable runtime. Its app installation and reverse port mapping were removed, font/display overrides restored, the fixture server stopped, and the VM shut down. The only workspace additions are this audit report and its evidence.
