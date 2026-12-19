package damien.nodeworks.script.cpu

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MachineSharesTest {

    private fun plan(batches: Long, caps: LongArray, priorities: IntArray = IntArray(caps.size)) =
        MachineShares.plan(batches, caps, priorities)

    @Test
    fun equalMachinesShareTheBatches() {
        assertArrayEquals(longArrayOf(5, 5, 5, 5, 5, 5, 5, 5), plan(40, LongArray(8) { 64 }))
    }

    @Test
    fun extrasGoToTheFirstMachines() {
        assertArrayEquals(longArrayOf(4, 4, 3, 3), plan(14, LongArray(4) { 64 }))
    }

    @Test
    fun aFullerMachineTakesLessAndTheOthersMakeUpTheRest() {
        assertArrayEquals(longArrayOf(2, 13, 13, 12), plan(40, longArrayOf(2, 64, 64, 64)))
    }

    @Test
    fun higherPriorityMachinesFillFirst() {
        assertArrayEquals(
            longArrayOf(0, 32, 32, 0),
            plan(64, LongArray(4) { 64 }, intArrayOf(0, 5, 5, 0)),
        )
    }

    @Test
    fun overflowFromAHigherTierIsSharedInTheNextTier() {
        assertArrayEquals(
            longArrayOf(7, 7, 10, 6),
            plan(30, longArrayOf(64, 64, 10, 64), intArrayOf(0, 0, 1, 0)),
        )
    }

    @Test
    fun neverPlansMoreThanTheMachinesTake() {
        assertArrayEquals(longArrayOf(3, 4), plan(100, longArrayOf(3, 4)))
    }

    @Test
    fun leftoversEvenOutWhatEachMachineAlreadyTook() {
        // Four batches over three machines went 2, 1, 1 and the third refused its one:
        // the leftover batch goes to the machine with fewer, not the first.
        assertArrayEquals(
            longArrayOf(0, 1, 0),
            MachineShares.plan(1, longArrayOf(62, 63, 0), IntArray(3), longArrayOf(2, 1, 0)),
        )
    }

    @Test
    fun levelsMachinesThatStartUneven() {
        assertArrayEquals(
            longArrayOf(1, 3, 5),
            MachineShares.plan(9, LongArray(3) { 64 }, IntArray(3), longArrayOf(4, 2, 0)),
        )
    }

    @Test
    fun nothingToPlanGivesNothing() {
        assertArrayEquals(longArrayOf(0, 0), plan(0, longArrayOf(5, 5)))
        assertArrayEquals(longArrayOf(0, 0), plan(10, longArrayOf(0, 0)))
    }

    @Test
    fun aHugeBankStaysFast() {
        val n = 200_000
        val shares = MachineShares.plan(1_000_000, LongArray(n) { 64 }, IntArray(n) { it % 3 })
        // The top tier (priority 2) holds 66 666 machines with room for 64 each: they take
        // 15 each and the first 10 of them one more, the lower tiers nothing.
        assertEquals(1_000_000L, shares.sum())
        assertEquals(16L, shares[2])
        assertEquals(0L, shares[0])
    }

    @Test
    fun withoutSpreadEachMachineFillsBeforeTheNext() {
        val shares = MachineShares.plan(40, longArrayOf(16, 64, 64), IntArray(3), spread = false)
        assertArrayEquals(longArrayOf(16, 24, 0), shares)
    }

    @Test
    fun withoutSpreadPriorityStillComesFirst() {
        val shares = MachineShares.plan(40, longArrayOf(64, 64, 8), intArrayOf(0, 0, 5), spread = false)
        assertArrayEquals(longArrayOf(32, 0, 8), shares)
    }
}
