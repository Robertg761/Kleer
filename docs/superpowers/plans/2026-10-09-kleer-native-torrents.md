# Kleer native torrent playback implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Play Comet torrent sources on Android and Google TV through the same explicit source-selection flow as direct video.

**Architecture:** Keep the existing core descriptors and playback controller authoritative. A single libtorrent4j session supplies verified pieces to a seekable Media3 DataSource. Copy alert buffers synchronously through a small JNI helper; neither the player nor the UI reads sparse torrent files directly.

**Tech Stack:** Kotlin, Media3 1.5.1, libtorrent4j 2.1.0-39, a C JNI helper, existing Android API 28 toolchain and deterministic local media fixtures.

**Spec:** [Android/TV design, Direct torrent playback](../specs/2026-10-09-kleer-android-tv-design.md#direct-torrent-playback). This plan implements P06 and the torrent part of the user's Comet flow; the remaining [parity requirements](../../stremio-parity.md) remain mandatory.

## Global constraints

- Android 9 and later, minimum SDK 28; device ABIs `arm64-v8a` and `armeabi-v7a`, emulator ABI `x86_64`.
- Java and native libtorrent4j artifacts must use exactly version `2.1.0-39`; preserve license notices and verify native 16 KB alignment.
- Addon IDs, torrent info hashes, explicit file indexes, tracker sources and configured URLs remain opaque through the core boundary. No media request before explicit selection.
- Read only verified pieces. A native alert pointer must never escape its callback; copy bytes before returning.
- One active torrent session. Closing a Media3 reader does not stop that session; stopping or replacing playback cancels it and releases storage before deleting files.
- Sparse app-private storage, bounded lookahead and a low-space stop threshold of 128 MiB plus pending-write headroom. No whole-file preallocation or background seeding after stop.
- No privileged host setup, cloud resource creation, public tracker dependence in tests or personal credentials. Missing Android/hardware execution stays explicit.

## Review focus

1. Invalid explicit file index must fail instead of silently selecting another file (Task 2).
2. Byte offsets above 2 GiB, shared boundary pieces and short final pieces must return exact bytes (Tasks 1–2).
3. A seek or stopped reader must cancel its wait without cancelling a newer reader/session (Tasks 2–3).
4. Low storage and failed native removal must not delete files still owned by libtorrent (Task 3).
5. Torrent startup failure and source replacement must retain current core progress and recover through the existing picker (Task 4).

## Task 1: Pinned native dependency and owned piece buffers

**Files:** modify `playback/build.gradle.kts`, `THIRD_PARTY_NOTICES.md`; create `playback/consumer-rules.pro`, `playback/src/main/cpp/piece_copy.c`, `playback/src/main/java/app/kleer/playback/torrent/NativePieceCopy.kt`, `scripts/build-torrent-jni.sh`, `playback/src/androidTest/java/app/kleer/playback/torrent/NativeTorrentTest.kt` and a local controlled-torrent fixture under `fixtures/torrents/`.

**Interfaces:** `NativePieceCopy.copy(pointer: Long, length: Int): ByteArray` accepts a live read-piece alert buffer only. It checks null/negative/oversize inputs and copies at most 32 MiB. JNI symbols are retained under shrinking. Later session code calls it synchronously from the alert callback.

- [x] Resolve the exact Java and three Android ABI artifacts from Maven Central. Record hashes/licenses, inspect ELF dependencies and LOAD alignment, and fail packaging if an ABI is missing or mismatched. Do not substitute a newer version.
- [x] Add a native test that seeds original repository fixture bytes locally, downloads into a separate private directory, requests a verified piece and asserts `assertContentEquals(expected, copied)`. Disable DHT, LSD, UPnP and external trackers for this test. Demonstrate failure before adding the JNI copier.
- [x] Implement the C copier and reproducible three-ABI build with the existing workspace toolchain. Keep the native dependency and helper independent of core JNI.
- [x] Run byte-exact native loading/copy validation early. Android execution is required for final acceptance; if temporarily unavailable, a real desktop libtorrent/JNI run is supplemental evidence and must be labeled separately. Compile Android instrumentation and inspect all packaged libraries.
- [x] Review and commit the dependency, helper, controlled fixture and provenance together.

## Task 2: Verified piece reader and bounded seek window

**Files:** create `playback/src/main/java/app/kleer/playback/torrent/TorrentModels.kt`, `PieceReader.kt`, `TorrentDataSource.kt`; tests `playback/src/test/java/app/kleer/playback/torrent/PieceReaderTest.kt` and `TorrentSelectionTest.kt`.

**Interfaces:** `TorrentFile(index: Int, path: String, offset: Long, size: Long)`; `TorrentLayout(pieceLength: Int, totalSize: Long, files: List<TorrentFile>)`; `selectTorrentFile(layout: TorrentLayout, explicitIndex: Int?): TorrentFile`. `VerifiedPieceSource` exposes `suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray`, `fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int)` and `fun cancelReader(readerId: Long)`. `PieceReader` owns reader cancellation and maps selected-file offsets to verified piece slices. `TorrentDataSource.Factory` creates Media3 readers sharing the session source.

- [x] Add failing selection tests: explicit index wins, negative/out-of-range indexes fail, absent index selects largest recognized video, and no video fails clearly. File paths are display metadata, never trusted as paths for arbitrary host writes.
- [x] Add byte assertions across shared boundary pieces, final short pieces, zero-length reads/EOF, unknown DataSpec length and positions above `2_147_483_648L`. Reject overflow/out-of-range positions before calling native APIs.
- [x] Add cancellation tests where reader A is closed during an unavailable-piece wait, reader B then succeeds, and A's delayed callback cannot fill B's read. Assert unavailable pieces never return zeros or partial unverified disk data.
- [x] Implement a bounded verified-piece cache with a 16 MiB target and at most one oversized piece up to 32 MiB; keep transient copying bounded and reject larger advertised pieces with a typed error. Prioritize the current piece plus at most 8 MiB of lookahead, clearing obsolete deadlines/priorities on seeks.
- [x] Run focused JVM tests and Android DataSource compilation, then review and commit. These tests verify offset/cancellation logic independently of public peers.

## Task 3: Single native session and storage lifecycle

**Files:** create `playback/src/main/java/app/kleer/playback/torrent/TorrentSession.kt`, `TorrentStorage.kt`, `TorrentSource.kt`; tests `TorrentSessionTest.kt`, `TorrentStorageTest.kt` and expand `NativeTorrentTest.kt`.

**Interfaces:** `TorrentSource` parses existing `StreamDescriptor` infoHash/fileIdx/sources plus magnet and local torrent input without logging private values. `TorrentSession` implements `VerifiedPieceSource`, exposes typed finding-peers/buffering/ready/stalled/failure state, `pause()`, `resume()` and suspending `close()`. `TorrentStorage` allocates a session directory in app-private cache and checks actual free bytes before/during writes.

- [x] Add failing state tests for metadata arrival, invalid file selection, native read errors, stalled peers, pause/resume, replacement and cancelled startup. Delay callbacks after close and assert they cannot revive a closed session.
- [x] Add low-space tests at `128 * 1024 * 1024` bytes plus bounded pending-write headroom. Assert storage error stops downloads, and deletion occurs only after native remove/storage-release acknowledgement. Failed release retains files for safe next-launch cleanup.
- [x] Implement sparse storage, nonselected-file priorities with required shared boundary pieces, explicit reader deadlines, synchronous owned alert copying and one active native session. Pause limits new work; stop disables continuing torrent/seed activity.
- [x] Extend the local native test to multiple files, an explicit non-largest selected file, end-of-file seeks, peer loss/recovery, cancellation and cleanup. Use original fixtures and local peers only.
- [x] Run focused logic and native tests, compile all ABI integrations, then review and commit. Record any runtime prerequisite separately.

## Task 4: Player integration and Comet torrent build

**Files:** modify `playback/src/main/java/app/kleer/playback/Media3Engine.kt`, `PlaybackController.kt`, `PlaybackService.kt`, `app/src/main/java/app/kleer/player/PlayerScreens.kt`, `app/src/main/java/app/kleer/browse/DetailScreens.kt` and input handling as needed; create `app/src/androidTest/java/app/kleer/TorrentJourneyTest.kt`; update build inspection, `README.md`, `docs/validation/torrents.md` and parity evidence.

**Interfaces:** preserve existing `SelectedStream`, exact parent/video identity, typed core command results and application-owned playback lifecycle. Route direct URLs through the existing HTTP source and torrent sources through `TorrentDataSource`. Subtitle fetching retains the HTTP factory and never mistakes subtitle URLs for torrent readers.

- [x] Add regressions that a torrent source starts only after explicit selection, cancellation returns to sources, unsupported/error states retain resume position, and replacing direct↔torrent at `90_000L` preserves that position and rejects stale callbacks.
- [x] Implement finding-peers/buffering/stalled text with focusable Cancel/recovery, source readiness, pause/seek/stop and normal Media3 controls. Add magnet/torrent-file import through Android's document/intent APIs without requiring broad storage permissions.
- [ ] Exercise the complete fixture addon→catalog→torrent choice→decode→seek→source switch→stop journey on phone/TV configurations. Include media whose metadata lies near EOF and an unavailable piece. Check native source shutdown and private-file cleanup.
- [x] Produce and inspect the APK, record artifact hash and exact device/native test evidence. Mark Comet torrent compatibility only to the level actually exercised; private Comet services and hardware codec behavior remain unverified until tested.
- [x] Independent whole-plan review and fixes precede delivery. Other playback engines, Usenet, accounts, casting, profiles and remaining parity continue in their own focused plans.

Task 4 remains incomplete: the full rendered phone/TV journey above has not passed. The [validation record](../../validation/torrents.md) separates source review, host tests, surface-free Android decoder tests and pending rendered/device acceptance.

## Primary references checked

- [Pinned libtorrent4j release and minimum Android API](https://github.com/aldenml/libtorrent4j/releases/tag/v2.1.0-39).
- [Pinned Java/ABI artifact and shrinking guidance](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/README.md).
- [ReadPieceAlert pointer lifetime/API](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/alerts/ReadPieceAlert.java).

Self-review: the four tasks cover the design's torrent selection, verified reads, callback ownership, bounded storage, cancellation and controlled fixture requirements. The existing foundation remains the prerequisite for integration; P07–P24 are not waived by this plan.
