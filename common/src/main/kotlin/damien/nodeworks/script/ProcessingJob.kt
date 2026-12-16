package damien.nodeworks.script

import damien.nodeworks.block.entity.ProcessingStorageBlockEntity
import damien.nodeworks.block.entity.CraftingCoreBlockEntity
import damien.nodeworks.platform.PlatformServices
import net.minecraft.server.level.ServerLevel
import org.luaj.vm2.*
import org.luaj.vm2.lib.*

/**
 * Represents a processing job context passed as the first argument to handler functions.
 *
 * job:pull(card, ...) joins the [OutputCollector] of each machine the cards read. The
 * collectors take the outputs out and hand this job its share, into the CPU buffer, and
 * the job completes once every guaranteed count is in. Its poll on the scheduler only
 * watches for that, and for its timeout.
 *
 * Items stay in the CPU buffer, the caller (releaseCraftResult / finishCrafting) is
 * responsible for flushing them to network storage and releasing the CPU.
 */
class ProcessingJob(
    private val api: ProcessingStorageBlockEntity.ProcessingApiInfo,
    private val cpu: CraftingCoreBlockEntity,
    private val level: ServerLevel,
    private val scheduler: SchedulerImpl,
    private val pendingResult: CraftingHelper.PendingHandlerJob,
    /** Override of how many output items this invocation should collect before completing.
     *  Defaults to the API's per-batch output count. Parallel (non-serial) APIs pass the
     *  full bulk count here so one handler invocation can wait for the full batch worth.
     *  Each entry pairs a recipe ingredient (carrying the variant identity) with a
     *  Long count, so component-bearing outputs survive the override and tryExtract
     *  can filter storage for the specific variant.
     */
    overrideOutputs: List<Pair<damien.nodeworks.script.RecipeIngredient, Long>>? = null,
    /** ID of the [damien.nodeworks.script.cpu.Operation.Process] this handler invocation is
     *  serving. -1 for non-scheduler callers (legacy / scripted resume). When set, the CPU
     *  records per-op resume info so a world reload can pick up the polls without re-invoking
     *  the handler (which would attempt to re-insert items already in machines). */
    private val opId: Int = -1
) {
    /** One pending output: itemId for the filter, componentsHash for variant
     *  matching, template stack for component-aware buffer insertion, and a
     *  mutable remaining count. */
    private data class OutputState(
        val itemId: String,
        val componentsHash: String,
        val template: net.minecraft.world.item.ItemStack,
        var amount: Long,
    )

    private val declaredOutputs: List<Pair<RecipeIngredient, Long>> =
        overrideOutputs ?: api.outputs.map { it to it.count.toLong() }

    private fun stateOf(ingr: RecipeIngredient, ct: Long) = OutputState(
        itemId = ingr.itemId,
        componentsHash = damien.nodeworks.script.BufferKey.componentsHash(ingr.stack),
        template = ingr.stack.copyWithCount(1),
        amount = ct,
    )

    /** One state per item on one side, two slots of the same item fold into one so
     *  neither is left waiting for what the other collected. */
    private fun merged(optional: Boolean): MutableList<OutputState> {
        val out = LinkedHashMap<damien.nodeworks.script.BufferKey.Key, OutputState>()
        for ((ingr, ct) in declaredOutputs) {
            if (ingr.optional != optional) continue
            val prev = out[ingr.bufferKey()]
            if (prev == null) out[ingr.bufferKey()] = stateOf(ingr, ct) else prev.amount += ct
        }
        return out.values.toMutableList()
    }

    /** Guaranteed outputs still to collect. The job completes when this is empty. */
    private val remaining: MutableList<OutputState> = merged(optional = false)

    /** Outputs the machine only sometimes makes. Taken when present, up to the declared
     *  count, never waited for, and sent to network storage rather than the CPU buffer so
     *  the craft is never held up by luck. */
    private val optional: MutableList<OutputState> = merged(optional = true)

    private val startGeneration = cpu.jobGeneration

    /** When the pending poll times out. */
    private var deadlineTick: Long = Long.MAX_VALUE

    /** The tick the clocks last stood still for an unformed CPU. */
    private var heldAtTick: Long = Long.MIN_VALUE

    /** The recipe's timeout, set when a poll is registered. */
    private var timeoutTicks: Long = 0L

    /** A job that keeps handing over outputs is not stuck: each output it takes starts its
     *  timeout over, so the timeout means ticks without any output. A call that spread many
     *  batches over a machine bank, or sent them all to one machine, is then not cut off
     *  while it is still producing. */
    private fun refreshDeadline() {
        if (isStale || deadlineTick == Long.MAX_VALUE || timeoutTicks <= 0L) return
        val at = scheduler.currentTick + timeoutTicks
        if (at <= deadlineTick) return
        deadlineTick = at
        for (pull in pulls) if (pull.timeoutAt != Long.MAX_VALUE) pull.timeoutAt = at
    }

    /** Pulls registered during the most recent handler invocation. The CPU reads this
     *  to cancel them if the handler failed to move its inputs (see
     *  [damien.nodeworks.script.cpu.CpuOpExecutor.executeProcess] retry path). */
    val invocationPulls: MutableList<SchedulerImpl.PendingJob> = mutableListOf()

    /** Every poll this job registered, invocation or resume, so a hold can move their
     *  deadlines along with [deadlineTick]. */
    private val pulls: MutableList<SchedulerImpl.PendingJob> = mutableListOf()

    /** Dimension of the machines this job pulls from, saved with the resume record so a
     *  reload polls the right world. Set when a pull is registered. */
    private var pullDimension: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>? = null

    /** Slot limit of each pull target, see [CraftingCoreBlockEntity.OpResumeInfo.pullSlots]. */
    private var pullSlots: List<Set<Int>?> = emptyList()

    /** The collectors this job has joined, one per output block it pulls from. */
    private val collectors: MutableList<OutputCollector> = mutableListOf()

    /** Collectors that took a drain from this job when it completed, see [revokeDrains]. */
    private val drainedAt: MutableList<OutputCollector> = mutableListOf()

    /** Polls of this job still on the scheduler. A collector drops a job with none left. */
    private var livePolls = 0
    internal val hasLivePoll: Boolean get() = livePolls > 0

    /** Set once every guaranteed output is in and the completion has run. */
    private var finished = false

    /** Something came in since the resume record was last written. */
    private var progressUnsaved = false

    /** Network of the CPU, looked up once per tick at most, for outputs bound for storage. */
    private var networkCache: damien.nodeworks.network.NetworkSnapshot? = null
    private var networkCacheTick = Long.MIN_VALUE

    /** Called by the CPU at the start of each handler invocation so the pull list
     *  only reflects *this* invocation's registrations (not previous attempts). */
    fun resetInvocationPulls() { invocationPulls.clear() }

    fun toLuaTable(): LuaTable {
        val table = LuaTable()

        // What the set is, so one handler for many sets can tell them apart.
        table.set("name", api.name)
        val inputsTable = LuaTable()
        for ((i, ingr) in api.inputs.withIndex()) {
            val entry = LuaTable()
            entry.set("id", ingr.itemId)
            entry.set("count", ingr.count)
            ingr.tag?.let { entry.set("tag", it) }
            inputsTable.set(i + 1, entry)
        }
        table.set("inputs", inputsTable)

        val outputsTable = LuaTable()
        for ((i, ingr) in api.outputs.withIndex()) {
            val entry = LuaTable()
            entry.set("id", ingr.itemId)
            entry.set("count", ingr.count)
            entry.set("optional", LuaValue.valueOf(ingr.optional))
            outputsTable.set(i + 1, entry)
        }
        table.set("outputs", outputsTable)

        table.set("pull", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                val getters = mutableListOf<CardHandle.StorageGetter>()
                val pullTargets = mutableListOf<Pair<net.minecraft.core.BlockPos, net.minecraft.core.Direction>>()
                val targetSlots = mutableListOf<Set<Int>?>()
                for (i in 2..args.narg()) {
                    val arg = args.arg(i)
                    if (!arg.istable()) throw LuaError("job:pull() expects CardHandle arguments")
                    val ref = arg.get("_getStorage")
                    if (ref is CardHandle.StorageGetter) {
                        getters.add(ref)
                    } else {
                        throw LuaError("job:pull() expects CardHandle arguments from network:get()")
                    }
                    // Capture target coordinates for persistence
                    // The packed position comes as a decimal string: a Lua number (a double)
                    // can't hold every packed BlockPos exactly.
                    val packed = arg.get("_targetPos").takeIf { it.isstring() }?.tojstring()?.toLongOrNull()
                    val faceVal = arg.get("_targetFace")
                    if (packed != null && !faceVal.isnil()) {
                        pullTargets.add(
                            net.minecraft.core.BlockPos.of(packed) to
                                net.minecraft.core.Direction.values()[faceVal.toint()]
                        )
                        targetSlots.add(
                            arg.get("_targetSlots").takeIf { it.isstring() }?.tojstring()
                                ?.split(',')?.mapNotNull { it.toIntOrNull() }?.toSet()
                        )
                    }
                    if (pullDimension == null) {
                        pullDimension = arg.get("_targetDim").takeIf { it.isstring() }?.tojstring()
                            ?.let { net.minecraft.resources.Identifier.tryParse(it) }
                            ?.let { net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, it) }
                    }
                }
                if (getters.isEmpty()) throw LuaError("job:pull() requires at least one card argument")
                pullSlots = if (targetSlots.all { it == null }) emptyList() else targetSlots
                // The cards were checked as the handler got them. From here on read the
                // machines straight from where they are, the way a resumed job does: the
                // card handles look themselves up through the terminal's network, which
                // finds nothing once the terminal's chunk unloads, and that would fail a
                // craft whose CPU and machines are still running.
                val known = pullTargets.size == getters.size && pullDimension != null
                val pollGetters = if (known) targetGetters(level, pullTargets, pullDimension, pullSlots) else getters

                // Join the machines' collectors, which hand over what is already waiting.
                joinCollectors(pollGetters, if (known) pullTargets else emptyList(), pullDimension, pullSlots, resumed = false)
                if (pollOnce()) {
                    pendingResult.complete(true)
                    return LuaValue.TRUE
                }

                // Async, persist pull targets on CPU for resume after restart.
                // Per-op resume (preferred) lets the new scheduler restart polling on the
                // exact op that was in-flight, the legacy global addPendingOp is still called
                // for backwards compat with the legacy resume path.
                cpu.addPendingOp(
                    api.outputs.filter { !it.optional }.map { it.stack.copyWithCount(1) to it.count.toLong() },
                    pullTargets,
                )
                if (opId >= 0) {
                    cpu.setOpResume(opId, resumeInfo(pullTargets))
                }

                val pending = registerPoll("pull:${api.name}", machinesOf(pullTargets, pullDimension ?: level.dimension()))
                invocationPulls.add(pending)

                return LuaValue.NIL
            }
        })

        return table
    }

    private val isStale: Boolean get() = cpu.jobGeneration != startGeneration

    /** A CPU that is not formed, its controller pulled or part of its structure gone,
     *  has no buffer to take outputs into, and pulling them would void them. Everything
     *  stays in the machine and the clocks stand still, so the job carries on unchanged
     *  once the CPU is back. True while holding. */
    private fun holdWhileUnformed(): Boolean {
        if (cpu.isRemoved) {
            // The CPU is broken or unloaded. Its poll must not keep pulling outputs into a
            // buffer nobody will read, so every pull expires next tick and anything it
            // reserved is let go. A reload resumes from the op state saved with the CPU.
            val now = scheduler.currentTick
            deadlineTick = now
            for (pull in pulls) pull.timeoutAt = now
            return true
        }
        if (cpu.isFormed) return false
        // Each pull polls every tick, so the clocks stand still once per tick, not once per pull.
        val now = scheduler.currentTick
        if (heldAtTick == now) return true
        heldAtTick = now
        if (deadlineTick != Long.MAX_VALUE) deadlineTick++
        for (pull in pulls) if (pull.timeoutAt != Long.MAX_VALUE) pull.timeoutAt++
        return true
    }

    /** Keeps [n] of [stack] with the craft. A buffer that is full takes it anyway and
     *  the Core tells the player, since the only alternatives are pushing it back into a
     *  machine or losing it, and neither happens. */
    private fun holdInBuffer(stack: net.minecraft.world.item.ItemStack, n: Long, networkFull: Boolean) {
        if (n <= 0L) return
        if (!cpu.addToBuffer(stack, n)) cpu.addToBufferForced(stack, n, networkFull)
    }

    // =====================================================================
    // Collector side: what the machines' collectors ask of this job
    // =====================================================================

    /** Join the collector of each block [getters] read outputs from. [targets] are what
     *  they read, by index, empty when unknown: such a reader gets a collector of its own.
     *  [resumed] marks a job rebuilt from a save. */
    private fun joinCollectors(
        getters: List<CardHandle.StorageGetter>,
        targets: List<Pair<net.minecraft.core.BlockPos, net.minecraft.core.Direction>>,
        dimension: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>?,
        slots: List<Set<Int>?>,
        resumed: Boolean,
    ) {
        val dim = dimension ?: level.dimension()
        val readers = getters.mapIndexed { i, getter ->
            val target = targets.getOrNull(i)
            if (target == null || targets.size != getters.size) {
                OutputCollectors.Reader(null, getter, getter)
            } else {
                OutputCollectors.Reader(
                    net.minecraft.core.GlobalPos.of(dim, target.first),
                    target.second to slots.getOrNull(i),
                    getter,
                )
            }
        }
        OutputCollectors.join(this, scheduler, readers, resumed) { c ->
            if (collectors.none { it === c }) collectors += c
        }
    }

    /** Leave every collector. A later `job:pull` on the same job joins again. Only a
     *  job that [completed] lets its collectors drain the late copies it leaves behind. */
    fun withdraw(completed: Boolean = false) {
        for (c in collectors) c.leave(this, completed)
        if (completed) drainedAt += collectors
        collectors.clear()
    }

    /** Drop the drains this job left on completing: its handler call was rejected after
     *  `job:pull` already found every output, so it never really ran. */
    fun revokeDrains() {
        for (c in drainedAt) c.revokeDrain(this)
        drainedAt.clear()
    }

    /** How this job takes its share right now, null once it takes nothing more: done,
     *  or its CPU is gone. */
    internal fun allocationMode(): OutputAllocation.Mode? = when {
        finished || cpu.isRemoved -> null
        !cpu.isFormed -> OutputAllocation.Mode.PAUSED
        isStale -> OutputAllocation.Mode.STALE
        else -> OutputAllocation.Mode.LIVE
    }

    internal val cpuRemoved: Boolean get() = cpu.isRemoved

    /** True when [other] runs on the same CPU, so their late copies go to one network. */
    internal fun sameCpu(other: ProcessingJob): Boolean = cpu === other.cpu

    /** Every output type the set declares, guaranteed or optional, with a template. */
    private val declaredTypes: Map<BufferKey.Key, net.minecraft.world.item.ItemStack> by lazy {
        val out = LinkedHashMap<BufferKey.Key, net.minecraft.world.item.ItemStack>()
        for ((ingr, _) in declaredOutputs) out.putIfAbsent(ingr.bufferKey(), ingr.stack.copyWithCount(1))
        out
    }

    internal fun outputTypes(): Map<BufferKey.Key, net.minecraft.world.item.ItemStack> = declaredTypes

    private fun stateFor(list: List<OutputState>, type: BufferKey.Key): OutputState? =
        list.firstOrNull { it.itemId == type.itemId && it.componentsHash == type.componentsHash }

    internal fun requiredLeft(type: BufferKey.Key): Long = stateFor(remaining, type)?.amount?.coerceAtLeast(0L) ?: 0L

    internal fun optionalLeft(type: BufferKey.Key): Long =
        if (isStale) 0L else stateFor(optional, type)?.amount?.coerceAtLeast(0L) ?: 0L

    /** A guaranteed copy for this job. Into the buffer, or for a stale job, whose craft
     *  is gone, into network storage, back into [source] if storage is full, and only into
     *  the buffer if the machine won't take it back either. */
    internal fun takeRequired(stack: net.minecraft.world.item.ItemStack, source: damien.nodeworks.platform.ItemStorageHandle) {
        val n = stack.count.toLong()
        if (n <= 0L) return
        // Allocation never hands a job more than it is owed, but a copy with nowhere to go
        // still goes to storage rather than vanish.
        val state = stateFor(remaining, BufferKey.Key(stack.itemIdString(), BufferKey.componentsHash(stack)))
            ?: return routeOptional(stack)
        state.amount -= n
        progressUnsaved = true
        refreshDeadline()
        if (!isStale) {
            holdInBuffer(stack, n, networkFull = false)
            return
        }
        val left = stack.count - insertIntoNetwork(stack)
        if (left <= 0) return
        val back = stack.copyWithCount(left)
        val returned = try {
            PlatformServices.storage.insertItemStack(source, back)
        } catch (_: Exception) { 0 }
        if (returned < left) forceIntoBuffer(back.copyWithCount(left - returned))
    }

    /** An optional copy this job may take: to network storage, counted against its budget. */
    internal fun takeOptional(stack: net.minecraft.world.item.ItemStack) {
        val n = stack.count.toLong()
        if (n <= 0L) return
        stateFor(optional, BufferKey.Key(stack.itemIdString(), BufferKey.componentsHash(stack)))?.let {
            it.amount -= n
            progressUnsaved = true
            refreshDeadline()
        }
        routeOptional(stack)
    }

    /** Copies past what every job is owed, routed through this job's network. */
    internal fun takeSurplus(stack: net.minecraft.world.item.ItemStack) = routeOptional(stack)

    internal fun insertIntoNetwork(stack: net.minecraft.world.item.ItemStack): Int =
        NetworkStorageHelper.insertItemStack(level, network(), stack, null)

    internal fun forceIntoBuffer(stack: net.minecraft.world.item.ItemStack) {
        if (!stack.isEmpty) cpu.addToBufferForced(stack, stack.count.toLong(), true)
    }

    private fun network(): damien.nodeworks.network.NetworkSnapshot {
        val now = scheduler.currentTick
        networkCache?.takeIf { networkCacheTick == now }?.let { return it }
        return damien.nodeworks.network.NetworkDiscovery.discoverNetwork(level, cpu.blockPos).also {
            networkCache = it
            networkCacheTick = now
        }
    }

    private fun net.minecraft.world.item.ItemStack.itemIdString(): String =
        net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item).toString()

    // =====================================================================
    // Completion
    // =====================================================================

    /** One poll of this job: true once every guaranteed output is in. The collectors do
     *  the taking, this only finishes the job, and keeps the clocks still while the CPU
     *  is unformed. */
    private fun pollOnce(): Boolean {
        if (finished) return true
        if (holdWhileUnformed()) return false
        remaining.removeAll { it.amount <= 0L }
        val stale = isStale
        if (remaining.isEmpty()) {
            finished = true
            // A stale job's craft is gone, its tail is not waited on.
            withdraw(completed = !stale)
            // A stale job's op id may belong to a newer plan by now (ids restart each
            // plan), so its records are not this job's to clear.
            if (!stale) {
                cpu.completePendingOp()
                cpu.clearOpResume(opId)
            }
            return true
        }
        saveProgress()
        return false
    }

    /** Keep the resume record on what is still owed, so a save mid-stream resumes right.
     *  Called by a collector right after it hands this job anything. */
    internal fun saveProgress() {
        if (!progressUnsaved) return
        progressUnsaved = false
        if (finished || isStale || opId < 0) return
        cpu.opResumeInfo[opId]?.let { existing ->
            cpu.setOpResume(opId, resumeInfo(existing.pullTargets, existing.dimension, existing.pullSlots).copy(heldHandler = existing.heldHandler))
        }
    }

    /** Put a poll for this job on the scheduler: it finishes the job once the collectors
     *  have handed over every guaranteed output, or times out. */
    private fun registerPoll(label: String, machines: Set<net.minecraft.core.GlobalPos>): SchedulerImpl.PendingJob {
        timeoutTicks = if (api.timeout > 0) api.timeout.toLong() else 6000L
        deadlineTick = scheduler.currentTick + timeoutTicks
        val pending = SchedulerImpl.PendingJob(
            pollFn = { pollOnce() },
            timeoutAt = scheduler.currentTick + timeoutTicks,
            onComplete = { success ->
                livePolls--
                // Timed out or failed: stop taking outputs, the collectors move on.
                if (!success) withdraw()
                pendingResult.complete(success)
            },
            label = label,
            machines = machines,
        )
        scheduler.addPendingJob(pending)
        pulls.add(pending)
        livePolls++
        return pending
    }

    /** What a reload needs to carry this job on: every output still outstanding. The
     *  per-operation counts are still written for saves read by older versions. */
    private fun resumeInfo(
        pullTargets: List<Pair<net.minecraft.core.BlockPos, net.minecraft.core.Direction>>,
        dimension: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>? = pullDimension,
        slots: List<Set<Int>?> = pullSlots,
    ): CraftingCoreBlockEntity.OpResumeInfo {
        fun perOp(state: OutputState, opt: Boolean): Int = declaredOutputs
            .filter { it.first.optional == opt && it.first.itemId == state.itemId && it.first.componentsHash == state.componentsHash }
            .sumOf { it.first.count.toLong() }
            .coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val owed = remaining.filter { it.amount > 0L }
        return CraftingCoreBlockEntity.OpResumeInfo(
            processingApiName = api.name,
            outputs = owed.map { it.template.copyWithCount(1) to it.amount },
            pullTargets = pullTargets,
            outputsPerOp = owed.map { perOp(it, false) },
            optionals = optional.filter { it.amount > 0L }.map {
                CraftingCoreBlockEntity.ResumeOutput(it.template.copyWithCount(1), it.amount, perOp(it, true))
            },
            dimension = dimension,
            pullSlots = slots,
        )
    }

    /** How many of [stack]'s kind the network's Storage Cards would take right now, up to
     *  [limit]. Asks card by card, skipping cards whose rules refuse the item as the real
     *  insert would, and stops once [limit] is reached. Shared storage behind several
     *  cards is asked once. */
    internal fun roomInStorage(stack: net.minecraft.world.item.ItemStack, limit: Long): Long {
        val snapshot = network()
        var room = 0L
        val registries = level.registryAccess()
        val seen = HashSet<net.minecraft.core.BlockPos>()
        for (card in NetworkTransfer.destinationCards(snapshot, damien.nodeworks.network.ChannelFilter.All)) {
            if (room >= limit) break
            val cap = card.capability as? damien.nodeworks.card.StorageSideCapability ?: continue
            if (!seen.add(cap.adjacentPos)) continue
            if (!cap.acceptsItem(stack, registries)) continue
            val dest = NetworkStorageHelper.getStorage(level, card) ?: continue
            val ask = minOf(limit - room, stack.maxStackSize.toLong()).toInt()
            room += try {
                PlatformServices.storage.simulateInsertStack(dest, stack.copyWithCount(ask))
            } catch (_: Exception) { 0L }
        }
        return minOf(room, limit)
    }

    /** Send an optional output to network storage. What storage won't take stays with
     *  the craft in the buffer, over capacity if it must, until the player frees space.
     *  Never back into the machine, never dropped. */
    private fun routeOptional(stack: net.minecraft.world.item.ItemStack) {
        val left = stack.count - insertIntoNetwork(stack)
        if (left <= 0) return
        holdInBuffer(stack.copyWithCount(left), left.toLong(), networkFull = true)
    }

    private fun machinesOf(
        targets: List<Pair<net.minecraft.core.BlockPos, net.minecraft.core.Direction>>,
        dimension: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>,
    ): Set<net.minecraft.core.GlobalPos> =
        targets.map { net.minecraft.core.GlobalPos.of(dimension, it.first) }.toSet()

    /**
     * Public entry for resume / block-handler polling, bypasses the Lua API.
     *
     * Non-empty [pullTargets] (the block-handler path) persists the same
     * `addPendingOp` + `setOpResume` resume state the Lua `job:pull` path
     * records, so a reload mid-process restarts the poll instead of
     * re-invoking the handler against an already-drained buffer. The resume
     * path passes none: its [opResumeInfo] entry already exists on disk.
     * [dimension] is the world [pullTargets] are in.
     */
    fun startPoll(
        getters: List<CardHandle.StorageGetter>,
        pullTargets: List<Pair<net.minecraft.core.BlockPos, net.minecraft.core.Direction>> = emptyList(),
        dimension: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>? = null,
        /** The machines this poll waits on, for busy checks. Defaults to [pullTargets]; the
         *  resume path passes its saved targets here while leaving [pullTargets] empty. */
        machines: Set<net.minecraft.core.GlobalPos> = machinesOf(pullTargets, dimension ?: level.dimension()),
        /** What [getters] read, by index, so the job joins those machines' collectors.
         *  Defaults to [pullTargets]; the resume path passes its saved targets. */
        readTargets: List<Pair<net.minecraft.core.BlockPos, net.minecraft.core.Direction>> = pullTargets,
        /** Slot limit of each of [readTargets], by index. */
        readSlots: List<Set<Int>?> = emptyList(),
    ) {
        pullDimension = dimension
        pullSlots = emptyList()
        // No targets to persist means the resume path: the record is on disk already.
        joinCollectors(getters, readTargets, dimension, readSlots, resumed = pullTargets.isEmpty())
        if (pollOnce()) {
            pendingResult.complete(true)
            return
        }
        if (pullTargets.isNotEmpty()) {
            cpu.addPendingOp(
                api.outputs.filter { !it.optional }.map { it.stack.copyWithCount(1) to it.count.toLong() },
                pullTargets,
            )
            if (opId >= 0) {
                cpu.setOpResume(opId, resumeInfo(pullTargets))
            }
        }
        registerPoll("resume:${api.name}", machines)
    }

    companion object {
        /** Readers for the machines a job pulls from, looked up by where they are rather than
         *  through a card handle, so they keep working whether or not the terminal that ran
         *  the handler is loaded. [slots] limits a target to some slots by index, null or
         *  missing for the whole inventory. A dimension that is gone reads as nothing. */
        fun targetGetters(
            level: ServerLevel,
            targets: List<Pair<net.minecraft.core.BlockPos, net.minecraft.core.Direction>>,
            dimension: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>?,
            slots: List<Set<Int>?>,
        ): List<CardHandle.StorageGetter> = targets.mapIndexed { i, (pos, face) ->
            val limit = slots.getOrNull(i)
            CardHandle.StorageGetter {
                val targetLevel = if (dimension == null) level else level.server.getLevel(dimension)
                when {
                    targetLevel == null -> null
                    limit != null -> PlatformServices.storage.getSlottedStorage(targetLevel, pos, face)?.filteredBySlots(limit)
                    else -> PlatformServices.storage.getItemStorage(targetLevel, pos, face)
                }
            }
        }
    }
}
