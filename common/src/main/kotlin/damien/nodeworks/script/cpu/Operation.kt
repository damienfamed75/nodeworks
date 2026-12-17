package damien.nodeworks.script.cpu

import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag

/**
 * A single discrete unit of CPU work. Crafts decompose into a DAG of operations that
 * the scheduler executes with tick-level timing.
 *
 * Every operation carries:
 *   - a unique [id] assigned by the planner (stable within a single [CraftPlan])
 *   - a list of [dependsOn] op IDs that must complete before this op becomes ready
 *   - a [readyAt] tick assigned by the scheduler when all dependencies complete
 *     (equal to `currentTick + opCost(throttle)`, can be 0 for chained ops)
 *
 * Ops are **data only**, the scheduler interprets them and calls into the Core's
 * [CraftScheduler.OpExecutor] to perform real work (item extraction, recipe execution, etc.).
 *
 * All counts are [Long] for billions-of-items robustness. Op types closely mirror the four
 * real phases of a craft:
 *   - [Pull]    network storage → buffer
 *   - [Process] invoke a processing-set handler (async), outputs end up in buffer
 *   - [Execute] run a vanilla-style crafting-table recipe (buffer → buffer)
 *   - [Deliver] buffer → network storage (or reserved slot)
 */
sealed class Operation {
    abstract val id: Int
    abstract val dependsOn: List<Int>

    /** Per-op base tick cost at throttle 1.0×. [CpuRules.opCost] scales this down as the
     *  CPU gets better-cooled. Different op types have different base costs, see
     *  [CpuRules] for the rationale. */
    abstract val baseCost: Int

    /** The tick at which this op becomes ready to execute. -1 = deps not yet all satisfied. */
    var readyAt: Long = -1L

    /** Async ops set this to true after [CraftScheduler.OpExecutor.execute] returns IN_PROGRESS,
     *  so subsequent ticks re-invoke the executor rather than treating the op as fresh. */
    var inProgress: Boolean = false

    /** Tree node ID this op produces output for. -1 if op doesn't correspond to a tree node
     *  (e.g. the root [Deliver]). Lets the GUI translate active-op IDs back to tree nodes
     *  for accurate per-node highlighting (vs. ambiguous itemId matching). */
    var outputNodeId: Int = -1

    /** Extract [amount] of [itemId] from network storage into the CPU buffer.
     *  Atomic reservation on the network happens immediately, scheduler gates
     *  consumption.
     *
     *  [componentsPatch] narrows the extraction to a specific variant when
     *  non-null; null matches any variant (the plain-item path).
     *
     *  [componentsHash] is derived from the patch each session, never stored.
     *  Persisting the hash directly would drift across reloads (it depends on
     *  Holder.Reference identity), so [saveToNBT] / [loadFromNBT] round-trip
     *  the patch itself via [DataComponentPatch.CODEC] under registry ops. */
    data class Pull(
        override val id: Int,
        override val dependsOn: List<Int>,
        val itemId: String,
        val amount: Long,
        val componentsPatch: net.minecraft.core.component.DataComponentPatch? = null,
        /** Take only stacks whose components equal [componentsPatch], a plain one included.
         *  Without it a plain pull takes any variant of the item. */
        val exactVariant: Boolean = false,
        /** "Metadata: Any": take any copy of [itemId] whatever data it carries and store
         *  it plain. A worn copy is taken, keeping its wear, only with [metadataAnyWorn]. */
        val metadataAny: Boolean = false,
        val metadataAnyWorn: Boolean = false,
    ) : Operation() {
        override val baseCost: Int get() = CpuRules.PULL_BASE_COST

        /** In-session variant hash derived from [componentsPatch]. */
        val componentsHash: String
            get() = componentsPatch
                ?.takeIf { it.size() > 0 }
                ?.let { damien.nodeworks.script.BufferKey.componentsHash(it) }
                ?: ""
    }

    /**
     * Invoke a Processing-Set handler (Lua) with the listed inputs, and asynchronously
     * wait for the listed outputs to arrive back in the buffer. The Core's executor
     * returns IN_PROGRESS until the handler's [job:pull] polls resolve.
     *
     * [inputs] are consumed from the buffer (the handler will insert them into the
     * destination it chose). [outputs] are what the scheduler expects to see land in
     * the buffer when the handler's pulls finish.
     */
    data class Process(
        override val id: Int,
        override val dependsOn: List<Int>,
        val processingApiName: String,
        val inputs: List<Pair<String, Long>>,
        val outputs: List<Pair<String, Long>>,
        /** With substitutions, the concrete item per recipe input this op runs with,
         *  parallel to the recipe's inputs. Null runs the recipe's own inputs. */
        val resolvedInputs: List<damien.nodeworks.script.RecipeIngredient>? = null,
    ) : Operation() {
        override val baseCost: Int get() = CpuRules.PROCESS_BASE_COST
    }

    /** Run a vanilla-style 3x3 crafting recipe. Ingredients are consumed from the buffer,
     *  the output lands back in the buffer. [executions] allows bulk crafting in one op. */
    data class Execute(
        override val id: Int,
        override val dependsOn: List<Int>,
        /** 9-slot recipe pattern: each slot is an item id or empty string. */
        val recipe: List<String>,
        val outputItemId: String,
        val outputCount: Long,
        val executions: Long,
        /** The nine slots as stacks, parallel to [recipe], when a slot keeps components
         *  the recipe needs. Empty means every slot is the plain item of its id, which is
         *  also how plans saved before the stacks were kept read. */
        val recipeStacks: List<net.minecraft.world.item.ItemStack> = emptyList(),
        /** "Metadata: Any": each ingredient may be any copy of its item, data and all,
         *  and the result keeps whatever data the recipe gives it. */
        val metadataAny: Boolean = false,
        /** The consumer requested a specific variant. Keep the crafted stack under
         *  its own component key, just like a copy pulled from storage. */
        val variantOutput: Boolean = false,
    ) : Operation() {
        override val baseCost: Int get() = CpuRules.EXECUTE_BASE_COST
    }

    /** Move [amount] of [itemId] from the CPU buffer to network storage (or a reserved slot).
     *  [outputChannel] scopes the destination storage to a single channel, only the
     *  trailing root Deliver carries a non-All channel, intermediate Delivers always
     *  use [ChannelFilter.All] so prerequisites land wherever they fit. */
    data class Deliver(
        override val id: Int,
        override val dependsOn: List<Int>,
        val itemId: String,
        val amount: Long,
        val toReservedSlot: Boolean,
        val outputChannel: damien.nodeworks.network.ChannelFilter = damien.nodeworks.network.ChannelFilter.All,
    ) : Operation() {
        override val baseCost: Int get() = CpuRules.DELIVER_BASE_COST

        /** Root items already moved to storage ahead of this op, see the executor's
         *  trickle. The op itself moves only `amount - delivered`. Saved with the op so a
         *  reload neither re-delivers nor loses the count, plans saved before read zero. */
        var delivered: Long = 0L
    }

    // =====================================================================
    // Serialization
    // =====================================================================

    fun saveToNBT(tag: CompoundTag, registries: net.minecraft.core.HolderLookup.Provider) {
        tag.putInt("id", id)
        tag.putLong("readyAt", readyAt)
        tag.putBoolean("inProgress", inProgress)
        tag.putInt("nodeId", outputNodeId)
        val depsArr = IntArray(dependsOn.size) { dependsOn[it] }
        tag.putIntArray("deps", depsArr)
        when (this) {
            is Pull -> {
                tag.putString("kind", "pull")
                tag.putString("itemId", itemId)
                tag.putLong("amount", amount)
                if (exactVariant) tag.putBoolean("exact", true)
                if (metadataAny) tag.putBoolean("metaAny", true)
                if (metadataAnyWorn) tag.putBoolean("metaAnyWorn", true)
                // Persist the patch (registry-id encoded), not the hash.
                val patch = componentsPatch
                if (patch != null && patch.size() > 0) {
                    val ops = net.minecraft.resources.RegistryOps.create(
                        net.minecraft.nbt.NbtOps.INSTANCE, registries,
                    )
                    net.minecraft.core.component.DataComponentPatch.CODEC
                        .encodeStart(ops, patch).result().orElse(null)
                        ?.let { tag.put("componentsPatch", it) }
                }
            }
            is Process -> {
                tag.putString("kind", "process")
                tag.putString("api", processingApiName)
                writeItemList(tag, "inputs", inputs)
                writeItemList(tag, "outputs", outputs)
                resolvedInputs?.let { resolved ->
                    val ops = net.minecraft.resources.RegistryOps.create(net.minecraft.nbt.NbtOps.INSTANCE, registries)
                    val list = ListTag()
                    for (ingr in resolved) {
                        val c = CompoundTag()
                        val stackTag = net.minecraft.world.item.ItemStack.CODEC
                            .encodeStart(ops, ingr.stack.copyWithCount(1)).result().orElse(null) ?: continue
                        c.put("stack", stackTag)
                        c.putInt("ct", ingr.count)
                        list.add(c)
                    }
                    tag.put("resolved", list)
                }
            }
            is Execute -> {
                tag.putString("kind", "execute")
                val rec = ListTag()
                for (s in recipe) rec.add(net.minecraft.nbt.StringTag.valueOf(s))
                tag.put("recipe", rec)
                tag.putString("out", outputItemId)
                tag.putLong("outCount", outputCount)
                tag.putLong("executions", executions)
                if (variantOutput) tag.putBoolean("variantOutput", true)
                if (metadataAny) tag.putBoolean("metaAny", true)
                if (recipeStacks.any { !it.isEmpty && it.componentsPatch.size() > 0 }) {
                    val ops = net.minecraft.resources.RegistryOps.create(net.minecraft.nbt.NbtOps.INSTANCE, registries)
                    val list = ListTag()
                    var complete = true
                    for (s in recipeStacks) {
                        val stackTag = net.minecraft.world.item.ItemStack.OPTIONAL_CODEC
                            .encodeStart(ops, s.copyWithCount(1)).result().orElse(null)
                        if (stackTag == null) {
                            complete = false
                            break
                        }
                        list.add(stackTag)
                    }
                    if (complete) tag.put("recipeStacks", list)
                }
            }
            is Deliver -> {
                tag.putString("kind", "deliver")
                tag.putString("itemId", itemId)
                tag.putLong("amount", amount)
                tag.putBoolean("reserved", toReservedSlot)
                if (delivered > 0L) tag.putLong("delivered", delivered)
                // Default All → -1, omit the key for older-save compatibility.
                if (outputChannel !is damien.nodeworks.network.ChannelFilter.All) {
                    tag.putInt("channel", outputChannel.toNbtInt())
                }
            }
        }
    }

    companion object {
        // 26.1: CompoundTag.getInt/getLong/getString/getBoolean/getIntArray/getList now
        //  return Optional<T>, *Or(name, default) accessors cover the "read with default"
        //  case. Reads still rely on the prior keys, so pre-migration NBT loads cleanly.
        fun loadFromNBT(tag: CompoundTag, registries: net.minecraft.core.HolderLookup.Provider): Operation? {
            val id = tag.getIntOr("id", -1)
            if (id < 0) return null
            val readyAt = tag.getLongOr("readyAt", -1L)
            val inProgress = tag.getBooleanOr("inProgress", false)
            val deps = tag.getIntArray("deps").orElse(IntArray(0)).toList()
            val op: Operation = when (tag.getStringOr("kind", "")) {
                "pull" -> {
                    // New saves carry the encoded patch. Legacy saves with
                    // only the old "componentsHash" string can't round-trip
                    // (the hash is session-unstable), so a legacy
                    // component-bearing Pull resumes as a plain pull.
                    val patchTag = tag.getCompound("componentsPatch").orElse(null)
                    val patch = if (patchTag != null) {
                        val ops = net.minecraft.resources.RegistryOps.create(
                            net.minecraft.nbt.NbtOps.INSTANCE, registries,
                        )
                        net.minecraft.core.component.DataComponentPatch.CODEC
                            .parse(ops, patchTag).result().orElse(null)
                    } else null
                    Pull(
                        id, deps,
                        tag.getStringOr("itemId", ""),
                        tag.getLongOr("amount", 0L),
                        patch,
                        tag.getBooleanOr("exact", false),
                        tag.getBooleanOr("metaAny", false),
                        tag.getBooleanOr("metaAnyWorn", false),
                    )
                }
                "process" -> Process(
                    id, deps, tag.getStringOr("api", ""),
                    readItemList(tag, "inputs"),
                    readItemList(tag, "outputs"),
                    readResolvedInputs(tag, registries),
                )
                "execute" -> {
                    val rec = tag.getListOrEmpty("recipe")
                    val recipe = (0 until rec.size).map { rec.getStringOr(it, "") }
                    Execute(
                        id, deps, recipe,
                        tag.getStringOr("out", ""),
                        tag.getLongOr("outCount", 0L),
                        tag.getLongOr("executions", 0L),
                        readRecipeStacks(tag, registries, recipe.size),
                        tag.getBooleanOr("metaAny", false),
                        tag.getBooleanOr("variantOutput", false),
                    )
                }
                "deliver" -> Deliver(
                    id, deps,
                    tag.getStringOr("itemId", ""),
                    tag.getLongOr("amount", 0L),
                    tag.getBooleanOr("reserved", false),
                    damien.nodeworks.network.ChannelFilter.fromNbtInt(tag.getIntOr("channel", -1)),
                ).also { it.delivered = tag.getLongOr("delivered", 0L).coerceAtLeast(0L) }
                else -> return null
            }
            op.readyAt = readyAt
            op.inProgress = inProgress
            op.outputNodeId = tag.getIntOr("nodeId", -1)
            return op
        }

        private fun writeItemList(tag: CompoundTag, key: String, items: List<Pair<String, Long>>) {
            val list = ListTag()
            for ((id, count) in items) {
                val c = CompoundTag()
                c.putString("id", id)
                c.putLong("ct", count)
                list.add(c)
            }
            tag.put(key, list)
        }

        /** The saved grid stacks, or an empty list when absent, the wrong length or any entry
         *  fails to parse, so the op falls back to plain items rather than a shifted grid. */
        private fun readRecipeStacks(
            tag: CompoundTag,
            registries: net.minecraft.core.HolderLookup.Provider,
            slots: Int,
        ): List<net.minecraft.world.item.ItemStack> {
            if (!tag.contains("recipeStacks")) return emptyList()
            val ops = net.minecraft.resources.RegistryOps.create(net.minecraft.nbt.NbtOps.INSTANCE, registries)
            val list = tag.getListOrEmpty("recipeStacks")
            if (list.size != slots) return emptyList()
            val out = ArrayList<net.minecraft.world.item.ItemStack>(list.size)
            for (i in 0 until list.size) {
                val stackTag = list.get(i) ?: return emptyList()
                val stack = net.minecraft.world.item.ItemStack.OPTIONAL_CODEC.parse(ops, stackTag).result().orElse(null)
                    ?: return emptyList()
                out.add(stack)
            }
            return out
        }

        /** The saved substituted inputs, or null when absent or any entry fails to parse,
         *  so the op never runs on a partial list. */
        private fun readResolvedInputs(
            tag: CompoundTag,
            registries: net.minecraft.core.HolderLookup.Provider,
        ): List<damien.nodeworks.script.RecipeIngredient>? {
            if (!tag.contains("resolved")) return null
            val ops = net.minecraft.resources.RegistryOps.create(net.minecraft.nbt.NbtOps.INSTANCE, registries)
            val list = tag.getListOrEmpty("resolved")
            val out = ArrayList<damien.nodeworks.script.RecipeIngredient>(list.size)
            for (i in 0 until list.size) {
                val c = list.getCompound(i).orElse(null) ?: return null
                val stackTag = c.get("stack") ?: return null
                val stack = net.minecraft.world.item.ItemStack.CODEC.parse(ops, stackTag).result().orElse(null) ?: return null
                if (stack.isEmpty) return null
                out.add(damien.nodeworks.script.RecipeIngredient(stack, c.getIntOr("ct", 1).coerceAtLeast(1)))
            }
            return out
        }

        private fun readItemList(tag: CompoundTag, key: String): List<Pair<String, Long>> {
            val list = tag.getListOrEmpty(key)
            return (0 until list.size).mapNotNull { i ->
                val c = list.getCompound(i).orElse(null) ?: return@mapNotNull null
                c.getStringOr("id", "") to c.getLongOr("ct", 0L)
            }
        }
    }
}
