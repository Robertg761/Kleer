# Kleer native foundation implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Produce the first runnable Android/Google TV build: install a configured Comet-compatible addon, browse catalog content, select a direct stream, play it, and restore library/progress state.

**Architecture:** Native Compose phone/TV screens consume a Kotlin facade over a pinned Stremio Rust core. Media3 handles direct playback and reports progress to the core. Keep torrent and other playback engines behind an explicit player interface for subsequent milestones.

**Tech Stack:** Kotlin, Compose/Compose for TV, Stremio core and Kotlin/JNI bridge, Media3, Android Keystore, coroutines, fixture HTTP server, Android instrumentation.

**Spec:** [Kleer Android and Google TV design](../specs/2026-10-09-kleer-android-tv-design.md). [Full parity contract](../../stremio-parity.md).

## Global constraints

- Android 9 and later, minimum SDK 28; device ABIs `arm64-v8a` and `armeabi-v7a`, emulator ABI `x86_64`.
- Bridge revision `2a8083f1026603e7c49f104473340d110902a72c`; matched core revision `9a827fdd6f319ba3c22a96436c5f61292cb24ff1`. Preserve locked transitive dependencies and MIT notices.
- A first runnable build is an intermediate milestone, not completion of the full Stremio parity contract.
- Keep configured manifest and playback URLs opaque, protect credentials at rest, and redact them from logs.
- Every app control must work through touch and through a D-pad; independent addon failures must not freeze unrelated results.
- Do not create cloud resources, change host Docker permissions, install privileged emulation, publish an app, or collect user credentials as a hidden setup step.

## Review focus

1. Configured/protected Comet paths and reserved characters survive all URL derivation, state serialization, and restart paths (Tasks 2–3).
2. Two configurations with one manifest ID stay independent; native core behavior must be adapted and tested if its default identity rules differ (Tasks 2–3).
3. A late response from a cancelled search or a stopped player cannot overwrite the current screen/session (Tasks 4–5).
4. A credential-bearing playback redirect or core diagnostic cannot expose private URL contents (Tasks 2 and 5).
5. Decoder/codec failure and unavailable torrent sources in the first build are explicit limitations with a working return path, never a fake successful player (Tasks 5–6).

## Task 1: Reproducible build and native core integration

**Files:** create `settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml`, Gradle wrapper files, `.gitignore`, `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `core-bridge/build.gradle.kts`, `vendor/stremio-core-kotlin/`, `scripts/android-build.sh`, `docs/building.md`, and `THIRD_PARTY_NOTICES.md`. Test in `core-bridge/src/androidTest/java/app/kleer/core/NativeCoreSmokeTest.kt`.

**Interfaces:** produce `NativeCoreHost.start(storageDir: File): NativeCoreHost`, `NativeCoreHost.snapshot(): String`, and `NativeCoreHost.close()` in `core-bridge/src/main/java/app/kleer/core/NativeCoreHost.kt`. These lifecycle methods wrap the actual upstream bridge exports; do not simulate them.

- [ ] Resolve an isolated build environment. The host is aarch64, lacks JDK/Rust/SDK, and cannot access Docker. Prefer an existing compatible runner if available; otherwise provision workspace-scoped userspace x86 emulation without privileged host changes. `scripts/android-build.sh doctor` must report the actual tool/host compatibility and return nonzero for missing prerequisites. If no working environment is available, keep APK validation incomplete and report the exact prerequisite.
- [ ] Vendor the pinned bridge and lockfile with source attribution. Record archive hashes, pin the core Git revision, and disable optional analytics. Pin a mutually compatible JDK/Gradle/AGP/Kotlin/Compose/SDK matrix after inspecting the vendored build files; do not mix current core HEAD into the archived bridge.
- [ ] Add a native smoke test that starts the real core, receives valid initial state, closes, and starts again. Run it once to demonstrate the missing wrapper/integration failure.
- [ ] Implement the wrapper and Android application shell, including phone/TV launch intents, optional touchscreen, TV icon/banner, and native-library keep rules. Make the smoke test pass on an emulator; inspect APK library ABIs and check 16 KB alignment.
- [ ] Run `scripts/android-build.sh verify-core`, which invokes locked native builds, the smoke test, and APK inspection. Commit this task only with an honest record of which checks ran. Source availability alone is insufficient.

## Task 2: Core facade and private persistent state

**Files:** create `core-bridge/src/main/java/app/kleer/core/CoreFacade.kt`, `CoreModels.kt`, `CoreStorage.kt`, `SafeDiagnostics.kt`; tests `core-bridge/src/test/java/app/kleer/core/CoreFacadeTest.kt`, `SafeDiagnosticsTest.kt`, and `core-bridge/src/androidTest/java/app/kleer/core/CoreStorageTest.kt`.

**Interfaces:** `CoreFacade.state: StateFlow<CoreSnapshot>`, `suspend fun dispatch(command: CoreCommand)`, and `close()`. Define `CoreCommand` for install/remove addon, load catalog, search, load details, load streams, set library membership, set watched, and report playback. `CoreSnapshot` projects addons, catalog rows, details, streams, library/progress and per-request errors without exposing credentials in UI text. Preserve upstream IDs and types. `CoreModels.kt` also owns `StreamDescriptor(addonKey: String, payload: JsonObject)` and `SelectedStream(type: String, videoId: String, stream: StreamDescriptor, resumeMs: Long)` so `app` and `playback` consume the same types without a circular dependency. `CoreStorage.read(key: String): ByteArray?` and `write(key: String, value: ByteArray?)` encrypt/decrypt through the Keystore.

- [ ] Add failing tests for addon/state round trips, encrypted persistence after restart, two configured instances sharing a manifest ID, and diagnostics containing a synthetic credential token.

  Required assertions include `assertEquals(2, snapshot.addons.size)` after two distinct configured URLs with one manifest ID; `assertContentEquals(original, storage.read(key))` after reopening; and `assertFalse(capturedLogs.contains("fixture-secret-token"))`.
- [ ] Map commands/state to real core actions/models. Keep core state authoritative for library/history. Adapt addon identity to the complete transport URL without duplicating full addon protocol logic.
- [ ] Connect the native storage environment to encrypted app storage; exclude credentials from backup. Add typed redacted errors and prevent raw upstream URL logging.
- [ ] Run `scripts/android-build.sh test-core` and the storage instrumentation tests. Assert no synthetic token appears in captured logs or plaintext stored files. Commit after review.

## Task 3: Addon installation and management

**Files:** create `app/src/main/java/app/kleer/addons/AddonController.kt`, `InstallLinkParser.kt`, `AddonScreens.kt`, and `app/src/main/java/app/kleer/MainActivity.kt`; fixtures in `fixtures/addons/`; tests `app/src/test/java/app/kleer/addons/InstallLinkParserTest.kt` and `app/src/androidTest/java/app/kleer/addons/AddonInstallTest.kt`.

**Interfaces:** `InstallLinkParser.parse(input: String): InstallRequest` preserves the transport URL while distinguishing manifest installs from navigation links; `InstallRequest.transportUrl: String` is the normalized HTTP(S) manifest URL. `AddonController.preview(request: InstallRequest): AddonPreview` fetches/validates without installing; `install(preview: AddonPreview)` dispatches the confirmed installation to `CoreFacade`. `AddonPreview` contains display metadata, resources and a private transport reference; do not expose the configured URL in screen descriptions.

- [ ] Add failing tests for HTTPS and `stremio://` installs, path-protected/base64-configured URLs, malformed links, Unicode/reserved characters, and duplicate installation identity.

  Pin the normalization assertion: `assertEquals("https://example.test/s/token/Y29uZmln/manifest.json", parser.parse("stremio://example.test/s/token/Y29uZmln/manifest.json").transportUrl)`. A navigation link such as `stremio:///detail/movie/tt1254207` must not be interpreted as an addon install.
- [ ] Implement URL input, Android share text, cold/warm intent handling, preview, install, configure, enable/disable, reorder and removal. Preserve all required prefixes and keep a browser/QR configuration fallback available on TV.
- [ ] Initialize removable Cinemeta on first launch, using a bundled descriptor plus network refresh. Use fixture descriptors in tests; no private Comet URL is required.
- [ ] Run parser tests and an instrumentation install/restart/remove journey using the fixture server. Confirm cancelled preview does not install and a broken addon does not hide working ones. Commit after review.

## Task 4: Catalogs, details and library on phone and TV

**Files:** create `app/src/main/java/app/kleer/browse/BrowseViewModel.kt`, `BrowseScreens.kt`, `DetailScreens.kt`, `LibraryScreens.kt`, `app/src/main/java/app/kleer/ui/PhoneShell.kt`, `TvShell.kt`, and `Theme.kt`; tests `app/src/test/java/app/kleer/browse/BrowseViewModelTest.kt`, `app/src/androidTest/java/app/kleer/browse/BrowseJourneyTest.kt`.

**Interfaces:** `BrowseViewModel(core: CoreFacade)` exposes `StateFlow<BrowseUiState>` and `search(query: String)`, `openCatalog(addonKey: String, type: String, id: String, extras: Map<String,String>)`, `openDetails(type: String, id: String)`, and `openStreams(type: String, videoId: String)`. UI receives a `SelectedStream(type, videoId, stream, resumeMs)` only after explicit stream selection.

- [ ] Write failing state tests for required-search catalogs, pagination, opaque IMDb/Kitsu episode IDs, stale-search cancellation, partial addon failure, and library/watch-state restoration.

  Assert that the fixture receives `kitsu:123:7` unchanged, a search-only catalog receives zero requests before a search, the second page includes `skip=100`, and the latest search remains selected after an older request completes.
- [ ] Build Home, Search/Discover, Details/episodes, Library, Addons and Settings navigation. Preserve addon stream order, notice rows, focus/scroll restoration and per-addon error/retry state.
- [ ] Use TV Material components in a separate theme tree from phone Material components. Make all actions focusable, define initial focus, and restore focus when leaving details/player.
- [ ] Run state tests and a complete fixture catalog→episode→stream-picker journey on phone and TV configurations; repeat with one delayed/broken addon. Commit after review.

## Task 5: Direct playback and core progress integration

**Files:** create `playback/build.gradle.kts`, `playback/src/main/java/app/kleer/playback/PlaybackController.kt`, `Media3Engine.kt`, `PlaybackService.kt`, `SubtitleResolver.kt`, `app/src/main/java/app/kleer/player/PlayerScreens.kt`; tests `playback/src/test/java/app/kleer/playback/PlaybackControllerTest.kt`, `playback/src/androidTest/java/app/kleer/playback/DirectPlaybackTest.kt`.

**Interfaces:** `PlaybackController.play(selection: SelectedStream)`, `pause()`, `seekTo(positionMs: Long)`, `selectAudio(trackId: String)`, `selectSubtitle(trackId: String?)`, and `stop()`; state is `StateFlow<PlaybackState>`. `PlaybackState` distinguishes resolving, buffering, playing, paused, ended and typed failure. A `PlaybackEngine` abstraction owns lifecycle and events; UI never owns an ExoPlayer instance. `SubtitleResolver.resolve(type: String, videoId: String, stream: StreamDescriptor)` returns addon/stream subtitle tracks.

- [ ] Add failing tests for redirect/range playback, stream replacement at the same resume position, delayed callback after stop, subtitle metadata, expiring URLs, and secret redaction. Torrent/NZB selections must show a truthful unsupported-in-this-build state until their milestones are implemented.

  Start the replacement stream with `resumeMs = 90_000L`; assert its requested initial position is `90_000L`. After `stop()`, an old engine's delayed playing event must not restore the playing state. Verify the HTTP fixture records a GET and a ranged read without requiring HEAD.
- [ ] Implement Media3 progressive/HLS/DASH playback, GET startup, request headers, redirects, controls, embedded/external subtitles, audio focus and MediaSession. Do not prefetch stream URLs from the picker.
- [ ] Feed playback state into real core progress/watched actions, preserving type/video identity across temporary URLs. Save periodically and on lifecycle transitions. Ensure rotation does not restart playback and explicit stop releases resources.
- [ ] Run fixture playback instrumentation: redirect, seek, subtitle selection, pause/stop, stream change and reopen/resume. Verify codec failure offers a working return to source selection. Commit after review.

## Task 6: Foundation APK and honest status

**Files:** create `README.md`, `docs/validation/foundation.md`, and distribution output under ignored `dist/`; update `docs/stremio-parity.md`. Test `app/src/androidTest/java/app/kleer/FoundationJourneyTest.kt`.

**Interfaces:** `scripts/android-build.sh verify-foundation` runs applicable unit/native/instrumentation checks and builds `dist/kleer-foundation-debug.apk`; `scripts/android-build.sh assemble` only builds. Neither command marks hardware/service checks complete automatically.

- [ ] Add an end-to-end fixture test that installs a configured stream addon, browses a separate catalog, plays a direct stream, saves progress and resumes after process restart.
- [ ] Run the full foundation verification, inspect the built APK's manifest/ABIs and launch it on phone/TV configurations. Run a fresh independent code review and fix material findings.
- [ ] Record exact commands, devices, source pins, artifact SHA-256, passing checks and untested live-service/hardware scenarios. Update parity rows only to the level actually evidenced; partial rows remain incomplete.
- [ ] Deliver the real APK and reproducible build instructions. Label this build as the foundation and list outstanding torrent/full-parity work without implying the overall user request is finished.

## Remaining required implementation milestones

The next plans must preserve these requirements; they are not optional exclusions. Write each focused plan against the facade/engine interfaces established above and the parity checklist.

1. **Native torrents and expanded playback (P06–P12):** libtorrent4j verified-piece DataSource, native copy helper, controlled torrent tests, file input, bounded lookahead/low-storage handling, VLC/MPV and external players, Usenet/archive stream handling, full track/timing controls and next-episode continuity. Return a working direct-torrent Comet build before claiming the user's basic install-and-watch flow is complete.
2. **Accounts and device integrations (P04, P13–P16):** authenticated account/device-link/sync adapters, real cross-device tests, Trakt, casting, launcher channels, system search, frame-rate matching, mobile input/lifecycle/accessibility. Identify external service access/configuration requirements before claiming these work.
3. **Profiles, downloads and remaining parity (P17–P24):** isolated profiles/restrictions, download persistence/offline playback, catalog/stream customization, discovery preferences, calendar/notifications, live-TV EPG, protocol/transport gaps and a settings-by-settings comparison of the stable apps.

## Execution recommendation

Use subagent-driven implementation with one owner per task and fresh reviews at the task boundaries. The native bridge and playback lifecycle are high-risk enough to benefit from independent checks. Respect task dependencies; parallelize fixture work and independent reviews, not simultaneous edits to shared interfaces. Native execution in this session is also available if selected by the user.
