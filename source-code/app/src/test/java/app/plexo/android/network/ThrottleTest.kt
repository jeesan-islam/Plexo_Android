package app.plexo.android.network

import org.junit.Assert.assertEquals
import org.junit.Test

class ThrottleTest {
    private val ms = 1_000_000L

    @Test fun unlimitedNeverWaits() {
        assertEquals(0L, Throttle().reserve(1_000_000, 0, nowNanos = 0))
    }

    @Test fun readsAreSpacedAtTheLimit() {
        val throttle = Throttle()
        // 1000 B/s: each 100-byte read takes 100 ms of the shared timeline.
        assertEquals(0L, throttle.reserve(100, 1000, nowNanos = 0))
        assertEquals(100L, throttle.reserve(100, 1000, nowNanos = 0))
        assertEquals(200L, throttle.reserve(100, 1000, nowNanos = 0))
    }

    @Test fun anIdleThrottleDoesNotSaveUpABurst() {
        val throttle = Throttle()
        throttle.reserve(100, 1000, nowNanos = 0)
        // A long pause later, the next read starts at once and is not given extra credit.
        assertEquals(0L, throttle.reserve(100, 1000, nowNanos = 10_000 * ms))
        assertEquals(100L, throttle.reserve(100, 1000, nowNanos = 10_000 * ms))
    }
}
