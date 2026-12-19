package damien.nodeworks.block.entity

import damien.nodeworks.card.ProcessingSet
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
 * Block entity for Processing Storage. Holds up to 8 Processing Sets.
 * Connects to the network via laser (Connectable). Adjacent Processing Storage blocks
 * form a cluster, the connected one discovers API cards from the entire cluster.
 */
class ProcessingStorageBlockEntity(
    pos: BlockPos,
    state: BlockState
) : BlockEntity(ModBlockEntities.PROCESSING_STORAGE, pos, state), Container, Connectable {

    companion object {
        const val TOTAL_SLOTS = 8

        /** Generate a name from outputs, e.g. "api_iron_ingot2_copper_ingot1" */
        fun generateAutoName(outputs: List<Pair<String, Int>>): String {
            val parts = outputs.map { (itemId, count) ->
                val shortId = itemId.substringAfter(':')
                "$shortId$count"
            }
            return "api_${parts.joinToString("_")}"
        }
    }

    private val items = NonNullList.withSize(TOTAL_SLOTS, ItemStack.EMPTY)
    private val connections = LinkedHashSet<BlockPos>()
    override var blockDestroyed: Boolean = false
    override var networkId: UUID? = null

    /** Returns all non-empty Processing Sets in THIS storage block.
     *  Inputs and outputs are component-aware [RecipeIngredient]s and the
     *  [ProcessingApiInfo.name] carries the `recipe_<hash>` identity. */
    fun getProcessingApis(): List<ProcessingApiInfo> {
        val result = mutableListOf<ProcessingApiInfo>()
        val registries = level?.registryAccess() ?: return emptyList()
        for (i in 0 until TOTAL_SLOTS) {
            val stack = items[i]
            if (stack.isEmpty || stack.item !is ProcessingSet) continue
            decodedApi(i, stack, registries)?.let { result.add(it) }
        }
        return result
    }

    /** One slot's decoded recipe, and what it was decoded from. Every network walk asks
     *  for every set, and decoding one copies its data, runs the codecs and hashes its
     *  recipe id, so the result is kept until the slot holds a different stack or the
     *  stack's data is replaced. Components are immutable, an edit sets a new value. */
    private class DecodedSlot(
        val stack: ItemStack,
        val data: net.minecraft.world.item.component.CustomData?,
        val registries: HolderLookup.Provider,
        val api: ProcessingApiInfo?,
    )

    private val decoded = arrayOfNulls<DecodedSlot>(TOTAL_SLOTS)

    private fun decodedApi(slot: Int, stack: ItemStack, registries: HolderLookup.Provider): ProcessingApiInfo? {
        val data = stack.get(net.minecraft.core.component.DataComponents.CUSTOM_DATA)
        val hit = decoded[slot]
        if (hit != null && hit.stack === stack && hit.data === data && hit.registries === registries) return hit.api
        val api = decodeApi(stack, registries)
        decoded[slot] = DecodedSlot(stack, data, registries, api)
        return api
    }

    private fun decodeApi(stack: ItemStack, registries: HolderLookup.Provider): ProcessingApiInfo? {
        val metadataAny = ProcessingSet.isMetadataAny(stack)
        // Metadata: Any keys every input on its plain item, so the planner counts any
        // copy. The CPU pulls copies with their data and the handler gets the real ones.
        val inputs = ProcessingSet.getInputs(stack, registries).let { list ->
            if (!metadataAny) list
            else list.map { if (it.stack.componentsPatch.size() == 0) it else it.copy(stack = ItemStack(it.stack.item)) }
        }
        val outputs = ProcessingSet.getOutputs(stack, registries)
        val timeout = ProcessingSet.getTimeout(stack)
        val serial = ProcessingSet.isSerial(stack)
        val fuzzy = ProcessingSet.isFuzzy(stack)
        // A set with no guaranteed output can't be counted on, so it isn't a recipe.
        if (outputs.none { !it.optional }) return null
        val name = ProcessingSet.computeRecipeId(stack, registries)
        return ProcessingApiInfo(name, inputs, outputs, timeout, serial, fuzzy, metadataAny, recipeTag = ProcessingSet.getRecipeTag(stack))
    }

    /** All Processing Sets from this block plus every face-adjacent ProcessingStorage in the cluster. */
    fun getAllProcessingApis(): List<ProcessingApiInfo> = getProcessingApisOf(clusterMembers())

    /** This block's cluster, in search order from here (this block first). A network
     *  walk takes it once per cluster and skips the other members, instead of searching
     *  the whole cluster again for each one. */
    fun clusterMembers(): Set<BlockPos> {
        val lvl = level ?: return setOf(worldPosition)
        return clusterPositions(lvl)
    }

    /** The Processing Sets of the cluster members at [positions], in that order. */
    fun getProcessingApisOf(positions: Iterable<BlockPos>): List<ProcessingApiInfo> {
        val lvl = level ?: return getProcessingApis()
        val all = mutableListOf<ProcessingApiInfo>()
        for (pos in positions) {
            val entity = lvl.getBlockEntity(pos) as? ProcessingStorageBlockEntity ?: continue
            all.addAll(entity.getProcessingApis())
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
                if (lvl.getBlockEntity(neighbor) !is ProcessingStorageBlockEntity) continue
                cluster.add(neighbor)
                queue.add(neighbor)
            }
        }
        return cluster
    }

    /** Runtime description of a Processing Set recipe. Inputs and outputs
     *  carry full [ItemStack]s via [RecipeIngredient] so component-bearing
     *  recipes (different potions, dyed armor) flow through the planner
     *  and handler dispatch with their identity intact. The [name] field
     *  carries the `recipe_<hash>` identity and the [fuzzy] flag signals
     *  "accept any component variant" semantics. */
    data class ProcessingApiInfo(
        val name: String,
        val inputs: List<damien.nodeworks.script.RecipeIngredient>,
        val outputs: List<damien.nodeworks.script.RecipeIngredient>,
        val timeout: Int,
        val serial: Boolean = false,
        val fuzzy: Boolean = false,
        /** "Metadata: Any": [inputs] are already plain, and each matches any copy of its
         *  item in storage whatever data it carries. */
        val metadataAny: Boolean = false,
        /** The player's tag for the set, empty for none. A Multi-Processing Handler in
         *  tag mode handles every set whose tag it has. Not part of [name]. */
        val recipeTag: String = "",
        /** Optional pre-computed `(itemId, count)` projections. Non-null only
         *  for fixtures built via [fromPairs] (unit tests, which can't touch
         *  [net.minecraft.core.registries.BuiltInRegistries] at runtime).
         *  When null, [inputsAsPairs] / [outputsAsPairs] derive from the
         *  full [inputs] / [outputs] ingredient lists. */
        private val inputsPairsOverride: List<Pair<String, Int>>? = null,
        private val outputsPairsOverride: List<Pair<String, Int>>? = null,
    ) {
        /** Item IDs the recipe can be counted on to produce. Strips components and
         *  leaves out optional outputs, so the planner never plans a craft on a chance drop. */
        val outputItemIds: List<String>
            get() = outputsPairsOverride?.map { it.first } ?: outputs.filter { !it.optional }.map { it.itemId }

        /** Legacy `(itemId, count)` projection for consumers that haven't
         *  been widened to component-aware reads yet. Components are dropped. */
        val inputsAsPairs: List<Pair<String, Int>>
            get() = inputsPairsOverride ?: inputs.map { it.itemId to it.count }
        val outputsAsPairs: List<Pair<String, Int>>
            get() = outputsPairsOverride ?: outputs.map { it.itemId to it.count }

        /** What each input's Lua parameter is named from. A tag input of a set with
         *  substitutions on is named from its tag, since sets built from the same tag
         *  recipe share a handler whatever example item each one shows. */
        val handlerParamSource: List<Pair<String, Int>>
            get() = inputsPairsOverride ?: inputs.map { (if (fuzzy && it.tag != null) it.tag else it.itemId) to it.count }

        companion object {
            /** Test/legacy fixture: build a [ProcessingApiInfo] from
             *  `(itemId, count)` pairs without constructing real
             *  [damien.nodeworks.script.RecipeIngredient]s. Routes the pairs
             *  through the [inputsPairsOverride] / [outputsPairsOverride]
             *  fields so [inputsAsPairs] still returns them, while [inputs]
             *  / [outputs] stay empty (no [net.minecraft.world.item.ItemStack]
             *  construction, no [net.minecraft.core.registries.BuiltInRegistries]
             *  lookup). Used by [damien.nodeworks.script.diagnostics] unit
             *  tests whose runtime classpath lacks Minecraft. */
            @JvmStatic
            fun fromPairs(
                name: String,
                inputs: List<Pair<String, Int>>,
                outputs: List<Pair<String, Int>> = emptyList(),
                timeout: Int = 0,
                serial: Boolean = false,
                fuzzy: Boolean = false,
            ): ProcessingApiInfo = ProcessingApiInfo(
                name = name,
                inputs = emptyList(),
                outputs = emptyList(),
                timeout = timeout,
                serial = serial,
                fuzzy = fuzzy,
                inputsPairsOverride = inputs,
                outputsPairsOverride = outputs,
            )
        }
    }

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
                .filter { lvl.isLoaded(it) && lvl.getBlockEntity(it) is ProcessingStorageBlockEntity }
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
            // Push update so the Script Terminal's client-side scan sees the new set of
            // recipes without requiring a world reload or re-open of the storage block.
            level?.sendBlockUpdated(worldPosition, blockState, blockState, Block.UPDATE_ALL)
        }
        return result
    }

    override fun removeItemNoUpdate(slot: Int): ItemStack {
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
