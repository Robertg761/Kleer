package android.graphics

/** An ARGB pixel buffer, enough for Kleer's generated QR codes. */
class Bitmap private constructor(val width: Int, val height: Int) {
    enum class Config { ARGB_8888 }
    internal val pixels = IntArray(width * height)
    fun setPixels(source: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
        for (row in 0 until height) System.arraycopy(source, offset + row * stride, pixels, (y + row) * this.width + x, width)
    }
    companion object {
        @JvmStatic fun createBitmap(width: Int, height: Int, @Suppress("UNUSED_PARAMETER") config: Config) = Bitmap(width, height)
    }
}

object Color { const val BLACK = 0xFF000000.toInt(); const val WHITE = 0xFFFFFFFF.toInt() }
