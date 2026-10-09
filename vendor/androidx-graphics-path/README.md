# AndroidX graphics-path 1.0.1 native rebuild

The published 1.0.1 and current stable 1.1.0 AAR native libraries have 16 KiB LOAD
alignment but GNU_RELRO ends that are not 16 KiB aligned. This project rebuilds
only the native part of the already pinned 1.0.1 dependency with both Android
linker page-size flags. RELRO remains enabled; no ELF patching is used.

`native/` contains unmodified files from the exact 1.0.1 release commit
`8a05a22af450d589ef911d772a001a49dcb05b71`, linked by the official release page:

- https://developer.android.com/jetpack/androidx/releases/graphics#1.0.1
- https://android.googlesource.com/platform/frameworks/support/+/8a05a22af450d589ef911d772a001a49dcb05b71/graphics/graphics-path/src/main/cpp/
- https://developer.android.com/guide/practices/page-sizes#check-relro

`source-manifest.json` records source SHA256/Git blob IDs, the original Google
Maven AAR SHA256, and the upstream Apache license SHA256. Source/license hashes
and the original AAR are checked before each rebuild. All original copyright
headers, the full upstream license, and NOTICE.txt are retained. The rebuilt AAR
also bundles the license/notice as app assets.

`scripts/rebuild-graphics-path.py` builds API 28 ARM64, ARMv7, and x86_64 shared
libraries sequentially using the workspace NDK, native Clang 22.1.8, and the Rust 1.85.1 bundle's native LLD 19.1.7. It
preserves all non-JNI AAR entries byte for byte and replaces the JNI libraries
with real source builds. It validates ELF architectures, LOAD/RELRO alignment,
the original versioned JNI_OnLoad export, and Android-only DT_NEEDED entries.
It writes a provenance JSON beside the rebuilt AAR. No new libc++ shared runtime
or downloaded compiler is introduced.

The app retains the original POM requirements on AndroidX core 1.12.0 and Kotlin
stdlib 1.8.22. The latter is a minimum constraint on the existing stdlib graph
to avoid changing Kotlin plugin alignment through a new direct request. The
resolved non-graphics dependency coordinates remain unchanged.
