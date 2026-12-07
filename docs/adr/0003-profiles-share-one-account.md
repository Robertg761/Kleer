# Profiles live under one Kleer account, and a profile switch is a new session

Status: accepted (2026-12-07)

When sync was designed (ADR 0001) Robert chose "one shared account, profiles later". Robert asked for profiles on 2026-12-07: several people under one Kleer account, a "Who's watching?" screen and quick switching on the TV and the phone, like the big streaming apps.

Each profile has its own Watch progress, Watched marks and Library. Installed addons (and their debrid keys) stay with the account and are shared, because they are set up once per household and are not personal. Playback and subtitle settings stay with the device, as before. Up to six profiles; the main profile's id is the account's own user id, so everything synced before profiles is its history without moving any data.

The account service ties every session to one profile. The Stremio protocol calls the core makes (ADR 0002) read and write that profile's library, so the core needs no change to its sync: switching profiles asks the service for a session for the other profile (`profiles/switch`) and signs the core in with it, which replaces the device's library with that profile's. Everything the old profile has on the device is pushed first, and the old session is logged out only once the new one is in place, so a failed switch loses nothing and never signs the device out. The core keeps the device's last chosen source per video across the switch (a one-line core patch), since it belongs to the device, not the person.

A profile deleted on another device does not sign out the devices using it: the service answers their library calls as empty and their profile list with no current profile, and the app asks who's watching before going on.

Considered: separate core storage per profile on each device (instant offline switching, but a second copy of the library to keep in step, and the running core can't swap storage); profile-scoped library ids inside one library (would leak every profile's history to every device and break the core's per-title sync); Guest profiles without an account (left out: profiles exist to keep people's history apart across devices, which needs the account).
