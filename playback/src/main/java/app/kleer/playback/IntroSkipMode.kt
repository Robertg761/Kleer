package app.kleer.playback

/**
 * What Kleer does with a series episode's intro and "previously on" recap, when community databases know where they
 * are ([PlaybackPreferences.skipIntros]).
 */
enum class IntroSkipMode {
    /** Nothing is looked up and nothing is offered. */
    OFF,
    /** A Skip intro / Skip recap button while the part plays (the default, and what Kleer always did). */
    BUTTON,
    /** Playback jumps past the part by itself, once per part per viewing, with a short note saying so. */
    AUTOMATIC,
}
