# UX remediation checkpoint — 2026-10-11

**Continuation completed:** See the [current validation record, APK and 23-finding acceptance map](../validation/ux-remediation.md). The implementation/build blockers below are resolved in commit `616c61e`. This document preserves the earlier checkpoint. Subsequent physical-device testing, TV polish fixes, Opus reviews and current APKs are recorded in the [TV verification report](../validation/google-tv-polish-fixes.md).

The user asked to stop implementation and push the current work to `main`, with this handoff. This is an **unfinished development checkpoint**, not a release or a claim that all audit findings are fixed. Parallel implementers were stopped before verification and staging.

## What this checkpoint contains

It preserves the complete current app history from `feat/native-foundation`, plus the previously uncommitted frontend refresh, everyday playback conveniences, UX audit, and partial audit remediation. The starting committed revision was `72f46eede01b8689bbf4542410d8388308213496`.

- Earlier frontend work includes the charcoal/mint UI, artwork, responsive phone navigation, library actions, player overlays, addon draft retention, QR layout, and player attachment fixes. See [frontend validation](../validation/frontend-polish.md).
- Earlier convenience work includes quick resume, explicit next episode, session search history, sleep timer, touch lock, picture in picture, language/caption preferences, and native subtitle selection fixes. See [convenience validation](../validation/experience-conveniences.md).
- The latest audit contains 23 findings, screenshots, and evidence: [interactive report](../audits/2026-10-10-ux-review/report.html), [finding data](../audits/2026-10-10-ux-review/audit-data.json), and [implementation plan](../superpowers/plans/2026-10-10-ux-remediation.md).
- Partial remediation and regression tests are saved as described below. Earlier validation records apply to their recorded source/APK snapshots, **not** to this checkpoint.

## Implementation status

“Written” means source changes exist; it does not imply a device-verified fix.

| Audit finding | Current state and remaining work |
| --- | --- |
| browse-01: Library Undo after restart | CoreFacade now reconstructs metadata from the retained native library record. The original regression failed as expected. ViewModel must still retain Undo until restoration succeeds; rerun the real restart/remove/Undo journey. |
| browse-02: Provider setup from missing sources | Not wired. Add the source-screen setup action, provider-link guidance, and return to the same title/episode with refreshed sources. |
| browse-03: Accidental addon removal | Not implemented. Add named confirmation or Undo without exposing configured URLs. |
| browse-04: Catalog filter choices | Core models/projection and repeated request-extra serialization are written. Option selectors and options-limit handling remain in BrowseScreens/ViewModel. |
| browse-05: Exhausted pagination | Native next-page availability is projected. The UI must use it to hide/disable Load more. |
| browse-06: Unrelated loading states | CoreSnapshot now carries searchLoading and streamsLoading alongside detailsLoading. BrowseViewModel and screens still need to consume the scoped states. |
| browse-07: Search empty states | Not implemented. Distinguish an initial search from empty type/filter results and missing search providers; offer clear-filter/manage-addon recovery. |
| browse-08: Configured addon labels | SetAddonLabel, localLabel/displayName, sanitized encrypted preference storage and rollback are written. Label editing UI and consistent displayName usage remain. |
| playback-01: Full saved-import registry | Registry removal, capacity-specific errors, named UI removal confirmation, retry, and facade history cleanup are written. Integration/device verification remains. |
| playback-02: Expired source recovery | Not wired. Always offer source refresh and automatically refresh when returning from failed playback, retaining episode and resume position. |
| playback-03: EOF reused as resume | Controller replay from zero and zero position when leaving ENDED are written; targeted controller tests pass. Player Replay UI awaits app/device validation. |
| playback-04: Magnet metadata never finishes | Elapsed/stalled status, bounded 90-second timeout and retry/change/cancel recovery are written. Verify with unavailable-magnet and cancellation journeys. |
| playback-05: Nonvideo torrent choices | Recognized-video filtering, type/size details and backend rejection of explicit nonvideo selections are written. Run regression and device checks. |
| playback-06: Paused player keeps screen awake | PlayerScreen releases keepScreenOn when paused, including sleep-timer pause. Instrumentation and hardware sleep behavior remain unverified. |
| playback-07: TV overlay/Back behavior | Five-second idle hide and first-Back overlay dismissal are written. Verify menu hierarchy, remote interaction and accessibility behavior. |
| A11Y-01: Current player settings | Visible selection, radio semantics and current-option focus are written; Android tests are pending. |
| A11Y-02: Synopsis expansion at large text | Regression test added; measured-overflow UI change not implemented. |
| A11Y-03: Process recreation loses task | SavedStateHandle regression tests added; ViewModel constructor/state restoration and shell factory integration not implemented. |
| A11Y-04: Ambiguous repeated actions | Browse regression tests added; title/provider contextual labels still need implementation. |
| A11Y-05: Async announcements | Player/import polite status semantics are written. Browse result/error announcements and device validation remain. Avoid announcing elapsed clocks. |
| A11Y-06: Detail return focus | Not implemented. Preserve focus for every launch action on TV. |
| A11Y-07: Addon Back inconsistency | Not implemented. Visible Back must use the same QR → preview/loading → leave hierarchy as system Back. |
| UX-01: Playable sources buried | Grouping regression added; playable-first ordering and collapsed unavailable/unsupported groups not implemented. |

## Integration contracts already present

- CoreCommand.SetAddonLabel(addonKey, label), AddonInfo.localLabel/displayName.
- AddonCatalog.extra contains AddonExtra(name, required, options, optionsLimit).
- LoadCatalog and CatalogSelection carry extraSelections: Map<String, List<String>>. Serialize multiple values as repeated name/value pairs; do not join them with commas.
- CoreSnapshot adds streamsLoading, searchLoading and catalogHasNextPage. CoreFacade copies these through its manual snapshot reconstruction.
- CoreFacade.removeImported(id): CoreCommandResult removes registry provenance and rewinds/removes native history without deleting original files. It rejects removal of the currently selected imported player item. Registry writes precede mutation of the live registry.
- ImportCapacityException maps to CoreError requestKey `import-capacity`; the UI directs users to saved-import removal.
- PlaybackController.replay() retains stream identity and starts at zero. stopForSourcePicker() returns zero for ENDED and preserves a recoverable position otherwise.

## Validation at checkpoint

- Targeted PlaybackControllerTest: **45 tests, zero failures/errors/skips**. [Green log](../validation/ux-remediation-evidence/playback-green.log). This is controller coverage, not app UI/device coverage.
- Fresh core-bridge and playback module run: **240 tests executed, zero failures/errors** (31 core-bridge, 209 playback); 18 native-host prerequisite tests skipped. This covers the library restore, addon labels, core projection, import registry and playback controller regressions. [Module log](../validation/ux-remediation-evidence/checkpoint-modules.log), [suite results](../validation/ux-remediation-evidence/checkpoint-jvm-results.json). App import/controller and UI tests were not part of this module-only run.
- Library restore regression was observed failing against the original implementation. [Red log](../validation/ux-remediation-evidence/library-red.log).
- Browse/import contract tests were added first and observed failing to compile on missing APIs. [Red log](../validation/ux-remediation-evidence/contracts-red.log). Several browse APIs are intentionally still missing at this checkpoint.
- Fresh combined verification **failed at `:app:compileDebugKotlin`**, before test execution: `PlayerScreens.kt:412:68 Unresolved reference 'role'`. The semantics `role` extension import needs correction first. [Full log](../validation/ux-remediation-evidence/checkpoint-verification.log). After that, the known unfinished browse test APIs still need implementation; do not infer that other modules/tests passed from this stopped run.
- No new checkpoint APK has been exported. APKs and toolchains remain local/ignored. The earlier artifact named in README does not represent these edits.
- Source inventory: [161-file SHA-256 record](../validation/ux-remediation-evidence/checkpoint-source-sha256.json). Source and structured documentation pass the staged whitespace check; raw captured logs retain their original whitespace.
- The audit runtime was cleaned up and stopped before this implementation. No new Android instrumentation/manual remediation checks have been run.

## Recommended continuation

1. Correct the PlayerScreens semantics `role` import, finish BrowseViewModel and screen work against the new tests, then wire PhoneShell: SavedStateHandle factory, source-provider setup/return, and failed-player source refresh.
2. Finish addon confirmation, label editor, setup guidance, accessible action names and shared Back hierarchy. Make stale library command feedback dismissible/actionable.
3. Resolve compile/test failures, inspect the import removal/native-history boundary, then rerun all JVM suites and build app/instrumentation APKs.
4. Run targeted Android regressions for browse recovery, fresh-process Library Undo, imports, playback selections/Replay/Back, large text and focus. Prove the EOF regression fails when the old position behavior is restored temporarily, then restore the fix and rerun.
5. Independently review the combined changes, record a finding-to-fix acceptance map, and export a new development APK with source/native hashes and precise validation evidence.

Use serialized builds on this host; do not run Gradle alongside the Android VM:

```sh
scripts/android-build.sh gradle \
  :app:testDebugUnitTest :core-bridge:testDebugUnitTest :playback:testDebugUnitTest \
  :app:assembleDebug :app:assembleDebugAndroidTest \
  -x :core-bridge:buildNative -x :playback:buildTorrentJni \
  --max-workers=1 -Dorg.gradle.jvmargs=-Xmx768m
```

These exclusions reuse the unchanged native binaries in this configured workspace. A clean machine must bootstrap/build native prerequisites as documented in [building.md](../building.md).

Physical Google TV, TalkBack speech, reliable rendered video/hardware decoding, live configured Comet acceptance and PiP dismissal remain open acceptance limits. The earlier full UI batch also had an unresolved test-stability issue documented in convenience validation; isolated passes must not be presented as a consistently green full suite.
