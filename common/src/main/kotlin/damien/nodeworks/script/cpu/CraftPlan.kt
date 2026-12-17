package damien.nodeworks.script.cpu

import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag

/**
 * A fully-planned craft: the static dependency DAG of [Operation]s that the scheduler
 * will drive to completion. Immutable after construction.
 *
 * - [ops] is indexed-sorted by [Operation.id] for O(1) lookup.
 * - [rootItemId] / [rootCount] identify the user's original request (for display and resume).
 * - [terminalOpIds] are the ops whose completion means the whole craft is done, typically
 *   the final Deliver op(s).
 */
data class CraftPlan(
    val rootItemId: String,
    val rootCount: Long,
    val ops: List<Operation>,
    val terminalOpIds: Set<Int>,
    /** UUID of the player who submitted this craft. Null for programmatic/resume submissions.
     *  Used by [damien.nodeworks.script.cpu.CpuOpExecutor.onPlanFailed] to chat-notify the
     *  submitter when the plan fails. */
    val submitterUuid: java.util.UUID? = null,
    /** When true, the planner left out the trailing Deliver op so the produced items stay
     *  in the CPU buffer at completion. The executor must skip its post-completion buffer
     *  flush so the items survive long enough for the caller (e.g. `network:craft`'s
     *  `:connect(fn)` callback) to claim them via a buffer-backed [ItemsHandle]. The
     *  caller is then on the hook for routing or dropping leftovers. */
    val omitDeliver: Boolean = false,
    /** Position of the block that submitted this craft (Storage Meter, Craft Requester),
     *  null for players and scripts. Saved with the plan, so a block can find its job on
     *  the CPU again after a reload instead of trusting a handle it no longer has. */
    val requester: net.minecraft.core.BlockPos? = null,
    /** Display name including the requested tier, also available after a reload. */
    val rootItemName: String = rootItemId,
) {
    /** O(1) lookup by op id. Built once. */
    private val byId: Map<Int, Operation> = ops.associateBy { it.id }

    fun op(id: Int): Operation? = byId[id]

    fun saveToNBT(tag: CompoundTag, registries: net.minecraft.core.HolderLookup.Provider) {
        tag.putString("rootItemId", rootItemId)
        tag.putString("rootItemName", rootItemName)
        tag.putLong("rootCount", rootCount)
        val opsTag = ListTag()
        for (op in ops) {
            val o = CompoundTag()
            op.saveToNBT(o, registries)
            opsTag.add(o)
        }
        tag.put("ops", opsTag)
        val terms = IntArray(terminalOpIds.size)
        var i = 0
        for (t in terminalOpIds) terms[i++] = t
        tag.putIntArray("terminals", terms)
        // 26.1: CompoundTag.putUUID / getUUID / hasUUID are gone, use string form for
        //  consistency with networkId across the codebase, simpler than pulling
        //  UUIDUtil.CODEC for one field.
        submitterUuid?.let { tag.putString("submitter", it.toString()) }
        if (omitDeliver) tag.putBoolean("omitDeliver", true)
        requester?.let { tag.putLong("requester", it.asLong()) }
    }

    companion object {
        fun loadFromNBT(tag: CompoundTag, registries: net.minecraft.core.HolderLookup.Provider): CraftPlan? {
            val rootItemId = tag.getStringOr("rootItemId", "")
            if (rootItemId.isEmpty()) return null
            val rootCount = tag.getLongOr("rootCount", 0L)
            val opsList = tag.getListOrEmpty("ops")
            val ops = (0 until opsList.size).mapNotNull { i ->
                opsList.getCompound(i).orElse(null)?.let { Operation.loadFromNBT(it, registries) }
            }
            val terms = tag.getIntArray("terminals").orElse(IntArray(0)).toSet()
            val submitter = tag.getStringOr("submitter", "").takeIf { it.isNotEmpty() }?.let {
                try { java.util.UUID.fromString(it) } catch (_: Exception) { null }
            }
            val omitDeliver = tag.getBooleanOr("omitDeliver", false)
            val requester = tag.getLong("requester").orElse(null)?.let { net.minecraft.core.BlockPos.of(it) }
            val rootItemName = tag.getStringOr("rootItemName", rootItemId)
            return CraftPlan(rootItemId, rootCount, ops, terms, submitter, omitDeliver, requester, rootItemName)
        }
    }
}
