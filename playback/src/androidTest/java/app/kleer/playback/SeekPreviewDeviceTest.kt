package app.kleer.playback

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SeekPreviewDeviceTest {
    @Test fun localMovieProducesBoundedFramesWithoutOpeningThePlayer() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("seek-preview", ".mp4", context.cacheDir)
        try {
            instrumentation.context.assets.open("torrent-fixtures/test-pattern.mp4").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            val source = SeekPreviewSource(context, Uri.fromFile(file))
            for (position in listOf(0L, 90_000L, 30_000L)) {
                val frame = requireNotNull(source.frame(position))
                assertTrue(frame.width in 1..256 && frame.height in 1..144)
            }
        } finally { file.delete() }
    }
}
