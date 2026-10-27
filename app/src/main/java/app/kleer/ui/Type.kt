package app.kleer.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import app.kleer.R
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp

/**
 * Twelve roles. TV sits one step up the ramp (10-foot rule: nothing under 14 sp, body 18+). Every role sets
 * tracking and line height explicitly so Material's inherited bodyLarge tracking never leaks into headings.
 */
enum class CinemaStyle { Display, Headline, TitleL, TitleM, TitleS, BodyL, BodyM, BodyS, LabelL, LabelM, LabelS, Caption }

@Immutable class CinemaTypography(
    val display: TextStyle, val headline: TextStyle, val titleL: TextStyle, val titleM: TextStyle, val titleS: TextStyle,
    val bodyL: TextStyle, val bodyM: TextStyle, val bodyS: TextStyle,
    val labelL: TextStyle, val labelM: TextStyle, val labelS: TextStyle, val caption: TextStyle) {
    fun of(style: CinemaStyle): TextStyle = when (style) {
        CinemaStyle.Display -> display; CinemaStyle.Headline -> headline; CinemaStyle.TitleL -> titleL
        CinemaStyle.TitleM -> titleM; CinemaStyle.TitleS -> titleS; CinemaStyle.BodyL -> bodyL
        CinemaStyle.BodyM -> bodyM; CinemaStyle.BodyS -> bodyS; CinemaStyle.LabelL -> labelL
        CinemaStyle.LabelM -> labelM; CinemaStyle.LabelS -> labelS; CinemaStyle.Caption -> caption
    }
}

/**
 * Manrope (OFL, `res/font/manrope.ttf`): one variable file, 200 to 800 on the weight axis. The axis must be set per
 * [Font]: without it every weight renders the file's default instance, ExtraLight. Black clamps to 800.
 */
@OptIn(ExperimentalTextApi::class)
val Manrope = FontFamily(listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold,
    FontWeight.ExtraBold, FontWeight.Black).map { weight ->
    Font(R.font.manrope, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight.coerceAtMost(800))))
})

private val Trim = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)
private fun ts(size: Int, line: Int, weight: FontWeight, track: Float = 0f) = TextStyle(
    fontFamily = Manrope, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight,
    letterSpacing = track.sp, lineHeightStyle = Trim, platformStyle = PlatformTextStyle(includeFontPadding = false))

val PhoneTypography = CinemaTypography(
    display = ts(34, 40, FontWeight.Bold, -.6f), headline = ts(26, 32, FontWeight.Bold, -.3f),
    titleL = ts(20, 26, FontWeight.SemiBold, -.1f), titleM = ts(17, 23, FontWeight.SemiBold),
    titleS = ts(15, 20, FontWeight.Medium, .1f), bodyL = ts(16, 24, FontWeight.Normal, .1f),
    bodyM = ts(14, 20, FontWeight.Normal, .15f), bodyS = ts(13, 18, FontWeight.Normal, .2f),
    labelL = ts(15, 20, FontWeight.SemiBold, .15f), labelM = ts(13, 16, FontWeight.Medium, .25f),
    labelS = ts(11, 14, FontWeight.Bold, 1.1f), caption = ts(12, 16, FontWeight.Normal, .2f))

val TvTypography = CinemaTypography(
    display = ts(46, 52, FontWeight.Bold, -.9f), headline = ts(32, 40, FontWeight.Bold, -.4f),
    titleL = ts(23, 30, FontWeight.SemiBold, -.1f), titleM = ts(19, 25, FontWeight.SemiBold),
    titleS = ts(17, 22, FontWeight.Medium, .1f), bodyL = ts(18, 27, FontWeight.Normal, .1f),
    bodyM = ts(16, 23, FontWeight.Normal, .15f), bodyS = ts(15, 21, FontWeight.Normal, .2f),
    labelL = ts(17, 22, FontWeight.SemiBold, .15f), labelM = ts(15, 19, FontWeight.Medium, .25f),
    labelS = ts(12, 15, FontWeight.Bold, 1.2f), caption = ts(14, 18, FontWeight.Normal, .2f))

val LocalCinemaType = staticCompositionLocalOf { PhoneTypography }
/** Wordmark: tracked-out bold caps in the brand accent. */
val WordmarkStyle = ts(22, 26, FontWeight.Black, 4f)
