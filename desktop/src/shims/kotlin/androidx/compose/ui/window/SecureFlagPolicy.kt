package androidx.compose.ui.window

/** Android's screenshot-protection flag for dialogs. A desktop window cannot block capture; accepted and ignored. */
enum class SecureFlagPolicy { Inherit, SecureOn, SecureOff }

@Suppress("UNUSED_PARAMETER")
fun DialogProperties(securePolicy: SecureFlagPolicy): DialogProperties = DialogProperties()
