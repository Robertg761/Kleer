# Task 1 independent review

Reviewed the uncommitted Browse changes and their PhoneShell/PersistenceWarnings integration against `0f5282f`, the task brief, implementation report, and checkpoint handoff. Included the new root Library Undo and source setup instrumentation tests. Static review only, as requested. No builds or device tests were run by this reviewer.

Spec verdict after final scoped rereview: approved for the reviewed source changes. All four findings are addressed. Device acceptance remains subject to the validation limits below.

Code quality verdict after final scoped rereview: approved for the reviewed source changes, with no remaining actionable findings in this review scope. The scoped loading fields, result-aware serialized membership commands, measured synopsis overflow, and playable-first grouping are reasonable implementations. Android acceptance remains pending. No builds or tests were run by this reviewer during any pass.

## Scoped rereview

The fixes were rereviewed only for the three original findings and their direct effects.

- Finding 1 is resolved in the reviewed code. `BrowseViewModel.kt:73-78` recognizes metadata completion without a result, `:108-113` ends source loading on that outcome, and `:230-236` retries metadata before sources. `DetailScreens.kt:134-139` exposes metadata errors and an enabled Refresh action after failure.
- Finding 2 is resolved in the reviewed code. `BrowseScreens.kt:94-102` synchronizes controls to an externally selected catalog, and `:190-194` clears filters using the active selection rather than retained local identifiers. A SavedStateProvider regression covers leaving/re-entering Search with another active catalog at `BrowseAccessibilityTest.kt:118-154`; device execution remains pending.
- Finding 3 is resolved for the reported user-navigation race. `BrowseViewModel.kt:53-66` captures type before suspension and checks route generation after replay dispatches and metadata completion. Explicit navigation invalidates the generation. The restored-search/new-title regression tests this sequence.
- Inspected `docs/validation/ux-continuation-evidence/browse-restoration-red.log`. Both new ViewModel regressions failed before the fixes. The root's subsequent green run was still in progress when this scoped review began; this review does not claim its result.
- Finding 4 is resolved in the final shell code. `PhoneShell.kt:101-103` only calls automatic Home loading when the active pane is root, the section is Home, and catalog discovery is inactive. The effect keys include pane/section/discovery, so source restoration and provider setup/return cannot trigger the background Home navigation that invalidated their tasks. `SourceSetupJourneyTest.kt:36-41` now changes the provider snapshot while the source picker is active and asserts that no background CatalogsWithExtra request occurs. This reviewer inspected the test but did not run it. Its ready-metadata fixture does not itself prove a delayed process-recreation journey.

### 4. P2, resolved: Automatic Home refresh cancels source-route restoration

The following describes the pre-fix finding. Its resolution is recorded above.

Evidence: `app/src/main/java/app/kleer/browse/BrowseViewModel.kt:63-67`, `:80-82`, `:109-113`, and `:140-147`; `app/src/main/java/app/kleer/ui/PhoneShell.kt:101`.

`openHome` now treats every call as explicit navigation, increments `routeGeneration`, and cancels the deferred stream-reload job. PhoneShell also calls that method automatically from `LaunchedEffect(state.addons)` whenever the remembered section is Home, even when the current pane is details, streams, or provider setup.

Restore a source picker opened from Home. Its remembered section is still Home and initialization suspends while loading metadata through CoreFacade. The shell's initial addon effect calls `openHome`, invalidating restoration. Initialization exits after the metadata command instead of requesting the restored episode's sources. When metadata succeeds with no stream target, projection retains the old true source-loading flag, so the restored source screen can again become stuck with Refresh disabled. The same automatic call on addon changes can cancel a deferred provider-return reload.

Restrict automatic Home refresh to the active Home/root pane, or give background Home refresh a separate path that does not invalidate the current title/source task. Preserve generation invalidation for actual user navigation. Add a regression for a restored source target while the shell section is Home and metadata dispatch is delayed; after automatic addon refresh and metadata completion, the same episode must still receive LoadStreams. Also cover an addon change while a provider-return refresh waits for metadata.

## Original findings, retained for history

### 1. P2: A restored source picker never finishes loading after metadata failure

Evidence: `app/src/main/java/app/kleer/browse/BrowseViewModel.kt:38-39`, `:58-63`, `:89-99`, and `:197-205`; `app/src/main/java/app/kleer/browse/DetailScreens.kt:134-137`.

Recreate the process while an episode source picker is open, then let the restored metadata request fail or return no metadata. The restored state initializes `streamsLoading` to true. The initialization coroutine waits only for matching non-null metadata and never handles completed metadata failure. `LoadDetails` clears the native stream target, as shown by `core-bridge/src/main/java/app/kleer/core/CoreFacade.kt:351-352`. Consequently `matchingVideo` stays false and projection retains the old true stream-loading value even after metadata loading ends.

The restored source screen keeps saying "Finding sources..." and disables "Refresh sources" indefinitely. Returning from provider setup also waits only for successful metadata and cannot recover this state unless another operation loads the metadata. Metadata errors are rendered in DetailScreen, outside the current source pane.

Handle metadata completion/failure explicitly in both restoration and deferred refresh. Stop the pending source-loading state and expose an actionable metadata retry on the current route. Add a regression that restores a video target, emits a matching selected metadata ID with `details = null`, `detailsLoading = false`, and a metadata error, then verifies that the source screen offers usable recovery.

### 2. P2: Catalog filter recovery submits retained selector state instead of the active catalog

Evidence: `app/src/main/java/app/kleer/browse/BrowseScreens.kt:89-94` and `:180-182`; `app/src/main/java/app/kleer/ui/PhoneShell.kt:100`, `:215-219`; the Home catalog entry point is `BrowseScreens.kt:70-71`.

Search's selected addon/catalog/type initialize from `state.selectedCatalog` only when their `rememberSaveable` values are first created. PhoneShell retains those values under the "Search" SaveableStateProvider. Visit Search, return Home, and use "Explore catalog" for a different catalog. BrowseViewModel selects the new catalog and the shell returns to Search, but its selector values can still be empty or belong to the previous catalog.

If the active catalog returns no titles, the new "Clear catalog filters" action calls `openCatalog` with those retained values. It can open the previous catalog or dispatch an invalid empty addon key, replacing the valid current selection. The displayed filter controls can also describe the previous catalog while results belong to the new one.

Make clear-filter recovery use `state.selectedCatalog` and synchronize the selector/editor state when an external navigation selects a new catalog, while preserving unsubmitted filter edits when the active catalog is unchanged. Add a navigation regression that saves Search state, selects another catalog through Home, and checks the recovery command's addon/type/catalog identity.

### 3. P2: Restoration can load an old title after the user selects a new one

Evidence: `app/src/main/java/app/kleer/browse/BrowseViewModel.kt:51-58`, `:62-63`, and `:173-179`.

The restoration coroutine captures `restored` before replaying search/catalog requests. Those dispatches suspend. If the user selects title B while a replay dispatch is pending, `openDetails` changes the current target and mutable `mediaType`, but initialization subsequently loads the captured old metadata ID A. It even reads `mediaType` after the suspension, so the command can combine B's type with A's ID. The current-target guard exists only before the eventual LoadStreams call, after the stale LoadDetails has already changed the native selection.

Snapshot identity checks prevent showing A as B, but they cannot undo this command: the native metadata/source selection can now belong to A, preventing B's later results from projecting and leaving B's task stale or unable to load its sources.

Capture the restored type and identity together, and invalidate or cancel restoration when a user starts a new browse task. Check the restoration generation/current target before each replay command. Add a deterministic test that suspends restored search/catalog dispatch, opens B, releases the dispatch, and asserts no later metadata command targets A or combines B's type with A's ID.

## Acceptance and coverage notes

- The new LibraryUndoRestartTest checks distinct process identities, durable history fields, empty browse caches, and the real remove/Undo shell flow. It is a suitable acceptance test for the original durable-library regression when its two phases actually run.
- SourceSetupJourneyTest checks shell return and a force-reload action for a movie. It does not install a provider, cover an episode, or assert retained resume position. Browse JVM tests cover the latter state pieces separately; retain this distinction in acceptance claims.
- The new TV focus test covers launch actions with immediate, already-populated metadata. It does not establish process restoration with delayed/failed metadata, disappearing focus targets, physical remote behavior, or TalkBack speech.
- No additional findings were identified in the PersistenceWarnings dismissal change or contextual library semantics during this review. This is not device acceptance.
