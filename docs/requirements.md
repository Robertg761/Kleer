# Kleer requirements and Comet compatibility

Kleer is a new Stremio alternative for Android phones and Google TV. It must install existing Stremio addons through their manifest URLs and support Comet as a stream provider. The user expects to install Comet and use it as in Stremio, including direct torrent playback when returned by the addon. This document records requirements and compatibility research; it is not a claim that an app has been built. The proposed design is in [Kleer Android and Google TV design](superpowers/specs/2026-10-09-kleer-android-tv-design.md).

## Confirmed requirements

- Android and Google TV are the primary platforms.
- Existing Stremio addons must be installable using their normal manifest URLs.
- Comet must work as an addon provider through the same install-and-play workflow used in Stremio.
- Both Comet debrid URLs and direct torrent references are in scope. Kleer selects the appropriate playback backend automatically.
- Match Stremio's features, not only Comet playback. The [feature parity checklist](stremio-parity.md) is the release contract; incomplete items stay visible until implemented and verified.
- The app should improve on Stremio. A balanced improvement to browsing, remote navigation, addon management, and playback recovery is the proposed first-release direction.

## Proposed product direction

Use a native Kotlin Android application with shared addon and media data layers, separate phone and TV Compose interfaces, and Media3 for initial direct video playback. Reuse the public Stremio Rust core behind a maintained, pinned Kotlin/JNI adapter for application behavior; additional playback engines and services remain part of the parity work. Android's TV components provide remote-oriented interaction and focus behavior. [Android TV guidance](https://developer.android.com/training/tv/playback/compose), [Stremio core](https://github.com/Stremio/stremio-core)

The proposed initial user journey is install addons, browse or search, open a movie or episode, select a stream, play, and resume later. TV screens must work with a D-pad and Back button, preserve focus when returning from details or playback, and expose stream and subtitle controls without requiring touch.

## Comet compatibility requirements

Comet advertises stream resources rather than browsing catalogs. Kleer therefore needs a separate catalog and metadata provider alongside Comet. The configured Comet addon remains a normal Stremio addon; the client should not require a proprietary integration or hard-code a single hosted instance. [Comet manifest source](https://github.com/g0ldyy/comet/blob/f56677f05ed9a158f9a0338ad2f44d8efde35969/comet/api/endpoints/manifest.py)

- Accept HTTPS manifest URLs and the equivalent `stremio://` installation links. Pasting a manifest URL must remain available when Android routes an install link to another app.
- Keep the configured transport URL intact. Preserve deployment prefixes, access-token paths, and encoded configuration when deriving resource endpoints. Never recreate the endpoint using only its hostname.
- Treat configured addon URLs as credentials: keep them in private app storage and omit their paths and query strings from routine logs and error messages.
- Preview addon identity and capabilities before installation. Persist multiple configured instances independently, even when their manifest IDs match.
- Respect resource-specific content types and ID prefixes. Movie IDs, episode IDs, and anime IDs must be passed through without making every ID conform to an IMDb pattern.
- Preserve Comet's stream ordering and display its provider and release descriptions. Do not silently remove distinct provider choices during deduplication.
- Treat playback URLs as opaque. Support redirects, byte-range requests, seeking, and the request headers specified by the addon protocol. Do not prefetch playback URLs just to populate the stream list.
- Report an unavailable Comet instance without preventing catalog browsing or results from healthy addons.

The verified Comet manifest accepts movie and series requests for `tt` and `kitsu` IDs. Preserve returned episode IDs; do not convert Kitsu content to a stream type of `anime` or send unsupported TMDB IDs. Comet may return notice rows and playback status videos as well as ordinary media. The stream picker must not assume every response item is a playable release. [Comet stream source](https://github.com/g0ldyy/comet/blob/f56677f05ed9a158f9a0338ad2f44d8efde35969/comet/api/endpoints/stream.py)

Debrid playback uses a GET endpoint that can redirect with HTTP 302 or proxy the media. Test seeking through 206 Partial Content responses, and do not require a successful HEAD request before playing. Comet resolves its debrid credentials server-side; Kleer should use the returned URL without implementing its own provider authentication. [Comet playback source](https://github.com/g0ldyy/comet/blob/f56677f05ed9a158f9a0338ad2f44d8efde35969/comet/api/endpoints/playback.py)

Comet's configuration page generates both ordinary manifest URLs and `stremio://` install links. Default configuration has no debrid services and enables torrent mode. A debrid configuration produces a configured manifest URL. [Comet configuration source](https://github.com/g0ldyy/comet/blob/main/comet/templates/index.html)

## Confirmed playback scope

Support both Comet debrid playback URLs and direct torrent references. The user should not have to choose or configure a separate Kleer playback mode when installing the addon. Comet retains responsibility for its own provider configuration. [Comet supported modes](https://github.com/g0ldyy/comet)

Debrid URLs use the ordinary network playback path. Direct torrent references require a separate torrent backend before Media3 can consume their media. Installing the addon and listing its streams does not establish that both modes can play. Media3 also depends on the device's codec capabilities. [Stremio stream specification](https://stremio.github.io/stremio-addon-sdk/api/responses/stream.html), [Media3 supported formats](https://developer.android.com/media/media3/exoplayer/supported-formats)

## Acceptance checks for implementation

1. Install synthetic Comet manifests with bare, configuration-only, `/s/{token}`, and combined protected/configured paths from HTTPS and `stremio://` links; restart the app and verify the exact prefixes are retained.
2. Install two configurations with the same addon ID and verify each retains its own settings and identity.
3. Browse through a catalog addon, select an IMDb movie, IMDb episode, or Kitsu episode, and request the appropriate Comet stream resource using its unchanged ID.
4. Display direct URLs and torrent references accurately; never label an unsupported playback mode as playable.
5. For debrid playback, exercise a local fixture with a redirect and range-enabled video, including seeking and resume. No personal debrid account is required for this deterministic test.
6. Verify direct torrent metadata resolution, file selection, buffering, seeking, cancellation, and cache cleanup using a controlled legal test torrent before claiming support.
7. Complete the install, browse, select, play, and resume journey using only a TV remote, and repeat the journey with phone touch controls.
8. Confirm failed, slow, or malformed addon responses do not block healthy addons, and configured URLs do not appear in logs.
9. Show Comet notice rows and playback status videos without misrepresenting them as successful playback of the requested title.

## Build environment

The project began empty. The host is aarch64 Linux. Java, Rust, Gradle, Android SDK, and Android device tools were not found at the checked locations. Docker is installed, but this session cannot access its socket. The official Linux NDK requires an x86-64 host, so native builds need a working compatible runner or an explicitly established emulation environment. Implementation needs a reproducible Android toolchain and a build check. Emulator tests alone will not establish physical Google TV codec, HDR, audio, or remote behavior.
