# Kleer for the desktop (Linux, Windows and Apple Silicon Macs)

A desktop build of Kleer from the same sources as the Android/Google TV app. It runs the television layout in a
window (Compose Multiplatform), uses the same Stremio core, addons, library, progress and torrent engine, and plays
through libmpv instead of Media3.

## macOS (Apple Silicon)

Use an arm64 JDK 17 with JAVA_HOME set, Xcode Command Line Tools, Python 3.9 or later
and Rust 1.85.1 via rustup. From the repo root run `desktop/scripts/package-macos.sh`.
The script runs the desktop tests, signs the bundle ad hoc and installs the pinned
`dmgbuild` tools in a temporary Python environment. Packaging needs network access.
It builds and verifies `dist/release/kleer-desktop-X.Y.Z-macos-arm64.dmg`, including loading
the Rust core from the mounted disk image.

Open the disk image and drag Kleer onto the Applications shortcut in the same window.
If an older image shows only Kleer, press **Shift–Command–A** in a second Finder
window to open Applications. After copying, eject the disk image and open Kleer from Applications.
The bundled Java runtime, libtorrent4j and libmpv require no separate installation.

The player uses VideoToolbox when supported. A dedicated thread renders libmpv frames into
IOSurfaces for Core Animation at the display's backing resolution. The pool starts with
three slots and grows to at most eight if the compositor is holding older frames.
If all eight remain busy, the player switches to a single private render target and
lets Metal manage the display buffers for the rest of playback.
If the graphics context cannot start, Kleer falls back to software rendering.
Set `KLEER_MAC_RENDERER=software` to force that path for diagnosis.

Use Space to pause, arrows to seek, F for fullscreen and Escape to return.
Data lives in `~/Library/Application Support/Kleer`
and cache files in `~/Library/Caches/Kleer`. The packaging script preserves the display version
and uses a positive major number for the internal jpackage build version.

`scripts/mac-libs.sh` extracts the arm64 dylibs from the checksum-pinned
[IINA 1.5.2 image](https://github.com/iina/iina/releases/tag/v1.5.2) and adjusts their library
search paths. Check the bundled libraries’ license and source requirements before distribution.
The release workflow uses ad-hoc signing. Gatekeeper may block downloaded builds.

### Updating Kleer on a Mac

Install the first update-enabled version from the [Kleer releases page](https://github.com/Robertg761/Kleer/releases).
Drag Kleer to Applications, eject the disk image, then open the installed copy. Older versions
need this manual upgrade once. The app has no Apple notarization. If macOS blocks the
initial download, review [Apple's guidance](https://support.apple.com/en-us/102445) and
only approve a copy you trust.

In builds with [Sparkle](https://sparkle-project.org/), open **Settings → App updates → Check for updates**.
Choose **Install Update**, then **Install and Relaunch** when ready. Kleer also checks once
a day while open. Turn off **Check automatically** for manual checks only. Scheduled prompts
wait until you leave the player. Updates require your confirmation.

The updater verifies both the release feed and the downloaded disk image with Kleer's update key.
This protects subsequent in-app updates. It does not grant Apple approval to new downloads.
If a check fails, keep the installed copy and try again later. The release page remains available
for manual installation. See [release setup](../docs/building.md#macos-update-signing) for build details.

### Headless playback checks

From the repository root, run the desktop tests and the optional local benchmark with an arm64 JDK.

```sh
KLEER_REQUIRE_GPU=1 ./gradlew -p desktop test
KLEER_MAC_RENDERER=software ./gradlew -p desktop test
./gradlew -p desktop checkMacPlaybackWindow
KLEER_MAC_RENDERER=software ./gradlew -p desktop checkMacPlaybackWindow
./gradlew -p desktop benchmarkMacPlayback
```

The tests use temporary profiles, local fixtures, loopback HTTP and a private loopback
torrent with discovery disabled. Audio goes to a file or a null device.

`test` runs with headless AWT. The separate `checkMacPlaybackWindow` task needs a
logged-in Mac with WindowServer. It keeps a non-focusing window outside all displays
and samples only that window in memory. This catches a Swing panel covering the
loading screen, a white flash during transitions and a GPU frame that never reaches
the window compositor. It holds three pictures in use on the GPU path and checks
that new pictures still appear. It also checks a mouse click on Pause, a paused resize,
Space to resume and the return to Compose after stopping. The test sends events
directly to its own window without moving the pointer or taking keyboard focus.
Its native probe is compiled only for this test and stays out of the distributed app.

The benchmark generates silent H.264 and HEVC clips using AVFoundation. It measures six seconds per video size
after warmup and reports completed offscreen frames, mpv drops, process CPU (100% per core)
and the 95th percentile wait for the Swing event thread. It requires the GPU path and measures
rendering up to the Core Animation layer. Display presentation and audio output need separate checks.
See the [Apple Silicon validation report](../docs/validation/macos.md) for the measurements,
test conditions and limits of the headless checks.

## Linux and Windows

```sh
desktop/scripts/install.sh          # build and install to ~/.local/opt/kleer, `kleer` launcher and app-menu entry
./gradlew -p desktop run            # development run (source scripts/android-env.sh first)
```

Requires the workspace toolchains (`scripts/android-build.sh bootstrap`) to build and libmpv (`mpv`) to play.
Data lives in `~/.local/share/kleer` (core storage under `private/`, encrypted with a 0600 key file there) and the
torrent cache in `~/.cache/kleer`.

Windows builds come from GitHub Actions (`.github/workflows/release.yml`; `scripts/build-native.ps1` builds the
native libraries with MSVC and bundles a pinned libmpv). Data lives in `%APPDATA%\Kleer` and the cache in
`%LOCALAPPDATA%\Kleer\Cache`. The video is drawn into the window through Direct3D 11.

## Using it

Use the mouse or navigate with the arrow keys and Enter. Hover over a card or control to highlight it, or
move the pointer over the sidebar to see its labels. Hovering leaves keyboard focus where it was.
Escape, Alt+Left and the mouse Back button go back. F11 toggles fullscreen.

Move the pointer over a playing video to show Kleer's controls. Drag the timeline to seek or the volume bar
to adjust the sound. Open **CC** to choose audio and subtitle tracks. In a menu, use the arrow keys to move
and Enter to select. Escape closes a menu first, then exits fullscreen, then leaves the player.

The button at the bottom right, a double-click on the video and **F** all toggle fullscreen. Use Space to
pause or play, Left and Right to seek, **J** and **#** to cycle subtitles and audio, and **N** for the next episode.

When community timestamps are available, **Skip intro** and **Skip recap** appear over the video. Under
**Settings → Playback → Skipping & resume → Intros and recaps**, you can turn them off or have Kleer skip each
part once per viewing. For episodes longer than five minutes, **Next episode** appears during the credits or
near the end if another episode is available.

**Loudness equalization** is under **Settings → Playback** and **CC → Audio**. While watching, use the waveform
button or press **Ctrl+L** to switch it on or off. **Command+L** also works on macOS. The setting starts off
and is saved on this computer.

The setting lifts quiet dialogue and softens sudden peaks and sustained loud scenes. Surround
sound plays in stereo while it is on. If you use audio passthrough, Kleer leaves the bitstream
alone and resumes equalization when you return to decoded audio.

`kleer <link>` opens a `stremio://`/`https://` addon manifest link, a `magnet:` link or a `.torrent` file.

Environment: `KLEER_UI_SCALE` (e.g. `0.8` or `1.25`), `KLEER_LAYOUT=phone`, `KLEER_MPV_WINDOW=separate` (mpv in its
own window), `KLEER_MPV_CONFIG=1` (load your mpv.conf and scripts), `KLEER_REDUCE_MOTION=1`,
`KLEER_MPV_LOG=<file>` (verbose mpv log; it can contain stream addresses).

## How the build is put together

`build.gradle.kts` compiles `app/`, `core-bridge/` and `playback/` main sources directly, minus the Android-only
files it lists (Media3, Android services, the Activity, TV home channels, intent intake). Three source roots fill in:

- `src/shims/kotlin`: small stand-ins for the Android/AndroidX APIs the shared code calls (Context, Uri, Intent,
  BackHandler, SharedPreferences, …) with the same packages and signatures, so most shared files compile unchanged.
- `src/overrides/kotlin`: a desktop copy of a shared file at the same relative path replaces it. Each starts with a
  comment naming the original and the change. Keep these in step when the original changes (`PlayerScreens.kt` is a
  desktop player screen; the others are small edits: Coil 3, KClass ViewModel factories, storage key, native loading).
- `src/main/kotlin`: the desktop app (`Main.kt`), the mpv engine (`mpv/`) and the runtime pieces.
- `src/main/mpv`: the player controls, drawn directly on the video by mpv. The build packages the script
  and Manrope fonts with the app. The stock controls remain available if the script cannot load.

Native libraries (`scripts/build-native.sh`, run by Gradle): the Stremio core and the torrent piece-copy helper are
built for the host; libtorrent4j's Linux library is taken from its jar.

## Playback notes

- The headless player tests draw into memory and send audio to temporary files or a null device.
  Run `./gradlew -p desktop test` with the system libmpv installed on Linux. Windows and macOS use
  their bundled libraries. If a Linux build lacks the required FFmpeg filters, Kleer plays the
  original audio and reports that equalization is unavailable.
- mpv draws into an AWT canvas (XWayland) through Vulkan (`gpu-context=x11vk`); NVIDIA's EGL cannot make a context
  current on the embedded window. Kleer's own screens (loading, failure, up next) show while the canvas is hidden.
- Torrents are read through Kleer's verified torrent session and served to mpv over a token-protected loopback HTTP
  stream (`TorrentHttpStream`).
- libtorrent4j statically links its C++ runtime and OpenSSL. It must load before GTK (AWT's first window), and libmpv
  must be loaded RTLD_LOCAL, or libtorrent crashes in its locale or TLS setup.
- mpv resets the process-wide Xlib error handler when it shuts down; AWT's handler is put back after every instance.

Not ported yet: torrent-internal subtitle files, Usenet, the phone-only picture in picture and the TV home channel.
Direct HTTP addon streams use the same engine path as torrents but were not exercised against a live debrid service.
