# Kleer Stremio feature parity

The user requires Stremio feature parity with Android phones and Google TV as the primary platforms. The initial Comet milestone is not the finished product. The repository now contains an Android foundation, but no complete parity row has been verified. Partial implementation is identified below; each row remains incomplete until its entire required behavior and evidence pass. See the [foundation validation record](validation/foundation.md) for the exact build/device status.

## Comparison baseline

The official download page lists Android Mobile 2.3.2 and Android TV 1.10.4 on October 9, 2026. These stable releases are the primary behavioral baseline. Experimental/Supporter and desktop/web features remain visible in separate groups so they are not accidentally dropped or presented as verified Android behavior. [Official downloads](https://www.stremio.com/downloads)

Source review establishes requirements, not exhaustive parity. Before closing the checklist, inspect the actual stable phone/TV settings and flows, add any omitted controls, and record the version, device, scenario, and result. Future upstream releases require a deliberate baseline update rather than silently changing the finish line.

## Core Android and TV capabilities

| ID | Required capability | Completion evidence | Status |
| --- | --- | --- | --- |
| P01 | Addon discovery, URL/deep-link install, configuration, update/removal and multiple providers; catalog, metadata, stream and subtitle compatibility | Comet plus catalog/subtitle fixtures; configured and protected paths survive restart; addon failures are isolated | **Implemented but unverified (partial)** — HTTP addon installation/preview, configured URL retention and management; full discovery/update/protocol and device/live-service acceptance pending |
| P02 | Home/Discover, search and filters, metadata, seasons/episodes, stream grouping and provider choices | Catalog-to-episode-to-stream journey on touch and D-pad; filtering/pagination follow manifests | **Implemented but unverified (partial)** — Catalog/search/details/episode/source screens; complete phone/TV filtering, pagination and UX acceptance pending |
| P03 | Library, sorting/filtering, watchlist, Continue Watching, watched/unwatched and episode progress | Process restart and library actions preserve the expected state | **Implemented but unverified (partial)** — Local library/watchlist/watched/progress and two-process journey; device run and complete sorting/filtering parity pending |
| P04 | Account and guest use; device linking; synchronized addons, library and playback position | Install on phone, find the addon on TV, resume the same title there; offline and reauthentication behavior tested | **Implemented (2026-12-02), not yet seen on devices** — Kleer account (email code, TV QR sign-in), library/progress/addon sync through Kleer's own service, Stremio import; see docs/superpowers/specs/2026-12-02-tv-phone-sync.md |
| P05 | Direct/debrid video, redirects, custom headers, HLS/DASH, 4K/HDR where supported | Comet redirect/proxy fixtures and physical-device codec/HDR checks | **Implemented but unverified (partial)** — Media3 direct/HLS/DASH integration and redirect/header fixtures; live debrid and physical codec/HDR unverified |
| P06 | Direct torrents, magnets and torrent-file input, buffering, seeking and storage controls | Controlled multi-file torrent; byte-correct seeks, cancellation, low storage and cleanup | **Implemented but unverified (partial)** — Native session/verified reader, Media3 routing and import/history UI; Android peer recovery, surface-free audio decode and import Activity journeys passed; rendered phone/TV acceptance pending. [Evidence](validation/torrents.md) |
| P07 | Usenet and stream/archive variants supported by the Android baseline | Controlled NZB/archive sources exercise startup, seek where supported, failures and cleanup | Missing |
| P08 | Media3, VLC and MPV playback capabilities, player selection and recovery | Equivalent test media across engines; retained position and track preferences on switching | **Implemented but unverified (partial)** — Media3 only; VLC/MPV and engine switching missing |
| P09 | External player handoff, defaults and returned progress where supported | VLC/MPV/MX-style return intents tested with an installed compatible player | Missing |
| P10 | Next episode, next-video popup settings, episode menu, retained playback choices | Multi-episode fixture preserves language/engine/speed; cancel and disable settings work | Missing |
| P11 | Embedded/addon subtitles, automatic/language selection, size/style/position and delay; audio selection/delay | Multilingual and styled fixtures; preferences persist and apply in each supported engine | **Implemented but unverified (partial)** — Stream/addon subtitles and track selection; complete language/style/delay parity missing |
| P12 | Speed, aspect/zoom, configurable/progressive seeking, playback time information | Touch and remote control tests, including repeated and held seek inputs | **Implemented but unverified (partial)** — Persistent speed, fit/crop/stretch, configurable/progressive seeking and time-display controls implemented; 270 changed-module JVM and 27 scoped Android checks passed. Rendered video, physical phone/TV acceptance and stable-app comparison remain pending. [Evidence](validation/playback-controls.md) |
| P13 | Trakt authentication, scrobbling and manual history import | Auth refresh and real scrobble/import round trip; no claim of continuous two-way synchronization | Missing |
| P14 | Casting and external playback continuity | Physical cast handoff, captions, pause/stop, disconnect and progress recovery | Missing |
| P15 | Google TV D-pad navigation, media buttons, launcher channels, system search, frame-rate matching and playback options | Real TV launcher/search/remote tests; display mode restores after playback | **Implemented but unverified (partial)** — TV shell and D-pad/input tests; physical remote acceptance, channels/search and frame-rate matching pending or missing |
| P16 | Android mobile rotation, incoming links/files, lifecycle/system controls and accessibility | Rotation/process recreation, incoming intent and screen-reader/touch journeys | **Implemented but unverified (partial)** — Phone shell, manifest/share input and process journey; lifecycle/accessibility/device acceptance incomplete |

The feature groups are grounded in the official [cross-device description](https://www.stremio.com/features), [Android/TV release](https://blog.stremio.com/stremio-tech-update-79-stremio-android-tv-android-mobile-updated/), [shared Android engines](https://blog.stremio.com/stremio-tech-update-56-new-android-mobile-and-android-tv-apps-released/), [TV launch](https://blog.stremio.com/stremio-for-android-tv-now-in-google-play-store/), [TV continuity controls](https://blog.stremio.com/stremio-tech-update-20-new-android-tv-update-cinemeta-fixes-and-a-gift/), [Android file/deep-link support](https://blog.stremio.com/stremio-tech-update-59-android-mobile-update-and-tvos-beta/), [external-player behavior](https://blog.stremio.com/stremio-tech-update-17-cinemeta-fixes-android-external-player-features-auto-selecting-embedded-subtitles-and-more/), [Trakt import](https://blog.stremio.com/stremio-tech-update-28-trakt-scrobbling-2-way-sync-more/), and [TV home channels](https://blog.stremio.com/stremio-android-tv-hotfixes-and-home-screen-channels/).

## Current experimental features

Stremio's Plans page advertises the following features and says they apply across desktop, web, mobile and TV. Keep them in scope, with actual Android behavior still requiring inspection. Kleer needs equivalent functionality; it must not claim to unlock a Stremio subscription or assume access to hosted entitlements. [Official Plans](https://www.stremio.com/plans)

| ID | Required capability | Completion evidence | Status |
| --- | --- | --- | --- |
| P17 | At least six independent profiles, profile protection, child-profile addon/catalog restrictions | History/addons remain isolated; restricted catalogs cannot be reopened through search or deep links | Missing |
| P18 | Offline download manager, progress, cancellation, storage management and offline playback | Download survives restart and plays without network; cancellation removes data correctly | Missing |
| P19 | Catalog ordering/hiding, stream filters and appearance settings | Settings persist and affect the correct device/profile without discarding addon configuration | Missing |
| P20 | Configurable discovery, language/region catalogs and personalized recommendations | Settings change catalogs and recommendations; data-source/service dependencies identified and tested | Missing |

## Wider Stremio functionality

The broad request also retains the following capabilities for evaluation and implementation where applicable to Android. A feature absent from the Android baseline is not automatically removed from the user's requested scope. Platform-specific equivalents must be recorded explicitly.

| ID | Capability | Baseline and required evidence | Status |
| --- | --- | --- | --- |
| P21 | Calendar and new-episode notifications | Core includes calendar/notification models; verify timezone, watched-state and notification controls on Kleer | Missing |
| P22 | Live TV channels and native EPG | Desktop/web release documents addon-provided schedules; test day/channel navigation and live playback on TV | Missing |
| P23 | Legacy/additional addon transports and source forms | Use the core's compatibility behavior, inventory protocol gaps, and test each supported transport rather than claiming all manifests work | Missing |
| P24 | Remaining platform settings and integrations, including local media and presence where available | Inventory stable-app settings and platform-specific features; document applicable Android equivalents and any remaining differences | Missing |

Calendar and protocol behavior have [public core models](https://github.com/Stremio/stremio-core). EPG and later player controls are documented in the [desktop/web release](https://blog.stremio.com/stremio-tech-update-85-stremio-desktop-and-stremio-web-update/). P24 is an explicit audit gate, not a completed or exhaustive feature list.

## Verification rules

Allowed statuses are **missing**, **implemented but unverified**, and **verified**, with a linked test/run record for each verified claim. External-service or hardware dependencies remain noted beside the feature; they do not count as implemented. A foundation APK may be delivered while rows remain missing, clearly labeled as an early build. Do not call Kleer feature-complete or claim full Stremio parity until the applicable rows and the installed-app audit pass.
