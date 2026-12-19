package damien.nodeworks.block.entity

import damien.nodeworks.block.ProcessingHandlerBlock
import damien.nodeworks.compat.getBlockPosList
import damien.nodeworks.compat.getStringOrNull
import damien.nodeworks.compat.putBlockPosList
import damien.nodeworks.network.Connectable
import damien.nodeworks.network.NodeConnectionHelper
import damien.nodeworks.registry.ModBlockEntities
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.HolderLookup
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.item.DyeColor
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.storage.ValueInput
import net.minecraft.world.level.storage.ValueOutput
import java.util.UUID

/**
 * Block-based equivalent of `network:handle(...)`. Two distinct sides:
 *
 *   - **Back face** participates in the parent network (where the Crafting CPU
 *     and Processing Storage live). Discovered like any other Connectable.
 *   - **Front face** anchors a "micro-network" of pipes / nodes / storage cards
 *     that the player wires up to feed machines and pull outputs back. The
 *     Handler IS the anchor, no Network Controller required (or allowed) on
 *     the micro side.
 *
 * The directional split is enforced by [Connectable.connectionsFromFace] and
 * [Connectable.adjacencyFaceAllowed]: a BFS that arrives via the back face
 * only walks back-side neighbors, and vice versa.
 *
 * Phase 1 stores the binding state but does not yet integrate with the CPU.
 */
open class ProcessingHandlerBlockEntity(
    type: net.minecraft.world.level.block.entity.BlockEntityType<*>,
    pos: BlockPos,
    state: BlockState,
) : BlockEntity(type, pos, state), Connectable {

    constructor(pos: BlockPos, state: BlockState) : this(ModBlockEntities.PROCESSING_HANDLER, pos, state)

    private val connections = LinkedHashSet<BlockPos>()
    override var blockDestroyed: Boolean = false

    /** The id of the network on the BACK face (parent). Same field every other
     *  Connectable uses; legacy code that reads `entity.networkId` keeps
     *  working as a parent-side query. Custom setter so the
     *  [damien.nodeworks.script.cpu.BlockHandlerRegistry] index can move with
     *  the BE when the parent network gets reassigned by `propagateNetworkId`. */
    private var _networkId: UUID? = null
    override var networkId: UUID?
        get() = _networkId
        set(value) {
            if (value == _networkId) return
            val previous = _networkId
            _networkId = value
            onParentNetworkChanged(previous, value)
        }

    /** The id of the micro-network on the FRONT face. Anchored by THIS
     *  Handler's [permanentId] when the Handler is alone, or by the
     *  lowest-positioned Handler when several merge. Stored separately from
     *  [networkId] because the two sides are independent networks. Custom
     *  setter keeps the client-side [damien.nodeworks.render.MicroNetworkClientRegistry]
     *  in sync as the id changes (NBT load on chunk-load, BFS reassignment
     *  via update packets) so renderers can swap textures for micro nets. */
    private var _microNetworkId: UUID? = null
    var microNetworkId: UUID?
        get() = _microNetworkId
        private set(value) {
            if (_microNetworkId == value) return
            val previous = _microNetworkId
            _microNetworkId = value
            val lvl = level
            if (lvl != null && lvl.isClientSide) {
                previous?.let { damien.nodeworks.render.MicroNetworkClientRegistry.unregister(it) }
                value?.let { damien.nodeworks.render.MicroNetworkClientRegistry.register(it) }
            }
        }

    /** Stable UUID generated on first construction, lives across reload and
     *  through any mid-conflict transitions. Mirrors NetworkController's
     *  [NetworkControllerBlockEntity.permanentId]. */
    var permanentId: UUID = UUID.randomUUID()
        private set

    val frontFace: Direction get() = blockState.getValue(ProcessingHandlerBlock.FACING)
    val backFace: Direction get() = frontFace.opposite

    /** Canonical name of the Processing Set this Handler is bound to. Empty
     *  when nothing is bound (the GUI shows the picker). Survives reload so
     *  the binding sticks across sessions; survives the Set being removed
     *  from the parent network's Processing Storage too (orphan state, the
     *  GUI surfaces a warning and the binding restores when the Set comes
     *  back). Resolved against the parent network at handler-invoke time. */
    var processingApiName: String = ""
        private set

    /** Every Processing Set this Handler answers for. One or none here. The
     *  Multi-Processing Handler answers with its whole list, and everything that
     *  asks which sets a Handler owns, the registry, the executor, the claim check,
     *  goes through this so the two never disagree. */
    open fun boundSetNames(): List<String> =
        if (processingApiName.isEmpty()) emptyList() else listOf(processingApiName)

    /** Whether this Handler runs the set [apiName], whose recipe tag is [recipeTag]. Only
     *  a Multi-Processing Handler in tag mode reads the tag. */
    open fun handles(apiName: String, recipeTag: String = ""): Boolean = apiName.isNotEmpty() && apiName == processingApiName

    /** Recipe tags this Handler answers for: every set carrying one is its own, unless
     *  another Handler is bound to that set by name. Empty except for a Multi-Processing
     *  Handler in tag mode, which has at most one. */
    open fun boundRecipeTags(): List<String> = emptyList()

    /** [handles] for a set known only by name: a tag-mode Handler looks the set's tag up
     *  on its parent network. For the rare caller that has no set at hand. */
    fun handlesNamed(apiName: String): Boolean {
        if (handles(apiName)) return true
        if (boundRecipeTags().isEmpty()) return false
        val serverLevel = level as? net.minecraft.server.level.ServerLevel ?: return false
        val snapshot = damien.nodeworks.network.NetworkDiscovery.discoverNetwork(serverLevel, blockPos.relative(backFace), 20L)
        val tag = snapshot.findProcessingApiByName(apiName)?.api?.recipeTag ?: return false
        return handles(apiName, tag)
    }

    /** False for a Handler whose binding is a list, so the single-set bind and
     *  channel paths below leave it alone even if a stale packet reaches them. */
    protected open val singleBinding: Boolean get() = true

    /** True for a Handler that takes one job at a time. The executor then reserves it
     *  for the op using it, see [damien.nodeworks.script.cpu.HandlerReservations]. */
    open val exclusiveUse: Boolean get() = false

    /** True when a call shares its batches out over every machine behind the input cards.
     *  False fills one machine before the next gets any, see
     *  [damien.nodeworks.script.cpu.BlockProcessingHandler.invokeBatches]. */
    open val distributed: Boolean get() = true

    /** Per-input-variant channel. Keyed on [damien.nodeworks.script.BufferKey.Key]
     *  so the same recipe can bind different channels to different variants of
     *  the same itemId (e.g. Strength Potion on BLUE and Fire Resistance Potion
     *  on RED). Plain inputs use an empty `componentsHash` and behave like the
     *  legacy itemId-only map. Defaults to [DyeColor.BLUE] for new entries. */
    private val inputChannelsByKey = mutableMapOf<damien.nodeworks.script.BufferKey.Key, DyeColor>()

    /** Sidecar map keeping each input's full [DataComponentPatch] alongside its
     *  [BufferKey.Key] entry in [inputChannelsByKey]. Persistence writes
     *  these patches (encoded via [DataComponentPatch.CODEC] under
     *  [RegistryOps]) so the in-session unstable component hash can be
     *  re-derived consistently after a world reload; without it, persisting
     *  the unstable hash directly would let channel assignments drift to
     *  default when Holder.Reference identity changes across sessions.
     *  Plain-item entries map to [DataComponentPatch.EMPTY]. */
    private val inputPatchesByKey = mutableMapOf<damien.nodeworks.script.BufferKey.Key, net.minecraft.core.component.DataComponentPatch>()

    /** Output channel. The UI doesn't expose per-output editing, so a single
     *  shared color suffices. Storage cards on the micro-network with this
     *  channel are where the Handler pulls outputs from. */
    var outputChannel: DyeColor = DyeColor.RED
        private set

    /** Looks up the channel for an ingredient by full variant identity. */
    open fun getInputChannel(key: damien.nodeworks.script.BufferKey.Key): DyeColor =
        inputChannelsByKey[key] ?: DyeColor.BLUE

    /** The bound key a recipe input's channel lives under. The input's own key when it
     *  is bound. For a tag input bound from a set that showed another member of the tag,
     *  that member's key, so sets sharing a tag recipe share the handler's channels. */
    open fun channelKeyFor(ingr: damien.nodeworks.script.RecipeIngredient): damien.nodeworks.script.BufferKey.Key {
        val key = ingr.bufferKey()
        if (key in inputChannelsByKey) return key
        // A set switched to "Metadata: Any" keys its inputs on the plain item, while the
        // channel was bound on the copy it was authored with. When exactly one bound key
        // shares the item, that binding still applies.
        if (key.isPlain) {
            val sameItem = inputChannelsByKey.keys.filter { it.itemId == key.itemId }
            if (sameItem.size == 1) return sameItem[0]
        }
        val tag = ingr.tag ?: return key
        return inputChannelsByKey.keys.firstOrNull { bound ->
            val item = net.minecraft.resources.Identifier.tryParse(bound.itemId)
                ?.let { net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(it) }
            item != null && damien.nodeworks.card.ItemTagLookup.isMember(item, tag)
        } ?: key
    }

    /** Backwards-compat lookup by itemId only. Returns the first registered
     *  entry sharing the id (regardless of variant), or BLUE when none. Only
     *  meaningful for callers that don't know the variant. */
    fun getInputChannel(itemId: String): DyeColor =
        inputChannelsByKey.entries.firstOrNull { it.key.itemId == itemId }?.value ?: DyeColor.BLUE

    /** Snapshot of the per-input channel map. Returns a copy so callers can't
     *  mutate the BE's internal state. */
    fun snapshotInputChannels(): Map<damien.nodeworks.script.BufferKey.Key, DyeColor> = inputChannelsByKey.toMap()

    fun bindToProcessingSet(name: String, inputs: Collection<damien.nodeworks.script.RecipeIngredient>) {
        if (!singleBinding) return
        processingApiName = name
        inputChannelsByKey.clear()
        inputPatchesByKey.clear()
        for (ingr in inputs) {
            val key = ingr.bufferKey()
            inputChannelsByKey[key] = DyeColor.BLUE
            inputPatchesByKey[key] = ingr.stack.componentsPatch
        }
        outputChannel = DyeColor.RED
        markDirtyAndSync()
        if (level is ServerLevel) {
            damien.nodeworks.script.cpu.BlockHandlerRegistry.syncFromBE(this)
        }
    }

    fun unbind() {
        if (!singleBinding) return
        processingApiName = ""
        inputChannelsByKey.clear()
        inputPatchesByKey.clear()
        outputChannel = DyeColor.RED
        markDirtyAndSync()
        if (level is ServerLevel) {
            damien.nodeworks.script.cpu.BlockHandlerRegistry.syncFromBE(this)
        }
    }

    /** Called from the [networkId] setter when the parent network's id changes
     *  (BFS reassignment, controller swap, network split/merge). Reconciles
     *  the registry with the new state via the idempotent helper. Server-side
     *  only; the client BE also has a networkId field but doesn't run the
     *  CPU executor. */
    private fun onParentNetworkChanged(previous: UUID?, current: UUID?) {
        if (level !is ServerLevel) return
        damien.nodeworks.script.cpu.BlockHandlerRegistry.syncFromBE(this)
    }

    fun setInputChannel(key: damien.nodeworks.script.BufferKey.Key, color: DyeColor) {
        if (!singleBinding) return
        if (!inputChannelsByKey.containsKey(key)) return
        if (inputChannelsByKey[key] == color) return
        inputChannelsByKey[key] = color
        markDirtyAndSync()
    }

    fun setAllInputChannels(color: DyeColor) {
        if (!singleBinding) return
        var changed = false
        for (key in inputChannelsByKey.keys.toList()) {
            if (inputChannelsByKey[key] != color) {
                inputChannelsByKey[key] = color
                changed = true
            }
        }
        if (changed) markDirtyAndSync()
    }

    fun setOutputChannel(color: DyeColor) {
        if (outputChannel == color) return
        outputChannel = color
        markDirtyAndSync()
    }

    protected fun markDirtyAndSync() {
        setChanged()
        level?.sendBlockUpdated(worldPosition, blockState, blockState, Block.UPDATE_ALL)
    }

    /** Set the micro-network's id. Called by propagateNetworkId when a
     *  micro-side BFS resolves an anchor. Marks dirty so the new id persists.
     *  Named `assignMicroNetworkId` (not `setMicroNetworkId`) to avoid a JVM
     *  signature clash with the property's synthesized private setter. */
    fun assignMicroNetworkId(id: UUID?) {
        if (microNetworkId == id) return
        microNetworkId = id
        markDirtyAndSync()
    }

    // --- Connectable ---

    override fun getConnections(): Collection<BlockPos> = connections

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

    override fun hasConnection(pos: BlockPos): Boolean = pos in connections

    /** Laser-link connections (wrench-placed) are a parent-network feature
     *  - the micro side is local pipes/nodes only. Expose them when the
     *  BFS arrived through the back face (or started here, where the
     *  per-side ID resolver routes them to the back-side anchor); a
     *  front-side BFS gets nothing back so it can't leak into the parent
     *  via the laser graph. */
    override fun connectionsFromFace(entryFace: Direction?): Collection<BlockPos> = when (entryFace) {
        null, backFace -> connections
        else -> emptyList()
    }

    /** Back face joins parent network, front face joins micro. All four side
     *  faces are inert (the Handler is not pipe-shaped and shouldn't pick up
     *  random network adjacency through its sides). */
    override fun adjacencyFaceAllowed(side: Direction, entryFace: Direction?): Boolean {
        if (side != frontFace && side != backFace) return false
        // No entry yet (start node): the BFS that started here exits through
        // whichever face it cares about. Allow both, the propagation routes
        // each to its own network independently.
        if (entryFace == null) return true
        // Entered through back: only back-side neighbors are visible.
        if (entryFace == backFace) return side == backFace
        // Entered through front: only front-side neighbors are visible.
        if (entryFace == frontFace) return side == frontFace
        // Side-face entry is impossible (sides are inert above) but guard
        // defensively.
        return false
    }

    override fun isMicroNetworkAnchor(): Boolean = true
    override val microNetworkPermanentId: UUID? get() = permanentId
    override fun allowsRepeatVisitAcrossFaces(): Boolean = true

    // --- Lifecycle ---

    override fun setLevel(level: net.minecraft.world.level.Level) {
        super.setLevel(level)
        if (level is ServerLevel) {
            NodeConnectionHelper.trackNode(level, worldPosition)
            // Queue revalidation from each NEIGHBOR position rather than from
            // this PHandler's own pos. propagateNetworkId(handlerPos) starts
            // with entryFace=null, which would walk both sides into a single
            // network and break the directional split. Starting from a
            // neighbor lets the BFS enter the PHandler with a definite face
            // so each side resolves to its own id independently.
            NodeConnectionHelper.queueRevalidation(level, worldPosition.relative(backFace))
            NodeConnectionHelper.queueRevalidation(level, worldPosition.relative(frontFace))
            // If we loaded with a binding already in NBT, sync the registry to
            // match. propagateNetworkId also calls syncFromBE for PHandlers
            // when the BFS visits us, so even if our networkId field is stale
            // here (controller chunk hasn't loaded yet), the registry catches
            // up on the next propagation pass.
            damien.nodeworks.script.cpu.BlockHandlerRegistry.syncFromBE(this)
        }
        if (level.isClientSide) {
            damien.nodeworks.render.NodeConnectionRenderer.trackConnectable(level, worldPosition, true)
            // Register the loaded micro id (custom setter only triggers on
            // CHANGE; the initial NBT-load assignment happens before level
            // is set, so the setter's level==null guard skipped registry
            // updates and we need to backfill here).
            _microNetworkId?.let { damien.nodeworks.render.MicroNetworkClientRegistry.register(it) }
        }
    }

    override fun setRemoved() {
        if (level?.isClientSide == true) {
            damien.nodeworks.render.NodeConnectionRenderer.trackConnectable(level, worldPosition, false)
            _microNetworkId?.let { damien.nodeworks.render.MicroNetworkClientRegistry.unregister(it) }
        }
        val lvl = level
        if (lvl is ServerLevel) {
            NodeConnectionHelper.removeAllConnections(lvl, this)
            NodeConnectionHelper.untrackNode(lvl, worldPosition)
            // Drop the index entry by position so we don't leave a stale
            // mapping behind even if the BE's networkId was already cleared
            // mid-removal.
            damien.nodeworks.script.cpu.BlockHandlerRegistry.unregisterByPos(worldPosition)
        }
        super.setRemoved()
    }

    // --- Serialization ---

    override fun saveAdditional(output: ValueOutput) {
        super.saveAdditional(output)
        output.putString("permanentId", permanentId.toString())
        networkId?.let { output.putString("networkId", it.toString()) }
        microNetworkId?.let { output.putString("microNetworkId", it.toString()) }
        output.putBlockPosList("connections", connections)
        output.putString("processingApiName", processingApiName)
        output.putInt("outputChannel", outputChannel.id)
        // Per-input channels packed as parallel (itemId, patch, channelId)
        // lists. The patch is encoded via [DataComponentPatch.CODEC] under
        // [RegistryOps] so it round-trips by registry id rather than by
        // Holder.Reference identity (the in-session hash carried on
        // [BufferKey.Key] is unstable across reloads). On load the patch is
        // decoded, fed through [BufferKey.componentsHash] using the new
        // session's registries, and the freshly-derived Key matches the
        // ones produced by bound recipes in that same session.
        val keys = inputChannelsByKey.keys.toList()
        output.putInt("inputCount", keys.size)
        val registries = level?.registryAccess()
        val ops = if (registries != null)
            net.minecraft.resources.RegistryOps.create(net.minecraft.nbt.NbtOps.INSTANCE, registries)
        else null
        for ((index, k) in keys.withIndex()) {
            output.putString("inputId$index", k.itemId)
            val patch = inputPatchesByKey[k] ?: net.minecraft.core.component.DataComponentPatch.EMPTY
            val patchTag: net.minecraft.nbt.Tag? = if (patch.size() > 0 && ops != null) {
                net.minecraft.core.component.DataComponentPatch.CODEC
                    .encodeStart(ops, patch).result().orElse(null)
            } else null
            if (patchTag is net.minecraft.nbt.CompoundTag) {
                output.store("inputPatch$index", net.minecraft.nbt.CompoundTag.CODEC, patchTag)
            }
            output.putInt("inputChannel$index", (inputChannelsByKey[k] ?: DyeColor.BLUE).id)
        }
    }

    override fun loadAdditional(input: ValueInput) {
        super.loadAdditional(input)
        input.getStringOrNull("permanentId")?.takeIf { it.isNotEmpty() }?.let {
            try {
                permanentId = UUID.fromString(it)
            } catch (_: Exception) {
                // Malformed; keep the ctor-generated UUID.
            }
        }
        networkId = input.getStringOrNull("networkId")?.takeIf { it.isNotEmpty() }?.let {
            try { UUID.fromString(it) } catch (_: Exception) { null }
        }
        microNetworkId = input.getStringOrNull("microNetworkId")?.takeIf { it.isNotEmpty() }?.let {
            try { UUID.fromString(it) } catch (_: Exception) { null }
        }
        if (level != null) damien.nodeworks.network.NetworkSettingsRegistry.notifyBlockSynced(worldPosition)
        connections.clear()
        connections.addAll(input.getBlockPosList("connections"))
        processingApiName = input.getStringOr("processingApiName", "")
        outputChannel = runCatching { DyeColor.byId(input.getIntOr("outputChannel", DyeColor.RED.id)) }
            .getOrDefault(DyeColor.RED)
        inputChannelsByKey.clear()
        inputPatchesByKey.clear()
        val count = input.getIntOr("inputCount", 0).coerceAtLeast(0)
        val registries = level?.registryAccess()
        val ops = if (registries != null)
            net.minecraft.resources.RegistryOps.create(net.minecraft.nbt.NbtOps.INSTANCE, registries)
        else null
        for (index in 0 until count) {
            val id = input.getStringOr("inputId$index", "")
            if (id.isEmpty()) continue
            // New saves carry the encoded patch; decode it and recompute the
            // in-session unstable hash so the Key matches what runtime
            // recipe-binding produces in this session. Legacy saves with
            // only the old [inputHash$index] field fall back to that string
            // (best-effort: it may not match the new session's hash for
            // component-bearing entries, but plain entries always work).
            val patchTag = ops?.let {
                input.read("inputPatch$index", net.minecraft.nbt.CompoundTag.CODEC).orElse(null)
            }
            val patch: net.minecraft.core.component.DataComponentPatch =
                if (patchTag != null && ops != null) {
                    net.minecraft.core.component.DataComponentPatch.CODEC
                        .parse(ops, patchTag).result()
                        .orElse(net.minecraft.core.component.DataComponentPatch.EMPTY)
                } else net.minecraft.core.component.DataComponentPatch.EMPTY
            val hash = if (patch.size() > 0) damien.nodeworks.script.BufferKey.componentsHash(patch)
                else input.getStringOr("inputHash$index", "")
            val ch = runCatching { DyeColor.byId(input.getIntOr("inputChannel$index", DyeColor.BLUE.id)) }
                .getOrDefault(DyeColor.BLUE)
            val key = damien.nodeworks.script.BufferKey.Key(id, hash)
            inputChannelsByKey[key] = ch
            inputPatchesByKey[key] = patch
        }
    }

    override fun getUpdateTag(registries: HolderLookup.Provider): CompoundTag = saveWithoutMetadata(registries)
    override fun getUpdatePacket(): Packet<ClientGamePacketListener> =
        ClientboundBlockEntityDataPacket.create(this)
}
