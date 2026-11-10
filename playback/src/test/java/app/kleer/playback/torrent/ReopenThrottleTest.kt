package app.kleer.playback.torrent
import org.junit.Assert.*
import org.junit.Test

class ReopenThrottleTest {
 private var now = 1_000L
 private val throttle = ReopenThrottle({ now }, minIntervalMs = 10_000)

 @Test fun firstRequestRunsImmediately() {
  throttle.request()
  assertTrue(throttle.due())
  assertFalse(throttle.due())
 }
 @Test fun burstWithinIntervalLeavesOneTrailingDue() {
  throttle.request(); assertTrue(throttle.due())
  now += 1_000; throttle.request()
  now += 2_000; throttle.request(); throttle.request()
  assertFalse(throttle.due())
  now += 6_999; assertFalse(throttle.due())
  now += 1; assertTrue(throttle.due())
  assertFalse(throttle.due())
 }
 @Test fun dueFiresOnceAfterInterval() {
  throttle.request(); assertTrue(throttle.due())
  now += 60_000; assertFalse(throttle.due()) // Time alone is not a request.
  throttle.request(); assertTrue(throttle.due())
  now += 60_000; throttle.request(); assertTrue(throttle.due())
 }
 @Test fun noPendingMeansNotDue() {
  assertFalse(throttle.due())
  now += 100_000
  assertFalse(throttle.due())
 }
}
