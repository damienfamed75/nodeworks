package damien.nodeworks.screen

import damien.nodeworks.card.RecipeTags
import damien.nodeworks.item.PortableInventoryTerminalItem
import damien.nodeworks.item.PortableTerminalOpener
import damien.nodeworks.network.NetworkDiscovery
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack

/**
 * The recipe tags the Processing Set editor suggests. A set is edited in the hand, away
 * from any network, so the player's Portable Inventory Terminal says which network to
 * ask: the first one carried, found the way the open-terminal hotkey finds it, linked
 * and reachable by the same rules as opening it. With none, [found] is false and the
 * editor shows a hint. Tags on the Processing Sets the player carries are suggested
 * either way, so a batch of sets can share a new tag before any sits in storage.
 */
data class RecipeTagSuggestions(
    val found: Boolean,
    /** The linked network's controller name, empty when it has none. */
    val networkName: String,
    val tags: List<String>,
) {
    companion object {
        val NONE = RecipeTagSuggestions(false, "", emptyList())
        private const val MAX_NETWORK_NAME = 64

        fun forPlayer(player: ServerPlayer): RecipeTagSuggestions {
            val network = try {
                resolve(player)
            } catch (_: Exception) {
                // Suggestions are a convenience, a lookup that fails must not stop the editor opening.
                NONE
            }
            val tags = (network.tags + carriedTags(player)).distinct().sorted().take(RecipeTags.MAX_SUGGESTIONS)
            return network.copy(tags = tags)
        }

        /** Tags on the Processing Sets in the player's inventory, offhand included. */
        private fun carriedTags(player: ServerPlayer): List<String> {
            val inv = player.inventory
            return ((0 until 36) + Inventory.SLOT_OFFHAND).asSequence()
                .map { inv.getItem(it) }
                .filter { it.item is damien.nodeworks.card.ProcessingSet }
                .map { damien.nodeworks.card.ProcessingSet.getRecipeTag(it) }
                .filter { it.isNotEmpty() }
                .toList()
        }

        private fun resolve(player: ServerPlayer): RecipeTagSuggestions {
            val holder = findPortable(player) ?: return NONE
            val crystal = PortableInventoryTerminalItem.getInstalledCrystal(holder())
            if (crystal.isEmpty) return NONE
            val server = player.level().server
            val resolution = CrystalBackedSource.resolve(server, crystal, player, holder)
            val source = (resolution as? CrystalBackedSource.Resolution.Success)?.source ?: return NONE
            val level = server.getLevel(source.dimension) ?: return NONE
            val snapshot = NetworkDiscovery.discoverNetwork(level, source.entryPoint)
            // This network's own sets only, as the Multi-Processing Handler lists them.
            val tags = snapshot.processingApis.asSequence()
                .filter { it.remoteDimension == null }
                .flatMap { it.apis.asSequence() }
                .map { it.recipeTag }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .take(RecipeTags.MAX_SUGGESTIONS)
                .toList()
            val name = snapshot.controller?.pos
                ?.let { level.getBlockEntity(it) as? damien.nodeworks.block.entity.NetworkControllerBlockEntity }
                ?.networkName.orEmpty()
            return RecipeTagSuggestions(true, name.take(MAX_NETWORK_NAME), tags)
        }

        /** Hotbar, main inventory, offhand, then other carry slots such as Curios. */
        private fun findPortable(player: ServerPlayer): (() -> ItemStack)? {
            val inv = player.inventory
            val slots = (0 until 36) + Inventory.SLOT_OFFHAND
            val slot = slots.firstOrNull { inv.getItem(it).item is PortableInventoryTerminalItem }
            if (slot != null) return { inv.getItem(slot) }
            for (find in PortableTerminalOpener.extraHolders) {
                find(player)?.let { return it }
            }
            return null
        }

        fun encode(buf: FriendlyByteBuf, data: RecipeTagSuggestions) {
            buf.writeBoolean(data.found)
            buf.writeUtf(data.networkName, MAX_NETWORK_NAME)
            val tags = data.tags.take(RecipeTags.MAX_SUGGESTIONS)
            buf.writeVarInt(tags.size)
            for (tag in tags) buf.writeUtf(tag, RecipeTags.MAX_LENGTH)
        }

        fun decode(buf: FriendlyByteBuf): RecipeTagSuggestions {
            val found = buf.readBoolean()
            val name = buf.readUtf(MAX_NETWORK_NAME)
            val count = buf.readVarInt()
            if (count < 0 || count > RecipeTags.MAX_SUGGESTIONS) {
                throw io.netty.handler.codec.DecoderException("Recipe tag suggestions list $count entries, at most ${RecipeTags.MAX_SUGGESTIONS} allowed")
            }
            val tags = List(count) { buf.readUtf(RecipeTags.MAX_LENGTH) }
            return RecipeTagSuggestions(found, name, tags)
        }
    }
}
