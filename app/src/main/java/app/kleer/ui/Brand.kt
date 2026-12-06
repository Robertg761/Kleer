package app.kleer.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import app.kleer.R

/** The Kleer "Window" mark (a screen as a pane of clean glass), drawn at [height]; decorative, so no content description. */
@Composable fun KleerMark(height: Dp, modifier: Modifier = Modifier) {
    Image(painterResource(R.drawable.kleer_mark), contentDescription = null,
        modifier = modifier.height(height).width(height * (58f / 44f)))
}
