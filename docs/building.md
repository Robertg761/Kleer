# Building Kleer

The build uses workspace-local Java, Rust, Android SDK/NDK, QEMU, and caches. It needs no Docker access, root, host package installation, or changes to global Java/Rust configuration. The current bootstrap supports this project's **Arch Linux ARM aarch64** host. It requires the host's native Clang/LLVM tools, including `llvm-strip` and `llvm-objcopy` (verified with 22.1.8), Python 3.12+, curl, ar, tar, and the system libraries used by the extracted Arch ARM packages.

```sh
scripts/android-build.sh bootstrap
scripts/android-build.sh doctor
scripts/android-build.sh assemble
```

`bootstrap` verifies every downloaded archive against `scripts/toolchain-downloads.json`, installs below `.toolchains/`, and runs the doctor. That directory is ignored by Git. Rustup installs pinned Rust plus all three Android standard libraries without changing the shell profile. The first build needs network access for locked Cargo dependencies and Gradle/Maven artifacts. Do not remove `.toolchains/` during a build.

Development native builds consistently default to `CARGO_PROFILE_RELEASE_LTO=false`, `CARGO_PROFILE_RELEASE_DEBUG=0`, and `CARGO_BUILD_JOBS=2`. These defaults apply both to direct scripts and Gradle-triggered Cargo builds, avoiding an unexpected full LTO rebuild when switching commands. They leave the pinned upstream Cargo manifests unchanged. Explicit environment values override each default, for example:

```sh
CARGO_PROFILE_RELEASE_LTO=true CARGO_PROFILE_RELEASE_DEBUG=1 CARGO_BUILD_JOBS=4 scripts/android-build.sh native
```

Changing these profile values can trigger a Cargo rebuild and increases memory requirements. Host JNI verification uses Gradle `--rerun-tasks` after every native rebuild, because the native shared library is built outside Gradle's test inputs; a previous up-to-date result cannot substitute for executing the rebuilt core.

## Versions and host compatibility

| Component | Version / execution |
| --- | --- |
| Java | Eclipse Temurin 17.0.16+8, native Linux ARM64 |
| Gradle | 8.9, wrapper distribution checksum pinned |
| Android Gradle Plugin | 8.7.3 |
| Kotlin / Compose compiler plugin | 2.0.21 |
| Compose BOM | 2024.12.01 |
| Android platform / build tools | API 35 revision 2 / 35.0.0 |
| Android minimum API | 28 |
| NDK | r27c, 27.2.12479018 |
| Rust | 1.85.1, native Linux ARM64 |
| C compiler / archiver | Host Clang and llvm-ar 22.1.8 |
| Android linker | Native LLD bundled with Rust 1.85.1 |
| x86 tool execution | QEMU user 11.1.1, native Linux ARM64 |
| x86 userspace libraries | Debian 12 glibc 2.36 / GCC runtime 12 / zlib 1.2.13 |
| Device bridge | Arch ARM android-tools 37.0.0 native adb |

Google's Linux aapt2 and zipalign are x86_64 executables. The wrappers run these via workspace QEMU and an extracted x86 glibc loader. Java, Gradle, Cargo, and Rust run natively. Android C/Rust linking uses native Clang with its matching built-in headers, the NDK's Android sysroot and compiler runtime libraries, and native LLD; it does not attempt to execute the NDK's x86 Clang. The wrapper discovers the native headers with `clang -print-resource-dir` and excludes the NDK's older Clang 18 headers, whose intrinsic builtins are incompatible with host Clang 22. It retains the NDK resource directory for Android compiler-rt. Every native link requests both 16 KiB maximum and common page sizes, aligning LOAD segments and GNU_RELRO ends. Cargo tracks the wrapper/environment scripts so wrapper-only corrections relink the bridge. The app rebuilds only the pinned AndroidX graphics-path 1.0.1 JNI source with the same flags; its published classes/resources and dependency versions are retained. Checksums and full license provenance are in `vendor/androidx-graphics-path/`. The doctor actually compiles and links a shared Android C library for all three ABIs, executes Java/Rust/aapt2, and fails if a prerequisite is absent or incompatible.

The SDK archives were checked against Google's published SHA-1 repository metadata before recording their SHA-256 digests. Temurin and Rustup SHA-256 values came from their release metadata. Arch package digests came from the installed Pacman repository database; those mirror downloads use HTTP but are verified against the pinned SHA-256 before extraction. Debian package digests came from Debian's HTTPS package index. Mutable mirrors may eventually remove a pinned artifact; bootstrap fails explicitly instead of silently substituting a version.

Sources: [Android SDK repository metadata](https://dl.google.com/android/repository/repository2-1.xml), [Temurin release](https://github.com/adoptium/temurin17-binaries/releases/tag/jdk-17.0.16%2B8), [Rustup 1.28.2](https://static.rust-lang.org/rustup/archive/1.28.2/aarch64-unknown-linux-gnu/rustup-init.sha256), [NDK other build systems](https://developer.android.com/ndk/guides/other_build_systems), [Android page sizes](https://developer.android.com/guide/practices/page-sizes).

Gradle invokes the NDK's absolute `llvm-strip` and `llvm-objcopy` paths for native libraries and release symbol metadata. Bootstrap replaces those two paths with links to the host's native `/usr/bin` LLVM tools, which support all three Android ELF architectures. It preserves Google's original binary and strip symlink under the adjacent `.kleer-original/` directory, restoring them from the verified NDK archive on every bootstrap replay without writing through installed symlinks.

## Commands and evidence boundaries

| Command | What it checks |
| --- | --- |
| `doctor` | Tool execution and real cross compilation/linking; lists attached adb devices |
| `native` | `cargo build --locked` for arm64-v8a, armeabi-v7a, and x86_64; copies JNI libraries into the bridge build directory |
| `assemble` | Doctor, debug APK assembly and inspected export to `dist/kleer-foundation-debug.apk` with SHA-256/manifest/ABI/notice evidence |
| `test-core` | Real native core/JNI lifecycle on the Linux host through bridge JUnit tests |
| `test` | Gradle JVM unit tests |
| `inspect APK` | All three packaged core ABIs, ELF machine values, ELF LOAD alignment and uncompressed APK native library ZIP alignment |
| `verify-build` | Helper and fixture tests, host JNI tests, Gradle unit tests, debug APK assembly and inspected distribution export |
| `verify-core` | Locked native builds, debug assembly, connected Android native smoke test and APK inspection; fails without an attached Android device |
| `verify-foundation` | `verify-build`, then fresh-device native/Keystore, real Media3, addon, phone/TV Compose and two-process restart/resume journeys; fails explicitly without a device |
| `gradle ARGS...` | Gradle wrapper with workspace environment and aapt2 override |

The assembled debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`; `assemble` and `verify-build` also export the inspected artifact at `dist/kleer-foundation-debug.apk` with exact SHA-256, source revision/dirty state, manifest, bundled-notice and ABI/alignment evidence. These exports do not mark runtime checks passed. Inspect it using:

```sh
scripts/android-build.sh inspect app/build/outputs/apk/debug/app-debug.apk
```

Use `KLEER_ABIS=arm64-v8a scripts/android-build.sh native` for a targeted native development build. Full verification expects all three ABIs. To use the environment interactively, `source scripts/android-env.sh`; direct `./gradlew` additionally needs `-Pandroid.aapt2FromMavenOverride="$KLEER_TOOLCHAINS/bin/aapt2"`. Gradle and Cargo caches, Android user state, and toolchain packages stay under `.toolchains/`.

The host JNI check links the real Rust core and JNI exports and exercises the Kotlin facade. A test-only `LD_PRELOAD` library supplies Android's absent logging function on glibc. That stub does not implement core behavior, is not an Android runtime, and is never copied into the APK. Passing this check does **not** establish Android JNI loading or device lifecycle correctness.

## Android device / emulator prerequisite

At the original toolchain setup, workspace adb reported no attached devices. Google's SDK Linux emulator is x86_64, which this ARM64 host cannot accelerate with ARM KVM. An [optional workspace Android runtime](../scripts/android-runtime/README.md) has since been provisioned: Redroid 14/API 34/ARM64 inside an unprivileged, software-rendered QEMU/KVM Ubuntu guest, reachable through loopback adb at `127.0.0.1:15555`. It needs no host root, Docker access or network device scanning. The runtime's guest APT packages are resolved from mutable Ubuntu repositories; its observed versions are recorded, but the complete guest is not bit-reproducible.

The scoped `:core-bridge:connectedDebugAndroidTest` command completed successfully with all three Android JNI/Keystore tests passing on this runtime. This establishes those core tests, not the full foundation journey or physical phone/Google TV behavior. Exact evidence and the remaining acceptance are in the [foundation validation record](validation/foundation.md).

To run Android instrumentation, attach and authorize an Android API 28+ device, or provide a working compatible Android emulator visible to workspace adb, then run `ANDROID_SERIAL=DEVICE_SERIAL scripts/android-build.sh verify-foundation` on a disposable device/profile without any Kleer/test packages or a reverse port 8765 mapping. The runner refuses to overwrite pre-existing state, installs its own test packages and cleans those packages and its fixture mapping afterward. `verify-core` remains a narrower native smoke command; it does not establish the foundation journeys. Android runtime validation remains incomplete until the actual journeys pass, even when an APK assembles and host JNI tests pass. See [foundation validation](validation/foundation.md) for the exact phases, evidence and outstanding phone/TV/hardware work. On another workstation, standard Android SDK tools and an emulator can satisfy this requirement, but the included bootstrap is specifically for this ARM Linux environment.

## Helper checks

```sh
python3 -m unittest discover -s scripts/tests
bash -n scripts/*.sh
```

Helper tests cover missing prerequisites without implicit downloads, invalid ABI rejection, missing APK ABIs, wrong ELF architecture, and 4/16 KiB alignment. When the workspace NDK and host Clang/LLVM are available, they also compile SIMD intrinsics and link Android libc/liblog for all three ABIs, checking API 28, ELF architecture, 16 KiB LOAD alignment, and RELRO ends. APK inspection checks LOAD offset/address congruence and requires every present 64-bit GNU_RELRO end to be 16 KiB aligned; ARMv7 is exempt from that RELRO requirement. Helper tests also prove wrapper-only Cargo invalidation and byte-reproducible graphics JNI rebuilds with all original non-JNI AAR entries retained. This toolchain probe skips explicitly when those prerequisites are absent; it never downloads them. Actual build/test outcomes are recorded in the task reports; having these commands in a script is not evidence that their runtime checks passed.

## Preparing a GitHub release ahead of time

For a short publication window, protect the `release-candidate` branch like `main`.
It uses the production signing key. From the reviewed commit with the final
version and release notes, run `git push origin HEAD:refs/heads/release-candidate`.
Wait for **Release builds** on that branch to succeed. This builds the signed
phone/TV APK and four desktop packages as GitHub Actions artifacts. It creates
neither a draft nor a tag.

When ready, fast-forward `main` to that same commit with
`git push origin HEAD:refs/heads/main`. The first job verifies the three archive
digests, checks the five package names and compares uploaded checksums against
the local files before publishing. A verification failure stops publication.
Measure the candidate and publication windows separately and include both
when reporting total release time. Runner queues can delay either run.

A merge commit, squash or rebase changes the commit ID. If no matching build
has finished, its artifacts have expired, or lookup is unavailable, the normal
full build runs. Direct tag pushes also build all packages. Manual runs
keep their test version and are never promoted.

## Measuring a cold build on GitHub

Push to `ci/cold-build` or dispatch the Release builds workflow on that
branch to run a cold rehearsal. Use reviewed commits only. This workflow has
access to the production signing key and creates a temporary, unpublished
draft named for the run and attempt. It builds the manual test version,
uploads all five packages to that draft and verifies local SHA-256 digests
against GitHub's. The coordinator waits for all twelve workers, verifies the
complete asset list, uploads SHA256SUMS and edits the draft notes. It removes
only its own draft on exit. If a runner is cancelled abruptly, check for a
leftover draft before starting another run. There is no public tag or release.

Measure from run creation through completion, including queue time, uploads
and cleanup. The public visibility change must be measured on a real release.
Run trials sequentially on the same commit to avoid counting a previous trial's
concurrency lock. Each uses standard GitHub-hosted Linux and Windows runners.
Cache restores and saves and previous native artifacts are disabled on this branch.

Three Rust and three FFmpeg workers build the Android architectures separately.
An independent worker runs release lint on the same commit and version.
Android packaging runs R8, checks all three ABIs and verifies the signing key.
The two remaining native workers build the desktop cores. Linux cross-compiles
the Windows DLL using MinGW. The Windows worker uses its packaging JVM to
load that DLL and call a JNI method before building the MSI and ZIP. The
Windows MSI uses the JDK 17 WiX template with low cabinet compression. Linux
builds the tarball and DEB. The three packaging workers verify native artifact
digests and names before assembly. No package can be published until all
workers including lint succeed.

The native workers compute a version from the target and Git object IDs of
their sources, lockfiles, toolchain scripts and build workflow. Ordinary runs can
reuse an exact match from a successful push to main or release-candidate in this
repository. The worker verifies GitHub's SHA-256 archive digest and the exact
library names before passing the bundle to the current run. Missing or expired
bundles trigger compilation. Corrupt archives fail the job. A cold run skips
this lookup entirely, builds from source and cannot seed another release.

Native artifacts expire after one day on the benchmark branch and 14 days
elsewhere. Rerun all jobs if they have expired.
Manual and candidate package artifacts expire after seven days. Published release assets do not
use this retention policy.

To inspect queue and build times, run `gh run view RUN_ID --json createdAt,updatedAt,jobs`.
The elapsed time includes overlapping jobs, so use the interval from run creation
to completion. To check the workflow helpers locally, run
`python3 -B -m unittest discover -s scripts/tests`.
