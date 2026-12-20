package damien.nodeworks.script.cpu

import damien.nodeworks.block.entity.CraftingCoreBlockEntity
import damien.nodeworks.script.CraftTreeBuilder

/**
 * Pre-flight analysis of a craft job against a CPU's buffer capacity.
 *
 * The CPU pulls every ingredient from storage when the craft starts, so nothing
 * else on the network can take them mid-craft. The buffer must therefore hold all
 * of the craft's storage ingredients at once. Steps then turn ingredients into
 * outputs, which usually shrinks the buffer, but a step that puts out more than it
 * takes in (1 block into 9 ingots) grows it. The peak is bounded by the
 * ingredients plus every such growth, which never under-counts whatever order the
 * steps run in. Checking the largest single node alone is not enough: two
 * branches that each need 2000 ice need 4000 of room together.
 *
 * Never over-accepts: if this returns ok, the craft fits in the buffer.
 */
object CpuFeasibility {

    data class Result(
        val ok: Boolean,
        val reason: String? = null,
        val peakSingleTypeCount: Long = 0L,
        val uniqueTypes: Int = 0,
        val peakBufferCount: Long = 0L
    )

    fun check(tree: CraftTreeBuilder.CraftTreeNode, cpu: CraftingCoreBlockEntity): Result =
        check(analyze(tree), cpu.bufferCapacity, cpu.bufferTypesCapacity)

    fun check(
        tree: CraftTreeBuilder.CraftTreeNode,
        bufferCapacity: Long,
        bufferTypesCapacity: Int
    ): Result = check(analyze(tree), bufferCapacity, bufferTypesCapacity)

    /** Everything [check] needs from a tree, independent of any CPU. Built once by
     *  [analyze] and compared against each candidate CPU, so picking a CPU from many
     *  walks the tree once instead of once per CPU. */
    class Analysis internal constructor(
        val tree: CraftTreeBuilder.CraftTreeNode,
        val uniqueTypes: Int,
        val peakSingleTypeCount: Long,
        val peakBufferCount: Long,
        internal val hasMissing: Boolean,
        internal val noHandler: List<CraftTreeBuilder.CraftTreeNode>,
    )

    /**
     * One iterative walk (no recursion, safe for deep trees) collecting the type set,
     * the largest single node, unresolvable nodes and [Analysis.peakBufferCount].
     */
    fun analyze(tree: CraftTreeBuilder.CraftTreeNode): Analysis {
        val uniqueTypes = HashSet<damien.nodeworks.script.BufferKey.Key>()
        var peakSingleType = 0L
        var hasMissing = false
        val noHandler = ArrayList<CraftTreeBuilder.CraftTreeNode>()
        var leaves = 0L
        var growth = 0L
        // Kinds of copy a pull may add beyond its own bucket (worn copies, Any copies with data).
        var extraTypes = 0

        val stack = ArrayDeque<CraftTreeBuilder.CraftTreeNode>()
        stack.addLast(tree)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            when (node.source) {
                "missing" -> hasMissing = true
                "process_no_handler" -> noHandler.add(node)
                else -> {
                    uniqueTypes.add(node.bufferKey)
                    val c = node.count.toLong()
                    if (c > peakSingleType) peakSingleType = c
                    if (node.source == "storage") {
                        leaves += c
                        if (node.bufferTypes > 1) extraTypes += node.bufferTypes - 1
                    } else {
                        // Guaranteed byproducts of a process step stay in the buffer too.
                        uniqueTypes.addAll(node.byproductKeys)
                        val output = c + node.byproductCount
                        // A step that puts out more than it takes in grows the buffer.
                        var input = 0L
                        // A child's batch surplus stays in the buffer, the step doesn't use it.
                        for (child in node.children) {
                            if (child.source != "missing" && child.source != "process_no_handler") {
                                input += (child.count - child.surplus).coerceAtLeast(0).toLong()
                            }
                        }
                        if (output > input) growth += output - input
                    }
                }
            }
            for (child in node.children) stack.addLast(child)
        }

        return Analysis(tree, uniqueTypes.size + extraTypes, peakSingleType, leaves + growth, hasMissing, noHandler)
    }

    /**
     * Compare an [analyze]d tree against a buffer capacity. Returns [Result.ok] if the
     * craft fits, otherwise a player-facing [Result.reason] explaining which limit
     * the craft would exceed. Kept separate from the block entity so the math
     * can be unit-tested without a world.
     */
    fun check(a: Analysis, bufferCapacity: Long, bufferTypesCapacity: Int): Result {
        fun fail(reason: String) = Result(
            ok = false,
            reason = reason,
            peakSingleTypeCount = a.peakSingleTypeCount,
            uniqueTypes = a.uniqueTypes,
            peakBufferCount = a.peakBufferCount
        )

        // Missing ingredients win over every other check, no point starting a craft that
        // can't finish. Report the first few unresolvable items by name.
        if (a.hasMissing) {
            val shortfalls = shortfalls(a.tree)
            val summary = shortfalls.take(MAX_LISTED).joinToString(", ") { "${it.count}× ${it.name}" }
            val extra = if (shortfalls.size > MAX_LISTED) " (+${shortfalls.size - MAX_LISTED} more)" else ""
            return fail("Missing ingredients: $summary$extra. No recipe available and not enough in storage.")
        }

        // Processing recipes exist but neither a Terminal script nor a
        // Processing Handler block claims them. User-facing: tell them which
        // recipe is unhandled and the two ways to fix it.
        if (a.noHandler.isNotEmpty()) {
            val summary = a.noHandler.take(3).joinToString(", ") { it.itemName }
            val extra = if (a.noHandler.size > 3) " (+${a.noHandler.size - 3} more)" else ""
            return fail(
                "No handler for: $summary$extra. Bind a Processing Handler block to the recipe, " +
                    "or add a `network:handle(\"recipe\", ...)` call in a connected Terminal's script."
            )
        }

        if (a.uniqueTypes > bufferTypesCapacity) {
            return fail("Craft needs ${a.uniqueTypes} unique item types, CPU only holds $bufferTypesCapacity. Add more Buffer blocks or upgrade tiers.")
        }

        if (a.peakBufferCount > bufferCapacity) {
            return fail(
                if (a.peakSingleTypeCount > bufferCapacity)
                    "Craft requires up to ${a.peakSingleTypeCount} items of one type in buffer, CPU only holds $bufferCapacity. Upgrade Buffer tiers or add more blocks."
                else
                    "Craft needs up to ${a.peakBufferCount} items in buffer at once, CPU only holds $bufferCapacity. Add more Buffer blocks or upgrade tiers."
            )
        }

        return Result(
            ok = true,
            peakSingleTypeCount = a.peakSingleTypeCount,
            uniqueTypes = a.uniqueTypes,
            peakBufferCount = a.peakBufferCount
        )
    }

    /** How many items the buffer may hold at its fullest. See the class comment. */
    fun peakBufferCount(tree: CraftTreeBuilder.CraftTreeNode): Long = analyze(tree).peakBufferCount

    private const val MAX_LISTED = 4

    /** How many of one item a craft is short. */
    data class Shortfall(val itemId: String, val name: String, val count: Long)

    /**
     * What the craft is short of, one entry per item, most short first.
     *
     * A missing node carries the whole amount its branch asked for, not the gap, since a
     * branch storage cannot fully cover takes nothing from storage. So an item used in
     * several places shows up as several missing nodes, each with its full demand, while
     * some of its stock still sits unreserved. Per item that is the sum of its missing
     * demand less what storage still has free once every branch is built. The free
     * amount is the least any of the item's nodes saw: a missing node saw what was free
     * then, a storage node leaves what was free less what it took. Storage counts are by
     * item id, so this groups by item id too.
     */
    fun shortfalls(tree: CraftTreeBuilder.CraftTreeNode): List<Shortfall> {
        val demand = LinkedHashMap<String, Long>()
        val names = HashMap<String, String>()
        val free = HashMap<String, Long>()
        val stack = ArrayDeque<CraftTreeBuilder.CraftTreeNode>()
        stack.addLast(tree)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            val left: Long? = when {
                node.source == "missing" -> {
                    demand.merge(node.itemId, node.count.toLong(), Long::plus)
                    names.putIfAbsent(node.itemId, node.itemName)
                    node.inStorage.toLong()
                }
                // A circular stand-in reserves nothing, so it leaves what it saw.
                node.source == "storage" && node.resolvedBy == "circular" -> node.inStorage.toLong()
                node.source == "storage" -> (node.inStorage - node.count).toLong()
                else -> null
            }
            if (left != null) free.merge(node.itemId, left.coerceAtLeast(0L), ::minOf)
            for (child in node.children) stack.addLast(child)
        }
        return demand.map { (id, need) ->
            Shortfall(id, names[id] ?: id, (need - (free[id] ?: 0L)).coerceAtLeast(1L))
        }.sortedByDescending { it.count }
    }
}
