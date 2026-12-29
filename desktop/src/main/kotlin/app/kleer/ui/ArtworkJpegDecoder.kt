package app.kleer.ui

import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.DecodeUtils
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.decode.SkiaImageDecoder
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.request.maxBitmapSize
import coil3.size.Dimension
import coil3.size.Precision
import coil3.size.Scale
import coil3.size.pxOrElse
import kotlin.math.ceil
import okio.Buffer
import okio.ByteString.Companion.decodeHex
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedOrigin
import org.jetbrains.skia.SamplingMode

/**
 * Coil 3.0.4 draws a full-resolution JPEG to a smaller canvas. Skia can decode in eighths first,
 * keeping a large source bitmap out of memory while still filling every pixel of a poster.
 */
internal object ArtworkJpegDecoder : Decoder.Factory {
    private val jpeg = "ffd8ff".decodeHex()

    override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder? {
        val width = (options.size.width as? Dimension.Pixels)?.px ?: return null
        val height = (options.size.height as? Dimension.Pixels)?.px ?: return null
        // Cover thumbnails through 4× the 256 dp card width. Leave full-screen and custom sizing to Coil.
        if (maxOf(width, height) > 1024 || options.precision != Precision.INEXACT) return null
        val max = options.maxBitmapSize
        if (width > max.width.pxOrElse { width } || height > max.height.pxOrElse { height }) return null
        val source = result.source.source()
        if (!source.rangeEquals(0, jpeg)) return null
        return Decoder {
            // Consume the response so Okio can recycle its buffers. Rebuild a source only for Coil's fallback.
            val bytes = source.use { it.readByteArray() }
            val decoded = try {
                Data.makeFromBytes(bytes).use { data ->
                    Codec.makeFromData(data).use { decode(it, width, height, options.scale) }
                }
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            }
            decoded ?: ImageSource(Buffer().write(bytes), options.fileSystem).use { SkiaImageDecoder(it, options).decode() }
        }
    }

    private fun decode(codec: Codec, targetWidth: Int, targetHeight: Int, mode: Scale): DecodeResult? {
        // The normal decoder handles orientation and colour profiles.
        if (codec.encodedOrigin != EncodedOrigin.TOP_LEFT || codec.colorSpace?.isSRGB == false) return null
        val scale = DecodeUtils.computeSizeMultiplier(codec.width, codec.height, targetWidth, targetHeight, mode).coerceAtMost(1.0)
        // Round the intermediate size up to a supported JPEG scale. Above 1/2 the full-size SIMD path is faster.
        val step = if (scale > .5) 8 else ceil(scale * 8).toInt()
        val sampleWidth = (codec.width * step + 7) / 8
        val sampleHeight = (codec.height * step + 7) / 8
        val width = (codec.width * scale).toInt().coerceAtLeast(1)
        val height = (codec.height * scale).toInt().coerceAtLeast(1)
        val output = Bitmap()
        try {
            // JPEGs are opaque. Skia can skip blending them with the background on every scroll frame.
            check(output.allocN32Pixels(width, height, true))
            if (sampleWidth == width && sampleHeight == height) {
                codec.readPixels(output)
            } else Bitmap().use { sampled ->
                check(sampled.allocN32Pixels(sampleWidth, sampleHeight, true))
                codec.readPixels(sampled)
                val sampling = if (step == 8) SamplingMode.DEFAULT else SamplingMode.LINEAR
                checkNotNull(sampled.peekPixels()).use { src ->
                    checkNotNull(output.peekPixels()).use { dst -> check(src.scalePixels(dst, sampling)) }
                }
            }
            return DecodeResult(output.setImmutable().asImage(), isSampled = scale < 1.0)
        } catch (error: Throwable) {
            output.close()
            throw error
        }
    }
}
