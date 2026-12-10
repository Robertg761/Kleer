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

**Installed addons**
The addons a person has added, in their chosen order, with each addon's settings (for example a debrid service key).
_Avoid_: plugins, sources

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

## Relationships

- A **Kleer account** can be signed in on many devices; a device is signed in to at most one **Kleer account**, or is a **Guest**.
- **Sync** carries a **Kleer account**'s **Watch progress**, **Watched marks**, **Library** and **Installed addons**. Playback and subtitle settings stay on each device.
- A **Kleer account** has one to six **Profiles**, the **Main profile** first. **Watch progress**, **Watched marks** and **Library** sync per **Profile**; **Installed addons** sync per **Kleer account**. A **Guest** has no profiles.

**Followed series**: a series in a profile's Library, or one the profile watched an episode of in the last 12 months (at most the 40 most recently touched). Its next episodes show on the Upcoming page, and an unwatched episode aired in the last 14 days shows in Home's "New episodes" row.

**Public list**: a list someone published on MDBList or TMDB (for example award winners) that a profile adds by pasting its link under Settings, Home, Lists on Home. Each one is a Home row that the Home rows page can move or hide. MDBList lists need no key; TMDB lists need the TMDB service key and stay off Home until one is saved. _Avoid_: catalog (that is an addon's), collection, watchlist.
