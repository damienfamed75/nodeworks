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
import net.minecraft.resources.Identifier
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
    fun invokeBatches(
        cpu: CraftingCoreBlockEntity,
        level: ServerLevel,
        api: ProcessingStorageBlockEntity.ProcessingApiInfo,
        handlerBE: ProcessingHandlerBlockEntity,
        maxBatches: Long,
        opId: Int,
        inputs: List<damien.nodeworks.script.RecipeIngredient>,
        channelKeys: List<damien.nodeworks.script.BufferKey.Key>,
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
                ingr, key, channelKey, color, ingr.count.toLong(),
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
        val machines = machineGroups(slots).sortedByDescending { it.topPriority }
        var sent = 0L
        var reason: String? = null
        var full = false
        var lostInputs = false
        if (machines.isEmpty()) {
            val outcome = sendSteps(handlerLevel, microSnapshot, cpu, handlerBE, api, slots, maxBatches, scoped = false)
            sent = outcome.sent
            reason = outcome.reason
            full = outcome.full
            lostInputs = outcome.lost
        } else {
            val bank = MachineBank(machines) { probeMachine(handlerLevel, it.slots, maxBatches) }
            var anyRefused = false
            var allRefusalsFull = true
            var lost = false
            while (sent < maxBatches && !lost) {
                val left = maxBatches - sent
                bank.probeEnoughFor(left)
                val shares = bank.plan(left)
                if (shares.all { it <= 0L }) break
                for ((i, share) in shares.withIndex()) {
                    if (share <= 0L) continue
                    val outcome = sendSteps(handlerLevel, microSnapshot, cpu, handlerBE, api, machines[i].slots, share, scoped = true)
                    sent += outcome.sent
                    bank.taken[i] += outcome.sent
                    if (outcome.sent < share) {
                        bank.refused[i] = true
                        anyRefused = true
                        if (reason == null) reason = outcome.reason
                        if (!outcome.full) allRefusalsFull = false
                    }
                    if (outcome.lost) {
                        // A rollback that couldn't pull an input back left part of a batch in
                        // that machine. Sending the batch elsewhere would only strand more, so
                        // the call stops with what it already sent.
                        lost = true
                        break
                    }
                }
            }
            if (sent <= 0L && !lost && bank.allProbed && bank.machines.indices.none { bank.probeAt(it).hasStorage }) {
                // No card of any machine faces a block that holds items (fluid tanks): route as one
                // pool, as before. Blocks that hold items but refuse an input are not told
                // apart from full ones, a full machine can look locked to another item, and
                // pooling then would split one batch across two machines. Such a setup waits,
                // and card filters that keep each input to its own block route it as a pool.
                val outcome = sendSteps(handlerLevel, microSnapshot, cpu, handlerBE, api, slots, maxBatches, scoped = false)
                sent = outcome.sent
                reason = outcome.reason
                full = outcome.full
                lostInputs = outcome.lost
            } else {
                // Nothing sent: every machine refused or had no room, a full machine bank
                // unless a refusal said otherwise.
                full = !lost && (!anyRefused || allRefusalsFull)
            }
            lostInputs = lostInputs || lost
        }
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
        val channelKey: damien.nodeworks.script.BufferKey.Key,
        val color: net.minecraft.world.item.DyeColor,
        val perBatch: Long,
        val cards: List<CardSnapshot>,
    )

    /** One machine: the block its cards face, the recipe's slots narrowed to its cards, and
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
                StepSlot(slot.ingredient, slot.key, slot.channelKey, slot.color, slot.perBatch, bySlot[i].getValue(pos))
            })
        }
    }

    /**
     * [cap]: most whole batches, up to the asked number, the machine has room for.
     * [priority]: the highest priority among its cards that take any of the inputs, so a
     * high-priority card on a side that refuses everything doesn't promote the machine.
     * [hasStorage]: any of its cards faces a block that holds items. A machine whose items
     * sit behind some faces only (a sided machine with a face switched off) is still one, and
     * is never pooled with another, which could split a batch.
     */
    private class MachineProbe(val cap: Long, val priority: Int, val hasStorage: Boolean)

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

    /**
     * The machines of one handler call, probed lazily in priority order. A bank of a thousand
     * furnaces asked for 40 batches probes the first 40 that have room, not all thousand,
     * and gives the same split a full probe would.
     */
    private class MachineBank(val machines: List<Machine>, val probe: (Machine) -> MachineProbe) {
        private val probes = arrayOfNulls<MachineProbe>(machines.size)
        /** Machines probed so far, always a prefix of [machines]. */
        private var probed = 0
        val taken = LongArray(machines.size)
        /** A machine that refused part of its share is out for the rest of the call. */
        val refused = BooleanArray(machines.size)

        val allProbed: Boolean get() = probed == machines.size

        /** The probe of the probed machine at index [i]. */
        fun probeAt(i: Int): MachineProbe = probes[i]!!

        private fun room(i: Int): Long = if (refused[i]) 0L else probes[i]!!.cap - taken[i]

        /**
         * Probe until planning [left] batches over the probed machines gives what planning over
         * all of them would. Unprobed machines have priority at most [ub], the next one's top
         * priority. That holds once the probed machines above [ub] have room for every batch,
         * or the rest fit one apiece on probed machines at [ub] that took nothing yet: those
         * come first in order, so the plan's extras go to them before any unprobed machine.
         */
        fun probeEnoughFor(left: Long) {
            var countedUb: Int? = null
            var above = 0L
            var fresh = 0L
            fun count(i: Int) {
                val ub = countedUb ?: return
                val r = room(i)
                if (r <= 0L) return
                val p = probes[i]!!.priority
                if (p > ub) above += r else if (p == ub && taken[i] == 0L) fresh++
            }
            fun recount() {
                countedUb = if (probed < machines.size) machines[probed].topPriority else null
                above = 0L
                fresh = 0L
                for (i in 0 until probed) count(i)
            }
            recount()
            while (probed < machines.size) {
                if (above >= left || fresh >= left - above) return
                probes[probed] = probe(machines[probed])
                probed++
                // The next machine's priority only falls, so a recount happens once per tier.
                if (probed < machines.size && machines[probed].topPriority == countedUb) count(probed - 1)
                else recount()
            }
        }

        /** Shares of [left] batches over the probed machines, by index into [machines]; the
         *  array covers only the probed prefix, every later machine gets nothing. */
        fun plan(left: Long): LongArray {
            val room = LongArray(probed) { room(it) }
            val priorities = IntArray(probed) { probes[it]!!.priority }
            // Balanced on what each machine already took this call, so a refusal's
            // leftovers even out the survivors instead of piling onto the first.
            return MachineShares.plan(left, room, priorities, taken.copyOf(probed))
        }
    }

    /** [lost]: a failed step couldn't pull every input it had placed back out. */
    private class StepOutcome(val sent: Long, val reason: String?, val full: Boolean, val lost: Boolean = false)

    /** Set when a rollback couldn't recover every item it placed. */
    private class RouteLoss { var lost = false }

    /** Send up to [maxBatches] whole batches a step at a time into the [slots]' cards,
     *  stopping at the first step that won't fit. [scoped] slots hold one machine's cards,
     *  and a failed step then pulls back only from those. */
    private fun sendSteps(
        handlerLevel: ServerLevel,
        microSnapshot: NetworkSnapshot,
        cpu: CraftingCoreBlockEntity,
        handlerBE: ProcessingHandlerBlockEntity,
        api: ProcessingStorageBlockEntity.ProcessingApiInfo,
        slots: List<StepSlot>,
        maxBatches: Long,
        scoped: Boolean,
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
        val loss = RouteLoss()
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
            val moved = mutableListOf<Moved>()
            var failed: StepSlot? = null
            for (slot in slots) {
                val count = slot.perBatch * n
                if (routeInputAtomic(
                        handlerLevel, microSnapshot, cpu, handlerBE,
                        slot.key.itemId, slot.ingredient, count, slot.cards, loss,
                    )
                ) {
                    moved += Moved(slot.key, slot.channelKey, count)
                } else {
                    failed = slot
                    break
                }
            }
            if (failed != null) {
                if (unwindRoutedInputs(
                        handlerLevel, microSnapshot, cpu, handlerBE, moved,
                        if (scoped) slots.flatMap { it.cards }.distinct() else null,
                    ) > 0L
                ) loss.lost = true
                reason = "input ${failed.key.itemId} (channel ${failed.color.name.lowercase()}) couldn't route to a free destination"
                // The simulate said the step fits but the real insert disagreed, and all of it
                // came back. A backend that simulates each input on its own (ME) counts room
                // the inputs share twice, so a smaller step may still go in: halve it, and
                // stop once a single batch is refused or anything was lost.
                if (!loss.lost && n > 1L) {
                    step = n / 2L
                    continue
                }
                break
            }
            if (loss.lost) break
            sent += n
        }
        return StepOutcome(sent, reason, full, loss.lost)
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

    /**
     * Atomic single-item route: pull [count] items of [itemId] from the CPU
     * buffer and insert them across the [snapshot]'s channel-filtered storage
     * cards. Returns true only when the full count fit; on false the buffer
     * is bit-equal to its pre-call state (no partial commit).
     *
     * Cards are walked in priority order with each card's filter
     * ([SideCapability.acceptsItem]) honoured, matching the routing model
     * `network:insert` uses. A high-priority filtered card (e.g. "bamboo
     * only") therefore takes its matching ingredient before a generic
     * unfiltered card on the same channel does.
     */
    private fun routeInputAtomic(
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        cpu: CraftingCoreBlockEntity,
        @Suppress("UNUSED_PARAMETER") handlerBE: ProcessingHandlerBlockEntity,
        itemId: String,
        /** Recipe ingredient for this slot. Carries the full ItemStack
         *  including components so a Potion-of-Strength recipe slot pulls
         *  from the right buffer bucket and inserts the right variant into
         *  the destination card. Null when the caller doesn't have the
         *  ingredient (legacy path, treated as plain item). */
        ingredient: damien.nodeworks.script.RecipeIngredient?,
        count: Long,
        /** The slot's cards: on its channel, filter accepting it, in priority order. */
        cards: List<CardSnapshot>,
        /** Marked when the partial-commit rollback below can't recover everything. */
        loss: RouteLoss? = null,
    ): Boolean {
        val id = Identifier.tryParse(itemId) ?: return false
        val item = BuiltInRegistries.ITEM.getValue(id) ?: return false
        val bufferKey = ingredient?.bufferKey() ?: damien.nodeworks.script.BufferKey.Key(itemId, "")
        val hasData = !bufferKey.isPlain

        // [cards] are already channel- and filter-matched and sorted by priority
        // descending, so walking in order targets filtered + high priority cards first.
        if (cards.isEmpty()) return false

        // The stack as it will really move, data included, so a slot already holding
        // copies with the same data counts as room.
        val probeStack = ingredient?.stack?.takeIf { !it.isEmpty && it.item == item } ?: ItemStack(item)
        // Capacity probe in priority order. Sum simulateInsertItem across
        // qualifying cards until either count is satisfied or we exhaust
        // the list. The simulate primitive is item-only (no components),
        // which can over-count capacity for slots that filter by component,
        // but the worst case is an extra commit-then-rollback pass below.
        var capacity = 0L
        for (card in cards) {
            if (capacity >= count) break
            val dest = NetworkStorageHelper.getStorage(level, card) ?: continue
            capacity += try {
                simulateInsert(dest, probeStack, count - capacity)
            } catch (_: Exception) { 0L }
        }
        if (capacity < count) return false

        // Capacity check passed. Extract from buffer; if buffer somehow has
        // fewer items than declared, return what we did extract and bail.
        // Buffer-key match guarantees we pull the recipe's specific variant
        // (Strength Potion bucket) rather than a generic potion.
        val bufSrc = BufferSource(cpu, bufferKey, count)
        // Snapshot the template BEFORE extracting. If this slot drains the
        // bucket dry, BufferState wipes the bucket and the later template
        // read returns EMPTY → destination card receives a bare uncraftable
        // potion. Recipe ingredient stack is the fallback when the buffer
        // somehow has no template (defensive only).
        val capturedTemplate = bufSrc.template.let { tmpl ->
            when {
                !tmpl.isEmpty -> tmpl.copy()
                ingredient != null -> ingredient.stack.copyWithCount(1)
                else -> ItemStack(item)
            }
        }
        val extracted = bufSrc.extract(count)
        if (extracted < count) {
            bufSrc.returnUnused(extracted)
            return false
        }
        val variantStack = capturedTemplate

        // Commit in priority order. Each card takes whatever its remaining
        // free space allows (per-card sim then real insert). We accumulate
        // committed (card, amount) pairs so we can reverse them if a later
        // card's tryInsertAll disagrees with its simulate - otherwise items
        // already inserted into earlier cards would be silently stranded
        // there when the outer caller treats this slot's `false` return as
        // "nothing happened" and skips it in [unwindRoutedInputs].
        var remaining = extracted
        val maxStack = item.getDefaultMaxStackSize().toLong()
        // Variant hash so the rollback pulls back the exact same variant.
        val variantHash = damien.nodeworks.script.BufferKey.componentsHash(variantStack)
        val committed = ArrayList<Pair<CardSnapshot, Long>>(cards.size)
        for (card in cards) {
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
            if (cardInserted > 0L) committed += card to cardInserted
        }
        if (remaining > 0L) {
            // Real insert accepted less than sim claimed (rare). Pull placed
            // items back so the slot's net effect on buffer + cards is zero.
            for ((card, amount) in committed) {
                val storage = NetworkStorageHelper.getStorage(level, card)
                if (storage == null) {
                    // The block went away with the items in it: nothing to pull back.
                    loss?.lost = true
                    continue
                }
                // Variant-aware rollback so a sibling variant in the card
                // can't be grabbed instead of the one we inserted.
                val pulledStacks = try {
                    PlatformServices.storage.extractStacksByPredicate(
                        storage,
                        { st ->
                            val sid = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(st.item)?.toString()
                            sid == itemId && damien.nodeworks.script.BufferKey.componentsHash(st) == variantHash
                        },
                        amount,
                    )
                } catch (_: Exception) { emptyList() }
                var totalPulled = 0L
                for (stack in pulledStacks) {
                    if (stack.isEmpty) continue
                    val n = stack.count.toLong()
                    // Back past capacity if need be: a buffer already over it from held
                    // outputs must not turn a rollback into lost items.
                    if (!cpu.addToBuffer(stack, n)) cpu.addToBufferForced(stack, n, false)
                    totalPulled += n
                }
                if (totalPulled < amount) {
                    loss?.lost = true
                    logger.warn(
                        "Block handler partial-commit rollback shortfall for {}: {} of {} items recovered from card",
                        itemId, totalPulled, amount,
                    )
                }
            }
            bufSrc.returnUnused(remaining)
            return false
        }
        return true
    }

    /** How many of [stack]'s item, its data included, [dest] would take, up to [count]. */
    private fun simulateInsert(dest: damien.nodeworks.platform.ItemStorageHandle, stack: ItemStack, count: Long): Long {
        if (count <= 0L) return 0L
        return PlatformServices.storage.simulateInsertStack(
            dest, stack.copyWithCount(minOf(count, Int.MAX_VALUE.toLong()).toInt()),
        )
    }

    /** Cards on [channel] whose filter accepts this input, in priority order. Shared by
     *  [routeInputAtomic] and [fittingBatches] so the probe and the route agree. */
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
        val machines = NetworkStorageHelper.getStorageCards(snapshot)
            .filter { outputChannel.matches(it.channel) }
            .mapNotNull { (it.capability as? damien.nodeworks.card.StorageSideCapability)?.adjacentPos }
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
            val item = ingr.stack.item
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

    /** One routed slot: what moved, the authored key its channel is bound to, how many. */
    private data class Moved(
        val bufferKey: damien.nodeworks.script.BufferKey.Key,
        val channelKey: damien.nodeworks.script.BufferKey.Key,
        val count: Long,
    )

    /**
     * Reverse of [routeInputAtomic]: pull each previously-moved input back
     * out of the network cards and return it to the buffer. Used when a
     * later input slot fails to route, so the invocation as a whole leaves
     * the buffer untouched and the executor's conservation check passes.
     *
     * Best-effort: if a destination has been mutated externally between the
     * insert and the rollback (unlikely under single-threaded server tick),
     * we recover what we can, log the shortfall and return how many items it was.
     */
    private fun unwindRoutedInputs(
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        cpu: CraftingCoreBlockEntity,
        handlerBE: ProcessingHandlerBlockEntity,
        moved: List<Moved>,
        /** Pull back only from these cards, the ones the step went into, or from any card. */
        onlyCards: List<CardSnapshot>? = null,
    ): Long {
        var shortfall = 0L
        val allCards = onlyCards ?: NetworkStorageHelper.getStorageCards(snapshot)
        for ((bufferKey, channelKey, count) in moved) {
            // Pull only from cards on the channel the forward route used. Items
            // were JUST placed there a few microseconds ago; scanning the full
            // network would let same-tick mutations from other devices steal
            // items we're trying to recover.
            val channel = ChannelFilter.Color(handlerBE.getInputChannel(channelKey))
            val itemId = bufferKey.itemId
            val wantHash = bufferKey.componentsHash
            var stillNeeded = count
            for (card in allCards) {
                if (stillNeeded <= 0L) break
                if (!channel.matches(card.channel)) continue
                val storage = NetworkStorageHelper.getStorage(level, card) ?: continue
                // Variant-aware unwind: narrow to the specific (itemId, hash)
                // bucket so the rollback grabs the exact potion / dyed armor
                // we just routed out, not a fresh swap that drifted in.
                val pulledStacks = try {
                    PlatformServices.storage.extractStacksByPredicate(storage, { stack ->
                        val sid = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.item)?.toString()
                        sid == itemId && damien.nodeworks.script.BufferKey.componentsHash(stack) == wantHash
                    }, stillNeeded)
                } catch (_: Exception) { emptyList() }
                for (stack in pulledStacks) {
                    if (stack.isEmpty) continue
                    val n = stack.count.toLong()
                    // Back past capacity if need be: a buffer already over it from held
                    // outputs must not turn a rollback into lost items.
                    if (!cpu.addToBuffer(stack, n)) cpu.addToBufferForced(stack, n, false)
                    stillNeeded -= n
                }
            }
            if (stillNeeded > 0L) {
                shortfall += stillNeeded
                logger.warn(
                    "Block handler rollback shortfall for {}: {} of {} items lost in transit",
                    itemId, stillNeeded, count,
                )
            }
        }
        return shortfall
    }
}

