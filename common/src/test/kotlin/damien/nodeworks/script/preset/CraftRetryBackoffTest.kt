package damien.nodeworks.script.preset

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CraftRetryBackoffTest {

    @Test
    fun readyBeforeAnyFailure() {
        assertTrue(CraftRetryBackoff().ready(1_000L))
    }

    @Test
    fun firstFailureWaitsOneInterval() {
        val b = CraftRetryBackoff()
        b.onFailure(1_000L, 20)
        assertFalse(b.ready(1_019L))
        assertTrue(b.ready(1_020L))
    }

    @Test
    fun waitDoublesAndStopsAtCap() {
        val b = CraftRetryBackoff(maxDelayTicks = 600L)
        var now = 0L
        val waits = mutableListOf<Long>()
        repeat(8) {
            b.onFailure(now, 20)
            var t = now
            while (!b.ready(t)) t++
            waits += t - now
            now = t
        }
        assertTrue(waits == listOf(20L, 40L, 80L, 160L, 320L, 600L, 600L, 600L), "waits were $waits")
    }

    @Test
    fun intervalLongerThanCapIsUsedAsIs() {
        val b = CraftRetryBackoff(maxDelayTicks = 600L)
        b.onFailure(0L, 1200)
        b.onFailure(0L, 1200)
        assertFalse(b.ready(1_199L))
        assertTrue(b.ready(1_200L))
    }

    @Test
    fun resetAllowsAnImmediateRetry() {
        val b = CraftRetryBackoff()
        repeat(5) { b.onFailure(0L, 20) }
        b.reset()
        assertTrue(b.ready(1L))
    }

    @Test
    fun manyFailuresDoNotOverflow() {
        val b = CraftRetryBackoff(maxDelayTicks = 600L)
        repeat(200) { b.onFailure(0L, Int.MAX_VALUE) }
        assertFalse(b.ready(1L))
        assertTrue(b.ready(Int.MAX_VALUE.toLong()))
    }

    @Test
    fun clockGoingBackwardsCountsAsReady() {
        val b = CraftRetryBackoff()
        b.onFailure(50_000L, 20)
        assertTrue(b.ready(10L))
    }
}
