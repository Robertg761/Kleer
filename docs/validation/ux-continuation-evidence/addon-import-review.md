# Independent addon, import and player review

Reviewed on 2026-10-11 against `0f5282f`, the UX checkpoint, and task briefs 2, 3 and 4. This is a static review of the current uncommitted changes and the checkpoint integration boundaries those changes rely on. No source edits, Gradle runs, device runs or subagents were used. Root owns serialized verification.

## Finding addressed after scoped rereview

### Addressed P2: Import cleanup retry disappeared after refreshing the saved registry

The initial review found that `CoreFacade.removeImported` removed the durable registry entry before the native `RewindLibraryItem` and `RemoveFromLibrary` calls. A synchronous native failure left no registry entry to expose after refresh or restart. Immediate retry depended on the controller retaining stale screen entries.

Scoped rereview on 2026-10-11 confirms that the revised method performs native cleanup first and calls `registry.remove(id)` only after both synchronous native calls succeed. The selected-import guard and command mutex remain in place. Native failure now retains durable provenance, so registry refresh and facade recreation preserve the saved row and permit retry. A registry write failure likewise retains the reference while allowing idempotent native cleanup on retry. Registry disk-before-live mutation is unchanged.

`ImportRemovalTest.failedNativeCleanupRetainsReferenceAndCanBeRetriedAfterRestart` now checks retention before and after constructing a new facade against the same storage, then checks successful native cleanup. `registryWriteFailureRetainsReferenceForIdempotentRetry` covers durable write failure and successful retry. Root's `docs/validation/ux-continuation-evidence/import-removal-red-eof-green.log` records the new retention regression failing on the old implementation with `NoSuchElementException`, proving sensitivity to the original loss of provenance. This review did not run the revised tests.

The P2 is addressed in source and regression design. Successful native dispatch still acknowledges synchronous command submission rather than asynchronous library persistence; existing library persistence warnings/retry and root's native/device checks remain the evidence for that separate boundary.

## Spec and quality verdicts

| Area | Static verdict | Evidence and limits |
| --- | --- | --- |
| Addon removal | Meets confirmation requirement | Named dialog, initial Keep focus, no removal before confirmation, retained dialog after rejection. `AddonManagementTest` checks Keep and explicit removal. |
| Addon labels | Meets label-editor requirement | Input redacts links before display, bounds length, preserves typing spaces; blank resets the label. Existing facade sanitization and persistence rollback protect saved labels. UI retry coverage and core close/reopen coverage exist. |
| Addon Back and setup guidance | Meets requirement | Visible Back and system Back share the QR/configuration, management, preview/loading, leave handler. Generation checks suppress stale configuration results. Guidance explains browser/QR setup and returning with a configured manifest. |
| Addon display names and setup return | Meets reviewed integration requirement | Installed actions and browse/source provider labels use `displayName`. Shell returns to the retained source target and calls `retryStreams`. Root's source-setup journey remains the runtime acceptance evidence. |
| Import startup timeout | Meets cooperative timeout requirement | Timer starts before source/session startup; one timeout encloses document reading, session opening and metadata readiness. Production coordinator cleans up cancellation during dispatcher handoff. The added startup regression targets the original gap. Native ownership release is deliberately noncancellable; this review does not establish a hard deadline for blocked native calls. |
| Import cancellation/retry/capacity | Meets reviewed requirements | Session ownership is closed before choices are exposed; generation and cancellation checks prevent stale launches. Capacity recovery retains the selected file and permits Play after removal. Controller and Compose regressions cover these paths. Revised removal order preserves retry after synchronous native failure and facade recreation. |
| Import video choices | Meets reviewed requirement | Production adapter filters nonempty recognized video files; backend explicit selection rejects nonvideo files; choices show sanitized path, type and size. |
| Import announcements | Meets semantics requirement in source | Waiting/status/results use polite live regions; elapsed clock does not. `ImportsScreenTest` checks these semantics and recovery actions with replaced metadata/core boundaries. TalkBack speech and actual unavailable peers remain device acceptance limits. |
| Player role correction | Correct scoped fix | `androidx.compose.ui.semantics.role` is imported for the existing RadioButton semantics assignment. No additional player implementation change exists relative to this checkpoint in the reviewed scope. Root's fresh compile and playback checks establish execution evidence. |
| Fresh-process Library Undo test | Suitable regression design | Seed/resume require a distinct OS process and durable progress/duration/video/watched state. Resume uses actual shell Library Remove/Undo with providers disabled and empty browse state, then rejects browse resource requests. It does not claim rendered media playback. Root must run the separate force-stop phases. |

The addon and import changes are acceptable in static review, with no remaining actionable finding in the reviewed scope. All runtime and compilation verdicts remain pending root evidence; prior checkpoint passes do not validate this working tree.
