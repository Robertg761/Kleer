# Third-party notices

Kleer includes the Stremio Rust core and its maintained JNI bridge. Source reuse does not imply endorsement or permission to use hosted accounts/services.

| Component | Source/version | License |
|---|---|---|
| Stremio Kotlin/JNI bridge | https://github.com/Stremio/stremio-core-kotlin commit `2a8083f1026603e7c49f104473340d110902a72c` | MIT, Copyright © 2019 SmartCode OOD; full text at `vendor/stremio-core-kotlin/stremio-core-kotlin/LICENSE.md` |
| Stremio core | https://github.com/Stremio/stremio-core commit `9a827fdd6f319ba3c22a96436c5f61292cb24ff1` | MIT, upstream `LICENSE.md` retained at `vendor/stremio-core-kotlin/CORE_LICENSE.md` |
| Gradle wrapper | Gradle 8.9 (wrapper bootstrap from pinned bridge) | Apache-2.0, https://github.com/gradle/gradle/blob/v8.9.0/LICENSE |
| AndroidX, Compose, Compose for TV | Exact versions in `gradle/libs.versions.toml` | Apache-2.0; https://android.googlesource.com/platform/frameworks/support/ |
| AndroidX graphics-path | Published 1.0.1 API/resources; native source release `8a05a22af450d589ef911d772a001a49dcb05b71`, rebuilt for 16 KiB RELRO | Apache-2.0; complete license, notices and checksummed source provenance in `vendor/androidx-graphics-path/`; bundled in APK assets |
| Kotlin | 2.0.21 | Apache-2.0; https://github.com/JetBrains/kotlin |
| Sparkle (macOS updates) | [2.11.1](https://github.com/sparkle-project/Sparkle/releases/tag/2.11.1) | MIT and bundled dependency notices in `Kleer.app/Contents/Resources/Sparkle-LICENSE.txt` |
| AndroidX Media3 (ExoPlayer, HLS, DASH, UI, session, OkHttp data source) | 1.5.1 | Apache-2.0; https://github.com/androidx/media |
| Media3 FFmpeg audio extension (`decoder_ffmpeg` Java and JNI glue) | Media3 tag `1.5.1`, commit `76088cd6af7f263aba238b7a48d64bd4f060cb8b`, vendored unmodified (video renderer omitted) | Apache-2.0; checksummed source provenance in `vendor/media3-decoder-ffmpeg/source-manifest.json` |
| FFmpeg (libavcodec, libavutil, libswresample; audio decoders only) | Tag `n6.0.1`, commit `c41ff724ede7da657762d61097e26fac296c53bf`, built by `scripts/build-ffmpeg.sh` | LGPL-2.1-or-later (configured without `--enable-gpl` or `--enable-nonfree`); full text bundled as `FFMPEG_LGPL-2.1.txt` |
| AndroidX DataStore preferences | 1.1.7 | Apache-2.0; https://android.googlesource.com/platform/frameworks/support/+/androidx-main/datastore/ |
| Coil (Compose artwork loading) | 2.7.0 | Apache-2.0; https://github.com/coil-kt/coil |
| OkHttp | 4.12.0 | Apache-2.0; https://github.com/square/okhttp |
| ZXing core (configuration QR) | 3.5.3 | Apache-2.0; https://github.com/zxing/zxing |
| Kotlin coroutines / serialization JSON | 1.9.0 / 1.7.3 | Apache-2.0; https://github.com/Kotlin/kotlinx.coroutines and https://github.com/Kotlin/kotlinx.serialization |
| Manrope (UI typeface, variable weight) | https://github.com/google/fonts `ofl/manrope/Manrope[wght].ttf`, bundled as `app/src/main/res/font/manrope.ttf` | SIL Open Font License 1.1; full text at `vendor/licenses/MANROPE-OFL.txt`, bundled in APK assets |

The APK bundles this inventory and the complete core, JNI bridge and protobuf bridge MIT notices under `assets/third_party/`. It also includes the Apache-2.0 license text retained at `vendor/licenses/APACHE-2.0.txt`. The primary Android library license declarations are available in their pinned Maven POMs; ZXing inherits its declaration from the ZXing parent POM. The bundle is built from these tracked files, and the distribution exporter checks their bytes against the APK contents.

The Rust transitive dependency inventory and versions are in `vendor/stremio-core-kotlin/Cargo.lock`; `Cargo.lock.upstream` is the byte-for-byte baseline. Preserve crate license notices when redistributing release artifacts. A full release dependency notice bundle is still required before distribution beyond development.

FFmpeg is linked statically into its own replaceable shared library, `libffmpegJNI.so`. Its complete corresponding source is the upstream commit above, fetched and checked by commit hash; `scripts/build-ffmpeg.sh` holds the exact configuration (enabled decoders: AC-3, E-AC-3, DTS, TrueHD/MLP, FLAC, ALAC, Vorbis, Opus, µ-law and A-law PCM) and link flags, so the library can be rebuilt or replaced. Some of these codecs may be covered by patents in some countries; review before distributing release builds.

Archive provenance (SHA-256):

- Bridge: `https://codeload.github.com/Stremio/stremio-core-kotlin/tar.gz/2a8083f1026603e7c49f104473340d110902a72c` → `5f51233e7ced86d66aa9ddcee13b15124de90109a10fd4e12c107dc44c30d564`.
- Core: `https://codeload.github.com/Stremio/stremio-core/tar.gz/9a827fdd6f319ba3c22a96436c5f61292cb24ff1` → `d54651ae9322be6c07b05735daa32bf1db24b0baf9e13f2346bcf97eade37232`. The exact archive source is retained at `vendor/stremio-core`, with the minimal maintained patch described in its `KLEER_PATCHES.md`.

Maintained bridge changes are documented in `vendor/stremio-core-kotlin/KLEER_PATCHES.md`. Optional core analytics are disabled.
## Native torrent playback

The exact Java, ARMv7, ARM64 and x86_64 libtorrent4j artifacts are pinned to
**2.1.0-39**. `vendor/libtorrent4j/2.1.0-39.json` records their Maven coordinates,
SHA-256s and embedded library SHA-256s; the build verifies the complete set.
The JNI wrapper is MIT, while the static native dependency also contains
libtorrent (BSD and bundled notices), Boost 1.90.0 (BSL-1.0), OpenSSL 3.5.5
(Apache-2.0), libdatachannel and libjuice (MPL-2.0), usrsctp (BSD), plog (MIT),
and NDK static runtime code. Complete primary licenses, source notices, pinned
MPL covered-source links, build provenance and notice hashes are retained in
`vendor/licenses/torrent/README.md` and adjacent files and bundled under
`assets/third_party/torrent/`. This is separate from the existing Rust release
inventory status above. The controlled torrent/media fixture is original CC0
material and contains no public trackers.
