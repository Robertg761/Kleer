package androidx.media3.ui

/** Type stand-in so PlaybackController's Android video hooks compile; the desktop never creates one. */
class PlayerView private constructor() { var player: Any? = null }
