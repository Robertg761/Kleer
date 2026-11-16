package android.database

/** Settings never change under a desktop app; observers are accepted and never called. */
abstract class ContentObserver(@Suppress("UNUSED_PARAMETER") handler: android.os.Handler?) { open fun onChange(selfChange: Boolean) {} }
