# Native torrent playback validation

Kleer's development source now includes a native torrent session, verified-piece reader, Media3 integration, magnet/file imports and local imported-video history. This is **implemented but unverified as a complete playback feature**. Rendered torrent playback, the full phone/TV journey, live Comet and physical-device codec behavior have not passed acceptance.

## Accepted foundations

- Pinned libtorrent4j 2.1.0-39 and the owned JNI piece-copy helper are packaged for ARM64, ARMv7 and x86_64. Actual Android copy tests passed. APK inspection checks upstream native hashes, notices, ZIP alignment and the required ELF alignment.
- The verified-piece reader covers file selection, shared/final pieces, offsets above 2 GiB, cancellation and bounded cache/lookahead. Its six actual Android DataSource tests passed, including Media3's requested-length and out-of-range contracts.
- Imported media has a facade-issued identity and encrypted registry. Real host JNI tests cover native local metadata, 90-second resume across core restart, rejected bindings, cancelled startup and persistence recovery. Host JNI evidence is not an Android process-restart result.

## Integrated development snapshot

The October 9 integrated snapshot at source `a056135` plus the recorded working-tree changes produced these artifacts:

| Artifact | SHA-256 |
| --- | --- |
| App debug | `b485fe3d9dc0e232f3c609693b32120faaf990960610960bb833f7ae1bf28e4b` |
| Playback Android test | `82e8a7786cbaf75e9fc8250fbf45c4491edf509d19470adb0bacd25901c2cc2b` |
| App Android test | `b05f256529818c349e3ccbfa95db687e60944e82ff4bd0255f627e350036ae1d` |

That snapshot passed 33 core/host-JNI, 106 playback and 38 app JVM tests, with no failures or skips. The app and both Android test packages assembled; all twelve packaged native libraries passed the ABI/alignment inspection. Local immutable evidence and source hashes are under `.superpowers/evidence/torrent-task34/`. These artifacts are test snapshots, not a completed release.

Actual ARM64 Android 14 execution completed nine selected tests: six passed and three failed. Passed: exact private torrent/HTTP subtitle routing, system Stop releasing native/storage ownership, app/system pause-resume coordination, and three import input/bounded-document tests. The two remaining player tests failed in test setup because MockWebServer URL construction performed DNS on the main thread; those calls have been moved outside the main-thread blocks and await rerun.

The native session test progressed through byte-correct first reads, cancelled-flight isolation and an automatic disjoint piece-window read, then timed out during peer-pause recovery. Pinned-source inspection identified the default 60-second reconnect floor. The subsequent fix uses a five-second floor with native failure backoff and connection limits retained; the original 30-second test deadline now requires automatic recovery without a manual peer reconnect. The fixed test passed on Android in **11.189 seconds**, including EOF and native/storage cleanup. The reviewed session layer is committed as `a8230d5`.

The imported-history review also found a race between progress retry and reopening. The controller now publishes one acknowledgment for the entire shutdown/retry, and import selection waits for it before reading core history. A failed final Report or Stop prevents stale reopening. Independent source review accepted the aggregate and its cancellation settlement; all 41 controller regressions pass, including cancellation before the retry body starts.

## Follow-up snapshot

The next frozen build passed **33 core/host-JNI, 109 playback and 38 app JVM tests**, with no failures or skips. The newly added rendered phone/TV and surface-free decoder journey tests compile. Native packaging inspection passed again. Local evidence and exact source hashes are in `.superpowers/evidence/torrent-journey/`.

| Artifact | SHA-256 |
| --- | --- |
| App debug | `71512cf37b74a990d680411bc1da9b9cde9832d3d50c6ab53f5a1a4e92593856` |
| Playback Android test | `c092c7ef243da14a68f5964f67014b6c970b6ecd231538ee4d2d82f40ebc82d7` |
| App Android test | `297dd5d1dda7374ea494a9b82aabe7facebf216cfab44a164810de18a6890d27` |

Actual Android execution of this snapshot completed seven selected tests: the complete native session, player preparation and three MediaSession tests passed; both new decoder journeys timed out before player creation. The test fixture incorrectly marked its torrent private, which disables the pinned library's peer metadata exchange needed by hash-only startup. The subsequent snapshot below corrects this fixture. This is not a rendered-frame or completed phone/TV acceptance result.

## Current import and decoder snapshot

The corrected build passed **34 core/host-JNI, 113 playback and 39 app JVM tests** with no failures, errors or skips. Eleven real native-core source-selection cases establish URL precedence and fallback without changing the opaque addon descriptor. New actual Activity tests cover incoming documents/magnets, explicit Open, configuration recreation, metadata cancellation/cleanup and saved import reopening. They use class/lifecycle monitoring because the app clears consumed intent data. The 90-second reopen position is established through acknowledged core commands as fixture setup; it is not decoded-playback evidence.

| Artifact | SHA-256 |
| --- | --- |
| App debug | `44042df244f8e002c85be1d599f4e4e2a0d91923de312eb6b00e4fd77691d48e` |
| Playback Android test | `088a848f79a4800a6a9eb3c37ba683fc1b5e1aca0b3fece8bf5d4bb5926e6ccb` |
| App Android test | `4405476426777cfc08c5e80bbac90c3bd1beff5790a751f67d61a848a85de2d9` |

All three APKs assembled and both native-bearing packages passed ABI/alignment inspection. Exact sources, test XML and build logs are frozen in `.superpowers/evidence/torrent-import-journey/`. Both actual Android decoder tests passed in **19.626 seconds**: hash-only metadata acquisition, unavailable-piece recovery, EOF metadata extraction, actual audio decoder/output buffers, a 90-second seek and core progress, cancellation and native/cache cleanup. These tests have no video surface and do not establish rendered video.

The optimized unsigned release also assembled and passed all twelve native-library packaging checks and JNI class-retention inspection. Its SHA-256 is `f7e1fc784c973b98dc8991253f4db7c3ffcad3ef1ec575b083154205bd2ccc82`; it is not signed for installation or runtime-tested.

## Actual import Activity acceptance

All three import methods have now passed against the unchanged production APK `44042df…`. Each method ran in a fresh instrumentation process with disposable app/test data:

| Scenario | Test APK SHA-256 | Result |
| --- | --- | --- |
| Cold document, warm document/magnet, explicit Open, Activity recreation and metadata release | `7e4b482a01cd02a79b248ccb7b91a2bec303dbf2dacb7e5b2226db7d44c4f603` | 1 passed, 11.32 s |
| Cancel during metadata resolution, reject late tracker response, open a subsequent document | Same `7e4b482a…` | 1 passed, 7.742 s |
| Register import, return, recreate Activity and reopen with native core history at 90 seconds | `00eef194ab5a16bf3399d5a199654f9d2bd76075e2b49f12cc2257b867157523` | 1 passed, 16.67 s |

The final test-only change affects document fixture setup; the already-passing magnet/history method was not repeated. Exact source hashes and runtime results are retained in `.superpowers/evidence/torrent-import-clock/` and `torrent-import-grant/`. The corrected document fixture verifies that the target lacks generic read permission, receives the exact URI grant, does not read before Open, and loses the grant after cleanup. Both owned packages and native cache directories were cleaned; the VM was stopped.

Earlier failures exposed three test infrastructure problems: a separate provider process without Kotlin runtime, coroutine waits that did not advance Compose's controlled frame clock, and an unrestricted provider whose explicit URI grants Android correctly omitted. The fixture now uses Java, Compose-aware waits and protected reads. Original actions, success predicates and deadlines remain intact. The earlier crashed run is incomplete evidence, never a pass. Independent review accepted these fixes and the integrated production source.

These are real Activity/Compose/provider/native-core journeys with configuration recreation. They do not establish OS process-death recovery, multi-file UI selection, TV remote traversal or rendered video. The saved 90-second position is explicit native-core fixture setup, not 90 seconds of decoded playback. Failure screenshots were captured after test cleanup; the older `/dev/tty` hierarchy captures contain command errors and are not valid UI evidence.

## Remaining gates

- Run the controlled addon-to-torrent journey with EOF metadata, unavailable-piece recovery, cancellation and direct/torrent replacement at 90 seconds. A surface-free audio decoder probe is separate from the required rendered-frame checks.
- Run the complete touch and actual TV UI-mode/D-pad journeys, multi-file import selection and process-death recovery. The passing Activity recreation tests do not prove OS process restart or a physical TV remote.
- Retain exact source/artifact/device results and independent whole-plan review before marking the feature verified. No live Comet credentials or physical Google TV device have been exercised.

The broader [Stremio parity checklist](../stremio-parity.md) remains required. The separate [foundation validation record](foundation.md) retains its own immutable artifact and outstanding rendered/process-restart gates.
