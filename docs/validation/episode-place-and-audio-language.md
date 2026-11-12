# The time left on a card, and subtitles that came on with subtitles Off

Date: 2026-11-12. Source at the start: `3c42550`; landed on `95af578`. Two faults were seen on the Google TV Streamer during the [frame-rate pass](frame-rate-start.md) and left for this one:

1. Love, Death & Robots cards showed the wrong time left ("18m left", "4m left"), and the player then opened at 0:00.
2. German, and earlier Portuguese, subtitles appeared on Dexter: Resurrection S1E7 while subtitles were set to Off.

## 1. The time left

The core keeps one place for a title: the id of a video, a position and a length. Three things made that place describe no real video. All three were reproduced against the real core on the host (`CoreEpisodeProgressIntegrationTest`, a fixture series with three episodes) before anything was changed.

| What happened | What was saved | What the viewer saw |
| --- | --- | --- |
| An episode was played to its end. | The core moves on to the next episode at its first millisecond and keeps the finished episode's length. | "S1 E12 · 18m left" for an episode nothing had been played of, with the length of the one before. With episodes of one length the number looks plausible; Love, Death & Robots runs from 6 to 18 minutes, so it was plainly wrong. |
| Another episode was opened (the episode list, Next, Previous). | The core clears the position when it loads the episode but keeps the previous episode's id and length until a `TimeChanged` arrives. Kleer sends a playback's first report as a `Seek`, which sets position and length and never the id, and every change of the library put the position back to the start. Until the second report, ten seconds in, the place was the old episode's id, position 1 ms, and the new episode's length. | A card naming the previous episode, "left" by the whole length of another one, opening at 0:00. |
| An episode was opened and stopped before anything was reported (backed out of while loading, a source that never started). | The previous episode's id, position 1 ms. | The place in the episode the viewer had been in the middle of was gone. |

What changed:

- **A place that is not begun shows no time left and no progress** (`LibraryEntry.begun`, `currentDurationMs`). The Continue Watching rows on Home and in the Library show the episode ("S1 E12") alone, the Library grid says "Next: S1 E12", and the episode list no longer marks it "In progress · 0 min".
- **The first report of another episode names it** (`CoreFacade.adoptPlayingVideo`). Before a report, when the place still names another video, the bridge sends the core an empty `TimeChanged`, which changes the id and nothing else. Every report checks, so one lost to the core's own follow-up work is made up five seconds later.
- **An episode nothing was reported of gives the place back** (`CoreFacade.leaveUnplayedVideo`). The bridge remembers where the title was before the episode was loaded, and on Stop puts that back with a `Seek`. A place that was already in the closing credits is not put back; the title moves to the episode just opened instead.

The vendored core is unchanged.

Not covered: a length that was saved wrongly before this change stays until that title is played again. Interstellar's "3m left" beside a bar at 40% was a five-minute clip's length saved under the film; clips that short have been kept out of the history since `b011de1`, and the film's next real playback replaces the length.

## 2. Subtitles with subtitles Off

Off has one deliberate exception: a track flagged "forced" in the language of the playing audio (translated signs, a few lines of foreign dialogue) is still shown. With subtitles Off nothing else in Kleer selects a subtitle, so German subtitles under Off mean German audio was playing. The session that saw them was reading screenshots and could not hear the audio.

How German audio came to play is the part that is **not confirmed**. The likely way: a German release of an English show marks the dub as the default audio track, and Media3 ranks that mark above the device's language unless a language is asked for outright (`DefaultTrackSelector`: the default flag is compared before the locale match). Kleer asked for a language only after the viewer had picked one in the player, so on a device set to English such a file plays its dub, and the dub's forced subtitles follow it onto the screen. The other way is a German track picked in the player by a stray key press during testing, which Kleer then remembers as the audio language. The TV pass below could not tell the two apart: by then the build before this change already played the file's English track.

What changed:

- **Until the viewer chooses an audio language, the device's languages are asked for** (`preferredAudioLanguages`), in the device's order. A file with an English track plays it on an English device whatever the file marks as default; a file without one plays its default as before. "Use system audio language" in the player now does what it says.
- **A commentary is not played for its language** (`mainAudioInstead`). Asking for English would otherwise land on the director's commentary of a French film whose only English track is that. When the automatic choice is narration or commentary and no ordinary track speaks that language, the file's own main track plays.

Off still shows a forced track in the audio's language. A file with no audio in the device's language still plays its own, with its forced subtitles. An audio language picked in the player is still remembered and wins over the device's.

## Verification in the cloud

On `17770ca` (this change on main `95af578`, which has the television player overlay):

- `testDebugUnitTest`: 891 tests, none failing (21 real-core tests skipped without the host library), `:playback:lintDebug`, and the instrumented tests compile.
- `:core-bridge:testDebugUnitTest` with the core built for the host (`-Pkleer.nativeHostLib`): 76 tests, none failing, none skipped. The three new real-core cases: a finished episode leaves the next one not begun; the first report of another episode names it and a later report does not reset it; an episode stopped before any report leaves the place as it was. The last two fail without the change ("expected 1:3 but was 1:2", "expected 120000 but was 1").
- New JVM cases: `EpisodePlaceTest` (what the bridge sends around a change of episode, against a stand-in core, including the closing-credits case), `DetailPresentationTest.anEpisodeNotBegunShowsNoTimeLeftAndNoProgress`, `PlaybackClassificationTest` (the device's languages, the commentary rule).
- `Media3LanguagePreferencesTest` (instrumented, not run here) expected no audio language without a choice; it now expects the device's.
- An older real-core test, `CoreFinalReviewIntegrationTest.stoppingDuringNativeMetadataCancelsStartupWithoutPreparingEngine`, hung now and then: 1 run in 12 on main, 2 in 10 with this change. It awaited the cancelled start without running the test scheduler that start resumes on. With that wait added, 16 runs of 16 pass.

## On the TV

Google TV Streamer, 2026-11-12, release build of `44e0f1d` (armeabi-v7a) installed over the app with its data kept, driven with adb key events and read from screenshots; nobody listened to the sound. `17770ca` differs from that build by one test only.

| Check | Result |
| --- | --- |
| A card for an episode not begun | Pass. Love, Death & Robots showed "S1 E13 · 11m left" before the install and "S1 E13" with no time and no bar after it; its episode list no longer says "In progress · 0 min". War S1E4 played to its end and left during the "Playing in 9 s" countdown: "S1 E5", no time, no bar. |
| The first seconds of another episode | Pass. Next from E4, left about 5 s into E5: "S1 E5 · 45m left" (E5 runs 44:37), and the card resumes E5 at about 0:10. |
| Back while the next episode loads | Pass, twice. E5 at 5:19, Next, Back on "Getting your video ready": still "S1 E5 · 40m left", and it resumed at 5:50 after 20 s more had been played. |
| Dexter: Resurrection S1E7, the German and English file (`Ger.Eng.DL.2160p.DV.HDR`), subtitles Off | English audio selected, Off selected, no subtitle text in 8 screenshots over a minute. **Not proof of the fix:** the build before this change showed the same on the same file an hour earlier (English selected, no text in 4 screenshots). The file carries German and English audio and fifteen subtitle tracks, Portuguese among them. |

Not checked on the TV: the Library grid's "Next: S1 E13" line (the Library held one film); a file whose only audio in the device's language is a commentary; whether this file plays German when nothing has ever been chosen, which is what would settle the cause in section 2. Selecting the German track on this file with subtitles Off and seeing its subtitles come on, then "Use system audio language" bringing English back, would confirm the mechanism and the fix in a few minutes.

Positions afterwards: War S1E4 at 2:21 and Dexter: Resurrection S1E7 at 0:27, as before; the other cards were not played.

Seen during the pass and not part of this change: Home often puts focus on the banner's "More info" instead of the card after coming back from a title page; pressing the TV's Home button on the "Up next" countdown and reopening Kleer returns to the countdown.
