package damien.nodeworks.screen

import damien.nodeworks.card.RecipeTags
import net.minecraft.core.BlockPos
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.StreamCodec

/**
 * Open-payload for the Multi-Processing Handler GUI: every Processing Set on the
 * parent network with who else handles it, the names this Handler already owns, the
 * cap, and the two channels. Sent at open time and again after every change through
 * [damien.nodeworks.network.MultiProcessingHandlerStateSyncPayload].
 */
data class MultiProcessingHandlerOpenData(
    val pos: BlockPos,
    val maxSets: Int,
    val bound: List<String>,
    val inputChannelId: Int,
    val outputChannelId: Int,
    val sets: List<SetEntry>,
    val tagMode: Boolean = false,
    val maxTags: Int = 0,
    /** The tags this Handler keeps for tag mode, whichever mode it is in. */
    val boundTags: List<String> = emptyList(),
    val tags: List<TagEntry> = emptyList(),
) {
    /** One Processing Set on the parent network. [claimedBy] names what else handles
     *  it, a script or another handler block, and is empty when it is free. */
    data class SetEntry(val set: ProcessingHandlerOpenData.AvailableSet, val claimedBy: String)

    /** One recipe tag on the parent network: how many sets carry it, the first few of
     *  their outputs to draw, and who else owns the tag, empty when nobody does. */
    data class TagEntry(
        val tag: String,
        val setCount: Int,
        val icons: List<net.minecraft.world.item.ItemStack>,
        val claimedBy: String,
    )

    companion object {
        /** Sets one open packet carries, each with up to twelve item stacks. A network
         *  with more shows the first this many. */
        const val MAX_SETS_ON_WIRE = 256
        const val MAX_CLAIM = 96
        const val MAX_TAGS_ON_WIRE = 128
        const val MAX_TAG_ICONS = 6

        val STREAM_CODEC: StreamCodec<FriendlyByteBuf, MultiProcessingHandlerOpenData> =
            object : StreamCodec<FriendlyByteBuf, MultiProcessingHandlerOpenData> {
                override fun decode(buf: FriendlyByteBuf): MultiProcessingHandlerOpenData {
                    val pos = buf.readBlockPos()
                    val maxSets = buf.readVarInt()
                    val boundCount = buf.readVarInt().coerceIn(0, MAX_SETS_ON_WIRE)
                    val bound = ArrayList<String>(boundCount)
                    repeat(boundCount) { bound.add(buf.readUtf(ProcessingHandlerOpenData.MAX_API_NAME)) }
                    val inputChannel = buf.readVarInt()
                    val outputChannel = buf.readVarInt()
                    val setCount = buf.readVarInt().coerceIn(0, MAX_SETS_ON_WIRE)
                    val sets = ArrayList<SetEntry>(setCount)
                    repeat(setCount) {
                        val set = ProcessingHandlerOpenData.decodeSet(buf)
                        val claimedBy = buf.readUtf(MAX_CLAIM)
                        sets.add(SetEntry(set, claimedBy))
                    }
                    val tagMode = buf.readBoolean()
                    val maxTags = buf.readVarInt()
                    val boundTagCount = buf.readVarInt().coerceIn(0, MAX_TAGS_ON_WIRE)
                    val boundTags = List(boundTagCount) { buf.readUtf(RecipeTags.MAX_LENGTH) }
                    val tagCount = buf.readVarInt().coerceIn(0, MAX_TAGS_ON_WIRE)
                    val regBuf = buf as net.minecraft.network.RegistryFriendlyByteBuf
                    val tags = List(tagCount) {
                        val tag = buf.readUtf(RecipeTags.MAX_LENGTH)
                        val setCount = buf.readVarInt()
                        val iconCount = buf.readVarInt().coerceIn(0, MAX_TAG_ICONS)
                        val icons = List(iconCount) { net.minecraft.world.item.ItemStack.OPTIONAL_STREAM_CODEC.decode(regBuf) }
                        TagEntry(tag, setCount, icons, buf.readUtf(MAX_CLAIM))
                    }
                    return MultiProcessingHandlerOpenData(pos, maxSets, bound, inputChannel, outputChannel, sets, tagMode, maxTags, boundTags, tags)
                }

                override fun encode(buf: FriendlyByteBuf, data: MultiProcessingHandlerOpenData) {
                    buf.writeBlockPos(data.pos)
                    buf.writeVarInt(data.maxSets)
                    buf.writeVarInt(data.bound.size.coerceAtMost(MAX_SETS_ON_WIRE))
                    for (name in data.bound.take(MAX_SETS_ON_WIRE)) buf.writeUtf(name, ProcessingHandlerOpenData.MAX_API_NAME)
                    buf.writeVarInt(data.inputChannelId)
                    buf.writeVarInt(data.outputChannelId)
                    buf.writeVarInt(data.sets.size.coerceAtMost(MAX_SETS_ON_WIRE))
                    for (entry in data.sets.take(MAX_SETS_ON_WIRE)) {
                        ProcessingHandlerOpenData.encodeSet(buf, entry.set)
                        buf.writeUtf(entry.claimedBy, MAX_CLAIM)
                    }
                    buf.writeBoolean(data.tagMode)
                    buf.writeVarInt(data.maxTags)
                    val boundTags = data.boundTags.take(MAX_TAGS_ON_WIRE)
                    buf.writeVarInt(boundTags.size)
                    for (tag in boundTags) buf.writeUtf(tag, RecipeTags.MAX_LENGTH)
                    val tags = data.tags.take(MAX_TAGS_ON_WIRE)
                    buf.writeVarInt(tags.size)
                    val regBuf = buf as net.minecraft.network.RegistryFriendlyByteBuf
                    for (entry in tags) {
                        buf.writeUtf(entry.tag, RecipeTags.MAX_LENGTH)
                        buf.writeVarInt(entry.setCount)
                        val icons = entry.icons.take(MAX_TAG_ICONS)
                        buf.writeVarInt(icons.size)
                        for (icon in icons) net.minecraft.world.item.ItemStack.OPTIONAL_STREAM_CODEC.encode(regBuf, icon)
                        buf.writeUtf(entry.claimedBy, MAX_CLAIM)
                    }
                }
            }
    }
}
