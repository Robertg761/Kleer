# TV and phone playback recheck

The December 30, 2026 runs used disposable Android emulators. The playback
measurements used Kotlin at `800b4c0`, the 0.1.21 arm64 libraries and a local
fixture on Android TV API 34 (English US, 1080p, two cores, 2 GB). The
account checks used a separate local build with the sign-in changes
from #142. Keep the physical-device checks open. Record the app version, device and source
type with each result, without recording account details or stream URLs.

## Up next (#70)

Use the same pair of episodes for both paths. Measure from the request to
play the next episode to its first rendered frame, excluding countdown time.
Record when the provider listing finishes separately from the media redirect.
[Prefetch](../../app/src/main/java/app/kleer/browse/NextEpisodePrefetch.kt)
can hide listing latency. Following a resolver link may unlock a file, so it
waits until Play.

| Local delay | Countdown expired | OK during countdown |
| --- | --- | --- |
| 2.4 s listing, 0.3 s redirect | 459, 534, 484 ms | 611, 523, 488 ms |
| Previous provider outstanding, 4.2 s listing | 513 ms | 3,699 ms |
| 0.75 s listing, 3 s redirect | 3,377 ms | 3,175 ms |

All six baseline listings finished before the first episode ended. With a
provider still outstanding, the next listing finished 4.304 s into the
countdown. OK at 1.05 s joined that lookup. Each handoff followed one
resolver link. Repeat on the Streamer with the original provider to check
whether the long wait follows the listing, the redirect or player startup.

## Playback allocations (#71)

After 6.5 s of warm-up, subtract the app process's ART collection count and
allocated-byte counters at the start of playback sampling from those at the
end. Repeat after Home, separating the first six seconds from steady idle.
The control disabled the native revision shortcut in the test process to
force whole-snapshot polling. It was not an older APK.

| Fixture | Playback | Normal polling | Control | Normal collections after 6 s at Home |
| --- | --- | --- | --- | --- |
| 108 titles | 65 s | 1 GC, 25.9 MB | 13 GCs, 164.3 MB | 0 in 62 s |
| 488 titles | 45 s | 3 GCs, 60.1 MB | 17 GCs, 409.0 MB | 0 in 29 s |

The 160 × 90, 10 fps fixture did not reproduce one collection per second.
On hardware, repeat with representative media and record bitrate, dropped
frames and GC intervals. If the rate recurs, capture an allocation profile
before attributing it to buffering or the overlay.

## Installed signing key (#78)

Official 0.1.2 → 0.1.3 → 0.1.21 upgrades preserved the installation.
Android and Kleer's archive verifier both rejected a different key.
To identify the TV's copy without modifying it, select the authorized TV
with `ANDROID_SERIAL` and put Android SDK platform-tools and build-tools
on PATH. Run the following in Bash or Zsh.

```sh
(
  set -eu
  : "${ANDROID_SERIAL:?Select the TV first}"
  work=$(mktemp -d)
  trap 'rm -f "$work/base.apk"; rmdir "$work"' EXIT
  apk=$(adb shell pm path app.kleer | tr -d '\r' | sed -n 's|^package:\(.*/base\.apk\)$|\1|p')
  test -n "$apk"
  adb pull "$apk" "$work/base.apk"
  apksigner verify --print-certs "$work/base.apk"
)
```

Compare the signer certificate SHA-256 with the release certificate
`f9219fe6ac028d8214a1b77b49733bbb673574733c0dd0cf96188ebc70e87527`.
A match calls for investigating the failed update itself. On mismatch,
keep using builds signed with the installed key until the owner decides
whether to reinstall. Uninstalling loses device-only data.

## Subtitles Off (#79)

With the multilingual fixture and Off selected, English had no cue. Selecting
German showed only the forced German sign. Use system audio language restored
English and cleared the cue. The full default German track stayed hidden.
Repeat on the reported Dexter S1E7 release, recording the selected audio,
text track flags and visible cue at the same timestamp for each step.

## Release checklist (#80)

- The TV shell passed season position, genre retention, Search, Up to the
  season row, actor search, profile switching, Undo and banner focus checks.
  These used synthetic data. In the player, the episode picker switched
  seasons, OK skipped the intro and Play after a minute away resumed five
  seconds before the saved position.
- Test overnight resume on an isolated installation. Play and resume the
  same episode once before putting the TV to sleep. Leave its addons
  unchanged. [QuickResumeJourneyTest](../../app/src/androidTest/java/app/kleer/browse/QuickResumeJourneyTest.kt)
  disables addons, which [uninstalls them in the core](../../core-bridge/src/main/java/app/kleer/core/CoreFacade.kt)
  and [removes their remembered streams](../../vendor/stremio-core/src/models/ctx/update_profile.rs).
  Re-enabling them left progress intact but did not restore the source.
  With a 21 s listing delay, the affected entry opened the chooser. After
  playing it normally again, a fresh process rendered video in 6.59 s under
  the same delay. A simulated clock change cannot verify overnight standby.
- The phone emulator passed 24 controls, browse, detail and media tests.
  The email and code fields stayed above the keyboard. With local services,
  the TV received 120 s of phone progress and eight addons, and the phone
  received 300 s back from the TV with 6-, 8- and 10-digit codes.
  On a real phone check center play/pause, the episode picker and keyboard.
  Verify [hosted email delivery](../../supabase/README.md) for a new and
  returning account, then repeat sync in both directions on the same Profile.
