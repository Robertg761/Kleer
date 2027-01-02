package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.*
import org.junit.Test

class EmbeddedSubtitleCuesTest {
    private val history = MatroskaCueHistory()

    private fun track(id: String, codec: String = MimeTypes.APPLICATION_SUBRIP) =
        history.track(DiscardingTrackOutput()).apply {
            format(Format.Builder().setId(id).setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).setCodecs(codec).build())
        }

    private fun TrackOutput.line(seconds: Int, text: String) {
        val data = ParsableByteArray(text.toByteArray())
        sampleData(data, data.limit())
        assertEquals("the extractor's packet still reaches Media3", 0, data.bytesLeft())
        sampleMetadata(seconds * 1_000_000L, C.BUFFER_FLAG_KEY_FRAME, data.limit(), 0, null)
    }

    @Test fun onlyMissingLinesFromTheSameTrackAreReplayedOnceInOrder() {
        val a = track("A")
        val b = track("B")
        a.line(17, "other track")
        b.line(19, "second")
        b.line(18, "first")
        b.line(19, "second") // same packet seen on a previous rewind
        b.line(19, "overlapping")
        b.line(20, "already in the stream")
        val lines = history.before("B", firstUs = 20_000_000, positionUs = 19_500_000)
        assertEquals(listOf("first", "second", "overlapping"), lines.map { it.bytes.decodeToString() })
    }

    @Test fun longSilenceAfterTheCurrentLineDoesNotHideIt() {
        val a = track("A")
        a.line(3, "long past")
        a.line(19, "still speaking")
        val lines = history.before("A", firstUs = 90_000_000, positionUs = 20_500_000)
        assertEquals("still speaking", lines.single().bytes.decodeToString())
    }

    @Test fun pictureTracksAndOversizedPacketsAreForwardedWithoutCaching() {
        track("A", MimeTypes.APPLICATION_PGS).line(18, "picture")
        track("A").line(19, "x".repeat(100_000))
        assertTrue(history.before("A", firstUs = 20_000_000, positionUs = 19_500_000).isEmpty())
    }
}
