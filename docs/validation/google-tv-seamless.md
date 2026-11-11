# Google TV: smoothness and playback pass

Date: 2026-11-11. Device: Google TV Streamer (kirkwood, MT8696, Android 14, 32-bit userspace) on a Vizio P659-G1, driven over network adb. Builds were installed over the existing app, so addons, the Comet and Real-Debrid setup and history were kept. Source at the start: `b011de1`. Everything below was observed on the TV unless it says otherwise.

## Why it felt slow

Three causes, each measured with `dumpsys gfxinfo app.kleer` while sending D-pad keys.

| Cause | Evidence | Fix |
| --- | --- | --- |
| The TV had a debug build. | UI-thread time per frame several times the release build's; cold start 1351 ms against about 510 ms. | Install the release build. |
| The Home hero drew three full-width gradient scrims on every frame. | GPU time per frame (swap) 27 ms with them, 11 ms without, on a PowerVR GE9215. Half of all frames on Home were late. | The scrims are drawn once into a cached layer (`Modifier.cachedLayer()`), as are the details, preparing and card scrims. |
| A sideloaded build runs interpreted until the device compiles it overnight. | Moving down Home: 12% of frames late interpreted, 1% compiled. | `scripts/android-build.sh install-release` installs and runs `cmd package compile -m speed -f app.kleer`. |

Frames marked late, before and after (same key sequences, release builds except the first column):

| Sequence | Build on the TV at the start (debug) | `b011de1` release | Final |
| --- | --- | --- | --- |
| Home, along a row | 52% | 48% | 0% |
| Home, six rows down and up as fast as the keys go | 56% | 31% | 5% |
| Home, down and up the shelves | 61% | 25% | 1% (3% on the first pass after an install) |
| Source list, down 12 rows | not measured (debug: 90th percentile frame 313 ms) | not measured | 1% |
| Episode list, down 8 rows | | | 3% |

## Time from Play to picture

| Path | Before | After |
| --- | --- | --- |
| Home-screen card, app not running | 16.5 s | 8.5 to 9.9 s |
| Resume from a Kleer Home card, first play of a session | | 7.1 s |
| The same, later plays in the session | | 5.6 s |
| A row in the source list | | 3.8 to 5.5 s |

Play waited ten seconds for the Local Files addon, which never answers on a TV. The rest was the bridge rebuilding the whole 2 MB core model on each of three changes, about 0.7 s each; a change now costs about 0.2 s.

## Playback

Each source was started from the source list of Interstellar, War or Dexter: Resurrection, checked for decoder, display mode, HDR signalling and audio path, and seeked by 60 seconds.

| Source | Video decoder | Display | Audio | Picture frozen by a 60 s seek |
| --- | --- | --- | --- | --- |
| 4K HDR10 HEVC, 95 GB, DTS-HD MA 5.1 | c2.mtk.hevc | 23.976 Hz, BT.2020 PQ | DTS decoded, stereo PCM | 1.8 s |
| 4K HDR10+ remux, 67 GB, TrueHD 7.1 | c2.mtk.hevc | 23.976 Hz, HDR10+ metadata | TrueHD decoded, stereo PCM | 2.1 s |
| 4K Dolby Vision profile 8 remux, 88.6 GB | c2.mtk.dvhe.sth | 23.976 Hz | E-AC-3 7.1 bitstream | 4.5 s |
| 4K Dolby Vision + HDR10+ remux, 77 GB, TrueHD Atmos | c2.mtk.dvhe.sth | 23.976 Hz | decoded, stereo PCM | 2.0 s |
| 4K Dolby Vision WEB, 4.3 GB, AC-3 | c2.mtk.dvhe.sth | 23.976 Hz | AC-3 5.1 bitstream | |
| 4K AV1 HDR, Opus 5.1 | c2.mtk.av1 | 23.976 Hz, BT.2020 PQ | decoded, stereo PCM | 1.9 s |
| 4K AV1 with a mislabelled Dolby Vision record (Dexter S1E6) | c2.mtk.av1 | 23.976 Hz, BT.2020 PQ | E-AC-3 5.1 bitstream | |
| 4K HEVC 10-bit, AC-3 5.1, 8 GB | c2.mtk.hevc | 23.976 Hz | AC-3 5.1 bitstream | 1.5 s |
| 4K HEVC 10-bit, AAC 5.1 | c2.mtk.hevc | 23.976 Hz | decoded, stereo PCM | 1.8 s |
| 4K Dolby Vision, 25 fps (War S1E1) | c2.mtk.dvhe.sth | 25 Hz | E-AC-3 5.1 bitstream | |
| 720p AVC, AAC stereo, 24 fps | c2.mtk.avc | 24 Hz | decoded | |
| 60 fps HEVC | c2.mtk.hevc | 59.94 Hz | decoded | |

This Streamer offers multichannel sound only as Dolby Digital or Dolby Digital Plus bitstream; every PCM path is stereo. DTS, TrueHD, AAC and Opus therefore play as a stereo downmix. The TV plays through its own speakers, so nothing was added to convert them.

Real-Debrid delivered about 124 Mbit/s to the TV. The 95 GB file averages 75 Mbit/s and its buffer fell under one second in busy scenes without stalling during the test.

Not covered: Dolby Vision profile 5 and profile 7 (no such source came up), 1080p remux and MP4 sources, torrents, live streams, subtitles.

## Playback that broke every two minutes

The largest playback fault was found by leaving an ordinary 6 Mbit/s film playing. The buffer filled to two minutes, the player stopped reading for seventy seconds while it drained to fifty, and shortly after it read again the Matroska parser failed ("Invalid integer size") or the decoder reported an error. Playback froze at the end of the buffer, recovered by reopening, and after a few rounds gave up; once it skipped twenty minutes ahead. A long pause by the viewer had the same effect.

The cause is on Real-Debrid's side and was reproduced from a computer: a response left unread for 75 seconds resumes with bytes that differ from the file, while 20 and 40 seconds are harmless. Two changes: the buffer is topped up continuously, so the connection is never left idle, and a connection that has gone unread for more than 30 seconds is replaced by a fresh request for the rest of the file before the next read.

Checked afterwards on the same film: three and a half minutes of playback with the buffer steady at 120 seconds, then a three-minute pause followed by three minutes of playback, with no decoder error, no decoder restart and no dropped frames.

## Faults found on the TV and fixed

- An AV1 encode carrying its HEVC source's Dolby Vision record was sent to the HEVC decoder and failed as "This TV can't play this Dolby Vision file". That one failure then disabled Dolby Vision for every title.
- A Dolby Vision title could stay on 60 Hz: Media3's own seamless-only frame-rate vote landed after Kleer's.
- The automatic audio choice landed on an "Original + Audiodescription" track.
- Coming back from the player, focus was moved one control on after a second: Resume became Start over, and a source row became the row below.
- Back from a film on Home landed on the billboard, not the card.
- The source list opened at its bottom with focus on Back when sources arrived after the screen opened; rows were indistinguishable; a 60 fps fan re-encode was the "best match" for Interstellar; a 1 MB file ranked as a 4K remux.
- Play started a two-minute clip for a new episode.
- A Home row's first card came to rest behind the rail.

## Checked and working as built

One-press Play, the short-clip message while playing and on the ended screen (saved place kept), the in-player Episodes page, the remote's Next key, the Next episode button over the credits, autoplay with its countdown, resume from a home-screen card and Back afterwards, and the tick on an episode once it has really been watched (it appeared after about three quarters of a 17-minute episode).

Two things about ticks that may surprise: "Mark watched" on a series does not tick its episodes, and an episode skipped to its end is not ticked. Both follow the core's own record of what was watched.

The Google TV home screen does not show Kleer's Continue Watching cards. Kleer writes them (four rows, confirmed in the TV provider), but Google TV's launcher lists only apps Google has onboarded.

## Left on the TV by this pass

Deleting watch entries was not permitted from the test session, so these remain for the owner to remove: Continue Watching entries for War, Nocturne and Love, Death & Robots, and a recent search "qlove death robots". Interstellar, Dune: Part Two, Scary Movie and Dexter: Resurrection were put back within a minute of where they had been.

