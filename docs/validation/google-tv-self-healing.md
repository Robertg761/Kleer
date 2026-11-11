# Google TV: playback that recovers by itself

Date: 2026-11-11. Device: Google TV Streamer (kirkwood, Android 14) over Wi-Fi, driven by network adb. Source at the start: `637c6b0`. Sources came from Comet with Real-Debrid. Every result below was observed on the TV unless it says otherwise. Builds went over the installed app; nothing was reset.

The aim: a failure during playback should never leave the viewer on an error or a frozen picture that needs Back and Play again. Kleer now tries, in this order, to carry on with the same connection, to start the same source again at the same place, and to start another source of the same video at the same place. An error is shown only when none of that is left, and a connection failure keeps trying behind the error and resumes by itself.

## How the failures were made

A test-only build (`-Pkleer.faults=true`, see `PlaybackFaults.kt`) can break the player's own downloads on command from a computer: dead links, web pages in place of video, refused connections, names that do not resolve, a server that accepts and sends nothing, cut connections, wrong bytes, slow transfers. An ordinary build contains none of it. The same build logs each change of the player's state, which is how the timings below were read. Two failures were real: the TV's Wi-Fi was switched off, and the TV was put to sleep.

```
adb shell am broadcast -a app.kleer.FAULT -p app.kleer --es kind status --ei code 404 --ei count 4
adb logcat -s KleerFault
```

## Results

Playing War S1E4 (1080p, about 1.5 Mbit/s, two minutes of buffer) unless noted.

The last column is what the code did before, read from the code or seen in the earlier pass. Only the sleep row was measured again on the old behaviour.

| Failure | What the viewer saw | Before this change |
| --- | --- | --- |
| Link expires mid-episode (404 on the old link, fresh link works) | Nothing. | Nothing (already handled). |
| Connection cut three times in ten seconds | Nothing. | Nothing. |
| Name lookups fail for 20 s (router or DNS blip) | Nothing; the buffer refilled afterwards. | Loading gave up after 7 s and playback ended with "server could not be found" when the buffer ran out, up to two minutes after the blip was over. |
| Server stops sending for 70 s | Nothing. | Nothing at this bitrate. |
| Wi-Fi off for 25 s (real) | Nothing. | Not measured. |
| Wi-Fi off for 150 s (real) | Two minutes of playback from the buffer, then "Connection interrupted, reconnecting" for 32 s, then playback carried on in the same player 6 s after Wi-Fi returned. | Not measured. |
| Wrong bytes in the download (what Real-Debrid does to a stale connection) | Two minutes later, a four-second "reconnecting" pause, then playback at the same place. | "This source could not be played" card. |
| Source dies for good mid-episode (404 on every request) | The buffer played out, then about 10 s of the title's artwork with "That source isn't working. Trying another…", then another source playing at the same place, with a short note saying so. | "This link expired" card. |
| Connection to everything refused for three minutes | Buffer, 30 s of "reconnecting", then a card: "The source can't be reached right now. Playback will carry on by itself when the connection is back." Nine seconds after the connection returned, playback restarted at the same place without a key press. | "The source could not be reached" card until Try again was pressed. |
| First source dead when Play is pressed | Picture after about 12 s instead of 6: one fresh start of the same source, then the next best source. | "This link expired" card. |
| A source picked by hand from the list is dead | The same: one fresh start, then another source, picture after about 12 s. | Error card. |
| Every source answers with a web page | 30 s of trying (five sources, twice each), then one card naming the failure and how many sources were tried. Try again worked once the fault was lifted. The limits were tightened afterwards to the chosen source twice and three others once each, about half the wait; that is unit-tested, not re-timed on the TV. | Error card after the first source. |
| Server accepts the connection and never sends (start) | 20 s, a fresh start, 20 s, one other source, 20 s, then the card (65 s). | A spinner for several minutes, then a card. |
| TV put to sleep while playing, woken 95 s later (real) | The player, paused at the same place over the title's artwork, Play focused. OK resumed in 5 s. | The app had been killed: a cold start onto the title's page. |
| Home pressed, back after 3 s | The live player, paused; OK resumed at once. | The same. |
| Home pressed, back after 45 s | As after sleep: paused at the same place, OK resumed in 5 s. | The same kill as in sleep once the app had been away about a minute. |
| Paused for seven minutes, then Play | Resumed at once; no error in the 75 s watched afterwards. | The same (fixed in the earlier pass). |
| English subtitles switched on and off | Shown above the controls, gone when switched off. | Not exercised before. |

Not reproduced on the TV: decoder and audio output errors (their recovery is unit-tested and unchanged in kind), a picture that is "playing" without moving (unit-tested), a short notice clip served in place of the video (unit-tested), torrents, live streams.

## What changed

**Recovery above the player** (`PlaybackController`, `PlaybackHealing.kt`). A failure the player could not get past used to go straight to the error card. Now:

- Failures that a fresh start can fix (connection, expired link, damaged file, a web page instead of video) restart the same source at the same place: once if it had not started yet, twice if it had been playing. A minute of healthy playback resets the count.
- Failures that are about the source (codec, format, Dolby Vision, protected, a second failed start) start the next source of the same video at the same place. The app supplies it (`AlternativeSources.kt`): ranked order from just below the failed source, never a download-first source, a torrent or a cinema recording in place of something better, never the same file listed twice, never something this TV cannot decode. After a Dolby Vision failure a source without it goes first. Up to three other sources.
- A source the viewer picked knowing it is slow (a download, a torrent) is never swapped and gets all the time it needs to start.
- When nothing answers at all, restarts and other sources are not used up. The card says playback will carry on by itself, the server is tried every ten seconds for up to half an hour, and playback restarts where it stopped when it answers.
- If the viewer had paused, the restart stays paused. A restart comes back at the exact place, including in the last minutes, where a normal resume would start the video over.
- The card that is finally shown is about the source the viewer was watching, says how many others were tried, and Try again goes back to the source that last worked.

**Playback that stops without an error** (the controller's half-second tick). Nothing received for 20 s while starting, a buffer nothing arrives for during 45 s, or a picture "playing" with the position not moving for 15 s is treated like the failure it amounts to. A start that is slow but receiving is left alone. A source Play chose that turns out to be a short clip (a provider's "not ready" notice, a sample) is swapped for the next source once.

**Inside the player.**

- A name that stops resolving or a reset handshake, on a source that was playing, is retried with backoff instead of ending loading after three tries.
- A dead-link answer gets its quick retry even when the connection was cut just before (the cut used to count against it), and three retries when the source was playing.
- A file that was playing and then reads as damaged is reopened at the same place, twice at most.
- Once a download is flowing, 12 s of silence gives the connection up for a new one. It was 30 s: after the real Wi-Fi outage the download hung and the player waited that out twice, resuming with three seconds of buffer left.

**Sleep and Home.** A Google TV freezes an app some seconds after it leaves the screen. A frozen app that still holds a video decoder is called by the decoder's driver, and Android kills a frozen process that was called ("Sync transaction while in frozen state" in `dumpsys activity exit-info`). So every sleep or longer visit to Home killed Kleer. On a TV the player is now let go five seconds after the app is hidden, keeping the source, the place and the screen; the process survives and the paused player is there on return.

**Screen.** While a video is starting or recovering, only the status and Cancel are shown: they used to sit on top of the seek bar and the transport buttons. A parked player shows the title's artwork instead of black. Numbered addon subtitles lost their closing bracket ("English · Addon (1"); fixed.

**Episodes.** Holding OK on an episode (long-press on a phone) ticks or unticks it as watched, with a note saying which. This is the way to tick an episode seen elsewhere, or one skipped to its end, and to take back a tick.

## Limits

- Mid-episode recovery by restart or by another source costs one interruption of about 5 to 15 seconds. It happens when the buffer runs out, not when the fault occurs, because Media3 cannot restart loading under a playing buffer.
- Another source is taken from the list the title's page already holds. For Comet these are resolver addresses that stay valid; an addon that hands out short-lived direct links would have stale ones late in a film, and the card's Refresh sources is the way out.
- "Mark watched" on a series still does not tick its episodes. The core sets that flag by itself once any one episode has been watched, so it does not mean "all of it", and tying the ticks to it would wipe or invent history.
- After sleep, playback does not start by itself: the viewer presses OK. That is deliberate.

## Left on the TV

War (itself left by the earlier pass) was used for every test, and the testing got far enough into S1E4 for the core to tick the episode and flag the series watched. It was put back: S1E4 at 0:38 (49 minutes left, as found), the tick removed with the new hold-OK, the series unmarked. It now leads the Continue Watching row because it was played last; the other entries were not touched. Subtitles are off as before; the remembered subtitle language is now English. The build on the TV is the ordinary release, without the fault injection.
