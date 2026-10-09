# Controlled torrent journey support

The fixture input is the repository's original CC0 `fixtures/media/test-pattern.mp4` (SHA-256 `1fa22e342e472f7fe712bcb4a5486685b77c473ce7a9f36ecce138644700c6f4`). Its license and generator provenance remain at `fixtures/media/LICENSE.txt` and `fixtures/README.md`.

EofMoovFixture creates an in-memory derivative for these tests only. It preserves all encoded mdat samples, adjusts chunk offsets, relocates moov to the last box, and inserts a 12 MiB free box before it. The extra spacing forces a metadata seek beyond the 8 MiB read-ahead window. LocalTorrentFixture writes that derivative into app-private seed storage, builds its v1 metainfo with the pinned native library, and seeds actual verified pieces over loopback. Temporary seed files are deleted only after stopping the actual seeder.

The shared support is compiled exclusively into app/playback AndroidTest source sets. It is neither production source nor a replacement for the existing fixture.

The metainfo must permit peer metadata exchange: libtorrent disables that extension for private torrents, which would prevent hash-only startup. The decoder probe binds its native seed and downloader to loopback and disables peer discovery. App/import journeys use the production downloader settings; the local fixture does not establish that every application network request stays on loopback.

Runner matrix (not executed at handoff):

- On a fresh phone target, run `app.kleer.torrentjourney.TorrentJourneyTest#phoneAddonTorrentSeekDirectTorrentAndStopRendersRealFrames`.
- On a fresh actual TV UI-mode target, run `app.kleer.torrentjourney.TorrentJourneyTest#televisionAddonTorrentSeekDirectTorrentAndStopRendersRealFrames`.
- In the playback instrumentation target, run `app.kleer.playback.TorrentDecoderJourneyTest` for surface-free native/audio decode and unavailable-piece cancellation/recovery evidence.

Do not run both mode-specific app methods blindly on one device: mismatched UI mode deliberately fails. Install parent-built APKs with all native ABIs intact. No external fixture server or adb reverse is needed. These tests never weaken rendered assertions based on an emulator/codec environment. Full phone/TV product flow and hardware codec compatibility still require their own device evidence.
