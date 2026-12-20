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

    @Test
    fun shortLastShareDoesNotGrabTheNextOrder() {
        val wait = BankWait()
        val previous = LongArray(8)
        MachineBank(IntArray(8)) { MachineProbe(64, 0, true) }.dispatch(39) { i, share ->
            previous[i] = share
            StepOutcome(share, null, false)
        }
        assertArrayEquals(longArrayOf(5, 5, 5, 5, 5, 5, 5, 4), previous)
        val delivered = LongArray(8)
        fun dispatch(now: Long, lastOnly: Boolean, busy: Boolean): StepOutcome {
            val bank = MachineBank(IntArray(8)) { i ->
                MachineProbe(if (lastOnly && previous[i] > 4) 0 else 64, 0, true)
            }
            return bank.dispatch(40, { wait.delay(now) { busy } }) { i, share ->
                delivered[i] += share
                StepOutcome(share, null, false)
            }!!
        }
        assertEquals(5, dispatch(0, true, true).retryAfter)
        assertEquals(5, dispatch(195, true, true).retryAfter)
        assertArrayEquals(LongArray(8), delivered)
        assertEquals(40L, dispatch(200, false, false).sent)
        assertArrayEquals(LongArray(8) { 5 }, delivered)
    }

    @Test
    fun permanentlyBlockedPeersCannotKeepExtendingTheWait() {
        val wait = BankWait()
        fun attempt(now: Long) = MachineBank(IntArray(2)) {
            MachineProbe(if (it == 0) 64 else 0, 0, true)
        }.dispatch(40, { wait.delay(now) { true } }) { _, share ->
            StepOutcome(share, null, false)
        }!!
        assertEquals(5, attempt(50).retryAfter)
        assertEquals(1, attempt(249).retryAfter)
        assertEquals(40L, attempt(250).sent)
    }

    @Test
    fun noActiveJobGetsOnlyOneTickAndFinishedJobReleasesEarly() {
        val idle = BankWait()
        assertEquals(1, idle.delay(10) { false })
        assertEquals(0, idle.delay(11) { false })
        val busy = BankWait()
        assertEquals(5, busy.delay(10) { true })
        assertEquals(0, busy.delay(15) { false })
    }

    @Test
    fun singleMachinePriorityAndSmallOrdersSkipTheWait() {
        fun attempt(priorities: IntArray, count: Long) = MachineBank(priorities) {
            MachineProbe(if (it == 0) 64 else 0, priorities[it], true)
        }.dispatch(count, { error("unexpected wait") }) { _, share ->
            StepOutcome(share, null, false)
        }!!.sent
        assertEquals(40L, attempt(intArrayOf(0), 40))
        assertEquals(40L, attempt(intArrayOf(10, 0), 40))
        assertEquals(1L, attempt(intArrayOf(0, 0), 1))
    }

    @Test
    fun focusedBankFillsOneMachineAndProbesNoFurther() {
        val probed = mutableListOf<Int>()
        val delivered = LongArray(8)
        val bank = MachineBank(IntArray(8), spread = false) {
            probed += it
            MachineProbe(64, 0, true)
        }
        val result = bank.dispatch(40, waitForPeers = { error("a focused bank never waits") }) { i, share ->
            delivered[i] += share
            StepOutcome(share, null, false)
        }
        assertEquals(40L, result?.sent)
        assertArrayEquals(longArrayOf(40, 0, 0, 0, 0, 0, 0, 0), delivered)
        assertEquals(listOf(0), probed)
    }

    @Test
    fun focusedBankOverflowsIntoTheNextMachine() {
        val delivered = LongArray(3)
        val bank = MachineBank(IntArray(3), spread = false) { MachineProbe(if (it == 0) 16 else 64, 0, true) }
        val result = bank.dispatch(40) { i, share ->
            val accepted = if (i == 1) minOf(share, 10L) else share
            delivered[i] += accepted
            StepOutcome(accepted, null, accepted < share)
        }
        assertEquals(40L, result?.sent)
        assertArrayEquals(longArrayOf(16, 10, 14), delivered)
    }
}
