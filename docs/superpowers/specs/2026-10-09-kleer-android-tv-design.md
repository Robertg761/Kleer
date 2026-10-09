# Kleer Android and Google TV design

Status: the user accepted the Android/Comet direction and added full Stremio feature parity. This revision carries that scope into the architecture and delivery contract. No application implementation exists yet.

## Outcome

Build a native Android media app that also works on Google TV. A person installs their existing Comet addon link, browses movies or series, selects a stream, and watches. Kleer automatically handles direct/debrid URLs and direct torrent references. The addon uses the same configuration and protocol it uses with Stremio.

Kleer must retain Stremio's functionality while improving day-to-day use through predictable TV focus, clear stream choices, persistent resume history, and addon failures that do not freeze the rest of the app. The [feature parity checklist](../../stremio-parity.md) defines the broader release contract, including accounts/sync, Trakt, additional engines and source types, casting, TV integration, profiles, and downloads. An initial runnable build is an intermediate milestone, not completion of that contract.

## Architecture choice

Use Kotlin, coroutines, Compose for phones, Compose for TV, and a maintained adapter to the public Stremio Rust core. Start actual playback with Media3 ExoPlayer and libtorrent4j, then add the other required playback capabilities. Share core state and playback between form factors while tailoring the screens to touch or a remote. Native Android gives direct access to playback, lifecycle, and TV controls. Core reuse reduces differences in addon, library, watched-state, calendar, and episode behavior; it does not itself supply media decoding or hosted services. [Core architecture](https://github.com/Stremio/stremio-core)

Start with the matched public Kotlin/JNI bridge at `2a8083f1026603e7c49f104473340d110902a72c` and core at `9a827fdd6f319ba3c22a96436c5f61292cb24ff1`, preserving their lockfile. The bridge is archived and must be maintained in the project with its MIT notices. Prove it builds and round-trips state before substantial UI work; the pinned version is an integration baseline, not the final feature ceiling. [Pinned bridge](https://github.com/Stremio/stremio-core-kotlin/tree/2a8083f1026603e7c49f104473340d110902a72c)

Target Android 9 and later, with minimum SDK 28, because the selected libtorrent4j release 2.1.0-39 requires it. Build ARM64 and ARMv7 device packages and an x86_64 emulator package. Pin the remaining build and library versions after verifying their mutual compatibility and artifact availability during implementation. [libtorrent4j release](https://github.com/aldenml/libtorrent4j/releases/tag/v2.1.0-39), [Compose for TV](https://developer.android.com/training/tv/playback/compose)

Use three modules:

- `core-bridge`: maintained native core binding and a Kotlin facade for actions, state, storage, addon validation, and fixture-driven compatibility tests. Delegate existing behavior to the core; keep Kleer-specific URL validation and UI projections small.
- `playback`: Android Media3 integration, session lifecycle, direct network media, subtitle attachment, and torrent session/data source support. The torrent adapter exposes playable media without leaking engine details into the UI.
- `app`: screen state and separate phone and TV UI trees. Core storage owns library/history; Room is reserved for Kleer-specific data such as downloads rather than a second source of truth for watched state. DataStore stores device preferences. Core credentials and configured addon URLs are encrypted with an Android Keystore-backed key and excluded from app backup.

Use explicit constructor injection initially. Addons communicate through HTTP; their code is never loaded into the app. Guest operation remains local. Account, device-link, synchronization, and Trakt integrations are required parity work with explicit end-to-end tests. Core source reuse does not confer control of Stremio's hosted services: isolate these integrations, respect authenticated access, and keep any unavailable feature marked incomplete. Do not present a mock sync service as a working account system.

## Install and browse

On first launch, initialize Cinemeta as the default catalog/metadata addon and provide an Addons screen for installing Comet or another compatible addon. Cinemeta remains removable. The empty state must explain how to add a catalog if none is available. Comet supplies stream results, not catalogs. [Comet manifest](https://github.com/g0ldyy/comet/blob/f56677f05ed9a158f9a0338ad2f44d8efde35969/comet/api/endpoints/manifest.py)

The installer accepts HTTPS manifest URLs and `stremio://` links. It validates the URL, retrieves the manifest, previews the addon name and resources, and installs it only when the user selects Install. Handle links both at cold launch and while the app is open. Provide Android share-text input and a paste/type URL field, including Android TV keyboard input. A link explicitly targeted at Stremio's Android package cannot be intercepted; the paste route remains available.

Preserve the full configured transport prefix, including Comet's `/s/{token}` and encoded configuration paths. Only replace the terminal manifest component when forming resource endpoints. Keep configuration opaque instead of decoding or rewriting Comet settings. Distinct configured URLs remain separate installations even if their manifest IDs match. Routine diagnostics must redact configured paths, query strings, and playback URLs.

Offer Configure, enable/disable, reorder, and uninstall actions. Open the addon's configuration page in an available browser; on a TV without a browser, offer a Show configuration QR action and keep the manifest input available. Preserve required protected prefixes in configuration links. Display a QR only when requested, since protected configuration links can carry access credentials; never include the link in routine diagnostics. Device linking and synchronization are later implementation milestones within the required release scope.

Support modern HTTP addon resources `catalog`, `meta`, `stream`, and `subtitles`; respect object and string resource declarations and their type/ID constraints. Honor search, genre, pagination, and required catalog extras. Treat video IDs as opaque, including IMDb episode and Kitsu IDs. Use metadata-embedded streams when the protocol says they are authoritative. Encode resource arguments without corrupting the configured base path.

## Screens and interaction

Provide Home, Search, Library, Addons, and Settings. Home contains Continue Watching and catalog rows. Details show metadata, seasons/episodes when present, a watchlist action, and a stream picker. Search queries only addons that declare search support. Load independent addon results independently and preserve a working screen when one provider fails.

The TV UI has a clear focus indicator, predictable D-pad traversal, sensible initial focus, and focus restoration on returning from details or playback. Every control is reachable without touch. Phone screens use touch-sized controls and adapt to rotation. Use a dark, high-contrast palette with restrained artwork and motion; do not autoplay background trailers.

The stream picker retains addon ordering and descriptions and identifies the addon providing each result. It must distinguish playable sources, unsupported source types, and addon notice rows. Preserve Comet's provider/ranking choices instead of applying a guessed quality algorithm. Support configurable next-episode playback and popup timing, preserving source-group, language, player, and speed choices when possible. Stream filtering and per-profile preferences remain part of parity.

## Direct and debrid playback

Media3 plays supported progressive HTTP(S), HLS, and DASH sources. Pass returned playback URLs unchanged, support redirects and byte-range seeking, and apply declared request headers without logging their values. Start playback with GET; a successful HEAD preflight is not required. Merely displaying the stream list must not trigger a playback request.

Comet's playback endpoint can issue a 302 redirect or proxy the media. It resolves debrid credentials server-side; Kleer does not ask for the same credentials again or implement its own debrid resolver. HTTP errors and Comet status-video responses must remain recoverable through Retry or Choose another stream. Detect known notice metadata without guessing that an arbitrary short video is an error. [Comet playback](https://github.com/g0ldyy/comet/blob/f56677f05ed9a158f9a0338ad2f44d8efde35969/comet/api/endpoints/playback.py)

Provide play/pause, seek, audio and subtitle selection, subtitle appearance preferences, and a stream-switch action that retains the intended resume position. Merge embedded tracks with stream-provided and addon subtitles. Use the video ID plus available filename/hash/size extras for subtitle lookups. Save progress periodically, on pause, and on stop; key it by content type and video ID rather than a temporary signed stream URL.

MediaSession integrates system playback controls. Playback owns its lifecycle outside screen recomposition. Pause on loss of audio focus and release resources on session termination. Codec, HDR, and audio support depend on device hardware and must be verified on real hardware before claiming compatibility. [Media3 formats](https://developer.android.com/media/media3/exoplayer/supported-formats)

## Direct torrent playback

Resolve addon `infoHash`, optional `fileIdx`, and tracker/DHT sources with libtorrent4j. Select the declared file index; when omitted, select the largest recognized video file. Reject an invalid explicit index with a useful error rather than playing an unrelated file. Skip nonselected files except shared boundary pieces needed for the selected file.

Use a seekable Media3 DataSource backed by verified torrent pieces. Map requested file offsets to torrent pieces, prioritize the current read and upcoming data, and block reads until the relevant pieces are available or the operation is cancelled. Never serve zeros from an unfilled sparse file. A seek must reprioritize the requested region, including container metadata near the end of the file. Expose finding peers, buffering, and stalled states with a Cancel action.

Use libtorrent's asynchronous verified-piece reads and copy the returned native buffer into owned memory during the read-piece callback. Its pointer must not outlive the callback. A small JNI copy helper belongs inside `playback`; validate native loading and a byte-exact piece read early in implementation before substantial UI work. Bound the in-memory piece cache separately from disk storage. Keep the Java and ABI artifacts at the same version, preserve JNI symbols under shrinking, and verify APK native libraries and 16 KB page-size compatibility. [Read-piece API](https://github.com/aldenml/libtorrent4j/blob/master/src/main/java/org/libtorrent4j/alerts/ReadPieceAlert.java), [Android page-size checks](https://developer.android.com/guide/practices/page-sizes)

Keep a single active torrent session for the first release. Store temporary data in app-private storage, avoid preallocating the whole file, and use 128 MiB of free space as the low-space stop threshold, allowing additional headroom for pending writes. Bound piece lookahead so pausing does not fetch the entire remaining file. When data cannot fit, stop cleanly with a storage error and let the person choose another stream. This design does not promise a circular cache that can stream arbitrarily large torrents on a small TV filesystem. Remove inactive torrent data after playback ends and clean abandoned data on the next launch. Preserve watch position independently of temporary media files.

Close and cancel pending reads, torrent work, and media resources on stop or stream replacement. Closing an individual Media3 reader during a seek must not stop the shared torrent session. Pausing keeps the current session available; stopping does not leave a background seeding session. Wait for native storage release before deleting its files. Isolate engine and file-offset logic behind testable interfaces so most tests do not require JNI or public peers.

## Reliability and scope

Bound concurrent addon requests, give each request a timeout, cancel obsolete searches, and show per-addon errors with retry. Avoid caching expired playback URLs. Keep enabled addon ordering and library state across restarts. Clearing an addon must not erase watch history.

The complete release must satisfy the parity checklist. Earlier exclusions of Usenet/archive playback, accounts/cloud sync, profiles, downloads, and live-TV guides are superseded by the user's full-feature requirement. Implement these as separate, testable milestones. Additional transports and platform-specific features require explicit comparison evidence. Unsupported variants in an intermediate build are shown honestly and remain missing in the checklist. Store publication is a distribution step after a verified build, not evidence of feature completeness.

## Acceptance and delivery

1. Build a sideloadable debug APK and provide reproducible build instructions, dependency versions, and third-party notices.
2. Install Comet fixture manifests through URL input, share text, and cold/warm deep links. Retain bare, configured, protected, and combined prefixes after restart. Keep two distinct configurations independent.
3. Browse a catalog and request Comet streams for an IMDb movie, IMDb episode, and Kitsu episode, preserving resource matching and the exact IDs.
4. Play a fixture that redirects to range-enabled media, seek forward/backward, select subtitles, change stream, stop, and resume. Cover both redirect and proxy response behavior.
5. Play a controlled test torrent, exercising file selection, verified reads across piece boundaries and offsets above 2 GiB, seek reprioritization, unavailable pieces, cancellation, storage pressure, and cleanup. Include a test with container metadata near the end of the file and native loading checks for each packaged ABI.
6. Complete install, browse, search, episode selection, play, subtitle selection, and resume with a TV remote and with phone touch controls. Check focus restoration and process restart.
7. Confirm slow/broken addons, malformed responses, Comet notices, expired playback links, and unsupported codecs remain recoverable and do not disclose configured URLs in logs.

Unit/fixture tests run without private credentials. Android builds, instrumentation, and a controlled local torrent exercise are separate checks. A real Comet instance and physical Google TV playback are integration checks; report them as unverified until actually exercised. This aarch64 host lacks Java, Rust and the Android SDK, and Docker socket access was denied. Establish a working x86-64 native-build environment or compatible isolated userspace emulation; do not change host permissions or claim an APK exists merely because build scripts were written.

Deliver working builds incrementally: core integration plus addon/browser/direct-player foundation; native torrent and expanded playback; accounts/sync and integrations; profiles/downloads and remaining parity. The release is not considered Comet-compatible merely because a milestone installs its manifest. It is not considered feature-complete until the parity checklist and installed-app comparison are verified.
