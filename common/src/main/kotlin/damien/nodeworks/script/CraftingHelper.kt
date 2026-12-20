package damien.nodeworks.script

import damien.nodeworks.block.entity.CraftingCoreBlockEntity
import damien.nodeworks.network.NetworkSnapshot
import damien.nodeworks.script.cpu.CpuFeasibility
import damien.nodeworks.script.cpu.CpuSelection
import damien.nodeworks.script.cpu.CraftPlan
import damien.nodeworks.script.cpu.CraftPlanner
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import org.luaj.vm2.LuaFunction
import org.slf4j.LoggerFactory

/**
 * Entry point for `network:craft()` and the Inventory Terminal's craft button.
 *
 * Post-Phase-2: this class now PLANS a craft and submits it to a CPU's [CraftScheduler].
 * The scheduler drives the whole craft (pulling, processing, executing, delivering) via
 * [damien.nodeworks.script.cpu.CpuOpExecutor]. There is no recursion, [CraftPlanner]
 * walks the [CraftTreeBuilder] result iteratively.
 *
 * Callers still use the `CraftResult + currentPendingJob` protocol:
 *   - Returns a [CraftResult] with a [PendingHandlerJob] on successful submission.
 *     The caller registers `pending.onCompleteCallback` to react to completion.
 *   - Returns null with [lastFailReason] set on failure (no feasible CPU, missing
 *     ingredients, etc.). Callers check `result == null && currentPendingJob == null`.
 */
object CraftingHelper {

    private val logger = LoggerFactory.getLogger("nodeworks-crafting")

    /** Serial-handler coordination: some processing APIs forbid parallel invocations. */
    private val activeSerialJobs = mutableSetOf<String>()
    val activeSerialJobsView: Set<String> get() = activeSerialJobs
    fun addActiveSerialJob(name: String) { activeSerialJobs.add(name) }
    fun removeActiveSerialJob(name: String) { activeSerialJobs.remove(name) }
    /** Frees every serial gate. On server stop the polls that would have freed them are
     *  dropped without a callback, so a gate would stay shut into the next world. */
    fun clearActiveSerialJobs() { activeSerialJobs.clear() }

    data class CraftResult(
        val outputItemId: String,
        val outputName: String,
        val count: Int,
        val cpu: CraftingCoreBlockEntity? = null,
        val level: ServerLevel? = null,
        val snapshot: NetworkSnapshot? = null,
        val cache: NetworkInventoryCache? = null,
        val pendingJob: PendingHandlerJob? = null
    )

    /**
     * Flush whatever's in the CPU buffer to network storage, dropping any overflow
     * in-world at the CPU's position so items aren't silently destroyed when storage
     * is full. Used both as the auto-store path for `network:craft` (with the new
     * [craft]-with-`omitDeliver` flow) and as a defensive cleanup for legacy callers
     * whose plans already ran a Deliver op (those find an empty buffer and skip).
     *
     * Drops surface through the CPU's own [CraftingCoreBlockEntity.lastFailureReason]
     * so the CPU GUI shows the red error banner, the same channel `Deliver` op
     * failures already use. The submitter (if known) gets a chat notification too,
     * matching the standard plan-failure flow.
     */
    fun releaseCraftResult(result: CraftResult, submitterUuid: java.util.UUID? = null) {
        val cpu = result.cpu ?: return
        val level = result.level ?: return
        val snapshot = result.snapshot ?: return
        val droppedTotals = mutableMapOf<String, Long>()
        if (cpu.bufferUsed > 0L) {
            // Component-aware flush so component-bearing variants (potions
            // mid-craft, custom-named items) survive the trip back to storage.
            // The legacy clearBuffer() flattened to itemId+count, turning
            // every variant into a bare ItemStack on the way out.
            val leftovers = cpu.clearBufferComponentAware()
            for ((key, entry) in leftovers) {
                val template = entry.template
                val maxStack = template.item.getDefaultMaxStackSize().toLong()
                var remaining = entry.count
                while (remaining > 0L) {
                    val batchSize = minOf(remaining, maxStack).toInt()
                    val stack = template.copyWithCount(batchSize)
                    val inserted = NetworkStorageHelper.insertItemStack(level, snapshot, stack, result.cache)
                    if (inserted < batchSize) {
                        // Storage refused (full or partially full), drop the shortfall
                        // in-world at the CPU so items survive instead of being lost.
                        val dropCount = batchSize - inserted
                        val dropStack = template.copyWithCount(dropCount)
                        net.minecraft.world.Containers.dropItemStack(
                            level,
                            cpu.blockPos.x + 0.5,
                            cpu.blockPos.y + 1.0,
                            cpu.blockPos.z + 0.5,
                            dropStack
                        )
                        droppedTotals.merge(key.itemId, dropCount.toLong(), Long::plus)
                        logger.warn(
                            "releaseCraftResult: storage refused {} x{}, dropped at CPU {}",
                            key.itemId, dropCount, cpu.blockPos
                        )
                    }
                    remaining -= batchSize.toLong()
                }
            }
        }
        if (droppedTotals.isNotEmpty()) {
            val summary = droppedTotals.entries.joinToString(", ") { (id, count) ->
                "$count × ${id.substringAfter(':').replace('_', ' ')}"
            }
            cpu.lastFailureReason = "Network storage full, dropped $summary at the CPU"
            // Mirror the chat-notify path used by Deliver-op failures (see
            // [damien.nodeworks.script.cpu.CpuOpExecutor.onPlanFailed]) so the player
            // who submitted the craft sees the error even if their CPU GUI is closed.
            if (submitterUuid != null) {
                val player = level.server.playerList.getPlayer(submitterUuid)
                player?.sendSystemMessage(
                    net.minecraft.network.chat.Component.literal(
                        "[Crafting CPU] ${cpu.lastFailureReason}"
                    ).withStyle(net.minecraft.ChatFormatting.RED)
                )
            }
        }
        if (cpu.isCrafting) {
            cpu.clearAllCraftState()
            cpu.setCrafting(false)
        }
    }

    /** After a [craft] that failed with [ALL_CPUS_BUSY]: the CPUs that could fit it but
     *  were busy. Empty otherwise. */
    var lastBusyFittingCpus: List<BlockPos> = emptyList()
        private set

    /** Whether any CPU at [positions] that is still on [snapshot]'s network is formed and
     *  idle. Cheap, builds no craft tree. Positions off the network or in unloaded chunks
     *  don't count, and are never looked up, since that would load their chunk. */
    fun anyIdle(level: ServerLevel, snapshot: NetworkSnapshot, positions: List<BlockPos>): Boolean {
        val onNetwork = snapshot.cpus.mapTo(HashSet()) { it.pos }
        return positions.any { pos ->
            if (pos !in onNetwork || !level.isLoaded(pos)) return@any false
            val cpu = level.getBlockEntity(pos) as? CraftingCoreBlockEntity
            cpu != null && cpu.isFormed && cpu.scheduler.isIdle && !cpu.isCrafting
        }
    }

    /** Last-craft error reason, player-facing. */
    var lastFailReason: String? = null
        private set

    /** Set when [craft] submits an async craft to the scheduler. Callers await its completion. */
    var currentPendingJob: PendingHandlerJob? = null

    /** The plan [craft] last submitted, the instance the CPU runs, so a caller can register
     *  listeners on it. Cleared with [currentPendingJob]. */
    var currentPlan: damien.nodeworks.script.cpu.CraftPlan? = null

    /** Source description for the last resolved processing handler. Retained for trace-log compat. */
    var lastHandlerSource: String? = null

    /** Bridges between the scheduler's completion listener and the caller's async-wait protocol. */
    class PendingHandlerJob {
        @Volatile var isComplete = false
            private set
        @Volatile var success = false
            private set
        var onCompleteCallback: ((Boolean) -> Unit)? = null

        fun complete(succeeded: Boolean) {
            success = succeeded
            isComplete = true
            onCompleteCallback?.invoke(succeeded)
        }
    }

    // =====================================================================
    // Craft entry point, plan + submit to a CPU's scheduler
    // =====================================================================

    /**
     * Plan a craft and submit it to a feasible CPU's scheduler.
     *
     * Most parameters are retained for API compatibility but are no longer used by the
     * scheduler-based path (handlers come from the network scan, no recursion means no
     * depth tracking needed).
     *
     * Returns a [CraftResult] carrying a [PendingHandlerJob] on success. The caller
     * should register `pending.onCompleteCallback` to react when the plan finishes.
     * Returns null with [lastFailReason] set on failure.
     */
    fun craft(
        identifier: String,
        count: Int,
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        depth: Int = 0,
        cache: NetworkInventoryCache? = null,
        cpuPos: BlockPos? = null,
        processingHandlers: Map<String, LuaFunction>? = null,
        callerScheduler: SchedulerImpl? = null,
        traceLog: ((String) -> Unit)? = null,
        submitterUuid: java.util.UUID? = null,
        omitDeliver: Boolean = false,
        /** Component patch of the top-level requested variant. Empty for
         *  plain crafts. Threaded down to [CraftTreeBuilder.buildCraftTree]
         *  so recipe lookup disambiguates same-itemId recipes by component. */
        componentsPatch: net.minecraft.core.component.DataComponentPatch = net.minecraft.core.component.DataComponentPatch.EMPTY,
        /** Channel filter for the trailing Deliver op only, intermediate Delivers
         *  always use [ChannelFilter.All]. Default [ChannelFilter.All] preserves
         *  existing routing for Inventory Terminal / Lua callers. */
        outputChannel: damien.nodeworks.network.ChannelFilter = damien.nodeworks.network.ChannelFilter.All,
        /** The block submitting this craft, recorded on the plan. See [CraftPlan.requester]. */
        requesterPos: BlockPos? = null,
    ): CraftResult? {
        lastFailReason = null
        lastBusyFittingCpus = emptyList()
        currentPendingJob = null
        currentPlan = null

        if (count <= 0) {
            lastFailReason = "Craft count must be positive"
            return null
        }

        // 1. Build the craft tree (iterative via CraftTreeBuilder, not recursive here).
        //    Passes the requested variant's component patch so the recipe
        //    lookup disambiguates same-itemId recipes correctly.
        val tree = CraftTreeBuilder.buildCraftTree(
            identifier, count, level, snapshot, componentsPatch = componentsPatch,
        )

        // 2. Select a CPU, explicit [cpuPos] for legacy resume paths, otherwise find
        //    any CPU on the network that can fit the craft (feasibility-aware).
        val cpu: CraftingCoreBlockEntity = if (cpuPos != null) {
            val entity = level.getBlockEntity(cpuPos) as? CraftingCoreBlockEntity
            if (entity == null) {
                lastFailReason = "No Crafting CPU at $cpuPos"
                return null
            }
            if (!entity.isFormed) {
                val driver = entity.drivenBy
                lastFailReason = if (driver != null) "Crafting CPU at $cpuPos is on standby, the Core at $driver drives its structure"
                    else "Crafting CPU at $cpuPos is not formed"
                return null
            }
            // Feasibility still enforced on the explicit CPU
            val feasibility = CpuFeasibility.check(tree, entity)
            if (!feasibility.ok) {
                lastFailReason = feasibility.reason
                return null
            }
            entity
        } else {
            selectFeasibleCpu(level, snapshot, tree) ?: return null
        }

        // 3. Plan the craft against the selected CPU.
        val planResult = CraftPlanner.plan(tree, omitDeliver = omitDeliver, outputChannel = outputChannel)
        val plan = planResult.plan ?: run {
            lastFailReason = planResult.message ?: "Could not plan craft"
            return null
        }

        traceLog?.invoke(
            "[craft] Planned '$identifier' × $count: ${plan.ops.size} operations on CPU at ${cpu.blockPos}"
        )

        // 4. Save the tree snapshot for the diagnostic GUI, then submit to the scheduler.
        cpu.craftTreeSnapshot = tree
        val pending = PendingHandlerJob()
        var planWithSubmitter = plan
        if (submitterUuid != null) planWithSubmitter = planWithSubmitter.copy(submitterUuid = submitterUuid)
        if (requesterPos != null) planWithSubmitter = planWithSubmitter.copy(requester = requesterPos)
        cpu.submitCraft(planWithSubmitter, level.gameTime) { success ->
            pending.complete(success)
        }
        currentPendingJob = pending
        currentPlan = planWithSubmitter

        return CraftResult(
            outputItemId = identifier,
            outputName = tree.itemName,
            count = tree.count,
            cpu = cpu,
            level = level,
            snapshot = snapshot,
            cache = cache,
            pendingJob = pending
        )
    }

    /** Message [selectFeasibleCpu] gives when every CPU that fits the craft is busy. */
    const val ALL_CPUS_BUSY = CpuSelection.ALL_BUSY

    /** Whether a craft on [snapshot]'s network could start right now, whatever its tree. */
    enum class CpuAvailability { IDLE, ALL_BUSY, NONE_FORMED }

    /** Cheap check before planning: it reads each CPU's live scheduler state and builds
     *  no craft tree. Callers that retry on their own (the stocker) use it to skip
     *  planning a craft that can't start anyway. CPUs in unloaded chunks don't count. */
    fun cpuAvailability(level: ServerLevel, snapshot: NetworkSnapshot): CpuAvailability {
        var anyFormed = false
        for (cpuSnap in snapshot.cpus) {
            if (!level.isLoaded(cpuSnap.pos)) continue
            val cpu = level.getBlockEntity(cpuSnap.pos) as? CraftingCoreBlockEntity ?: continue
            if (!cpu.isFormed) continue
            anyFormed = true
            if (cpu.scheduler.isIdle && !cpu.isCrafting) return CpuAvailability.IDLE
        }
        return if (anyFormed) CpuAvailability.ALL_BUSY else CpuAvailability.NONE_FORMED
    }

    /** Message for [CpuAvailability.NONE_FORMED]. */
    fun noFormedCpuReason(snapshot: NetworkSnapshot): String =
        if (snapshot.cpus.isEmpty()) "No Crafting CPU on the network."
        else "No formed Crafting CPU on the network. A CPU needs at least one Buffer block."

    // =====================================================================
    // CPU selection, feasibility-aware across the entire network
    // =====================================================================

    /**
     * Return the CPU [CpuSelection.select] picks among the network's formed CPUs: the
     * smallest buffer that fits the craft and is free right now, the fastest among
     * equal buffers. All values are read live from the block entities, the snapshot's
     * capacity and `isBusy` flag may be stale.
     *
     * If no CPU qualifies, sets [lastFailReason] with the best available diagnostic and
     * returns null.
     */
    private fun selectFeasibleCpu(
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        tree: CraftTreeBuilder.CraftTreeNode
    ): CraftingCoreBlockEntity? {
        val cpuSnaps = snapshot.cpus
        if (cpuSnaps.isEmpty()) {
            lastFailReason = "No Crafting CPU on the network."
            return null
        }

        // A CPU in an unloaded chunk is never looked up, that would load its chunk.
        val candidates = cpuSnaps
            .filter { level.isLoaded(it.pos) }
            .mapNotNull { level.getBlockEntity(it.pos) as? CraftingCoreBlockEntity }
            .filter { it.isFormed }
            .map { cpu ->
                CpuSelection.Candidate(
                    cpu = cpu,
                    stats = CpuSelection.Stats(cpu.bufferCapacity, cpu.throttle, cpu.scheduler.threadCount, cpu.blockPos.asLong()),
                    typesCapacity = cpu.bufferTypesCapacity,
                    countUsed = cpu.bufferUsed,
                    typesUsed = cpu.bufferTypesUsed,
                    // A scripted craft waiting for its callback leaves the scheduler idle
                    // but still owns the buffer, `isCrafting` stays set until it is done.
                    accepting = cpu.scheduler.isIdle && !cpu.isCrafting,
                    ticking = level.shouldTickBlocksAt(cpu.blockPos),
                )
            }

        // The tree is the same for every CPU, walk it once and compare per CPU.
        val analysis = CpuFeasibility.analyze(tree)
        return when (val outcome = CpuSelection.select(candidates) { count, types -> CpuFeasibility.check(analysis, count, types) }) {
            is CpuSelection.Outcome.Chosen -> outcome.cpu
            is CpuSelection.Outcome.Rejected -> {
                lastFailReason = outcome.reason
                if (outcome.reason == ALL_CPUS_BUSY) lastBusyFittingCpus = outcome.busyFitting.map { it.blockPos }
                null
            }
        }
    }
}
