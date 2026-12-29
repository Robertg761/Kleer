Kleer 0.1.21 fixes a playback freeze on Apple Silicon Macs where the picture could stop while the playback clock kept advancing.

When macOS holds on to every video buffer, Kleer now switches to Metal to keep the picture moving. Hardware acceleration stays on, and the player keeps a fixed limit on the number of buffers it uses.

If you're running Kleer 0.1.19 or 0.1.20 on a Mac, choose **Settings → App updates → Check for updates**. For older versions, quit Kleer and drag the new copy from the disk image into Applications.
