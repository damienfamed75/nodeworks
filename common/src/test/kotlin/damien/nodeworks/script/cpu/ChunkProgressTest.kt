package damien.nodeworks.script.cpu

import damien.nodeworks.block.entity.CraftingCoreBlockEntity.ChunkProgress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** The saved batch count of a Process op, which a reload carries on from. */
class ChunkProgressTest {

    /** A serial op sends one batch per call: in flight, then counted as done. */
    private fun runOneBatch(p: ChunkProgress): ChunkProgress? = p.copy(inFlight = 1L).finishInFlight()

    @Test
    fun serialOpRunsEveryBatch() {
        var p: ChunkProgress? = ChunkProgress(total = 5L, done = 0L, inFlight = 0L)
        var calls = 0
        while (p != null) {
            p = runOneBatch(p)
            calls++
        }
        assertEquals(5, calls)
    }

    @Test
    fun reloadMidBatchKeepsTheBatchesLeft() {
        // Issue #1: five batches, two done, the third in the machine when the world saves.
        // The saved record comes back as is, so the batch in the machine counts and two
        // more follow, instead of the op ending after the current batch.
        val saved = ChunkProgress(total = 5L, done = 2L, inFlight = 1L)
        val afterResume = saved.finishInFlight()
        assertEquals(ChunkProgress(total = 5L, done = 3L, inFlight = 0L), afterResume)
        assertEquals(2L, afterResume!!.left)
        val afterFourth = runOneBatch(afterResume)
        assertEquals(1L, afterFourth!!.left)
        assertNull(runOneBatch(afterFourth))
    }

    @Test
    fun lastBatchInFlightFinishesTheOp() {
        assertNull(ChunkProgress(total = 3L, done = 2L, inFlight = 1L).finishInFlight())
    }

    @Test
    fun parallelChunkIsCappedByFit() {
        val p = ChunkProgress(total = 100L, done = 30L, inFlight = 0L, fit = 16L)
        assertEquals(70L, p.left)
        assertEquals(16L, p.nextChunk)
        assertEquals(70L, p.copy(fit = 0L).nextChunk)
        assertEquals(5L, ChunkProgress(total = 100L, done = 95L, inFlight = 0L, fit = 16L).nextChunk)
    }

    @Test
    fun parallelChunkInFlightAddsItsSize() {
        val p = ChunkProgress(total = 100L, done = 30L, inFlight = 16L, fit = 32L)
        assertEquals(ChunkProgress(total = 100L, done = 46L, inFlight = 0L, fit = 32L), p.finishInFlight())
    }
}
