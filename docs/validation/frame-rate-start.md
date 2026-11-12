# Frame rate: the first seconds of a video and the change between episodes

Date: 2026-11-12. Source at the start: `6e5b37c`. Three builds were run on the Google TV Streamer (Vizio P659-G1, the TV's own speakers, "Match content frame rate: Always", idle mode 3840×2160 at 59.94 Hz); the third, `78b5ab5`, passed every check below and is what this page describes. Times are the Streamer's clock.

## Why

The report was a possible frame-rate problem while watching Dexter: Resurrection on the living-room TV. Steady playback was checked in the code and against the 2026-11-11 pass ([google-tv-seamless.md](google-tv-seamless.md)): a 23.976 fps MKV, including the AV1 Dexter source, puts the TV on 23.976 Hz, Media3 releases frames against the display's real refresh rate, and nothing in Kleer drops or repeats frames once that mode is reached. No fault was found there.

What the code did get wrong is every moment the TV changes mode. A change of refresh rate over HDMI is not seamless on this TV: the picture goes black and the TV's own speakers go silent for a few seconds while it locks onto the new signal.

| Moment | Before | Now |
| --- | --- | --- |
| A video starts on a TV sitting on 60 Hz | Playback started, and the vote for 23.976 Hz went in with the first frame. The TV blanked while the video was already running, so the first seconds of every film and episode were lost, picture and sound. | The mode is asked for as soon as the video's rate is known, while the player is still paused and loading. Playback starts two seconds after the display reports its new mode. |
| The next or previous episode, autoplay, a restart after a fault, another source in place of a dead one | The TV went back to 59.94 Hz when the old source left (one blank) and to the video's mode again when the new one started (a second blank, over its opening seconds). | The mode stays through the hand-over. A following source at the same rate, or one the mode shows evenly, starts with no change of mode and no wait. A different rate changes mode once. |

Whether this is what was seen during Dexter is not known. It is the only frame-rate behaviour found that a viewer would notice, and an episode change showed it twice.

## What the TV taught

The first build (`f7640a2`) relied on the surface's frame-rate vote alone (`Surface.setFrameRate`, as before) and held the start until the display changed. On the Streamer that failed both ways:

- **The system acts on a surface's vote only while frames are flowing.** With the player paused on its first frame the display stayed at 59.94 Hz; it changed 0.3 to 0.6 s after playback began. The hold timed out ("the display did not change in 3000 ms") and the blank still fell on the first second of video.
- **The mode falls back as soon as the old player's decoder leaves the surface**, and the next episode is not found inside the player at all: Next, Previous and autoplay go through the shell's "preparing" screen, so the player's view and its surface are gone for those seconds.

A request made through the window (`WindowManager.LayoutParams.preferredDisplayModeId`) needs neither frames nor a surface: the hardware composer was given the new configuration about 20 ms after the request, every time, with the player paused.

## What changed

- **One matcher for the process** (`FrameRateMatcher.shared`). Each start of a source is a new engine and a new player; the vote used to belong to the engine and died with it.
- **The mode is asked of the window as well as the surface** (`askWindow`, `modeFor`), on a TV whose setting is Always, as soon as the video's rate is known. The system does not check a window request against the viewer's setting, which is why it is made only under Always; Seamless only and Never keep the surface vote alone and start exactly as before. The mode asked for is the one at the display's resolution that shows the rate evenly: the rate itself before a multiple of it, and a close mode (24 for 23.976) only where there is no exact one. Nothing is asked when the current mode already shows the rate (30 on 60, 25 on 50).
- **The mode outlives its source and its view.** Ending a source no longer withdraws anything, and the window's request stands while the next episode is prepared on another screen. It ends when a source needs another mode, when a source declares no rate or has no video, 45 s (`HANDOVER_MS`) after a source that nothing follows, or at once when the shell leaves playback for the browse screens (`releaseDisplayMode`, called from `PhoneShell` when the pane is neither the player nor the preparing screen). Media3 clears the frame rate of every surface it is newly given, so a player that inherits a mode has Media3's own matching switched off before it gets the surface.
- **A held start** (`StartHold`). The player is created paused and loads meanwhile. When the window has been asked for a mode the display is not in, playback starts 2 s (`MODE_SETTLE_MS`) after the display reports the change; otherwise it starts at once. If the display has not changed 3 s (`MODE_SWITCH_WAIT_MS`) after it was asked, playback starts anyway and no later start is held in that process. Nothing is held without a surface on screen. While held the player reports "buffering", not "paused"; pause and play during the wait decide what happens when it ends, from the remote and from the system's media controls alike.
- **Playback details** show a Display row: the output mode, and whether it is matched to the video ("3840×2160 · 23.976 Hz · matched").
- **A log of what the display was asked**, in every build, numbers only: `adb logcat -s KleerVideo`.

Phones and Android 9 to 11 are untouched.

## On the TV (`78b5ab5`, release build installed over the app, data kept)

| Check | Result |
| --- | --- |
| First play in a fresh process, 23.976 fps (Dexter: Resurrection S1E7, Dolby Vision profile 8) | Pass. `00:04:04.064 window asked for mode 122 (23.976 Hz), display at 59.940 Hz`, held; composer switched at 00:04:04.077; `00:04:04.445 display at 23.976 Hz, starting in 2000 ms`; playing at about 00:04:06.4. Finding the source took 7.3 s of the 9.8 s from the press; the wait adds about 2.4 s. |
| 25 fps (War S1E4, Dolby Vision) and 24.000 fps (Love, Death & Robots) | Pass. Modes 124 and 123, each held and started about 2.1 s after the display changed. |
| Next episode (Dexter E7 to E8), Previous (E8 to E7) | Pass. 23.976 Hz in every sample across the hand-over, the app's mode request present throughout, no composer change, no hold; playing 6.8 s after Next. |
| Autoplay through the countdown (Love, Death & Robots E11 to E12) | Pass. 24 Hz throughout, no composer change, no hold. |
| Back out of the preparing screen while the next episode is being found | Pass. `window mode given up` 0.16 s after Back, 59.94 Hz on the title page. |
| Pause during the wait | Pass. Stayed paused when the wait ended; Play resumed. |
| Back from the player | Pass. Mode given up 0.34 s after Back; browse screens at 59.94 Hz. |
| Home during playback, and back | Pass. 59.94 Hz 1.2 s after Home. On returning, the TV went back to 25 Hz about 2 s after Kleer came to the front, and Play was not held. |
| Ended screen left alone, autoplay cancelled | Pass. `mode given back: nothing followed` 45 s after the end. |
| Choose another source from the player | Pass. Mode given up 0.27 s after leaving for the list. |
| HDR10 (Dexter E8, AV1) and Dolby Vision (War): seek, pause, resume | Pass. No change of mode. |
| Playback details | Pass (second build): "Display: 3840×2160 · 23.976 Hz · matched", dropped frames 0. |
| Sleep by the power button during playback | Seen on the second build: 59.94 Hz at once, the player parked, and the resumed start was held and came up in 23.976 Hz. |

No crash and no ANR in any of the three runs; "the display did not change" never appeared after the first build.

## Not checked

- **Whether two seconds suits the panel.** Only the Streamer's output could be watched, not the Vizio's picture. If the opening words of a video are still cut, `MODE_SETTLE_MS` is too short for this TV; if the picture visibly stands still after the TV is back, it is too long. This needs someone in the room.
- A restart by the self-healing of 2026-11-11 and a source swapped in for a dead one were not forced. They stay inside the player, where the hand-over is simpler than the one through the preparing screen that passed.
- A source without a declared rate (TS, old AVI). It still changes mode a few seconds in, when the rate has been measured, as before.

## Verification in the cloud

`testDebugUnitTest` (867 tests, none failing), `:playback:lintDebug`, and the instrumented tests compile. New cases in `DeclaredFrameRateTest`: a following source keeps, reuses or replaces the mode it inherits and never passes through the default; a source without a declared rate gives it up; a lost surface is not asked for an inherited mode; which mode the window is asked for (`modeFor`); the held start on a virtual clock (the display's change, changes that are not a change of rate, the settling time, the one-time timeout, a source that ends while held). The Android side (the window request, the paused start, the Display row) is exercised only by the TV runs above.
