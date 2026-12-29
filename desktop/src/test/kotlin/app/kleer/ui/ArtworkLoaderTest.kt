package app.kleer.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.size.Precision
import coil3.size.Scale
import coil3.size.Size
import coil3.toBitmap
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.coroutines.*
import okio.Buffer
import okio.ByteString.Companion.decodeHex
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

class ArtworkLoaderTest {
    private val context = PlatformContext.INSTANCE
    private val url = "fixture://poster/one"

    @Test fun posterUsesPhysicalPixelsAndKeepsItsColours() = runBlocking {
        // Odd dimensions exercise JPEG's round-up to a supported decode size before the final resize.
        val bytes = picture(1001, 1503)
        withLoader({ bytes }) { loader ->
            assertNull(loader.diskCache)
            assertEquals(CachePolicy.DISABLED, loader.defaults.diskCachePolicy)
            val result = loader.execute(request()) as SuccessResult
            val bitmap = result.image.toBitmap()
            assertEquals(272, bitmap.width)
            assertEquals(408, bitmap.height)
            assertEquals(272L * 408 * 4, result.image.size)
            assertTrue(result.isSampled)
            assertTrue(bitmap.isImmutable)
            assertTrue(bitmap.isOpaque)
            assertTrue((bitmap.getColor(40, 200) shr 16 and 255) > 240)
            assertTrue((bitmap.getColor(232, 200) and 255) > 240)
            val again = loader.execute(request()) as SuccessResult
            assertEquals(DataSource.MEMORY_CACHE, again.dataSource)
            assertSame(result.image, again.image)
        }
    }

    @Test fun smallArtworkStaysNativeAndPngTransparencySurvives() = runBlocking {
        withLoader({ picture(80, 120) }) { loader ->
            val result = loader.execute(request()) as SuccessResult
            assertEquals(80, result.image.width)
            assertEquals(120, result.image.height)
            assertFalse(result.isSampled)
        }
        withLoader({ picture(80, 120, transparent = true) }) { loader ->
            val bitmap = (loader.execute(request()) as SuccessResult).image.toBitmap()
            assertEquals(0, bitmap.getColor(64, 40) ushr 24)
            assertEquals(255, bitmap.getColor(16, 40) ushr 24)
        }
    }

    @Test fun rotatedJpegIsLeftIntactForCoilsOrientationHandling() = runBlocking {
        val original = picture(320, 480)
        // A JPEG APP1 block containing a single EXIF field, orientation 6 (90 degrees clockwise).
        val exif = "ffe100224578696600004d4d002a00000008000101120003000000010006000000000000".decodeHex().toByteArray()
        val rotated = original.copyOfRange(0, 2) + exif + original.copyOfRange(2, original.size)
        withLoader({ rotated }) { loader ->
            val result = loader.execute(request()) as SuccessResult
            assertEquals(480, result.image.width)
            assertEquals(320, result.image.height)
            val bitmap = result.image.toBitmap()
            assertTrue((bitmap.getColor(240, 20) shr 16 and 255) > 240)
            assertTrue((bitmap.getColor(240, 300) and 255) > 240)
        }
    }

    @Test fun portraitBillboardPreloadSuppliesTheCroppedPictureWithoutAnotherFetch() = runBlocking {
        val calls = AtomicInteger()
        val bytes = picture(1000, 1500)
        withLoader({ calls.incrementAndGet(); bytes }) { loader ->
            val size = Size(1600, 900)
            val preload = loader.execute(heroRequest(context, url, size)) as SuccessResult
            val shown = loader.execute(request(size)) as SuccessResult
            assertEquals(1, calls.get())
            assertEquals(DataSource.MEMORY_CACHE, shown.dataSource)
            assertSame(preload.image, shown.image)
            assertEquals(1000, shown.image.width)
            assertEquals(1500, shown.image.height)
        }
    }

    @Test fun concurrentRowsShareAnImageButDifferentSizesScalesAndAddressesStaySeparate() = runBlocking {
        val bytes = picture(800, 1200)
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        withLoader({ calls.incrementAndGet(); release.await(); bytes }) { loader ->
            val rows = List(12) { async(start = CoroutineStart.UNDISPATCHED) { loader.execute(request()) as SuccessResult } }
            val others = listOf(request(Size(200, 200)), request(Size(200, 200), Scale.FIT), request(url = "$url?variant=2"))
                .map { async(start = CoroutineStart.UNDISPATCHED) { loader.execute(it) as SuccessResult } }
            release.complete(Unit)
            val shared = rows.awaitAll().map { it.image }
            shared.forEach { assertSame(shared.first(), it) }
            val separate = others.awaitAll().map { it.image }
            assertEquals(4, calls.get())
            assertEquals(200, separate[0].width)
            assertEquals(300, separate[0].height)
            assertEquals(200, separate[1].height)
            assertNotSame(shared.first(), separate[2])
        }
    }

    @Test fun scrollingAwayFromTheFirstRowLeavesTheOtherRowAbleToLoad() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val bytes = picture(128, 192)
        withLoader({
            if (calls.incrementAndGet() == 1) {
                started.complete(Unit)
                awaitCancellation()
            }
            bytes
        }) { loader ->
            val first = async { loader.execute(request()) }
            started.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) { loader.execute(request()) }
            first.cancelAndJoin()
            assertIs<SuccessResult>(second.await())
            assertEquals(2, calls.get())
        }
    }

    @Test fun failureIsSharedOnlyWhilePendingAndCanBeRetried() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        withLoader({
            if (calls.incrementAndGet() == 1) {
                release.await()
                throw IOException("fixture unavailable")
            }
            picture(128, 192)
        }) { loader ->
            val rows = List(3) { async(start = CoroutineStart.UNDISPATCHED) { loader.execute(request()) } }
            release.complete(Unit)
            rows.awaitAll().forEach { assertIs<ErrorResult>(it) }
            assertIs<SuccessResult>(loader.execute(request()))
            assertEquals(2, calls.get())
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun aRealCardStopsAnimatingAndReusesTheCachedImageOnItsFirstFrameBack() = runBlocking {
        val dir = createTempDirectory().toFile()
        try {
            val file = dir.resolve("poster.jpg").apply { writeBytes(picture(800, 1200)) }
            val address = file.toPath().toUri().toString()
            withContext(Dispatchers.Main) {
                var ready = 0
                var shown by mutableStateOf(true)
                val scene = ImageComposeScene(272, 408, Density(2f), coroutineContext = Dispatchers.Main.immediate) {
                    ProvideShimmerClock {
                        if (shown) CinemaArtwork(address, "Poster", Modifier.fillMaxSize(), showName = false,
                            onReady = { ready++ }, onFailed = { error("Local poster failed") })
                    }
                }
                try {
                    var time = 0L
                    fun frame() = scene.render(time.also { time += 16_666_667L })
                    withTimeout(5_000) {
                        do {
                            frame().close()
                            yield()
                        } while (ready == 0 || scene.hasInvalidations())
                    }
                    assertEquals(1, ready)
                    assertNull(SingletonImageLoader.get(context).diskCache)
                    shown = false
                    frame().close()
                    check(file.delete()) // A refetch would fail.
                    shown = true
                    frame().use { image ->
                        Bitmap().use { pixels ->
                            check(pixels.allocN32Pixels(image.width, image.height))
                            check(image.readPixels(pixels))
                            val red = pixels.getColor(40, 200)
                            assertEquals(255, red ushr 24)
                            assertTrue((red shr 16 and 255) > 240)
                            assertEquals(0, pixels.getColor(0, 0) ushr 24) // Rounded corner.
                        }
                    }
                    assertEquals(2, ready)
                } finally {
                    scene.close()
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun request(size: Size = Size(272, 408), scale: Scale = Scale.FILL, url: String = this.url) =
        ImageRequest.Builder(context).data(url).size(size).scale(scale).precision(Precision.INEXACT).build()

    private suspend fun withLoader(fetch: suspend () -> ByteArray, test: suspend CoroutineScope.(ImageLoader) -> Unit) {
        val loader = artworkLoaderBuilder(context) {
            add(Fetcher.Factory<Uri> { uri, options, _ ->
                check(uri.scheme == "fixture")
                Fetcher {
                    SourceFetchResult(ImageSource(Buffer().write(fetch()), options.fileSystem), null, DataSource.NETWORK)
                }
            })
        }.build()
        try {
            withTimeout(10_000) { test(loader) }
        } finally {
            loader.shutdown()
        }
    }

    private fun picture(width: Int, height: Int, transparent: Boolean = false): ByteArray =
        Surface.makeRasterN32Premul(width, height).use { surface ->
            surface.canvas.clear(if (transparent) 0 else 0xff0000ff.toInt())
            Paint().use { paint ->
                paint.color = 0xffff0000.toInt()
                surface.canvas.drawRect(Rect.makeWH(width / 2f, height.toFloat()), paint)
            }
            surface.makeImageSnapshot().use { image ->
                val format = if (transparent) EncodedImageFormat.PNG else EncodedImageFormat.JPEG
                checkNotNull(image.encodeToData(format, 90)).use { it.bytes }
            }
        }
}
