package app.kleer.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppUpdaterTest {
    private class FakeMac : MacUpdates {
        lateinit var status: MacUpdates.Status
        val events = mutableListOf<String>()
        override fun kleerUpdatesStart(status: MacUpdates.Status) { this.status = status }
        override fun kleerUpdatesCheck() { events.add("check") }
        override fun kleerUpdatesAutomatic(enabled: Int) { events.add("auto $enabled") }
        override fun kleerUpdatesPlayerVisible(visible: Int) { events.add("player $visible") }
    }

    @Test fun settingsUseSparklePreferencesAndDoNotStartASecondCheckWhileBusy() {
        val mac = FakeMac()
        val updater = AppUpdater(mac)
        mac.status.changed(1, 0)
        assertTrue(updater.state.value.supported)
        assertFalse(updater.state.value.automatic)
        updater.check()
        mac.status.changed(0, 0)
        assertTrue(updater.state.value.checking)
        updater.check()
        updater.automatic(true)
        mac.status.changed(1, 1)
        assertTrue(updater.state.value.automatic)
        assertFalse(updater.state.value.checking)
        updater.playerVisible(true)
        updater.playerVisible(false)
        updater.automatic(false)
        assertEquals(listOf("check", "auto 1", "player 1", "player 0", "auto 0"), mac.events)
    }

    @Test fun manualBuildsKeepTheReleasePageAndReadOnlyCopiesExplainHowToInstall() {
        val manual = AppUpdater(null)
        manual.check()
        assertFalse(manual.state.value.supported)
        assertTrue(manual.state.value.message.contains("github.com/${ReleaseInfo.REPO}/releases"))
        val mac = FakeMac()
        val updater = AppUpdater(mac)
        mac.status.changed(-2, 0)
        updater.check()
        assertFalse(updater.state.value.supported)
        assertTrue(updater.state.value.message.contains("Applications"))
        mac.status.changed(-1, 0)
        updater.automatic(true)
        updater.check()
        assertFalse(updater.state.value.supported)
        assertTrue(updater.state.value.message.contains("github.com/"))
        assertTrue(mac.events.isEmpty())
    }
}
