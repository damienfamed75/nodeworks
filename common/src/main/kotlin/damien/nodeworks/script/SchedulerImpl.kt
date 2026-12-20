package damien.nodeworks.script

import org.luaj.vm2.*
import org.luaj.vm2.lib.*

/**
 * Manages tick-based scheduling for Lua scripts.
 *
 * Two systems:
 * 1. Scheduled tasks, :tick(fn), :second(fn), :delay(ticks, fn), :cancel(id)
 * 2. Pending jobs, polling callbacks checked each tick (used by job:pull and network:process)
 */
class SchedulerImpl(
    /** Called when a scheduled task throws an error. The error is logged but execution continues. */
    private val onTaskError: ((String) -> Unit)? = null,
    /** Runs a Lua callback with a wall-clock soft-abort budget. ScriptEngine wires this to
     *  its [LuaExecGate] so per-task timeouts can evict the task from [tasks]. The default
     *  is "just run the body and report Ok" so non-engine schedulers ([ResumeScheduler])
     *  keep their current ungated behaviour without code changes. */
    private val runCallback: (String, () -> Unit) -> LuaExecGate.Outcome = { _, body ->
        body(); LuaExecGate.Outcome.Ok
    },
    /** Checks that registering one more scheduled task wouldn't exceed the
     *  per-kind callback cap, throwing a Lua error if it would. Wired by
     *  ScriptEngine to read from [ServerPolicy]; default is a no-op so
     *  [ResumeScheduler] (which has no script-side caller) is unaffected. */
    private val assertCanRegister: (currentSize: Int, kind: String) -> Unit = { _, _ -> },
    /** Wall-clock source for the per-tick budget, in [System.nanoTime] units. Tests pass a
     *  fake clock so the budget is exact instead of depending on how fast the machine is. */
    private val nanoTime: () -> Long = System::nanoTime,
) {

    private data class ScheduledTask(
        val id: Int,
        val callback: LuaFunction,
        val interval: Int,
        val nextRun: Long,
        val repeating: Boolean,
        /** Registered by [addStaggered]: keeps its phase when it runs late. */
        val anchored: Boolean = false,
    )

    data class PendingJob(
        val pollFn: () -> Boolean,
        var timeoutAt: Long = Long.MAX_VALUE,
        var onComplete: ((Boolean) -> Unit)? = null,
        var label: String = "",
        /** Passive jobs never mark their machines busy. */
        val passive: Boolean = false,
        /** Machines this job waits on, with their dimension. Unlike [targets] this is set
         *  on resumed jobs too: it only tells a full machine apart from a busy one. */
        val machines: Set<net.minecraft.core.GlobalPos> = emptySet(),
    )

    private val tasks = mutableListOf<ScheduledTask>()

    private companion object {
        /** How far ahead [addStaggered] looks for a quiet tick. */
        const val MAX_STAGGER_TICKS = 1200
    }
    private val pendingJobs = mutableListOf<PendingJob>()
    private var nextId = 1
    var currentTick: Long = 0
        private set

    /** When a repeating [task] that ran on [tickCount] runs next. A staggered task keeps
     *  its phase: if the per-tick budget deferred it, it still runs on its own ticks
     *  afterwards rather than taking the late tick as its new phase, so deferrals don't
     *  pile staggered tasks onto one tick. Other tasks (Lua `scheduler:tick` /
     *  `scheduler:second`) run [ScheduledTask.interval] ticks after their last run. */
    private fun nextRunAfter(task: ScheduledTask, tickCount: Long): Long {
        val interval = task.interval.coerceAtLeast(1).toLong()
        if (!task.anchored || task.nextRun > tickCount) return tickCount + interval
        val behind = tickCount - task.nextRun
        return task.nextRun + (behind / interval + 1) * interval
    }

    /** True while [tick] runs its tasks, so [leastLoadedOffset] knows a task that is due
     *  now still runs on this tick. */
    private var ticking = false

    /** Tasks the per-tick budget skipped, with the tick they were first skipped on. */
    private val skippedSince = HashMap<Int, Long>()

    fun tick(tickCount: Long, tickDeadlineNs: Long = Long.MAX_VALUE) {
        ticking = true
        try {
            tickInner(tickCount, tickDeadlineNs)
        } finally {
            ticking = false
        }
    }

    private fun tickInner(tickCount: Long, tickDeadlineNs: Long) {
        currentTick = tickCount

        // Tasks the per-tick budget skipped go first, longest waiting first, so they
        // aren't starved by tasks registered before them that come due on every tick.
        // The rest keep registration order, and without budget pressure nothing moves.
        val due = tasks.filter { tickCount >= it.nextRun }
        val toRun = if (skippedSince.isEmpty()) due
            else due.sortedBy { skippedSince[it.id] ?: Long.MAX_VALUE }
        val toRemove = mutableListOf<Int>()
        for ((index, task) in toRun.withIndex()) {
            // Per-tick budget: if the engine's slice is gone, the remaining tasks
            // sit untouched. Their nextRun is in the past so the next tick picks
            // them up again, no execution is silently skipped, just deferred.
            if (nanoTime() >= tickDeadlineNs) {
                for (rest in toRun.subList(index, toRun.size)) skippedSince.putIfAbsent(rest.id, tickCount)
                break
            }
            skippedSince.remove(task.id)
            // Cancelled by a task that ran earlier this tick (a preset stopped from a callback).
            if (tasks.none { it.id == task.id }) continue
            val outcome = runCallback("scheduler-task-${task.id}") { task.callback.call() }
            // Eviction: a callback that hit the wall-clock soft-abort gets removed
            // from [tasks] regardless of [repeating], so the bad task can't re-fire
            // every tick. Other tasks keep running. A regular Lua error is logged
            // but doesn't evict, mirroring the prior behaviour for non-timeout
            // failures so transient bugs don't unschedule legitimate handlers.
            when (outcome) {
                LuaExecGate.Outcome.TimedOut -> {
                    onTaskError?.invoke("Scheduled task #${task.id} took too long to run, task removed.")
                    toRemove.add(task.id)
                    continue
                }
                is LuaExecGate.Outcome.Errored -> {
                    onTaskError?.invoke(outcome.message)
                }
                is LuaExecGate.Outcome.Fatal -> {
                    // Engine has already been stopped by [runGatedCallback]'s
                    // fatal handler; bail out of the iteration so we don't keep
                    // ticking remaining tasks against a dead engine.
                    return
                }
                LuaExecGate.Outcome.Ok -> { /* no-op */ }
            }
            if (task.repeating) {
                val index = tasks.indexOf(task)
                if (index >= 0) tasks[index] = task.copy(nextRun = nextRunAfter(task, tickCount))
            } else {
                toRemove.add(task.id)
            }
        }
        tasks.removeAll { it.id in toRemove }
        if (skippedSince.isNotEmpty()) {
            val live = tasks.mapTo(HashSet()) { it.id }
            skippedSince.keys.retainAll(live)
        }

        val doneJobs = mutableListOf<PendingJob>()
        for (job in pendingJobs.toList()) {
            // Polled once more at its deadline before it times out, so a job whose timeout
            // is shorter than the gap to its first tick still gets a look.
            try {
                if (job.pollFn()) {
                    doneJobs.add(job)
                    job.onComplete?.invoke(true)
                    continue
                }
            } catch (_: Exception) {
                doneJobs.add(job)
                job.onComplete?.invoke(false)
                continue
            }
            if (tickCount >= job.timeoutAt) {
                doneJobs.add(job)
                job.onComplete?.invoke(false)
            }
        }
        pendingJobs.removeAll(doneJobs.toSet())
    }

    fun hasActiveTasks(): Boolean = tasks.isNotEmpty() || pendingJobs.isNotEmpty()

    fun addPendingJob(job: PendingJob) {
        pendingJobs.add(job)
    }


    /** True while any active (non-passive) pending job waits on one of [machines], so a
     *  machine with no room is busy with work that will leave it, not stuck. */
    fun hasActiveJobOnMachines(machines: Set<net.minecraft.core.GlobalPos>): Boolean {
        if (machines.isEmpty()) return false
        return pendingJobs.any { !it.passive && it.machines.any(machines::contains) }
    }

    /** Every machine an active (non-passive) pending job waits on. */
    fun busyMachines(): Set<net.minecraft.core.GlobalPos> {
        val busy = HashSet<net.minecraft.core.GlobalPos>()
        for (job in pendingJobs) if (!job.passive) busy += job.machines
        return busy
    }

    /** Remove a pending poll registered via [addPendingJob]. Returns true if it was
     *  present. Called by the CPU to unwind `job:pull` side effects when the handler's
     *  inserts failed and we're about to retry the invocation. */
    fun removePendingJob(job: PendingJob): Boolean = pendingJobs.remove(job)

    fun initialize(startTick: Long) {
        currentTick = startTick
    }

    fun clear() {
        tasks.clear()
        skippedSince.clear()
        pendingJobs.clear()
        nextId = 1
        currentTick = 0
    }

    // =====================================================================
    // Kotlin callable task registration
    //
    // These exist so native code (preset builders in particular) can schedule
    // repeated work without going through a Lua round trip. Internally each
    // helper wraps the Kotlin lambda in a thin [ZeroArgFunction] so the task
    // list still holds a uniform [LuaFunction] and the main [tick] loop's
    // error handling path keeps working.
    // =====================================================================

    private fun addTaskInternal(
        callback: () -> Unit,
        interval: Int,
        repeating: Boolean,
        firstRunDelay: Int = 0,
        firstRunAt: Long? = null,
        anchored: Boolean = false,
    ): Int {
        val id = nextId++
        val fn = object : ZeroArgFunction() {
            override fun call(): LuaValue {
                callback()
                return LuaValue.NIL
            }
        }
        val nextRun = firstRunAt ?: if (repeating) 0L else currentTick + firstRunDelay
        tasks.add(ScheduledTask(id, fn, interval, nextRun, repeating, anchored))
        return id
    }

    /** Schedule a Kotlin callback every [intervalTicks] ticks, starting on whichever of the
     *  next [intervalTicks] ticks the fewest repeating tasks of that interval already run on.
     *  Tasks registered together (a script starting fifty stockers) then spread across the
     *  interval instead of all landing on one tick every time. Tasks already spread by hand
     *  keep their spread, since the soonest least-loaded tick wins. Returns the task id. */
    fun addStaggered(intervalTicks: Int, callback: () -> Unit): Int {
        require(intervalTicks >= 1) { "intervalTicks must be >= 1" }
        val firstRun = currentTick + 1 + leastLoadedOffset(intervalTicks)
        return addTaskInternal(callback, interval = intervalTicks, repeating = true, firstRunAt = firstRun, anchored = true)
    }

    /** How many ticks after the next one a new task of [interval] should first run, see
     *  [addStaggered]. Looks at most [MAX_STAGGER_TICKS] ticks ahead, so a very long
     *  interval still starts reasonably soon. */
    internal fun leastLoadedOffset(interval: Int): Int {
        if (interval <= 1) return 0
        val period = interval.toLong()
        val next = currentTick + 1
        // A staggered task keeps its phase even when it runs late (see [nextRunAfter]), so
        // its phase is its nextRun. Any other task that is due takes the tick it runs on:
        // this one if a tick is under way (it may not have had its turn yet), else the next.
        val dueTick = if (ticking) currentTick else next
        val loads = HashMap<Long, Int>()
        for (task in tasks) {
            if (!task.repeating || task.interval != interval) continue
            val runsAt = if (task.anchored || task.nextRun > currentTick) task.nextRun else dueTick
            loads.merge(Math.floorMod(runsAt, period), 1, Int::plus)
        }
        var best = 0
        var bestLoad = Int.MAX_VALUE
        for (offset in 0 until minOf(interval, MAX_STAGGER_TICKS)) {
            val load = loads[Math.floorMod(next + offset, period)] ?: 0
            if (load < bestLoad) {
                best = offset
                bestLoad = load
                if (load == 0) break
            }
        }
        return best
    }

    /** Schedule a Kotlin callback every tick. Returns the task id for [cancelTaskById]. */
    fun addTick(callback: () -> Unit): Int = addTaskInternal(callback, interval = 1, repeating = true)

    /** Schedule a Kotlin callback every 20 ticks (once per second). Returns the task id. */
    fun addSecond(callback: () -> Unit): Int = addTaskInternal(callback, interval = 20, repeating = true)

    /** Schedule a Kotlin callback every [intervalTicks] ticks. Returns the task id. */
    fun addRepeating(intervalTicks: Int, callback: () -> Unit): Int {
        require(intervalTicks >= 1) { "intervalTicks must be >= 1" }
        return addTaskInternal(callback, interval = intervalTicks, repeating = true)
    }

    /** Schedule a one-shot Kotlin callback to run after [delayTicks] ticks. Pass `0`
     *  to fire on the next scheduler tick, useful for "defer this until the current
     *  Lua statement chain has finished evaluating," which is what `network:craft`'s
     *  default-to-store-after-connect-window relies on. Returns the task id for
     *  [cancelTaskById] in case the caller wants to abort before it fires. */
    fun runOnce(delayTicks: Int, callback: () -> Unit): Int {
        require(delayTicks >= 0) { "delayTicks must be >= 0" }
        return addTaskInternal(callback, interval = 1, repeating = false, firstRunDelay = delayTicks)
    }

    /** Cancel a scheduled task previously added via [addTick] / [addSecond] / [addRepeating].
     *  Returns true if a task with this id was present. */
    fun cancelTaskById(id: Int): Boolean {
        val before = tasks.size
        tasks.removeAll { it.id == id }
        return tasks.size < before
    }

    fun createLuaTable(): LuaTable {
        val table = LuaTable()

        table.setGuarded("Scheduler", "tick", object : TwoArgFunction() {
            override fun call(selfArg: LuaValue, fn: LuaValue): LuaValue {
                assertCanRegister(tasks.size, "scheduler")
                val id = nextId++
                tasks.add(ScheduledTask(id, fn.checkfunction(), 1, 0, true))
                return LuaValue.valueOf(id)
            }
        })

        table.setGuarded("Scheduler", "second", object : TwoArgFunction() {
            override fun call(selfArg: LuaValue, fn: LuaValue): LuaValue {
                assertCanRegister(tasks.size, "scheduler")
                val id = nextId++
                tasks.add(ScheduledTask(id, fn.checkfunction(), 20, 0, true))
                return LuaValue.valueOf(id)
            }
        })

        table.setGuarded("Scheduler", "delay", object : ThreeArgFunction() {
            override fun call(selfArg: LuaValue, ticksArg: LuaValue, fn: LuaValue): LuaValue {
                assertCanRegister(tasks.size, "scheduler")
                val id = nextId++
                val delayTicks = ticksArg.checkint()
                tasks.add(ScheduledTask(id, fn.checkfunction(), 0, currentTick + delayTicks, false))
                return LuaValue.valueOf(id)
            }
        })

        table.setGuarded("Scheduler", "cancel", object : TwoArgFunction() {
            override fun call(selfArg: LuaValue, idArg: LuaValue): LuaValue {
                val id = idArg.checkint()
                tasks.removeAll { it.id == id }
                return LuaValue.NIL
            }
        })

        return table
    }
}
