package app.kleer.player

import android.content.pm.ActivityInfo.*
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackOrientationTest {
    @Test fun manualRotationOverridesTheVideoShape() {
        assertEquals(SCREEN_ORIENTATION_UNSPECIFIED, playbackOrientation(null, .6f))
        assertEquals(SCREEN_ORIENTATION_SENSOR_LANDSCAPE, playbackOrientation(true, .6f))
        assertEquals(SCREEN_ORIENTATION_PORTRAIT, playbackOrientation(false, 1.8f))
        assertEquals(SCREEN_ORIENTATION_SENSOR_LANDSCAPE, playbackOrientation(null, null))
    }
}
