# Frame rate: the first seconds of a video and the change between episodes

Date: 2026-11-12. Source at the start: `6e5b37c`. Written and unit-tested in the cloud. **Nothing here has been run on the Google TV Streamer**: testing on the TV was on hold. The checks it still needs are listed at the end.

## Why

The report was a possible frame-rate problem while watching Dexter: Resurrection on the living-room TV. Steady playback was checked in the code and against the 2026-11-11 pass ([google-tv-seamless.md](google-tv-seamless.md)): a 23.976 fps MKV, including the AV1 Dexter source, puts the TV on 23.976 Hz, Media3 releases frames against the display's real refresh rate, and nothing in Kleer drops or repeats frames once that mode is reached. No fault was found there.

What the code did get wrong is every moment the TV changes mode. A change of refresh rate over HDMI is not seamless on this TV: the picture goes black and the TV's own speakers go silent for a few seconds while it locks onto the new signal.

| Moment | Before | Now |
| --- | --- | --- |
| A video starts on a TV sitting on 60 Hz | Playback started, and the vote for 23.976 Hz went in with the first frame. The TV blanked while the video was already running, so the first seconds of every film and episode were lost, picture and sound. | The player shows its first frame and waits. Playback starts two seconds after the display reports its new mode. |
| The next episode, or a restart after a fault, or another source in place of a dead one | The ending source withdrew its vote (the TV went back to 60 Hz, one blank) and the new one voted again at its first frame (a second blank, over its opening seconds). Every restart by the self-healing of 2026-11-11 paid this as well. | The mode stays. A following source at the same rate, or one the mode shows evenly, starts with no change of mode and no wait. A different rate changes mode once. |

Whether this is what was seen during Dexter is not known. It is the only frame-rate behaviour found that a viewer would notice, and an episode change shows it twice.

## What changed

- **One matcher for the process** (`FrameRateMatcher.shared`). Each start of a source is a new engine and a new player on the same surface; the vote used to belong to the engine and died with it.
- **The mode outlives its source** (`FrameRateVote`). Ending a source no longer withdraws its vote. The next source asks for its own rate: the same rate, or one the mode shows evenly, keeps the mode, and another rate replaces it directly. Media3 clears the frame rate of every surface it is newly given, which alone would send the TV back to its default mode as soon as the next player is attached; a player that inherits a mode therefore has Media3's own matching switched off before it gets the surface, and gets it back if its rate turns out to be unknown. A source that declares no rate, or has no video, gives the inherited mode up at once, as before. If nothing follows within 45 seconds (`HANDOVER_MS`: the next-episode countdown is 10) the vote is withdrawn; leaving the player destroys the surface and the vote with it.
- **A held start** (`StartHold`). On a TV whose "Match content frame rate" is Always, the player is created paused. When its video format is known (`onVideoInputFormatChanged`, before the decoder starts) the vote goes in. If the display already shows that rate evenly, or can reach it without blanking, or has no mode for it, playback starts at once, as before. Otherwise it starts 2 s (`MODE_SETTLE_MS`) after the display reports a different refresh rate. If the display has not changed 3 s (`MODE_SWITCH_WAIT_MS`) after the first frame, playback starts anyway and no later start is held in that process, so a device that does not act on a paused picture costs one wait, not one per video. While held the player reports "buffering", not "paused"; pause and play during the wait decide what happens when it ends, from the remote and from the system's media controls alike.
- **Playback details** show a Display row: the output mode, and whether it is matched to the video ("3840×2160 · 23.976 Hz · matched").
- **A log of what the display was asked**, in every build, numbers only: `adb logcat -s KleerVideo` shows each vote, a held start, the display's new rate and a wait that ran out. It is there so the next "was that a frame-rate problem?" can be answered afterwards.

Phones, Android 9 to 11, and TVs set to Never or Seamless only start exactly as before; they are never held.

## Verification

`:playback:testDebugUnitTest` in the cloud container. New cases in `DeclaredFrameRateTest`: a following source keeps, reuses or replaces the mode it inherits and never passes through the default; a source without a declared rate gives it up; a lost surface is not asked for an inherited mode; when a blanking change is expected (`expectsModeSwitch`); the held start on a virtual clock (waits for the first frame and the display, ignores display changes that are not a change of rate, the settling time, the one-time timeout, a source that ends while held). The engine's part (creating the player paused, releasing it, the Display row) is compiled and not exercised: it needs a device.

## To check on the TV

With "Match content frame rate: Always", a release build, and `adb logcat -s KleerVideo` running:

1. **First play of a session** (TV on 60 Hz, a 23.976 fps source): artwork, one blank, then the video from its first frame with sound. The log shows "holding the start", "display at 23.976 Hz" and no "did not change". Note the time from Play to moving picture against the 3.8 to 5.5 s measured on 2026-11-11: it should be longer by about the two-second settling time and no more.
2. **The settling time.** If the opening words are still cut, `MODE_SETTLE_MS` is too short for this TV; if the picture stands still visibly after the TV is back, it is too long.
3. **If the log says "the display did not change"**: Android on this device does not act on the vote of a paused picture. The hold is then useless here and costs three seconds once per app start. Report it; the fallback is to take the hold out and keep the rest.
4. **Next episode**, by autoplay and by the Next key, same release: no blank at all between episodes; `dumpsys display` stays on 23.976 Hz throughout. Then a 25 fps title after a 23.976 one: one blank, held start.
5. **Self-healing restart** (fault build, `status 404` on every request as on 2026-11-11): the other source starts with no change of mode.
6. **Leaving the player** (Back, Home, sleep): the TV returns to 60 Hz. Staying on the ended screen without autoplay: it returns after 45 s.
7. **Pause during the wait**, with the remote: the video stays paused when the wait ends. Play resumes.
8. Dolby Vision and HDR10 titles: the hold does not disturb the Dolby Vision start or the base-layer retry.
9. A source without a declared rate (TS, old AVI): starts at once, and changes mode a few seconds in as before.
