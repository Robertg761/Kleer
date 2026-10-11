# Device-driven corrections review

The first API 36 focused UI batch failed. See `ui-first-results.json` and its per-class logs. Reviewers inspected the resulting changes without running Gradle or instrumentation. Their approvals are static, not device passes.

- Browse reviewer found no actionable issue in the detail focus correction. Lazy item indices match the optional season row, the saved action is composed before requesting focus, and an unavailable action falls back to Back. The test now puts both route panes in saveable holders, matching the shell. Later-episode/season-filter return remains outside the specific UI fixture.
- Addon/import reviewer found no blocking issue in placed-node focus for Imports. The original parent effect ran before the lazy Back node attached. Change input now waits for enabled state and composes the text field before requesting focus. An explicit initial Back focus assertion was added following the review.
- Independent final reviewer found no actionable issue in the seek watchdog correction. Only the immutable uptime wait moves to Dispatchers.Default; expiry runs on the original Main context. LaunchedEffect cancellation and reducer identity/deadline checks remain. The existing test observes real expiry, rejects a duplicate press, and accepts a fresh press.
- The final reviewer also checked D-pad activation in the three new TV player tests and the viewport-width correction in PlayerLayoutTest. Selection/focus and 288dp viewport-height assertions remain.

Fresh compilation and runtime results are recorded separately after these reviews.

The second run exposed the same attachment race in the addon removal dialog. Its Keep button now requests initial focus from its own placement callback, once per dialog instance. The addon/import reviewer found no actionable issue and confirmed the TV test still asserts Keep focus, actual Back cancellation and no dispatch. The editor test explicitly checks IME dismissal before a second Back discards unsaved edits. ImportsScreenTest now uses the production 1000ms polling interval after its artificial 10ms interval prevented Espresso from idling. The real native import activity journeys passed all three tests before this final test-fixture adjustment.
