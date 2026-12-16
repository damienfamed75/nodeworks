package damien.nodeworks.screen

import damien.nodeworks.block.entity.MultiProcessingHandlerBlockEntity
import damien.nodeworks.card.RecipeTags
import damien.nodeworks.network.MultiProcessingHandlerStateSyncPayload
import damien.nodeworks.script.ServerPolicy
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer

/**
 * Server-side logic for the Multi-Processing Handler GUI. The claim rule and the
 * parent network walk are [ProcessingHandlerServerLogic]'s, so a set one Handler kind
 * refuses the other refuses too.
 */
object MultiProcessingHandlerServerLogic {

    /** Bind or unbind one set. A bind must find the set on the parent network, see
     *  nobody else handling it, and have room under the cap. Anything else is a stale
     *  or forged click and is ignored. */
    fun toggle(level: ServerLevel, self: MultiProcessingHandlerBlockEntity, apiName: String, selected: Boolean) {
        if (apiName.isEmpty()) return
        if (!selected) {
            self.unbindSet(apiName)
            return
        }
        if (apiName in self.savedSetNames()) return
        if (self.savedSetNames().size >= ServerPolicy.current.multiHandlerMaxSets) return
        val snapshot = ProcessingHandlerServerLogic.parentSnapshot(level, self)
        snapshot.findProcessingApiByName(apiName) ?: return
        val tag = ProcessingHandlerServerLogic.localRecipeTags(snapshot)[apiName] ?: ""
        if (ProcessingHandlerServerLogic.claimedBy(level, self, apiName, snapshot, tag) != null) return
        self.bindSet(apiName)
    }

    /** Bind the recipe tag in place of the current one, or unbind it. A bind must find
     *  the tag on a set on the parent network and see no other Handler owning it there. */
    fun toggleTag(level: ServerLevel, self: MultiProcessingHandlerBlockEntity, rawTag: String, selected: Boolean) {
        val tag = RecipeTags.normalize(rawTag)
        if (tag.isEmpty()) return
        if (!selected) {
            if (self.boundTag == tag) self.setBoundTag("")
            return
        }
        if (self.boundTag == tag) return
        val snapshot = ProcessingHandlerServerLogic.parentSnapshot(level, self)
        val onNetwork = localApis(snapshot).any { it.recipeTag == tag }
        if (!onNetwork) return
        if (ProcessingHandlerServerLogic.tagClaimedBy(self, tag, snapshot) != null) return
        self.setBoundTag(tag)
    }

    /** Switch between Recipes and Tags mode. Whatever another Handler or a script took
     *  while the mode was off, a tag or a set, is dropped from the list coming back, so
     *  two owners never share one. */
    fun setTagMode(level: ServerLevel, self: MultiProcessingHandlerBlockEntity, enabled: Boolean) {
        if (self.tagMode == enabled) return
        val snapshot = ProcessingHandlerServerLogic.parentSnapshot(level, self)
        if (enabled) {
            val tag = self.boundTag
            if (tag.isNotEmpty() && ProcessingHandlerServerLogic.tagClaimedBy(self, tag, snapshot) != null) self.setBoundTag("")
        } else {
            for (name in self.savedSetNames()) {
                // Only a script or another name binding outranks this one. A Handler that
                // reaches the set by its tag gives way to it, as it did before the switch.
                if (ProcessingHandlerServerLogic.claimedBy(level, self, name, snapshot) != null) self.unbindSet(name)
            }
        }
        self.setTagMode(enabled)
    }

    /** Sets in this network's own Processing Storage, without those an antenna imports. */
    private fun localApis(snapshot: damien.nodeworks.network.NetworkSnapshot) =
        snapshot.processingApis.asSequence()
            .filter { it.remoteNetworkId == null && it.remoteDimension == null && it.remoteTerminalPositions == null }
            .flatMap { it.apis.asSequence() }

    fun buildOpenData(level: ServerLevel, entity: MultiProcessingHandlerBlockEntity): MultiProcessingHandlerOpenData {
        val snapshot = ProcessingHandlerServerLogic.parentSnapshot(level, entity)
        val allApis = snapshot.processingApis.asSequence()
            .flatMap { it.apis.asSequence() }
            .distinctBy { it.name }
            .toList()
        // Tags count only on this network's own sets, see [localApis].
        val localTagByName = ProcessingHandlerServerLogic.localRecipeTags(snapshot)
        // The packet carries a capped number of sets. This Handler's own go first so a
        // big network never cuts them off, those of the shown mode ahead of the other's.
        val saved = entity.savedSetNames().toHashSet()
        val tag = entity.boundTag
        val ownFirst = allApis.sortedBy { api ->
            val ticked = api.name in saved
            val tagged = tag.isNotEmpty() && localTagByName[api.name] == tag
            when {
                if (entity.tagMode) tagged else ticked -> 0
                ticked || tagged -> 1
                else -> 2
            }
        }
        val onNetwork = ownFirst.asSequence()
            .take(MultiProcessingHandlerOpenData.MAX_SETS_ON_WIRE)
            .map { api ->
                MultiProcessingHandlerOpenData.SetEntry(
                    ProcessingHandlerOpenData.AvailableSet(api.name, api.inputs, api.outputs),
                    ProcessingHandlerServerLogic.claimedBy(level, entity, api.name, snapshot, localTagByName[api.name] ?: "") ?: "",
                    localTagByName[api.name] ?: "",
                )
            }
            .toList()
        // Every tag on the network with its sets. A bound tag no set carries any more
        // still shows, with no sets, so the player can see it and uncheck it.
        // Only this network's own sets. One pulled in through a Receiver Antenna is
        // handled on its provider network, a tag here would never reach it.
        val byTag = localApis(snapshot).distinctBy { it.name }.filter { it.recipeTag.isNotEmpty() }.groupBy { it.recipeTag }
        val tagNames = (byTag.keys + listOfNotNull(entity.boundTag.takeIf { it.isNotEmpty() })).distinct().sorted()
            .take(MultiProcessingHandlerOpenData.MAX_TAGS_ON_WIRE)
        val tags = tagNames.map { tag ->
            val sets = byTag[tag].orEmpty()
            MultiProcessingHandlerOpenData.TagEntry(
                tag = tag,
                setCount = sets.size,
                icons = sets.asSequence()
                    .mapNotNull { api -> api.outputs.firstOrNull { !it.optional }?.stack }
                    .distinctBy { net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(it.item) }
                    .take(MultiProcessingHandlerOpenData.MAX_TAG_ICONS)
                    .map { it.copyWithCount(1) }
                    .toList(),
                claimedBy = ProcessingHandlerServerLogic.tagClaimedBy(entity, tag, snapshot) ?: "",
            )
        }
        // A bound set that left the network still shows, with no recipe, so the player
        // can see it is missing and uncheck it. It comes back to life when the set does.
        val present = onNetwork.mapTo(HashSet()) { it.set.name }
        val missing = entity.savedSetNames().filter { it !in present }.map { name ->
            MultiProcessingHandlerOpenData.SetEntry(ProcessingHandlerOpenData.AvailableSet(name, emptyList(), emptyList()), "")
        }
        val sets = onNetwork + missing
        return MultiProcessingHandlerOpenData(
            pos = entity.blockPos,
            maxSets = ServerPolicy.current.multiHandlerMaxSets,
            bound = entity.savedSetNames(),
            inputChannelId = entity.inputChannel.id,
            outputChannelId = entity.outputChannel.id,
            sets = sets,
            tagMode = entity.tagMode,
            boundTag = entity.boundTag,
            tags = tags,
        )
    }

    /** Refreshes the open menu after a change so the list, the counter and the greyed
     *  rows follow without a close and reopen. */
    fun pushStateSyncIfOpen(level: ServerLevel, player: ServerPlayer, entity: MultiProcessingHandlerBlockEntity) {
        val menu = player.containerMenu as? MultiProcessingHandlerMenu ?: return
        if (menu.devicePos != entity.blockPos) return
        player.connection.send(
            net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket(
                MultiProcessingHandlerStateSyncPayload(buildOpenData(level, entity))
            )
        )
    }
}
