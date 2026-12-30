package app.kleer

import android.content.res.Configuration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelevisionUiModeTest {
    @Test fun televisionIsRecognizedInBothDayAndNightMode() {
        assertTrue(isTelevisionUiMode(Configuration.UI_MODE_TYPE_TELEVISION or Configuration.UI_MODE_NIGHT_NO))
        assertTrue(isTelevisionUiMode(Configuration.UI_MODE_TYPE_TELEVISION or Configuration.UI_MODE_NIGHT_YES))
    }

    @Test fun otherAndUndefinedDeviceTypesUseThePhoneShell() {
        assertFalse(isTelevisionUiMode(Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_YES))
        assertFalse(isTelevisionUiMode(Configuration.UI_MODE_TYPE_WATCH))
        assertFalse(isTelevisionUiMode(Configuration.UI_MODE_TYPE_UNDEFINED))
    }
}
