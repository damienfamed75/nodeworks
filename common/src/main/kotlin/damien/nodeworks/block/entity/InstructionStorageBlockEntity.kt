package damien.nodeworks.block.entity

import damien.nodeworks.card.InstructionSet
import damien.nodeworks.network.Connectable
import damien.nodeworks.network.NodeConnectionHelper
import damien.nodeworks.registry.ModBlockEntities
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.HolderLookup
import net.minecraft.core.NonNullList
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.Container
import net.minecraft.world.ContainerHelper
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.storage.ValueInput
import net.minecraft.world.level.storage.ValueOutput
import damien.nodeworks.compat.getBlockPosList
import damien.nodeworks.compat.getStringOrNull
import damien.nodeworks.compat.putBlockPosList
import java.util.UUID

/**
 * Block entity for Instruction Storage. Holds up to 12 Instruction Sets.
 * Connects to the network via laser (Connectable). Adjacent Instruction Storage blocks
 * form a cluster, the connected one discovers recipes from the entire cluster.
 */
class InstructionStorageBlockEntity(
    pos: BlockPos,
    state: BlockState
) : BlockEntity(ModBlockEntities.INSTRUCTION_STORAGE, pos, state), Container, Connectable {

    companion object {
        const val TOTAL_SLOTS = 12
    }

    private val items = NonNullList.withSize(TOTAL_SLOTS, ItemStack.EMPTY)
    private val connections = LinkedHashSet<BlockPos>()
    override var blockDestroyed: Boolean = false
    override var networkId: UUID? = null

    /** The infos for the cards in this block, built once per change rather than on every
     *  network walk, since a walk over a large network touches every card and each info
     *  carries nine stacks. Cleared on every slot write and on load. */
    private var instructionSetsCache: List<InstructionSetInfo>? = null

    /** Returns all non-empty Instruction Set recipes in THIS storage block. The list and
     *  the stacks in it are shared across walks, readers must not change them. */
    fun getInstructionSets(): List<InstructionSetInfo> {
        instructionSetsCache?.let { return it }
        val built = buildInstructionSets()
        instructionSetsCache = built
        return built
    }

    private fun buildInstructionSets(): List<InstructionSetInfo> {
        val result = mutableListOf<InstructionSetInfo>()
        for (i in 0 until TOTAL_SLOTS) {
            val stack = items[i]
            if (stack.isEmpty || stack.item !is InstructionSet) continue
            val recipe = InstructionSet.getRecipe(stack)
            val output = InstructionSet.getOutput(stack)
            val alias = stack.hoverName.string.takeIf { it != "Instruction Set" }
            val subs = InstructionSet.getSubstitutions(stack)
            result.add(InstructionSetInfo(
                recipe, output, alias, i, subs, InstructionSet.getOutputStack(stack).componentsPatch,
                ingredients = InstructionSet.getRecipeStacks(stack),
                outputKnown = stack.has(damien.nodeworks.registry.ModDataComponents.INSTRUCTION_SET_OUTPUT),
                metadataAny = InstructionSet.getMetadataAny(stack),
            ))
        }
        return result
    }

    override fun setChanged() {
        instructionSetsCache = null
        super.setChanged()
    }

    /** All Instruction Sets from this block plus every face-adjacent InstructionStorage in the cluster. */
    fun getAllInstructionSets(): List<InstructionSetInfo> = getInstructionSetsOf(clusterMembers())

    /** This block's cluster, in search order from here (this block first). A network
     *  walk takes it once per cluster and skips the other members, instead of searching
     *  the whole cluster again for each one. */
    fun clusterMembers(): Set<BlockPos> {
        val lvl = level ?: return setOf(worldPosition)
        return clusterPositions(lvl)
    }

    /** The Instruction Sets of the cluster members at [positions], in that order. */
    fun getInstructionSetsOf(positions: Iterable<BlockPos>): List<InstructionSetInfo> {
        val lvl = level ?: return getInstructionSets()
        val all = mutableListOf<InstructionSetInfo>()
        for (pos in positions) {
            val entity = lvl.getBlockEntity(pos) as? InstructionStorageBlockEntity ?: continue
            all.addAll(entity.getInstructionSets())
        }
        return all
    }

    /** Lex-lowest position in this cluster. Stable cluster identity for network-walk
     *  consumers that need to enumerate each cluster exactly once. */
    fun getClusterAnchor(): BlockPos {
        val lvl = level ?: return worldPosition
        return clusterPositions(lvl).minByOrNull { it.asLong() } ?: worldPosition
    }

    private fun clusterPositions(lvl: net.minecraft.world.level.Level): Set<BlockPos> {
        val cluster = mutableSetOf(worldPosition)
        val queue = ArrayDeque<BlockPos>()
        queue.add(worldPosition)
        while (queue.isNotEmpty()) {
            val pos = queue.removeFirst()
            for (dir in Direction.entries) {
                val neighbor = pos.relative(dir)
                if (neighbor in cluster) continue
                if (!lvl.isLoaded(neighbor)) continue
                if (lvl.getBlockEntity(neighbor) !is InstructionStorageBlockEntity) continue
                cluster.add(neighbor)
                queue.add(neighbor)
            }
        }
        return cluster
    }

    data class InstructionSetInfo(
        val recipe: List<String>,
        val outputItemId: String,
        val alias: String?,
        val slotIndex: Int,
        /** When true the planner expands recipe ingredients via the live recipe's
         *  `Ingredient` predicate and may swap exemplar items for any acceptable
         *  alternative the network has in stock. */
        val allowSubstitutions: Boolean = true,
        /** Components of the recipe's result, empty for plain outputs and older cards. */
        val outputComponents: net.minecraft.core.component.DataComponentPatch = net.minecraft.core.component.DataComponentPatch.EMPTY,
        /** The grid as stacks, parallel to [recipe]. A slot kept with components is that
         *  variant, every other slot is the plain item of its id. */
        val ingredients: List<net.minecraft.world.item.ItemStack> = emptyList(),
        /** False for a card saved before its output stack was stored. [outputComponents]
         *  is then empty whatever the recipe really makes. */
        val outputKnown: Boolean = true,
        /** "Metadata: Any": every ingredient matches any copy of its item in storage,
         *  whatever data it carries, see [InstructionSet.getMetadataAny]. */
        val metadataAny: Boolean = false,
    )

    // --- Connectable ---

    override fun getConnections(): Set<BlockPos> = connections

    override fun addConnection(pos: BlockPos): Boolean {
        if (!connections.add(pos)) return false
        setChanged()
        level?.sendBlockUpdated(worldPosition, blockState, blockState, Block.UPDATE_ALL)
        return true
    }

    override fun removeConnection(pos: BlockPos): Boolean {
        if (!connections.remove(pos)) return false
        setChanged()
        level?.sendBlockUpdated(worldPosition, blockState, blockState, Block.UPDATE_ALL)
        return true
    }

    override fun hasConnection(pos: BlockPos): Boolean = connections.contains(pos)

    // --- Lifecycle ---

    override fun setLevel(level: net.minecraft.world.level.Level) {
        super.setLevel(level)
        if (level is ServerLevel) {
            NodeConnectionHelper.trackNode(level, worldPosition)
            NodeConnectionHelper.queueRevalidation(level, worldPosition)
        }
        damien.nodeworks.render.NodeConnectionRenderer.trackConnectable(level, worldPosition, true)
    }

    override fun setRemoved() {
        damien.nodeworks.render.NodeConnectionRenderer.trackConnectable(level, worldPosition, false)
        val lvl = level
        if (lvl is ServerLevel) {
            NodeConnectionHelper.removeAllConnections(lvl, this)
            NodeConnectionHelper.untrackNode(lvl, worldPosition)
            // Queue each cluster-adjacent sibling for revalidation next tick. By
            // the time the drain runs, this BE is fully gone, so the siblings'
            // propagate BFS won't cross back through us, halves of a split
            // cluster correctly re-derive their own networkId (or lose it).
            // Deferring via the revalidation queue (instead of propagating now)
            // avoids traversing this about-to-be-removed position as a cluster
            // neighbor.
            // A broken member may have cut the cluster, so each sibling's walk must still
            // reach every other to keep an id from before. An unload names nothing.
            val siblings = Direction.entries.map { worldPosition.relative(it) }
                .filter { lvl.isLoaded(it) && lvl.getBlockEntity(it) is InstructionStorageBlockEntity }
            val joined = if (blockDestroyed) siblings else emptyList()
            for (neighbor in siblings) {
                NodeConnectionHelper.queueRevalidation(lvl, neighbor, joined)
            }
        }
        super.setRemoved()
    }

    // --- Container ---

    override fun getContainerSize(): Int = TOTAL_SLOTS

    override fun isEmpty(): Boolean = items.all { it.isEmpty }

    override fun getItem(slot: Int): ItemStack {
        return if (slot in items.indices) items[slot] else ItemStack.EMPTY
    }

    override fun removeItem(slot: Int, amount: Int): ItemStack {
        val result = ContainerHelper.removeItem(items, slot, amount)
        if (!result.isEmpty) {
            setChanged()
            // Push a block update so the client's block entity (and the BER) sees the new
            // items, without this the front-face card overlay stays stale.
            level?.sendBlockUpdated(worldPosition, blockState, blockState, Block.UPDATE_ALL)
        }
        return result
    }

    override fun removeItemNoUpdate(slot: Int): ItemStack {
        instructionSetsCache = null
        return ContainerHelper.takeItem(items, slot)
    }

    override fun setItem(slot: Int, stack: ItemStack) {
        if (slot in items.indices) {
            items[slot] = stack
            setChanged()
            level?.sendBlockUpdated(worldPosition, blockState, blockState, Block.UPDATE_ALL)
        }
    }

    override fun stillValid(player: Player): Boolean {
        return player.distanceToSqr(worldPosition.x + 0.5, worldPosition.y + 0.5, worldPosition.z + 0.5) <= 64.0
    }

    override fun clearContent() {
        items.clear()
        instructionSetsCache = null
    }

    // --- Serialization ---

    override fun saveAdditional(output: ValueOutput) {
        super.saveAdditional(output)
        ContainerHelper.saveAllItems(output, items)
        output.putBlockPosList("connections", connections)
        networkId?.let { output.putString("networkId", it.toString()) }
    }

    override fun loadAdditional(input: ValueInput) {
        super.loadAdditional(input)
        items.clear()
        ContainerHelper.loadAllItems(input, items)
        instructionSetsCache = null
        networkId = input.getStringOrNull("networkId")?.takeIf { it.isNotEmpty() }?.let {
            try { UUID.fromString(it) } catch (_: Exception) { null }
        }
        if (level != null) damien.nodeworks.network.NetworkSettingsRegistry.notifyBlockSynced(worldPosition)
        connections.clear()
        connections.addAll(input.getBlockPosList("connections"))
    }

    override fun getUpdateTag(registries: HolderLookup.Provider): CompoundTag {
        return saveWithoutMetadata(registries)
    }

    override fun getUpdatePacket(): Packet<ClientGamePacketListener> {
        return ClientboundBlockEntityDataPacket.create(this)
    }
}
