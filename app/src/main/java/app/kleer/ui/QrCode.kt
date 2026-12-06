package app.kleer.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp

/**
 * Every QR code Kleer shows: square, on a white plate with a quiet zone all round, so a phone camera can read it
 * against the app's dark surfaces. Size it with [modifier]'s width.
 */
@Composable fun QrCode(bitmap: Bitmap, contentDescription: String, modifier: Modifier = Modifier) {
    Box(modifier.aspectRatio(1f).clip(CinemaShapes.L).background(Color.White).padding(12.dp)) {
        Image(bitmap.asImageBitmap(), contentDescription, Modifier.fillMaxSize())
    }
}
