# Maintained Kleer bridge

Baseline: `2a8083f1026603e7c49f104473340d110902a72c`. Original MIT license is retained. Root third-party notices record archive hashes.

- `Cargo.toml` selects the exact core revision already present in the baseline lockfile, `9a827fdd6f319ba3c22a96436c5f61292cb24ff1`, instead of tracking `development`. The active lockfile changes only Git source identifiers to match the explicit `rev`. The original is preserved as `Cargo.lock.upstream`. All package versions and registry checksums remain unchanged.
- Optional core analytics are disabled. The environment's required analytics methods return an empty future/null context; no analytics emission or batch-sending JNI export is used.
- The library builds as `cdylib`, the appropriate JNI artifact, rather than a Rust `dylib` and unused static archive.
- `Core_snapshotNative` serializes actual upstream model fields to JSON. It does not implement a replacement model.
- `Core_closeNative` takes and drops both Tokio executors, cancelling in-flight work and joining workers before clearing storage/class JNI global refs and the upstream runtime. Executors are recreated by initialize. Core must have a single owner; Kotlin serializes lifecycle calls and prevents simultaneous hosts.
- The JNI panic hook emits only a static redacted message. No upstream tracing subscriber is installed, and `AndroidEnv::log` discards raw diagnostics because URLs/profile data can contain credentials. Snapshot output is private and must never be logged.
- Android log linking is declared explicitly for Android targets.

The original multiplatform Gradle project remains as provenance. Kleer's modern Gradle project compiles a small JNI-compatible Kotlin surface with the original `Storage` result ABI and the Rust source directly; it does not execute the archived Gradle/protobuf plugin stack. Runtime event bytes and action protobuf exports remain available alongside the implemented JSON action facade.

The foundation exposes initialization, snapshots and actions. Shutdown cancels unfinished effects, then flushes authoritative profile/library/streams; asynchronous persistence failures and matching successful completion events are covered by native regression tests.

## Task 2 private facade (2026-10-09)

- Added validated JSON action dispatch into the same upstream `RuntimeAction` model; no Kotlin protocol/library engine. Snapshot adds addon preview, remembered streams and matching raw stream sidecars. Sidecars apply only to fetched stream resources; metadata-embedded streams retain their own payloads even when the provider/type/video request identity matches.
- Kotlin facade uses AndroidKeyStore AES-GCM storage under noBackupFilesDir. The legacy File host overload is retained only for supplemental foundation tests. No HTTP disk cache is installed. Network/JSON failures and diagnostics are redacted.
- Close first cancels/joins workers, then synchronously writes authoritative profile/library/streams while storage remains connected. This prevents short-session progress loss and stale asynchronous writes racing shutdown. Storage failure is surfaced after resources are released.
- Raw stream JSON is observed from the same HTTP response only for registered addon stream requests. Registration and projection share upstream's URL builder. Store bound: 32 requests, 2 MiB response JSON, 512 rows each; per-request tickets reject stale completions, failures clear prior content, close clears all secrets. Source-less notices, duplicate provider choices and future stream fields retain original order. The typed upstream result remains routing/loading/error authority.
- Generated protobuf code now uses Cargo OUT_DIR and runtime CARGO_MANIFEST_DIR so independent checkouts cannot write generated source into each other through reused build-script artifacts.
- `vendor/stremio-core` is the exact existing pinned revision plus the minimal maintained patch documented there. Cargo patch paths replace only three git source identities (core/derive/watched-bitfield); no versions or registry checksums change.


## Task2 review corrections

- Native runtime CoreEvent handling retains only bounded (16 maximum, deduplicated by fixed source kind) sanitized error state. Snapshot polling projects fixed operation/category/source labels; no raw event protobuf, source IDs, URLs or error text crosses a JNI event callback. A matching successful persistence/action event clears its prior error; unrelated successes do not. Async persistence failures are separate from synchronous typed dispatch outcomes.
- Executors join before the final raw-stream/error-state clear, so follow-on effects cannot repopulate private sidecars after close.
- Same-request generation protection resides in the maintained pinned core's loadables and Internal results (see its patch notice); raw-stream sidecar tickets continue protecting original response capture.

## Android linker input tracking (2026-10-09)

- The bridge's tiny `build.rs` declares the workspace Android compiler wrapper and environment script as Cargo inputs. Wrapper-only linker corrections now invalidate the bridge artifact and relink JNI; unchanged inputs retain Cargo's cache. The wrapper supplies both maximum and common 16 KiB page sizes so 64-bit GNU_RELRO ends are aligned as required by current Android guidance.

## Native import metadata/history (2026-10-09)

- JSON Player loads validate the maintained core's strict local metadata/source/request identity before runtime dispatch. A bounded raw single-video list check precedes legacy metadata deserialization, so duplicate video normalization cannot conceal ambiguous input. Rejection uses the existing sanitized IllegalArgumentException boundary.
- Existing protobuf Player selection conversion supplies `local_meta: None`; no protobuf schema or legacy client behavior changes. App imports use the existing JSON JNI path. Player/library snapshots remain native state, not synthesized Kotlin progress.

## Snapshot revision (2026-12-09)

- `Core_revisionNative` returns a counter raised after every synchronous JSON dispatch and every runtime event (new model state from an effect, a recorded runtime error), always after the change is in place. Kotlin reads it before a snapshot and skips the snapshot while it stands still, so a settled model costs one JNI call per poll instead of a whole-model JSON string (about half a megabyte with Home's catalogs loaded). A Kotlin build running against an older library without the symbol falls back to whole snapshots.
