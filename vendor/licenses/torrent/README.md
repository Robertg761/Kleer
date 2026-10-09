# Pinned torrent native dependency notices

These files accompany libtorrent4j **2.1.0-39**, whose four exact Java/Android JAR
and three native-library hashes are recorded in `vendor/libtorrent4j/2.1.0-39.json`.
The playback AAR/APK includes this directory under `assets/third_party/torrent/`.
No upstream native dependency has been modified or rebuilt.

| Component embedded in the native dependency | Exact source | License/notice here |
| --- | --- | --- |
| libtorrent4j JNI wrapper | [v2.1.0-39](https://github.com/aldenml/libtorrent4j/tree/v2.1.0-39) | `libtorrent4j-MIT.txt`, complete upstream license including Alden Torres and FrostWire |
| libtorrent | [24a3adf35d3e689bde700371337aad61b160bafa](https://github.com/arvidn/libtorrent/tree/24a3adf35d3e689bde700371337aad61b160bafa) | `libtorrent-BSD-and-bundled.txt`, `libtorrent-COPYING.txt`, `libtorrent-source-notices.txt`, `libtorrent-puff.hpp`; BSD-3-Clause and included source notices |
| Boost | [1.90.0](https://archives.boost.io/release/1.90.0/source/boost_1_90_0.tar.gz) | `boost-1.90.0-BSL.txt`, BSL-1.0 |
| OpenSSL | [openssl-3.5.5](https://github.com/openssl/openssl/tree/openssl-3.5.5) | `openssl-3.5.5-Apache-2.0.txt`, Apache-2.0 |
| libdatachannel | [a4d3211da33bc1114ae50d2dd12f4186b67aaba4](https://github.com/paullouisageneau/libdatachannel/tree/a4d3211da33bc1114ae50d2dd12f4186b67aaba4) | `libdatachannel-MPL-2.0.txt`, `libdatachannel-source-notices.txt` |
| libjuice | [5948a4162d37bc213d6051b67ee2876ccc5a99a6](https://github.com/paullouisageneau/libjuice/tree/5948a4162d37bc213d6051b67ee2876ccc5a99a6) | `libjuice-MPL-2.0.txt`, `libjuice-source-notices.txt` |
| usrsctp | [fec583d54493f879d2ae44a743423bf8a04371ab](https://github.com/sctplab/usrsctp/tree/fec583d54493f879d2ae44a743423bf8a04371ab) | `usrsctp-BSD.txt`, `usrsctp-source-notices.txt`; BSD source notices |
| plog | [94899e0b926ac1b0f4750bfbd495167b4a6ae9ef](https://github.com/SergiusTheBest/plog/tree/94899e0b926ac1b0f4750bfbd495167b4a6ae9ef) | `plog-MIT.txt` |
| Android NDK static C++/compiler runtimes | [r29 / 29.0.14206865](https://dl.google.com/android/repository/android-ndk-r29-linux.zip) | `ndk-r29-NOTICE`, `ndk-r29-NOTICE-llvm`, `ndk-r29-NOTICE.toolchain`; complete upstream notices including LLVM exceptions and bundled third parties |

Provenance is based on the pinned wrapper's `swig/Jamfile`,
`swig/android-build/Dockerfile`, Android `b2-*.sh` and `config/android-*-config.jam`,
its libtorrent submodule, and the pinned libdatachannel `Jamfile`. These link
libtorrent and the C++ runtime statically, enable OpenSSL and WebTorrent, and link
libdatachannel with libjuice, usrsctp and plog. The OpenSSL build disables zlib;
media and WebSockets are disabled in libdatachannel. Consequently libsrtp and
nlohmann/json repository submodules are not identified as shipped dependencies.
`libdl.so`, `libm.so`, and `libc.so` are Android system dynamic dependencies,
not separately bundled libraries. A runtime DT_NEEDED list alone cannot identify
statically linked code.

The source links for **libdatachannel and libjuice above provide the unmodified
MPL-2.0 covered source code** corresponding to these binaries. Their full MPL
license and copyright notices are retained. The source notice excerpt files
preserve distinct copyright/license comment blocks verbatim, with original source
paths; `source-notice-provenance.json` records exact source archive SHA-256s.
Those excerpt files cover main library source/header directories, including
platform/feature-conditional code; their presence does not assert every such
conditional branch is in the Android binary. The complete libtorrent upstream
notice is also retained even where it describes non-Android code.

`ndk-r29-provenance.json` identifies the exact entries and hashes extracted from
the official r29 archive. The complete NDK notice files are deliberately a superset
of runtime notices: including a toolchain notice does not mean its tools are
shipped. The helper is built separately using this project's existing API28 NDK27
C toolchain; it does not link libtorrent or a C++ runtime.

`SHA256SUMS` records the accompanying notice files for reproducible review.
This inventory concerns the torrent dependency; the root third-party notices
retain the separate existing release-inventory status of the Rust core.
