package androidx.compose.ui.graphics

import java.awt.image.BufferedImage

/** Android's Bitmap.asImageBitmap() for the desktop Bitmap stand-in. */
fun android.graphics.Bitmap.asImageBitmap(): ImageBitmap =
    BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { it.setRGB(0, 0, width, height, pixels, 0, width) }.toComposeImageBitmap()
