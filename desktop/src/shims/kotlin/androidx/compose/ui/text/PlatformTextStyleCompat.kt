package androidx.compose.ui.text

/** Android's font-padding switch; desktop text has no extra font padding to turn off. */
@Suppress("UNUSED_PARAMETER")
fun PlatformTextStyle(includeFontPadding: Boolean): PlatformTextStyle = PlatformTextStyle(null, null)
