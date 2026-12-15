package damien.nodeworks.script

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** A poll registered on a rejoined world, before the resume scheduler's first tick there,
 *  keeps the deadline it was given. */
class ResumeSchedulerClockTest {

    @AfterEach
    fun cleanUp() = ResumeScheduler.reset()

    @Test
    fun pollRegisteredBeforeFirstTickOnRejoinDoesNotTimeOut() {
        // First world: the game's tick count, which never restarts, reaches 40000.
        ResumeScheduler.tick(40_000L)
        // Leave the world.
        ResumeScheduler.reset()
        // Rejoin: a CPU resumes its batch before the scheduler ticks on this world.
        val scheduler = ResumeScheduler.scheduler
        var result: Boolean? = null
        scheduler.addPendingJob(
            SchedulerImpl.PendingJob(
                pollFn = { false },
                timeoutAt = scheduler.currentTick + 6000L,
                onComplete = { result = it },
            )
        )
        ResumeScheduler.tick(40_001L)
        assertNull(result, "the poll timed out on the first tick")
        ResumeScheduler.tick(46_000L)
        assertEquals(false, result)
    }
}
