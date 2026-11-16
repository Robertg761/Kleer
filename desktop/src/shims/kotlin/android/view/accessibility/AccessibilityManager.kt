package android.view.accessibility

/** Never returned on the desktop (getSystemService gives null); the type exists for shared code's casts. */
abstract class AccessibilityManager private constructor() {
    fun interface TouchExplorationStateChangeListener { fun onTouchExplorationStateChanged(enabled: Boolean) }
    abstract val isTouchExplorationEnabled: Boolean
    abstract fun addTouchExplorationStateChangeListener(listener: TouchExplorationStateChangeListener): Boolean
    abstract fun removeTouchExplorationStateChangeListener(listener: TouchExplorationStateChangeListener): Boolean
}
