package damien.nodeworks.script.cpu

import damien.nodeworks.block.entity.CraftingCoreBlockEntity
import damien.nodeworks.network.NetworkDiscovery
import damien.nodeworks.platform.PlatformServices
import damien.nodeworks.script.BufferSource
import damien.nodeworks.script.CardHandle
import damien.nodeworks.script.CraftingHelper
import damien.nodeworks.script.ItemsHandle
import damien.nodeworks.script.NetworkStorageHelper
import damien.nodeworks.script.ProcessingJob
import damien.nodeworks.script.ScriptEngine
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.crafting.CraftingInput
import net.minecraft.world.item.crafting.RecipeType
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.slf4j.LoggerFactory

/**
 * The Crafting Core's side of [CraftScheduler]. Translates abstract [Operation]s into
 * real effects on network storage, the CPU buffer, and processing-set handlers.
 *
 * Async state for in-progress [Operation.Process] ops is held in [processState] and
 * cleared on cancellation or plan completion. The scheduler re-invokes
 * [execute] each tick for in-progress ops, this class reports [OpResult.InProgress]
 * until the underlying pending job completes.
 *
 * Throttle is hardcoded to [DEFAULT_THROTTLE] (produces op cost 0, ops chain
 * within the same tick, preserving existing craft timing). A future change will
 * replace this with a real computation from heat/cooling/substrate state.
 */
class CpuOpExecutor(private val cpu: CraftingCoreBlockEntity) : CraftScheduler.OpExecutor {

    private val logger = LoggerFactory.getLogger("nodeworks-cpu-executor")

    /** Per-op async state for Process ops currently waiting on their `job:pull` callbacks.
     *  [handler] and [luaArgs] are null/empty for resume-path entries that never invoke
     *  the handler (items are already in the machine, we only poll). */
    private data class ProcessState(
        val pending: CraftingHelper.PendingHandlerJob,
        val processingJob: damien.nodeworks.script.ProcessingJob,
        val handler: org.luaj.vm2.LuaFunction?,
        val luaArgs: List<org.luaj.vm2.LuaValue>,
        val scheduler: damien.nodeworks.script.SchedulerImpl
    )
    private val processState = mutableMapOf<Int, ProcessState>()

    /** This CPU as a handler-claim owner, dimension included. */
    private val owner: net.minecraft.core.GlobalPos
        get() = net.minecraft.core.GlobalPos.of(
            cpu.level?.dimension() ?: net.minecraft.world.level.Level.OVERWORLD, cpu.blockPos,
        )

    /** Per-op batch progress for Process ops that represent multiple handler invocations
     *  (e.g. a "smelt 5 iron" op cycles through 5 single-batch invocations internally).
     *  Separate from [processState] because state gets rebuilt each invocation while this
     *  persists across them. */
    private val processBatchProgress = mutableMapOf<Int, BatchProgress>()

    /** Op IDs whose handler invocation is currently active (waiting on async pulls or
     *  mid-batch). Read by the GUI sync to highlight in-progress tree nodes. */
    val activeProcessOpIds: Set<Int> get() = processBatchProgress.keys
    private data class BatchProgress(
        val totalBatches: Long,
        var batchesDone: Long,
        /** Inputs consumed per batch (aggregated from the op's declared total inputs). */
        val perBatchInputs: List<Pair<String, Long>>,
        /** Output produced per batch (aggregated from api.outputs). */
        val outputItemId: String,
        val outputPerBatch: Long,
        /** Real number of recipe-batches the request decomposes into. Equals
         *  [totalBatches] for serial APIs; for parallel APIs [totalBatches]
         *  is 1 while [batches] still carries the true count. Scale
         *  bulk-output overrides by this, not [totalBatches]. */
        val batches: Long,
        /** "Metadata: Any" inputs whose copies differ too much for one handler call to
         *  take each input from a single kind: the op then runs one batch per call, like
         *  a serial recipe, and each call picks kinds that cover it. */
        val split: Boolean = false,
        val bankWait: BankWait = BankWait(),
    )

    /** Cumulative handler retries per op, survives across [processState] entries being
     *  added/removed each retry cycle so the cap is on TOTAL attempts for the op. */
    private val processRetries = mutableMapOf<Int, Int>()

    /** Seconds between handler retries when inputs went unmoved. One second feels like
     *  "the CPU is waiting for something" without being laggy. */
    private val RETRY_BACKOFF_TICKS = 20L

    /** How long an op steps aside when its handler block is busy with another op. */
    private val HANDLER_BUSY_BACKOFF_TICKS = 5L

    /** Per-op retry cap. Read live from the Network Controller for this CPU's network so
     *  players can tune it in the Controller GUI without a server restart. Falls back to
     *  50 if no Controller is reachable (legacy default). */
    private fun maxHandlerRetries(): Int {
        val lvl = cpu.level ?: return 50
        return damien.nodeworks.render.NodeConnectionRenderer
            .findController(lvl, cpu.blockPos)?.handlerRetryLimit ?: 50
    }

    /** Caller-supplied completion listeners. Not persisted, on world reload resumed
     *  plans complete silently (the caller's session is gone anyway). */
    private val completionListeners = mutableMapOf<CraftPlan, (Boolean) -> Unit>()

    /** Called by [CraftingCoreBlockEntity.submitCraft] to register a completion callback.
     *  Fires exactly once when the plan reaches DONE or FAILED. */
    fun registerCompletionListener(plan: CraftPlan, onComplete: (Boolean) -> Unit) {
        completionListeners[plan] = onComplete
    }

    /** Told the running total of root items moved to storage ahead of the plan's end,
     *  after each trickle. Removed with the completion listener on either exit. */
    private val progressListeners = mutableMapOf<CraftPlan, (Long) -> Unit>()

    fun registerProgressListener(plan: CraftPlan, onProgress: (Long) -> Unit) {
        progressListeners[plan] = onProgress
    }

    /**
     * Finished root items leave the buffer for storage while the plan still runs, so a
     * long processing craft hands items over one by one instead of all at the end. Only
     * the root item is moved, only up to what the trailing Deliver would move, and only
     * for a plan in which no other op consumes the root item, since those ops need the
     * buffer to hold it. The Deliver then moves whatever is left.
     *
     * A move runs when a full stack waits, or when [TRICKLE_INTERVAL] ticks passed and
     * anything waits. It inserts into the card that took the last move first and walks
     * the network only on a miss, so the cost does not grow with the network. When even
     * the walk places nothing storage is full for this item, and the next attempt waits
     * twice as long, up to [TRICKLE_MAX_BACKOFF], so a full network is not rescanned every
     * second. Items storage refuses stay in the buffer.
     */
    private class TrickleState(val plan: CraftPlan, val deliver: Operation.Deliver, val maxStack: Int) {
        var nextDueTick = 0L
        var backoff = TRICKLE_INTERVAL
        var home: damien.nodeworks.network.CardSnapshot? = null
        /** Where [home] is mounted, read from the snapshot when it is chosen. A card's
         *  face can be overridden by the player, so the Node is not derived from it. */
        var homeNodePos: BlockPos? = null
        var homeSide: net.minecraft.core.Direction? = null
        var lastMoveTick = Long.MIN_VALUE / 2
        /** Last tick a move went through the priority walk, see [resolveHome]. */
        var lastWalkTick = Long.MIN_VALUE / 2
        /** Highest priority among cards that take the root item, see [resolveHome]. */
        var topPriority = Int.MIN_VALUE
        var topPriorityTick = Long.MIN_VALUE / 2
    }

    /** Remembers [card] as the home with the Node and side it sits on, or forgets the
     *  home when the snapshot does not list it. */
    private fun setHome(state: TrickleState, card: damien.nodeworks.network.CardSnapshot, snapshot: damien.nodeworks.network.NetworkSnapshot) {
        for (node in snapshot.nodes) {
            for ((side, cards) in node.sides) {
                if (cards.any { it === card }) {
                    state.home = card
                    state.homeNodePos = node.pos
                    state.homeSide = side
                    return
                }
            }
        }
        state.home = null
    }

    /** The card a move tries before the walk, with its storage resolved once. [usable]
     *  drops to false when it refuses, so the rest of the move does not retry it. */
    private class HomeTarget(val card: damien.nodeworks.network.CardSnapshot, val storage: damien.nodeworks.platform.ItemStorageHandle) {
        var usable = true
    }

    /** One move's shared target, replaced when the walk finds a new card. */
    private class MoveContext(val now: Long, var home: HomeTarget?)

    private fun clearHome(state: TrickleState) {
        state.home = null
        state.homeNodePos = null
        state.homeSide = null
    }

    /** The network's inventory cache for the running plan, resolved once per plan with the
     *  one discovery walk the Deliver already paid, so pulls and trickles can report their
     *  moves without a walk each. */
    private var planCache: damien.nodeworks.script.NetworkInventoryCache? = null
    private var planCacheFor: CraftPlan? = null

    private fun cacheForPlan(lvl: ServerLevel, plan: CraftPlan): damien.nodeworks.script.NetworkInventoryCache {
        if (planCacheFor === plan) planCache?.let { return it }
        val c = damien.nodeworks.script.NetworkInventoryCache.getOrCreate(lvl, cpu.blockPos)
        planCache = c
        planCacheFor = plan
        return c
    }

    /**
     * The remembered card, when it is still worth trying first. Its settings are read
     * live from its Node each move, so a priority or filter the player changed since the
     * card was chosen applies to the next move, and a card that is gone is forgotten.
     * Only a card that still takes [stack] is used. A card below the highest priority
     * that takes the item is still used, since the walk that chose it found every card
     * above it full, but once per [TRICKLE_PRIORITY_RECHECK] a move goes through the walk
     * again so a higher card that has freed up takes over. Null sends the move through
     * the walk.
     */
    private fun resolveHome(
        state: TrickleState,
        lvl: ServerLevel,
        snapshot: damien.nodeworks.network.NetworkSnapshot,
        channel: damien.nodeworks.network.ChannelFilter,
        stack: ItemStack,
        now: Long,
    ): HomeTarget? {
        val home = state.home ?: return null
        val nodePos = state.homeNodePos
        val side = state.homeSide
        val remembered = home.capability as? damien.nodeworks.card.StorageSideCapability
        if (nodePos == null || side == null || remembered == null || !lvl.isLoaded(nodePos)) {
            clearHome(state)
            return null
        }
        val node = lvl.getBlockEntity(nodePos) as? damien.nodeworks.block.entity.NodeBlockEntity
        if (node == null || node.networkId != snapshot.networkId) {
            clearHome(state)
            return null
        }
        val info = node.getSideCapabilities(side).firstOrNull { it.slotIndex == home.slotIndex }
        val cap = info?.capability as? damien.nodeworks.card.StorageSideCapability
        if (cap == null || cap.adjacentPos != remembered.adjacentPos) {
            clearHome(state)
            return null
        }
        val live = damien.nodeworks.network.CardSnapshot(cap, info.alias, info.slotIndex, info.channel)
        state.home = live
        val registries = lvl.registryAccess()
        if (!channel.matches(live.channel) || !cap.acceptsItem(stack, registries)) {
            clearHome(state)
            return null
        }
        // Priorities change rarely, by a player clicking a card, so the top is re-read
        // once an interval. Cards come sorted by priority, so the first taker is the top.
        if (now - state.topPriorityTick >= TRICKLE_INTERVAL) {
            state.topPriorityTick = now
            state.topPriority = snapshot.storageCards.firstOrNull { card ->
                val c = card.capability as? damien.nodeworks.card.StorageSideCapability
                c != null && channel.matches(card.channel) && c.acceptsItem(stack, registries)
            }?.let { (it.capability as damien.nodeworks.card.StorageSideCapability).priority } ?: Int.MIN_VALUE
        }
        if (cap.priority < state.topPriority && now - state.lastWalkTick >= TRICKLE_PRIORITY_RECHECK) return null
        val storage = NetworkStorageHelper.getStorage(lvl, live) ?: run {
            clearHome(state)
            return null
        }
        return HomeTarget(live, storage)
    }

    /** State for the running plan, or null when it does not trickle. Rebuilt when the
     *  running plan changes, which also covers a plan resumed from NBT. */
    private var trickle: TrickleState? = null
    private var trickleResolvedFor: CraftPlan? = null

    private fun trickleStateFor(plan: CraftPlan): TrickleState? {
        if (trickleResolvedFor === plan) return trickle
        trickleResolvedFor = plan
        trickle = buildTrickleState(plan)
        return trickle
    }

    private fun buildTrickleState(plan: CraftPlan): TrickleState? {
        if (plan.omitDeliver) return null
        val root = plan.rootItemId
        val deliver = plan.ops.firstOrNull { it is Operation.Deliver && it.id in plan.terminalOpIds && it.itemId == root }
            as? Operation.Deliver ?: return null
        val rootConsumed = plan.ops.any { op ->
            when (op) {
                is Operation.Execute -> op.recipe.any { it == root }
                is Operation.Process -> op.inputs.any { it.first == root }
                else -> false
            }
        }
        if (rootConsumed) return null
        val item = Identifier.tryParse(root)?.let { BuiltInRegistries.ITEM.getValue(it) } ?: return null
        return TrickleState(plan, deliver, item.getDefaultMaxStackSize())
    }

    private fun runTrickle() {
        val plan = cpu.scheduler.currentPlan
        if (plan == null) {
            trickle = null
            trickleResolvedFor = null
            return
        }
        val state = trickleStateFor(plan) ?: return
        val deliver = state.deliver
        val remaining = deliver.amount - deliver.delivered
        if (remaining <= 0L) return
        // Only the plain bucket moves early, read and removed by its own key, so a
        // variant of the root item waiting in the buffer is never swapped for a plain
        // copy. The Deliver treats a variant-only buffer the way it always has.
        val plainKey = damien.nodeworks.script.BufferKey.Key(deliver.itemId, "")
        val inBuffer = cpu.getBufferCount(plainKey)
        if (inBuffer <= 0L) return
        val lvl = cpu.level as? ServerLevel ?: return
        val now = lvl.gameTime
        val fullStackWaiting = inBuffer >= state.maxStack && state.backoff == TRICKLE_INTERVAL &&
            now - state.lastMoveTick >= TRICKLE_MIN_GAP
        if (now < state.nextDueTick && !fullStackWaiting) return
        val template = cpu.getBufferTemplate(plainKey)?.takeIf { !it.isEmpty } ?: return
        val snapshot = snapshotForTick(lvl)
        val cache = cacheForPlan(lvl, plan)
        val ctx = MoveContext(now, resolveHome(state, lvl, snapshot, deliver.outputChannel, template, now))
        var moved = 0L
        var want = minOf(inBuffer, remaining)
        damien.nodeworks.platform.MoveDeadline.within(TRICKLE_BUDGET_NANOS) {
            var stacks = 0
            while (want > 0L && stacks < TRICKLE_MAX_STACKS) {
                val batch = minOf(want, state.maxStack.toLong()).toInt()
                // Insert first, then take what landed out of the buffer, so storage
                // refusing costs nothing and drops nothing.
                val inserted = insertToStorage(template.copyWithCount(batch), lvl, snapshot, deliver.outputChannel, state, cache, ctx)
                if (inserted <= 0) break
                val taken = cpu.removeFromBuffer(plainKey, inserted.toLong())
                moved += taken
                want -= taken
                stacks++
                if (taken < inserted) break
                if (damien.nodeworks.platform.MoveDeadline.expired()) break
            }
        }
        if (moved > 0L) {
            deliver.delivered += moved
            cpu.setChanged()
            state.backoff = TRICKLE_INTERVAL
            state.lastMoveTick = now
            progressListeners[plan]?.invoke(deliver.delivered)
        } else {
            state.backoff = minOf(state.backoff * 2, TRICKLE_MAX_BACKOFF)
        }
        state.nextDueTick = now + state.backoff
    }

    /** Inserts [stack] into network storage on [channel]. The move's home card is tried
     *  first while it keeps taking, the walk runs on a miss and the card it lands on
     *  becomes the home for the rest of this move and the next. Returns what landed. */
    private fun insertToStorage(
        stack: ItemStack,
        lvl: ServerLevel,
        snapshot: damien.nodeworks.network.NetworkSnapshot,
        channel: damien.nodeworks.network.ChannelFilter,
        state: TrickleState?,
        cache: damien.nodeworks.script.NetworkInventoryCache?,
        ctx: MoveContext,
    ): Int {
        val home = ctx.home?.takeIf { it.usable }
        var landed = 0
        if (home != null) {
            val inserted = PlatformServices.storage.insertItemStack(home.storage, stack.copy())
            if (inserted > 0) {
                val itemId = BuiltInRegistries.ITEM.getKey(stack.item)?.toString()
                if (itemId != null && cache != null) {
                    cache.onInserted(itemId, !stack.componentsPatch.isEmpty, inserted.toLong(), stack.componentsPatch)
                    cache.onChannelDelta(home.card.channel, itemId, stack.componentsPatch, inserted.toLong())
                }
                if (inserted >= stack.count) return inserted
                landed = inserted
            }
            home.usable = false
        }
        val rest = stack.copyWithCount(stack.count - landed)
        state?.lastWalkTick = ctx.now
        val walked = NetworkStorageHelper.insertItemStack(lvl, snapshot, rest, cache, channel, onPlaced = { card ->
            if (state != null) setHome(state, card, snapshot)
            val storage = NetworkStorageHelper.getStorage(lvl, card)
            ctx.home = if (storage != null) HomeTarget(card, storage) else null
        })
        return landed + walked
    }

    /** Read live from the CPU so heat/cooling changes (placing/breaking Stabilizers) take
     *  effect immediately. Falls back to [DEFAULT_THROTTLE] when the CPU isn't formed. */
    override val currentThrottle: Float
        get() = if (cpu.isFormed) cpu.throttle.coerceAtLeast(CpuRules.THROTTLE_FLOOR)
                else DEFAULT_THROTTLE

    /** Snapshot cached for the duration of one [CraftScheduler.tick]. Every op in the
     *  tick (and the post-loop completion / failure handlers) shares one discovery walk
     *  instead of redoing the BFS per call. The cache is null between ticks and outside
     *  the tick lifecycle (e.g. when [onPlanFailed] fires from [CraftScheduler.cancelAll]),
     *  in which case [snapshotForTick] falls back to a one-off discovery. */
    private var cachedSnapshot: damien.nodeworks.network.NetworkSnapshot? = null
    private var insideTick = false

    override fun onTickStart() {
        insideTick = true
        // Discovery is deferred to the first [snapshotForTick] call, idle ticks (state
        // != RUNNING and no completion handlers fire) pay nothing.
    }

    override fun onTickEnd() {
        runTrickle()
        cachedSnapshot = null
        insideTick = false
    }

    /** Resolve the network snapshot for the current tick. Inside a tick the result is
     *  cached, every later call in the same tick reuses it. Outside the tick lifecycle
     *  (e.g. [onPlanFailed] from [CraftScheduler.cancelAll], which runs synchronously
     *  outside [tick]), we discover live each call so callers stay correct. */
    private fun snapshotForTick(lvl: ServerLevel): damien.nodeworks.network.NetworkSnapshot {
        if (insideTick) {
            cachedSnapshot?.let { return it }
            val fresh = NetworkDiscovery.discoverNetwork(lvl, cpu.blockPos)
            cachedSnapshot = fresh
            return fresh
        }
        return NetworkDiscovery.discoverNetwork(lvl, cpu.blockPos)
    }

    override fun execute(op: Operation): CraftScheduler.OpResult {
        val lvl = cpu.level as? ServerLevel
            ?: return CraftScheduler.OpResult.Failed("No server level")

        val snapshot = snapshotForTick(lvl)

        val result = try {
            when (op) {
                is Operation.Pull -> executePull(op, lvl, snapshot)
                is Operation.Process -> executeProcess(op, lvl, snapshot)
                is Operation.Execute -> executeExecute(op, lvl)
                is Operation.Deliver -> executeDeliver(op, lvl, snapshot)
            }
        } catch (e: Exception) {
            logger.warn("Op {} execution threw: {}", op, e.message, e)
            CraftScheduler.OpResult.Failed("Executor threw: ${e.message}")
        }
        // A finished op holds no handler. A claim held over a reload waits on a job that
        // never completes by itself, and would keep the handler from this CPU's other ops.
        if (op is Operation.Process && (result is CraftScheduler.OpResult.Completed || result is CraftScheduler.OpResult.Failed)) {
            HandlerReservations.release(owner, op.id)
        }
        return result
    }

    // =====================================================================
    // Pull, network storage → buffer
    // =====================================================================

    private fun executePull(
        op: Operation.Pull,
        lvl: ServerLevel,
        snapshot: damien.nodeworks.network.NetworkSnapshot
    ): CraftScheduler.OpResult {
        var remaining = op.amount
        // Variant-aware pull: when the op was generated with a specific
        // componentsHash, walk storage with a stack predicate that matches
        // both itemId AND hash. Without this filter a Strength Potion Pull
        // would pick up any first-found potion variant and the Process op's
        // feasibility check (which keys on the recipe's variant bucket) would
        // fail. Plain Pulls (empty hash) match by itemId, plain or worn copies only.
        val variantSensitive = op.componentsHash.isNotEmpty() || op.exactVariant
        // "Metadata: Any" and plain Pulls walk storage twice, plain copies first, so a worn
        // or data copy (each its own buffer type) is only taken when the plain ones run out.
        val passes = if (op.metadataAny || !variantSensitive) 2 else 1
        for (pass in 0 until passes) {
            for (card in NetworkStorageHelper.getStorageCards(snapshot)) {
                if (remaining <= 0L) break
                val storage = NetworkStorageHelper.getStorage(lvl, card) ?: continue
                val extractedStacks = if (op.metadataAny) {
                    // Metadata: Any, any copy of the item whatever data it carries, kept as it
                    // is so a craft that fails hands it back unchanged. The first pass takes plain
                    // copies from every storage, they share one buffer type, and only the second
                    // takes copies with data. A worn copy only when the consuming step can use wear.
                    PlatformServices.storage.extractStacksByPredicate(storage, { stack ->
                        BuiltInRegistries.ITEM.getKey(stack.item)?.toString() == op.itemId &&
                            (op.metadataAnyWorn || !stack.isDamaged) &&
                            (pass == 1 || stack.componentsPatch.size() == 0)
                    }, remaining)
                } else if (variantSensitive) {
                    PlatformServices.storage.extractStacksByPredicate(storage, { stack ->
                        val sid = BuiltInRegistries.ITEM.getKey(stack.item)?.toString()
                        sid == op.itemId && damien.nodeworks.script.BufferKey.componentsHash(stack) == op.componentsHash
                    }, remaining)
                } else {
                    // A plain Pull takes only plain or worn copies, the ones Execute can use.
                    // An enchanted or renamed copy is the player's own and stays in storage.
                    PlatformServices.storage.extractStacksByPredicate(storage, { stack ->
                        damien.nodeworks.script.BufferKey.isPlainOrWorn(stack) &&
                            (pass == 1 || stack.componentsPatch.size() == 0) &&
                            BuiltInRegistries.ITEM.getKey(stack.item)?.toString()
                                ?.let { CardHandle.matchesFilter(it, op.itemId) } == true
                    }, remaining)
                }
                for ((index, stack) in extractedStacks.withIndex()) {
                    if (stack.isEmpty) continue
                    val amount = stack.count.toLong()
                    // Read before the buffer takes the stack, an emptied stack reports nothing.
                    val pulledId = BuiltInRegistries.ITEM.getKey(stack.item)?.toString()
                    val pulledPatch = stack.componentsPatch
                    if (!cpu.addToBuffer(stack, amount)) {
                        // Buffer refused, this shouldn't happen if feasibility passed,
                        // but if it does, put this stack and every stack extracted with it
                        // back, components and all, and fail cleanly.
                        for (later in index until extractedStacks.size) {
                            val rest = extractedStacks[later]
                            if (!rest.isEmpty) tryReturnStackToStorage(rest, rest.count.toLong(), lvl, snapshot)
                        }
                        return CraftScheduler.OpResult.Failed(
                            "Buffer refused $amount ${op.itemId} (full)"
                        )
                    }
                    // The grid shows the pull at once instead of after the next poll.
                    if (pulledId != null) {
                        val cache = cpu.scheduler.currentPlan?.let { cacheForPlan(lvl, it) }
                        cache?.onExtracted(pulledId, !pulledPatch.isEmpty, amount, pulledPatch)
                        cache?.onChannelDelta(card.channel, pulledId, pulledPatch, -amount)
                    }
                    remaining -= amount
                }
            }
        }
        return if (remaining == 0L) {
            CraftScheduler.OpResult.Completed
        } else {
            CraftScheduler.OpResult.Failed(
                "Pulled ${op.amount - remaining} of ${op.itemId}, ${remaining} still missing"
            )
        }
    }

    // =====================================================================
    // Execute, vanilla-style 3x3 crafting inside the buffer
    // =====================================================================

    /** Include the component selector when two tiers share a registry id. A mod's
     *  display or codec failure must never interfere with returning ingredients. */
    private fun describeStack(stack: ItemStack, lvl: ServerLevel): String {
        val id = BuiltInRegistries.ITEM.getKey(stack.item).toString()
        val name = runCatching { stack.hoverName.string }.getOrDefault(id)
        val selector = runCatching { damien.nodeworks.script.FilterRule.format(stack, lvl.registryAccess()) }
            .getOrDefault(id)
        return "${name.take(96)} (${selector.take(256)})"
    }

    private fun executeExecute(
        op: Operation.Execute,
        lvl: ServerLevel
    ): CraftScheduler.OpResult {
        val recipeManager = lvl.recipeAccess() ?: return CraftScheduler.OpResult.Failed("No recipe manager")

        // The grid as stacks. A slot kept with components is that variant, every other
        // slot is the plain item of its id, which is also how older plans read.
        val items = ArrayList<ItemStack>(op.recipe.size)
        for ((slot, itemId) in op.recipe.withIndex()) {
            if (itemId.isEmpty()) {
                items.add(ItemStack.EMPTY)
                continue
            }
            val id = Identifier.tryParse(itemId)
                ?: return CraftScheduler.OpResult.Failed("Bad item id in recipe: $itemId")
            val item = BuiltInRegistries.ITEM.getValue(id)
                ?: return CraftScheduler.OpResult.Failed("Unknown item in recipe: $itemId")
            val kept = op.recipeStacks.getOrNull(slot)
            items.add(if (kept != null && !kept.isEmpty && kept.item === item) kept.copyWithCount(1) else ItemStack(item, 1))
        }
        // What each slot takes from the buffer, a variant bucket for a slot kept with
        // components and the plain bucket for the rest.
        val slotKeys: List<damien.nodeworks.script.BufferKey.Key?> =
            items.map { if (it.isEmpty) null else damien.nodeworks.script.BufferKey.of(it) }
        val ingredientCounts = mutableMapOf<damien.nodeworks.script.BufferKey.Key, Int>()
        for (key in slotKeys) if (key != null) ingredientCounts.merge(key, 1, Int::plus)
        val craftingInput = CraftingInput.of(3, 3, items)
        val recipeHolder = recipeManager
            .getRecipeFor(RecipeType.CRAFTING, craftingInput, lvl)
            .orElse(null)
            ?: return CraftScheduler.OpResult.Failed("No crafting recipe matched")
        val expected = recipeHolder.value().assemble(craftingInput)
        if (expected.isEmpty) {
            return CraftScheduler.OpResult.Failed("Recipe assemble returned empty")
        }
        val expectedItemId = BuiltInRegistries.ITEM.getKey(expected.item)?.toString()
            ?: return CraftScheduler.OpResult.Failed("Could not resolve output item id")

        // Derive executions from desired output count and this recipe's per-batch output.
        // Planner sets outputCount = requested total, we divide by expected.count (e.g. 9 for
        // ingot→nuggets) so a craft of 9 nuggets via a 1→9 recipe runs the recipe once, not
        // nine times.
        val perBatch = expected.getCount().coerceAtLeast(1).toLong()
        val desired = op.outputCount.coerceAtLeast(1L)
        val executions = ((desired + perBatch - 1) / perBatch).coerceAtLeast(1L)
        // What a recipe hands back, like an empty bucket or a worn crystal. A leftover that is
        // one of the recipe's own ingredients is used again by the next craft, the way it stays
        // in a player's grid. Everything else, and whatever is still held at the end, goes
        // straight to network storage in one pass, so leftovers never fill the CPU buffer.
        val held = mutableMapOf<damien.nodeworks.script.BufferKey.Key, ArrayDeque<ItemStack>>()
        val spare = LinkedHashMap<damien.nodeworks.script.BufferKey.Key, Pair<ItemStack, Long>>()
        fun keepLeftover(stack: ItemStack) {
            if (stack.isEmpty) return
            val key = damien.nodeworks.script.BufferKey.of(stack)
            val prev = spare[key]
            spare[key] = (prev?.first ?: stack.copyWithCount(1)) to ((prev?.second ?: 0L) + stack.count)
        }
        // Ingredients taken for the craft in progress, returned if anything throws before it lands.
        var inHand: Array<ItemStack?>? = null
        var inStandby: Array<ItemStack?>? = null
        // Fresh ingredients a craft in this op used that the recipe gave nothing back for. Only
        // an empty answer is ever reused, and only for the exact same stacks, so skipping the
        // lookup can never invent a leftover or drop one the recipe would have given.
        var noLeftoversFor: List<ItemStack?>? = null
        val anyDataFor = anyDataIngredients(op)
        try {
            var done = 0L
            while (done < executions) {
                // Real stacks per slot, so leftovers come from the actual item (a crystal keeps its wear).
                val taken = arrayOfNulls<ItemStack>(op.recipe.size)
                // Slots holding a worn copy or a reused leftover rather than a fresh one.
                val worn = BooleanArray(op.recipe.size)
                // Fresh copies taken alongside a reused leftover, see below.
                val standby = arrayOfNulls<ItemStack>(op.recipe.size)
                inHand = taken
                inStandby = standby
                fun underflow(slot: Int, ing: damien.nodeworks.script.BufferKey.Key): CraftScheduler.OpResult {
                    val had = taken.indices.count { slotKeys[it] == ing && taken[it] != null }
                    inHand = null
                    inStandby = null
                    for (s in taken) if (s != null) keepLeftover(s)
                    for (s in standby) if (s != null) keepLeftover(s)
                    return CraftScheduler.OpResult.Failed(
                        "Missing ingredient while crafting ${describeStack(expected, lvl)}. " +
                            "Needed ${ingredientCounts[ing]} × ${describeStack(items[slot], lvl)}, had $had"
                    )
                }
                for ((slot, ing) in slotKeys.withIndex()) {
                    if (ing == null) continue
                    val reused = held[ing]?.removeFirstOrNull()
                    if (reused != null) {
                        taken[slot] = reused
                        worn[slot] = true
                        // Still take the fresh copy planned for this craft, so the buffer drains as it
                        // would without reuse and spare copies never crowd out the outputs. It goes to
                        // storage, unless the reused one is turned down below and it is used instead.
                        standby[slot] = takeIngredient(ing, allowWorn = false)?.first
                        continue
                    }
                    val (stack, fresh) = takeIngredient(ing, allowWorn = true, anyData = anyDataFor(ing.itemId))
                        ?: return underflow(slot, ing)
                    taken[slot] = stack
                    worn[slot] = !fresh
                }
                // The output was worked out from fresh ingredients. If a worn copy would change it,
                // like repairing damaged tools, those slots take fresh copies instead.
                if (worn.any { it } && !craftsAsPlanned(recipeHolder.value(), taken, expected, lvl)) {
                    for ((slot, ing) in slotKeys.withIndex()) {
                        if (ing == null || !worn[slot]) continue
                        taken[slot]?.let { keepLeftover(it) }
                        taken[slot] = null
                        taken[slot] = standby[slot]?.also { standby[slot] = null }
                            ?: takeIngredient(ing, allowWorn = false)?.first
                            ?: return underflow(slot, ing)
                    }
                }
                for (i in standby.indices) {
                    standby[i]?.let { keepLeftover(it) }
                    standby[i] = null
                }
                inStandby = null
                // A copy with data in the grid ("Metadata: Any") can change the result, an
                // upgrade that carries enchantments over, so the result is worked out from
                // the real stacks. Plain grids keep the planned result.
                val carriesData = taken.any { it != null && !damien.nodeworks.script.BufferKey.isPlainOrWorn(it) }
                val actual = if (!carriesData) expected else try {
                    // The recipe must accept the real stacks before it builds anything: some
                    // recipes build happily from input they'd refuse, like a shield that
                    // already has a pattern, and would overwrite its data.
                    val realInput = CraftingInput.of(3, 3, taken.map { it?.copy() ?: ItemStack.EMPTY })
                    if (!recipeHolder.value().matches(realInput, lvl)) ItemStack.EMPTY
                    else recipeHolder.value().assemble(realInput)
                } catch (e: Exception) {
                    logger.warn("Craft of {} with item data threw: {}", expectedItemId, e.message)
                    ItemStack.EMPTY
                }
                if (actual.isEmpty || actual.item !== expected.item) {
                    inHand = null
                    for (s in taken) if (s != null) keepLeftover(s)
                    return CraftScheduler.OpResult.Failed(
                        "Recipe for $expectedItemId did not accept an ingredient with its item data"
                    )
                }
                val output = actual.copyWithCount(expected.getCount())
                // A variant requested by the next step must land under the same key as
                // a storage pull, even if its own ingredients were all plain. A plain
                // request still uses the plain bucket unless the inputs changed the result.
                val changed = carriesData && !ItemStack.isSameItemSameComponents(actual, expected)
                val landed = cpu.addCraftedToBuffer(expectedItemId, output, output.count.toLong(), op.variantOutput || changed)
                inHand = null
                if (!landed) {
                    for (s in taken) if (s != null) keepLeftover(s)
                    return CraftScheduler.OpResult.Failed(
                        "Buffer refused crafted $expectedItemId x${output.getCount()}"
                    )
                }
                val allFresh = worn.none { it }
                val leftovers: List<ItemStack> = if (allFresh && noLeftoversFor?.let { sameStacks(it, taken) } == true) {
                    emptyList()
                } else {
                    // Copied before asking, in case a recipe changes its input stacks.
                    val asked = if (allFresh) taken.map { it?.copy() } else null
                    val result = try {
                        recipeHolder.value().getRemainingItems(CraftingInput.of(3, 3, taken.map { it ?: ItemStack.EMPTY }))
                    } catch (e: Exception) {
                        logger.warn("Leftovers for {} threw, none kept: {}", expectedItemId, e.message)
                        null
                    }
                    // A throw is not an answer, so only a real empty result is remembered.
                    if (asked != null && result != null && result.all { it.isEmpty }) noLeftoversFor = asked
                    result ?: emptyList()
                }
                for (left in leftovers) {
                    if (left.isEmpty) continue
                    // Back to its own variant slot when the recipe has one, else to a plain
                    // slot of the same item, where a worn copy is as welcome as it always was.
                    val leftKey = damien.nodeworks.script.BufferKey.of(left)
                    val slotKey = if (leftKey in ingredientCounts) leftKey
                        else ingredientCounts.keys.firstOrNull { it.isPlain && it.itemId == leftKey.itemId }
                    if (slotKey != null) held.getOrPut(slotKey) { ArrayDeque() }.addLast(left)
                    else keepLeftover(left)
                }
                done++
            }
            return CraftScheduler.OpResult.Completed
        } finally {
            inHand?.forEach { if (it != null) keepLeftover(it) }
            inStandby?.forEach { if (it != null) keepLeftover(it) }
            for (stacks in held.values) for (s in stacks) keepLeftover(s)
            if (spare.isNotEmpty()) {
                val snap = snapshotForTick(lvl)
                for ((template, count) in spare.values) tryReturnStackToStorage(template, count, lvl, snap)
            }
        }
    }

    /** True when [taken] still matches [recipe] and crafts exactly [expected]. */
    private fun craftsAsPlanned(
        recipe: net.minecraft.world.item.crafting.CraftingRecipe,
        taken: Array<ItemStack?>,
        expected: ItemStack,
        lvl: ServerLevel,
    ): Boolean = try {
        val input = CraftingInput.of(3, 3, taken.map { it ?: ItemStack.EMPTY })
        recipe.matches(input, lvl) && recipe.assemble(input).let {
            it.count == expected.count && ItemStack.isSameItemSameComponents(it, expected)
        }
    } catch (e: Exception) {
        false
    }

    /** One item for [slotKey] out of the buffer as a real stack, paired with true when it is
     *  a fresh copy. Its own bucket goes first, then, for a plain slot with [allowWorn], a
     *  copy that differs only by wear, so a worn crystal back in storage still crafts. A
     *  renamed or enchanted copy is never used up, and a slot kept with components takes
     *  that variant alone. */
    private fun takeIngredient(
        slotKey: damien.nodeworks.script.BufferKey.Key,
        allowWorn: Boolean,
        /** "Metadata: Any": any copy of the item, data and all, copies with data first. */
        anyData: Boolean = false,
    ): Pair<ItemStack, Boolean>? {
        val itemId = slotKey.itemId
        fun takeData(): Pair<ItemStack, Boolean>? {
            // Counted as fresh: the craft's real result is worked out from it below.
            for ((key, entry) in cpu.bufferState.contents()) {
                if (key.itemId != itemId || key.isPlain) continue
                if (damien.nodeworks.script.BufferKey.isPlainOrWorn(entry.template.componentsPatch)) continue
                takeOne(key, itemId)?.let { return it to true }
            }
            return null
        }
        // "Metadata: Any" uses copies with data first. Those were only pulled for Any steps,
        // while the plain copies may be what an Exact step of the same craft is waiting on.
        if (anyData && slotKey.isPlain) takeData()?.let { return it }
        takeOne(slotKey, itemId)?.let { return it to true }
        if (!slotKey.isPlain) return null
        if (allowWorn) {
            for ((key, entry) in cpu.bufferState.contents()) {
                if (key.itemId != itemId || key.isPlain) continue
                val patch = entry.template.componentsPatch
                if (patch.size() == 0 || !damien.nodeworks.script.BufferKey.isPlainOrWorn(patch)) continue
                takeOne(key, itemId)?.let { return it to false }
            }
        }
        return null
    }

    /** Item ids an Execute may take in any copy, data and all: every ingredient of a
     *  "Metadata: Any" Instruction Set, and any ingredient another step of this plan
     *  crafts with "Metadata: Any", whose results keep the data their recipe gives them. */
    private fun anyDataIngredients(op: Operation.Execute): (String) -> Boolean {
        if (op.metadataAny) return { true }
        val plan = cpu.scheduler.currentPlan ?: return { false }
        val ids = HashSet<String>()
        for (dep in op.dependsOn) {
            val producer = plan.ops.firstOrNull { it.id == dep } as? Operation.Execute ?: continue
            if (producer.metadataAny) ids += producer.outputItemId
        }
        return { it in ids }
    }

    /** One item out of [key]'s bucket as a real stack. Built before removing, so an item that
     *  can't be rebuilt is never taken. */
    private fun takeOne(key: damien.nodeworks.script.BufferKey.Key, itemId: String): ItemStack? {
        if (cpu.getBufferCount(key) <= 0L) return null
        val stack = cpu.getBufferTemplate(key)?.takeIf { !it.isEmpty }?.copyWithCount(1)
            ?: Identifier.tryParse(itemId)?.let { BuiltInRegistries.ITEM.getValue(it) }?.let { ItemStack(it, 1) }
            ?: return null
        if (cpu.removeFromBuffer(key, 1L) < 1L) return null
        return stack
    }

    /** True when both grids hold the same item, components and count in every slot. */
    private fun sameStacks(a: List<ItemStack?>, b: Array<ItemStack?>): Boolean {
        if (a.size != b.size) return false
        for (i in b.indices) {
            val x = a[i]
            val y = b[i]
            if (x == null || y == null) {
                if (x != null || y != null) return false
                continue
            }
            if (x.count != y.count || !ItemStack.isSameItemSameComponents(x, y)) return false
        }
        return true
    }

    // =====================================================================
    // Deliver, buffer → network storage / reserved slot
    // =====================================================================

    private fun executeDeliver(
        op: Operation.Deliver,
        lvl: ServerLevel,
        snapshot: damien.nodeworks.network.NetworkSnapshot
    ): CraftScheduler.OpResult {
        // Whatever the trickle already moved is not owed again.
        val owed = (op.amount - op.delivered).coerceAtLeast(0L)
        if (owed == 0L) return CraftScheduler.OpResult.Completed
        // Read before removing, the bucket goes away once drained.
        val template = cpu.getBufferTemplate(damien.nodeworks.script.BufferKey.Key(op.itemId, ""))
        val inBuffer = cpu.getBufferCount(op.itemId)
        if (inBuffer < owed) {
            return CraftScheduler.OpResult.Failed(
                "Deliver wanted $owed of ${op.itemId} but buffer has $inBuffer"
            )
        }
        val removed = cpu.removeFromBuffer(op.itemId, owed)
        // A result a "Metadata: Any" recipe gave its own data sits in that variant's
        // bucket. Whatever the plain bucket is short of comes from those, each with its
        // own data, so the finished item reaches storage as it was made.
        val variantSegments = ArrayList<Pair<ItemStack, Long>>()
        var short = owed - removed
        if (short > 0L) {
            for ((key, entry) in cpu.bufferState.contents()) {
                if (short <= 0L) break
                if (key.itemId != op.itemId || key.isPlain) continue
                val taken = cpu.removeFromBuffer(key, minOf(short, entry.count))
                if (taken > 0L) {
                    variantSegments += entry.template.copyWithCount(1) to taken
                    short -= taken
                }
            }
        }
        val id = Identifier.tryParse(op.itemId)
            ?: return CraftScheduler.OpResult.Failed("Bad item id: ${op.itemId}")
        val item = BuiltInRegistries.ITEM.getValue(id)
            ?: return CraftScheduler.OpResult.Failed("Unknown item: ${op.itemId}")

        // Update the network's inventory cache as items land so the Inventory
        // Terminal's grid count reflects the post-Deliver storage immediately.
        // Without this, the cache only catches up via its periodic poll, and a
        // queued craft's reserved-row claim subtracted reservations from a
        // stale cache count - displaying 0 stock during the gap until the
        // poll caught up.
        // Update the network's inventory cache as items land so the Inventory
        // Terminal's grid count reflects the post-Deliver storage immediately.
        val deliverCache = damien.nodeworks.script.NetworkInventoryCache.getOrCreate(lvl, cpu.blockPos)
        val state = trickle?.takeIf { it.deliver === op }
        val sample = template?.takeIf { it.item == item }?.copyWithCount(1) ?: ItemStack(item)
        val ctx = MoveContext(lvl.gameTime, state?.let { resolveHome(it, lvl, snapshot, op.outputChannel, sample, lvl.gameTime) })
        var droppedCount = 0L
        val plainTemplate = template?.takeIf { it.item == item } ?: ItemStack(item)
        val segments = listOf(plainTemplate to removed) + variantSegments
        for ((segTemplate, segCount) in segments) {
            var remaining = segCount
            while (remaining > 0L) {
                val batch = minOf(remaining, item.getDefaultMaxStackSize().toLong()).toInt()
                val stack = segTemplate.copyWithCount(batch)
                val inserted = insertToStorage(stack, lvl, snapshot, op.outputChannel, state, deliverCache, ctx)
                if (inserted == 0) {
                    // Network storage refused, drop the batch on the ground so the finished
                    // items aren't destroyed, and track how many we had to drop. We still fail
                    // the op after the loop so the player gets a visible error (same flow as
                    // any other craft failure: onPlanFailed → cpu.lastFailureReason + chat).
                    // The CPU goes back to IDLE and can accept new crafts, so the failure is
                    // surfacing only, not locking the CPU.
                    logger.warn(
                        "Deliver: network storage refused {}, dropping {} in-world at {}",
                        op.itemId, batch, cpu.blockPos
                    )
                    val dropStack = stack.copy()
                    net.minecraft.world.Containers.dropItemStack(
                        lvl, cpu.blockPos.x + 0.5, cpu.blockPos.y + 1.0, cpu.blockPos.z + 0.5, dropStack
                    )
                    droppedCount += batch.toLong()
                    remaining -= batch.toLong()
                } else {
                    remaining -= inserted.toLong()
                }
            }
        }
        if (droppedCount > 0L) {
            val itemName = op.itemId.substringAfter(':').replace('_', ' ')
            return CraftScheduler.OpResult.Failed(
                "Network storage full, dropped $droppedCount × $itemName on ground"
            )
        }
        return CraftScheduler.OpResult.Completed
    }

    // =====================================================================
    // Process, invoke a processing-set Lua handler and await its pulls
    // =====================================================================

    /** Result of [resolveBatchProgress]: either a usable [BatchProgress] or
     *  the player-facing message to fail the op with when the buffer is short
     *  on declared inputs. */
    private sealed class BatchSetup {
        data class Ok(val progress: BatchProgress) : BatchSetup()
        data class Insufficient(val message: String) : BatchSetup()
    }

    /** The inputs this op runs with: the planner's substitutions when it made any,
     *  otherwise the recipe's own. A saved list that no longer lines up with the recipe
     *  is ignored rather than trusted. */
    private fun effectiveInputs(
        op: Operation.Process,
        api: damien.nodeworks.block.entity.ProcessingStorageBlockEntity.ProcessingApiInfo,
    ): List<damien.nodeworks.script.RecipeIngredient> =
        op.resolvedInputs?.takeIf { it.size == api.inputs.size } ?: api.inputs

    /** The inputs one handler call moves, given how many each slot takes in that call.
     *  A "Metadata: Any" recipe's slots are the kinds of copy in the buffer, data and
     *  all, so the handler moves the real items. Null when the buffer can't cover a slot
     *  from one kind. Every other recipe moves [effectiveInputs]. */
    private fun dispatchInputs(
        op: Operation.Process,
        api: damien.nodeworks.block.entity.ProcessingStorageBlockEntity.ProcessingApiInfo,
        demand: List<Long>,
    ): List<damien.nodeworks.script.RecipeIngredient>? {
        val inputs = effectiveInputs(op, api)
        return if (api.metadataAny) pickInputKinds(inputs, demand) else inputs
    }

    /** For each slot, a kind of copy of its item the buffer holds enough of for [demand],
     *  copies with data first, then the largest, plain last. Slots sharing an item share what the buffer holds.
     *  The biggest slots pick first. If that greedy pass gets stuck, a short search tries
     *  the other choices (a recipe has at most a handful of slots and kinds). Null when no
     *  assignment covers every slot from a single kind. */
    private fun pickInputKinds(
        inputs: List<damien.nodeworks.script.RecipeIngredient>,
        demand: List<Long>,
    ): List<damien.nodeworks.script.RecipeIngredient>? {
        val contents = cpu.bufferState.contents()
        val used = HashMap<damien.nodeworks.script.BufferKey.Key, Long>()
        fun needOf(idx: Int) = demand.getOrNull(idx) ?: inputs[idx].count.toLong()
        fun free(key: damien.nodeworks.script.BufferKey.Key) = (contents[key]?.count ?: 0L) - (used[key] ?: 0L)
        val order = inputs.indices.sortedByDescending { needOf(it) }
        val choice = arrayOfNulls<damien.nodeworks.script.BufferKey.Key>(inputs.size)
        var steps = 0
        fun assign(pos: Int): Boolean {
            if (pos == order.size) return true
            if (++steps > 10_000) return false
            val idx = order[pos]
            val need = needOf(idx)
            // Processing never takes a worn copy, a damaged tool stays the player's.
            val options = contents.entries
                .filter { (k, e) -> k.itemId == inputs[idx].itemId && !damien.nodeworks.script.BufferKey.isWorn(e.template.componentsPatch) }
                .map { it.key }.filter { free(it) >= need }
                // Copies with data first, plain last: the plain ones may be what an Exact
                // step of the same craft needs.
                .sortedWith(compareBy<damien.nodeworks.script.BufferKey.Key> { it.isPlain }.thenByDescending { free(it) })
            for (key in options) {
                used[key] = (used[key] ?: 0L) + need
                choice[idx] = key
                if (assign(pos + 1)) return true
                used[key] = (used[key] ?: 0L) - need
            }
            return false
        }
        if (!assign(0)) return null
        return inputs.mapIndexed { idx, ingr ->
            val template = choice[idx]?.let { contents[it]?.template } ?: return null
            ingr.copy(stack = template.copyWithCount(1))
        }
    }

    /** Resolve (or build + cache) the per-op [BatchProgress] for a processing
     *  recipe. Shared by the Lua handler path ([executeProcess]) and the
     *  block handler path ([executeBlockHandler]) so the buffer pre-check
     *  and per-batch input scaling stay identical. */
    private fun resolveBatchProgress(
        op: Operation.Process,
        apiMatch: damien.nodeworks.network.ProcessingApiMatch,
        outputItemId: String,
    ): BatchSetup {
        processBatchProgress[op.id]?.let { return BatchSetup.Ok(it) }
        val outputTotal = op.outputs.first().second
        val outputPerBatch = apiMatch.api.outputs
            .firstOrNull { !it.optional && it.itemId == outputItemId }?.count?.toLong()?.coerceAtLeast(1L)
            ?: 1L
        // Feasibility check: sum each recipe input across slots (handles
        // duplicates like 2× iron) and require that much in the variant-
        // specific buffer bucket. The op's flat (itemId, count) list isn't
        // component-aware, so we re-derive from the recipe's RecipeIngredients
        // which carry the full ItemStack identity. A recipe that wants two
        // Strength Potions checks the (potion, <strength-hash>) bucket, not
        // the generic potion bucket.
        val perKeyInputs = LinkedHashMap<damien.nodeworks.script.BufferKey.Key, Long>()
        val inputs = effectiveInputs(op, apiMatch.api)
        for (ingr in inputs) {
            val key = ingr.bufferKey()
            perKeyInputs[key] = (perKeyInputs[key] ?: 0L) + ingr.count.toLong()
        }
        if (apiMatch.api.metadataAny) {
            // Any copy of the item counts, data and all.
            val perItem = LinkedHashMap<String, Long>()
            for ((key, amount) in perKeyInputs) perItem.merge(key.itemId, amount, Long::plus)
            for ((itemId, amount) in perItem) {
                if (cpu.getBufferCount(itemId) < amount) {
                    return BatchSetup.Insufficient(
                        "Process input missing: $itemId x$amount (buffer has ${cpu.getBufferCount(itemId)})"
                    )
                }
            }
        } else for ((key, amount) in perKeyInputs) {
            if (cpu.getBufferCount(key) < amount) {
                return BatchSetup.Insufficient(
                    "Process input missing: ${key.itemId} x$amount (buffer has ${cpu.getBufferCount(key)})"
                )
            }
        }
        val batches = (outputTotal + outputPerBatch - 1) / outputPerBatch
        // "Metadata: Any" with copies too varied for one call per op: one batch per call.
        // Judged on the batches still to run, so a chunk already done never tips the
        // rest into one-batch calls.
        val split = apiMatch.api.metadataAny && !apiMatch.api.serial && run {
            val chunkNow = cpu.opChunkProgress[op.id]
            // A chunk still in the machine is counted by the chunked path, switch after it.
            if (chunkNow != null && chunkNow.inFlight > 0L) return@run false
            val left = chunkNow?.nextChunk ?: batches
            pickInputKinds(inputs, inputs.map { it.count.toLong() * left }) == null
        }
        val progress = if (apiMatch.api.serial || split) {
            // Serial: one handler invocation per batch. Each invocation receives the
            // api's per-slot inputs exactly as declared (preserves order + duplicates).
            val perBatchInputs = inputs.map { it.itemId to it.count.toLong() }
            // Progress lives in the saved chunk record, one batch in flight per call, so a
            // reload carries on with the batches left, and a chunked op that turns split
            // runs only the batches its chunks haven't done.
            val chunk = cpu.opChunkProgress[op.id]
                ?: damien.nodeworks.block.entity.CraftingCoreBlockEntity.ChunkProgress(batches, 0L, 0L)
                    .also { cpu.setChunkProgress(op.id, it) }
            val left = chunk.left
            BatchProgress(left, 0L, perBatchInputs, outputItemId, outputPerBatch, left, split = split)
        } else {
            // Parallel: one handler invocation handles the whole demand. Scale each
            // slot's declared count by the number of batches needed to satisfy the
            // total output, preserving slot order + duplicates. Once the op runs in chunks,
            // only the next chunk is scaled.
            val chunk = cpu.opChunkProgress[op.id]
            val batchesLeft = chunk?.nextChunk ?: batches
            val perBatchInputs = inputs.map { it.itemId to (it.count.toLong() * batchesLeft) }
            BatchProgress(
                totalBatches = 1L,
                batchesDone = 0L,
                perBatchInputs = perBatchInputs,
                outputItemId = outputItemId,
                outputPerBatch = outputTotal,
                batches = batchesLeft,
            )
        }
        processBatchProgress[op.id] = progress
        return BatchSetup.Ok(progress)
    }

    private fun executeProcess(
        op: Operation.Process,
        lvl: ServerLevel,
        snapshot: damien.nodeworks.network.NetworkSnapshot
    ): CraftScheduler.OpResult {
        // If a handler invocation is currently active (awaiting its pending pulls), just poll.
        val existing = processState[op.id]
        if (existing != null) {
            if (existing.pending.isComplete) {
                val ok = existing.pending.success
                processState.remove(op.id)
                if (!ok) {
                    processRetries.remove(op.id)
                    processBatchProgress.remove(op.id)
                    return CraftScheduler.OpResult.Failed("Processing handler failed: ${op.processingApiName}")
                }
                // One batch done. Advance progress, if more batches remain, start the next one.
                if (finishBatch(op, processBatchProgress[op.id])) {
                    processRetries.remove(op.id)
                    processBatchProgress.remove(op.id)
                    return CraftScheduler.OpResult.Completed
                }
                // Fall through to start the next batch invocation below.
            } else {
                return CraftScheduler.OpResult.InProgress
            }
        }

        val outputItemId = op.outputs.firstOrNull()?.first
            ?: return CraftScheduler.OpResult.Failed("Process op has no outputs declared")

        // RESUME PATH, checked FIRST and independently of handler resolution. On world
        // reload the terminal script may not have auto-started yet, so the handler isn't
        // registered. Resume doesn't need it: items are physically in machines, we just
        // poll the persisted target coords on the global ResumeScheduler (always ticking).
        cpu.opResumeInfo[op.id]?.let { return startResumePoll(op, it, lvl, snapshot, outputItemId) }

        // A chunk saved as in flight with no resume record had its pull finish before the
        // save: both handler kinds record the resume as they start an async pull, and no
        // call is waiting here (that returned above). So it is done, not to be sent again.
        cpu.opChunkProgress[op.id]?.takeIf { it.inFlight > 0L }?.let {
            if (finishBatch(op, null)) {
                processRetries.remove(op.id)
                processBatchProgress.remove(op.id)
                return CraftScheduler.OpResult.Completed
            }
        }

        // FRESH PATH, needs the handler resolved. Look up by the recipe name
        // (hash) the planner picked, NOT by output itemId. When multiple
        // recipes produce the same item (different ingredient paths to the
        // same potion variant) the itemId-only lookup picks the first one
        // discovered, which may not be the one the planner ranked best. The
        // op's inputs / handler resolution then mismatch and surface as
        // "input missing" / "no handler" errors for the wrong recipe.
        val apiMatch = snapshot.findProcessingApiByName(op.processingApiName)
            ?: snapshot.findProcessingApi(outputItemId)
            ?: return CraftScheduler.OpResult.Failed("No processing API for ${op.processingApiName} / $outputItemId")
        val searchPositions = apiMatch.apiStorage.remoteTerminalPositions ?: snapshot.terminalPositions
        val handlerEngine = PlatformServices.modState
            .findProcessingEngine(lvl, searchPositions, apiMatch.api.name, apiMatch.apiStorage.remoteDimension, apiMatch.api) as? ScriptEngine
        val resolved = handlerEngine?.handlerFor(apiMatch.api.name, apiMatch.api)
        val handler = resolved?.function
        if (handlerEngine == null || handler == null) {
            // No Lua handler. Before backing off, see if a Processing Handler
            // BLOCK is bound to this api on the recipe's home network. For a
            // local recipe that's the cpu's network; for a recipe pulled in
            // through a Receiver Antenna the handler is registered against the
            // PROVIDER network and lives in the provider's dimension. Mirrors
            // the Lua handler resolution above (which already passes
            // remoteDimension to findProcessingEngine).
            val handlerNetworkId = apiMatch.apiStorage.remoteNetworkId ?: snapshot.networkId
            val handlerLevel = apiMatch.apiStorage.remoteDimension
                ?.let { lvl.server.getLevel(it) } ?: lvl
            val blockHandlerPos = BlockHandlerRegistry.find(handlerNetworkId, apiMatch.api.name, apiMatch.api.recipeTag)
            val handlerBE = blockHandlerPos?.let {
                handlerLevel.getBlockEntity(it) as? damien.nodeworks.block.entity.ProcessingHandlerBlockEntity
            }
            if (handlerBE != null && handlerBE.handles(apiMatch.api.name, apiMatch.api.recipeTag)) {
                // [executeBlockHandler] still receives the cpu's level - it
                // gets handed straight to [ProcessingJob] which uses it for
                // cpu-side network re-discovery on stale-job recovery. The
                // handler's own dimension is recovered inside
                // [BlockProcessingHandler.invokeBatches] via [handlerBE.level].
                return executeBlockHandler(op, lvl, apiMatch, handlerBE, outputItemId)
            }
            return scheduleHandlerWaitRetry(op, "no handler for '${apiMatch.api.name}'")
        }
        // The job's polls run on the global scheduler, not the terminal's: they belong to
        // the CPU, and a terminal that unloads or stops its script would otherwise drop
        // them without a word, leaving the op waiting forever. Block-handler and resumed
        // jobs poll there too, so contention checks see every job.
        val scheduler = damien.nodeworks.script.ResumeScheduler.scheduler

        // An exclusive rule feeds one machine bank, so while another op has a job in it
        // this one steps aside, the same as a Multi-Processing Handler that is not parallel.
        val exclusiveRule = resolved.rule?.takeIf { it.exclusive }
        if (exclusiveRule != null) {
            val holder = HandlerReservations.holder(exclusiveRule)
            if (holder != null && (holder.cpu != owner || holder.opId != op.id)) {
                op.readyAt = lvl.gameTime + HANDLER_BUSY_BACKOFF_TICKS
                return CraftScheduler.OpResult.Deferred
            }
        }

        // FRESH INVOCATION PATH
        val progress = when (val setup = resolveBatchProgress(op, apiMatch, outputItemId)) {
            is BatchSetup.Ok -> setup.progress
            is BatchSetup.Insufficient -> return CraftScheduler.OpResult.Failed(setup.message)
        }

        if (apiMatch.api.serial && apiMatch.api.name in CraftingHelper.activeSerialJobsView) {
            return CraftScheduler.OpResult.InProgress
        }

        // Picked before anything is registered, so a call the buffer can't cover leaves
        // no serial job or pending state behind.
        val callInputs = dispatchInputs(op, apiMatch.api, progress.perBatchInputs.map { it.second })
            ?: return CraftScheduler.OpResult.Failed(
                "Process input for ${op.processingApiName}: one handler call needs more identical copies of an input than the buffer holds"
            )

        val pending = CraftingHelper.PendingHandlerJob()
        if (apiMatch.api.serial) {
            CraftingHelper.addActiveSerialJob(apiMatch.api.name)
            pending.onCompleteCallback = { CraftingHelper.removeActiveSerialJob(apiMatch.api.name) }
        }

        // For parallel APIs, override the job's expected output set with the
        // full recipe outputs scaled by [progress.batches] (the real batch
        // count, not [progress.totalBatches] which is 1 for parallel). Pairs
        // carry the components-bearing RecipeIngredient so tryExtract filters
        // the output card by variant.
        val bulkOutputOverride: List<Pair<damien.nodeworks.script.RecipeIngredient, Long>>? = if (!apiMatch.api.serial && !progress.split) {
            apiMatch.api.outputs.map { ingr ->
                ingr to (ingr.count.toLong() * progress.batches)
            }
        } else null
        val job = ProcessingJob(apiMatch.api, cpu, lvl, scheduler, pending, bulkOutputOverride, op.id)
        val jobTable = job.toLuaTable()

        // Build the handler's single `items: InputItems` argument, a Lua table keyed by
        // per-slot parameter name (camelCase with numeric suffix on duplicates). Each
        // value is a full ItemsHandle bound to a per-slot BufferSource so per-slot
        // atomic extraction works correctly when the same item appears in multiple slots.
        //
        // perBatchInputs is authoritative for slot ORDER (row-major) and COUNT per slot.
        // apiMatch.api.inputs provides the same ordering, we use ProcessingSet's shared
        // naming helper to keep the autocomplete editor's view in perfect sync with what
        // the runtime actually binds.
        val paramNames = damien.nodeworks.card.ProcessingSet.buildHandlerParamNames(apiMatch.api.handlerParamSource)
        if (paramNames.size != progress.perBatchInputs.size) {
            return CraftScheduler.OpResult.Failed(
                "Processing handler arg mismatch: ${paramNames.size} param names vs " +
                "${progress.perBatchInputs.size} input slots"
            )
        }
        val itemsTable = LuaTable()
        val allInputs = ArrayList<LuaValue>(progress.perBatchInputs.size)
        for ((idx, slotData) in progress.perBatchInputs.withIndex()) {
            val (itemId, batchCount) = slotData
            val id = Identifier.tryParse(itemId)
                ?: return CraftScheduler.OpResult.Failed("Bad input item id: $itemId")
            val item = BuiltInRegistries.ITEM.getValue(id)
                ?: return CraftScheduler.OpResult.Failed("Unknown input item: $itemId")
            // Pair the slot with its recipe ingredient so the ItemsHandle's
            // BufferSource keys on the variant's BufferKey (e.g. strength-
            // potion bucket, not the generic potion bucket). The display name
            // also picks up the variant's hover name (Potion of Strength).
            val ingr = callInputs.getOrNull(idx)
            val ingrStack = ingr?.stack ?: ItemStack(item)
            val bufferKey = ingr?.bufferKey() ?: damien.nodeworks.script.BufferKey.Key(itemId, "")
            val handle = ItemsHandle.toLuaTable(
                ItemsHandle(
                    itemId = itemId,
                    itemName = ingrStack.hoverName.string,
                    count = batchCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    maxStackSize = item.getDefaultMaxStackSize(),
                    hasData = !bufferKey.isPlain,
                    filter = itemId,
                    sourceStorage = { null },
                    level = lvl,
                    bufferSource = BufferSource(cpu, bufferKey, batchCount)
                )
            )
            itemsTable.set(paramNames[idx], handle)
            allInputs.add(handle)
        }
        // `items:all()` hangs off the metatable, so `pairs(items)` in an existing handler
        // still sees only the inputs. The handles are the same ones the named fields hold.
        itemsTable.setmetatable(LuaTable().also { meta ->
            meta.set(LuaValue.INDEX, LuaTable().also { methods ->
                methods.set("all", object : org.luaj.vm2.lib.OneArgFunction() {
                    override fun call(selfArg: LuaValue): LuaValue =
                        LuaTable().also { list -> for ((i, h) in allInputs.withIndex()) list.set(i + 1, h) }
                })
            })
        })
        val luaArgs: List<LuaValue> = listOf(jobTable, itemsTable)

        cpu.setCrafting(true, outputItemId.substringAfter(':').replace('_', ' '))

        val state = ProcessState(
            pending = pending,
            processingJob = job,
            handler = handler,
            luaArgs = luaArgs,
            scheduler = scheduler
        )
        // Aggregate per-slot inputs by item id for the conservation check. With the new
        // per-slot format, duplicate entries like [cu@1, au@1, cu@1] collapse to
        // {cu: 2, au: 1}, the buffer-delta check only cares about totals per item.
        val perBatchInputMap = progress.perBatchInputs
            .groupBy { it.first }
            .mapValues { (_, pairs) -> pairs.sumOf { it.second } }
        // A split "Metadata: Any" op runs one batch per call, the way a serial one does.
        if (apiMatch.api.serial || progress.split) {
            val result = invokeHandlerAndAnalyze(op, state, perBatchInputMap, apiMatch.api.name, apiMatch.api.outputsAsPairs)
            // A retry also answers InProgress but leaves no job registered, nothing was sent.
            val sent = result is CraftScheduler.OpResult.Completed ||
                (result is CraftScheduler.OpResult.InProgress && processState[op.id] === state)
            if (sent) markOneInFlight(op)
            else if (apiMatch.api.serial && !state.pending.isComplete) CraftingHelper.removeActiveSerialJob(apiMatch.api.name)
            reserveWhileInFlight(exclusiveRule, op, state)
            // Outputs already waiting finish the batch on the spot, that is one batch, not the op.
            if (result !is CraftScheduler.OpResult.Completed) return result
            if (!finishBatch(op, progress)) return CraftScheduler.OpResult.InProgress
            processRetries.remove(op.id)
            processBatchProgress.remove(op.id)
            return result
        }
        val result = invokeLuaChunk(op, state, perBatchInputMap, apiMatch, progress)
        reserveWhileInFlight(exclusiveRule, op, state)
        return result
    }

    /** Holds [rule] for this op while its job waits on outputs. Only a job that is
     *  really in flight reserves, one that finished at once or failed leaves the rule
     *  free, and the reservation ends by itself when the job's pulls complete. */
    private fun reserveWhileInFlight(rule: damien.nodeworks.script.RecipeHandlerRule?, op: Operation.Process, state: ProcessState) {
        if (rule == null || processState[op.id] !== state || state.pending.isComplete) return
        HandlerReservations.reserve(rule, HandlerReservations.Holder(owner, op.id, state.pending))
    }

    /** Parallel Lua-handler call for the next chunk of the op's batches. A handler can't be
     *  probed, so when it moves nothing the next try halves the chunk without using up a
     *  retry, and after a chunk that worked the next one tries double, so a machine that was
     *  only briefly busy gets back to full size. Everything fitting in one go behaves exactly
     *  as before. */
    private fun invokeLuaChunk(
        op: Operation.Process,
        state: ProcessState,
        declaredInputs: Map<String, Long>,
        apiMatch: damien.nodeworks.network.ProcessingApiMatch,
        progress: BatchProgress,
    ): CraftScheduler.OpResult {
        val chunk = cpu.opChunkProgress[op.id]
            ?: damien.nodeworks.block.entity.CraftingCoreBlockEntity.ChunkProgress(progress.batches, 0L, 0L)
        val tried = progress.batches
        val pre = declaredInputs.mapValues { (id, _) -> cpu.getBufferCount(id) }
        val retriesBefore = processRetries[op.id]
        val result = invokeHandlerAndAnalyze(op, state, declaredInputs, apiMatch.api.name, apiMatch.api.outputsAsPairs)
        val grown = if (tried > Long.MAX_VALUE / 2L) tried else tried * 2L
        if (processState[op.id] === state) {
            cpu.setChunkProgress(op.id, chunk.copy(inFlight = tried, fit = grown))
            return result
        }
        if (result is CraftScheduler.OpResult.Completed) {
            cpu.setChunkProgress(op.id, chunk.copy(inFlight = tried, fit = grown))
            if (!finishBatch(op, progress)) return CraftScheduler.OpResult.InProgress
            processRetries.remove(op.id)
            processBatchProgress.remove(op.id)
            return result
        }
        // A retry that left the buffer untouched, so a smaller chunk is safe to try.
        val untouched = declaredInputs.keys.all { cpu.getBufferCount(it) == pre[it] }
        if (result is CraftScheduler.OpResult.InProgress && tried > 1L && untouched) {
            cpu.setChunkProgress(op.id, chunk.copy(fit = tried / 2L))
            // Rebuilt on the next dispatch at the smaller size.
            processBatchProgress.remove(op.id)
            if (retriesBefore == null) processRetries.remove(op.id) else processRetries[op.id] = retriesBefore
        }
        return result
    }

    /**
     * Invoke the handler once and inspect the side effects.
     *
     * The core safety guarantee: after this returns, the CPU buffer either
     *   (a) has the declared inputs fully consumed, or
     *   (b) has exactly as many of each input as it started with (handler made zero moves).
     * The partial case is a contract violation, we fail the op loudly and the buffer flushes
     * back to storage on onPlanFailed.
     *
     * For case (b), we cancel any `job:pull` calls the handler registered (they're now
     * watching for items that will never arrive) and re-run the op later via readyAt backoff.
     */
    private fun invokeHandlerAndAnalyze(
        op: Operation.Process,
        state: ProcessState,
        declaredInputs: Map<String, Long>,
        apiName: String,
        apiOutputs: List<Pair<String, Int>>,
    ): CraftScheduler.OpResult {
        val pre = declaredInputs.mapValues { (id, _) -> cpu.getBufferCount(id) }

        state.processingJob.resetInvocationPulls()
        val handler = state.handler
            ?: return CraftScheduler.OpResult.Failed("invokeHandlerAndAnalyze called with null handler")
        val result = try {
            when (state.luaArgs.size) {
                1 -> handler.call(state.luaArgs[0])
                2 -> handler.call(state.luaArgs[0], state.luaArgs[1])
                3 -> handler.call(state.luaArgs[0], state.luaArgs[1], state.luaArgs[2])
                else -> handler.invoke(LuaValue.varargsOf(state.luaArgs.toTypedArray())).arg1()
            }
        } catch (e: org.luaj.vm2.LuaError) {
            logger.warn("Processing handler error for '{}': {}", apiName, e.message)
            cancelInvocationPulls(state)
            val cleanMsg = damien.nodeworks.script.LuaExecGate.stripLuaTraceback(e.message) ?: "lua error"
            return CraftScheduler.OpResult.Failed("Handler ${formatHandlerLabel(apiName, apiOutputs)} threw: $cleanMsg")
        }

        // Explicit false return → immediate retry (handler opted into deferral)
        if (!result.isnil() && result.isboolean() && !result.toboolean()) {
            cancelInvocationPulls(state)
            return scheduleRetry(op, state, "handler returned false")
        }

        // Conservation check, diff buffer vs pre-invocation
        var allConsumed = true
        var anyConsumed = false
        var stranded: String? = null
        var unmoved: String? = null
        for ((id, required) in declaredInputs) {
            val preCount = pre[id] ?: 0L
            val now = cpu.getBufferCount(id)
            val consumed = preCount - now  // items that actually left the buffer
            when {
                consumed == required -> if (required > 0L) anyConsumed = true
                consumed == 0L -> {
                    allConsumed = false
                    if (unmoved == null) unmoved = id
                }
                else -> { // partial move for this input
                    stranded = id
                    allConsumed = false
                }
            }
        }

        if (stranded != null) {
            // Partial consumption, contract violation. Fail loudly, onPlanFailed flushes.
            cancelInvocationPulls(state)
            return CraftScheduler.OpResult.Failed(
                "Handler '$apiName' partially consumed input '$stranded', " +
                "all inputs must move together (use :hasSpaceFor or restructure the handler)."
            )
        }
        if (anyConsumed && !allConsumed) {
            // Some inputs moved and others didn't. A retry can't recover, the moved ones
            // already left the buffer.
            cancelInvocationPulls(state)
            return CraftScheduler.OpResult.Failed(
                "Handler '$apiName' moved some inputs but not '$unmoved', " +
                "all inputs must move together (use :hasSpaceFor or restructure the handler)."
            )
        }

        if (!allConsumed) {
            // Nothing moved. Two scenarios distinguished by whether the
            // handler registered any output pulls:
            //  - Pulls registered: handler tried to wire outputs but
            //    couldn't route inputs (destination full / unreachable).
            //    Retry, the destination may free up.
            //  - No pulls registered: the handler is a no-op (empty body,
            //    early return, or just buggy). Retrying never helps.
            //    Fail loudly so the player notices.
            val hadPulls = state.processingJob.invocationPulls.isNotEmpty()
            cancelInvocationPulls(state)
            if (!hadPulls) {
                return CraftScheduler.OpResult.Failed(
                    "Handler '$apiName' did nothing: no inputs moved, no job:pull registered. " +
                    "The handler body must route inputs (e.g. items.x:insert(card)) and call " +
                    "job:pull to collect outputs."
                )
            }
            return scheduleRetry(op, state, "destination unavailable")
        }

        // All inputs consumed. Handler must have registered at least one pull, otherwise
        // the declared outputs have no path to the buffer.
        if (state.processingJob.invocationPulls.isEmpty() && !state.pending.isComplete) {
            return CraftScheduler.OpResult.Failed(
                "Handler '$apiName' consumed inputs without calling job:pull. " +
                "Outputs can never arrive."
            )
        }

        if (state.pending.isComplete) {
            return if (state.pending.success) CraftScheduler.OpResult.Completed
            else CraftScheduler.OpResult.Failed("Pending job failed synchronously: $apiName")
        }

        processState[op.id] = state
        return CraftScheduler.OpResult.InProgress
    }

    /**
     * Block-handler dispatch path. Mirrors the Lua-handler shape (same
     * BatchProgress, serial gate, ProcessState bookkeeping, retry semantics)
     * but routes inputs through the Processing Handler block's per-channel
     * configuration instead of calling a Lua function.
     *
     * Lua wins on collision: this function is only reached when
     * [PlatformServices.modState.findProcessingEngine] resolves nothing for
     * the api, OR the resolved engine doesn't have it in its handler map.
     */
    private fun executeBlockHandler(
        op: Operation.Process,
        lvl: ServerLevel,
        apiMatch: damien.nodeworks.network.ProcessingApiMatch,
        handlerBE: damien.nodeworks.block.entity.ProcessingHandlerBlockEntity,
        outputItemId: String,
    ): CraftScheduler.OpResult {
        val progress = when (val setup = resolveBatchProgress(op, apiMatch, outputItemId)) {
            is BatchSetup.Ok -> setup.progress
            is BatchSetup.Insufficient -> return CraftScheduler.OpResult.Failed(setup.message)
        }

        // Serial gate is global across handler types - a serial recipe can
        // only run one invocation at a time regardless of whether the handler
        // is Lua or block.
        if (apiMatch.api.serial && apiMatch.api.name in CraftingHelper.activeSerialJobsView) {
            return CraftScheduler.OpResult.InProgress
        }

        // A handler that takes one job at a time and already has one, from this CPU or
        // another, is left alone. The op gives up its thread and looks again shortly.
        val handlerLevel = handlerBE.level as? ServerLevel
        if (handlerBE.exclusiveUse && handlerLevel != null) {
            val holder = HandlerReservations.holder(handlerLevel.dimension(), handlerBE.blockPos)
            // Reservations live in memory only. After a reload, an op of this CPU whose job
            // is still in the machine takes its reservation back only when it next runs, so
            // until then its saved resume record stands in for it. Otherwise another recipe
            // could go into the busy machine first and jam it with a mix of both.
            // Records that name their handler restored its claim on load, see
            // [CraftingCoreBlockEntity.setLevel]; older ones are matched by recipe.
            val resumedHere = cpu.opResumeInfo.any { (id, info) ->
                info.heldHandler == null && id != op.id && id !in cpu.scheduler.completedOpIds &&
                    cpu.scheduler.currentPlan?.ops?.firstOrNull { it.id == id }
                        .let { it is Operation.Process && handlerBE.handlesNamed(it.processingApiName) }
            }
            if (resumedHere || (holder != null && (holder.cpu != owner || holder.opId != op.id))) {
                val now = (cpu.level as? ServerLevel)?.gameTime ?: 0L
                op.readyAt = now + HANDLER_BUSY_BACKOFF_TICKS
                return CraftScheduler.OpResult.Deferred
            }
        }

        cpu.setCrafting(true, outputItemId.substringAfter(':').replace('_', ' '))

        // Serial runs one batch per call. Parallel runs chunks sized to what the machine takes.
        val invokeResult = if (apiMatch.api.serial || progress.split) {
            BlockProcessingHandler.invokeBatches(
                cpu = cpu,
                level = lvl,
                api = apiMatch.api,
                handlerBE = handlerBE,
                maxBatches = 1L,
                opId = op.id,
                inputs = dispatchInputs(op, apiMatch.api, progress.perBatchInputs.map { it.second })
                    ?: return CraftScheduler.OpResult.Failed(
                        "Process input for ${op.processingApiName}: one handler call needs more identical copies of an input than the buffer holds"
                    ),
                channelKeys = apiMatch.api.inputs.map { handlerBE.channelKeyFor(it) },
            ).result.also {
                if (it is BlockProcessingHandler.InvokeResult.InProgress || it is BlockProcessingHandler.InvokeResult.CompletedSync) markOneInFlight(op)
            }
        } else {
            invokeChunk(op, lvl, apiMatch, handlerBE, progress)
        }
        return when (invokeResult) {
            is BlockProcessingHandler.InvokeResult.InProgress -> {
                if (handlerBE.exclusiveUse && handlerLevel != null) {
                    HandlerReservations.reserve(
                        handlerLevel.dimension(), handlerBE.blockPos,
                        HandlerReservations.Holder(owner, op.id, invokeResult.pending),
                    )
                    // Saved with the job, so a reload holds this handler again at once.
                    cpu.opResumeInfo[op.id]?.let {
                        cpu.setOpResume(op.id, it.copy(heldHandler = net.minecraft.core.GlobalPos.of(handlerLevel.dimension(), handlerBE.blockPos)))
                    }
                }
                val state = ProcessState(
                    pending = invokeResult.pending,
                    processingJob = invokeResult.job,
                    handler = null,           // null marks this as the block path
                    luaArgs = emptyList(),
                    scheduler = damien.nodeworks.script.ResumeScheduler.scheduler,
                )
                processState[op.id] = state
                CraftScheduler.OpResult.InProgress
            }
            is BlockProcessingHandler.InvokeResult.CompletedSync -> {
                if (invokeResult.pending.success) {
                    // One batch done. Match the Lua path's batch advancement.
                    if (finishBatch(op, progress)) {
                        processRetries.remove(op.id)
                        processBatchProgress.remove(op.id)
                        CraftScheduler.OpResult.Completed
                    } else {
                        CraftScheduler.OpResult.InProgress
                    }
                } else {
                    CraftScheduler.OpResult.Failed("Block handler '${apiMatch.api.name}' completed sync with failure")
                }
            }
            is BlockProcessingHandler.InvokeResult.WaitingForPeers -> {
                op.readyAt = lvl.gameTime + invokeResult.ticks
                CraftScheduler.OpResult.Deferred
            }
            is BlockProcessingHandler.InvokeResult.Retry -> {
                // Mirrors the Lua "destination unavailable" retry path. The
                // block path guarantees no buffer mutation on routing failure
                // (its atomic route + rollback) so no ProcessState exists to
                // clear - pass null.
                if (invokeResult.machineFull && BlockProcessingHandler.machineBusy(handlerBE)) {
                    // Busy with another job, which frees its slots as it finishes: wait
                    // without using up retries. Only a full machine with nothing running
                    // in it counts toward the limit.
                    processRetries.remove(op.id)
                    HandlerReservations.release(owner, op.id)
                    op.readyAt = ((cpu.level as? ServerLevel)?.gameTime ?: 0L) + RETRY_BACKOFF_TICKS
                    CraftScheduler.OpResult.Deferred
                } else {
                    scheduleRetry(op, null, invokeResult.reason)
                }
            }
            is BlockProcessingHandler.InvokeResult.Failed -> {
                processRetries.remove(op.id)
                processBatchProgress.remove(op.id)
                CraftScheduler.OpResult.Failed("Block handler '${apiMatch.api.name}' failed: ${invokeResult.reason}")
            }
        }
    }


    /** Parallel block-handler call for as many of the op's remaining batches as the machine
     *  takes right now, so a request bigger than the machine's slots runs in chunks instead
     *  of retrying until it fails. The chunk is sized by a simulate-only probe and the handler
     *  is called once, exactly as before when everything fits. When not even one batch fits
     *  nothing is moved and it counts as a retry. */
    private fun invokeChunk(
        op: Operation.Process,
        lvl: ServerLevel,
        apiMatch: damien.nodeworks.network.ProcessingApiMatch,
        handlerBE: damien.nodeworks.block.entity.ProcessingHandlerBlockEntity,
        progress: BatchProgress,
    ): BlockProcessingHandler.InvokeResult {
        val chunk = cpu.opChunkProgress[op.id]
            ?: damien.nodeworks.block.entity.CraftingCoreBlockEntity.ChunkProgress(progress.batches, 0L, 0L)
        val remaining = chunk.nextChunk
        val inputs = effectiveInputs(op, apiMatch.api)
        val channelKeys = apiMatch.api.inputs.map { handlerBE.channelKeyFor(it) }
        // The whole remainder goes to the call. It sends whole batches a step at a time,
        // spreads them over the machine bank by what each machine really takes (inputs placed
        // together, so a machine that takes one input only once another is in counts), and
        // stops where nothing more fits; a refusal moves nothing. A probe here could only read
        // low, checking each input on its own, and cap the bank below what it takes.
        // "Metadata: Any" moves the kinds of copy in the buffer, data and all, and the buffer
        // may not cover the whole remainder from one kind of each input: then the call gets
        // what the machines' input cards take, and failing that one batch.
        var batches = remaining
        if (apiMatch.api.metadataAny && batches > 1L) {
            // Kinds are picked for the call's demand, copies with data first. Picked for the
            // whole remainder, only the plain bucket may cover it, and the copies an exact op
            // later needs would go first; sized to what the input cards take, the copies
            // with data go first as before. A probe that sees no room keeps the remainder.
            val probeInputs = pickInputKinds(inputs, inputs.map { it.count.toLong() }) ?: inputs
            val probed = BlockProcessingHandler.fittingBatches(apiMatch.api, handlerBE, remaining, probeInputs, channelKeys)
            if (probed > 0L) batches = probed
        }
        var callInputs = dispatchInputs(op, apiMatch.api, inputs.map { it.count.toLong() * batches })
        if (callInputs == null && batches > 1L) {
            batches = 1L
            callInputs = dispatchInputs(op, apiMatch.api, inputs.map { it.count.toLong() })
        }
        if (callInputs == null) {
            return BlockProcessingHandler.InvokeResult.Retry("the buffer can't cover '${apiMatch.api.name}' from one kind of each input")
        }
        val sent = BlockProcessingHandler.invokeBatches(
            cpu = cpu,
            level = lvl,
            api = apiMatch.api,
            handlerBE = handlerBE,
            maxBatches = batches,
            opId = op.id,
            inputs = callInputs,
            channelKeys = channelKeys,
            bankWait = progress.bankWait,
        )
        val result = sent.result
        if (result is BlockProcessingHandler.InvokeResult.InProgress || result is BlockProcessingHandler.InvokeResult.CompletedSync) {
            cpu.setChunkProgress(op.id, chunk.copy(inFlight = sent.batches))
        }
        return result
    }

    /** A one-batch-per-call op just sent its batch: record it in flight on the saved chunk. */
    private fun markOneInFlight(op: Operation.Process) {
        cpu.opChunkProgress[op.id]?.let { cpu.setChunkProgress(op.id, it.copy(inFlight = 1L)) }
    }

    /** Count a handler call that just finished, true when the op is done. A chunked op adds
     *  its in-flight chunk and is done once every batch has run, otherwise its progress is
     *  dropped so the next dispatch rebuilds it and sends the next chunk. */
    private fun finishBatch(op: Operation.Process, progress: BatchProgress?): Boolean {
        val chunk = cpu.opChunkProgress[op.id]
        if (chunk != null && chunk.inFlight > 0L) {
            val next = chunk.finishInFlight()
            if (next == null) {
                cpu.clearChunkProgress(op.id)
                return true
            }
            cpu.setChunkProgress(op.id, next)
            processBatchProgress.remove(op.id)
            processRetries.remove(op.id)
            return false
        }
        if (progress == null) return false
        progress.batchesDone++
        return progress.batchesDone >= progress.totalBatches
    }

    /**
     * Resume an in-flight Process op after world reload. The handler's items survived the
     * reload as physical machine contents (e.g. raw iron in a furnace), so we don't re-invoke
     * the handler, we just restart polling against the persisted target coordinates and let
     * the existing extract logic drain remaining outputs into the buffer.
     *
     * Polls run on the global [damien.nodeworks.script.ResumeScheduler.scheduler], independent
     * of any terminal/script engine, the terminal's auto-run can lag CPU ticking on world load.
     */
    /** The handler block bound to [op]'s recipe when it takes one job at a time, with
     *  its level. Resolved the way the fresh path resolves it, through a remote
     *  provider network when the recipe came in over an antenna. */
    private fun exclusiveHandlerFor(
        op: Operation.Process,
        lvl: ServerLevel,
        snapshot: damien.nodeworks.network.NetworkSnapshot,
    ): Pair<ServerLevel, damien.nodeworks.block.entity.ProcessingHandlerBlockEntity>? {
        val apiMatch = snapshot.findProcessingApiByName(op.processingApiName)
        val handlerNetworkId = apiMatch?.apiStorage?.remoteNetworkId ?: snapshot.networkId
        val handlerLevel = apiMatch?.apiStorage?.remoteDimension?.let { lvl.server.getLevel(it) } ?: lvl
        val pos = BlockHandlerRegistry.find(handlerNetworkId, op.processingApiName, apiMatch?.api?.recipeTag.orEmpty()) ?: return null
        val handler = handlerLevel.getBlockEntity(pos) as? damien.nodeworks.block.entity.ProcessingHandlerBlockEntity ?: return null
        if (!handler.exclusiveUse) return null
        return handlerLevel to handler
    }

    private fun startResumePoll(
        op: Operation.Process,
        info: damien.nodeworks.block.entity.CraftingCoreBlockEntity.OpResumeInfo,
        lvl: ServerLevel,
        snapshot: damien.nodeworks.network.NetworkSnapshot,
        outputItemId: String
    ): CraftScheduler.OpResult {
        // The machines are in the handler's dimension, which for a recipe from a Receiver
        // Antenna is not the CPU's. A saved dimension that is gone fails the op rather than
        // polling the same coordinates in another world. Old saves have none: the CPU's.
        val targetLevel = if (info.dimension == null) lvl else lvl.server.getLevel(info.dimension)
            ?: return CraftScheduler.OpResult.Failed(
                "Resume polling failed: ${info.processingApiName}, dimension ${info.dimension.identifier()} is not loaded"
            )
        // BatchProgress as a single-batch, no-input bulk op (items already in machine).
        processBatchProgress.getOrPut(op.id) {
            val outputTotal = info.outputs.firstOrNull { (template, _) ->
                net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(template.item)?.toString() == outputItemId
            }?.second ?: op.outputs.first().second
            BatchProgress(
                totalBatches = 1L,
                batchesDone = 0L,
                perBatchInputs = emptyList(),
                outputItemId = outputItemId,
                outputPerBatch = outputTotal,
                // Resume replays one bulk poll, no re-invocation, so the
                // batch count is informational here.
                batches = 1L,
            )
        }
        val scheduler = damien.nodeworks.script.ResumeScheduler.scheduler
        val pending = CraftingHelper.PendingHandlerJob()
        // A serial recipe's batch still in the machine holds the recipe's serial gate again,
        // as it did before the reload, so no other call starts beside it.
        snapshot.findProcessingApiByName(info.processingApiName)?.api?.takeIf { it.serial }?.let { api ->
            CraftingHelper.addActiveSerialJob(api.name)
            pending.onCompleteCallback = { CraftingHelper.removeActiveSerialJob(api.name) }
        }
        // The machine still holds this op's items, so its handler stays this op's until
        // they are out, the same as it would have been had the world not reloaded.
        val held = info.heldHandler
            ?: exclusiveHandlerFor(op, lvl, snapshot)?.let { (handlerLevel, handler) ->
                net.minecraft.core.GlobalPos.of(handlerLevel.dimension(), handler.blockPos)
            }
        if (held != null && !HandlerReservations.reserve(
                held.dimension(), held.pos(), HandlerReservations.Holder(owner, op.id, pending),
            )
        ) {
            logger.warn("CPU {} op {}: handler {} is held by another job while this one's items are still in it", cpu.blockPos, op.id, held)
        }
        // Each entry is the per-operation count with the remainder alongside, the shape the
        // job's bulk override takes, so a bonus copy of the main output is still told apart.
        val resumeOutputs = buildList {
            for ((i, out) in info.outputs.withIndex()) {
                val (template, count) = out
                if (template.isEmpty) continue
                val perOp = info.outputsPerOp.getOrNull(i) ?: count.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                add(damien.nodeworks.script.RecipeIngredient(template.copyWithCount(1), perOp) to count)
            }
            for (out in info.optionals) {
                if (out.template.isEmpty) continue
                add(damien.nodeworks.script.RecipeIngredient(out.template.copyWithCount(1), out.perOp, optional = true) to out.remaining)
            }
        }
        val syntheticApi = damien.nodeworks.block.entity.ProcessingStorageBlockEntity.ProcessingApiInfo(
            name = info.processingApiName,
            inputs = emptyList(),
            // Persisted template stacks carry variant components, so the
            // poll matches the exact output variant.
            outputs = resumeOutputs.map { it.first },
            // The recipe's own timeout when its Processing Set is still on the network.
            timeout = snapshot.findProcessingApiByName(info.processingApiName)?.api?.timeout?.takeIf { it > 0 } ?: 6000,
            serial = false
        )
        val resumeJob = ProcessingJob(syntheticApi, cpu, lvl, scheduler, pending, resumeOutputs, op.id)
        // A target the handler limited to some slots stays limited to them.
        val getters = ProcessingJob.targetGetters(targetLevel, info.pullTargets, null, info.pullSlots)
        cpu.setCrafting(true, outputItemId.substringAfter(':').replace('_', ' '))
        // No pull targets: the resume record is already on disk. The saved targets still
        // join the machines' collectors and mark them busy, so an op waiting for room
        // there doesn't use up its retries.
        resumeJob.startPoll(
            getters,
            dimension = targetLevel.dimension(),
            machines = info.pullTargets.map { net.minecraft.core.GlobalPos.of(targetLevel.dimension(), it.first) }.toSet(),
            readTargets = info.pullTargets,
            readSlots = info.pullSlots,
        )

        // If startPoll completed synchronously (items already waiting in the machine when
        // we ticked), don't bother stashing state, collapse straight to Completed/Failed.
        if (pending.isComplete) {
            return if (pending.success) {
                // A chunked op still has chunks to run after the one that was in flight.
                if (cpu.opChunkProgress[op.id] != null) {
                    if (!finishBatch(op, processBatchProgress[op.id])) return CraftScheduler.OpResult.InProgress
                }
                // Done: drop the op's progress so it no longer shows as active.
                processRetries.remove(op.id)
                processBatchProgress.remove(op.id)
                CraftScheduler.OpResult.Completed
            } else {
                CraftScheduler.OpResult.Failed("Resume polling failed: ${info.processingApiName}")
            }
        }
        processState[op.id] = ProcessState(
            pending = pending,
            processingJob = resumeJob,
            handler = null,
            luaArgs = emptyList(),
            scheduler = scheduler
        )
        return CraftScheduler.OpResult.InProgress
    }

    private fun cancelInvocationPulls(state: ProcessState) {
        for (pull in state.processingJob.invocationPulls) {
            state.scheduler.removePendingJob(pull)
        }
        state.processingJob.invocationPulls.clear()
        // Its polls are gone, so it stops taking outputs. A retried call joins again. A
        // pull that already completed left a drain for a call that never ran, drop it.
        state.processingJob.withdraw()
        state.processingJob.revokeDrains()
    }

    /** Back off and retry when neither a Lua nor a block handler is yet
     *  registered for the recipe, typical on world load before terminal
     *  auto-run finishes (Lua) or before a Handler block's chunk loads (block).
     *  Shares [processRetries] with the destination-full retry path so a
     *  truly-absent handler fails after the configured cap. */
    private fun scheduleHandlerWaitRetry(op: Operation.Process, reason: String): CraftScheduler.OpResult {
        val count = (processRetries[op.id] ?: 0) + 1
        processRetries[op.id] = count
        val cap = maxHandlerRetries()
        if (count > cap) {
            processRetries.remove(op.id)
            processBatchProgress.remove(op.id)
            return CraftScheduler.OpResult.Failed(
                "Handler '${op.processingApiName}' never appeared after $cap retries ($reason). " +
                "Bind a Processing Handler block to this recipe, or run a terminal script that registers it."
            )
        }
        val now = (cpu.level as? ServerLevel)?.gameTime ?: 0L
        op.readyAt = now + RETRY_BACKOFF_TICKS
        return CraftScheduler.OpResult.InProgress
    }

    /** Schedule a backoff for an op that was dispatched but couldn't make
     *  forward progress (Lua handler returned false, inputs didn't move,
     *  block-handler couldn't route through the micro-network). [state] is
     *  non-null for the Lua path (where a [ProcessState] was registered and
     *  needs clearing) and null for the block path (which fails before
     *  registering state). */
    private fun scheduleRetry(
        op: Operation.Process,
        state: ProcessState?,
        reason: String,
    ): CraftScheduler.OpResult {
        val count = (processRetries[op.id] ?: 0) + 1
        processRetries[op.id] = count
        val cap = maxHandlerRetries()
        if (count > cap) {
            processRetries.remove(op.id)
            processBatchProgress.remove(op.id)
            return CraftScheduler.OpResult.Failed(
                "Processing handler '${op.processingApiName}' couldn't progress for " +
                "$cap retries ($reason). Destinations may be permanently unavailable."
            )
        }
        val now = (cpu.level as? ServerLevel)?.gameTime ?: 0L
        op.readyAt = now + RETRY_BACKOFF_TICKS
        // Drop the registered state so the next dispatch re-invokes the
        // handler fresh instead of polling a never-completing pending.
        if (state != null) processState.remove(op.id)
        HandlerReservations.release(owner, op.id)
        // Per-op resume info is only meaningful when items actually reached
        // the machine; on a failed-move retry we're starting fresh.
        cpu.clearOpResume(op.id)
        // Keep the GUI in "Crafting" through the backoff window so the status
        // line doesn't flicker to Idle between retries.
        val itemLabel = op.outputs.firstOrNull()?.first
            ?.substringAfter(':')?.replace('_', ' ') ?: cpu.currentCraftItem
        cpu.setCrafting(true, itemLabel)
        return CraftScheduler.OpResult.InProgress
    }

    // =====================================================================
    // Lifecycle
    // =====================================================================

    override fun onPlanStarted(plan: CraftPlan) {
        cpu.clearOpState()
    }

    override fun onPlanCompleted(plan: CraftPlan) {
        HandlerReservations.releaseAll(owner)
        // Defensive: should be empty by now (each op cleans on completion), but a stuck
        // entry would leak across plans since op IDs reset to 0 each plan.
        val planOpIds = plan.ops.map { it.id }.toSet()
        processState.keys.retainAll { it !in planOpIds }
        processBatchProgress.keys.retainAll { it !in planOpIds }
        processRetries.keys.retainAll { it !in planOpIds }

        // Invalidate any still-registered resume polls on the global ResumeScheduler so
        // they stop trying to pour items into this (now-idle) CPU's buffer. Their next
        // tryExtract will see stale jobGeneration and route pulled items to network storage.
        cpu.invalidateInFlightPolls()
        // Omit-deliver plans skip the flush: the completion listener owns the
        // buffer so the script's `:connect(fn)` can claim it. No listener means
        // the plan resumed from NBT and nobody will ever claim it, so flush and
        // release like a normal plan instead of stranding items and the CPU.
        val listener = completionListeners.remove(plan)
        progressListeners.remove(plan)
        if (trickleResolvedFor === plan) {
            trickle = null
            trickleResolvedFor = null
        }
        if (planCacheFor === plan) {
            planCache = null
            planCacheFor = null
        }
        if (!plan.omitDeliver || listener == null) {
            flushBufferToStorage()
        }
        // A successful craft clears any lingering failure message from a previous failed run.
        if (cpu.lastFailureReason.isNotEmpty()) cpu.lastFailureReason = ""
        // omit-deliver with a live listener: don't clear craft state yet, the runtime's
        // `dropRemainingBuffer` does it after the user's callback runs.
        if (!plan.omitDeliver || listener == null) {
            cpu.clearAllCraftState()
            cpu.setCrafting(false)
        }
        listener?.invoke(true)
    }

    override fun onPlanFailed(plan: CraftPlan, reason: String) {
        HandlerReservations.releaseAll(owner)
        val root = if (plan.rootItemName == plan.rootItemId) plan.rootItemId
            else "${plan.rootItemName} (${plan.rootItemId})"
        logger.warn("CPU at {}: plan for {} failed: {}", cpu.blockPos, root, reason)
        val planOpIds = plan.ops.map { it.id }.toSet()
        processState.keys.retainAll { it !in planOpIds }
        processBatchProgress.keys.retainAll { it !in planOpIds }
        processRetries.keys.retainAll { it !in planOpIds }

        // Same rationale as onPlanCompleted, kill any still-active resume polls so they
        // don't keep dumping items into an idle CPU's buffer.
        cpu.invalidateInFlightPolls()
        flushBufferToStorage()
        // Store the reason on the CPU BE so the GUI can surface it. Cancellation by the
        // player isn't really a failure to debug, skip those.
        if (!reason.startsWith("Cancelled")) {
            cpu.lastFailureReason = "${plan.rootItemName} × ${plan.rootCount}: $reason"
        }
        // Chat-notify the submitter if known and still online.
        val lvl = cpu.level
        val submitter = plan.submitterUuid
        if (!reason.startsWith("Cancelled") && submitter != null && lvl is ServerLevel) {
            val player = lvl.server.playerList.getPlayer(submitter)
            val networkLabel = formatNetworkLabel(lvl)
            player?.sendSystemMessage(
                net.minecraft.network.chat.Component.literal(
                    "[Crafting CPU $networkLabel] $root × ${plan.rootCount} failed: $reason"
                ).withStyle(net.minecraft.ChatFormatting.RED)
            )
        }
        cpu.clearAllCraftState()
        cpu.setCrafting(false)
        progressListeners.remove(plan)
        if (trickleResolvedFor === plan) {
            trickle = null
            trickleResolvedFor = null
        }
        if (planCacheFor === plan) {
            planCache = null
            planCacheFor = null
        }
        completionListeners.remove(plan)?.invoke(false)
    }

    /** Pick a short, player-facing identifier for a processing handler. Prefers
     *  the output items (what the player thinks of the handler as producing) over
     *  the api's internal `name` field, which is usually the card alias and means
     *  nothing in chat. Single-output handlers read as `iron_ingot × 4`, multi-
     *  output as `iron_ingot × 4 + xp_bottle × 1`. Falls back to the api name
     *  when outputs are empty (shouldn't happen in practice but keeps the
     *  formatter total). */
    private fun formatHandlerLabel(apiName: String, apiOutputs: List<Pair<String, Int>>): String {
        if (apiOutputs.isEmpty()) return "'$apiName'"
        val parts = apiOutputs.joinToString(" + ") { (id, count) ->
            "${id.substringAfter(':').replace('_', ' ')} × $count"
        }
        return "'$parts'"
    }

    /** Identify the network this CPU belongs to for chat-message context. Uses
     *  the controller's player-set [damien.nodeworks.block.entity.NetworkControllerBlockEntity.networkName]
     *  when non-empty, otherwise the controller's `(x y z)` so the player knows
     *  which CPU pinged them when several are online. Falls back to the CPU's
     *  own pos when the controller can't be reached (orphaned subnet / mid-load).
     *
     *  Resolves the controller through the snapshot rather than the client-side
     *  `NodeConnectionRenderer.findController` so it stays callable from
     *  [onPlanFailed] on dedicated servers without dragging in client classes. */
    private fun formatNetworkLabel(lvl: ServerLevel): String {
        val snapshot = snapshotForTick(lvl)
        val controllerPos = snapshot.controller?.pos
        if (controllerPos != null) {
            val controller = lvl.getBlockEntity(controllerPos)
                as? damien.nodeworks.block.entity.NetworkControllerBlockEntity
            if (controller != null) {
                val name = controller.networkName
                if (name.isNotEmpty()) return "\"$name\""
                return "@${controllerPos.x} ${controllerPos.y} ${controllerPos.z}"
            }
        }
        val p = cpu.blockPos
        return "cpu @${p.x} ${p.y} ${p.z}"
    }

    private fun flushBufferToStorage() {
        val lvl = cpu.level as? ServerLevel ?: return
        val snap = snapshotForTick(lvl)
        // Component-aware flush, same reason as [CraftingHelper.releaseCraftResult]:
        // potion variants and other component-bearing items would otherwise
        // be returned to storage as bare uncraftable placeholders.
        val leftovers = cpu.clearBufferComponentAware()
        for ((_, entry) in leftovers) {
            tryReturnStackToStorage(entry.template, entry.count, lvl, snap)
        }
    }

    private fun tryReturnStackToStorage(
        template: ItemStack,
        count: Long,
        lvl: ServerLevel,
        snapshot: damien.nodeworks.network.NetworkSnapshot,
    ) {
        if (template.isEmpty) return
        val maxStack = template.item.getDefaultMaxStackSize().toLong()
        var remaining = count
        while (remaining > 0L) {
            val batch = minOf(remaining, maxStack).toInt()
            val stack = template.copyWithCount(batch)
            val inserted = NetworkStorageHelper.insertItemStack(lvl, snapshot, stack, null)
            if (inserted == 0) {
                net.minecraft.world.Containers.dropItemStack(
                    lvl,
                    cpu.blockPos.x + 0.5, cpu.blockPos.y + 1.0, cpu.blockPos.z + 0.5, stack
                )
                remaining -= batch.toLong()
            } else {
                remaining -= inserted.toLong()
            }
        }
    }

    companion object {
        /** Ticks between trickle moves when nothing forces one sooner. */
        const val TRICKLE_INTERVAL = 20L
        /** Fewest ticks between moves when full stacks keep arriving, so a fast bank of
         *  machines is served in batches rather than every tick. */
        const val TRICKLE_MIN_GAP = 4L
        /** Ticks between walks forced past a home that sits below the top priority, so a
         *  higher card that has freed up takes over within this long. */
        const val TRICKLE_PRIORITY_RECHECK = 100L
        /** Longest wait between attempts while storage keeps refusing the root item. */
        const val TRICKLE_MAX_BACKOFF = 200L
        /** Stacks one trickle move may insert before yielding to the next interval. */
        const val TRICKLE_MAX_STACKS = 64
        /** Wall-clock budget for one trickle move once something has landed. */
        const val TRICKLE_BUDGET_NANOS = 250_000L
        /** Fallback throttle when the CPU isn't formed (no buffer). High enough that
         *  [CpuRules.opCost] rounds to 0, crafts chain instantly through the scheduler. */
        const val DEFAULT_THROTTLE: Float = 10.0f
    }
}
