package damien.nodeworks.script

/**
 * Global server-side scheduler for resumed crafting jobs.
 * Independent of any script engine, CPUs register their own polls here
 * when they load from NBT with pending operations.
 *
 * Ticked from the server tick event in both Fabric and NeoForge.
 */
object ResumeScheduler {
    val scheduler = SchedulerImpl()
    private var initialized = false

    fun tick(tickCount: Long) {
        if (!initialized) {
            scheduler.initialize(tickCount)
            initialized = true
            // Craft queue cleanup lives in [onServerStop]. Clearing here ran
            // AFTER CPUs rebuilt resumed queue rows on first tick, wiping them.
        }
        scheduler.tick(tickCount)
    }

    /** Call on server stop to reset for next world load. */
    fun onServerStop() {
        clearKeepingClock()
        damien.nodeworks.screen.CraftQueueManager.clearAll()
    }

    fun reset() {
        clearKeepingClock()
    }

    /** Drops every job but keeps the clock. The server tick count it follows runs on
     *  across worlds in one game session, and on the next world the CPUs register their
     *  resumed polls before this scheduler first ticks. A clock reset to 0 gave those
     *  polls a deadline long past, so they timed out on the first tick and failed the
     *  craft. */
    private fun clearKeepingClock() {
        val now = scheduler.currentTick
        scheduler.clear()
        // The collectors' polls were on that scheduler, they go with it.
        OutputCollectors.clear()
        scheduler.initialize(now)
        initialized = false
    }
}
