# Maintained Kleer bridge

Baseline: `2a8083f1026603e7c49f104473340d110902a72c`. Original MIT license is retained. Root third-party notices record archive hashes.

- `Cargo.toml` selects the exact core revision already present in the baseline lockfile, `9a827fdd6f319ba3c22a96436c5f61292cb24ff1`, instead of tracking `development`. The active lockfile changes only Git source identifiers to match the explicit `rev`. The original is preserved as `Cargo.lock.upstream`. All package versions and registry checksums remain unchanged.
- Optional core analytics are disabled. The environment's required analytics methods return an empty future/null context; no analytics emission or batch-sending JNI export is used.
- The library builds as `cdylib`, the appropriate JNI artifact, rather than a Rust `dylib` and unused static archive.
- `Core_snapshotNative` serializes actual upstream model fields to JSON. It does not implement a replacement model.
- `Core_closeNative` takes and drops both Tokio executors, cancelling in-flight work and joining workers before clearing storage/class JNI global refs and the upstream runtime. Executors are recreated by initialize. Core must have a single owner; Kotlin serializes lifecycle calls and prevents simultaneous hosts.
- The JNI panic hook emits only a static redacted message. No upstream tracing subscriber is installed, and `AndroidEnv::log` discards raw diagnostics because URLs/profile data can contain credentials. Snapshot output is private and must never be logged.
- Android log linking is declared explicitly for Android targets.

The original multiplatform Gradle project remains as provenance. Kleer's modern Gradle project compiles a small JNI-compatible Kotlin surface with the original `Storage` result ABI and the Rust source directly; it does not execute the archived Gradle/protobuf plugin stack. Runtime event bytes and action protobuf exports remain available for the next facade milestone.

Lifecycle caveat for the next action milestone: shutdown cancels unfinished effects. Persisted write completion/flush semantics must be tested when asynchronous state-changing actions are exposed. This foundation only exposes initialization and snapshots.
