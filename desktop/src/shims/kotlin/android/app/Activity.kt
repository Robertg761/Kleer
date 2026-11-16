package android.app

import android.content.Context
import android.content.ContextWrapper
import android.view.Window

/** Type stand-in: the desktop has no Activity, so `context.activity()` lookups in shared code find none. */
abstract class Activity private constructor() : ContextWrapper(Context.application) { abstract val window: Window; abstract var requestedOrientation: Int }
