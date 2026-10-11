# Google TV Streamer validation

Physical-device validation on 2026-10-11 passed all 58 selected test invocations and the manual app checks below. The results apply to source `188586fc7478740b5bab439a90d1920c1da2613f` and the existing development APK, SHA-256 `44fa4891c26429ee454a7d874db71e307e3480920a8784a349d6dc18ed73d4ac`. The installed APK checksum matches. This extends the [UX remediation validation](ux-remediation.md).

A subsequent [polish and performance review](google-tv-polish.md) records focus-outline and detail-layout issues, a debug-versus-release comparison, and an independent UI review. Passing the functional checks below does not establish visual polish or shipping performance.

## Device and installation

The authorized device identifies as Google TV Streamer, Android 14/API 34, with `armeabi-v7a,armeabi` support and TV UI mode. Its physical display reports 3840×2160, with an existing 1920×1080 override and density 320. These tests use that configuration; they do not establish 4K playback. Kleer and its test packages were absent before installation, and no reverse mappings existed. The app was installed fresh and remains installed. [Environment and APK hashes](google-tv-streamer-evidence/environment.json).

## Confirmed checks

| Check | Result | Evidence scope |
| --- | --- | --- |
| Native core and storage | 3 passed | Packaged JNI lifecycle and Android encrypted-storage checks in the separate core test package. |
| Direct playback | 3 passed | Real Media3 fixture playback, redirect handling, seeking, subtitles, replacement and expired-source failure. |
| Media3 controls | 10 passed | Real player/session controls and playback preferences. |
| Media3 language preferences | 7 passed | Audio/subtitle selection and caption preferences. |
| Media3 video attachment | 5 passed | Real PlayerView attachment ownership; these checks alone do not establish rendered video. |
| TV addon input | 1 passed | Compose focus, masked input and preservation of a synthetic manifest link. |
| Addon management | 9 passed | Confirmation, label editing, focus and Back handling with controlled provider state. |
| Browse accessibility | 11 passed | Detail action focus restoration, catalog options, source grouping, recovery and text expansion with controlled core state. |
| Selected TV playback input | 7 passed | Selected-option focus, Replay, idle overlay, nested Back handling, repeated seeking and stale key expiry with a fake engine. |
| Foundation seed and resume | Both phases passed | Real native core, Media3 first-frame callbacks and durable progress across two app processes. |

The instrumentation batch passed 56 tests. Foundation adds two passing phases of one process-restart journey, for 58 test invocations. No selected test failed. This was a scoped batch, not every Android test in the repository. [Instrumentation results](google-tv-streamer-evidence/instrumentation-results.json), [Foundation results](google-tv-streamer-evidence/foundation-results.json).

### Rendered fixture and process restart

Foundation ran in PID 15728, persisted a 90,000ms checkpoint, then passed its resume phase in PID 15938 after the first process ended. Both phases require `onRenderedFirstFrame`, successful playback and the expected fixture duration. The resume phase also checks the saved position and configured provider identity. Native encrypted storage is checked before the seed process ends. [Seed log](google-tv-streamer-evidence/foundation-seed.txt), [checkpoint](google-tv-streamer-evidence/foundation-checkpoint.json), [resume log](google-tv-streamer-evidence/foundation-resume.txt).

Both process logs identify the MediaTek video decoder `c2.mtk.avc.decoder` and AAC decoder `c2.android.aac.decoder`. The generated fixture is 125 seconds of H.264/AAC at 160×90 and 10fps. This establishes the tested vendor decoder path and first-frame callbacks on this device, not high-resolution or HDR compatibility. The sampled Foundation screenshots missed the brief playback window; the longer manual check below supplies visible-video evidence. [Decoder excerpts](google-tv-streamer-evidence/decoder-excerpts.txt).

Neither Foundation process log contains a fatal app crash. Both contain a caught AndroidX instrumentation tracing error, `NoSuchMethodError` for `forceEnableAppTracing`; their test results still report zero failures.

### TV navigation and focus

Injected D-pad Right moved focus from Home to Explore title. D-pad Center opened live catalog metadata with Back focused; Back returned to Home with Explore title focused again. The captures show the intended focus outline and no confirmed clipping of the focused action. [Navigation record](google-tv-streamer-evidence/manual-initial-navigation.json), [focused Home action](google-tv-streamer-evidence/home-explore-focus.png), [details](google-tv-streamer-evidence/live-catalog-details.png), [restored Home focus](google-tv-streamer-evidence/details-back-home.png).

This is automated key delivery on physical TV hardware. Compose UI tests use controlled core/player state where specified; they must not be counted as independent decoder or live-provider tests. No person-operated physical remote acceptance is claimed.

### Playback through the installed app

From Home, D-pad navigation selected the saved synthetic episode. The app requested a source because no preferred provider had yet been selected through its UI. Three Down presses reached Fixture Direct A and scrolled its focused action fully into view. Selecting it played the episode through the production player. [Source focus](google-tv-streamer-evidence/manual-source-focus.png).

Two captures show changing generated video pixels and the burned frame counter advancing from 903 to 937. Pause held the UI at 1:34; D-pad Left on the seek control moved it to 1:24 while remaining paused. Play resumed, the overlay hid after inactivity, and a later pause held at 1:33. First Back hid the controls; second Back returned to the source list with Fixture Direct A focused. [Playback steps](google-tv-streamer-evidence/manual-playback.json), [first video frame](google-tv-streamer-evidence/visible-video-2.png), [later frame](google-tv-streamer-evidence/visible-video-3.png), [paused seek](google-tv-streamer-evidence/paused-seek-back.png), [idle video](google-tv-streamer-evidence/video-idle-overlay-hidden.png), [returned source](google-tv-streamer-evidence/player-second-back.png).

## Cleanup and installed state

The three test packages were uninstalled. Only test-created data in this session's fresh Kleer installation was cleared, removing the synthetic providers and playback history. The temporary reverse mapping and fixture server were removed. Kleer remains installed with its original verified APK and was reopened to its normal Home screen. Animation settings and display configuration were preserved. [Cleanup record](google-tv-streamer-evidence/cleanup.json), [final Home screen](google-tv-streamer-evidence/final-home.png).

## Limits

This run does not establish physical handset behavior, 4K/HDR or broad codec support, live configured Comet authorization, audio heard by a person, TalkBack speech, display sleep/screensaver behavior, or PiP dismissal. The generated-media fixture and synthetic provider do not validate a live install-and-watch service journey.
