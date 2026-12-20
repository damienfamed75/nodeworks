package damien.nodeworks.script.cpu

import damien.nodeworks.script.cpu.CpuSelection.Candidate
import damien.nodeworks.script.cpu.CpuSelection.Outcome
import damien.nodeworks.script.cpu.CpuSelection.Stats
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CpuSelectionTest {

    private fun stats(buffer: Long, throttle: Float = 1.0f, threads: Int = 1, pos: Long = 0L) =
        Stats(buffer, throttle, threads, pos)

    // ---- ORDER ----------------------------------------------------------

    @Test
    fun smallestBufferComesFirst() {
        val huge = stats(300_000)
        val small = stats(1_000)
        val mid = stats(20_000)
        assertEquals(listOf(small, mid, huge), listOf(huge, small, mid).sortedWith(CpuSelection.ORDER))
    }

    @Test
    fun smallerBufferBeatsFasterCpu() {
        val bigFast = stats(300_000, throttle = 1.5f, threads = 9)
        val smallSlow = stats(1_000, throttle = 0.5f, threads = 1)
        assertEquals(smallSlow, listOf(bigFast, smallSlow).sortedWith(CpuSelection.ORDER).first())
    }

    @Test
    fun equalBuffersPreferHigherThrottleThenMoreThreads() {
        val slow = stats(1_000, throttle = 0.8f, threads = 9, pos = 1)
        val fastFewThreads = stats(1_000, throttle = 1.2f, threads = 1, pos = 2)
        val fastManyThreads = stats(1_000, throttle = 1.2f, threads = 5, pos = 3)
        assertEquals(
            listOf(fastManyThreads, fastFewThreads, slow),
            listOf(slow, fastFewThreads, fastManyThreads).sortedWith(CpuSelection.ORDER),
        )
    }

    @Test
    fun identicalCpusAreOrderedByPosition() {
        val a = stats(1_000, pos = 5)
        val b = stats(1_000, pos = -3)
        assertEquals(listOf(b, a), listOf(a, b).sortedWith(CpuSelection.ORDER))
        assertEquals(listOf(b, a), listOf(b, a).sortedWith(CpuSelection.ORDER))
    }

    // ---- select ---------------------------------------------------------

    private fun cpu(
        name: String,
        buffer: Long,
        types: Int = 64,
        throttle: Float = 1.0f,
        threads: Int = 1,
        pos: Long = 0L,
        countUsed: Long = 0L,
        typesUsed: Int = 0,
        accepting: Boolean = true,
        ticking: Boolean = true,
    ) = Candidate(name, stats(buffer, throttle, threads, pos), types, countUsed, typesUsed, accepting, ticking)

    /** A craft that needs [count] items and [types] types of room, with the same
     *  messages [CpuFeasibility.check] gives. */
    private fun needs(count: Long, types: Int = 1): (Long, Int) -> CpuFeasibility.Result = { cap, typeCap ->
        when {
            types > typeCap -> CpuFeasibility.Result(false, "needs $types types, holds $typeCap")
            count > cap -> CpuFeasibility.Result(false, "needs $count, holds $cap")
            else -> CpuFeasibility.Result(true)
        }
    }

    @Test
    fun smallCraftTakesTheSmallestCpuThatFits() {
        val cpus = listOf(cpu("huge", 300_000), cpu("tiny", 32), cpu("small", 1_000))
        assertEquals(Outcome.Chosen("small"), CpuSelection.select(cpus, needs(64)))
    }

    @Test
    fun equalBuffersGoToTheFasterCpu() {
        val cpus = listOf(cpu("slow", 1_000, throttle = 0.7f, pos = 1), cpu("fast", 1_000, throttle = 1.3f, pos = 2))
        assertEquals(Outcome.Chosen("fast"), CpuSelection.select(cpus, needs(64)))
    }

    @Test
    fun busySmallCpuFallsThroughToTheNextSize() {
        val cpus = listOf(cpu("small", 1_000, accepting = false), cpu("big", 300_000))
        assertEquals(Outcome.Chosen("big"), CpuSelection.select(cpus, needs(64)))
    }

    @Test
    fun leftoversThatLeaveTooLittleRoomSkipTheCpu() {
        // 768 capacity with 2 planks still in it can't take a 768-plank craft right now.
        val cpus = listOf(cpu("small", 768, countUsed = 2, typesUsed = 1), cpu("big", 300_000))
        assertEquals(Outcome.Chosen("big"), CpuSelection.select(cpus, needs(768)))
    }

    @Test
    fun leftoversThatLeaveEnoughRoomKeepTheCpu() {
        val cpus = listOf(cpu("small", 1_000, countUsed = 2, typesUsed = 1), cpu("big", 300_000))
        assertEquals(Outcome.Chosen("small"), CpuSelection.select(cpus, needs(768)))
    }

    @Test
    fun allFittingCpusBusyReportsBusy() {
        val cpus = listOf(cpu("tiny", 32), cpu("small", 1_000, accepting = false))
        assertEquals(Outcome.Rejected<String>(CpuSelection.ALL_BUSY, listOf("small")), CpuSelection.select(cpus, needs(64)))
    }

    @Test
    fun cpuThatOnlyLacksRoomBecauseOfLeftoversReportsBusy() {
        val cpus = listOf(cpu("small", 768, countUsed = 2, typesUsed = 1))
        assertEquals(Outcome.Rejected<String>(CpuSelection.ALL_BUSY, listOf("small")), CpuSelection.select(cpus, needs(768)))
    }

    @Test
    fun nothingFitsReportsTheLargestCpusReason() {
        val cpus = listOf(cpu("big", 5_000), cpu("tiny", 32), cpu("mid", 1_000))
        assertEquals(Outcome.Rejected<String>("needs 10000, holds 5000"), CpuSelection.select(cpus, needs(10_000)))
    }

    @Test
    fun equalBufferRejectionComesFromTheCpuWithMoreTypes() {
        // The faster CPU sorts first but holds more types, its reason is the useful one.
        val cpus = listOf(
            cpu("fast16", 1_000, types = 16, throttle = 1.3f, pos = 1),
            cpu("slow12", 1_000, types = 12, throttle = 0.7f, pos = 2),
        )
        assertEquals(Outcome.Rejected<String>("needs 17 types, holds 16"), CpuSelection.select(cpus, needs(64, types = 17)))
    }

    @Test
    fun noFormedCpus() {
        assertEquals(Outcome.Rejected<String>(CpuSelection.NO_FORMED_CPU), CpuSelection.select(emptyList<Candidate<String>>(), needs(1)))
    }

    @Test
    fun cpuInNonTickingChunkIsSkipped() {
        val cpus = listOf(cpu("farSmall", 1_000, ticking = false), cpu("big", 300_000))
        assertEquals(Outcome.Chosen("big"), CpuSelection.select(cpus, needs(64)))
    }

    @Test
    fun onlyNonTickingCpusFitReportsNotTicking() {
        val cpus = listOf(cpu("tiny", 32), cpu("farSmall", 1_000, ticking = false))
        assertEquals(Outcome.Rejected<String>(CpuSelection.NOT_TICKING), CpuSelection.select(cpus, needs(64)))
    }

    @Test
    fun busyWinsOverNotTickingInTheMessage() {
        // Waiting for the busy CPU helps, so that is the advice.
        val cpus = listOf(cpu("farSmall", 1_000, ticking = false), cpu("busyBig", 300_000, accepting = false))
        assertEquals(Outcome.Rejected<String>(CpuSelection.ALL_BUSY, listOf("busyBig")), CpuSelection.select(cpus, needs(64)))
    }

    @Test
    fun busyListHoldsEveryFittingBusyCpuInOrder() {
        val cpus = listOf(
            cpu("busyBig", 300_000, accepting = false),
            cpu("tiny", 32),
            cpu("busySmall", 1_000, accepting = false),
            cpu("fullSmall", 2_000, countUsed = 1_990, typesUsed = 1),
        )
        assertEquals(
            Outcome.Rejected<String>(CpuSelection.ALL_BUSY, listOf("busySmall", "fullSmall", "busyBig")),
            CpuSelection.select(cpus, needs(64)),
        )
    }
}
