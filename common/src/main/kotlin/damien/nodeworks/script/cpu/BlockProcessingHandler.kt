package damien.nodeworks.script.cpu

import damien.nodeworks.block.entity.CraftingCoreBlockEntity
import damien.nodeworks.block.entity.ProcessingHandlerBlockEntity
import damien.nodeworks.block.entity.ProcessingStorageBlockEntity
import damien.nodeworks.network.CardSnapshot
import damien.nodeworks.network.ChannelFilter
import damien.nodeworks.network.NetworkDiscovery
import damien.nodeworks.network.NetworkSnapshot
import damien.nodeworks.platform.PlatformServices
import damien.nodeworks.script.BufferSource
import damien.nodeworks.script.CardHandle
import damien.nodeworks.script.CraftingHelper
import damien.nodeworks.script.NetworkStorageHelper
import damien.nodeworks.script.ProcessingJob
import damien.nodeworks.script.ResumeScheduler
import net.minecraft.core.registries.BuiltInRegistries
import damien.nodeworks.script.BufferKey
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.item.ItemStack
import org.slf4j.LoggerFactory

/**
 * Block-side equivalent of a Lua Processing Handler. Driven entirely by the BE's
 * channel configuration:
 *
 *  - **Inputs:** for each declared input slot, look up its per-itemId channel on
 *    the BE, find storage cards on the **front** (micro) network with a matching
 *    channel, and atomically move the slot's items from the CPU buffer into
 *    those cards (mirroring `items.slotName:insert(card)` from the Lua side).
 *  - **Outputs:** find storage cards on the front network with the BE's
 *    [ProcessingHandlerBlockEntity.outputChannel], wrap them as
 *    [CardHandle.StorageGetter]s, and call [ProcessingJob.startPoll] to register
 *    the same async pull machinery the Lua path uses.
 *
 * Sharing across multiple PHandlers on a merged micro-network is naturally
 * supported: each handler walks the front face independently and the BFS gives
 * the same network to all handlers whose front faces touch. Channels disambiguate
 * traffic.
 */
object BlockProcessingHandler {

    private val logger = LoggerFactory.getLogger("nodeworks-block-handler")

    /** Outcome of a one-shot block-handler invocation. The CPU executor maps
     *  these onto [damien.nodeworks.script.cpu.CraftScheduler.OpResult] in the
     *  same shape it already uses for the Lua path. */
    sealed class InvokeResult {
        /** Inputs routed, output pull registered. The executor stashes
         *  [pending] + [job] for the existing poll loop. */
        data class InProgress(
            val pending: CraftingHelper.PendingHandlerJob,
            val job: ProcessingJob,
        ) : InvokeResult()
        /** Output pull completed during invocation (rare, the recipe's
         *  outputs were sitting in the cards already). */
        data class CompletedSync(val pending: CraftingHelper.PendingHandlerJob) : InvokeResult()
        class WaitingForPeers(val ticks: Int) : InvokeResult()
        /** Routing failed for a recoverable reason (no capacity, no matching
         *  cards). Executor treats this like the Lua "destination unavailable"
         *  retry path. [machineFull] marks a machine with no room for the inputs, which is
         *  only a wait while another job is still running in it, see [machineBusy]. */
        data class Retry(val reason: String, val machineFull: Boolean = false) : InvokeResult()
        /** Routing failed for a permanent reason on this op (no output cards
         *  configured at all, partial input commitment that can't be unwound).
         *  Executor fails the op. */
        data class Failed(val reason: String) : InvokeResult()
    }

    /** Register the output pull for inputs that just went in. */
    private fun startJob(
        cpu: CraftingCoreBlockEntity,
        level: ServerLevel,
        api: ProcessingStorageBlockEntity.ProcessingApiInfo,
        handlerLevel: ServerLevel,
        outputCards: List<CardSnapshot>,
        bulkOutputOverride: List<Pair<damien.nodeworks.script.RecipeIngredient, Long>>?,
        opId: Int,
    ): InvokeResult {
        val pending = CraftingHelper.PendingHandlerJob()
        if (api.serial) {
            CraftingHelper.addActiveSerialJob(api.name)
            pending.onCompleteCallback = { CraftingHelper.removeActiveSerialJob(api.name) }
        }
        val scheduler = ResumeScheduler.scheduler
        val job = ProcessingJob(api, cpu, level, scheduler, pending, bulkOutputOverride, opId)
        // Output cards' (pos, face) coords double as the poll's resume
        // targets so a reload mid-process restarts the poll instead of
        // re-invoking the handler against an already-drained buffer. They also
        // name the machines whose collectors the job joins, read the same way a
        // card reads its block.
        val pullTargets = outputCards.mapNotNull { card ->
            val cap = card.capability as? damien.nodeworks.card.StorageSideCapability
                ?: return@mapNotNull null
            cap.adjacentPos to cap.defaultFace
        }.distinct()
        val getters = ProcessingJob.targetGetters(handlerLevel, pullTargets, handlerLevel.dimension(), emptyList())
        job.startPoll(getters, pullTargets, handlerLevel.dimension())

        // startPoll completes synchronously when outputs were sitting in the
        // cards already; the pending result reflects that.
        if (pending.isComplete) return InvokeResult.CompletedSync(pending)
        return InvokeResult.InProgress(pending, job)
    }

    /** A chunked call's outcome and how many whole batches it actually sent. */
    data class BatchInvoke(val result: InvokeResult, val batches: Long)

    /**
     * Send up to [maxBatches] whole batches in one handler call, a step of batches at a
     * time with every input of a step sent before the next step starts. A machine that has
     * room for some batches but not all of them gets as many complete sets as fit, instead
     * of the first input's whole order and none of the rest. Each step is at most one stack
     * of each input, and is checked by simulating all of its inputs together first, so two
     * inputs that would fight over one machine slot are caught before anything moves.
     * [inputs] carry one batch's count per slot. Returns [InvokeResult.Retry] with 0
     * batches when not even one fits.
     */
    internal fun invokeBatches(
        cpu: CraftingCoreBlockEntity,
        level: ServerLevel,
        api: ProcessingStorageBlockEntity.ProcessingApiInfo,
        handlerBE: ProcessingHandlerBlockEntity,
        maxBatches: Long,
        opId: Int,
        inputs: List<damien.nodeworks.script.RecipeIngredient>,
        channelKeys: List<damien.nodeworks.script.BufferKey.Key>,
        bankWait: BankWait? = null,
    ): BatchInvoke {
        val handlerLevel = handlerBE.level as? ServerLevel ?: return BatchInvoke(
            InvokeResult.Failed("handler block at ${handlerBE.blockPos} has no server level"), 0L,
        )
        val microSnapshot = NetworkDiscovery.discoverNetwork(handlerLevel, handlerBE.blockPos.relative(handlerBE.frontFace))
        val outputChannelFilter = ChannelFilter.Color(handlerBE.outputChannel)
        val outputCards = NetworkStorageHelper.getStorageCards(microSnapshot)
            .filter { outputChannelFilter.matches(it.channel) }
        if (outputCards.isEmpty()) {
            return BatchInvoke(InvokeResult.Failed(
                "no output storage cards on micro-network with channel ${handlerBE.outputChannel.name.lowercase()}"
            ), 0L)
        }

        val slots = inputs.mapIndexedNotNull { idx, ingr ->
            if (ingr.count <= 0) return@mapIndexedNotNull null
            val key = ingr.bufferKey()
            val channelKey = channelKeys.getOrNull(idx) ?: key
            val color = handlerBE.getInputChannel(channelKey)
            StepSlot(
                ingr, key, color, ingr.count.toLong(),
                inputCards(handlerLevel, microSnapshot, key.itemId, ingr, ChannelFilter.Color(color)),
            )
        }

        // Each machine is one block the input cards face. The batches are shared out
        // between the machines that have a card for every input, so a bank of eight
        // furnaces cooks 40 batches five apiece instead of all 40 in the first furnace,
        // and no batch is ever split across two blocks. Only when no block takes every
        // input (one chest per ingredient) are the cards filled as one pool, as before.
        // Machines in card priority order, so the ones probed first are the ones that get
        // batches first, and a large bank is only probed as far as the batches reach.
        // Out of Distributed mode a call fills one machine before the next, for machines
        // that run a large batch at once, and the machines no job is running in come first
        // within a priority, so two recipes run in two machines instead of queuing in one.
        val distributed = handlerBE.distributed
        val grouped = machineGroups(slots)
        val machines = if (distributed) grouped.sortedByDescending { it.topPriority } else {
            val busy = damien.nodeworks.script.ResumeScheduler.scheduler.busyMachines()
            val dim = handlerLevel.dimension()
            grouped.sortedWith(compareByDescending<Machine> { it.topPriority }
                .thenBy { net.minecraft.core.GlobalPos.of(dim, it.pos) in busy })
        }
        val bank = MachineBank(IntArray(machines.size) { machines[it].topPriority }, spread = distributed) { i ->
            probeMachine(handlerLevel, machines[i].slots, maxBatches)
        }
        val outcome = bank.dispatch(maxBatches, waitForPeers = {
            bankWait?.delay(level.gameTime) { machineBusy(handlerLevel, outputCards) } ?: 0
        }) { i, share ->
            sendSteps(handlerLevel, cpu, api, machines[i].slots, share)
        } ?: sendSteps(handlerLevel, cpu, api, slots, maxBatches)
        if (outcome.retryAfter > 0) return BatchInvoke(InvokeResult.WaitingForPeers(outcome.retryAfter), 0L)
        val (sent, reason, full, lostInputs) = outcome
        if (lostInputs) {
            // Part of a batch is stuck in a machine that wouldn't give it back. Carrying on
            // would send more after it and strand those too, so the op fails and says so.
            return BatchInvoke(InvokeResult.Failed(
                "an input of '${api.name}' couldn't be pulled back out of a machine after a refused insert, " +
                    "check the machine for a partial batch"
            ), sent)
        }
        if (sent <= 0L) {
            return BatchInvoke(InvokeResult.Retry(reason ?: "the machine has no room for even one batch of '${api.name}'", machineFull = full), 0L)
        }
        val outputs = api.outputs.map { it to it.count.toLong() * sent }
        return BatchInvoke(startJob(cpu, level, api, handlerLevel, outputCards, outputs, opId), sent)
    }

    private class StepSlot(
        val ingredient: damien.nodeworks.script.RecipeIngredient,
        val key: damien.nodeworks.script.BufferKey.Key,
        val color: net.minecraft.world.item.DyeColor,
        val perBatch: Long,
        val cards: List<CardSnapshot>,
    )

    /** One machine: the block its cards face ([pos]), the recipe's slots narrowed to its cards, and
     *  the highest priority among those cards, an upper bound on its [MachineProbe.priority]. */
    private class Machine(val pos: net.minecraft.core.BlockPos, val slots: List<StepSlot>) {
        val topPriority: Int = slots.maxOf { slot ->
            slot.cards.maxOf { (it.capability as? damien.nodeworks.card.StorageSideCapability)?.priority ?: 0 }
        }
    }

    /** The blocks, in card order, that have a card for every input. Inputs split over blocks
     *  that no single block covers (one chest per ingredient) give none, and are then routed as
     *  one pool. Whether a block can really run the recipe is the probe's question. */
    private fun machineGroups(slots: List<StepSlot>): List<Machine> {
        if (slots.isEmpty()) return emptyList()
        val bySlot = slots.map { slot -> slot.cards.groupBy { it.capability.adjacentPos } }
        val order = LinkedHashSet<net.minecraft.core.BlockPos>()
        for (cards in bySlot) order += cards.keys
        return order.filter { pos -> bySlot.all { pos in it } }.map { pos ->
            Machine(pos, slots.mapIndexed { i, slot ->
                StepSlot(slot.ingredient, slot.key, slot.color, slot.perBatch, bySlot[i].getValue(pos))
            })
        }
    }

    /**
     * Each input is first checked on its own. When that can read wrong, the joint simulate,
     * which places every input together, settles it: several inputs (competing for one slot,
     * or one taken only once another is in) or several cards for one input (two faces of
     * one inventory counting its room twice). A machine never counts room for a batch it
     * would refuse, so it is never handed a share it can't take.
     */
    private fun probeMachine(level: ServerLevel, slots: List<StepSlot>, maxBatches: Long): MachineProbe {
        var best = maxBatches
        var priority: Int? = null
        var hasStorage = true
        var anyStorage = false
        var anyTook = false
        // Per input, the most one card took on its own: a bound that can't count one
        // inventory twice, for backends the joint simulate can't place into (ME).
        var singleCardBest = maxBatches
        for (slot in slots) {
            val need = slot.perBatch * maxBatches
            var capacity = 0L
            var storageSeen = false
            var bestCard = 0L
            for (card in slot.cards) {
                if (capacity >= need) break
                val dest = NetworkStorageHelper.getStorage(level, card) ?: continue
                storageSeen = true
                anyStorage = true
                val took = try {
                    simulateInsert(dest, slot.ingredient.stack, need - capacity)
                } catch (_: Exception) { 0L }
                if (took > 0L) {
                    capacity += took
                    bestCard = maxOf(bestCard, took)
                    val p = (card.capability as? damien.nodeworks.card.StorageSideCapability)?.priority ?: 0
                    priority = maxOf(priority ?: p, p)
                }
            }
            if (!storageSeen) hasStorage = false
            singleCardBest = minOf(singleCardBest, bestCard / slot.perBatch)
            if (capacity > 0L) anyTook = true
            best = minOf(best, capacity / slot.perBatch)
        }
        if (!hasStorage) best = 0L
        if (anyTook && hasStorage && (slots.size > 1 || slots.any { it.cards.size > 1 })) {
            val exact = booleanArrayOf(true)
            best = jointCap(level, slots, if (best > 0L) best else maxBatches, exact)
            // A card that couldn't join the simulation was asked on its own against storage
            // the others' inserts never touched, so two cards on one ME endpoint can count its
            // room twice. Keep to what one card per input takes then.
            if (!exact[0] && slots.any { it.cards.size > 1 }) best = minOf(best, singleCardBest)
        }
        return MachineProbe(best.coerceAtLeast(0L), priority ?: 0, anyStorage)
    }

    /** Most whole batches, up to [upTo], the joint simulate fits. One simulate when not even
     *  one batch fits and two when all of [upTo] does, otherwise a binary search between. */
    private fun jointCap(level: ServerLevel, slots: List<StepSlot>, upTo: Long, exact: BooleanArray): Long {
        if (upTo <= 0L || !stepFits(level, slots, 1L, exact)) return 0L
        if (upTo == 1L || stepFits(level, slots, upTo, exact)) return upTo
        var lo = 1L   // fits
        var hi = upTo // doesn't
        while (hi - lo > 1L) {
            val mid = lo + (hi - lo) / 2L
            if (stepFits(level, slots, mid, exact)) lo = mid else hi = mid
        }
        return lo
    }

    /** Each step commits whole batches or reverses its own deliveries. */
    private fun sendSteps(
        handlerLevel: ServerLevel,
        cpu: CraftingCoreBlockEntity,
        api: ProcessingStorageBlockEntity.ProcessingApiInfo,
        slots: List<StepSlot>,
        maxBatches: Long,
    ): StepOutcome {
        // At most one stack of each input per step, so the joint simulate stays close to
        // what the slot-by-slot real inserts do.
        val oneStackStep = slots.minOfOrNull { (it.ingredient.stack.maxStackSize.toLong() / it.perBatch).coerceAtLeast(1L) } ?: 1L
        var step = oneStackStep
        var sent = 0L
        var reason: String? = null
        // Only a machine that refused the inputs is full. A route that failed for another
        // reason (no matching card, buffer short) keeps counting toward the retry limit.
        var full = false
        if (slots.isEmpty()) return StepOutcome(maxBatches, null, false)
        while (sent < maxBatches) {
            val n = minOf(step, maxBatches - sent)
            if (!stepFits(handlerLevel, slots, n)) {
                if (n > 1L) {
                    // The largest step that still fits, by binary search, rather than one
                    // batch at a time: 63 batches of room take one step, not 63.
                    val fits = jointCap(handlerLevel, slots, n - 1L, booleanArrayOf(true))
                    if (fits > 0L) { step = fits; continue }
                }
                reason = "the machine has no room for another batch of '${api.name}'"
                full = slots.all { it.cards.isNotEmpty() }
                break
            }
            val transfers = StepTransfers<CardSnapshot, BufferKey.Key>()
            val failed = slots.firstOrNull { slot ->
                !routeInput(handlerLevel, cpu, slot, slot.perBatch * n, transfers)
            }
            if (failed == null) {
                sent += n
                continue
            }
            val missing = transfers.rollback { card, key, count ->
                recover(handlerLevel, cpu, card, key, count)
            }
            if (missing > 0L) {
                logger.warn("Block handler could not recover {} items for {}", missing, api.name)
                return StepOutcome(sent, null, false, lost = true)
            }
            if (n == 1L) {
                reason = "input ${failed.key.itemId} (channel ${failed.color.name.lowercase()}) couldn't route to a free destination"
                break
            }
            step = n / 2L
        }
        return StepOutcome(sent, reason, full)
    }

    /** Whether [batches] batches of every slot fit at once. Slots are placed in route order,
     *  each over its cards in priority order, all inside one simulation, so inputs competing
     *  for one machine slot see each other even through two cards on the same machine. A
     *  card that can't join the simulation is asked on its own, which can read high, the
     *  real route still refuses cleanly then. */
    private fun stepFits(
        level: ServerLevel,
        slots: List<StepSlot>,
        batches: Long,
        /** Set to false when a card couldn't join the simulation and was asked on its own. */
        exact: BooleanArray? = null,
    ): Boolean =
        PlatformServices.storage.simulateInserts { sim ->
            for (slot in slots) {
                var need = slot.perBatch * batches
                if (need > Int.MAX_VALUE) return@simulateInserts false
                for (card in slot.cards) {
                    if (need <= 0L) break
                    val dest = NetworkStorageHelper.getStorage(level, card) ?: continue
                    val stack = slot.ingredient.stack.copyWithCount(need.toInt())
                    val took = try {
                        sim.insert(dest, stack) ?: run {
                            exact?.set(0, false)
                            simulateInsert(dest, stack, need)
                        }
                    } catch (_: Exception) { 0L }
                    need -= took.coerceIn(0L, need)
                }
                if (need > 0L) return@simulateInserts false
            }
            true
        }

    /** stepFits checked all inputs together. Record what actually lands, and return
     * only the unplaced portion here. The caller owns rollback of the entire step. */
    private fun routeInput(
        level: ServerLevel,
        cpu: CraftingCoreBlockEntity,
        slot: StepSlot,
        count: Long,
        transfers: StepTransfers<CardSnapshot, BufferKey.Key>,
    ): Boolean {
        val bufSrc = BufferSource(cpu, slot.key, count)
        val variantStack = (bufSrc.template.takeUnless { it.isEmpty } ?: slot.ingredient.stack).copyWithCount(1)
        val extracted = bufSrc.extract(count)
        if (extracted < count) {
            bufSrc.returnUnused(extracted)
            return false
        }
        var remaining = extracted
        val maxStack = variantStack.maxStackSize.toLong().coerceAtLeast(1L)
        for (card in slot.cards) {
            if (remaining <= 0L) break
            val dest = NetworkStorageHelper.getStorage(level, card) ?: continue
            var sim = try {
                simulateInsert(dest, variantStack, remaining)
            } catch (_: Exception) { 0L }
            if (sim <= 0L) continue
            // Drain this card's full simulated capacity before moving on, so
            // a multi-stack card doesn't leave a stack behind and trip the
            // rollback path despite having room.
            var cardInserted = 0L
            while (sim > 0L && remaining > 0L) {
                val batch = minOf(sim, remaining, maxStack)
                val toInsert = variantStack.copyWithCount(batch.toInt())
                val inserted = try {
                    PlatformServices.storage.insertItemStack(dest, toInsert).toLong()
                } catch (_: Exception) { 0L }
                if (inserted <= 0L) break  // card stopped accepting despite sim
                cardInserted += inserted
                remaining -= inserted
                sim -= inserted
            }
            transfers.record(card, slot.key, cardInserted)
        }
        bufSrc.returnUnused(remaining)
        return remaining == 0L
    }

    private fun recover(
        level: ServerLevel,
        cpu: CraftingCoreBlockEntity,
        card: CardSnapshot,
        key: BufferKey.Key,
        count: Long,
    ): Long {
        val storage = NetworkStorageHelper.getStorage(level, card) ?: return 0L
        val pulled = try {
            PlatformServices.storage.extractStacksByPredicate(storage, { stack ->
                BuiltInRegistries.ITEM.getKey(stack.item).toString() == key.itemId &&
                    BufferKey.componentsHash(stack) == key.componentsHash
            }, count)
        } catch (_: Exception) { return 0L }
        var recovered = 0L
        for (stack in pulled) {
            if (stack.isEmpty) continue
            val n = stack.count.toLong()
            if (!cpu.addToBuffer(stack, n)) cpu.addToBufferForced(stack, n, false)
            recovered += n
        }
        return recovered
    }

    /** How many of [stack]'s item, its data included, [dest] would take, up to [count]. */
    private fun simulateInsert(dest: damien.nodeworks.platform.ItemStorageHandle, stack: ItemStack, count: Long): Long {
        if (count <= 0L) return 0L
        return PlatformServices.storage.simulateInsertStack(
            dest, stack.copyWithCount(minOf(count, Int.MAX_VALUE.toLong()).toInt()),
        )
    }

    /** Cards on [channel] whose filter accepts this input, in priority order. Shared by
     *  [routeInput] and [fittingBatches] so the probe and the route agree. */
    private fun inputCards(
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        itemId: String,
        ingredient: damien.nodeworks.script.RecipeIngredient?,
        channel: ChannelFilter,
    ): List<CardSnapshot> {
        val registries = level.registryAccess()
        val componentsPatch = ingredient?.stack?.componentsPatch ?: net.minecraft.core.component.DataComponentPatch.EMPTY
        return NetworkStorageHelper.getStorageCards(snapshot).filter { card ->
            if (!channel.matches(card.channel)) return@filter false
            val cap = card.capability as? damien.nodeworks.card.StorageSideCapability
                ?: return@filter true
            cap.acceptsItem(itemId, componentsPatch, registries)
        }
    }

    /** True while any running job (this CPU's or another's) still pulls outputs from a
     *  machine behind [handlerBE]'s output cards. A full machine is then busy, not stuck:
     *  it frees its slots as that job finishes, so an op waiting for room should keep
     *  waiting instead of using up its retries. */
    fun machineBusy(handlerBE: ProcessingHandlerBlockEntity): Boolean {
        val handlerLevel = handlerBE.level as? ServerLevel ?: return false
        val snapshot = NetworkDiscovery.discoverNetwork(handlerLevel, handlerBE.blockPos.relative(handlerBE.frontFace))
        val outputChannel = ChannelFilter.Color(handlerBE.outputChannel)
        val outputs = NetworkStorageHelper.getStorageCards(snapshot).filter { outputChannel.matches(it.channel) }
        return machineBusy(handlerLevel, outputs)
    }

    private fun machineBusy(handlerLevel: ServerLevel, outputs: List<CardSnapshot>): Boolean {
        val machines = outputs.mapNotNull { (it.capability as? damien.nodeworks.card.StorageSideCapability)?.adjacentPos }
            .map { net.minecraft.core.GlobalPos.of(handlerLevel.dimension(), it) }
            .toSet()
        return damien.nodeworks.script.ResumeScheduler.scheduler.hasActiveJobOnMachines(machines)
    }

    /** Most whole batches of [api], up to [maxBatches], whose inputs the handler's input
     *  cards have room for right now, 0 when not even one fits. Simulate only, nothing
     *  moves. Inputs sharing one machine slot are checked separately, so this can read
     *  high, in which case the real route still refuses cleanly. Without output cards it
     *  returns [maxBatches] so [invokeBatches] reports that before moving anything. */
    fun fittingBatches(
        api: ProcessingStorageBlockEntity.ProcessingApiInfo,
        handlerBE: ProcessingHandlerBlockEntity,
        maxBatches: Long,
        inputs: List<damien.nodeworks.script.RecipeIngredient> = api.inputs,
        channelKeys: List<damien.nodeworks.script.BufferKey.Key> = inputs.map { it.bufferKey() },
    ): Long {
        val handlerLevel = handlerBE.level as? ServerLevel ?: return 0L
        val snapshot = NetworkDiscovery.discoverNetwork(handlerLevel, handlerBE.blockPos.relative(handlerBE.frontFace))
        val outputChannel = ChannelFilter.Color(handlerBE.outputChannel)
        if (NetworkStorageHelper.getStorageCards(snapshot).none { outputChannel.matches(it.channel) }) return maxBatches
        // Slots sending one item to one channel share its capacity, so they are summed per
        // batch. The same item bound for two channels is checked on each.
        val perBatch = LinkedHashMap<Pair<damien.nodeworks.script.BufferKey.Key, damien.nodeworks.script.BufferKey.Key>, Pair<damien.nodeworks.script.RecipeIngredient, Long>>()
        for ((idx, ingr) in inputs.withIndex()) {
            val key = ingr.bufferKey()
            val group = key to (channelKeys.getOrNull(idx) ?: key)
            val prev = perBatch[group]
            perBatch[group] = ingr to ((prev?.second ?: 0L) + ingr.count.toLong())
        }
        var best = maxBatches
        for ((group, entry) in perBatch) {
            val (key, channelKey) = group
            val (ingr, count) = entry
            if (count <= 0L) continue
            val channel = ChannelFilter.Color(handlerBE.getInputChannel(channelKey))
            val need = count * best
            var capacity = 0L
            for (card in inputCards(handlerLevel, snapshot, key.itemId, ingr, channel)) {
                if (capacity >= need) break
                val dest = NetworkStorageHelper.getStorage(handlerLevel, card) ?: continue
                capacity += try {
                    simulateInsert(dest, ingr.stack, need - capacity)
                } catch (_: Exception) { 0L }
            }
            best = minOf(best, capacity / count)
            if (best <= 0L) return 0L
        }
        return best
    }
}
