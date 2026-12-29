# Kleer on Apple Silicon

Measured on 29 December 2026 UTC on an Apple M5 Pro with 24 GiB of memory and macOS 27.3.1.
The original build came from `1509e08` (Kleer 0.1.19). The optimized build used the changes
in this checkout on top of `0ea2051`.
Both used arm64 Corretto 17.0.21.1 and the same bundled libmpv. The local build keeps the
project version and uses ad-hoc signing.

## Playback

The original player woke the Swing event thread every 16 ms to render a frame and copy
pixels into a JVM image. libmpv could hold the thread for most of a film frame.
The new player wakes a dedicated thread on demand. VideoToolbox decodes supported video
and libmpv renders into reusable IOSurfaces for Core Animation. Software rendering remains
available if GPU initialization fails. Both paths keep frame timing off the input thread.

### What reached the window

A completed render alone missed two bugs in the first preview. The Swing host could
cover the loading screen even when its child Canvas was hidden. Separately, the
render thread had no run loop to commit Core Animation's initial transaction, so
decoded frames could stay invisible while the playback clock advanced. The Mac
player now attaches the host only when it needs to show video, uses black window
and drawing surfaces during the transition, and commits layer creation explicitly.

The opt-in `checkMacPlaybackWindow` task samples the player's own composited
window outside all displays. With the earlier preview it could not find the loading
UI. With only the loading fix it saw a player in the playing state and no picture.
This check needs WindowServer. The regular test suite uses headless AWT.

The app on the disk image and the extracted copy both passed the window check
with the GPU and with software rendering. The test found the loading UI, movement
inside the video, a picture after pausing by mouse and resizing, playback after
pressing Space, and the Compose screen after stopping.

Repeated sampling during 4K playback revealed a separate problem. WindowServer
occasionally held all three IOSurfaces in use, so the renderer skipped frames
while the playback clock advanced. mpv's drop counter missed these skips. Kleer
0.1.20 grew the pool from three surfaces to eight on demand. It passed the
initial check with three pictures held in use.

Further tests of 0.1.20 reproduced a freeze with all eight surfaces busy.
In a 30-second 4K60 Main 10 run without any artificially retained pictures,
the renderer presented ten frames and then skipped over 1,800 while the
playback clock kept advancing. Kleer 0.1.21 keeps the direct path when a
surface is free. When all eight are busy it switches to a private render
target and copies each picture on the GPU into a Metal drawable.

The window check now holds successive pictures until the switch, requires
twelve more visible changes in the movie and checks motion again after
resizing and resuming. It measures window size in points because macOS can
scale an offscreen snapshot. A separate 30-second 4K60 Main 10 run held the
original pictures throughout five resizes. The longest interval between
observed picture changes was 49 ms, with no solid white or black samples
during sustained playback. Keyboard pause and resume both worked afterwards.

Six additional runs used the packaged runtime with 1080p60 H.264, 4K60 HEVC
and 4K60 HEVC Main 10, once per renderer. They exercised the seek bar, episode
picker, delayed source replacement, end screen and replay. The first picture
appeared 213–376 ms after requesting the local clip. None of 888 window samples
showed a full white flash. There were brief black frames as the video surface
attached. The tests sampled the composited window, so a flash shorter than the
sampling interval could go undetected.

Two additional 30-second checks sampled 4K60 Main 10 playback through five
resizes per run, from 960 × 600 to 1728 × 1079 points. The longest interval
between observed picture changes during sustained playback was 50 ms.
Neither run showed a solid white or black frame during that interval. The test
also paused and resumed each clip with the keyboard after the resizes.

### Offscreen throughput

| Workload | Original | Optimized |
| --- | ---: | ---: |
| 4K60 HEVC, completed frames per second | 43.3 | 60.0 |
| 4K60 HEVC, mpv frame drops in six seconds | 102 | 0 |
| 4K60 HEVC, process CPU | 113.8% | 24.7% |
| 4K60 HEVC, Swing queue wait at p95 | 6.67 ms | 0.68 ms |
| 1080p60 H.264, completed frames per second | 52.7 | 60.0 |
| 1080p60 H.264, mpv frame drops in six seconds | 45 | 0 |
| 1080p24 H.264, Swing queue wait at p95 | 36.55 ms | 0.73 ms |

The table uses medians of six runs per build. Each batch ran the builds in the order
original, optimized, optimized, original, original, optimized. The second batch used the
optimized jars and native libraries directly from the mounted disk image. The measurements
used a full JDK for process counters, a 768 MiB heap limit and a null audio device.
AVFoundation generated the same local moving test patterns for both builds. The 60 fps
clips used native-size output. The 24 fps clip used a 1512 × 949 output.

Each run allowed 750 ms of warmup after the first frame, then counted renders and the
change in mpv's drop counter for six seconds. CPU is process time with 100% representing one
logical core. A worker queued a small Swing task about every 3 ms and timed how long it
waited. This measures queue delay. A physical input device and display add their own latency.

A separate 3840 × 2160 HEVC Main 10 run used VideoToolbox with P010 output. It completed
360 frames in six seconds with no drops in that interval. In a separate interaction run,
continuous pointer movement kept the controls visible at 60.0 fps. After controls faded,
a five-second pause produced zero new frames. Hiding the video stopped presentation
while the playback clock advanced. Showing it again restored 60.0 fps.

In two of the six native-size 4K60 HEVC comparison runs, mpv dropped two frames
during startup. The other four dropped none. All six completed the measured
six-second interval without a reported drop. The offscreen window checks above
separately verified that pictures reached the compositor.

## Artwork and navigation

| Workload | Original | Optimized |
| --- | ---: | ---: |
| 48 unique 2000 × 3000 JPEGs, peak process RSS | 949 MiB | 450 MiB |
| 48 requests across eight poster URLs, decodes | 48 | 8 |
| Three backdrop transitions, decodes | 6 | 3 |
| 400 scroll frames with 1000 × 1500 posters, total render time | 2,664 ms | 2,193 ms |
| 400 scroll frames with 500 × 750 posters, total render time | 3,046 ms | 2,004 ms |

Six fresh JVMs per build and workload used a 512 MiB heap limit and an in-memory image
source with an 8 ms delay. The scroll test used Kleer's poster cards in a 600-item,
eight-column grid on a 2624 × 1392 offscreen Compose scene at 2× density. It rendered
200 steps down and 200 back. Scroll timings varied across runs, including slower runs
on the optimized build. The peak memory figure applies to the large JPEG burst only.
The loader bounds concurrent decoding, downsamples eligible JPEGs, and shares duplicate
requests in memory. Addon URLs stay out of the disk cache.

Headless Compose checks covered the rail, keyboard focus across shelves and dialogs,
search editing, Back, settings, and mouse hover. Additional input probes exercised
wheel scrolling over the Home artwork, magnet-link caret movement, held keys and
returning from a title without another Home catalog load.

## Torrent streaming

A private seeder and a real libtorrent4j reader ran over loopback TCP. Trackers, peer
discovery and external bootstrap nodes were disabled. The player used the normal
verified piece reader and HTTP range path. The original mmap disk backend replaced
the JVM's signal handlers and caused a native crash on this Mac. The Mac backend
now uses POSIX disk I/O. The regression test checks that SIGBUS and SIGSEGV
handlers are unchanged after native reads.

The buffer comparison used the optimized player for both settings and the bundled JVM
with its normal heap settings. A 120-second, 1,086,130,540-byte HEVC Main 10 clip ran
at 4K60 and about 72 Mbit/s. The table gives medians across three runs per setting.
The smaller forward buffer leaves space for a 112 MiB rewind buffer. The torrent
session can also read ahead on disk. Direct HTTP streams retain their existing settings.

| Measurement | 512 MiB forward | 128 MiB forward |
| --- | ---: | ---: |
| Peak process RSS including seeder, through all seeks | 1,307 MiB | 1,026 MiB |
| Verified data delivered to mpv before seeks | 629 MiB | 245 MiB |
| Verified data delivered to mpv after all four seeks | 812 MiB | 415 MiB |
| Steady frame drops during 12 seconds | 0 | 0 |
| Seek from 23 s back to 13 s | 129 ms | 115 ms |
| Seek from 13 s ahead to 93 s | 276 ms | 307 ms |

Seek timing includes a fresh frame and 100 ms of playback beyond the requested position.
Data delivered to mpv includes local rereads. It is distinct from peer traffic.
The final mounted app also opened a separate MP4 with its index beyond a 12 MiB gap
and completed successive forward and backward seeks.
The corrected package completed three more 12-second measurements of the 4K60
stream with zero steady-state drops in each. The first ran from the mounted image
and the other two from the extracted app.

## Package and regression checks

- Built the Rust core twice with empty Cargo target directories and Rust 1.85.1.
  The macOS 27 tools could leave a misaligned string table after stripping a dylib.
  The Mac build now disables stripping and keeps optimized compilation. The package
  check loads the core from the mounted image in addition to checking signatures.
- Verified the disk image, Finder layout, version, signatures, launcher and 48 arm64
  libraries. The bundled runtime opened a temporary guest profile at Welcome and
  reopened it at Home. The same runtime passed 22 core and playback tests and the two
  extended torrent cases.
- A never-visible Compose window exercised the actual AWT and Core Animation connection.
  The test inspected the IOSurface pixels at 2560 × 1496 and 3024 × 1734 after resizing
  and adding a 50-point top inset. It also detached and reattached the paused player.
- 100 player cycles varied seek, resize, hidden startup, quit and concurrent property
  calls. Every fifth cycle used software rendering. No player threads remained.
- The desktop suite passed all 45 tests with the GPU required and all 45 with software
  forced. Both runs passed again using the Java runtime and libraries inside the extracted
  app. Its 423 bundle entries matched the mounted image by mode, symlink target and file
  hash. Clang static analysis found no issues in the new native video bridge.
- The shared Android Kotlin code compiled, and all 173 torrent unit tests passed.
  That check reused existing Android build inputs and skipped native Android rebuilds.

See the [desktop test instructions](../../desktop/README.md#macos-apple-silicon) for
the regular regression suite and the repeatable offscreen playback benchmark.
The extended measurements used additional local probes. Timings are observations
on this Mac, with other workloads running, and are unsuitable as universal test thresholds.

Physical display scan-out, HDR color accuracy, speaker output, public swarms, remote
stream providers and older Macs remain unverified. Kleer's own libraries target macOS 12.
The pinned arm64 libtorrent4j binary declares macOS 14 as its minimum.
