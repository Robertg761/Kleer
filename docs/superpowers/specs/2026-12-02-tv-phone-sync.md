# TV and phone sync: build spec

Decided with Robert on 2026-12-02. Terms are defined in `GLOSSARY.md`; the why is in ADR 0001 and ADR 0002.

## What the person gets

- Kleer works fully as a **Guest**. Settings gains an **Account** section: "Sign in to sync your TV and phone".
- **Phone sign-in**: type an email, get a 6-digit **Sign-in code**, type it. No passwords, no separate sign-up (the first code creates the account).
- **TV sign-in**: the TV shows a QR code and a short code. The QR is an https link on Kleer's sign-in page. On a phone with Kleer installed it opens Kleer, which asks "Sign in this TV?" (the phone signs in first if needed). Without Kleer it opens the web page, which does the email code and then approves the TV. The TV signs itself in within a few seconds of approval. Codes expire after 10 minutes.
- **What syncs**: Watch progress (Continue watching), Watched marks, the Library and Installed addons (including their settings, for example a Real-Debrid key). Playback, subtitle, audio-language, Skip intro and frame-rate settings stay on each device.
- **When**: progress is sent while playing (every 90 seconds) and on pause, stop, next episode and finish; everything is fetched when the app opens or returns to the foreground, and when the network comes back.
- **First sign-in on a device**: what's already on the device is merged into the account. For a title both sides know, the most recent change wins.
- **Conflicts afterwards**: the most recent change to each title wins. Changes made offline are kept and sent later. Installed addons merge one addon at a time: an addon installed on one device and a different one installed on the other both survive; only a clash over the same addon goes to the latest change. Order follows the latest reorder.
- **Sign-out**: the device goes back to a fresh Guest (progress, Library and addons leave the device; they stay in the account). If some changes haven't reached the account yet, Kleer says so and offers "Wait until it's synced" or "Sign out anyway".
- **Stremio import**: in Settings > Account, "Import from Stremio": sign in with the Stremio email and password once, and the Stremio library, watch history and addons are merged into the Kleer account (same latest-wins rules). Kleer never keeps the Stremio password or key afterwards and never syncs with Stremio again.
- One account per household for now. Profiles and Trakt come later.

## How it's built

### Service (Supabase project "kleer")

- **Auth**: Supabase Auth, email one-time code (6 digits), sign-ups allowed, no password.
- **Edge function `kleer`** (no Supabase JWT check; it does its own auth). `POST /functions/v1/kleer/api/<method>` implements the Stremio API subset the core calls, with the Stremio request/response JSON shapes:
  - `loginWithToken { token }`: the token is a Supabase access token, a one-time TV sign-in token, or an existing Kleer session key. Returns `{ authKey, user }`. A session key is a random 32-byte value, stored only as a SHA-256 hash in `sessions` with user, device label and timestamps.
  - `logout { authKey }` revokes that session.
  - `getUser`, `saveUser`: return/accept a minimal user (id, email); settings are ignored (settings stay per device).
  - `datastoreMeta`, `datastoreGet`, `datastorePut` for collection `libraryItem`: rows in `library_items (user_id, id, mtime, item jsonb)`. Put keeps the stored row when the stored mtime is newer (latest change wins on the server too).
  - `addonCollectionGet` returns the account's merged addon list. `addonCollectionSet` is accepted and ignored; addon changes go through `kleer/addons` below so they can merge per addon.
  - Anything else (`events`, `seekLog`, `getSkipGaps`, `getModal`, `getNotification`, ratings) returns an empty success.
- The same function serves `POST /functions/v1/kleer/<path>` for what the Stremio protocol can't express:
  - `addons/sync { authKey, changes: [{ key, descriptor?, enabled, removed, position, mtime }] }` merges per addon (key = SHA-256 of the transport URL, as `opaqueKey` today) and returns the merged list.
  - `tv/start` returns `{ code, pollSecret, url }`; `tv/approve { code, authKey | supabaseToken }`; `tv/poll { code, pollSecret }` returns a one-time `token` once approved.
  - `stremio/import { authKey, stremioAuthKey }`: reads the Stremio library (`datastoreGet all`) and addon collection from api.strem.io and merges them in. The Stremio key is used for that one request and never stored.
- **Tables**: `sessions`, `library_items`, `addons (user_id, key, descriptor_encrypted, enabled, removed, position, mtime)`, `tv_sign_ins`. Row-level security on, with no direct client access; only the edge functions (service role) touch them. Addon descriptors (whose URLs carry debrid keys) are encrypted at rest with AES-GCM; the key was generated inside the database and lives in Supabase Vault, readable only by the service role.

### Core patches (`vendor/stremio-core`, recorded in KLEER_PATCHES.md)

- `API_URL` and `USER_LIKES_API_URL` come from the Kleer service URL instead of strem.io, so the session key never reaches Stremio.
- Signing in and out keeps the device's own `Settings` instead of resetting to defaults.

### App (`core-bridge` + `app`, shared by phone, TV and desktop)

- `AccountClient`: plain HTTPS (no Supabase SDK) for the email code (`/auth/v1/otp`, `/auth/v1/verify`) and the `kleer` function.
- `CoreFacade` gains `signIn(token)`, `signOut()`, `syncNow()`; it dispatches the core's `Authenticate(LoginWithToken)`, `Logout`, `SyncLibraryWithAPI` and `PullAddonsFromAPI`. Before the first `Authenticate` it uploads the Guest library (from core storage, with its mtimes) and addons so nothing on the device is lost. Addon changes are recorded as per-addon changes and sent through `addons/sync`.
- Sync triggers: app start and foreground, network regained, and after the player unloads.
- Sign-out check: compare local mtimes with `datastoreMeta` and look for unsent addon changes.
- UI: Settings > Account on phone and TV (signed-out, code entry, TV QR screen, signed-in with email, "Sync now", Sign out, Import from Stremio). The TV approval screen on the phone opens from the QR's App Link (`assetlinks.json` served by the web page).

### Web page (Vercel project "kleer-web", from `web/` in this repo)

Local test copy of the service: `node --experimental-strip-types supabase/tests/local-server.ts --port 18765` (in-memory; fake tokens `jwt:<email>`). Service tests: `node --test --experimental-strip-types supabase/tests/`.

One static page: `/tv?code=…` does the email code with Supabase Auth and calls `tv/approve`. Also serves `/.well-known/assetlinks.json` for the App Link.

## Testing

- Edge functions: Deno tests for merge rules (latest wins per title, per-addon merge, tombstones, stale put rejected), TV sign-in expiry and one-time tokens, and that no response or log contains a session key or addon URL.
- Core: real-core JVM tests against a local fake of the `api` function: sign in merges a Guest library, progress pushed after pause, a second device pulls it, sign-out clears the device, settings survive sign-in.
- App: JVM tests for the Account screens on phone and TV (TV shell harness), the sign-out warning, and the sync triggers.
- End to end once deployed: phone and TV against the real service before any release.

## Out of scope for now

Profiles, Trakt, live second-by-second sync, syncing settings, recent searches and imported torrent files.
