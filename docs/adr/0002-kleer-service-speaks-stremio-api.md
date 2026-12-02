# Kleer's account service speaks the Stremio API protocol

Status: accepted (2026-12-02)

The vendored stremio-core already syncs the Library, Watch progress and Watched marks per title (each item carries an mtime; the newer side wins), pushes changes while playing (every 90 s, and on pause/stop/finish), and pulls the addon collection on sign-in. It does all of this against a fixed `API_URL` (`https://api.strem.io`).

Rather than write a second sync engine in Kotlin, Kleer patches the core so `API_URL` (and the ratings URL) point at Kleer's own service, and that service implements the small part of the Stremio API protocol the core calls: `loginWithToken`, `logout`, `getUser`, `saveUser`, `addonCollectionGet`, `addonCollectionSet`, `datastoreMeta`, `datastoreGet`, `datastorePut`. Anything else answers with a harmless empty result.

Kleer-specific behaviour the protocol can't express lives beside it, not inside the core: email-code sign-in (Supabase Auth), TV sign-in by QR, per-addon merging of Installed addons, Stremio import, and the "unsent changes" check before sign-out.

Trade-off: we're bound to the shape of a protocol we don't own and to the core's sync timing; in return the sync that ships is the one already battle-tested in Stremio's apps, and switching engines later only means replacing the service, not the app's data model. Considered: a Kotlin sync engine reading and writing the core's storage directly (more code, and the running core would not see outside writes); Supabase's realtime/client SDK in the app (pulls a large dependency into the TV app and duplicates the core's library model).
