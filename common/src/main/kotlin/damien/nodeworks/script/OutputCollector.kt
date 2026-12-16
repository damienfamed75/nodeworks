package damien.nodeworks.script

import damien.nodeworks.platform.ItemStorageHandle
import damien.nodeworks.platform.PlatformServices
import net.minecraft.core.GlobalPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.item.ItemStack
import org.slf4j.LoggerFactory

/** Extra copies past what the waiting jobs are owed that one poll may take out of a
 *  machine, so bonus-multiplied outputs (a SAG mill with grinding balls) keep its
 *  output slots clear. A cap, not a target, see [OutputAllocation.want]. */
private const val SURPLUS_HEADROOM = 64L

/** How long after a job rebuilt from a save joins that only guaranteed copies leave the
 *  block, see [OutputCollector.collect]. Long enough for the other CPUs near it to load. */
private const val RESUME_GRACE_TICKS = 200L

/** Shortest quiet spell that ends a drain, see [OutputCollector]. */
private const val MIN_QUIET_TICKS = 20L

/** Bounds of a drain after a job: its hard lifetime, how often it looks, and the most
 *  of each output type it may take, so a drain against a storage-backed "machine" can
 *  never move more than the tail a real machine could still owe. */
private const val DRAIN_MAX_TICKS = 300L
private const val DRAIN_POLL_INTERVAL = 2L
private const val DRAIN_MAX_PER_TYPE = 256L

/**
 * The only thing that takes outputs out of one output block: the block a job's output
 * cards (or `job:pull` cards) read, keyed by its dimension and position. That is where
 * the outputs come out, which is not necessarily where the inputs went in: in a chain of
 * machines it is the last one, or a chest at the end. "Machine" below means that block.
 *
 * Every [ProcessingJob] waiting on the block joins its collector, from any CPU, through a
 * Processing Handler block, a scripted handler or a resumed save, and the collector shares
 * what it finds between them with [OutputAllocation]. Jobs reading one block therefore
 * never race each other for its outputs, and no job has to guess which copies were bonus.
 * A job reading several blocks (a furnace bank) joins each one's collector.
 *
 * Each job only ever gets copies from the readers it joined with (its faces and slot
 * limits), and a reader is dropped once no job or drain uses it.
 *
 * It costs nothing while idle. A collector polls through one pending job on the
 * [SchedulerImpl] that exists only while jobs wait on the machine or a drain runs. A
 * drain follows each job that completed normally: a bonus copy counted toward a job's
 * guaranteed count leaves the copy of its last operation behind, so for a bounded time
 * the collector moves late copies of that job's output types into that job's network,
 * until the machine has been quiet for its own measured pace. Then the collector
 * removes itself.
 */
internal class OutputCollector(
    private val key: Any,
    private val scheduler: SchedulerImpl,
    private val machines: Set<GlobalPos>,
) {
    /** One way to read the block (a face and slot limit), with whoever uses it. */
    private class Reader(var getter: CardHandle.StorageGetter, val slots: Set<*>?) {
        val users: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
    }

    /** A job waiting on the block and the readers it joined with, by reader key (equal
     *  keys from two jobs are one reader). [resumed] marks a job rebuilt from a save. */
    private class Member(val job: ProcessingJob, var resumed: Boolean, var joinTick: Long) {
        val readers: MutableSet<Any> = LinkedHashSet()
    }

    /** Late copies one finished job may still be owed, routed through its CPU's network. */
    private class Drain(
        var router: ProcessingJob,
        val types: Map<BufferKey.Key, ItemStack>,
        val readers: Set<Any>,
        var since: Long,
    ) {
        var lastFind: Long = since
        val taken = HashMap<BufferKey.Key, Long>()
        /** The router and start this drain had before a later job of the same recipe
         *  merged into it, restored if that job's call is revoked. */
        var mergedFrom: Pair<ProcessingJob, Long>? = null
    }

    private val readers = LinkedHashMap<Any, Reader>()
    private val members = ArrayList<Member>()
    private val drains = ArrayList<Drain>()

    private var driver: SchedulerImpl.PendingJob? = null

    /** Last tick anything came out, and the longest gap between two finds, the wait
     *  for the first one included. Twice the gap is how long the block must be quiet
     *  before a drain ends, whatever its speed. */
    private var lastFindTick = 0L
    private var maxGapTicks = 0L
    private val quietTicks: Long get() = maxOf(MIN_QUIET_TICKS, 2L * maxGapTicks)

    private var lastDrainPoll = Long.MIN_VALUE / 2

    /** Add [job] with [newReaders] (again: a job pulling from several blocks, or calling
     *  `job:pull` twice, joins each time). Take what is waiting with [collectNow]. */
    fun add(job: ProcessingJob, newReaders: List<Pair<Any, CardHandle.StorageGetter>>, resumed: Boolean) {
        val now = scheduler.currentTick
        if (members.isEmpty() && drains.isEmpty()) {
            // Starting from idle: the wait for the first output counts as the first gap.
            lastFindTick = now
            maxGapTicks = 0L
        }
        val member = members.firstOrNull { it.job === job }
            ?: Member(job, resumed, now).also { members += it }
        member.joinTick = now
        if (!resumed) member.resumed = false
        for ((k, getter) in newReaders) {
            val reader = readers.getOrPut(k) { Reader(getter, (k as? Pair<*, *>)?.second as? Set<*>) }
            reader.getter = getter
            reader.users += member
            member.readers += k
        }
        ensureDriver()
    }

    fun collectNow() = collect(scheduler.currentTick)

    /** Take [job] out. Only a job that [completed] normally, live and not resumed from a
     *  save, leaves a drain behind: a failed or withdrawn call may never have started the
     *  machine, and a resumed one can't tell its copies from those of jobs not loaded yet. */
    fun leave(job: ProcessingJob, completed: Boolean) {
        val member = members.firstOrNull { it.job === job } ?: return
        members.remove(member)
        if (completed && !member.resumed) addDrain(member)
        release(member, member.readers)
    }

    /** Drop the drain [job] left: its handler call was rejected after all. A drain it
     *  only merged into goes back to the earlier job's. */
    fun revokeDrain(job: ProcessingJob) {
        for (d in drains.filter { it.router === job }) {
            val before = d.mergedFrom
            if (before == null) {
                endDrain(d)
            } else {
                d.router = before.first
                d.since = before.second
                d.mergedFrom = null
            }
        }
    }

    private fun addDrain(member: Member) {
        val now = scheduler.currentTick
        val types = member.job.outputTypes()
        // Back-to-back jobs of one recipe from one CPU share one drain, refreshed.
        val same = drains.firstOrNull {
            it.router.sameCpu(member.job) && it.types.keys == types.keys && it.readers == member.readers
        }
        if (same != null) {
            same.mergedFrom = same.router to same.since
            same.router = member.job
            same.since = now
            same.lastFind = now
            return
        }
        val drain = Drain(member.job, types, LinkedHashSet(member.readers), now)
        for (k in drain.readers) readers[k]?.users?.add(drain)
        drains += drain
    }

    private fun release(user: Any, keys: Collection<Any>) {
        for (k in keys) {
            val reader = readers[k] ?: continue
            reader.users.remove(user)
            if (reader.users.isEmpty()) readers.remove(k)
        }
    }

    private fun ensureDriver() {
        if (driver != null) return
        // Not passive and naming the block, so while the collector still drains it the
        // block reads as busy and an op waiting for room there doesn't use up retries.
        val d = SchedulerImpl.PendingJob(
            pollFn = { poll() },
            label = "collect:$key",
            machines = machines,
        )
        d.onComplete = { _ -> if (driver === d) { driver = null; retireIfIdle() } }
        driver = d
        scheduler.addPendingJob(d)
    }

    private fun retireIfIdle() {
        if (members.isEmpty() && drains.isEmpty()) OutputCollectors.remove(key, this)
        else ensureDriver()
    }

    /** One scheduler poll. True ends the driver, once no job is left and no drain runs. */
    private fun poll(): Boolean {
        val now = scheduler.currentTick
        // Backstop: a job whose CPU is gone, that finished, or that has no poll left (an
        // exception between joining and registering its poll) takes nothing more. Every
        // normal exit leaves on its own. Not in the tick it joined, before its poll exists.
        for (member in members.filter {
            it.job.allocationMode() == null || (it.joinTick < now && !it.job.hasLivePoll)
        }) {
            members.remove(member)
            release(member, member.readers)
        }
        expireDrains(now)
        if (members.isNotEmpty()) collect(now)
        drain(now)
        return members.isEmpty() && drains.isEmpty()
    }

    /** Narrowest readers first, unlimited ones last: where slot limits overlap, the job
     *  limited to fewer slots gets first pick of what is in them, and a wider one takes
     *  from the slots only it can reach. */
    private fun readerOrder(): List<Map.Entry<Any, Reader>> =
        readers.entries.sortedBy { it.value.slots?.size ?: Int.MAX_VALUE }

    private fun collect(now: Long) {
        // Just after a save loads, jobs of other CPUs on this block may not have rejoined
        // yet and their copies are in it too. Until the grace ends only guaranteed copies
        // leave: no optional ones (a bonus copy of the main output is the same item) and
        // no headroom.
        val cautious = OutputCollectors.inGrace(key, now)
        var foundAny = false
        for ((readerKey, reader) in readerOrder()) {
            try {
                if (collectFrom(readerKey, reader, cautious)) foundAny = true
            } catch (e: Exception) {
                logger.warn("collector {}: collecting outputs failed", key, e)
            }
        }
        if (foundAny) {
            maxGapTicks = maxOf(maxGapTicks, now - lastFindTick)
            lastFindTick = now
        }
    }

    /** Take what the jobs reading through [reader] are owed. True when anything came out. */
    private fun collectFrom(readerKey: Any, reader: Reader, cautious: Boolean): Boolean {
        val eligible = ArrayList<ProcessingJob>()
        val modes = ArrayList<OutputAllocation.Mode>()
        val others = ArrayList<ProcessingJob>()
        for (member in members) {
            val mode = member.job.allocationMode() ?: continue
            if (readerKey in member.readers) {
                eligible += member.job
                modes += mode
            } else {
                others += member.job
            }
        }
        if (eligible.isEmpty()) return false
        // Per type, the jobs that declare it, in join order. Jobs that don't are owed none.
        val byType = LinkedHashMap<BufferKey.Key, MutableList<Int>>()
        for ((i, job) in eligible.withIndex()) {
            for (type in job.outputTypes().keys) byType.getOrPut(type) { ArrayList() } += i
        }
        var storage: ItemStorageHandle? = null
        var foundAny = false
        for ((type, indices) in byType) {
            // A job reading this block another way is still owed this type: this reader
            // may only take guaranteed copies, the rest may be that job's.
            val greedy = !cautious && others.none { it.requiredLeft(type) > 0L }
            // Demands are read fresh for each type and reader, after what earlier readers
            // handed over this poll.
            val parts = indices.map { eligible[it] }
            val demands = indices.map { i ->
                val job = eligible[i]
                OutputAllocation.Demand(modes[i], job.requiredLeft(type), if (greedy) job.optionalLeft(type) else 0L)
            }
            // Only types some job is still owed or may still take, the headroom rides on those.
            if (demands.none { it.required > 0L || (it.mode == OutputAllocation.Mode.LIVE && it.optional > 0L) }) continue
            val want = OutputAllocation.want(demands, if (greedy) SURPLUS_HEADROOM else 0L)
            if (want <= 0L) continue
            val source = storage ?: reader.getter.getStorage() ?: return foundAny
            storage = source
            val found = extract(source, type, want)
            val total = found.sumOf { it.count.toLong() }
            if (total <= 0L) continue
            foundAny = true
            distribute(found, source, OutputAllocation.allocate(total, demands), parts, demands)
        }
        return foundAny
    }

    private fun extract(storage: ItemStorageHandle, type: BufferKey.Key, want: Long): List<ItemStack> =
        try {
            PlatformServices.storage.extractStacksByPredicate(storage, filterFor(type), want).filter { !it.isEmpty }
        } catch (e: Exception) {
            logger.debug("collector {}: extract failed", key, e)
            emptyList()
        }

    /** Hand the haul out by [plan]: each job's guaranteed share into its buffer, optional
     *  shares and the surplus to network storage. */
    private fun distribute(
        found: List<ItemStack>,
        source: ItemStorageHandle,
        plan: OutputAllocation.Plan,
        parts: List<ProcessingJob>,
        demands: List<OutputAllocation.Demand>,
    ) {
        // Surplus goes through a live job's network when there is one, it has a buffer to
        // fall back on if storage is full.
        val router = parts.indices.firstOrNull { demands[it].mode == OutputAllocation.Mode.LIVE }?.let { parts[it] }
            ?: parts.first()
        val portions = ArrayList<Triple<ProcessingJob, Int, Long>>()
        for ((i, share) in plan.shares.withIndex()) if (share.required > 0L) portions += Triple(parts[i], REQUIRED, share.required)
        for ((i, share) in plan.shares.withIndex()) if (share.optional > 0L) portions += Triple(parts[i], OPTIONAL, share.optional)
        if (plan.surplus > 0L) portions += Triple(router, SURPLUS, plan.surplus)

        var p = 0
        var portionLeft = portions.firstOrNull()?.third ?: 0L
        try {
            for (stack in found) {
                var stackLeft = stack.count.toLong()
                while (stackLeft > 0L && p < portions.size) {
                    val n = minOf(stackLeft, portionLeft)
                    val (job, kind, _) = portions[p]
                    val slice = stack.copyWithCount(n.toInt())
                    when (kind) {
                        REQUIRED -> job.takeRequired(slice, source)
                        OPTIONAL -> job.takeOptional(slice)
                        else -> job.takeSurplus(slice)
                    }
                    stackLeft -= n
                    portionLeft -= n
                    if (portionLeft <= 0L) {
                        p++
                        portionLeft = portions.getOrNull(p)?.third ?: 0L
                    }
                }
            }
        } finally {
            // What each job got is in its buffer now, so its resume record says so now too,
            // not at its own next poll: a save in between would resume it waiting again.
            for (job in parts) job.saveProgress()
        }
    }

    /** Drop drains past their lifetime or whose CPU is gone. */
    private fun expireDrains(now: Long) {
        for (d in drains.filter { now - it.since >= DRAIN_MAX_TICKS || it.router.cpuRemoved }) endDrain(d)
    }

    private fun endDrain(d: Drain) {
        drains.remove(d)
        release(d, d.readers)
    }

    /** Move late copies of each drain's output types into its job's network, until the
     *  block has been quiet for its own pace. Types a waiting job declares are left to
     *  that job. Nothing leaves before storage has shown room for it, and a full network
     *  ends that drain with the tail still in the block. Nothing at all while a resumed
     *  job's grace runs. */
    private fun drain(now: Long) {
        if (drains.isEmpty()) return
        if (OutputCollectors.inGrace(key, now)) {
            // Held, not quiet: the quiet clock starts once the drain may look.
            for (d in drains) d.lastFind = now
            return
        }
        for (d in drains.filter { now - it.lastFind >= quietTicks }) endDrain(d)
        if (drains.isEmpty() || now - lastDrainPoll < DRAIN_POLL_INTERVAL) return
        lastDrainPoll = now
        val claimed = HashSet<BufferKey.Key>()
        for (member in members) claimed += member.job.outputTypes().keys
        for (d in drains.toList()) {
            val keep = try {
                drainOnce(d, now, claimed)
            } catch (e: Exception) {
                logger.warn("collector {}: drain failed", key, e)
                false
            }
            if (!keep) endDrain(d)
        }
    }

    /** One look for [d]. False ends it. */
    private fun drainOnce(d: Drain, now: Long, claimed: Set<BufferKey.Key>): Boolean {
        for (type in d.types.keys) {
            if (type in claimed) continue
            val filter = filterFor(type)
            for (readerKey in d.readers) {
                val budget = DRAIN_MAX_PER_TYPE - (d.taken[type] ?: 0L)
                if (budget <= 0L) break
                val storage = readers[readerKey]?.getter?.getStorage() ?: continue
                val probe = try {
                    PlatformServices.storage.peekStack(storage, filter, null)
                } catch (_: Exception) { null } ?: continue
                val room = d.router.roomInStorage(probe, budget)
                if (room <= 0L) return false
                val stacks = try {
                    PlatformServices.storage.extractStacksByPredicate(storage, filter, room)
                } catch (_: Exception) { emptyList() }
                var refused = false
                for (stack in stacks) {
                    if (stack.isEmpty) continue
                    d.lastFind = now
                    d.taken.merge(type, stack.count.toLong(), Long::plus)
                    // Once storage refuses one stack (the room seen a moment ago is gone),
                    // every stack after it goes back too.
                    val left = if (refused) stack.count else stack.count - d.router.insertIntoNetwork(stack)
                    if (left <= 0) continue
                    refused = true
                    // Back into the block, and only a block that refuses its own output
                    // leaves the rest in the buffer, which the idle CPU drains once storage
                    // has room again.
                    val back = stack.copyWithCount(left)
                    val returned = try {
                        PlatformServices.storage.insertItemStack(storage, back)
                    } catch (_: Exception) { 0 }
                    if (returned < left) d.router.forceIntoBuffer(back.copyWithCount(left - returned))
                }
                if (refused) return false
            }
        }
        return true
    }

    private companion object {
        val logger = LoggerFactory.getLogger("nodeworks-output-collector")
        const val REQUIRED = 0
        const val OPTIONAL = 1
        const val SURPLUS = 2

        /** Only stacks of exactly this variant, so a poison potion never stands in for a
         *  strength potion sharing `minecraft:potion`. */
        fun filterFor(type: BufferKey.Key): (ItemStack) -> Boolean = { stack ->
            BuiltInRegistries.ITEM.getKey(stack.item).toString() == type.itemId &&
                BufferKey.componentsHash(stack) == type.componentsHash
        }
    }
}

/** The collectors of every output block some job waits on, see [OutputCollector]. */
internal object OutputCollectors {
    private val byMachine = HashMap<Any, OutputCollector>()

    /** Per block, until when only guaranteed copies may leave it after a job rebuilt from
     *  a save joined. Kept apart from the collectors so it outlives one that retires, and
     *  expired lazily: an idle block costs nothing. */
    private val graceUntil = HashMap<Any, Long>()

    /** One reader for [job]: [machine] identifies the block it reads, null for a reader
     *  whose block is unknown (it then gets a collector of its own). [source] tells two
     *  readers of one block apart, its face and slot limit. */
    data class Reader(val machine: GlobalPos?, val source: Any, val getter: CardHandle.StorageGetter)

    /** Join [job] to the collector of each block its [readers] read, telling [onJoined]
     *  each one before anything is collected, then take what is already waiting. */
    fun join(
        job: ProcessingJob,
        scheduler: SchedulerImpl,
        readers: List<Reader>,
        resumed: Boolean,
        onJoined: (OutputCollector) -> Unit,
    ) {
        val byKey = LinkedHashMap<Any, MutableList<Pair<Any, CardHandle.StorageGetter>>>()
        val machineOf = HashMap<Any, GlobalPos?>()
        for (r in readers) {
            val key: Any = r.machine ?: Any()
            machineOf[key] = r.machine
            byKey.getOrPut(key) { ArrayList() } += r.source to r.getter
        }
        val now = scheduler.currentTick
        if (resumed) {
            graceUntil.entries.removeIf { it.value <= now }
            for (key in byKey.keys) graceUntil.merge(key, now + RESUME_GRACE_TICKS, ::maxOf)
        }
        val joined = byKey.map { (key, list) ->
            val collector = byMachine.getOrPut(key) {
                OutputCollector(key, scheduler, setOfNotNull(machineOf[key]))
            }
            collector.add(job, list, resumed)
            onJoined(collector)
            collector
        }
        for (c in joined) c.collectNow()
    }

    fun inGrace(key: Any, now: Long): Boolean {
        val until = graceUntil[key] ?: return false
        if (until > now) return true
        graceUntil.remove(key)
        return false
    }

    fun remove(key: Any, collector: OutputCollector) {
        if (byMachine[key] === collector) byMachine.remove(key)
    }

    /** Forget every collector, with the scheduler their drivers ran on. */
    fun clear() {
        byMachine.clear()
        graceUntil.clear()
    }
}
