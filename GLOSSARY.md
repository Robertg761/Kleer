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

## Switching to Kleer

**Stremio import**
A one-time copy of a person's Stremio library, watch history and addons into their Kleer account, for people switching from Stremio. It never keeps the two in step afterwards.
_Avoid_: Stremio sync, migration

## Relationships

- A **Kleer account** can be signed in on many devices; a device is signed in to at most one **Kleer account**, or is a **Guest**.
- **Sync** carries a **Kleer account**'s **Watch progress**, **Watched marks**, **Library** and **Installed addons**. Playback and subtitle settings stay on each device.
- A **Kleer account** has one to six **Profiles**, the **Main profile** first. **Watch progress**, **Watched marks** and **Library** sync per **Profile**; **Installed addons** sync per **Kleer account**. A **Guest** has no profiles.
