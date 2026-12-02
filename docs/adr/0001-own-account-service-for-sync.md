# Kleer syncs through its own account service, not Stremio accounts

Status: accepted (2026-12-02)

Kleer will keep a person's devices in step through a Kleer account backed by a service we run, not through a Stremio account, even though the vendored stremio-core already knows how to sign in to Stremio and sync the library and addons with api.strem.io.

Kleer is meant to become a public alternative to Stremio. Building it on Stremio's account API would tie every Kleer user to a service we don't control and have no agreement to use from a third-party app, which Stremio could restrict or shut off at any time. Using Stremio accounts would have been far less work now; we accept the cost of running our own service to keep Kleer independent.

Considered: Stremio account (rejected for the reason above); Trakt as the only sync (covers watch history and progress but not addons or the Library); same-Wi-Fi device-to-device sync (no server, but fails as soon as the phone leaves the house).

The service runs on Supabase (hosted Postgres with sign-in and row-level security), chosen 2026-12-02 for its free tier and built-in auth. Because the data is plain Postgres, moving off Supabase later stays possible.

The phone-side TV sign-in web page is hosted on Vercel (chosen 2026-12-02), deployed from this repository.
