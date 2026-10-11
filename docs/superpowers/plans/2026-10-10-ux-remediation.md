# Kleer UX audit remediation

**Continuation status:** Implementation and selected verification are complete. See the [validation and remaining device/service limits](../../validation/ux-remediation.md). No continuation commit or push was performed. The checkpoint note below records the earlier state.

**2026-10-11 checkpoint:** The user subsequently requested that the current work be pushed to `main`, including unfinished implementation and a handoff. That request supersedes the original no-commit/publication constraint below. See [checkpoint status and remaining work](../../handoffs/2026-10-11-ux-checkpoint.md). At that checkpoint this plan was not completed.

User authorization: “do all that” on the 23-finding audit in docs/audits/2026-10-10-ux-review/audit-data.json. Implement all recommendations within existing phone/TV architecture and charcoal/mint design. Preserve prior working-tree changes; no commit, publication or new provider/service entitlements. Existing flows and audit recommendations are the accepted design.

## Global constraints

- Current checkout contains the approved app and toolchain. Snapshot pre-task sources; make additive scoped changes here.
- Parallel implementation uses disjoint file ownership; root owns cross-domain integration. Builds are serialized using scripts/android-build.sh gradle, --max-workers=1, -Dorg.gradle.jvmargs=-Xmx768m, excluding unchanged :core-bridge:buildNative and :playback:buildTorrentJni. No Gradle while Android VM is running.
- Use regression tests that catch real behavior, and fresh combined verification before claiming success. UI semantics/layout changes need targeted instrumentation. No blanket snapshot or source-text tests.
- No leaks of configured manifest links; aliases stay in existing encrypted addon preferences. Preserve cancellation, source identity and progress semantics.
- Audit uncertainty remains explicit: virtual-device checks do not prove hardware decoding, actual remotes or TalkBack speech.

## Task 1: Browse and metadata state

Own CoreModels.kt, CoreProjection.kt, browse/*.kt except QuickPlayController/EpisodeNavigation unless needed, browse JVM and Android tests, CoreProjection tests. Fix browse-04/05/06/07, browse-01 frontend, A11Y-02/03/04/05/06, UX-01, source refresh/setup UI for browse-02/playback-02. Project filter options and limits, next-page availability, request-specific loading. Use SavedStateHandle for route/query/catalog state and restore details before sources. Keep Undo until success and preserve serialized membership actions. Expose source setup callback and public reload action; sort playable groups ahead and collapse unavailable groups. Add contextual semantics and meaningful status live regions; use measured synopsis overflow and stable launch-focus keys. Root owns durable library restoration in CoreFacade and shell wiring.

Core contract: add CoreCommand.SetAddonLabel(addonKey:String,label:String); AddonInfo.localLabel:String? default null and displayName getter falling back to name. Coordinate added snapshot fields with root's manual CoreSnapshot reconstruction. BrowseViewModel constructor accepts SavedStateHandle with backward compatible default. Preserve existing tests/fakes through defaults where possible.

## Task 2: Playback behavior

Own playback/PlaybackController.kt, app/player/PlayerScreens.kt and player/controller tests. Fix playback-03/06/07 and A11Y-01/05. Replay from zero; ended state never exports EOF as a resume override. Sleep timer pause releases keepScreenOn. TV controls hide after inactivity, first Back dismisses visible overlay; menus continue consuming Back first. Selected options get visible and semantic selected state and focus. Meaningful playback failures announced without announcing clock ticks. Root wires expired-source refresh when leaving the player. Communicate any new PlayerScreen callback required.

## Task 3: Imports

Own core/ImportedMedia.kt, app/imports/*.kt, playback/torrent/TorrentModels.kt only if needed, import JVM/Android tests. Fix playback-01/04/05 and import part of A11Y-05. Add atomic registry removal, specific capacity errors, in-app removable saved imports with confirmation, elapsed/waiting metadata state and bounded recovery, filter or disable nonvideo files and show size/type. Root adds CoreFacade.removeImported(id):CoreCommandResult integration; agent specifies registry API and capacity exception. Preserve cancel/stale-result guards. Registry writes must roll back on storage failure.

## Task 4: Addons and integration (root)

Own CoreFacade.kt, addons/*.kt, PhoneShell.kt/TvShell.kt, ui/PersistenceWarnings.kt/Theme.kt if needed, addon/core/integration tests. Fix library restore from native retained library metadata rather than transient catalogs. Add addon removal confirmation, safe persistent local labels, setup guidance, consistent Back hierarchy and contextual action names. Carry source-picker return target through setup; refresh sources on return without losing title/video/progress. Supply SavedStateHandle through activity factory. Review persistent command-error scope and show actionable, dismissible feedback. Provide access to playback defaults from Settings if feasible without creating duplicate preference state.

## Verification and handoff

1. Regression red/green checks for library restore, expired/ended resume, capacity/removal, filter projection/pagination/loading and process restoration.
2. Combined JVM suite and debug + Android test APK builds with unchanged native binaries reused and verified.
3. Disposable API 34 runtime: native library Undo across restart, browse/setup/source recovery, controls/semantics/back/layout, import recovery. Reproduce original Undo journey manually and capture new screenshots. Exercise phone and TV Compose input paths and larger fonts.
4. Independent review of task diffs relative to pre-task snapshot and final integration. Resolve actionable issues, rerun affected verification.
5. Export a new development APK plus provenance, validation record and finding-to-fix mapping; preserve audit evidence. Restore runtime settings/remove only task-created packages and reverse mapping, then stop the task runtime.
