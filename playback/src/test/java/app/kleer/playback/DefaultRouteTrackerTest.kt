package app.kleer.playback
import org.junit.Assert.*
import org.junit.Test

class DefaultRouteTrackerTest {
 private val routes = DefaultRouteTracker()
 private val wifi = 100L
 private val cell = 200L

 @Test fun firstObservationIsNotAChange() {
  assertFalse(routes.network(wifi, true))
  val offline = DefaultRouteTracker()
  assertFalse(offline.network(null, false))
 }
 @Test fun sameHandleAndAddressesIsNotAChange() {
  routes.network(wifi, true)
  assertFalse(routes.addresses(wifi, setOf("192.168.1.5")))
  // Signal strength or bandwidth updates repeat the same network and usability.
  assertFalse(routes.network(wifi, true))
  assertFalse(routes.addresses(wifi, setOf("192.168.1.5")))
 }
 @Test fun newDefaultHandleWhileOnlineIsAChange() {
  routes.network(wifi, true)
  assertTrue(routes.network(cell, true))
  // The new default's first addresses are part of the same change, not a second one.
  assertFalse(routes.addresses(cell, setOf("10.0.0.7")))
  assertFalse(routes.network(cell, true))
 }
 @Test fun addressChangeOnSameNetworkIsAChange() {
  routes.network(wifi, true)
  routes.addresses(wifi, setOf("192.168.1.5", "fe80::1"))
  assertTrue(routes.addresses(wifi, setOf("192.168.1.9", "fe80::1")))
  assertFalse(routes.addresses(wifi, setOf("192.168.1.9", "fe80::1")))
  assertFalse(routes.addresses(wifi, emptySet())) // Torn down: the loss arrives as its own callback.
 }
 @Test fun addressesOfANonDefaultNetworkAreIgnored() {
  routes.network(wifi, true)
  routes.addresses(wifi, setOf("192.168.1.5"))
  assertFalse(routes.addresses(cell, setOf("10.0.0.7")))
  assertFalse(routes.addresses(cell, setOf("10.0.0.8")))
 }
 @Test fun unusableIsNotAChangeButComingBackIs() {
  routes.network(wifi, true)
  assertFalse(routes.network(wifi, false)) // Lost validation: nothing to reopen onto yet.
  assertFalse(routes.addresses(wifi, setOf("192.168.1.5")))
  assertFalse(routes.addresses(wifi, setOf("192.168.1.6"))) // Recorded; the comeback reopens.
  assertTrue(routes.network(wifi, true))
 }
 @Test fun lostThenSameNetworkBackIsAChange() {
  routes.network(wifi, true)
  assertFalse(routes.network(wifi, false))
  assertFalse(routes.network(null, false))
  assertTrue(routes.network(wifi, true))
 }
 @Test fun lateLossOfAFormerDefaultIsIgnored() {
  routes.network(wifi, true)
  assertTrue(routes.network(cell, true))
  assertFalse(routes.network(wifi, false))
  assertFalse(routes.network(cell, true))
 }
 @Test fun resetMakesTheNextObservationABaseline() {
  routes.network(wifi, true)
  routes.reset()
  assertFalse(routes.network(cell, true))
  assertFalse(routes.addresses(cell, setOf("10.0.0.7")))
  assertTrue(routes.addresses(cell, setOf("10.0.0.8")))
 }
}
