package damien.nodeworks.script.cpu

import org.junit.jupiter.api.Assertions.assertArrayEquals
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
}
