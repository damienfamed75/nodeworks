package damien.nodeworks.script.preset

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** With shared stock copies on, a shortage only an older copy shows is never acted on:
 *  the stocker counts live first, on both the pull path and the craft-only path. */
class StockNeedTest {

    private class LiveStorage(var count: Int) {
        var reads = 0
        fun read(): Int { reads++; return count }
    }

    /** The pull / drain path of StockerBuilder.tickOnce: what it would move, or null for
     *  nothing (it returns before moving). */
    private fun pullAmount(stock: StockNeed): Int? {
        if (stock.staleNeed <= 0) return null
        val need = stock.liveNeed()
        return if (need <= 0) null else need
    }

    /** The craft-only path: tickOnce hands issueCraft the stale need and, unless the count
     *  was live, the live check; issueCraft submits only [StockNeed.craftBatch]. */
    private fun craftAmount(stock: StockNeed, batchSize: Int): Int? {
        if (stock.staleNeed <= 0) return null
        val liveNeed: (() -> Int)? = if (stock.confirmed) null else stock::liveNeed
        val need = liveNeed?.invoke() ?: stock.staleNeed
        return StockNeed.craftBatch(need, batchSize)
    }

    @Test
    fun staleShortageWithFullStorageIsNotPulled() {
        val storage = LiveStorage(64)
        // The copy still shows 0 of the 64 kept, the storage was filled since.
        val stock = StockNeed(keep = 64, pending = 0, staleCount = 0, countWasLive = false, liveCount = storage::read)
        assertTrue(stock.staleNeed > 0)
        assertNull(pullAmount(stock))
        assertEquals(1, storage.reads)
    }

    @Test
    fun staleShortageWithFullStorageIsNotCrafted() {
        for (batchSize in listOf(0, 16)) {
            val storage = LiveStorage(64)
            val stock = StockNeed(keep = 64, pending = 0, staleCount = 10, countWasLive = false, liveCount = storage::read)
            assertNull(craftAmount(stock, batchSize), "batch $batchSize")
            assertEquals(1, storage.reads)
        }
    }

    @Test
    fun pendingCraftsCountInTheLiveCheck() {
        val storage = LiveStorage(40)
        val stock = StockNeed(keep = 64, pending = 24, staleCount = 0, countWasLive = false, liveCount = storage::read)
        assertNull(pullAmount(stock))
        assertNull(craftAmount(StockNeed(64, 24, 0, false, storage::read), 0))
    }

    @Test
    fun realShortageIsActedOnWithTheLiveAmount() {
        val storage = LiveStorage(50)
        val stock = StockNeed(keep = 64, pending = 0, staleCount = 0, countWasLive = false, liveCount = storage::read)
        assertEquals(14, pullAmount(stock))
        assertEquals(14, craftAmount(StockNeed(64, 0, 0, false, storage::read), 0))
        assertEquals(8, craftAmount(StockNeed(64, 0, 0, false, storage::read), 8))
    }

    @Test
    fun liveCountIsReadOnceAndThenConfirmed() {
        val storage = LiveStorage(50)
        val stock = StockNeed(keep = 64, pending = 0, staleCount = 0, countWasLive = false, liveCount = storage::read)
        assertFalse(stock.confirmed)
        stock.liveNeed()
        stock.liveNeed()
        assertEquals(1, storage.reads)
        assertTrue(stock.confirmed)
    }

    @Test
    fun aLiveFirstCountIsNotCountedAgain() {
        val storage = LiveStorage(0)
        val stock = StockNeed(keep = 64, pending = 0, staleCount = 30, countWasLive = true, liveCount = storage::read)
        assertTrue(stock.confirmed)
        assertEquals(34, pullAmount(stock))
        assertEquals(34, craftAmount(stock, 0))
        assertEquals(0, storage.reads)
    }

    @Test
    fun noShortageInTheCopyReadsNothingLive() {
        val storage = LiveStorage(0)
        val stock = StockNeed(keep = 64, pending = 0, staleCount = 64, countWasLive = false, liveCount = storage::read)
        assertNull(pullAmount(stock))
        assertNull(craftAmount(stock, 0))
        assertEquals(0, storage.reads)
    }
}
