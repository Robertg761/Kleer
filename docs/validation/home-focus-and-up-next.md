# Focus on Home after a title's page, and the "Up next" countdown after leaving Kleer

Date: 2026-11-12. Source at the start: `6b9c39d`; landed on `80c44cd`. Two things were seen on the Google TV Streamer during the [time-left pass](episode-place-and-audio-language.md) and left for this one:

1. Coming back to Home after a title's page often put focus on the billboard's "More info" instead of where it had been. Twice that opened another title's page by mistake.
2. Pressing the TV's Home button on the "Up next" countdown and reopening Kleer went straight back to the countdown.

Both were worked out and checked on the JVM, with the television shell laid out at 960x540 dp and driven with the remote's keys, and then passed on the Streamer (the last section).

## 1. Focus on Home

`TvHomeFocusTest` renders the whole television shell (rail, Home, a title's page) over a stand-in core and presses keys. On `6b9c39d` it showed three faults, and the first is the one the report describes:

| The way there and back | Before | Why |
| --- | --- | --- |
| A Continue watching card, Up to the billboard (which is showing that card's title), "More info", Back from the page. | Focus on "More info" of a different title: the one the billboard's rotation was on. | Only the focus was kept, not the title the billboard was showing. The billboard started over on its rotation, and its first button there is "More info". This is the only way to a title's page from a Continue watching card other than the Menu key, so it is the likely route of the TV pass. |
| A card in a shelf further down, OK, Back from the page. | Focus on the first card of the shelf above. | Home's saved card takes focus back one frame after it is laid out. Before that the shell hands focus to whatever is nearest the top left. When that was the billboard's button the report was ignored, as intended; when it was a card, that card replaced the saved one. |
| A card, Left to the rail, Right. | Focus on the first card of the shelf above. | Home never told the content area which control it had left, so re-entry went to the top left. |

What changed, all in `BrowseScreens.kt`:

- **The billboard comes back on the title it was showing.** Home keeps the key of the card whose title the billboard took up last (`spotlit`) and finds the title again from it (`heroForCard`), with its place as it is now. The billboard's second button ("More info" beside Resume, "My list" beside More info) has a focus key of its own, so it gets focus back like any card.
- **Until the saved control has focus again, nothing else can replace it.** Any other control that reports focus in that moment is only noted. The wait ends when the saved control takes focus, at the first press of the remote, or after two seconds, and in the last two cases focus stays where it is and that control becomes the saved one.
- **The content area enters at the control that was left** (`LocalContentFocusMemory`, as the Library and Search already did). Right from the rail goes back to the card, and on the way back to Home the shell's first focus goes straight to the saved control: frame by frame, focus goes from the page's button to the card with nothing in between, so the list does not start scrolling to another shelf first.
- **The leaving copy of Home does not record focus** (`LocalPaneExiting`). While the next screen fades in, Home is still composed; focus passing through it then says nothing about where the viewer was. This one is a precaution: it was not seen to happen on the JVM.

A Continue watching card opened with the Menu key already came back right and still does.

## 2. The "Up next" countdown

The countdown was meant to pause while Kleer is out of sight. It read the activity's state during composition, and Compose does not recompose a stopped activity (`WindowRecomposer`: `ON_STOP` pauses the frame clock; checked in the library Kleer ships). So on a device, going by the code, the countdown never heard that the app had been left: it went on behind the TV's home screen, and when it ran out it asked for the next episode, which then started when Kleer was opened again. Opened again within the ten seconds, the countdown was simply still running, which fits what the TV pass saw. Had it been told, it would have started over from ten on the way back, which is no better: an episode starting by itself seconds after Kleer is opened, perhaps the next evening.

What it does now: **leaving Kleer while an episode has ended calls the countdown off for that ending.** Coming back shows the same card, "Up next" with the next episode named and "Next episode" in focus, and nothing starts until it is pressed. Staying on the screen is unchanged: the next episode starts after ten seconds.

How: the player listens to the activity's `ON_STOP` itself instead of reading its state in composition, and the countdown checks after each second whether it was called off. A change of configuration (a phone turning) is not leaving; picture in picture does not stop the activity.

Considered and not done: leaving the player altogether when the app is left on the ended card, so that Kleer opens on Home. A paused video is kept when Kleer is left and comes back as it was; an ended one coming back as it was, one press from the next episode, is the same rule.

## Verification in the cloud

- On this change over main `80c44cd`, `testDebugUnitTest`: 900 tests, none failing (21 real-core tests skipped without the host library), `:playback:lintDebug`, and the instrumented tests compile.
- `TvHomeFocusTest` (new, 5 cases): Home opens on the billboard; a shelf card far down the list takes focus back and the remote moves on from it; a Continue watching card opened with Menu takes focus back; the billboard comes back on the same title and button; Right from the rail goes back to the card, also after Back has opened the rail. The three faults above fail on `6b9c39d` ("expected More info but was More info about Film 1", "expected Premiere 4 but was Show 1", "expected Show 1 but was Film 1").
- `PlayerTvOverlayTest`: `leavingTheAppOnTheCountdownCallsItOff` (the activity is stopped at "Playing in 8 s" and started again: nothing is asked for while away or afterwards, the card and its focus are still there, OK plays the next episode) fails on `6b9c39d`; `theCountdownStartsTheNextEpisodeWhenKleerStaysOnScreen` passes on both.
- Both classes, five runs of five passing.

What the JVM cannot show: the test's composition keeps running while the activity is stopped, so the countdown going on unseen (the cause in section 2) is read from the library, not reproduced; and which control the window focuses when a focused one is removed differs between Robolectric and a device.

## On the TV

Google TV Streamer, 2026-11-12, release build of main `6261812` (armeabi-v7a) installed over the app with its data kept, driven with adb key events and read from screenshots and the log. All nine checks pass.

| Check | Result |
| --- | --- |
| A Continue watching card, Up, Right to "More info", OK, Back. | Pass, three runs (War, Dexter: Resurrection, Love, Death & Robots). The billboard stayed on the same title with "More info" in focus, and OK opened that title again. Heart of the Beast never came up. |
| A card far down the list, OK, Back. | Pass. Primetime, the fourth card four shelves down: the same card in focus and the list where it was, in the screenshot taken at once and the one three seconds later. Right moved one card along and stayed. |
| A Continue watching card, Menu, Back. | Pass, on the second card. |
| A card in a lower shelf, Left to the rail, Right. | Pass: back on the same card. |
| Back on Home with focus on a card, then Right. | Pass: Back opened the rail, Right returned to the card. |
| Resume from a card, play a few seconds, Back. | Pass: focus on the card, the billboard on its title. |
| War S1E4 played to its end; the TV's Home button about two seconds into "Playing in 10 s"; thirty seconds away; Kleer opened again. | Pass. "Playback ended", "Up next" with S1 E5, "Next episode" in focus, no countdown, and the same twenty seconds later with nothing playing. The log has no decoder or playback start from Kleer while it was away. The same when Kleer was opened again after about three seconds. |
| OK on "Next episode" on that card. | Pass: episode 5 started. |
| The same ending, staying on the screen. | Pass: the countdown ran out and episode 5 started by itself. |

The cause given in section 2 is still read from the library: the old build was not run on the TV to watch its countdown go on unseen.

Positions afterwards: War S1E4 at 2:20 as before (episode 5 holds about twenty seconds of progress that Home does not show); no other title was played.

Seen during the pass and not part of this change: Down from the billboard goes to the first Continue watching card even when the billboard shows another card's title; after the countdown, episode 5 stayed on "Resolving source…" for several seconds, against under three after a press of "Next episode"; Kleer collects garbage about once a second during playback, and went on doing so for about 24 seconds after the Home button.

## Afterwards: Down from the billboard

The first of the things seen on the TV pass was taken up the same day (after the pass, so **this part has not been on the TV**): the billboard shows the title of the card last focused, but Down from it went by position, to the first Continue watching card. Down from either of the billboard's buttons now goes to that card when it is on screen (`LocalHomeCards`, the cards laid out now by focus key), and by position as before when the billboard is on its own rotation or the card is gone. `TvHomeFocusTest.downFromTheBillboardGoesToTheCardWhoseTitleItShows` fails without it ("expected Resume Dexter but was Resume War"). `testDebugUnitTest`: 901 tests, none failing (21 real-core tests skipped), with the lint and the instrumented tests' compile.

To look at on the next TV build: focus the second or third Continue watching card, wait a second, Up, Down. Expected: back on the same card, from "Resume" and from "More info" alike.
