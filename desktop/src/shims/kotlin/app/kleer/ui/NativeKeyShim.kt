package app.kleer.ui

import app.kleer.desktop.input.KeyRepeat

// Android KeyEvent members the shared code reads through Compose's nativeKeyEvent.
internal val Any.repeatCount: Int get() = KeyRepeat.repeatCount(this)
internal val Any.isLongPress: Boolean get() = KeyRepeat.isLongPress(this)
