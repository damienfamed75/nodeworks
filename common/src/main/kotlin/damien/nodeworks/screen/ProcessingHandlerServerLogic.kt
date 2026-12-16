package damien.nodeworks.screen

import damien.nodeworks.block.entity.ProcessingHandlerBlockEntity
import damien.nodeworks.network.NetworkDiscovery
import damien.nodeworks.network.ProcessingHandlerStateSyncPayload
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer

/**
 * Server-side logic shared between the bind C2S handler and the open-data
 * builder. Lives outside [ProcessingHandlerBlockEntity] so the BE doesn't need
 * to know about ScriptEngine internals when checking "is this Set already
 * claimed by a Lua handler".
 */
object ProcessingHandlerServerLogic {

    /**
     * Whether [apiName] currently has a handler other than [self] (Lua or
     * another block) on the parent network anchored at [self]'s back face.
     * Used by the picker to hide already-claimed Sets and by [bind] to refuse
     * a stale bind request (the player's screen may be out of date relative
     * to a recent Lua registration).
     */
    fun isSetClaimedByOther(
        level: ServerLevel,
        self: ProcessingHandlerBlockEntity,
        apiName: String,
        recipeTag: String = "",
    ): Boolean = claimedBy(level, self, apiName, parentSnapshot(level, self), recipeTag) != null

    /** The parent network as seen from [self]'s back face. */
    fun parentSnapshot(level: ServerLevel, self: ProcessingHandlerBlockEntity): damien.nodeworks.network.NetworkSnapshot =
        NetworkDiscovery.discoverNetwork(level, self.blockPos.relative(self.backFace))

    /** Who else handles [apiName] on the parent network: a short player-facing label,
     *  or null when nobody does. Both Handler kinds and both of their pickers decide
     *  "can I take this set" through this one check. [parentSnapshot] is passed in so
     *  a GUI asking about every set on a network walks it once, not once per set.
     *  [recipeTag] is the set's tag, so a set a tag-mode Handler already runs counts
     *  as taken. */
    fun claimedBy(
        level: ServerLevel,
        self: ProcessingHandlerBlockEntity,
        apiName: String,
        parentSnapshot: damien.nodeworks.network.NetworkSnapshot,
        recipeTag: String = "",
    ): String? {
        // Lua handlers registered on any terminal of the parent network.
        val hasLuaHandler = parentSnapshot.terminalPositions.any { terminalPos ->
            damien.nodeworks.platform.PlatformServices.modState
                .findProcessingEngine(level, listOf(terminalPos), apiName) != null
        }
        if (hasLuaHandler) return "a script"
        // Other handler blocks on the same parent network. Same-pos entries are this
        // handler itself, re-binding to the same recipe is fine.
        val networkId = parentSnapshot.networkId ?: return null
        val registry = damien.nodeworks.script.cpu.BlockHandlerRegistry
        val byName = registry.find(networkId, apiName)
        if (byName != null) {
            return if (byName == self.blockPos) null else "a handler at ${byName.x}, ${byName.y}, ${byName.z}"
        }
        val byTag = registry.findTag(networkId, recipeTag) ?: return null
        if (byTag == self.blockPos) return null
        return "a handler at ${byTag.x}, ${byTag.y}, ${byTag.z} (tag $recipeTag)"
    }

    /** Set name -> tag for the sets in the network's own storage. A tag claims only
     *  these, a copy an antenna brings in is handled on its own network. Claim checks
     *  take the tag from here, never from whichever copy discovery found first. */
    fun localRecipeTags(parentSnapshot: damien.nodeworks.network.NetworkSnapshot): Map<String, String> {
        val tags = HashMap<String, String>()
        for (snapshot in parentSnapshot.processingApis) {
            if (snapshot.remoteNetworkId != null || snapshot.remoteDimension != null || snapshot.remoteTerminalPositions != null) continue
            for (api in snapshot.apis) if (api.recipeTag.isNotEmpty()) tags.putIfAbsent(api.name, api.recipeTag)
        }
        return tags
    }

    /** Who else owns the recipe tag [recipeTag] on the parent network, or null. Only
     *  one tag-mode Handler per network may own a tag. */
    fun tagClaimedBy(
        self: ProcessingHandlerBlockEntity,
        recipeTag: String,
        parentSnapshot: damien.nodeworks.network.NetworkSnapshot,
    ): String? {
        val owner = damien.nodeworks.script.cpu.BlockHandlerRegistry.findTag(parentSnapshot.networkId, recipeTag) ?: return null
        if (owner == self.blockPos) return null
        return "a handler at ${owner.x}, ${owner.y}, ${owner.z}"
    }

    /**
     * Validate + apply a bind request. The Set must be on the parent network
     * AND not already claimed by another handler. On success the BE's
     * [ProcessingHandlerBlockEntity.processingApiName] is set and the input
     * channel map is reset to the Set's input itemIds at the default channel.
     */
    fun bind(
        level: ServerLevel,
        self: ProcessingHandlerBlockEntity,
        apiName: String,
    ) {
        if (apiName.isEmpty()) {
            self.unbind()
            return
        }
        val parentSnapshot = NetworkDiscovery.discoverNetwork(
            level, self.blockPos.relative(self.backFace),
        )
        // Resolve the set on the parent network so we can pull the input
        // itemIds for the channel-map default.
        val match = parentSnapshot.processingApis
            .flatMap { it.apis }
            .firstOrNull { it.name == apiName } ?: return
        if (claimedBy(level, self, apiName, parentSnapshot, localRecipeTags(parentSnapshot)[apiName] ?: "") != null) return
        self.bindToProcessingSet(apiName, match.inputs)
    }

    /**
     * Fresh open-payload snapshot for the player's currently-open
     * [ProcessingHandlerMenu]. Mirrors the server-side build performed when
     * the GUI first opens, but reused after every binding-affecting state
     * change so the screen's `boundSet` and `availableSets` refresh without a
     * close/reopen.
     */
    fun buildOpenData(level: ServerLevel, entity: ProcessingHandlerBlockEntity): ProcessingHandlerOpenData {
        val parentSnapshot = NetworkDiscovery.discoverNetwork(
            level, entity.blockPos.relative(entity.backFace),
        )
        val allOnNetwork = parentSnapshot.processingApis.flatMap { it.apis }
        val localTags = localRecipeTags(parentSnapshot)
        val available = allOnNetwork
            .filter { it.name != entity.processingApiName }
            .filter { claimedBy(level, entity, it.name, parentSnapshot, localTags[it.name] ?: "") == null }
            .map { ProcessingHandlerOpenData.AvailableSet(it.name, it.inputs, it.outputs) }
        val boundOnNetwork = allOnNetwork.firstOrNull { it.name == entity.processingApiName }
        val boundSet = boundOnNetwork?.let {
            ProcessingHandlerOpenData.AvailableSet(it.name, it.inputs, it.outputs)
        }
        val boundSetMissing = entity.processingApiName.isNotEmpty() && boundOnNetwork == null
        val inputChannelEntries = entity.snapshotInputChannels().map { (key, color) ->
            ProcessingHandlerOpenData.InputChannelEntry(key.itemId, key.componentsHash, color.id)
        }
        return ProcessingHandlerOpenData(
            pos = entity.blockPos,
            processingApiName = entity.processingApiName,
            boundSetMissing = boundSetMissing,
            inputChannels = inputChannelEntries,
            outputChannelId = entity.outputChannel.id,
            boundSet = boundSet,
            available = available,
        )
    }

    /**
     * Push a fresh [ProcessingHandlerOpenData] snapshot down to [player] when
     * they have a [ProcessingHandlerMenu] open targeting [entity]. No-op
     * otherwise. Called after every bind / unbind to keep the screen's
     * recipe-strip + button row in sync.
     */
    fun pushStateSyncIfOpen(level: ServerLevel, player: ServerPlayer, entity: ProcessingHandlerBlockEntity) {
        val menu = player.containerMenu as? ProcessingHandlerMenu ?: return
        if (menu.devicePos != entity.blockPos) return
        val data = buildOpenData(level, entity)
        player.connection.send(
            net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket(
                ProcessingHandlerStateSyncPayload(data)
            )
        )
    }
}

