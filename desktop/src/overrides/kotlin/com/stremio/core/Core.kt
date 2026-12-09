// Desktop override of core-bridge/src/main/java/com/stremio/core/Core.kt: the library ships with the app.
package com.stremio.core

/** Minimal JNI surface; symbols and Storage result signatures match the pinned bridge. */
internal object Core {
    init { app.kleer.desktop.DesktopNative.load("stremio_core_kotlin") }
    external fun initializeNative(storage: Storage): ByteArray?
    external fun snapshotNative(): String
    /** Rises after every change a snapshot would show; an equal value means the snapshot is unchanged. */
    external fun revisionNative(): Long
    external fun dispatchJsonNative(field: String, action: String)
    external fun closeNative()
    // The foundation exposes polling; runtime-event subscriptions follow in the facade.
    @JvmStatic private fun onRuntimeEvent(@Suppress("UNUSED_PARAMETER") eventProtobuf: ByteArray) = Unit
}
