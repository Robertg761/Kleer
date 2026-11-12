# The television player overlay as one slim strip

Date: 2026-11-12. Source at the start: `6e5b37c`; rebased onto `3c42550` (the frame-rate pass). Three builds were run on the Google TV Streamer in the living room; the third, `be5ffb0`, passed every check below and is what this page describes. All builds were the release variant for the Streamer's 32-bit chip, installed with `adb install -r`.

## Why

The report: the playback UI "feels too large and in the way on the screen and doesn't navigate the smoothest".

The old television overlay had a top bar (Back, Hide controls), a 76 dp play button with rewind and forward beside it, a row of labelled pills and tall scrims top and bottom. Menus were 420 to 780 dp wide over a full-screen dim. Position ticks (twice a second) and every repeat of a held seek key recomposed the whole player screen, and the scrims were redrawn each frame.

## What a viewer gets now

| Key | Overlay hidden | Overlay showing (timeline focused) |
| --- | --- | --- |
| Up / Down | Shows the strip | Up reaches the three actions; Down hides the strip |
| OK | Pauses and shows the strip | Play / pause |
| Left / Right | Seeks one step and shows the timeline alone for two seconds | Seeks; hold to scrub |
| Back | Leaves playback | Hides the strip |

- One strip at the bottom: title and episode on the left, three small round actions on the right (next episode, audio & subtitles, playback settings), the timeline below. No top bar and no transport row. A label names the focused action.
- Playback settings is a narrow sheet on the right with no dim; the strip fades out while a menu is open. A series' ten rows fit without scrolling. Audio & subtitles keeps two columns so subtitles are one press away.
- The phone layout is unchanged.

## On the Streamer

Driven with `adb shell input keyevent` on an episode of a series, screenshots read after each step.

| Check | Result |
| --- | --- |
| Up or Down shows one short strip, timeline focused, gone about 5 s later | Pass |
| OK pauses, OK resumes, the strip leaves about 2.4 s after resuming | Pass |
| Left/Right taps from a hidden overlay: timeline alone, 10 s each way, hidden about 2 s later. Bursts of four and five taps: none lost | Pass |
| OK from a hidden overlay pauses and shows the full strip | Pass |
| Up to the actions, Left/Right between them, Down back to the timeline | Pass |
| Audio & subtitles and Playback settings open; Back steps out one level at a time and focus returns to the button that opened the menu | Pass |
| Back hides the strip; Back again leaves playback | Pass |
| With subtitles on, the subtitle line moves up above the strip | Pass |
| No crash, lost focus, flicker or change of picture brightness when the overlay appears | Pass |

Frame timing over the same key sequence (show, six moves, hide, a seek each way), one run per build, from `dumpsys gfxinfo`:

| | Frames | Janky | Frame time 50/90/95/99th | GPU 50/90/95/99th |
| --- | --- | --- | --- | --- |
| Before (`3c42550`) | 249 | 3.2% | 13 / 17 / 19 / 57 ms | 10 / 10 / 11 / 13 ms |
| Now | 154 | 2.6% | 7 / 15 / 19 / 65 ms | 3 / 4 / 4 / 5 ms |

One run each, so the tail figures are indicative only. The steady gain is the GPU cost of the overlay (about a third) and the number of frames drawn for the same actions.

## What the TV taught

- **Ten rows, not eight.** A series adds "Episodes" and "Previous episode" to Playback settings; on the first build the first and last rows were cut off. Rows are 42 dp, the sheet's padding is trimmed and "Previous episode" stays on one line.
- **"French · Forced · Forced".** A container label that repeats the language and the role doubled the role. The first fix also dropped "Full", which left the forced and full French tracks as "French" and "French 2"; a label is now dropped only when it is a bare generic word or repeats words the row already shows. The Streamer shows "French · Forced", "French · Full", "English · Full".

## Found off the device

`PlayerTvOverlayTest` renders the player on the JVM (Robolectric) and presses remote keys. It found a real fault: the node that holds focus while the overlay is hidden gave focus up the moment the overlay was asked for, which left the window with no focused view for a frame or two. A key arriving in that gap, such as the release of a quick Left/Right tap, never reached the player, so the seek was previewed and then dropped. The node now keeps focus until the overlay's own control takes it.

## Not covered

- A held Left/Right (scrubbing) and the remote's own media keys were not driven on the Streamer in this pass.
- The instrumented tests (`PlaybackInputTest`, `PlayerLayoutTest`) were updated and compile; they were not run on a device, because the Gradle connected tasks uninstall the app.
- Known and left as is: with the "Start over" chip present the focused action's label sits to the left of the chip. The icon beside the time showed the current state in this pass (▶ while playing), which read as "paused"; it now shows what OK will do (changed after the pass, rendered off the device only).
