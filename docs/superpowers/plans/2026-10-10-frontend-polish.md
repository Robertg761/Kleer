# Kleer frontend polish implementation plan

> For agentic workers: implement the assigned independent units with focused regression tests and integrate in the existing checkout. The user approved the audit fixes and a cinematic charcoal-and-mint refresh, with a modern, clean streaming experience.

**Goal:** Make everyday discovery, resume, addon setup, and playback reliable and visually coherent on Android phones and Google TV.

**Architecture:** Keep the existing Compose, core facade, Media3, and encrypted storage architecture. Retain private addon state in a ViewModel; retain video attachment at the playback boundary. Shared visual tokens and actions serve both phone and TV, while phone navigation and fullscreen controls adapt to available space.

**Tech stack:** Kotlin 2.0.21, Compose BOM 2024.12.01, Media3 1.5.1, Coil 2.7.0. No new service or external account requirement.

**Design:** Evolve the audited screens. Charcoal background, mint primary action, subdued secondary surfaces, restrained rounded corners, clear typography. Artwork leads Home and Details. Continue Watching carries progress. Phone destinations stay reachable; TV retains a focusable rail. Player video fills its bounds with revealable controls over it. Animations use short fades and focus transitions, respecting platform animation scaling. Keep established source/provider order and credential protections.

**Scope:** All 15 actionable audit findings in docs/audits/2026-10-10-frontend/REPORT.md, plus navigation, artwork, loading/empty states, usable library filters, and player convenience. This does not claim full platform parity, implement fabricated recommendations, or introduce account/casting/download services.

**Review focus:** unchanged cached snapshots; current-episode progress after prior completion; asynchronous engine creation before a view exists; activity recreation with private addon input; constrained height and enlarged text; D-pad focus through overlay changes; retained playback notification routing.

- [x] Browse/core: add cached-state and watched-state regressions, verify failure, reconcile source snapshots, and separate current progress from historical completion. Expose LibraryEntry.canResume.
- [x] Playback boundary: add real Android view attachment regressions and endpoint input regression, verify failure, retain view across startup/replacement, and add session activity intent. Parent handles OPEN_PLAYER routing.
- [x] Addons/imports: add retry and lifecycle state coverage; own transient input in AddonController ViewModel; retain failed requests; responsive secure QR; preserve relative torrent paths; provide ImportController.reopen(id).
- [x] Theme/navigation: explicit phone and TV foreground providers, heading/alert semantics, quiet secondary actions, accessible destination selection, compact phone navigation, restrained transitions.
- [x] Discovery/library/details: artwork-led featured content, Continue Watching progress, consistent media cards, film/series library filters, prominent resume/source action, readable episodes and source cards.
- [x] Player: reproduce viewport/screen-awake failures with PlayerLayoutTest; use full-size video and bounded overlay, explicit readable foreground, user-revealable controls, safe remote focus, and visible playback screen-awake handling. Preserve speed, picture, seeking, time, and track controls.
- [x] Validation: focused red/green tests, full app/playback JVM suites, build APK and instrumentation artifacts, run targeted API34 phone/TV Compose and playback regressions, inspect fresh screenshots at phone/landscape/large-font sizes, review complete diff independently, export development APK and record actual evidence and limits.

Use scripts/android-build.sh gradle with a single worker and 768 MiB JVM heap on this host. JVM-only and UI builds may reuse unchanged native outputs by explicitly excluding the native build tasks. Serialize Gradle through the existing workspace lock. Parent owns the disposable runtime lifecycle. No commits or publication are required by this task.

Completed with evidence and explicit platform limits in `docs/validation/frontend-polish.md`.
