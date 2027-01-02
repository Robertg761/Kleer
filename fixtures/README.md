# Deterministic addon fixtures

Run from the repository root with Python 3.10 or later. No third-party Python packages or live addon/debrid account are needed. All IDs, tokens, torrent references and metadata are synthetic test inputs. The bundled video is an original generated pattern, not footage of the titles represented by the IMDb/Kitsu test IDs.

```sh
python3 -m fixtures.server --port 8765
python3 -m unittest discover -s fixtures/tests -v
```

## Audio language and forced subtitles

`playback/src/androidTest/assets/audio-languages.mkv` is a silent test clip used only by
`Media3LanguagePreferencesTest`. The three audio tracks represent German (default), English
and French commentary. One German subtitle is forced and the other is marked as default.
To regenerate the clip from a blank frame and silence, run the following from the repository root with FFmpeg 7.1.

```sh
tmp=$(mktemp -d)
printf '1\n00:00:00,000 --> 00:00:35,000\nForced sign\n' > "$tmp/forced.srt"
printf '1\n00:00:00,000 --> 00:00:35,000\nFull subtitles\n' > "$tmp/full.srt"
ffmpeg -f lavfi -i 'color=black:size=64x64:rate=1:duration=36' \
  -f lavfi -i 'anullsrc=channel_layout=mono:sample_rate=8000' -i "$tmp/forced.srt" -i "$tmp/full.srt" \
  -map 0:v -map 1:a -map 1:a -map 1:a -map 2:s -map 3:s \
  -c:v libx264 -preset ultrafast -g 2 -pix_fmt yuv420p -c:a aac -ar 8000 -c:s srt \
  -metadata:s:a:0 language=ger -disposition:a:0 default -metadata:s:a:1 language=eng -disposition:a:1 0 \
  -metadata:s:a:2 language=fre -metadata:s:a:2 title=Commentary -disposition:a:2 0 \
  -metadata:s:s:0 language=ger -disposition:s:0 forced -metadata:s:s:1 language=ger -disposition:s:1 default \
  -t 36 -fflags +bitexact playback/src/androidTest/assets/audio-languages.mkv
rm "$tmp/forced.srt" "$tmp/full.srt"
rmdir "$tmp"
```

## Subtitles after skipping back

`playback/src/androidTest/assets/rewind-subtitles.mkv` has two English tracks with a different
line every second. For example, B21 runs from 21.250 to 22.150 on the second track. Keyframes
are four seconds apart, so a seek can land several lines past the last keyframe.
Regenerate it from a blank frame and silence with Bash and FFmpeg 7.1.

```bash
tmp=$(mktemp -d)
for track in A B; do
  for ((i=0; i<44; i++)); do
    printf '%d\n00:00:%02d,250 --> 00:00:%02d,150\n%s%d\n\n' "$((i+1))" "$i" "$((i+1))" "$track" "$i"
  done > "$tmp/$track.srt"
done
ffmpeg -f lavfi -i 'color=blue:size=96x64:rate=5:duration=45' \
  -f lavfi -i 'anullsrc=channel_layout=mono:sample_rate=8000:duration=45' -i "$tmp/A.srt" -i "$tmp/B.srt" \
  -map 0:v -map 1:a -map 2:s -map 3:s -metadata:s:a:0 language=eng \
  -metadata:s:s:0 language=eng -metadata:s:s:0 title=A -metadata:s:s:1 language=eng -metadata:s:s:1 title=B \
  -c:v libx264 -preset ultrafast -g 20 -pix_fmt yuv420p -c:a aac -c:s srt -avoid_negative_ts disabled \
  -fflags +bitexact playback/src/androidTest/assets/rewind-subtitles.mkv
rm "$tmp/A.srt" "$tmp/B.srt"
rmdir "$tmp"
```

## Connecting to the fixture server

For an Android emulator, expose the host listener and advertise the emulator's host address in returned playback/subtitle URLs:

```sh
python3 -m fixtures.server --host 0.0.0.0 --port 8765 --public-base http://10.0.2.2:8765
```

For a USB device with `adb reverse tcp:8765 tcp:8765`, keep the default advertised `http://127.0.0.1:8765`. A physical device over the LAN needs `--host 0.0.0.0 --public-base http://HOST_LAN_ADDRESS:8765`. The runner is a plain HTTP local test service; the Android debug app must permit this local cleartext transport. HTTPS and `stremio://` normalization require separate parser tests or a separately supplied local TLS terminator. Never use personal tokens with this service: request inspection intentionally retains raw synthetic URL paths.

## Install URLs

Append these paths to the advertised base. Every Comet manifest uses ID `org.kleer.fixture.comet` and version `1.0.0`; the displayed configuration names differ. Install Configuration One and Configuration Two together to exercise transport-based identity.

| Addon | Manifest path |
| --- | --- |
| Catalog/metadata/subtitles | `/catalog-addon/manifest.json` |
| Bare Comet | `/comet/manifest.json` |
| Configuration One | `/comet/config-one/manifest.json` |
| Configuration Two | `/comet/config-two/manifest.json` |
| Protected Comet | `/comet/s/fixture-secret-token/manifest.json` |
| Protected and configured | `/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D/manifest.json` |
| Deployment prefix, protected and configured | `/deployment/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D/manifest.json` |
| Reserved characters and Unicode | `/comet/config%2Fwith%2Breserved%3D%E9%9B%AA/manifest.json` |

Comet prefixes are exact encoded paths. Resource calls under a configured manifest must retain its complete prefix. Wrong protected prefixes return 404. Access logging is disabled.

## Resource examples

The Comet examples below work under every Comet prefix in the install table.

| Behavior | Path |
| --- | --- |
| Movie catalog | `/catalog-addon/catalog/movie/featured.json` |
| Series catalog | `/catalog-addon/catalog/series/featured.json` |
| Next page | `/catalog-addon/catalog/movie/featured/skip=100.json` |
| Required search extra | `/catalog-addon/catalog/movie/search/search=caf%C3%A9%20%26%20tea.json` |
| Query-form extras also accepted | `/catalog-addon/catalog/movie/featured.json?skip=100` |
| Movie metadata | `/catalog-addon/meta/movie/tt1254207.json` |
| IMDb series/episode | `/catalog-addon/meta/series/tt0903747.json`, then `/comet/stream/series/tt0903747:1:1.json` |
| Kitsu series/episode | `/catalog-addon/meta/series/kitsu:123.json`, then `/comet/stream/series/kitsu:123:7.json` |
| Movie streams | `/comet/stream/movie/tt1254207.json` |
| Addon subtitles | `/catalog-addon/subtitles/series/kitsu:123:7.json` |
| WebVTT bytes | `/subtitles/en.vtt` |
| Inspect requests | `/__requests` |

The first featured movie page contains 100 unique items, beginning with the stable test movie; the series page contains both series. Search keeps its single movie result. Page 100 starts at `tt9000100`; skip 200 or higher returns an empty page. The search-only catalog returns 400 without `search`. Search text is echoed into synthetic names, so stale-result cancellation is observable. Resource IDs are decoded once after matching the raw addon prefix; `kitsu:123:7` is preserved as an episode ID, with stream type `series`. Unsupported `anime` and non-`tt`/`kitsu:` stream IDs return 400.

Stream order is Direct A, Direct B, Torrent, Notice, Status. Direct A and B deliberately share a URL and represent different provider choices; clients must preserve both. The torrent uses a never-seeded synthetic infohash and is unsuitable for torrent-playback acceptance. Notice has no source. Status has an explicit status label and a URL to the generated pattern; it is a simulated status video, not successful playback of the requested title. Both direct rows include an English stream subtitle and `behaviorHints.proxyHeaders.request.X-Fixture-Token`.

## Playback and failure routes

`GET /playback/direct` requires the synthetic header `X-Fixture-Token: fixture-request-secret` and responds 302 with the complete location `/media/test-pattern.mp4?token=fixture-playback-secret&opaque=a%2Fb%3D`. The video URL query remains opaque. This fixture validates the request header at the resolving endpoint; the target itself requires no authentication.

```sh
curl -i -H 'X-Fixture-Token: fixture-request-secret' http://127.0.0.1:8765/playback/direct
curl -i -H 'Range: bytes=0-31' http://127.0.0.1:8765/media/test-pattern.mp4
curl -i -H 'Range: bytes=4096-' http://127.0.0.1:8765/media/bytes.bin
curl -s http://127.0.0.1:8765/__requests
```

`/media/test-pattern.mp4` and `/media/status.mp4` serve the bundled video. `/media/bytes.bin` serves exactly 4096 bytes: `00` through `ff`, repeated sixteen times. Full GET returns 200, single closed/open/suffix ranges return 206 with `Content-Range`, EOF and malformed/multiple ranges return 416 with `Content-Range: bytes */LENGTH`. Oversized end ranges are clipped. `HEAD` returns 405, deliberately proving that clients must support GET startup without HEAD. Browsing stream JSON never resolves a playback URL; `/__requests` exposes method, exact raw path/query, Range, and the synthetic fixture header so client tests can verify this.

| Failure | Path/behavior |
| --- | --- |
| Unavailable addon | `/broken/manifest.json` and resources return 503 |
| Invalid JSON | `/malformed/manifest.json` and resources return 200 with invalid JSON |
| Delayed healthy addon | Prefix any healthy route with `/slow`, e.g. `/slow/comet/manifest.json` |
| Delay override | `/slow/comet/stream/movie/tt1254207.json?delay_ms=1500` |
| Delayed old search | `/slow/catalog-addon/catalog/movie/search/search=old.json?delay_ms=1500` |
| Expired playback URL | `/playback/expired` returns 410 |

Slow routes default to 500 ms; `delay_ms` is bounded to 0–5000 ms. Each request runs in its own thread, so delayed/broken addons do not block healthy requests. Cancelled client connections do not print exception traces. Inspecting `/__requests` adds its own request to the record. Start a fresh server to clear records.

## Original test video

The committed MP4 is a 125-second, 160×90, 10 fps generated FFmpeg `testsrc2` pattern with a generated 440 Hz sine wave. Codecs are H.264 Constrained Baseline/yuv420p and AAC LC/44.1 kHz. Its duration permits a 90-second replacement/resume test. No external footage, music, artwork or copyrighted video was sourced. The generated fixture asset is dedicated under CC0; see [media/LICENSE.txt](media/LICENSE.txt).

Regenerate with FFmpeg (only regeneration requires this optional tool):

```sh
ffmpeg -hide_banner -loglevel error \
  -f lavfi -i 'testsrc2=size=160x90:rate=10:duration=125' \
  -f lavfi -i 'sine=frequency=440:sample_rate=44100:duration=125' \
  -c:v libx264 -profile:v baseline -pix_fmt yuv420p -preset veryfast -crf 35 -g 20 \
  -c:a aac -b:a 24k -map_metadata -1 -fflags +bitexact -flags:v +bitexact -flags:a +bitexact \
  -movflags +faststart -y fixtures/media/test-pattern.mp4
```

Bundled asset: 1,092,791 bytes; SHA-256 `1fa22e342e472f7fe712bcb4a5486685b77c473ce7a9f36ecce138644700c6f4`. Regeneration bytes may differ across FFmpeg/libx264 versions; the committed file is the stable acceptance input. HTTP tests prove transport behavior and valid MP4 bytes, not Android decoding, TV navigation, real Comet/debrid service operation or direct torrent playback.
