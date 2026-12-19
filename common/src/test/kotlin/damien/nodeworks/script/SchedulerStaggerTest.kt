package damien.nodeworks.script

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

/** Presets started together spread across their interval instead of sharing one tick. */
class SchedulerStaggerTest {

    /** Run [scheduler] from tick [from] to [to] and count how many tasks fire on each tick. */
    private fun runsPerTick(scheduler: SchedulerImpl, counter: IntArray, from: Long, to: Long): Map<Long, Int> {
        val out = LinkedHashMap<Long, Int>()
        for (t in from..to) {
            val before = counter[0]
            scheduler.tick(t)
            out[t] = counter[0] - before
        }
        return out
    }

    @Test
    fun tasksAddedTogetherSpreadEvenly() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(1_000L)
        val counter = intArrayOf(0)
        repeat(40) { scheduler.addStaggered(20) { counter[0]++ } }
        val runs = runsPerTick(scheduler, counter, 1_001L, 1_040L)
        // Every tick of each 20-tick window runs exactly two of the forty tasks.
        assertEquals(setOf(2), runs.values.toSet(), "runs per tick: $runs")
        assertEquals(80, counter[0])
    }

    @Test
    fun handSpreadTasksKeepTheirSpread() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        val counter = intArrayOf(0)
        // A script that starts one task per tick, the way a player staggers by hand.
        for (t in 1L..20L) {
            scheduler.tick(t)
            scheduler.addStaggered(20) { counter[0]++ }
        }
        val runs = runsPerTick(scheduler, counter, 21L, 60L)
        assertEquals(setOf(1), runs.values.toSet(), "runs per tick: $runs")
    }

    @Test
    fun firstRunIsWithinOneInterval() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(500L)
        repeat(3) { scheduler.addStaggered(20) {} }
        val counter = intArrayOf(0)
        scheduler.addStaggered(20) { counter[0]++ }
        for (t in 501L..520L) scheduler.tick(t)
        assertEquals(1, counter[0])
    }

    @Test
    fun everyTickTasksStartNextTick() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        val counter = intArrayOf(0)
        scheduler.addStaggered(1) { counter[0]++ }
        scheduler.tick(1L)
        assertEquals(1, counter[0])
    }

    @Test
    fun hugeIntervalStartsWithinTheLookahead() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        repeat(3) { scheduler.addStaggered(Int.MAX_VALUE) {} }
        val offset = scheduler.leastLoadedOffset(Int.MAX_VALUE)
        assertEquals(3, offset)
    }

    @Test
    fun deferredTasksKeepTheirPhase() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        val counter = intArrayOf(0)
        repeat(40) { scheduler.addStaggered(20) { counter[0]++ } }
        // The per-tick budget is gone for ticks 1-3: nothing runs, the due tasks pile up.
        for (t in 1L..3L) scheduler.tick(t, tickDeadlineNs = 0L)
        // Tick 4 has time and runs everything that was deferred.
        scheduler.tick(4L)
        val runs = runsPerTick(scheduler, counter, 5L, 64L)
        // From the next window on, every tick is back to two tasks.
        assertEquals(setOf(2), runs.filterKeys { it >= 21L }.values.toSet(), "runs per tick: $runs")
    }

    @Test
    fun startInsideATickCountsTasksStillDueThisTick() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        val aTicks = mutableListOf<Long>()
        val bTicks = mutableListOf<Long>()
        // A one-shot on tick 1 starts B, before A (registered after it) has had its turn.
        scheduler.runOnce(1) { scheduler.addStaggered(2) { bTicks += scheduler.currentTick } }
        scheduler.addStaggered(2) { aTicks += scheduler.currentTick }
        for (t in 1L..8L) scheduler.tick(t)
        assertEquals(listOf(1L, 3L, 5L, 7L), aTicks)
        // A still runs on tick 1, so B takes the even ticks instead of sharing A's.
        assertEquals(listOf(2L, 4L, 6L, 8L), bTicks)
    }

    @Test
    fun startInsideATickAfterADeferralUsesTheOverdueTasksOwnPhase() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        val aTicks = mutableListOf<Long>()
        val bTicks = mutableListOf<Long>()
        scheduler.runOnce(2) { scheduler.addStaggered(2) { bTicks += scheduler.currentTick } }
        scheduler.addStaggered(2) { aTicks += scheduler.currentTick }
        // Tick 1 has no budget, A runs late on tick 2 and then back on its odd ticks.
        scheduler.tick(1L, tickDeadlineNs = 0L)
        for (t in 2L..9L) scheduler.tick(t)
        assertEquals(listOf(2L, 3L, 5L, 7L, 9L), aTicks)
        assertEquals(listOf(4L, 6L, 8L), bTicks)
    }

    @Test
    fun taskCancelledEarlierInTheTickDoesNotRun() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        var bRuns = 0
        var bId = -1
        scheduler.runOnce(1) { scheduler.cancelTaskById(bId) }
        bId = scheduler.addStaggered(20) { bRuns++ }
        for (t in 1L..40L) scheduler.tick(t)
        assertEquals(0, bRuns)
    }

    @Test
    fun plainRepeatingTasksKeepTheirIntervalAfterADeferral() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        val ticks = mutableListOf<Long>()
        scheduler.addRepeating(20) { ticks += scheduler.currentTick }
        scheduler.tick(1L)
        for (t in 21L..39L) scheduler.tick(t, tickDeadlineNs = 0L)
        for (t in 40L..61L) scheduler.tick(t)
        // Late on tick 40, then 20 ticks after that, not back on its old phase at 41.
        assertEquals(listOf(1L, 40L, 60L), ticks)
    }

    @Test
    fun deferredTasksAreNotStarvedByTasksRegisteredBeforeThem() {
        var now = 0L
        val scheduler = SchedulerImpl(nanoTime = { now })
        scheduler.initialize(0L)
        val budgetNs = 200_000L
        val runs = IntArray(3)
        // Each task uses up the whole tick budget (the fake clock moves to the deadline),
        // so only one runs per tick.
        fun hog(i: Int): () -> Unit = {
            runs[i]++
            now += budgetNs
        }
        scheduler.addStaggered(1, hog(0))
        scheduler.addStaggered(1, hog(1))
        scheduler.addStaggered(20, hog(2))
        for (t in 1L..60L) {
            scheduler.tick(t, tickDeadlineNs = now + budgetNs)
        }
        // The every-tick tasks are always due, so every tick runs exactly one task.
        assertEquals(60, runs.sum(), "runs per task: ${runs.toList()}")
        // The 20-tick task is due on ticks 1, 21 and 41, and runs once for each.
        assertEquals(3, runs[2], "runs per task: ${runs.toList()}")
        // The two every-tick tasks split the remaining 57 ticks between them.
        assertEquals(57, runs[0] + runs[1], "runs per task: ${runs.toList()}")
        assertTrue(abs(runs[0] - runs[1]) <= 1, "every-tick tasks unevenly served: ${runs.toList()}")
    }

    @Test
    fun withoutBudgetPressureTasksRunInRegistrationOrder() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        val order = mutableListOf<String>()
        // Like a script doing scheduler:delay(1, init) before scheduler:tick(work).
        scheduler.runOnce(1) { order += "init" }
        scheduler.addTick { order += "work" }
        scheduler.tick(1L)
        assertEquals(listOf("init", "work"), order)
    }

    @Test
    fun aTaskReRegisteringItselfDoesNotStarveOthers() {
        var now = 0L
        val scheduler = SchedulerImpl(nanoTime = { now })
        scheduler.initialize(0L)
        val budgetNs = 200_000L
        var otherRuns = 0
        var hogId = 0
        lateinit var hog: () -> Unit
        // Re-registers itself on every run and uses up the whole tick budget.
        hog = {
            scheduler.cancelTaskById(hogId)
            hogId = scheduler.addTick(hog)
            now += budgetNs
        }
        hogId = scheduler.addTick(hog)
        scheduler.addTick {
            otherRuns++
            now += budgetNs
        }
        for (t in 1L..20L) {
            scheduler.tick(t, tickDeadlineNs = now + budgetNs)
        }
        // Only one task fits in a tick. The re-registered hog is queued behind the other
        // task once it has been deferred, so they alternate: the other runs on ticks 2, 4, ..., 20.
        assertEquals(10, otherRuns, "other task ran $otherRuns times")
    }
}
