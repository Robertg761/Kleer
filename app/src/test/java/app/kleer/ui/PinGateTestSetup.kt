package app.kleer.ui

import app.kleer.features.SecretStore
import app.kleer.features.kids.ProfileGuard
import app.kleer.features.kids.ProfileGuardRuntime
import app.kleer.settings.AppSettings
import kotlinx.coroutines.runBlocking

/** A device-side PIN guard in memory, installed as the app's, with [pins] (profile id to PIN) set. */
internal fun installPins(vararg pins: Pair<String, String>, kids: List<String> = emptyList()): ProfileGuard {
    val guard = ProfileGuard(AppSettings.inMemory(), SecretStore.inMemory())
    runBlocking { pins.forEach { (id, pin) -> guard.setPin(id, pin) } }
    kids.forEach { guard.setKids(it, true) }
    ProfileGuardRuntime.install(guard); ProfileGuardRuntime.resetStartForTests()
    return guard
}
internal fun uninstallPins() { ProfileGuardRuntime.install(null); ProfileGuardRuntime.resetStartForTests() }
