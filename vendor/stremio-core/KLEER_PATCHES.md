# Pinned core source and local patch

Baseline commit: `9a827fdd6f319ba3c22a96436c5f61292cb24ff1` of https://github.com/Stremio/stremio-core.
Archive: https://codeload.github.com/Stremio/stremio-core/tar.gz/9a827fdd6f319ba3c22a96436c5f61292cb24ff1
SHA-256: `d54651ae9322be6c07b05735daa32bf1db24b0baf9e13f2346bcf97eade37232` (verified before copy). Upstream MIT LICENSE.md retained. This is the already pinned core, not an upgrade.

Changes:

1. `ActionCtx::ReorderAddons(Vec<Url>)` accepts only a complete unique permutation of installed transport URLs. It changes only `profile.addons`, raises normal `Internal::ProfileChanged`, and uses existing encrypted profile persistence effects. It preserves stream selections and library/history. Invalid, partial, duplicate or locked-profile requests leave state unchanged. Kleer's public facade is local-only; the added action does not make a remote account synchronization promise.
2. `AddonHTTPTransport::resource_url` extracts the existing upstream URL construction into a public helper used by both normal requests and bridge raw-response matching. No alternate protocol request builder/client is introduced. The shared builder replaces only the terminal `/manifest.json` path component, preserving encoded configuration prefixes and the query even when they contain literal `/manifest.json`. A focused regression test first reproduced the upstream global-replacement corruption, then verified the fix.

3. Resource and manifest loadables carry a process-local monotonic request generation, skipped by serialization. Their Internal completion messages carry the same generation. All real consumers check the generation while holding the runtime model lock before accepting either a success or failure, preventing an old A response from completing a new A after retry or A→B→A navigation. Common helpers allocate generations when scheduling effects; board pagination now uses those helpers. Mechanical consumer propagation touches addon details, calendar, discovery, metadata, player, notifications, remembered stream matching and Trakt descriptor handling. Trakt only clears a descriptor when a matching result actually changed it.
4. `ActionCatalogsWithExtra::Retry(ResourceRequest)` invalidates and reloads only the matching existing catalog's final page through the standard helper. Other rows and earlier pages remain intact; no alternate network owner is introduced.
5. `ActionCtx::RetryLibraryPersistence` runs the existing library storage effect against the authoritative current library, without changing items, timestamps, membership or playback state. It raises the normal storage success/error events, allowing an asynchronous failed write to be retried even when an identical progress report would be a model no-op. Synchronous action acceptance does not acknowledge persistence.

The bridge clears `protected` on local descriptors during initialization to allow bundled Cinemeta removal. Enable/disable stores disabled descriptors encrypted and performs real upstream uninstall/install; active profile ordering uses the new atomic action. Source-less/unknown stream preservation stays in the bridge and does not widen the core Stream enum or alter parsing.

The workspace's active reproducible dependency lock is `../stremio-core-kotlin/Cargo.lock`. The original core Cargo.lock remains provenance only.

## Final foundation persistence recovery (2026-10-09)

- `ActionCtx::RetryProfilePersistence` calls the existing `push_profile_to_storage` with the unchanged authoritative profile. It does not reinstall, reorder or reconstruct addons. Existing `ProfilePushedToStorage` success/error events own the sticky native profile-health acknowledgement, matching the existing library retry semantics.

## Native import metadata/history (2026-10-09)

- Player Selected has an optional, default-absent `localMeta`. It is accepted only for one app-local `other` video whose exact metadata/stream requests use `kleer-import://local/`, and whose ID binds SHA-256 to the selected torrent BTIH and explicit file index. Invalid bindings do not mutate Player. Ordinary addon selections retain their existing metadata path.
- A valid local load creates a real ready ResourceLoadable with a fresh process-local generation without scheduling metadata HTTP. It runs the normal library item/stream state/load logic, preserving temporary removed history membership. Local loads never call AddToLibrary. Metadata completion messages cannot overwrite inline metadata. Returning to addon metadata uses ordinary fresh request generations.
- Type `other` sync and Continue Watching policy is unchanged. Core history/progress and the existing native library storage/retry acknowledgements remain authoritative; the Kotlin facade separately owns encrypted bounded reopen provenance.

## Kleer account sync (2026-12-02)

- `API_URL` points at Kleer's own account service (`KLEER_DEFAULT_API_URL`, overridable by `KLEER_API_URL` in the environment at run time or build time); `USER_LIKES_API_URL` is derived from it. No request, and no session key, goes to Stremio's servers (docs/adr/0002).
- Signing in (`CtxAuthResult`) and signing out (`Internal::Logout`) keep the device's own `profile.settings` instead of resetting them to defaults: settings are per device.

## Watch progress during playback (2026-12-29, #83)

- Only a matching metadata reply refreshes the player's title details. It uses the live player item so a late metadata, stream or subtitle reply cannot roll Watch progress back to the last Library write. A non-serialized copy of the saved state distinguishes unrelated Library changes from a change to this title's state.
- Loading another episode leaves the previous episode intact. The first `TimeChanged` adopts the selected video and its own time and duration. `Seek` still changes the current place without changing the video or counting time watched. An empty `TimeChanged` when leaving the previous episode's closing credits keeps the opened episode at the 1 ms Continue watching marker.
- Pausing or unloading before any report skips the playback write. Reported sessions retain the existing periodic, pause and final saves. The native tests in `src/unit_tests/player/watch_progress.rs` deliver replies after controlled batches of player actions.
