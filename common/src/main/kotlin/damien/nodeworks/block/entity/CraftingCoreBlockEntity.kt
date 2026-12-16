package damien.nodeworks.block.entity

import damien.nodeworks.network.Connectable
import damien.nodeworks.network.NodeConnectionHelper
import damien.nodeworks.registry.ModBlockEntities
import damien.nodeworks.platform.PlatformServices
import damien.nodeworks.script.cpu.BufferState
import damien.nodeworks.script.cpu.CoolantRating
import damien.nodeworks.script.cpu.CpuOpExecutor
import damien.nodeworks.script.cpu.CpuRules
import damien.nodeworks.script.cpu.CraftPlan
import damien.nodeworks.script.cpu.CraftScheduler
import net.minecraft.core.BlockPos
import net.minecraft.core.HolderLookup
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.storage.ValueInput
import net.minecraft.world.level.storage.ValueOutput
import damien.nodeworks.compat.getBlockPosList
import damien.nodeworks.compat.getIntOrNull
import damien.nodeworks.compat.getLongOrNull
import damien.nodeworks.compat.getStringOrNull
import damien.nodeworks.compat.putBlockPosList
import java.util.UUID

/**
 * Crafting Core, the brain of a multiblock Crafting CPU.
 *
 * Discovers CPU components (Buffer, Co-Processor, Substrate, Stabilizer) via free-form
 * adjacency BFS. Holds the buffer (both count and unique-types limits, Long-safe) and
 * drives craft execution.
 *
 * See docs/design/crafting-cpu.md for design rationale, [CpuRules] for tunables.
 */
class CraftingCoreBlockEntity(
    pos: BlockPos,
    state: BlockState
) : BlockEntity(ModBlockEntities.CRAFTING_CORE, pos, state), Connectable {

    private val connections = LinkedHashSet<BlockPos>()
    override var blockDestroyed: Boolean = false
    override var networkId: UUID? = null
        set(value) {
            val changed = field != value
            field = value
            // The CPU's emissive "active" block models are gated on the formed
            //  blockstate, and formed now requires a network membership, so when
            //  the network connection is wired/unwired, every cluster component
            //  needs its blockstate re-pushed. recalculateCapacity() walks the
            //  cluster and calls setBlock only where the desired state differs,
            //  so this is cheap when nothing changed.
            // Deferred to the tick so the scan's network walk runs after propagation
            // has finished assigning ids, never in the middle of it.
            if (changed && level != null && !level!!.isClientSide) {
                requestRecalculate()
            }
        }

    // =====================================================================
    // Buffer (dual-axis: count + unique types, Long-safe item counts)
    // =====================================================================

    /**
     * The CPU's in-flight item buffer. Encapsulates both count and types limits,
     * handles Long arithmetic, and owns its own NBT format. See [BufferState].
     */
    val bufferState = BufferState()

    // =====================================================================
    // Scheduler, per-CPU operation scheduler
    // =====================================================================

    /** Executor that translates [Operation]s into real side effects on this CPU. */
    private val opExecutor: CpuOpExecutor = CpuOpExecutor(this)

    /** The scheduler that drives all in-flight crafts for this CPU.
     *  Currently single-threaded, Co-Processor blocks will add threads. */
    val scheduler: CraftScheduler = CraftScheduler(threadCount = 1, executor = opExecutor)

    companion object {
        /** How often an idle CPU tries to move leftover buffer contents to storage. */
        private const val IDLE_DRAIN_TICKS = 20L
        private var pushDepth = 0

        /** True while a Core writes formed and overheat blockstates into its structure.
         *  Those writes fire neighbor updates on every component, and a component hook
         *  must not answer them with another structure scan: the layout did not change,
         *  only its lights did. With two Cores on one structure that answer fed itself
         *  until the server crawled. */
        val pushingStates: Boolean get() = pushDepth > 0
    }

    /** The other Core that drives the structure this Core is part of, null when this
     *  Core drives it (or stands alone). A driven Core stays unformed and idle. */
    var drivenBy: BlockPos? = null
        private set

    /** Persisted so the Core that formed a structure first keeps it across reloads. */
    private var claimsStructure: Boolean = false

    /** Set by block hooks, consumed by [serverTick]. Every neighbor update of a placement
     *  asks for a rescan, so one tick's worth of requests collapses into one scan. */
    @Transient
    private var recalcRequested: Boolean = false

    /** Rescan the structure on the next server tick. Hooks call this rather than
     *  [recalculateCapacity] so a single block change costs one scan, not one per
     *  notified neighbor, and so a block being destroyed is gone by the time we look. */
    fun requestRecalculate() {
        recalcRequested = true
    }

    /** Number of Co-Processor blocks discovered in the last multiblock scan. */
    var coProcessorCount: Int = 0
        private set

    /** Heat generated by Buffer (tier-scaled) + Co-Processor blocks in the multiblock. */
    var heatGenerated: Int = 0
        private set

    /** Cooling provided by Stabilizer blocks in the multiblock. */
    var heatCooled: Int = 0
        private set

    /** Current throttle multiplier, heatPenalty × substrateBonus. Fed to [CpuRules.opCost]
     *  by the [damien.nodeworks.script.cpu.CpuOpExecutor] every op. Recalculated whenever
     *  the multiblock changes. Range ≈ [THROTTLE_FLOOR, COOLING_BONUS_CAP]. */
    var throttle: Float = 1.0f
        private set

    /** Tree node IDs (from [damien.nodeworks.script.CraftTreeBuilder.CraftTreeNode.nodeId])
     *  whose op is currently being worked on right now. Live view, recomputed from the
     *  scheduler/executor state every read. */
    val activeNodeIds: Set<Int>
        get() {
            val plan = scheduler.currentPlan ?: return emptySet()
            val active = opExecutor.activeProcessOpIds
            if (active.isEmpty()) return emptySet()
            val out = HashSet<Int>(active.size)
            for (op in plan.ops) if (op.id in active && op.outputNodeId >= 0) out += op.outputNodeId
            return out
        }

    /** Tree node IDs whose op has fully completed. */
    val completedNodeIds: Set<Int>
        get() {
            val plan = scheduler.currentPlan ?: return emptySet()
            val done = scheduler.completedOpIds
            if (done.isEmpty()) return emptySet()
            val out = HashSet<Int>(done.size)
            for (op in plan.ops) if (op.id in done && op.outputNodeId >= 0) out += op.outputNodeId
            return out
        }

    /**
     * Submit a planned craft to this CPU's scheduler. Runs immediately if a thread
     * is idle, otherwise queues. [onComplete] fires exactly once when the plan
     * reaches DONE (true) or FAILED (false). Safe to call from any server-side context.
     */
    /** Told the running total of root items delivered ahead of the plan's end. */
    fun registerProgressListener(plan: CraftPlan, onProgress: (Long) -> Unit) {
        opExecutor.registerProgressListener(plan, onProgress)
    }

    fun submitCraft(plan: CraftPlan, currentTick: Long, onComplete: ((Boolean) -> Unit)? = null) {
        // Stale per-op state is wiped by [clearOpState] when the plan actually starts, so a
        // plan queued behind a running one never touches the running plan's state.
        onComplete?.let { opExecutor.registerCompletionListener(plan, it) }
        scheduler.submit(plan, currentTick)
        setCrafting(true, plan.rootItemId.substringAfter(':').replace('_', ' '))
        setOriginalCraft(plan.rootItemId, plan.rootCount)
    }

    /** Set on first tick so we run [recalculateCapacity] exactly once after BE load, the
     *  multiblock scan can only succeed once adjacent chunks are loaded and their BEs exist,
     *  which isn't guaranteed during [loadAdditional] but is by the time the ticker runs. */
    @Transient
    private var capacityInitialized: Boolean = false

    /** Per-tick entry point, called by the block's BlockEntityTicker. */
    fun serverTick(level: ServerLevel) {
        if (!capacityInitialized) {
            capacityInitialized = true
            recalcRequested = false
            recalculateCapacity()
            rebuildResumedQueueEntries()
        } else if (recalcRequested) {
            recalcRequested = false
            recalculateCapacity()
        }
        scheduler.tick(level.gameTime)
        if (level.gameTime % IDLE_DRAIN_TICKS == 0L) drainIdleBuffer(level)
    }

    /** Items in the buffer with no plan left to deliver them, a job's over-capacity holds
     *  after its plan ended, a sweep that lost its room, go to network storage once a
     *  second while the CPU is idle, so nothing sits in an idle buffer longer than storage
     *  is full. A plan running or queued, a resumed one included, and a scripted craft
     *  waiting for its callback still own their buffer and are left alone. */
    private fun drainIdleBuffer(level: ServerLevel) {
        if (isCrafting || !scheduler.isIdle || scheduler.queuedPlans.isNotEmpty() || drivenBy != null) return
        if (bufferState.count <= 0L) return
        val snap = damien.nodeworks.network.NetworkDiscovery.discoverNetwork(level, worldPosition)
        var moved = false
        for ((key, entry) in bufferState.contents()) {
            var left = entry.count
            while (left > 0L) {
                val n = minOf(left, entry.template.maxStackSize.toLong()).toInt()
                val inserted = damien.nodeworks.script.NetworkStorageHelper.insertItemStack(level, snap, entry.template.copyWithCount(n), null)
                if (inserted <= 0) break
                removeFromBuffer(key, inserted.toLong())
                left -= inserted
                moved = true
            }
        }
        if (!moved) return
        if (bufferState.count <= 0L && lastFailureReason.startsWith("Buffer over capacity")) lastFailureReason = ""
        setChanged()
    }

    /** Re-register terminal craft-queue rows for plans restored from NBT.
     *  The queue and completion listeners are memory only, so a resumed
     *  craft would otherwise run headless. Scripted crafts (omitDeliver)
     *  never had a row, the executor's flush fallback covers them. A
     *  matching pending row (chunk reloaded mid-session) is reused so it
     *  gets a fresh listener instead of a duplicate. */
    private fun rebuildResumedQueueEntries() {
        val plans = listOfNotNull(scheduler.currentPlan) + scheduler.queuedPlans
        for (plan in plans) {
            val submitter = plan.submitterUuid ?: continue
            if (plan.omitDeliver) continue
            val entry = damien.nodeworks.screen.CraftQueueManager.getQueue(submitter).firstOrNull {
                it.networkId == networkId && it.itemId == plan.rootItemId && !it.isComplete
            } ?: damien.nodeworks.screen.CraftQueueManager.addEntry(
                submitter,
                networkId,
                plan.rootItemId,
                net.minecraft.resources.Identifier.tryParse(plan.rootItemId)?.path?.replace('_', ' ')
                    ?: plan.rootItemId,
                plan.rootCount.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            )
            // What trickled out before the reload is still the player's.
            val delivered = plan.ops.firstOrNull { it is damien.nodeworks.script.cpu.Operation.Deliver && it.id in plan.terminalOpIds }
                ?.let { (it as damien.nodeworks.script.cpu.Operation.Deliver).delivered } ?: 0L
            if (delivered > 0L) {
                entry.deliveredCount = delivered.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                entry.dirty = true
            }
            opExecutor.registerProgressListener(plan) { total ->
                entry.deliveredCount = total.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                entry.dirty = true
            }
            opExecutor.registerCompletionListener(plan) { success ->
                damien.nodeworks.screen.CraftQueueManager.finishEntry(submitter, entry, success)
            }
        }
    }

    /** Total items currently held (Long-safe for networks with billions of items). */
    val bufferUsed: Long get() = bufferState.count

    /** Count-axis capacity. */
    val bufferCapacity: Long get() = bufferState.countCapacity

    /** Number of unique item types currently held. */
    val bufferTypesUsed: Int get() = bufferState.types

    /** Unique-types capacity. */
    val bufferTypesCapacity: Int get() = bufferState.typesCapacity

    /** Whether a crafting job is currently running. */
    var isCrafting: Boolean = false
        private set

    /** The item currently being crafted (display name for GUI). */
    var currentCraftItem: String = ""
        private set

    /** The reason the last craft plan failed (empty if none or if the last craft succeeded).
     *  Surfaced in the CPU GUI so players can debug without tailing the server log. Cleared
     *  on the next successful plan completion or when a new plan is submitted. The setter
     *  sanitizes raw exception traces so the GUI shows a single, readable line instead of
     *  Lua tracebacks or Java exception class prefixes. */
    var lastFailureReason: String = ""
        set(value) {
            field = sanitizeFailureReason(value).take(256)
            setChanged()
            level?.sendBlockUpdated(worldPosition, blockState, blockState, Block.UPDATE_ALL)
        }

    private fun sanitizeFailureReason(raw: String): String {
        if (raw.isEmpty()) return raw
        // Belt-and-braces: most call sites already strip via LuaExecGate.stripLuaTraceback.
        val noTraceback = damien.nodeworks.script.LuaExecGate.stripLuaTraceback(raw) ?: raw
        // First non-blank line only, the GUI's single-line label can't render multi-line.
        val firstLine = noTraceback.lineSequence().firstOrNull { it.isNotBlank() } ?: noTraceback
        // Drop "java.lang.IndexOutOfBoundsException: " etc. so the player sees only the message.
        val prefix = Regex("""\b(?:java|kotlin|org\.luaj)\.[\w.$]+(?:Exception|Error)?:\s*""")
        return prefix.replace(firstLine, "").trim()
    }

    /** Incremented on each plan boundary (cancel, success, failure) so any still-active
     *  resume polls on the global ResumeScheduler become stale and route their next pulled
     *  items straight to network storage instead of the now-idle buffer. */
    var jobGeneration: Int = 0
        private set

    /** Bump [jobGeneration] to invalidate any in-flight resume polls for this CPU. */
    fun invalidateInFlightPolls() { jobGeneration++ }

    // =====================================================================
    // Pending processing job metadata (persisted for resume after restart)
    // =====================================================================

    /** The top-level item ID that was originally requested (e.g. "minecraft:iron_helmet"). */
    var originalCraftId: String = ""
        private set

    /** The top-level count originally requested. Long-safe for bulk crafts. */
    var originalCraftCount: Long = 0L
        private set

    /** Craft tree snapshot taken at craft start, reflects the original storage state. Not persisted. */
    @Transient
    var craftTreeSnapshot: damien.nodeworks.script.CraftTreeBuilder.CraftTreeNode? = null

    /** Expected outputs per operation: (template stack, count). The stack
     *  carries variant components so a resumed poll matches the exact
     *  output variant, not any item sharing the id. */
    var pendingOutputs: List<Pair<net.minecraft.world.item.ItemStack, Long>> = emptyList()
        private set

    /** Number of async processing operations still pending. */
    var pendingCount: Int = 0
        private set

    /** Block positions + faces that job:pull() should poll for outputs. */
    var pendingPullTargets: List<Pair<BlockPos, net.minecraft.core.Direction>> = emptyList()
        private set

    /** Whether resume has been scheduled this session (prevents duplicate resume). */
    @Transient
    var resumeScheduled: Boolean = false

    /** Set the top-level craft request for resume after restart. Called once per craft. */
    fun setOriginalCraft(itemId: String, count: Long) {
        if (originalCraftId.isEmpty()) {
            originalCraftId = itemId
            originalCraftCount = count
            setChanged()
        }
    }

    /**
     * Called when job:pull() registers an async poll. Captures the pull target
     * coordinates and increments the pending count.
     */
    fun addPendingOp(
        outputs: List<Pair<net.minecraft.world.item.ItemStack, Long>>,
        pullTargets: List<Pair<BlockPos, net.minecraft.core.Direction>>,
    ) {
        if (pendingOutputs.isEmpty()) pendingOutputs = outputs
        if (pendingPullTargets.isEmpty() && pullTargets.isNotEmpty()) pendingPullTargets = pullTargets
        pendingCount++
        setChanged()
    }

    /** Called when one async operation completes. Clears metadata when all are done. */
    fun completePendingOp() {
        pendingCount = maxOf(0, pendingCount - 1)
        if (pendingCount <= 0) clearPendingJob()
        else setChanged()
    }

    /** Per-op resume state, captured when a Process op's handler registers a pull, used
     *  on world reload to restart polling without re-invoking the handler. The handler's
     *  side effects (items placed in machines) survive the reload as actual block state,
     *  we just need to keep watching for the outputs to arrive.
     *
     *  [outputs] pairs a template [ItemStack] (carrying variant components)
     *  with the remaining count so a resumed poll matches the exact variant. */
    /** An output a resumed job still collects: what, how many more, and how many one
     *  machine operation makes, which is what tells a bonus copy from a guaranteed one. */
    data class ResumeOutput(val template: net.minecraft.world.item.ItemStack, val remaining: Long, val perOp: Int)

    data class OpResumeInfo(
        val processingApiName: String,
        val outputs: List<Pair<net.minecraft.world.item.ItemStack, Long>>,
        val pullTargets: List<Pair<BlockPos, net.minecraft.core.Direction>>,
        /** Per-operation count of each entry in [outputs]. Empty for saves from before it
         *  was recorded, which then count the whole remainder as one operation. */
        val outputsPerOp: List<Int> = emptyList(),
        /** Optional outputs still being collected. */
        val optionals: List<ResumeOutput> = emptyList(),
        /** Dimension [pullTargets] are in, which is the handler's and not always the CPU's
         *  (a recipe from a Receiver Antenna). Null for saves from before it was recorded,
         *  which resume in the CPU's dimension. */
        val dimension: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>? = null,
        /** The slots each of [pullTargets] is limited to, by index, null for the whole
         *  inventory. Empty when no target has a limit, or for older saves. */
        val pullSlots: List<Set<Int>?> = emptyList(),
        /** The handler block that takes one job at a time this job holds, so a reload can
         *  hold it again before anything else runs. Null when it holds none. */
        val heldHandler: net.minecraft.core.GlobalPos? = null,
    )

    /** Keyed by Operation.id. Persisted across save/load. */
    val opResumeInfo: MutableMap<Int, OpResumeInfo> = mutableMapOf()

    /** Called by [damien.nodeworks.script.ProcessingJob] when a handler registers job:pull
     *  for the Process op identified by [opId].
     *
     *  Limitation: handlers that call `job:pull` more than once per invocation get only
     *  their LAST pull recorded for resume, overwrites are last-wins. Typical handlers
     *  call pull once and aren't affected. Multi-pull handlers that fail to resume cleanly
     *  fall through to the standard fail-and-flush path. */
    fun setOpResume(opId: Int, info: OpResumeInfo) {
        if (opId < 0) return
        opResumeInfo[opId] = info
        setChanged()
    }

    /** Called by [damien.nodeworks.script.ProcessingJob] when its pulls finish for [opId]. */
    fun clearOpResume(opId: Int) {
        if (opId < 0) return
        if (opResumeInfo.remove(opId) != null) setChanged()
    }

    /** Recipe batches of a parallel Process op that a block handler runs in chunks, as many
     *  as the machine takes at once. [inFlight] batches are in the machine. [fit] is the chunk
     *  size a Lua handler tries next, 0 to try everything left. Saved so a reload mid-request
     *  carries on with the remaining chunks. */
    data class ChunkProgress(val total: Long, val done: Long, val inFlight: Long, val fit: Long = 0L) {
        /** Batches not yet done, at least one while the record exists. */
        val left: Long get() = (total - done).coerceAtLeast(1L)

        /** Batches the next parallel call tries: what is left, capped by [fit] when set. */
        val nextChunk: Long get() = if (fit > 0L) minOf(left, fit) else left

        /** The record once the [inFlight] batches are counted as done, or null when that
         *  finishes the op. */
        fun finishInFlight(): ChunkProgress? {
            val doneNow = done + inFlight
            return if (doneNow >= total) null else copy(done = doneNow, inFlight = 0L)
        }
    }

    /** Keyed by Operation.id. Persisted across save/load. */
    val opChunkProgress: MutableMap<Int, ChunkProgress> = mutableMapOf()

    fun setChunkProgress(opId: Int, progress: ChunkProgress) {
        opChunkProgress[opId] = progress
        setChanged()
    }

    fun clearChunkProgress(opId: Int) {
        if (opChunkProgress.remove(opId) != null) setChanged()
    }

    /** Wipe all per-op state. Op IDs restart at 0 each plan, so entries left from an earlier
     *  plan would collide with the next plan's ops and wrongly trigger the resume path. */
    fun clearOpState() {
        if (opResumeInfo.isNotEmpty() || opChunkProgress.isNotEmpty()) {
            opResumeInfo.clear()
            opChunkProgress.clear()
            setChanged()
        }
    }

    /** Wipe all pending job metadata (but keep originalCraft, cleared by clearAllCraftState). */
    fun clearPendingJob() {
        if (pendingOutputs.isNotEmpty() || pendingCount > 0 || pendingPullTargets.isNotEmpty()) {
            pendingOutputs = emptyList()
            pendingCount = 0
            pendingPullTargets = emptyList()
            setChanged()
        }
    }

    /** Wipe everything including the original craft request. Called when the entire craft is done or cancelled. */
    fun clearAllCraftState() {
        originalCraftId = ""
        originalCraftCount = 0L
        craftTreeSnapshot = null
        clearPendingJob()
        // A plan that already started owns the per-op state, and the next plan clears it
        // when it starts anyway.
        if (scheduler.currentPlan == null) clearOpState()
    }

    // =====================================================================
    // Buffer operations, all count parameters/returns are Long
    // =====================================================================

    /**
     * Insert [count] of [itemId] into the buffer.
     *
     * Returns true on success, false if either the count or types limit would be exceeded.
     * Failure is atomic: nothing is inserted if the check fails.
     */
    fun addToBuffer(itemId: String, count: Long): Boolean {
        if (!bufferState.insert(itemId, count)) return false
        setChanged()
        return true
    }

    /** Puts [count] of [stack] in the buffer whatever its capacity, and tells the player
     *  why. For a job's outputs that are already out of the machine and have nowhere
     *  else to go. The buffer is over its limit until a Deliver or the plan's end drains
     *  it, and the craft carries on. */
    fun addToBufferForced(stack: net.minecraft.world.item.ItemStack, count: Long, networkFull: Boolean) {
        bufferState.insertForced(stack, count)
        lastFailureReason = if (networkFull)
            "Buffer over capacity and the network has no space for outputs. Holding them until storage frees up."
        else
            "Buffer over capacity. Holding outputs until space frees up."
        setChanged()
    }

    /** Component-aware buffer insertion. Use this when the caller has a real
     *  [ItemStack] (e.g. just pulled from storage) so durability / potion
     *  contents / dye colour / enchantments live in the buffer template
     *  instead of being stripped by the itemId-only overload. */
    fun addToBuffer(stack: net.minecraft.world.item.ItemStack, count: Long): Boolean {
        if (!bufferState.insert(stack, count)) return false
        setChanged()
        return true
    }

    /** Add a crafting result to [itemId]'s plain bucket, keeping [stack]'s components. */
    fun addCraftedToBuffer(itemId: String, stack: net.minecraft.world.item.ItemStack, count: Long): Boolean {
        if (!bufferState.insertCrafted(itemId, stack, count)) return false
        setChanged()
        return true
    }

    /**
     * Remove up to [count] of [itemId] from the buffer.
     * Returns the amount actually removed (≤ count, 0 if nothing to remove).
     */
    fun removeFromBuffer(itemId: String, count: Long): Long {
        val removed = bufferState.extract(itemId, count)
        if (removed > 0) setChanged()
        return removed
    }

    /** Component-aware buffer extraction. Targets a specific variant via
     *  [key] so a strength-potion bucket isn't drained by a healing-potion
     *  request. Returns the actual count extracted. */
    fun removeFromBuffer(key: damien.nodeworks.script.BufferKey.Key, count: Long): Long {
        val removed = bufferState.extract(key, count)
        if (removed > 0) setChanged()
        return removed
    }

    /** Template stack the buffer is using to represent variant [key]. Carries
     *  the components of the first instance inserted into that bucket. Used
     *  by [damien.nodeworks.script.BufferSource] / [CardHandle.moveFromBuffer]
     *  to rebuild extracted stacks with their full components instead of a
     *  bare `ItemStack(item, count)`. */
    fun getBufferTemplate(key: damien.nodeworks.script.BufferKey.Key): net.minecraft.world.item.ItemStack? =
        bufferState.template(key)

    fun getBufferCount(itemId: String): Long = bufferState.get(itemId)

    fun getBufferCount(key: damien.nodeworks.script.BufferKey.Key): Long = bufferState.get(key)

    /** Legacy itemId-flattened snapshot. New callers should use
     *  [bufferState] directly to access component-aware buckets. */
    fun getBufferContents(): Map<String, Long> = bufferState.contentsByItemId()

    /** Legacy itemId-flattened clear. Returns the contents as itemId → count so
     *  pre-component callers (which dump the buffer back into network storage
     *  by itemId) keep working. Component variants are summed under their item
     *  id during the flattening, which is lossy but matches the legacy
     *  behaviour those callers expect. */
    fun clearBuffer(): Map<String, Long> {
        val contents = bufferState.clear()
        if (contents.isEmpty()) return emptyMap()
        setChanged()
        val flat = LinkedHashMap<String, Long>()
        for ((k, e) in contents) flat.merge(k.itemId, e.count) { a, b -> a + b }
        return flat
    }

    /** Component-aware clear. Returns per-bucket [BufferState.Entry] (each
     *  carrying a template ItemStack with components + a Long count). Use
     *  this when flushing the buffer back to network storage so potion
     *  variants and other component-bearing items don't get stripped to
     *  bare uncraftable placeholders on the way out. */
    fun clearBufferComponentAware(): Map<damien.nodeworks.script.BufferKey.Key, damien.nodeworks.script.cpu.BufferState.Entry> {
        val contents = bufferState.clear()
        if (contents.isNotEmpty()) setChanged()
        return contents
    }

    /** Returns true if [count] [itemId] can be accepted right now (doesn't modify state). */
    fun canAccept(itemId: String, count: Long): Boolean = bufferState.canAccept(itemId, count)

    fun setCrafting(crafting: Boolean, itemName: String = "") {
        isCrafting = crafting
        currentCraftItem = if (crafting) itemName else ""
        markDirtyAndSync()
    }

    /** Cancel the current job: abort scheduler threads, buffer contents return to network
     *  storage via the executor's standard onPlanFailed flush. */
    fun cancelJob() {
        if (level !is net.minecraft.server.level.ServerLevel) return
        scheduler.cancelAll("Cancelled by player")
        jobGeneration++
        clearAllCraftState()
        setCrafting(false)
    }

    // =====================================================================
    // Multiblock detection (free-form adjacency BFS)
    // =====================================================================

    /** Whether the CPU has at least one Buffer block (required to be active). */
    var isFormed: Boolean = false
        private set

    /**
     * BFS through the adjacency graph starting from the Core. Discovers every
     * [CpuComponentBlockEntity] and accumulates per-type contributions.
     *
     * Capped by [CpuRules.COMPONENTS_PER_CPU_CAP] to bound work on chunk load.
     *
     * Runs synchronously. Block hooks go through [requestRecalculate] instead.
     */
    fun recalculateCapacity() {
        var totalCount = CpuRules.CORE_BASE_COUNT
        var totalTypes = CpuRules.CORE_BASE_TYPES
        var bufferCount = 0
        var coProcessors = 0
        var heatGen = 0

        // Collect discovered component positions by type so we can do the adjacency pass
        // after the graph walk. Substrate's contribution is *positional*, we count faces
        // between Substrate blocks and heat-generating components (Buffer / Co-Processor).
        val heatGenPositions = HashSet<BlockPos>()
        // Heat value per heat-gen, so we can count which heat is "reached" by Stabilizers.
        val heatByPosition = HashMap<BlockPos, Int>()
        val substratePositions = HashSet<BlockPos>()
        val coProcessorPositions = ArrayList<BlockPos>()
        val bufferPositions = ArrayList<BlockPos>()
        val rivals = ArrayList<CraftingCoreBlockEntity>()

        val visited = mutableSetOf(worldPosition)
        val queue = ArrayDeque<BlockPos>()
        queue.add(worldPosition)
        var discovered = 0

        while (queue.isNotEmpty() && discovered < CpuRules.COMPONENTS_PER_CPU_CAP) {
            val pos = queue.removeFirst()
            for (dir in net.minecraft.core.Direction.entries) {
                val neighbor = pos.relative(dir)
                if (neighbor in visited) continue
                visited.add(neighbor)
                val entity = level?.getBlockEntity(neighbor)
                if (entity !is CraftingCoreBlockEntity && entity !is CpuComponentBlockEntity) {
                    // Connecting coolant carries the structure without contributing to it,
                    // whether or not the block has an entity of its own. Its cooling is
                    // still counted by the adjacency pass below.
                    val lvl = level
                    if (lvl != null && CpuComponentBlockEntity.connectsThrough(lvl, neighbor)) {
                        queue.add(neighbor)
                        discovered++
                    }
                    continue
                }
                if (entity is CraftingCoreBlockEntity) {
                    // Reached through a component, so it shares our structure. Two Cores
                    // touching face to face with no component between them stay separate.
                    if (pos != worldPosition) rivals.add(entity)
                    continue
                }
                if (entity is CpuComponentBlockEntity) {
                    queue.add(neighbor)
                    discovered++
                    when (entity) {
                        is CraftingStorageBlockEntity -> {
                            totalCount += entity.storageCapacity
                            totalTypes += entity.storageTypes
                            bufferCount++
                            heatGen += entity.storageHeat
                            heatGenPositions.add(neighbor)
                            heatByPosition[neighbor] = entity.storageHeat
                            bufferPositions.add(neighbor)
                        }
                        is CoProcessorBlockEntity -> {
                            coProcessors++
                            heatGen += entity.heat
                            heatGenPositions.add(neighbor)
                            heatByPosition[neighbor] = entity.heat
                            coProcessorPositions.add(neighbor)
                        }
                        is SubstrateBlockEntity -> {
                            totalTypes += CpuRules.SUBSTRATE_TYPE_CONTRIBUTION
                            substratePositions.add(neighbor)
                        }
                    }
                }
            }
        }

        // Substrate adjacency pass, count every face where a Substrate block touches a
        // Buffer or Co-Processor. Substrate-to-Substrate faces don't count, Substrate touching
        // the Core itself doesn't count (Core doesn't generate heat). This is what makes
        // placement a puzzle: packed layouts (Substrate sandwiched between components) yield
        // more adjacencies per block than chains along one axis.
        var substrateAdjacencies = 0
        for (sPos in substratePositions) {
            for (dir in net.minecraft.core.Direction.entries) {
                if (sPos.relative(dir) in heatGenPositions) substrateAdjacencies++
            }
        }

        // PER-HEAT-GEN LOCAL BALANCE, for each heat-generator, compute its own heat
        // (base + hotspot adjacency penalty) and its own cooling (Stabilizer faces
        // directly touching it × per-face rating). Every rule operates at block-adjacency
        // distance so the player can reason about each block individually.
        //
        // Substrate does NOT participate: it neither generates heat nor carries cooling.
        // Its only mechanical role is the throttle bonus computed separately.
        // Pass 1: for each Stabilizer, compute its total cooling output (base + cluster
        // bonus from adjacent stabilizers), then divide that output across its heat-gen
        // face-neighbors. The resulting per-face contribution is what each touched
        // heat-gen receives from this particular stabilizer face.
        val coolantCache = HashMap<BlockPos, CoolantRating?>()
        fun coolantAt(p: BlockPos): CoolantRating? {
            if (p in heatGenPositions || p == worldPosition) return null
            if (coolantCache.containsKey(p)) return coolantCache[p]
            val lvl = level ?: return null
            val rating = if (lvl.isLoaded(p)) PlatformServices.coolantRating(lvl.getBlockState(p)) else null
            coolantCache[p] = rating
            return rating
        }
        // HashSet so the per-heat-gen loop can test face-neighbor membership in O(1).
        val coolantPositions = HashSet<BlockPos>()
        for (pos in heatGenPositions) {
            for (dir in net.minecraft.core.Direction.entries) {
                val n = pos.relative(dir)
                if (coolantAt(n) != null) coolantPositions.add(n)
            }
        }
        val stabContributionPerFace = HashMap<BlockPos, Float>()
        for (pos in coolantPositions) {
            val rating = coolantAt(pos) ?: continue
            var stabNeighbors = 0
            var heatGenNeighbors = 0
            for (dir in net.minecraft.core.Direction.entries) {
                val n = pos.relative(dir)
                if (n in heatGenPositions) heatGenNeighbors++
                else if (coolantAt(n) != null) stabNeighbors++
            }
            if (heatGenNeighbors <= 0) continue  // stabilizer with no heat-gen contact does nothing
            val output = rating.baseCooling + stabNeighbors * rating.clusterBonus
            stabContributionPerFace[pos] = output / heatGenNeighbors
        }

        // Pass 2: for each heat-gen, sum cooling contributions from adjacent stabilizer
        // faces and compute base+hotspot heat. Per-block throttle math and overheat level
        // are derived from the local heat vs cool comparison, exactly as before.
        val overheatLevelByPosition = HashMap<BlockPos, Int>()
        var totalHeat = 0
        var totalCooledFloat = 0f
        for (pos in heatGenPositions) {
            val baseHeat = heatByPosition[pos] ?: 0
            var hotspotFaces = 0
            var cool = 0f
            for (dir in net.minecraft.core.Direction.entries) {
                val n = pos.relative(dir)
                if (n in heatGenPositions) hotspotFaces++
                else cool += stabContributionPerFace[n] ?: 0f
            }
            val heat = baseHeat + hotspotFaces * CpuRules.HOTSPOT_HEAT_PER_FACE
            totalHeat += heat
            totalCooledFloat += minOf(cool, heat.toFloat())  // excess cooling wasted, not bonused
            // Level 0 = safe, 1 = warm (<=1/3 uncovered), 2 = hot (<=2/3), 3 = critical.
            val deficit = heat.toFloat() - cool
            val level = when {
                deficit <= 0f -> 0
                heat <= 0 -> 0
                deficit * 3f <= heat -> 1
                deficit * 3f <= heat * 2f -> 2
                else -> 3
            }
            overheatLevelByPosition[pos] = level
        }
        val totalCooled = totalCooledFloat.toInt()

        // Formed also requires a Network Controller on the network. A Node-anchored
        // network has an id without one, and autocrafting stays a controller feature,
        // so the check asks the network rather than the id. Losing the controller
        // flips this false, which swaps every cluster block to its plain model.
        drivenBy = resolveDriver(rivals)
        val serverLevel = level as? ServerLevel
        val hasController = networkId != null && serverLevel != null &&
            damien.nodeworks.network.NetworkDiscovery.discoverNetwork(serverLevel, worldPosition).hasController
        isFormed = drivenBy == null && bufferCount > 0 && hasController
        coProcessorCount = coProcessors
        heatGenerated = totalHeat
        heatCooled = totalCooled
        // Throttle = heatPenalty × substrateBonus. No coolingBonus, only Substrate can
        // push throttle above 1.0×. Keeps the "what makes it faster" story crisp.
        throttle = CpuRules.heatPenalty(totalHeat, totalCooled) *
                   CpuRules.substrateBonus(substrateAdjacencies)

        scheduler.threadCount = 1 + coProcessors * CpuRules.THREADS_PER_COPROCESSOR

        if (isFormed) {
            bufferState.setCapacities(totalCount, totalTypes)
        } else {
            bufferState.setCapacities(0L, 0)
        }
        // Push formed + overheating flags out to each heat-gen component so emissive
        // variants reflect cooling status per block. Only issues setBlock when the
        // state actually changes. A driven Core leaves the components to their driver,
        // otherwise the two would overwrite each other's formed flag forever.
        pushDepth++
        try {
            if (drivenBy == null) {
                updateHeatGenBlockStates(
                    coProcessorPositions, bufferPositions,
                    isFormed, overheatLevelByPosition
                )
            }
            updateBlockState()
        } finally {
            pushDepth--
        }

        markDirtyAndSync()
    }

    /** Exactly one Core drives a structure. The Core that already claims it keeps it,
     *  so adding a second Core to a working CPU parks the new one and leaves the CPU
     *  alone. When several claim it (two formed CPUs joined by a new block, or a world
     *  saved before this rule) the lowest Core wins, by Y, then X, then Z. Returns the
     *  driver's position, or null when this Core drives. */
    private fun resolveDriver(rivals: List<CraftingCoreBlockEntity>): BlockPos? {
        val claimers = rivals.filter { it.claimsStructure }
        if (claimers.isEmpty()) {
            claimsStructure = true
            return null
        }
        val candidates = if (claimsStructure) claimers + this else claimers
        val winner = candidates.minWith(
            compareBy({ it.worldPosition.y }, { it.worldPosition.x }, { it.worldPosition.z })
        )
        if (winner === this) return null
        claimsStructure = false
        return winner.worldPosition
    }

    private fun updateHeatGenBlockStates(
        coProcessorPositions: List<BlockPos>,
        bufferPositions: List<BlockPos>,
        formed: Boolean,
        overheatLevelByPosition: Map<BlockPos, Int>
    ) {
        val lvl = level ?: return
        val coFormed = damien.nodeworks.block.CoProcessorBlock.FORMED
        val coLevel = damien.nodeworks.block.CoProcessorBlock.OVERHEAT_LEVEL
        for (p in coProcessorPositions) {
            val s = lvl.getBlockState(p)
            if (s.block !is damien.nodeworks.block.CoProcessorBlock) continue
            // An unformed CPU has no meaningful overheat signal, pin level to 0.
            val wantLevel = if (formed) (overheatLevelByPosition[p] ?: 0) else 0
            var next = s
            if (next.getValue(coFormed) != formed) next = next.setValue(coFormed, formed)
            if (next.getValue(coLevel) != wantLevel) next = next.setValue(coLevel, wantLevel)
            if (next !== s) lvl.setBlock(p, next, Block.UPDATE_ALL)
        }
        val bufFormed = damien.nodeworks.block.CraftingStorageBlock.FORMED
        val bufLevel = damien.nodeworks.block.CraftingStorageBlock.OVERHEAT_LEVEL
        for (p in bufferPositions) {
            val s = lvl.getBlockState(p)
            if (s.block !is damien.nodeworks.block.CraftingStorageBlock) continue
            val wantLevel = if (formed) (overheatLevelByPosition[p] ?: 0) else 0
            var next = s
            if (next.getValue(bufFormed) != formed) next = next.setValue(bufFormed, formed)
            if (next.getValue(bufLevel) != wantLevel) next = next.setValue(bufLevel, wantLevel)
            if (next !== s) lvl.setBlock(p, next, Block.UPDATE_ALL)
        }
    }

    /**
     * Syncs the block entity's formed status to the block state,
     * which drives the model variant (emissive on/off) and triggers a chunk rebuild
     * so the block color provider re-evaluates the network color.
     */
    private fun updateBlockState() {
        val lvl = level ?: return
        val state = blockState
        if (state.block !is damien.nodeworks.block.CraftingCoreBlock) return
        val formedProp = damien.nodeworks.block.CraftingCoreBlock.FORMED
        if (state.getValue(formedProp) != isFormed) {
            lvl.setBlock(worldPosition, state.setValue(formedProp, isFormed), Block.UPDATE_ALL)
        }
    }

    // =====================================================================
    // Connectable
    // =====================================================================

    override fun getConnections(): Set<BlockPos> = connections

    override fun addConnection(pos: BlockPos): Boolean {
        if (!connections.add(pos)) return false
        markDirtyAndSync()
        return true
    }

    override fun removeConnection(pos: BlockPos): Boolean {
        if (!connections.remove(pos)) return false
        markDirtyAndSync()
        return true
    }

    override fun hasConnection(pos: BlockPos): Boolean = connections.contains(pos)

    // =====================================================================
    // Lifecycle
    // =====================================================================

    override fun setLevel(level: net.minecraft.world.level.Level) {
        super.setLevel(level)
        if (level is ServerLevel) {
            // Jobs still in their machines hold their handlers again right away, before this
            // or any other CPU dispatches, so no other recipe goes into a busy machine. The
            // resumed job takes the claim over when it polls; until then nothing completes it.
            for ((opId, info) in opResumeInfo) {
                val held = info.heldHandler ?: continue
                damien.nodeworks.script.cpu.HandlerReservations.reserve(
                    held.dimension(), held.pos(),
                    damien.nodeworks.script.cpu.HandlerReservations.Holder(
                        net.minecraft.core.GlobalPos.of(level.dimension(), worldPosition), opId,
                        damien.nodeworks.script.CraftingHelper.PendingHandlerJob(),
                    ),
                )
            }
            NodeConnectionHelper.trackNode(level, worldPosition)
            NodeConnectionHelper.queueRevalidation(level, worldPosition)
            // Defer recalc, neighbors may not be loaded yet.
            // Schedule resume of pending jobs
            // Legacy resume path, only fires when there's no per-op resume info AND no
            // persisted scheduler plan. Per-op resume (handled in CpuOpExecutor.executeProcess)
            // is the canonical recovery for new saves, the legacy path stays for compat with
            // pre-Phase-3 saves where Process state wasn't tracked per op.
            if (isCrafting && pendingCount > 0 && pendingPullTargets.isNotEmpty() &&
                !resumeScheduled &&
                opResumeInfo.isEmpty() && scheduler.currentPlan == null
            ) {
                resumeScheduled = true
                // Defer 2 seconds (40 ticks) to ensure chunk neighbors are loaded. Counted
                // from now: the scheduler's clock runs on across worlds in one session.
                val resumeAt = damien.nodeworks.script.ResumeScheduler.scheduler.currentTick + 40
                damien.nodeworks.script.ResumeScheduler.scheduler.addPendingJob(
                    damien.nodeworks.script.SchedulerImpl.PendingJob(
                        pollFn = pollFnResume@{
                            if (damien.nodeworks.script.ResumeScheduler.scheduler.currentTick < resumeAt) return@pollFnResume false
                            resumePendingJobs()
                            true
                        },
                        timeoutAt = Long.MAX_VALUE,
                        label = "cpu-resume:$worldPosition"
                    )
                )
            }
        }
        damien.nodeworks.render.NodeConnectionRenderer.trackConnectable(level, worldPosition, true)
    }

    /**
     * Reconstruct processing job polls from persisted pull targets.
     * Called once after world load when the CPU has pending operations.
     */
    private fun resumePendingJobs() {
        val lvl = level as? ServerLevel ?: return
        if (pendingCount <= 0 || pendingPullTargets.isEmpty()) return

        val logger = org.slf4j.LoggerFactory.getLogger("nodeworks-resume")
        logger.info(
            "CPU at {}: resuming {} pending ops with {} pull targets",
            worldPosition, pendingCount, pendingPullTargets.size
        )

        // Build fresh storage getters from persisted coordinates
        val getters = pendingPullTargets.map { (pos, face) ->
            damien.nodeworks.script.CardHandle.StorageGetter {
                damien.nodeworks.platform.PlatformServices.storage.getItemStorage(lvl, pos, face)
            }
        }

        // Synthetic API, only outputs drive the poll. Template stacks carry
        // variant components so the poll matches the exact output variant.
        val syntheticOutputs = pendingOutputs.mapNotNull { (template, ct) ->
            if (template.isEmpty) return@mapNotNull null
            damien.nodeworks.script.RecipeIngredient(
                template.copyWithCount(1),
                ct.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
        }
        val apiInfo = damien.nodeworks.block.entity.ProcessingStorageBlockEntity.ProcessingApiInfo(
            name = "resume",
            inputs = emptyList(),
            outputs = syntheticOutputs,
            timeout = 6000
        )

        for (i in 0 until pendingCount) {
            val pending = damien.nodeworks.script.CraftingHelper.PendingHandlerJob()
            pending.onCompleteCallback = {
                if (this.pendingCount <= 0) {
                    onPendingPullsComplete(lvl, logger)
                }
            }

            val job = damien.nodeworks.script.ProcessingJob(
                apiInfo, this, lvl,
                damien.nodeworks.script.ResumeScheduler.scheduler,
                pending
            )
            // The saved coordinates name the machines, so these jobs share their collectors.
            job.startPoll(getters, dimension = lvl.dimension(), readTargets = pendingPullTargets)
        }
    }

    /**
     * Called when all persisted pull operations complete after a resume.
     * Re-invokes CraftingHelper.craft() with the original request so the
     * remaining craft steps (assembly, more sub-crafts) continue.
     */
    private fun onPendingPullsComplete(lvl: ServerLevel, logger: org.slf4j.Logger) {
        val craftId = originalCraftId
        val craftCount = originalCraftCount

        if (craftId.isEmpty()) {
            logger.info("CPU at {}: pulls complete but no original craft, flushing buffer", worldPosition)
            flushBufferAndRelease(lvl)
            return
        }

        logger.info("CPU at {}: pulls complete, re-invoking craft('{}', {})", worldPosition, craftId, craftCount)

        // Re-invoke craft with the original request, reusing this CPU.
        // CraftingHelper.craft signature still takes Int, caller-side cast is narrowed.
        // (Helper will be updated to Long in a later phase of the refactor.)
        val snap = damien.nodeworks.network.NetworkDiscovery.discoverNetwork(lvl, worldPosition)
        damien.nodeworks.script.CraftingHelper.currentPendingJob = null
        val clampedCount = craftCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val result = damien.nodeworks.script.CraftingHelper.craft(
            craftId, clampedCount, lvl, snap,
            cpuPos = worldPosition,
            callerScheduler = damien.nodeworks.script.ResumeScheduler.scheduler
        )
        val pending = damien.nodeworks.script.CraftingHelper.currentPendingJob
        damien.nodeworks.script.CraftingHelper.currentPendingJob = null

        if (result != null) {
            logger.info("CPU at {}: re-craft completed synchronously", worldPosition)
            flushBufferAndRelease(lvl)
        } else if (pending != null) {
            pending.onCompleteCallback = { _ ->
                flushBufferAndRelease(lvl)
                logger.info("CPU at {}: re-craft async completed", worldPosition)
            }
        } else {
            val reason = damien.nodeworks.script.CraftingHelper.lastFailReason
            logger.warn("CPU at {}: re-craft failed: {}", worldPosition, reason)
            flushBufferAndRelease(lvl)
        }
    }

    /** Flush all buffer contents to network storage, clear craft state, release CPU. */
    private fun flushBufferAndRelease(lvl: ServerLevel) {
        val snap = damien.nodeworks.network.NetworkDiscovery.discoverNetwork(lvl, worldPosition)
        val leftovers = clearBuffer()
        for ((itemId, count) in leftovers) {
            val id = net.minecraft.resources.Identifier.tryParse(itemId) ?: continue
            val item = net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(id) ?: continue
            var remaining = count
            while (remaining > 0L) {
                val batch = minOf(remaining, item.getDefaultMaxStackSize().toLong()).toInt()
                val stack = net.minecraft.world.item.ItemStack(item, batch)
                val inserted = damien.nodeworks.script.NetworkStorageHelper.insertItemStack(lvl, snap, stack, null)
                remaining -= inserted.toLong()
                if (inserted == 0) break
            }
        }
        clearAllCraftState()
        setCrafting(false)
    }

    /** Runs when the block is replaced by anything, a player, a mining laser, an
     *  explosion or a command, and never on chunk or world unload, which does not go
     *  through a block change. The buffer is dropped here so no removal path can eat
     *  a running job's ingredients, and never on unload, which used to drop them when
     *  a player walked away. The component-aware flush keeps potions, dyed armor and
     *  named items as the exact variants the buffer held. */
    override fun preRemoveSideEffects(pos: BlockPos, state: BlockState) {
        super.preRemoveSideEffects(pos, state)
        val lvl = level ?: return
        if (lvl.isClientSide) return
        blockDestroyed = true
        for ((_, bucket) in clearBufferComponentAware()) {
            val template = bucket.template
            if (template.isEmpty) continue
            val maxStack = template.item.getDefaultMaxStackSize().toLong()
            var remaining = bucket.count
            while (remaining > 0L) {
                val dropCount = minOf(remaining, maxStack).toInt()
                net.minecraft.world.Containers.dropItemStack(
                    lvl, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, template.copyWithCount(dropCount),
                )
                remaining -= dropCount.toLong()
            }
        }
    }

    /** Set when this entity goes away because its chunk unloads, see [onChunkUnloaded]. */
    private var chunkUnloading = false

    /** NeoForge's `IBlockEntityExtension.onChunkUnloaded`, called just before [setRemoved]
     *  when the chunk unloads. This module compiles against vanilla, so it is not marked
     *  `override`; the matching name and signature still take over NeoForge's empty default
     *  at runtime. Should that ever stop matching, an unload simply frees the handlers. */
    fun onChunkUnloaded() {
        chunkUnloading = true
    }

    override fun setRemoved() {
        damien.nodeworks.render.NodeConnectionRenderer.trackConnectable(level, worldPosition, false)
        val lvl = level
        if (lvl is ServerLevel) {
            // Unloaded with its chunk: its items are still in the machines, so keep the
            // handlers held until it loads again and resumes. Removed any other way (broken,
            // /setblock, a structure), it is gone, so free them.
            val owner = net.minecraft.core.GlobalPos.of(lvl.dimension(), worldPosition)
            if (chunkUnloading) damien.nodeworks.script.cpu.HandlerReservations.holdAll(owner)
            else damien.nodeworks.script.cpu.HandlerReservations.releaseAll(owner)
            NodeConnectionHelper.removeAllConnections(lvl, this)
            NodeConnectionHelper.untrackNode(lvl, worldPosition)
        }
        super.setRemoved()
    }

    private fun markDirtyAndSync() {
        setChanged()
        level?.sendBlockUpdated(worldPosition, blockState, blockState, Block.UPDATE_ALL)
    }

    // =====================================================================
    // Serialization
    // =====================================================================

    override fun saveAdditional(output: ValueOutput) {
        super.saveAdditional(output)
        output.putBlockPosList("connections", connections)
        output.putBoolean("isFormed", isFormed)
        output.putBoolean("claims", claimsStructure)
        drivenBy?.let { output.store("drivenBy", BlockPos.CODEC, it) }
        output.putBoolean("isCrafting", isCrafting)
        output.putString("currentCraftItem", currentCraftItem)
        if (lastFailureReason.isNotEmpty()) output.putString("lastFailureReason", lastFailureReason)
        networkId?.let { output.putString("networkId", it.toString()) }

        // Buffer state, the BufferState helper still speaks the CompoundTag API internally
        // (streaming ValueOutput doesn't help here since the data is a small fixed blob),
        // so we round-trip via CompoundTag.CODEC as a store child. The registry access
        // is needed so component-bearing buffered items (potions etc) encode their
        // potion-effect / enchantment / banner-pattern references against the world's
        // registries.
        val bufferTag = CompoundTag()
        bufferState.saveToNBT(bufferTag, level!!.registryAccess())
        output.store("bufferState", CompoundTag.CODEC, bufferTag)

        // Scheduler state. Registries let a Pull op's component patch persist
        // by registry id rather than the session-unstable in-memory hash.
        val schedulerTag = CompoundTag()
        scheduler.saveToNBT(schedulerTag, level!!.registryAccess())
        output.store("scheduler", CompoundTag.CODEC, schedulerTag)

        // Original craft request + pending job metadata (server-only, stripped in getUpdateTag).
        if (originalCraftId.isNotEmpty()) {
            output.putString("originalCraftId", originalCraftId)
            output.putLong("originalCraftCount", originalCraftCount)
        }
        if (pendingCount > 0) {
            output.putInt("pendingCount", pendingCount)
            val outsList = output.childrenList("pendingOutputs")
            for ((template, ct) in pendingOutputs) {
                val child = outsList.addChild()
                // Encode the template stack so the output resumes against its
                // exact variant. Legacy "id"-string saves still read on load.
                child.store("stack", net.minecraft.world.item.ItemStack.OPTIONAL_CODEC, template)
                child.putLong("ct", ct)
            }
            val targetsList = output.childrenList("pendingPullTargets")
            for ((pos, face) in pendingPullTargets) {
                val child = targetsList.addChild()
                child.putLong("p", pos.asLong())
                child.putInt("f", face.ordinal)
            }
        }

        // Per-op resume info, survives save/load so an in-progress smelt can pick up where
        // it left off without re-invoking the handler.
        if (opResumeInfo.isNotEmpty()) {
            val list = output.childrenList("opResumeInfo")
            for ((opId, info) in opResumeInfo) {
                val c = list.addChild()
                c.putInt("op", opId)
                c.putString("api", info.processingApiName)
                info.dimension?.let { c.putString("dim", it.identifier().toString()) }
                info.heldHandler?.let {
                    c.putString("hdim", it.dimension().identifier().toString())
                    c.putLong("hpos", it.pos().asLong())
                }
                val outsList = c.childrenList("outputs")
                for ((i, out) in info.outputs.withIndex()) {
                    val (template, ct) = out
                    val o = outsList.addChild()
                    o.store("stack", net.minecraft.world.item.ItemStack.OPTIONAL_CODEC, template)
                    o.putLong("ct", ct)
                    info.outputsPerOp.getOrNull(i)?.let { o.putInt("op", it) }
                }
                if (info.optionals.isNotEmpty()) {
                    val optList = c.childrenList("optionals")
                    for (out in info.optionals) {
                        val o = optList.addChild()
                        o.store("stack", net.minecraft.world.item.ItemStack.OPTIONAL_CODEC, out.template)
                        o.putLong("ct", out.remaining)
                        o.putInt("op", out.perOp)
                    }
                }
                val tgtsList = c.childrenList("targets")
                for ((i, target) in info.pullTargets.withIndex()) {
                    val (pos, face) = target
                    val t = tgtsList.addChild()
                    t.putLong("p", pos.asLong())
                    t.putInt("f", face.ordinal)
                    info.pullSlots.getOrNull(i)?.let { t.putIntArray("slots", it.toIntArray()) }
                }
            }
        }
        if (opChunkProgress.isNotEmpty()) {
            val list = output.childrenList("opChunkProgress")
            for ((opId, p) in opChunkProgress) {
                val c = list.addChild()
                c.putInt("op", opId)
                c.putLong("total", p.total)
                c.putLong("done", p.done)
                c.putLong("inFlight", p.inFlight)
                c.putLong("fit", p.fit)
            }
        }
    }

    override fun loadAdditional(input: ValueInput) {
        super.loadAdditional(input)
        connections.clear()
        connections.addAll(input.getBlockPosList("connections"))
        isFormed = input.getBooleanOr("isFormed", false)
        claimsStructure = input.getBooleanOr("claims", false)
        drivenBy = input.read("drivenBy", BlockPos.CODEC).orElse(null)
        isCrafting = input.getBooleanOr("isCrafting", false)
        currentCraftItem = input.getStringOr("currentCraftItem", "")
        lastFailureReason = input.getStringOr("lastFailureReason", "")
        networkId = input.getStringOrNull("networkId")?.takeIf { it.isNotEmpty() }?.let {
            try { UUID.fromString(it) } catch (_: Exception) { null }
        }
        if (level != null) damien.nodeworks.network.NetworkSettingsRegistry.notifyBlockSynced(worldPosition)

        // [level] isn't set yet during loadAdditional (Vanilla calls
        // [setLevel] AFTER load), but [ValueInput.lookup] carries the
        // registry context from the chunk-load path, which is what
        // BufferState needs to deserialize component-bearing ItemStacks.
        val registryAccess = input.lookup()
        val bufferStateTag = input.read("bufferState", CompoundTag.CODEC).orElse(null)
        if (bufferStateTag != null) {
            bufferState.loadFromNBT(bufferStateTag, registryAccess)
        } else {
            // Legacy "buffer" + "bufferCapacity" shape from older saves.
            val legacyBuffer = input.read("buffer", CompoundTag.CODEC).orElse(null)
            if (legacyBuffer != null) {
                bufferState.loadFromNBT(legacyBuffer, registryAccess)
                val legacyCap = input.getIntOrNull("bufferCapacity")
                if (legacyCap != null) {
                    bufferState.setCapacities(legacyCap.toLong(), CpuRules.CORE_BASE_TYPES)
                }
            }
        }

        // Scheduler state, optional for pre-Phase-2 saves. [registryAccess]
        // decodes Pull-op component patches into this session's hash space.
        input.read("scheduler", CompoundTag.CODEC).ifPresent { scheduler.loadFromNBT(it, registryAccess) }

        // Load original craft request + pending job metadata
        originalCraftId = input.getStringOr("originalCraftId", "")
        // Long-safe with Int fallback, older saves used putInt for this.
        originalCraftCount = input.getLongOrNull("originalCraftCount")
            ?: input.getIntOrNull("originalCraftCount")?.toLong()
            ?: 0L
        pendingCount = input.getIntOr("pendingCount", 0)
        pendingOutputs = if (pendingCount > 0) {
            val list = input.childrenListOrEmpty("pendingOutputs")
            val out = ArrayList<Pair<net.minecraft.world.item.ItemStack, Long>>()
            for (child in list) {
                val ct = child.getLongOr("ct", 0L)
                // Encoded stack first; legacy "id" string for old saves.
                val stack = child.read("stack", net.minecraft.world.item.ItemStack.OPTIONAL_CODEC)
                    .orElse(null)
                    ?.takeIf { !it.isEmpty }
                    ?: run {
                        val id = child.getStringOr("id", "")
                        if (id.isEmpty()) return@run null
                        net.minecraft.resources.Identifier.tryParse(id)
                            ?.let { net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(it) }
                            ?.let { net.minecraft.world.item.ItemStack(it) }
                    }
                    ?: continue
                out += stack to ct
            }
            out
        } else emptyList()
        pendingPullTargets = if (pendingCount > 0) {
            val list = input.childrenListOrEmpty("pendingPullTargets")
            val out = ArrayList<Pair<BlockPos, net.minecraft.core.Direction>>()
            for (child in list) {
                val p = child.getLongOr("p", 0L)
                val f = child.getIntOr("f", 0)
                val faces = net.minecraft.core.Direction.entries
                if (f !in faces.indices) continue
                out += BlockPos.of(p) to faces[f]
            }
            out
        } else emptyList()
        resumeScheduled = false

        // Per-op resume info, restore so executeProcess can poll without re-invoking handlers.
        opResumeInfo.clear()
        for (c in input.childrenListOrEmpty("opResumeInfo")) {
            val opId = c.getIntOr("op", -1)
            if (opId < 0) continue
            val api = c.getStringOr("api", "")
            val outputs = ArrayList<Pair<net.minecraft.world.item.ItemStack, Long>>()
            val outputsPerOp = ArrayList<Int>()
            for (o in c.childrenListOrEmpty("outputs")) {
                val ct = o.getLongOr("ct", 0L)
                val stack = o.read("stack", net.minecraft.world.item.ItemStack.OPTIONAL_CODEC)
                    .orElse(null)
                    ?.takeIf { !it.isEmpty }
                    ?: run {
                        val id = o.getStringOr("id", "")
                        if (id.isEmpty()) return@run null
                        net.minecraft.resources.Identifier.tryParse(id)
                            ?.let { net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(it) }
                            ?.let { net.minecraft.world.item.ItemStack(it) }
                    }
                    ?: continue
                outputs += stack to ct
                outputsPerOp += o.getIntOr("op", ct.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt())
            }
            val optionals = ArrayList<ResumeOutput>()
            for (o in c.childrenListOrEmpty("optionals")) {
                val stack = o.read("stack", net.minecraft.world.item.ItemStack.OPTIONAL_CODEC)
                    .orElse(null)?.takeIf { !it.isEmpty } ?: continue
                optionals += ResumeOutput(stack, o.getLongOr("ct", 0L), o.getIntOr("op", 1))
            }
            val targets = ArrayList<Pair<BlockPos, net.minecraft.core.Direction>>()
            val targetSlots = ArrayList<Set<Int>?>()
            for (t in c.childrenListOrEmpty("targets")) {
                val p = t.getLongOr("p", 0L)
                val f = t.getIntOr("f", 0)
                val faces = net.minecraft.core.Direction.entries
                if (f !in faces.indices) continue
                targets += BlockPos.of(p) to faces[f]
                targetSlots += t.getIntArray("slots").map { it.toSet() }.orElse(null)
            }
            val dimension = c.getStringOr("dim", "").takeIf { it.isNotEmpty() }
                ?.let { net.minecraft.resources.Identifier.tryParse(it) }
                ?.let { net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, it) }
            val pullSlots = if (targetSlots.all { it == null }) emptyList() else targetSlots
            val heldHandler = c.getStringOr("hdim", "").takeIf { it.isNotEmpty() }
                ?.let { net.minecraft.resources.Identifier.tryParse(it) }
                ?.let { net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, it) }
                ?.let { net.minecraft.core.GlobalPos.of(it, BlockPos.of(c.getLongOr("hpos", 0L))) }
            opResumeInfo[opId] = OpResumeInfo(api, outputs, targets, outputsPerOp, optionals, dimension, pullSlots, heldHandler)
        }
        // Defensive cleanup: opResumeInfo entries reference op IDs that only mean anything
        // within the loaded scheduler plan. If no plan (or different ops), drop them.
        val planOpIds = scheduler.currentPlan?.ops?.map { it.id }?.toSet().orEmpty()
        if (opResumeInfo.keys.any { it !in planOpIds }) {
            opResumeInfo.keys.retainAll(planOpIds)
        }
        // A finished op's record would never be polled again, and would hold its handler.
        opResumeInfo.keys.removeAll(scheduler.completedOpIds)
        opChunkProgress.clear()
        for (c in input.childrenListOrEmpty("opChunkProgress")) {
            val opId = c.getIntOr("op", -1)
            if (opId !in planOpIds) continue
            opChunkProgress[opId] = ChunkProgress(
                c.getLongOr("total", 0L), c.getLongOr("done", 0L), c.getLongOr("inFlight", 0L), c.getLongOr("fit", 0L),
            )
        }
    }

    override fun getUpdateTag(registries: HolderLookup.Provider): CompoundTag {
        val tag = saveWithoutMetadata(registries)
        // Strip server-only pending job metadata from client sync.
        tag.remove("originalCraftId")
        tag.remove("originalCraftCount")
        tag.remove("pendingCount")
        tag.remove("pendingOutputs")
        tag.remove("pendingPullTargets")
        tag.remove("scheduler")
        return tag
    }

    override fun getUpdatePacket(): Packet<ClientGamePacketListener> {
        return ClientboundBlockEntityDataPacket.create(this)
    }
}
