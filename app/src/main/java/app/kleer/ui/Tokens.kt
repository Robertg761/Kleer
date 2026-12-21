package app.kleer.ui

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Dark-only palette. Depth comes from lighter surface steps; shadow is reserved for focus glow and overlays. */
object CinemaColors {
    val Ink = Color(0xFF04070A)            // behind video, letterbox, splash
    val Canvas = Color(0xFF080C11)         // app background
    val Surface1 = Color(0xFF10161E)       // nav bars, resting rows, skeleton base
    val Surface2 = Color(0xFF161F29)       // cards, inputs
    val Surface3 = Color(0xFF1F2A37)       // raised: secondary buttons, toasts, dialogs, menus
    val Surface4 = Color(0xFF2A3747)       // pressed neutral, skeleton highlight
    val Outline = Color(0xFF263241)        // hairlines, dividers, card edge
    val InputOutline = Color(0xFF62788E)
    val OutlineStrong = Color(0xFF4B5A6C)  // resting input border

    val Accent = Color(0xFF77E2BB)         // brand mint
    val AccentBright = Color(0xFFA6F3D8)
    val AccentDim = Color(0xFF3FB18A)
    val AccentContainer = Color(0xFF0F3429)
    val OnAccent = Color(0xFF03130D)

    val TextPrimary = Color(0xFFF2F6FA)
    val TextSecondary = Color(0xFFB4C1CE)
    val TextTertiary = Color(0xFF8091A3)
    val TextDisabled = Color(0xFF566474)
    val OnLight = Color(0xFF0A1017)

    val FocusFill = Color(0xFFF2F6FA)
    val FocusRing = Accent

    val Warning = Color(0xFFF4C152); val WarningContainer = Color(0xFF392D0F)
    val Error = Color(0xFFFF8080); val ErrorContainer = Color(0xFF3D191D)
    val Info = Color(0xFF8CB8FF); val InfoContainer = Color(0xFF13273E)

    val Imdb = Color(0xFFF5C518)
    val Glass = Color(0x2EFFFFFF)
    val GlassStrong = Color(0x4DFFFFFF)
    val ProgressTrack = Color(0x40FFFFFF)
}

/** 4 dp grid. */
object CinemaSpace {
    val Xxs = 2.dp; val Xs = 4.dp; val S = 8.dp; val M = 12.dp; val L = 16.dp
    val Xl = 24.dp; val Xxl = 32.dp; val Xxxl = 48.dp; val Huge = 64.dp
}

@Immutable class CinemaMetrics(
    val gutter: Dp,            // horizontal content margin
    val shelfGap: Dp,          // vertical distance between shelves
    val headerGap: Dp,         // shelf header to its row
    val cardGap: Dp,           // between cards in a row
    val posterWidth: Dp,       // 2:3
    val backdropWidth: Dp,     // 16:9
    val focusBleed: Dp,        // row padding that lets scale + ring + glow render un-clipped
    val minTarget: Dp,
    val focusScale: Float,
)
val PhoneMetrics = CinemaMetrics(gutter = 20.dp, shelfGap = 28.dp, headerGap = 12.dp, cardGap = 12.dp,
    posterWidth = 118.dp, backdropWidth = 248.dp, focusBleed = 0.dp, minTarget = 48.dp, focusScale = 1f)
val TvMetrics = CinemaMetrics(gutter = 40.dp, shelfGap = 30.dp, headerGap = 10.dp, cardGap = 16.dp,
    posterWidth = 136.dp, backdropWidth = 256.dp, focusBleed = 14.dp, minTarget = 48.dp, focusScale = 1.07f)

@Composable @ReadOnlyComposable fun cinemaMetrics(): CinemaMetrics = if (LocalTelevision.current) TvMetrics else PhoneMetrics

/** One radius scale. Nested radius = outer radius minus padding. */
object CinemaShapes {
    val Xs = RoundedCornerShape(4.dp)
    val S = RoundedCornerShape(8.dp)
    val M = RoundedCornerShape(12.dp)
    val L = RoundedCornerShape(16.dp)
    val Xl = RoundedCornerShape(24.dp)
    val Pill = RoundedCornerShape(percent = 50)
    val Circle = CircleShape
    val Card = M
}

object CinemaElevation {
    val Overlay = 16.dp
    val FocusGlow = 22.dp
}

/** Eased multi-stop scrims avoid the banding of two-stop linear gradients on 8-bit panels. */
object CinemaScrims {
    private val c = CinemaColors.Canvas
    val heroStart = Brush.horizontalGradient(
        0.00f to c.copy(alpha = .96f), 0.30f to c.copy(alpha = .82f), 0.52f to c.copy(alpha = .40f),
        0.74f to c.copy(alpha = .08f), 1.00f to Color.Transparent)
    val heroBottom = Brush.verticalGradient(
        0.00f to Color.Transparent, 0.50f to c.copy(alpha = .06f), 0.74f to c.copy(alpha = .52f),
        0.90f to c.copy(alpha = .90f), 1.00f to c)
    val heroTop = Brush.verticalGradient(0.00f to c.copy(alpha = .70f), 0.22f to c.copy(alpha = .18f), 0.40f to Color.Transparent)
    val heroPhone = Brush.verticalGradient(
        0.00f to c.copy(alpha = .55f), 0.16f to Color.Transparent, 0.46f to c.copy(alpha = .06f),
        0.70f to c.copy(alpha = .62f), 0.88f to c.copy(alpha = .94f), 1.00f to c)
    val cardBottom = Brush.verticalGradient(
        0.00f to Color.Transparent, 0.50f to Color.Black.copy(alpha = .30f), 1.00f to Color.Black.copy(alpha = .86f))
    val topBar = Brush.verticalGradient(0.00f to c.copy(alpha = .88f), 0.60f to c.copy(alpha = .38f), 1.00f to Color.Transparent)
    val playerTop = Brush.verticalGradient(0.00f to Color.Black.copy(alpha = .80f), 0.55f to Color.Black.copy(alpha = .30f), 1.00f to Color.Transparent)
    // The television overlay is one short strip, so its fade is steeper than the phone's tall one.
    val playerBar = Brush.verticalGradient(0.00f to Color.Transparent, 0.26f to Color.Black.copy(alpha = .36f),
        0.60f to Color.Black.copy(alpha = .70f), 1.00f to Color.Black.copy(alpha = .90f))
    val playerBottom = Brush.verticalGradient(0.00f to Color.Transparent, 0.30f to Color.Black.copy(alpha = .50f), 1.00f to Color.Black.copy(alpha = .92f))
    val detailStart = Brush.horizontalGradient(
        0.00f to c.copy(alpha = .97f), 0.36f to c.copy(alpha = .86f), 0.60f to c.copy(alpha = .38f), 1.00f to c.copy(alpha = .10f))
    // The TV details hero fills the screen, so the art stays clear through the middle and darkens only where the
    // next section peeks in.
    val detailBottom = Brush.verticalGradient(
        0.00f to c.copy(alpha = .06f), 0.50f to c.copy(alpha = .10f), 0.78f to c.copy(alpha = .55f), 0.92f to c.copy(alpha = .90f), 1.00f to c)
}

/**
 * Draws this node into its own layer once and reuses that picture until its content changes. It is for scrims
 * that hold still over something that moves or is redrawn. A multi-stop gradient is a blended pass with a colour
 * lookup for every pixel, and a TV's small GPU pays for it on every frame: on a Google TV Streamer the hero's
 * three scrims took a frame from about 11 ms of GPU time to 27 ms, and as one cached layer they cost nothing
 * measurable.
 */
fun Modifier.cachedLayer(): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }

// Legacy names, kept so existing call sites and tests continue to compile.
val CinemaBackground: Color get() = CinemaColors.Canvas
val CinemaSurface: Color get() = CinemaColors.Surface2
val CinemaMint: Color get() = CinemaColors.Accent
val CinemaForeground: Color get() = CinemaColors.TextPrimary
val CinemaMuted: Color get() = CinemaColors.TextSecondary
