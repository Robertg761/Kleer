package app.kleer.features.trailers

import androidx.compose.runtime.Composable

/** Desktop: no WebView, so no trailer player and no Trailer button. */
@Composable internal fun deviceTrailerEngine(): TrailerEngine? = null
