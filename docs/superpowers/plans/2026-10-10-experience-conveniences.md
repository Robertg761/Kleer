# Everyday watching conveniences

The user approved the proposed next pass and asked to implement what is possible in this environment. Preserve the charcoal/mint design, private transport boundary, existing source/provider order, and phone/TV support. Work in this checkout; one lightweight helper, no helper builds, one Gradle worker and 768 MiB heap; stop and verify runtime shutdown before builds.

- [x] Quick resume: resolve sources afresh, reuse only the last chosen opaque provider identity, consume launch once, cancel on navigation, and recover to the matching source picker. Never persist stream URLs. Start over begins at zero.
- [x] Series: clear season/episode labels, current-episode context, and explicit next-episode action. Exclude unreleased episodes and accidental jumps between specials and regular seasons. Do not fabricate per-episode watched status.
- [x] Library/search: native clear-progress action, undo library removal, recent searches retained in session memory, simpler search with optional catalog controls and type filters.
- [x] Player: keep essential controls visible; put secondary controls and tracks behind focused menus; retain all existing input semantics and focus recovery. Add sleep timer and touch lock with explicit exit.
- [x] Preferences: remember audio/subtitle language where supported, subtitle appearance, and opaque preferred provider through existing preference storage.
- [x] Phone convenience: picture-in-picture where platform support is available, keeping controls out of the miniature video and preserving playback lifecycle.
- [x] Visual polish: artwork failure/loading fallbacks, returning-viewer Continue Watching placement, useful metadata when provided, and quieter library/detail layouts.
- [x] Verification performed: targeted red/green JVM tests, full relevant suites, real Media3 and Compose regressions, fresh screenshots/manual journeys, final review and development APK export. Results and limitations are recorded in `docs/validation/experience-conveniences.md`: the full UI batch retains one recovery-test timeout although all distinct checks pass in smaller batches. Visible video remains black/buffering in this runtime on both the prior and updated APK. Physical video decoding/HDR, actual remote/TalkBack, and real performance numbers remain unverified.

Acceptance focuses on cancellation, stale provider responses, future episodes, clearing progress without removing membership, repeated undo, preferences across reload, focus restoration through nested menus, and cleanup of timers/PiP on stop. No new cloud services or transport credentials are required. Autoplay/intro skipping are deferred until the explicit next-episode flow and reliable metadata are established.
