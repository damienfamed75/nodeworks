package damien.nodeworks.script.preset

import damien.nodeworks.network.NetworkSnapshot
import damien.nodeworks.platform.ItemStorageHandle
import damien.nodeworks.platform.PlatformServices
import damien.nodeworks.script.CardHandle
import damien.nodeworks.script.CraftingHelper
import damien.nodeworks.script.FilterRule
import damien.nodeworks.script.NetworkStorageHelper
import damien.nodeworks.script.ScriptEngine
import org.luaj.vm2.LuaError
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.OneArgFunction
import org.luaj.vm2.lib.TwoArgFunction
import org.luaj.vm2.lib.VarArgFunction

/**
 * Factory for [StockerBuilder]. Exposed as the `stocker` Lua global.
 *
 * Three entry points:
 *   * `stocker:from(filter, sources...)`, pull from specific cards (or the pool)
 *   * `stocker:ensure(itemId)`, pull from the pool first, craft the rest if short
 *   * `stocker:craft(itemId)`, always craft (never pull)
 */
object Stocker {

    fun createGlobal(engine: ScriptEngine): LuaTable {
        val t = LuaTable()

        t.set("from", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                val sources = CardRefs.fromVarargs(args, 2)
                if (sources.isEmpty()) {
                    throw LuaError("stocker:from requires at least one source")
                }
                val mode = if (sources.all { it is CardRef.Pool }) StockerMode.POOL_ONLY else StockerMode.PULL_ONLY
                val b = StockerBuilder(engine, sources, mode)
                engine.registerPreset(b)
                return b.toLuaTable()
            }
        })

        t.set("ensure", object : TwoArgFunction() {
            override fun call(selfArg: LuaValue, idArg: LuaValue): LuaValue {
                val id = idArg.checkjstring()
                val b = StockerBuilder(
                    engine,
                    sources = listOf(CardRef.Pool),
                    mode = StockerMode.POOL_OR_CRAFT,
                    craftTarget = FilterRule.craftTarget(id, engine.level.registryAccess()),
                ).apply { rules.setAllow(listOf(id)); seededFilter = true } // ensure uses the concrete item id as the filter so target counts match
                engine.registerPreset(b)
                return b.toLuaTable()
            }
        })

        t.set("craft", object : TwoArgFunction() {
            override fun call(selfArg: LuaValue, idArg: LuaValue): LuaValue {
                val id = idArg.checkjstring()
                val b = StockerBuilder(
                    engine,
                    sources = emptyList(),
                    mode = StockerMode.CRAFT_ONLY,
                    craftTarget = FilterRule.craftTarget(id, engine.level.registryAccess()),
                ).apply { rules.setAllow(listOf(id)); seededFilter = true }
                engine.registerPreset(b)
                return b.toLuaTable()
            }
        })

        return t
    }
}

enum class StockerMode { PULL_ONLY, POOL_ONLY, POOL_OR_CRAFT, CRAFT_ONLY }

/**
 * Maintains a target's stock at [keepAmount] by pulling from sources or crafting.
 *
 * Never extracts: if the target already holds more than [keepAmount] (player dumped
 * in extras), the stocker is a no op. It's a "fill to" watermark, not a clamp.
 *
 * Craft batching: `:batch(n)` coalesces small shortfalls into n-sized craft requests.
 * Useful for recipes with large setup cost where many tiny crafts would thrash the
 * CPU. Default batch size 0 means "craft exactly what's needed each tick."
 *
 * Item only in v1.
 */
class StockerBuilder(
    engine: ScriptEngine,
    internal val sources: List<CardRef>,
    internal val mode: StockerMode,
    internal val craftTarget: FilterRule.Item? = null,
) : PresetBuilder<StockerBuilder>(engine) {

    /** Match pattern for items against the target. Defaults to `"*"` (match anything,
     *  which means the stocker maintains a total item count of any kind). `:ensure` and
     *  `:craft` initialise this to the concrete craft item id so `:keep(n)` counts only
     *  that item in the target. For `:from`, set it with `:filter("...")`. */
    internal val rules = RuleSet()

    /** The run's stack check, built once per run from [rules]. */
    private var stackPred: (net.minecraft.world.item.ItemStack) -> Boolean = { true }
    internal var target: CardRef? = null
    internal var keepAmount: Int = -1
    internal var batchSize: Int = 0
    internal var verboseLogging: Boolean = false

    /** Count of items currently being crafted on behalf of this stocker. Subtracted
     *  from "need" so we don't spam the CPU with redundant plans while one is in flight. */
    private var pendingCraftCount: Int = 0

    /** Set when a craft finishes, so the next count is live even with exact stocker
     *  counts off: the finished batch leaves [pendingCraftCount] at once, and an aged
     *  count that doesn't show its output yet would order the same batch again. */
    private var countLiveNext: Boolean = false

    /** Runs in a row whose move time ran out before their pulls or drains, see tickOnce. */
    private var outOfMoveTimeRuns: Int = 0

    /** Whether the last run was one of those. Any other run, also one that returns early
     *  because stock is fine, breaks the row. */
    private var lastRunOutOfMoveTime: Boolean = false

    /** Last planning-failure reason logged in verbose mode and the game tick
     *  it was logged on, so a stuck stocker logs the same reason only on
     *  change or after a quiet period instead of every tick. */
    private var lastLoggedReason: String? = null
    private var lastLoggedTick: Long = Long.MIN_VALUE

    /** Spaces out planning retries while crafts keep failing, see [CraftRetryBackoff]. */
    private val craftBackoff = CraftRetryBackoff()

    /** After a plan failed only because every CPU that fits it was busy: those CPUs, and
     *  the tick it failed. Until one of them is idle the stocker doesn't plan again (a
     *  cheap check each run), replanning anyway after [BUSY_REPLAN_TICKS] in case the
     *  network or the tree changed. */
    private var waitingOnCpus: List<net.minecraft.core.BlockPos>? = null
    private var waitingSince: Long = 0L

    /** First tick of the current stretch in which every CPU that fits the craft was busy,
     *  or null. Busy CPUs are silent outside `:verbose()`, so after [BUSY_NOTICE_TICKS]
     *  the stocker says once that it's still waiting, see [noteBusyCpus]. */
    private var busySince: Long? = null
    private var busyNoticeLogged = false

    override fun onScheduleChanged() {
        craftBackoff.reset()
        waitingOnCpus = null
        endBusyStretch()
    }

    // Per-snapshot cached resolutions. Sources expand wildcards (e.g. `"chest_*"` fans
    // out to every matching card), target stays single because "maintain 64 in each of
    // chest_*" has ambiguous semantics that a power user can express with multiple
    // stockers if they really want it.
    private var resolvedSources: List<ResolvedRef> = emptyList()
    // Target stays single (no wildcard expansion). May be either a specific [Card]
    // (preserves face override) or a [ChannelPool] when the user passed a
    // `network:channel(color)` reference. [Pool] target is allowed too (keep N
    // items in network storage pool).
    private var resolvedTarget: ResolvedRef? = null

    override val presetName = "stocker"

    fun to(dest: CardRef): StockerBuilder {
        target = dest
        return this
    }

    fun keep(n: Int): StockerBuilder {
        require(n >= 0) { "stocker:keep(n) requires n >= 0" }
        keepAmount = n
        return this
    }

    fun batch(n: Int): StockerBuilder {
        require(n >= 0) { "stocker:batch(n) requires n >= 0" }
        batchSize = n
        return this
    }

    /** True while the allow list holds only the item `:ensure` or `:craft` seeded, so a
     *  following `:filter` replaces it as it always did rather than adding to it. */
    internal var seededFilter = false

    fun filter(patterns: List<String>): StockerBuilder {
        if (seededFilter) {
            rules.setAllow(patterns)
            seededFilter = false
        } else {
            rules.filter(patterns)
        }
        return this
    }

    fun except(patterns: List<String>): StockerBuilder {
        rules.except(patterns)
        return this
    }

    fun verbose(): StockerBuilder {
        verboseLogging = true
        return this
    }

    override fun validate() {
        if (target == null) {
            throw LuaError("stocker: :to(target) required before :start()")
        }
        if (keepAmount < 0) {
            throw LuaError("stocker: :keep(n) required before :start()")
        }
        if ((mode == StockerMode.POOL_OR_CRAFT || mode == StockerMode.CRAFT_ONLY) && craftTarget == null) {
            throw LuaError("stocker: craft modes require a concrete item id")
        }
    }

    override fun onSnapshotChanged(snapshot: NetworkSnapshot) {
        // The snapshot is rebuilt on every run, so only a real change to the CPUs (one
        // added, removed or resized) ends the wait for the busy ones: a stocker whose
        // fitting CPUs are gone, or that could use a new one, plans again right away.
        if (waitingOnCpus != null) {
            val before = lastSnapshotSeen?.cpus?.map { it.pos to it.bufferCapacity }
            if (before != snapshot.cpus.map { it.pos to it.bufferCapacity }) waitingOnCpus = null
        }
        resolvedSources = sources.flatMap { expandCardRef(snapshot, it) }
        resolvedTarget = when (val t = target) {
            is CardRef.Named -> snapshot.findByAlias(t.alias)?.let {
                ResolvedRef.Card(it, t.faceOverride)
            }
            is CardRef.Channel -> ResolvedRef.ChannelPool(t.color)
            is CardRef.Pool -> ResolvedRef.Pool
            null -> null
        }
    }

    override fun tickOnce() {
        // A row of out-of-move-time runs only counts while unbroken.
        if (!lastRunOutOfMoveTime) outOfMoveTimeRuns = 0
        lastRunOutOfMoveTime = false
        val snapshot = lastSnapshotSeen ?: return
        val level = engine.level
        stackPred = rules.stackPredicate(level.registryAccess())
        val filterPred: (String) -> Boolean = rules.idPredicate(damien.nodeworks.platform.ResourceKind.ITEM)
        val targetRef = target ?: return

        // 1. Figure out current stock in the target, on the real stacks so a component
        //    rule counts only its variant. When the filter names exact items (always the
        //    case for `:ensure` and `:craft`), only those items' entries are counted, so a
        //    big ME network isn't walked type by type for every stocker on every run.
        //    With exact stocker counts off (server config: exactStockerCounts for AE2,
        //    exactStockerCountsOtherStorages for everything else), a storage may answer
        //    from a shared copy a few ticks old. Each backend checks its own setting.
        val countItems = rules.exactItems(level.registryAccess())
        val policy = damien.nodeworks.script.ServerPolicy.current
        //    null counts live, 0 asks for a copy made this tick (after one of our crafts
        //    finished, so the copy shows its output).
        val countAge: Long? = when {
            policy.exactStockerCounts && policy.exactStockerCountsOtherStorages -> null
            countLiveNext -> 0L
            else -> policy.stockerCountMaxAgeTicks.toLong().coerceAtLeast(1L)
        }
        countLiveNext = false
        val pred = stackPred
        val namedStorage = if (targetRef is CardRef.Named) {
            // A target that's gone ends a wait on busy CPUs: once it's back, a new wait
            // starts its own minute.
            val card = resolvedTarget as? ResolvedRef.Card ?: return endBusyStretch()
            CardStorage.forCard(level, card.snapshot, card.faceOverride) ?: return endBusyStretch()
        } else null
        // Storages that answered from an older copy, with what they answered, so the
        // live recount reads only those again and keeps the rest of the first count.
        val agedParts = ArrayList<Pair<damien.nodeworks.platform.ItemStorageHandle, Long>>()
        val total = when (targetRef) {
            is CardRef.Pool -> NetworkStorageHelper.countItems(
                level, snapshot, pred, items = countItems, maxAgeTicks = countAge, agedParts = agedParts,
            )
            is CardRef.Channel -> NetworkStorageHelper.countItems(
                level, snapshot, pred, damien.nodeworks.network.ChannelFilter.Color(targetRef.color), countItems,
                countAge, agedParts,
            )
            is CardRef.Named -> {
                val storage = namedStorage!!
                if (countItems != null) {
                    val answer = PlatformServices.storage.countStock(storage, countItems, countAge, pred)
                    if (answer.fromCopy) agedParts.add(storage to answer.count)
                    answer.count
                } else PlatformServices.storage.countStacksByPredicate(storage, pred)
            }
        }
        fun clampInt(n: Long): Int = n.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val current = clampInt(total)
        // Live unless some storage really answered from an older copy (only AE2 keeps one).
        val countWasLive = agedParts.isEmpty()
        /** The count with every aged answer replaced by a live one. Only valid before
         *  anything moves, the other storages' answers are from the first count. */
        fun liveStock(): Int {
            var live = total
            for ((storage, aged) in agedParts) {
                live += PlatformServices.storage.countStacksOfItems(storage, countItems!!, pred) - aged
            }
            return clampInt(live)
        }

        val stock = StockNeed(keepAmount, pendingCraftCount, current, countWasLive, ::liveStock)
        var need = stock.staleNeed
        if (need <= 0) return endBusyStretch()

        // A shortage seen in an aged copy is counted again live before anything is
        // moved or crafted for it, so stock a player or machine added meanwhile isn't
        // pulled (into a full grid that may overflow into a condenser) or crafted again.
        // Only a stocker that is about to act pays for the live count: the craft-only
        // path confirms inside issueCraft, after the cheap reasons not to craft.
        // Pool into the pool, or a channel into itself, moves nothing (see movePoolToTarget),
        // so `ensure(...):to(network)` doesn't count as pulling.
        val pulls = mode != StockerMode.CRAFT_ONLY && resolvedSources.any { source ->
            when (source) {
                is ResolvedRef.Pool -> targetRef !is CardRef.Pool
                is ResolvedRef.ChannelPool -> !(targetRef is CardRef.Channel && targetRef.color == source.color)
                is ResolvedRef.Card -> true
            }
        }
        val drains = mode == StockerMode.CRAFT_ONLY && (targetRef is CardRef.Named || targetRef is CardRef.Channel)
        if (pulls || drains) {
            need = stock.liveNeed()
            if (need <= 0) return endBusyStretch()
        }

        // Counting isn't moving: the moves below get their full time however long the
        // count took (a big storage, a shared copy being made).
        restartMoveClock()

        // 2. Pulling phase (PULL_ONLY / POOL_ONLY / POOL_OR_CRAFT).
        if (mode != StockerMode.CRAFT_ONLY) {
            need = pullIntoTarget(snapshot, level, targetRef, filterPred, need)
            if (need <= 0) return endBusyStretch()
        }

        // 2b. CRAFT_ONLY with a Named/Channel target: the CPU writes craft output back into
        // the network pool, so we still have to drain pool → target each tick or the items
        // pile up in storage and never reach the named card. POOL_OR_CRAFT already does
        // this implicitly through its `[Pool]` source in step 2, CRAFT_ONLY has empty
        // sources so it needs the explicit move. Pool target needs no drain (CPU's flush
        // already lands in the pool).
        if (mode == StockerMode.CRAFT_ONLY && (targetRef is CardRef.Named || targetRef is CardRef.Channel)) {
            val drained = capped(need.toLong()) { movePoolToTarget(snapshot, level, targetRef, filterPred, it) }
            need = (need - drained.toInt()).coerceAtLeast(0)
            if (need <= 0) return endBusyStretch()
        }

        // 2c. Out of move time (the moves themselves were slow): the pulls or drains
        //     above may have been cut short, so the shortage may be stock that's still to be
        //     moved. Don't craft for it this run. After a few such runs in a row craft anyway,
        //     so a stocker whose moves are always that slow isn't stuck for good.
        if ((pulls || drains) && !moveTimeLeft()) {
            lastRunOutOfMoveTime = true
            if (++outOfMoveTimeRuns < MAX_OUT_OF_MOVE_TIME_RUNS) return
            outOfMoveTimeRuns = 0
        }

        // 3. Crafting phase (POOL_OR_CRAFT / CRAFT_ONLY).
        //    Unconfirmed here means nothing moved yet (pulls and drains confirm first).
        if (mode == StockerMode.POOL_OR_CRAFT || mode == StockerMode.CRAFT_ONLY) {
            issueCraft(need, if (stock.confirmed) null else stock::liveNeed)
        }
    }

    /** Moves items from configured sources into the target. Returns the remaining
     *  shortfall after pulling. Iterates the fully-expanded source list so wildcard
     *  sources like `"chest_*"` contribute each matched card individually. */
    private fun pullIntoTarget(
        snapshot: NetworkSnapshot,
        level: net.minecraft.server.level.ServerLevel,
        targetRef: CardRef,
        filterPred: (String) -> Boolean,
        needIn: Int,
    ): Int {
        var need = needIn
        for (source in resolvedSources) {
            if (need <= 0) break
            when (source) {
                is ResolvedRef.Card -> {
                    val srcStorage = CardStorage.forCard(level, source.snapshot, source.faceOverride) ?: continue
                    need -= capped(need.toLong()) { moveFromStorageToTarget(snapshot, level, srcStorage, targetRef, filterPred, it) }
                        .toInt().coerceAtLeast(0)
                }
                is ResolvedRef.Pool -> {
                    need -= capped(need.toLong()) { movePoolToTarget(snapshot, level, targetRef, filterPred, it) }
                        .toInt().coerceAtLeast(0)
                }
                is ResolvedRef.ChannelPool -> {
                    need -= capped(need.toLong()) {
                        movePoolToTarget(
                            snapshot, level, targetRef, filterPred, it,
                            sourceChannel = damien.nodeworks.network.ChannelFilter.Color(source.color),
                        )
                    }.toInt().coerceAtLeast(0)
                }
            }
        }
        return need.coerceAtLeast(0)
    }

    private fun moveFromStorageToTarget(
        snapshot: NetworkSnapshot,
        level: net.minecraft.server.level.ServerLevel,
        source: ItemStorageHandle,
        targetRef: CardRef,
        filterPred: (String) -> Boolean,
        maxCount: Long,
    ): Long = when (targetRef) {
        is CardRef.Named -> {
            val card = resolvedTarget as? ResolvedRef.Card
            val destStorage = card?.let { CardStorage.forCard(level, it.snapshot, it.faceOverride) }
            // A Storage Card target only takes what its own rules allow, on top of ours.
            val cardAccept = card?.let { CardStorage.acceptFilter(level, it.snapshot) }
            val accept: (net.minecraft.world.item.ItemStack) -> Boolean =
                if (cardAccept == null) stackPred else { stack -> stackPred(stack) && cardAccept(stack) }
            if (destStorage == null || !CardStorage.hasRoom(source, destStorage, filterPred, maxCount, accept)) 0L
            else PlatformServices.storage.moveItems(source, destStorage, filterPred, maxCount, accept = accept)
        }
        is CardRef.Pool -> NetworkStorageHelper.insertItems(
            level, snapshot, source, "*",
            maxCount, engine.routeTable, null, engine.inventoryCache,
            damien.nodeworks.network.ChannelFilter.All,
            stackPred = stackPred,
        )
        is CardRef.Channel -> NetworkStorageHelper.insertItems(
            level, snapshot, source, "*",
            maxCount, engine.routeTable, null, engine.inventoryCache,
            damien.nodeworks.network.ChannelFilter.Color(targetRef.color),
            stackPred = stackPred,
        )
    }

    private fun movePoolToTarget(
        snapshot: NetworkSnapshot,
        level: net.minecraft.server.level.ServerLevel,
        targetRef: CardRef,
        filterPred: (String) -> Boolean,
        maxCount: Long,
        sourceChannel: damien.nodeworks.network.ChannelFilter = damien.nodeworks.network.ChannelFilter.All,
    ): Long {
        // Whole-pool target with whole-pool source is a no-op (items would shuffle).
        // Channel target with same-channel source is also a no-op.
        if (targetRef is CardRef.Pool && sourceChannel == damien.nodeworks.network.ChannelFilter.All) return 0L
        if (targetRef is CardRef.Channel && sourceChannel is damien.nodeworks.network.ChannelFilter.Color &&
            sourceChannel.color == targetRef.color) return 0L

        // Channel/Pool target: route source items through the channel-aware insert.
        if (targetRef is CardRef.Pool || targetRef is CardRef.Channel) {
            val targetChannel = if (targetRef is CardRef.Channel)
                damien.nodeworks.network.ChannelFilter.Color(targetRef.color)
            else damien.nodeworks.network.ChannelFilter.All
            var remaining = maxCount
            var totalMoved = 0L
            for (card in NetworkStorageHelper.getStorageCards(snapshot)) {
                if (remaining <= 0L || damien.nodeworks.platform.MoveDeadline.expired()) break
                if (!sourceChannel.matches(card.channel)) continue
                val srcStorage = NetworkStorageHelper.getStorage(level, card) ?: continue
                val moved = NetworkStorageHelper.insertItems(
                    level, snapshot, srcStorage, "*",
                    remaining, engine.routeTable, null, engine.inventoryCache,
                    targetChannel,
                    stackPred = stackPred,
                )
                totalMoved += moved
                remaining -= moved
            }
            return totalMoved
        }

        // Card target. A Storage Card only takes what its own rules allow.
        val card = resolvedTarget as? ResolvedRef.Card ?: return 0L
        val destStorage = CardStorage.forCard(level, card.snapshot, card.faceOverride) ?: return 0L
        val accept = CardStorage.acceptFilter(level, card.snapshot)
        val cache = engine.inventoryCache
        var remaining = maxCount
        var totalMoved = 0L
        for (poolCard in NetworkStorageHelper.getStorageCards(snapshot)) {
            if (remaining <= 0L || damien.nodeworks.platform.MoveDeadline.expired()) break
            if (!sourceChannel.matches(poolCard.channel)) continue
            val storage = NetworkStorageHelper.getStorage(level, poolCard) ?: continue
            // Per-variant move so the cache gets a paired onExtracted for
            // each item leaving the pool (see [Importer.movePoolToCard]) and
            // two variants of one itemId aren't conflated.
            val infos = PlatformServices.storage.findAllItemInfo(storage) { filterPred(it) }
            for (info in infos) {
                if (remaining <= 0L || damien.nodeworks.platform.MoveDeadline.expired()) break
                val wantHash = damien.nodeworks.script.BufferKey.componentsHash(info.componentsPatch)
                val moved = PlatformServices.storage.moveItemsByStackPredicate(
                    storage, destStorage,
                    { stack ->
                        val sid = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.item)?.toString()
                        sid == info.itemId && damien.nodeworks.script.BufferKey.componentsHash(stack) == wantHash &&
                            (accept == null || accept(stack)) && stackPred(stack)
                    },
                    remaining,
                )
                totalMoved += moved
                remaining -= moved
                if (moved > 0L) cache?.onExtracted(info.itemId, info.hasData, moved, info.componentsPatch)
            }
        }
        return totalMoved
    }

    /** Submit a craft to the CPU for [need] items, coalesced to [batchSize] if set.
     *
     *  Under the scheduler based CPU model the executor flushes the CPU buffer back
     *  to the pool on plan completion, so this preset only tracks the in-flight
     *  count. Once the pending job completes (success or failure), the next tick
     *  reassesses current stock and queues another batch if one is still needed.
     *
     *  Planning builds the whole craft tree, which is costly in a big modpack, so a
     *  stocker that can't craft doesn't pay for it on every run: with every CPU busy it
     *  skips planning, and after a failed plan it waits out [craftBackoff]. */
    private fun issueCraft(staleNeed: Int, liveNeed: (() -> Int)? = null) {
        var confirmed: Int? = null
        /** The shortage counted live (once) if the stale count came from an older copy. */
        fun confirmNeed(): Int = confirmed ?: (liveNeed?.invoke() ?: staleNeed).also { confirmed = it }
        val snapshot = lastSnapshotSeen ?: return
        val output = craftTarget ?: return
        if ((if (batchSize > 0) batchSize else staleNeed) <= 0) return

        val level = engine.level
        val now = level.gameTime
        if (!craftBackoff.ready(now)) return
        waitingOnCpus?.let { cpus ->
            val stale = now - waitingSince !in 0 until BUSY_REPLAN_TICKS
            if (!stale && !CraftingHelper.anyIdle(level, snapshot, cpus)) {
                reportCraftFailure(CraftingHelper.ALL_CPUS_BUSY, now) { confirmNeed() > 0 }
                return
            }
            waitingOnCpus = null
        }
        when (CraftingHelper.cpuAvailability(level, snapshot)) {
            CraftingHelper.CpuAvailability.IDLE -> {}
            CraftingHelper.CpuAvailability.ALL_BUSY -> {
                reportCraftFailure(CraftingHelper.ALL_CPUS_BUSY, now) { confirmNeed() > 0 }
                return
            }
            CraftingHelper.CpuAvailability.NONE_FORMED -> {
                // Only a real shortage counts as a failed craft: one seen in an older copy
                // could otherwise hold the stocker back after a CPU forms.
                if (confirmNeed() <= 0) return endBusyStretch()
                craftBackoff.onFailure(now, intervalTicks)
                reportCraftFailure(CraftingHelper.noFormedCpuReason(snapshot), now)
                return
            }
        }

        // Checked last, after the cheap reasons not to craft, so a stocker that can't
        // craft anyway doesn't pay for a live count on every run.
        val batch = StockNeed.craftBatch(confirmNeed(), batchSize) ?: return endBusyStretch()

        CraftingHelper.currentPendingJob = null
        val result = try {
            CraftingHelper.craft(
                output.itemId, batch, level, snapshot,
                componentsPatch = output.componentsPatch ?: net.minecraft.core.component.DataComponentPatch.EMPTY,
                cache = engine.inventoryCache,
                processingHandlers = engine.processingHandlers.takeIf { it.isNotEmpty() },
                callerScheduler = engine.scheduler,
            )
        } catch (e: Exception) {
            // A modded recipe that throws while planning. The preset logs it, the backoff
            // keeps it from being planned (and thrown) again on every run.
            CraftingHelper.currentPendingJob = null
            craftBackoff.onFailure(now, intervalTicks)
            endBusyStretch()
            throw e
        }
        val pending = CraftingHelper.currentPendingJob
        CraftingHelper.currentPendingJob = null

        if (result == null && pending == null) {
            val reason = CraftingHelper.lastFailReason
            val busyFitting = CraftingHelper.lastBusyFittingCpus
            if (reason == CraftingHelper.ALL_CPUS_BUSY && busyFitting.isNotEmpty()) {
                // Not a reason to back off: the craft can start the moment one of these
                // frees up, and checking that costs next to nothing.
                waitingOnCpus = busyFitting
                waitingSince = now
            } else {
                craftBackoff.onFailure(now, intervalTicks)
            }
            reason?.let { reportCraftFailure(it, now) }
            return
        }

        endBusyStretch()
        pendingCraftCount += batch
        // The wait resets only once a craft finishes. One that fails while running (its
        // recipe gone after a pack update, a handler that never delivers) counts as a
        // failed plan, or the stocker would submit it again on every run.
        val decrement: (Boolean) -> Unit = { success ->
            pendingCraftCount = (pendingCraftCount - batch).coerceAtLeast(0)
            countLiveNext = true
            if (success) craftBackoff.reset()
            else craftBackoff.onFailure(engine.level.gameTime, intervalTicks)
        }
        if (pending != null && !pending.isComplete) {
            pending.onCompleteCallback = decrement
        } else {
            // Synchronous completion (rare), decrement immediately.
            decrement(true)
        }
    }

    /** Log why a craft didn't start. Missing ingredients and busy CPUs are transient,
     *  expected conditions for a stocker (it's literally watching for stock to fall
     *  short), silenced by default. `:verbose()` opts in but rate-limits so a stuck
     *  stocker reports its block only on change or after a quiet period. Other planning
     *  failures (no CPU, no handler, buffer too small) always surface. */
    private fun reportCraftFailure(reason: String, tick: Long, stillNeeded: () -> Boolean = { true }) {
        if (reason == CraftingHelper.ALL_CPUS_BUSY) noteBusyCpus(tick, stillNeeded) else endBusyStretch()
        val transient = reason.startsWith("Missing ingredients") || reason == CraftingHelper.ALL_CPUS_BUSY
        if (transient && !verboseLogging) return
        val changed = reason != lastLoggedReason
        val quiet = tick - lastLoggedTick >= VERBOSE_REPEAT_TICKS
        if (!transient || changed || quiet) {
            engine.logError("[stocker] $reason")
            lastLoggedReason = reason
            lastLoggedTick = tick
        }
    }

    /** Busy CPUs are expected for a while, so they're silent by default. A stocker that
     *  has waited on them for [BUSY_NOTICE_TICKS] says so once, so it doesn't look like
     *  it stopped working for no reason. `:verbose()` already logs every wait.
     *  [stillNeeded] recounts the shortage live before the notice, in case the count
     *  came from an older copy and the stock has since arrived. */
    private fun noteBusyCpus(tick: Long, stillNeeded: () -> Boolean) {
        val since = busySince ?: tick.also { busySince = it }
        if (busyNoticeLogged || verboseLogging || tick - since < BUSY_NOTICE_TICKS) return
        if (!stillNeeded()) return endBusyStretch()
        // Dropped by the network's error-log limit: try again on the next run.
        busyNoticeLogged = engine.tryLogError(
            "[stocker] Waiting for a Crafting CPU for over ${BUSY_NOTICE_TICKS / 20} s: " +
                CraftingHelper.ALL_CPUS_BUSY
        )
    }

    /** The stocker crafted, stopped needing to, or failed for another reason: a later
     *  wait on busy CPUs starts its own stretch. */
    private fun endBusyStretch() {
        busySince = null
        busyNoticeLogged = false
    }

    override fun populateMethods(t: LuaTable) {
        val selfRef = this
        t.set("to", object : TwoArgFunction() {
            override fun call(selfArg: LuaValue, destArg: LuaValue): LuaValue {
                selfRef.to(CardRefs.fromLua(destArg))
                return selfRef.toLuaTable()
            }
        })
        t.set("keep", object : TwoArgFunction() {
            override fun call(selfArg: LuaValue, nArg: LuaValue): LuaValue {
                selfRef.keep(nArg.checkint())
                return selfRef.toLuaTable()
            }
        })
        t.set("batch", object : TwoArgFunction() {
            override fun call(selfArg: LuaValue, nArg: LuaValue): LuaValue {
                selfRef.batch(nArg.checkint())
                return selfRef.toLuaTable()
            }
        })
        t.set("filter", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                selfRef.filter(RuleSet.rulesFromArgs(args, 2))
                return selfRef.toLuaTable()
            }
        })
        t.set("except", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                selfRef.except(RuleSet.rulesFromArgs(args, 2))
                return selfRef.toLuaTable()
            }
        })
        t.set("verbose", object : OneArgFunction() {
            override fun call(selfArg: LuaValue): LuaValue {
                selfRef.verbose()
                return selfRef.toLuaTable()
            }
        })
    }

    companion object {
        /** Quiet window before a repeating verbose failure is re-logged. ~5 s
         *  at 20 tps keeps the log readable when a stocker sits stuck. */
        private const val VERBOSE_REPEAT_TICKS = 100L

        /** How long a stocker waits on the CPUs that fit its craft before planning again
         *  regardless, 30 s at 20 tps. */
        private const val BUSY_REPLAN_TICKS = 600L

        /** How long a stocker waits on busy CPUs before it says so once outside
         *  `:verbose()`, 60 s at 20 tps. */
        private const val BUSY_NOTICE_TICKS = 1200L

        /** Runs in a row that may skip crafting because move time ran out, see tickOnce. */
        private const val MAX_OUT_OF_MOVE_TIME_RUNS = 3
    }
}

/** The shortage a stocker acts on. [staleCount] may come partly from shared copies a few
 *  ticks old (unless [countWasLive]); [liveCount] counts again live. Nothing may be pulled,
 *  drained or crafted for a shortage only the copies show: the stocker asks [liveNeed]
 *  first. Kept apart from the stocker so that rule can be tested without a world. */
internal class StockNeed(
    private val keep: Int,
    private val pending: Int,
    staleCount: Int,
    countWasLive: Boolean,
    private val liveCount: () -> Int,
) {
    /** The shortage the first count shows. Nothing to do when it is 0 or less. */
    val staleNeed: Int = keep - staleCount - pending

    private var live: Int? = if (countWasLive) staleNeed else null

    /** True once the shortage is known from a live count. */
    val confirmed: Boolean get() = live != null

    /** The shortage from a live count, counted at most once. Only valid before anything
     *  moved this run. */
    fun liveNeed(): Int = live ?: (keep - liveCount() - pending).also { live = it }

    companion object {
        /** How many to craft for a live-confirmed [need], or null for none. */
        fun craftBatch(need: Int, batchSize: Int): Int? =
            if (need <= 0) null else if (batchSize > 0) batchSize else need
    }
}
