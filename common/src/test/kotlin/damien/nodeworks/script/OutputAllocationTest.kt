package damien.nodeworks.script

import damien.nodeworks.script.OutputAllocation.Demand
import damien.nodeworks.script.OutputAllocation.Mode.LIVE
import damien.nodeworks.script.OutputAllocation.Mode.PAUSED
import damien.nodeworks.script.OutputAllocation.Mode.STALE
import damien.nodeworks.script.OutputAllocation.Share
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * [OutputAllocation]: how one machine's collector shares a haul between the jobs waiting
 * on it. The cases pin the behavior the collector relies on: copies are interchangeable,
 * guaranteed counts come first in join order, a paused job's copies never leave for
 * storage, and every copy lands somewhere.
 */
class OutputAllocationTest {

    private fun live(required: Long, optional: Long = 0L) = Demand(LIVE, required, optional)

    @Test
    fun `a bonus copy of the main output fills the guaranteed count first`() {
        // 1 coal -> 1 dust + chance of a 2nd dust: the job needs 1 and may take 1 more.
        val plan = OutputAllocation.allocate(2, listOf(live(1, 1)))
        assertEquals(listOf(Share(1, 1)), plan.shares)
        assertEquals(0L, plan.surplus)
    }

    @Test
    fun `two operations finishing together are never filed as one with a bonus`() {
        // The case the old per-poll split got wrong: 2 dust found, 4 still owed.
        val plan = OutputAllocation.allocate(2, listOf(live(4, 4)))
        assertEquals(listOf(Share(2, 0)), plan.shares)
    }

    @Test
    fun `jobs on one machine are served oldest first`() {
        val plan = OutputAllocation.allocate(5, listOf(live(3), live(4)))
        assertEquals(listOf(Share(3, 0), Share(2, 0)), plan.shares)
        assertEquals(0L, plan.surplus)
    }

    @Test
    fun `every guaranteed count is served before any optional one`() {
        val plan = OutputAllocation.allocate(4, listOf(live(1, 5), live(2, 5)))
        assertEquals(listOf(Share(1, 1), Share(2, 0)), plan.shares)
    }

    @Test
    fun `live jobs come before stale ones, which take no optionals`() {
        val plan = OutputAllocation.allocate(6, listOf(Demand(STALE, 3, 3), live(2, 0)))
        assertEquals(listOf(Share(3, 0), Share(2, 0)), plan.shares)
        assertEquals(1L, plan.surplus)
    }

    @Test
    fun `copies past every count are surplus`() {
        val plan = OutputAllocation.allocate(10, listOf(live(2, 1)))
        assertEquals(listOf(Share(2, 1)), plan.shares)
        assertEquals(7L, plan.surplus)
    }

    @Test
    fun `a paused job gets nothing and blocks optionals of its item`() {
        val demands = listOf(Demand(PAUSED, 2, 2), live(1, 3))
        // Only the live job's guaranteed copy may come out while the paused job is owed some.
        assertEquals(1L, OutputAllocation.want(demands, headroom = 64))
        val plan = OutputAllocation.allocate(1, demands)
        assertEquals(listOf(Share(0, 0), Share(1, 0)), plan.shares)
    }

    @Test
    fun `a paused job that is owed nothing of the item blocks nothing`() {
        val demands = listOf(Demand(PAUSED, 0, 2), live(1, 3))
        assertEquals(1L + 3L + 64L, OutputAllocation.want(demands, headroom = 64))
    }

    @Test
    fun `want adds headroom only while a live job waits`() {
        assertEquals(1L + 2L + 64L, OutputAllocation.want(listOf(live(1, 2)), headroom = 64))
        assertEquals(3L, OutputAllocation.want(listOf(Demand(STALE, 3, 9)), headroom = 64))
        assertEquals(0L, OutputAllocation.want(listOf(Demand(PAUSED, 3, 3)), headroom = 64))
    }

    @Test
    fun `want saturates instead of overflowing`() {
        assertEquals(Long.MAX_VALUE, OutputAllocation.want(listOf(live(Long.MAX_VALUE, 5)), headroom = 64))
    }

    @Test
    fun `nothing found allocates nothing`() {
        val plan = OutputAllocation.allocate(0, listOf(live(3, 3)))
        assertEquals(listOf(Share(0, 0)), plan.shares)
        assertEquals(0L, plan.surplus)
    }
}
