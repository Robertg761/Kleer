# Glossary

## Accounts and devices

**Kleer account**
The identity a person signs in with so that their devices share what they've watched and set up. Kleer runs the service behind it.
_Avoid_: Stremio account, profile, user

**Guest**
Using Kleer on a device without signing in to a Kleer account. Everything stays on that device. Kleer works fully as a Guest; an account only adds sync.
_Avoid_: offline mode, local account

**Profile**
One person watching under a **Kleer account**. Each profile has its own **Watch progress**, **Watched marks** and **Library**; **Installed addons** belong to the account and are shared. A device watches as one profile at a time, chosen on "Who's watching?".
_Avoid_: user, sub-account, Stremio profile

**Profile PIN**
Four digits a **Profile** can ask for before anyone switches to it. Checked on the device: it keeps a person's list private in the household, it is not strong security.
_Avoid_: password, passcode

**Kids profile**
A **Profile** that shows only titles rated at or under its limit (Little kids, Kids, Teens); titles with no rating are hidden. Leaving it or changing it needs the **Main profile**'s PIN.
_Avoid_: child account, parental mode

**Main profile**
The profile every **Kleer account** starts with. It holds everything the account synced before profiles existed, and can be renamed but not deleted.
_Avoid_: owner, default profile

**Sign-in code**
The short one-time code emailed to a person to sign in to their **Kleer account**. There are no passwords.
_Avoid_: password, PIN, OTP

**TV sign-in**
Signing a TV in to a **Kleer account** by scanning the QR code it shows with a phone and approving it there, instead of typing with the remote.
_Avoid_: pairing, linking, device code

**Sync**
Keeping a Kleer account's devices showing the same state, by sending changes to the Kleer account service and fetching them on the other devices.
_Avoid_: cast, handoff, link

**Service key**
A free key from an outside service (MDBList, TMDB) that a person pastes once in Settings, under Service keys, so Kleer can ask that service for them (scores, film series). Kept on that device only, never synced, and shown only by its last four characters.
_Avoid_: API key (in the app's words), token, credentials

**Film series**
Films that belong together (TMDB calls it a collection, for example "The Dark Knight Collection"), shown as a row on each film's page in watching order, which is release order. Needs a TMDB service key.
_Avoid_: collection (in the app's words), franchise, saga

**Trailer**
A short YouTube video of a title, named in the title's metadata, that Kleer plays inside the app, full screen, through YouTube's own embedded player (never another app). The Trailer button shows only when the title has one and the device can play it.
_Avoid_: preview, teaser (for the button), clip

## What sync carries

**Watch progress**
How far into a movie or episode a person stopped, used to resume it and to fill Continue watching.
_Avoid_: resume point, time offset, position

**Watched mark**
The fact that a person has finished, or marked as finished, a movie or episode.
_Avoid_: seen, completed

**Library**
The titles a person has saved to come back to.
_Avoid_: My list, watchlist, saved

**Finished title**
A movie with a **Watched mark** and no **Watch progress**, or a series with a **Watched mark** and no episode waiting to be continued. The Library's Watched tick, its "Unwatched" filter and "Surprise me" use this meaning. "Hide watched titles" is stricter for a series: it leaves out finished films, and a finished series only when the app also knows no released episode is still unwatched (until episode lists can tell, every series stays on Home and catalogs).
_Avoid_: seen, completed, done

**Installed addons**
The addons a person has added, in their chosen order, with each addon's settings (for example a debrid service key).
_Avoid_: plugins, sources

**Simkl connection**
A **Profile**'s link to its own Simkl account (a separate tracking service), made on this device in Settings. **Watched marks** set in Kleer are sent to Simkl's history, and Simkl's watchlist shows as a Home row. Never synced through the **Kleer account**.
_Avoid_: Simkl sync, Simkl login

**Viewing stats**
A **Profile**'s page of how much they have watched: time watched, titles finished, Most watched, top genres and "Your year". Every hour figure is real playing time from the **Viewing log**, labelled with the day the log began ("Since 10 Dec 2026"); nothing before it is estimated. The synced viewing history gives only counts (films and episodes finished) and the order of Most watched (and of top genres until the log has a month of data); its overall time watched is never shown, because it counts most of a series twice.
_Avoid_: analytics, insights, wrapped

**Viewing log**
A device's own dated record of how long each **Profile** (or the **Guest**) played each title, a line per title per day, counted in real time while playing. It is not synced and never leaves the device, and starts empty on each device.
_Avoid_: watch history (that is the synced one), scrobbles

## Home

**Home rows**
The rows of titles on Home below the billboard, one per addon catalog (and any row Kleer adds itself). Each **Profile** can choose which show and in what order; the choice stays on the device and does not sync. Continue watching is not one of them: it always comes first.
_Avoid_: shelves, catalogs (in the app's words), sections

**History rows**
Home rows Kleer makes from a **Profile**'s own viewing: "Because you watched <title>" and "More <genre>". Built from the installed metadata addon (Cinemeta), kept on the device per profile, never synced. A Guest or a profile with too little history gets none.
_Avoid_: recommendations, suggestions, For you

## Switching to Kleer

**Stremio import**
A one-time copy of a person's Stremio library, watch history and addons into their Kleer account, for people switching from Stremio. It never keeps the two in step afterwards.
_Avoid_: Stremio sync, migration

## Playback

**Intros and recaps**
The opening titles and "previously on" part of a series episode, found in community timestamp databases. The setting of the same name offers a Skip button over them (the default), skips them by themselves once per viewing, or is off.
_Avoid_: outro (that is the credits, which are never skipped by themselves), auto-skip

**Rewind when resuming**
Starting a few seconds before the place the viewer left, when a title is resumed from its saved place (Resume, Continue watching), or when Play is pressed after a pause of a minute or more on a player Kleer had let go while it was out of sight (on a TV 5 seconds after leaving Kleer; on a phone when Android stops the background player). Play on a paused player that is still on screen carries on where it is, so nothing buffered is thrown away. The setting of the same name chooses how many seconds (5 by default) or Off. It never moves the saved **Watch progress** back.
_Avoid_: replay, back-off

**Subtitles after skipping back**
With subtitles Off, a short skip back by the viewer (a minute or less) shows subtitles until playback passes the place they skipped back from, then hides them again. The viewer's saved subtitle choice stays Off. A setting of the same name turns it On (default) or Off.
_Avoid_: show on skip back, temporary captions

**Sound timing**
A correction the viewer makes during one video to move its sound earlier or later against the picture, for a file whose sound is out of step. It belongs to that video's file: a restart of the same file keeps it, another video or another source starts in sync.
_Avoid_: audio delay, A/V offset, lip sync

**Chapter**
A named part of a video that the file itself marks (Blu-ray remuxes and many film releases do). The player shows chapter starts as marks on the seek bar and lists them under Chapters; choosing one seeks there. A file without at least two chapters shows nothing.
_Avoid_: scene, bookmark, marker

**Clearer voices**
A Playback setting, Off unless the viewer turns it on, that lifts dialogue and evens out loud scenes so voices stay audible at low volume on TV speakers. It applies to sound Kleer decodes itself, never to sound sent undecoded to a TV or receiver. Because it is made for TV speakers, surround sound plays as stereo while it is on (low effects kept, as in Android's own mix).
_Avoid_: dialogue boost, night mode, DRC

## Sources

**Source preferences**
The viewer's quality ceiling, size limit and preferred kind of release on one device. They shape what Play picks by itself (Play, Resume, Next episode, the switch to another source after a failure), never a source the viewer picks from the list. Soft: when nothing fits, Play takes the closest source. They never outrank how soon a source starts, the viewer's languages, or the release a series is already being watched in (its binge group), and Resume keeps the source the video was last played from.
_Avoid_: source filter, quality filter

**Quality ceiling**
The highest resolution Play picks by itself ("Highest quality" in Settings): No limit, 4K, 1080p or 720p.

**Size limit**
The largest file Play picks by itself ("Largest file" in Settings), one choice with a number for films and a smaller one for episodes. A source whose size is not known is never held against it.

**Release kind**
What a release's name says it was made from: Remux, Blu-ray or WEB. The preferred one ("Preferred release" in Settings) wins between sources of the same resolution.

## Relationships

- A **Kleer account** can be signed in on many devices; a device is signed in to at most one **Kleer account**, or is a **Guest**.
- **Sync** carries a **Kleer account**'s **Watch progress**, **Watched marks**, **Library** and **Installed addons**. Playback and subtitle settings stay on each device.
- A **Kleer account** has one to six **Profiles**, the **Main profile** first. **Watch progress**, **Watched marks** and **Library** sync per **Profile**; **Installed addons** sync per **Kleer account**. A **Guest** has no profiles.

**Followed series**: a series in a profile's Library, or one the profile watched an episode of in the last 12 months (at most the 40 most recently touched). Its next episodes show on the Upcoming page, and an unwatched episode aired in the last 14 days shows in Home's "New episodes" row.

**Public list**: a list someone published on MDBList or TMDB (for example award winners) that a profile adds by pasting its link under Settings, Home, Lists on Home. Each one is a Home row that the Home rows page can move or hide. MDBList lists need no key; TMDB lists need the TMDB service key and stay off Home until one is saved. _Avoid_: catalog (that is an addon's), collection, watchlist.
