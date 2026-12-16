package damien.nodeworks.script.cpu

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class MachineBankTest {
    @Test
    fun dispatchFortyToEight() {
        val delivered = LongArray(8)
        val bank = MachineBank(IntArray(8)) { MachineProbe(64, 0, true) }
        val result = bank.dispatch(40) { i, share ->
            delivered[i] += share
            StepOutcome(share, null, false)
        }
        assertEquals(40L, result?.sent)
        assertArrayEquals(LongArray(8) { 5 }, delivered)
    }

    @Test
    fun redistributeOnlyTheUnsentPart() {
        val delivered = LongArray(4)
        val bank = MachineBank(IntArray(4)) { MachineProbe(if (it == 1) 0 else 64, 0, true) }
        val result = bank.dispatch(12) { i, share ->
            val accepted = if (i == 0) 2L else share
            delivered[i] += accepted
            StepOutcome(accepted, null, accepted < share)
        }
        assertEquals(12L, result?.sent)
        assertArrayEquals(longArrayOf(2, 0, 5, 5), delivered)
    }

    @Test
    fun refusalBringsNextMachineIntoPlay() {
        val probed = mutableListOf<Int>()
        val bank = MachineBank(IntArray(1000)) {
            probed += it
            MachineProbe(64, 0, true)
        }
        val result = bank.dispatch(2) { i, share ->
            StepOutcome(if (i == 0) 0L else share, null, i == 0)
        }
        assertEquals(2L, result?.sent)
        assertEquals(listOf(0, 1, 2), probed)
    }

    @Test
    fun fullMachinesNeverFallBackToPooling() {
        fun attempt(storage: Boolean) = MachineBank(IntArray(2)) {
            MachineProbe(0, 0, storage)
        }.dispatch(1) { _, _ -> error("no room") }
        assertNull(attempt(false))
        assertEquals(StepOutcome(0, null, true), attempt(true))
    }

    @Test
    fun failedRecoveryStopsDispatchAndKeepsEarlierBatchCount() {
        val bank = MachineBank(IntArray(3)) { MachineProbe(64, 0, true) }
        val result = bank.dispatch(12) { i, share ->
            when (i) {
                0 -> StepOutcome(share, null, false)
                1 -> StepOutcome(1, null, false, lost = true)
                else -> error("sent after incomplete rollback")
            }
        }
        assertEquals(StepOutcome(5, null, false, lost = true), result)
    }

    @Test
    fun rollbackDoesNotReplaceMissingItemsWithOtherStock() {
        val transfers = StepTransfers<String, String>()
        transfers.record("left", "iron", 2)
        transfers.record("right", "iron", 3)
        transfers.record("top", "coal", 1)
        val calls = mutableListOf<Triple<String, String, Long>>()
        val missing = transfers.rollback { card, key, amount ->
            calls.add(Triple(card, key, amount))
            if (card == "right") 0L else amount
        }
        assertEquals(3L, missing)
        assertEquals(listOf(
            Triple("top", "coal", 1L), Triple("right", "iron", 3L), Triple("left", "iron", 2L),
        ), calls)
    }
}
