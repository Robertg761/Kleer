# Playback controls baseline and validation

Validated playback preference types, DataStore persistence and time/seek calculations are implemented and JVM-tested. Player wiring and new controls remain in progress; the existing player has pause and basic seeking. No P12 parity claim is made.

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

The [implementation plan](../superpowers/plans/2026-10-09-kleer-playback-controls.md) starts with 0.5–2× speed menu presets, fit/crop/stretch, 5/10/20/30/60-second seek choices and a 10-second default. Other positive finite rates received from system controls must also survive source changes; a preset menu is not the full valid speed domain. Its held-seek acceleration and time-display modes are Kleer decisions, not verified upstream menu values. The DataStore adapter retains device preferences independently of native playback history; application wiring is still pending.

Required evidence remains open: actual speed/capability feedback, paused and resolving playback, source/view replacement, unchanged history-write cadence, settings-save failures, touch and held remote gestures, system transport commands, rendered aspect changes, audio passthrough, and separate phone/TV installed-app comparisons.

## Preference and time calculations

The 31 focused tests passed after an observed revised RED run (27 expected failures, 4 passes). Coverage includes real-file DataStore close/reopen, field-wise corrupt-value defaults, malformed-file recovery, awaited write completion, read/write errors, cancellation propagation, custom positive finite speed retention, saturated seeks and precise finish-time arithmetic. The complete changed-module regression run passed **132 playback + 51 app JVM tests**, with zero failures/errors/skips. Existing native core source is unchanged and was not rebuilt for this unit. Evidence is retained under `.superpowers/evidence/playback-preferences-{revised-red,green,regression}/`; independent staged source review accepted the exact integrated hashes.

These checks validate helpers and storage, not application startup loading, device menu behavior, rendered video, system controls or persisted user choices through a real playback journey. The previously exported torrent development APK does not contain these new preference files.
