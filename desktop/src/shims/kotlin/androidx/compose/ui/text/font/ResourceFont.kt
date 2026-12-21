package androidx.compose.ui.text.font

import androidx.compose.ui.text.platform.Font as PlatformFont

/**
 * Android's Font(resId, weight, variationSettings) for the desktop. Skia on the desktop cannot apply a variable font's
 * weight axis, so each weight is a static instance cut from res/font/manrope.ttf (fontTools varLib.instancer).
 */
fun Font(resId: Int, weight: FontWeight = FontWeight.Normal, style: FontStyle = FontStyle.Normal,
    @Suppress("UNUSED_PARAMETER") variationSettings: FontVariation.Settings = FontVariation.Settings(weight, style)): Font {
    check(resId == app.kleer.ui.R.font.manrope)
    val instance = weight.weight.coerceIn(400, 800) / 100 * 100
    val path = "fonts/manrope-$instance.ttf"
    val data = checkNotNull(Font::class.java.classLoader.getResourceAsStream(path)) { path }.use { it.readBytes() }
    return PlatformFont("manrope-$instance", data, weight, style)
}
