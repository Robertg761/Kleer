Kleer 0.1.20 makes 4K playback smoother on Apple Silicon Macs, improves desktop navigation and fixes issues with watch progress and Android TV controls.

## Playback

- Late responses from a provider no longer overwrite newer watch progress.
- Up Next can look for the next episode during the countdown even if a provider is still loading the previous episode.
- High-bitrate streams reuse memory more efficiently when reading cached torrent data.

## Mac playback and installation

- Hardware acceleration reduces CPU use and keeps player controls responsive during playback.
- The player uses a dark loading screen and keeps the picture visible when you pause or resize the window.
- Fixed a crash that could occur while streaming torrents.
- Kleer no longer looks up your Mac's network address at startup just to get its name.
- The disk image now shows where to drag Kleer, with a shortcut to Applications.

## Desktop navigation

- Start typing as soon as you open Search. Posters and controls highlight when you move the pointer over them.
- Scroll through shelves with a mouse or trackpad and keep your place when you return from a title.
- Browsing large collections uses less memory by sharing poster downloads and decoding smaller images.

## Android TV and phone

- TV focus stays on the selected menu or title action when watch progress changes.
- Forced subtitles follow the audio track that plays. Seeking and compact player controls are easier to use.
- Kleer warns you before downloading an update if Android cannot install it over your current copy because the signing keys differ.

## Updating on Mac

On 0.1.19, go to **Settings → App updates → Check for updates**. On 0.1.18 or earlier, quit Kleer and drag the new copy from the disk image into Applications.
