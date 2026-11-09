# Playback hardening across media types and edge cases

**Status (2026-11-09):** implemented on branch `ccr-b0601547-2130xy`. JVM suites and Kotlin compilation of every source set pass in a fresh x86_64 container; **no Android device or emulator was available** (no KVM), so none of the instrumentation tests, rendered video, decoders, HDMI/receiver behaviour, TalkBack or physical remotes were exercised. Treat every device-dependent claim below as implemented-but-unverified until the device checklist at the end passes.

The work started from an eight-dimension audit (codecs/containers, subtitles, network resilience, live/adaptive, torrents, lifecycle/system integration, player UX, controller state machine). Each Media3 behaviour cited was checked against the 1.5.1 bytecode rather than assumed. A second, independent review pass examined the resulting diff.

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
| Torrent season pack without `fileIdx` | Largest video regardless of episode | `behaviorHints.filename` picks the named file |
| 24p on 60 Hz TVs (Android 12+) | Only seamless switches requested | Frame rate requested with `CHANGE_FRAME_RATE_ALWAYS`; the user's system setting decides |

### Network and errors

- Typed failures replace the generic "could not be reached": expired/removed links (401/403/404/410), a web page instead of video (HTML/JSON content type), DNS failure while online, TLS/certificate failure, cleartext blocked by policy, https→http redirect refused, unsupported format, audio output, copy-protected, live stream stopped. Retryable ones offer **Try again**, which restarts the same source at the saved position.
- Load retries back off 1→8 s and honour `Retry-After`. While the device is offline (default network lost or lost its validation) loads keep retrying, so the player stays BUFFERING with its notification and wake locks for up to 3 minutes, showing "Connection interrupted — reconnecting…". Deterministic transport errors fail immediately instead of spinning.
- Addon resolver links (Torrentio/Comet/MediaFusion style) get one quick retry on 401/403/404/410, which re-resolves an expired CDN link. The resolved CDN URL is reused for later opens/seeks and dropped when it stops working.
- One shared OkHttp pool; 15 s connect / 30 s read timeouts for slow debrid first bytes. Redirects may upgrade http→https; downgrades are refused. Credential-like headers stay with their origin; `Referer`/`User-Agent` follow redirects for hotlink-protected CDNs.
- Cleartext `http://` remains blocked in release builds by design (debug builds allow it). The failure now says so precisely. Allowing LAN/IPTV `http://` sources in release would need a deliberate policy decision.

### Live and adaptive streams

- Live starts at the stream's default (edge) position; an explicit 0 previously meant the oldest DVR point for DASH.
- "LIVE" badge; **Go live** when more than 30 s behind the window's default position (works for IPTV playlists without program-date-time).
- Live forces 1× (Media3 live speed control) without changing the saved speed; speed choice is disabled while live.
- Behind-live-window errors, rotated-out live segments (404/410) and progressive live disconnects (TS/radio "end of stream") rejoin the live edge within a bounded budget.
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
- Playback pauses whenever Kleer leaves the screen (Home, TV Home, screen off, PiP dismissed) instead of continuing as unseen audio; phones enter picture-in-picture automatically from Home while playing (Android 12+ auto-enter, `onUserLeaveHint` before).
- Notification, lock screen and TV Now Playing show the title, episode and artwork.
- Quick resume and the source list prefer releases this device can decode (AV1, Dolby-Vision-only, 10-bit HEVC checked against the device's decoders) and show a short warning on risky sources.

## Verification performed

Fresh x86_64 Ubuntu container, Android SDK platform 35 / build-tools 35.0.0 / NDK 27.2.12479018, JDK 21, `--max-workers=2`, `-x :core-bridge:buildNative`.

| Check | Result |
| --- | --- |
| `:playback:testDebugUnitTest` | **259 tests, 0 failures** (209 pre-existing + 50 new: subtitle payloads, cue timeline, placement maths, error classification, recovery budget, retry/live/audio-restart/forced-speed/start-position controller behaviour, progressive subtitle delivery, track labels, container hints, resolver-link reuse, header classes, torrent selection, device compatibility) |
| `:core-bridge:testDebugUnitTest` | 49 tests, 0 failures, 18 skipped (native-host prerequisites, unchanged) |
| `:app:testDebugUnitTest` | **89 tests, 0 failures**, run with the two pre-existing `browse` test files set aside: they reference unimplemented browse APIs from the October checkpoint and do not compile at `0f5282f` either |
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
