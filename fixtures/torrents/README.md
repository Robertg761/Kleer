# Controlled torrent fixture

`test-pattern.torrent` is an original deterministic BitTorrent v1 descriptor for
`../media/test-pattern.mp4`, the repository's synthetic CC0 media fixture. The
payload is not duplicated here. `manifest.json` records its hashes, size and
piece geometry. The descriptor has private=1, no trackers, no web seeds and no
DHT bootstrap nodes; its creation date is zero. It is for controlled local
instrumentation peers only, and is never announced publicly.

`NativeTorrentTest` packages this descriptor and the original media bytes into
the test APK. Two independent native sessions inside the instrumentation process
transfer between a seeded app-private directory and an initially empty app-private
directory over 127.0.0.1. DHT, LSD, PEX, UPnP, NAT-PMP and uTP are disabled;
bootstrap/STUN settings are empty and outgoing interfaces are loopback only.
Both sessions stop before their private directories are deleted.

The test compares a nonfirst full verified piece and the short final verified
piece against slices of the original bytes, and verifies independently owned
copies survive subsequent reads. No sparse file read is used as playback evidence.
