package app.kleer.ui

import app.kleer.core.LibraryEntry
import app.kleer.core.MediaItem

/** A stable, saveable Compose key. Addons can put a colon in either field, so mark the type's length. */
internal fun typedIdKey(type: String, id: String): String = "${type.length}:$type:$id"

internal val MediaItem.titleKey: String get() = typedIdKey(type, id)
internal val LibraryEntry.titleKey: String get() = typedIdKey(type, id)
