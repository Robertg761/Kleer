package android.view

/** FLAG_SECURE bookkeeping only: a desktop window cannot block screen capture. */
abstract class Window { abstract val attributes: WindowManager.LayoutParams; abstract fun addFlags(flags: Int); abstract fun clearFlags(flags: Int) }

object WindowManager {
    class LayoutParams { var flags: Int = 0; companion object { const val FLAG_SECURE = 0x2000 } }
}
