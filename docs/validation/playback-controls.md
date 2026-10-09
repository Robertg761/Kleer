# Playback controls baseline and validation

Playback controls are planned, not implemented or verified. The existing player has pause and basic seeking. No P12 parity claim is made.

## Official baseline

On October 9, 2026, the official download page advertises Android Mobile **2.3.2** and Android TV **1.10.4**. These website versions are the comparison baseline; the installed apps and Google Play rollout have not been inspected. [Official downloads](https://www.stremio.com/downloads)

Official release notes establish these feature families:

- The rewritten Android mobile app added an aspect-ratio control in 2.1.1. Exact current modes and their persistence remain unverified. [Update 59](https://blog.stremio.com/stremio-tech-update-59-android-mobile-update-and-tvos-beta/)
- Android TV 1.10.2 added progressive seeking, seek-duration settings and estimated ending time in the player clock. The numerical choices, acceleration thresholds, preview behavior and independent clock settings are not specified. [Update 79](https://blog.stremio.com/stremio-tech-update-79-stremio-android-tv-android-mobile-updated/)
- An earlier TV release disabled ExoPlayer speed adjustment during audio passthrough. Current engine/output behavior needs testing; the historical restriction is not a reason to disable speed universally. [Update 21](https://blog.stremio.com/stremio-tech-update-21-stremio-web-release-android-tv-update-stremio-on-iphone-and-more/)
- The original TV launch documented a 20-second seek default. This supports offering 20 seconds as a choice; it does not establish the current default. [TV launch](https://blog.stremio.com/stremio-for-android-tv-now-in-google-play-store/)

Shared translations at revision `bdcd2371deea468c988f1257e36f015590112ce5` contain fit, crop, stretch and Original labels. Shared strings do not prove which native platform exposes them. Original's semantics remain unknown and must be audited before claiming aspect-mode parity. [Pinned strings](https://github.com/Stremio/stremio-translations/blob/bdcd2371deea468c988f1257e36f015590112ce5/en-US.json#L229-L233)

No current official native phone/TV UI or MediaSession implementation revision was established by the source inventory. Desktop/web code and third-party native projects are not substitutes for observing the stable Android apps.

## Kleer implementation choices

The [implementation plan](../superpowers/plans/2026-10-09-kleer-playback-controls.md) starts with 0.5–2× speed choices, fit/crop/stretch, 5/10/20/30/60-second seek choices and a 10-second default. Its held-seek acceleration and time-display modes are Kleer decisions, not verified upstream menu values. DataStore will retain device preferences independently of native playback history.

Required evidence remains open: actual speed/capability feedback, paused and resolving playback, source/view replacement, unchanged history-write cadence, settings-save failures, touch and held remote gestures, system transport commands, rendered aspect changes, audio passthrough, and separate phone/TV installed-app comparisons.
