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

## Switching to Kleer

**Stremio import**
A one-time copy of a person's Stremio library, watch history and addons into their Kleer account, for people switching from Stremio. It never keeps the two in step afterwards.
_Avoid_: Stremio sync, migration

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
