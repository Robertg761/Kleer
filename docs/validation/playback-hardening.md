# Playback hardening across media types and edge cases

**Status (2026-11-09):** implemented on branch `ccr-b0601547-2130xy`. JVM suites and Kotlin compilation of every source set pass in a fresh x86_64 container; **no Android device or emulator was available** (no KVM), so none of the instrumentation tests, rendered video, decoders, HDMI/receiver behaviour, TalkBack or physical remotes were exercised. Treat every device-dependent claim below as implemented-but-unverified until the device checklist at the end passes.

The work started from an eight-dimension audit (codecs/containers, subtitles, network resilience, live/adaptive, torrents, lifecycle/system integration, player UX, controller state machine). Each Media3 behaviour cited was checked against the 1.5.1 bytecode rather than assumed, and stremio-core behaviour against the vendored source. A second, independent four-area review of the resulting diff found 21 further defects (including an Android 9–11 crash from an API 31 call); all were fixed and are covered below. A final delta review of those fixes found 8 more (sleep timer, live reconnect cap, retry bound, a surface-callback leak, and three TV/phone focus and z-order issues), also fixed.

## What changed

### Media types and decoding

| Situation | Before | Now |
| --- | --- | --- |
| Extensionless HLS/DASH links (proxies, IPTV, debrid redirectors) | Treated as a progressive file; failed as an unrecognised format | MIME/extension/query/filename hints first; otherwise the first 2 KiB are probed (`#EXTM3U`, `<MPD`, Smooth manifest) |
| SmoothStreaming (`.ism/Manifest`) | Module missing → generic failure | `media3-exoplayer-smoothstreaming` added |
| AVI with MP3 audio, opaque torrent URIs | Extractor order could pick MP3 → audio only | Container hint from the torrent file name or `behaviorHints.filename`; wrapper forwards Media3's subtitle-transcoding setters |
| MP3/ADTS without seek tables, high-bitrate TS | Unseekable / no duration | CBR seeking enabled; 4× TS timestamp search window |
| Hardware decoder fails to initialise | Fatal | `setEnableDecoderFallback(true)` |
| Dolby Vision profile 7 (UHD remux) without a DV decoder | Black picture (Media3 1.5.1 maps only profiles 4/8/9/10) | HDR10 base layer decoded with HEVC; KEY_PROFILE corrected. Profile 5 is deliberately not remapped (wrong colours) |
| Unsupported audio (DTS/TrueHD on phones) or video | Silent or black playback, no explanation | Non-fatal warning naming the format |
| Receiver refuses bitstream audio | Every AC3/DTS source failed | PCM-only audio sink for the rest of the process and one automatic restart |
| Bitstream passthrough forces 1× | Saved speed overwritten with 1× | Speed control disabled while bitstreaming; saved preference kept |
| Decoder reclaimed by another app, audio route change | "Cannot decode" | Re-prepare at the same position (bounded budget) |
| WMV/ASF/RM/Theora/BDAV `.m2ts`/ISO in torrents | Auto-selected, then "could not be played" | Never auto-selected; explicit choice reports "This file format can't be played" |
| Torrent season pack without `fileIdx` | Largest video regardless of episode | `behaviorHints.filename`, Stremio `fileMustInclude` or the requested SxxEyy picks the file; a small playable sample next to a much larger unplayable video reports the format instead of playing the sample |
| Torrent streaming throughput | Every 64 MiB of granted pieces forced a non-graceful pause that disconnected all peers (≈ every 15 s at 1080p-remux bitrates) | Hash-verified pieces release their write-budget credit after each successful storage check; the fence remains only for abandoned partial pieces |
| Torrent cache filling small TV storage mid-film | "Not enough storage" after ≈3–4 GB on 8 GB devices | After at least 5 minutes of progress, the source restarts at the same position, releasing the old cache first |
| Torrent start-up feedback | "Finding torrent peers…" with no numbers, indefinitely | Peers and speed while loading; after 45 s with no peers: "Nobody is sharing this torrent right now"; one peer's bad metadata is no longer fatal; ENOSPC maps to the storage message |
| 24p on 60 Hz TVs (Android 12+) | Only seamless switches requested | Frame rate requested with `CHANGE_FRAME_RATE_ALWAYS`; the user's system setting decides |

### Network and errors

- Typed failures replace the generic "could not be reached": expired/removed links (401/403/404/410), a web page instead of video (HTML/JSON content type), DNS failure while online, TLS/certificate failure, cleartext blocked by policy, https→http redirect refused, unsupported format, audio output, copy-protected, live stream stopped. Retryable ones offer **Try again**, which restarts the same source at the saved position.
- Load retries back off 1→8 s and honour `Retry-After`. While the device is offline (default network lost or lost its validation) loads keep retrying, so the player stays BUFFERING with its notification and wake locks for up to 3 minutes, showing "Connection interrupted — reconnecting…". Deterministic transport errors fail immediately instead of spinning.
- Addon resolver links (Torrentio/Comet/MediaFusion style) get one quick retry on 401/403/404/410, which re-resolves an expired CDN link. The resolved CDN URL is reused for later opens/seeks and dropped when it stops working.
- One shared OkHttp pool; 15 s connect / 30 s read timeouts for slow debrid first bytes. Redirects may upgrade http→https; downgrades are refused. Credential-like headers stay with their origin; `Referer`/`User-Agent` follow redirects for hotlink-protected CDNs.
- Cleartext `http://` remains blocked in release builds by design (debug builds allow it). The failure now says so precisely. Allowing LAN/IPTV `http://` sources in release would need a deliberate policy decision.

### Saved progress (stremio-core contract)

- The core's `TimeChanged` only ever moves the saved offset forward. Progress after **Start over**, a restart near the end, a shorter source or a backward seek was therefore never saved. The first report of each playback and any backward move are now sent as `Seek`, which sets the offset exactly.
- Unknown durations and live streams are also reported as seeks, so the core does not mark them watched after a few seconds; live never saves a resume point.
- Periodic reports skip unchanged paused/buffering states instead of rewriting the encrypted library every 5 s.

### Live and adaptive streams

- Live starts at the stream's default (edge) position; an explicit 0 previously meant the oldest DVR point for DASH.
- "LIVE" badge; **Go live** when more than 30 s behind the window's default position (works for IPTV playlists without program-date-time).
- Live forces 1× (Media3 live speed control) without changing the saved speed; speed choice is disabled while live.
- Behind-live-window errors, rotated-out live segments (404/410) and progressive live disconnects (TS/radio "end of stream") rejoin the live edge. The budget is per five-minute window and refills once live video or ICY radio plays again, so an all-night radio or IPTV channel with occasional drops keeps going, while a stream that fails repeatedly still stops.
- While the network is still settling after a reconnect, loads get six extra retries (bounded, not unlimited), so a broken source still fails in reasonable time.
- Live and unknown-duration videos never save a resume point and are reported as seeks, so the core does not mark them watched after a few seconds.
- Adaptive streams offer **Quality: Automatic / renditions**; bitrate ladders of one audio track appear once and keep adaptive switching.

### Subtitles

- Addon and source subtitles are now downloaded, decoded and rendered by Kleer in an overlay synced to the player, instead of side-loading them into Media3. Consequences: switching needs no media reload; a broken subtitle can never affect video; only the chosen file is downloaded (previously every addon subtitle was attached and downloaded on reload).
- Payload handling: gzip and zip (best subtitle entry), BOM/UTF-16, strict UTF-8, declared charset, then the language's legacy code page (e.g. Windows-1251 for Russian, 1250 for Polish); format sniffed from content (extensionless OpenSubtitles URLs), loose SRT timing normalised, MicroDVD converted. Parsed with Media3's own parsers; size-capped.
- **Subtitle timing** (−1 s/−0.25 s/+0.25 s/+1 s/reset) for Kleer-rendered subtitles.
- A remembered subtitle language now auto-selects a matching source/addon subtitle when no embedded track matches; addon results appear as each addon answers ("Searching addon subtitles…").
- **Off** keeps forced-narrative tracks in the audio language (as mainstream players do).
- Subtitles move above visible controls and stay on screen in Crop mode; "System" style uses an outline instead of Media3's black box when no system caption style is set.
- Descriptive labels: "English · 5.1 · Dolby Atmos · Commentary", "English · Forced", "French · PGS", "English · Addon"; duplicates are numbered.

### Player experience and lifecycle

- Spinner with status ("Starting playback…", "Finding torrent peers…", "Buffering…", "Reconnecting…") visible even when controls are hidden; buffered range on the seek bar.
- "Resumed from 12:34 · **Start over**"; saved positions in the closing moments (or beyond a shorter source's end) restart instead of ending immediately.
- Next episode: 10-second countdown with **Cancel autoplay**, keeping the previous stream's `bingeGroup` (same release/quality); disabled while TalkBack touch exploration is on.
- Phone: tap toggles controls, double-tap left/right seeks. TV: left/right while controls are hidden seeks and focuses the seek bar; the CC key toggles subtitles.
- Playback pauses whenever Kleer leaves the screen (Home, TV Home, screen off, PiP dismissed) instead of continuing as unseen audio; a source still starting keeps loading (including the torrent swarm). Phones enter picture-in-picture automatically from Home while the player is shown (Android 12+ auto-enter, `onUserLeaveHint` before), with the video's real aspect ratio.
- When Android stops the idle background service, or the notification is dismissed (system STOP), playback is **parked**: progress is saved and the player released, and returning shows the same video paused at the same place. Failures while hidden and paused (another app took the decoder) park too.
- Remote media keys work on the player screen even before a media session exists; ⏩/⏪ act once per press; the CC key toggles subtitles; up/down/menu reveal the controls; held left/right while hidden starts the progressive seek. Lock-screen/notification/TV panel get seek buttons.
- Remote focus follows the situation: **Next episode** or **Replay** at the end, **Try again** or **Refresh sources** (fresh links) after a failure. Controls stay up only for screen readers and honour the system "time to take action".
- Next episode chip during the credits (drawn above the tap layer; on TV it keeps left/right seeking and up/down/menu revealing the controls while it holds focus); autoplay is held back while a sleep timer runs, after it **runs out** ("The sleep timer ended…", cleared by pressing play), after three unattended episodes ("Still watching?") and while Kleer is in the background. The timer survives the end of an episode and automatic restarts of the same stream (retries, audio or storage recovery); choosing another video clears it.
- Subtitle timing is a non-modal strip so the subtitles stay visible while adjusting; closing it returns focus to **Audio & subtitles**. "Cancel" appears only before the first frame; Back while controls are locked does nothing; tapping the seek bar jumps there; forward steps stop 2 s short of the end.
- Phones (not tablets) turn to landscape for landscape video and restore rotation after playback, without rotating back between autoplayed episodes.
- Notification, lock screen and TV Now Playing show the title, episode and artwork.
- Quick resume and the source list prefer releases this device can decode (AV1, Dolby-Vision-only, 10-bit HEVC checked against the device's decoders) and show a short warning on risky sources.

## Verification performed

Fresh x86_64 Ubuntu container, Android SDK platform 35 / build-tools 35.0.0 / NDK 27.2.12479018, JDK 21, `--max-workers=2`, `-x :core-bridge:buildNative`.

| Check | Result |
| --- | --- |
| `:playback:testDebugUnitTest` | **272 tests, 0 failures** (209 pre-existing, three updated for deliberate contract changes — first report is a Seek, forward steps stop before the end, system STOP parks — plus 63 new: subtitle payloads and archives, cue timeline, placement maths, error classification and transient DNS/TLS, recovery budget, retry/live/audio-restart/forced-speed/start-position/park/background-hold controller behaviour, manual subtitle ordering, progressive subtitle delivery, track labels, container hints, resolver-link reuse, header validation and forwarding, torrent selection incl. episodes/fileMustInclude/samples, write-budget refunds, torrent storage restart, device compatibility). `TorrentCoordinatorTest.cancellationAtDispatcherReturnReleasesInstalledSession` failed once in a full run and passed in three isolated reruns and the next full run: it races a real thread against the test scheduler (pre-existing, unchanged code) |
| `:core-bridge:testDebugUnitTest` | 49 tests, 0 failures, 18 skipped (native-host prerequisites, unchanged) |
| `:app:testDebugUnitTest` | **89 tests, 0 failures**, run with the two pre-existing `browse` test files set aside: they reference unimplemented browse APIs from the October checkpoint and do not compile at `0f5282f` either |
| Android lint (`:playback:lintDebug`, `:app:lintDebug`) | **0 errors**; the remaining warnings are pre-existing (dependency versions, version catalog, manifest/icon advice) |
| `:app:compileDebugKotlin`, `:playback:compileDebugAndroidTestKotlin` | Pass. Instrumentation tests that encoded the old subtitle side-loading and "Off disables all text" behaviour were updated; `:app:compileDebugAndroidTestKotlin` still fails only on the pre-existing `BrowseAccessibilityTest` API gap |

Not run: any instrumentation test, APK assembly/export, native core or torrent JNI builds (unchanged sources).

## Device checklist before claiming these fixes

1. Media3 instrumentation suite (`playback` and `app` androidTest) on API 28 and API 34+, phone and TV configurations.
2. Real sources: extensionless HLS IPTV link; DASH live with DVR; Torrentio debrid link after token expiry; 4K DV profile 7 and profile 5 on a non-DV device; DTS/TrueHD on a phone; AVR/soundbar passthrough with speed change; MKV with PGS/ASS; OpenSubtitles addon in Russian/Polish/Greek; season pack without `fileIdx`.
3. Wi-Fi off for 30 s and 4 min during direct playback with the screen off; captive portal.
4. Phone: Home → auto PiP (API 31+ and API 29), PiP dismiss pauses; TV: Home pauses; Now Playing card shows artwork.
5. TV with "Match content frame rate: Always": 23.976 fps file switches mode; "Seamless only" does not.
6. TalkBack: status/warning announcements, countdown disabled, double-tap gestures do not interfere.

## Known gaps and follow-ups

- No software audio decoder (FFmpeg extension) is bundled; unsupported DTS/TrueHD now warns instead of failing silently. A prebuilt FFmpeg extension would conflict with this project's 16 KiB alignment and provenance checks; a pinned in-tree build is the right path.
- Servers that ignore HTTP `Range` still make MKV/MP4 seeks download from the start.
- OpenSubtitles file hashes are not computed, so addon matches remain IMDb-level; subtitle files inside torrents are not offered yet.
- Subtitle timing applies to Kleer-rendered (source/addon) subtitles only; Media3 1.5.1 has no offset API for embedded tracks.
- `.m2ts` (192-byte BDAV) needs a packet-stripping data source before it can be enabled.
- Torrents: user pause still pauses the swarm (existing tested design), there is no disk read-ahead beyond Media3's buffer, no DHT/metadata reuse between sessions, no `reopenNetworkSockets` on network changes, and piece delivery is paced by a 250 ms poll. These affect weak swarms and start-up latency.
- Phone landscape controls still cover much of the picture; a compact layout and grouping 100+ addon subtitles by language (with a variants sub-menu) remain UX follow-ups.
- Frame-rate matching uses the container's declared frame rate; MKVs without one keep Media3's seamless-only behaviour. The matcher drops its surface callback when the video view detaches and its player when the engine is released.
- The sleep-timer expiry and the live reconnect window are covered by code review only: the timer reads the real clock, so JVM tests cannot drive it without an injectable clock.
