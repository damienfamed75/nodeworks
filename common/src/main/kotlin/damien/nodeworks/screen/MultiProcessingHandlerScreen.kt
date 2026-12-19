package damien.nodeworks.screen

import damien.nodeworks.block.entity.MultiProcessingHandlerBlockEntity
import damien.nodeworks.compat.buttonNum
import damien.nodeworks.compat.drawString
import damien.nodeworks.compat.keyCode
import damien.nodeworks.compat.mouseX
import damien.nodeworks.compat.mouseY
import damien.nodeworks.compat.renderComponentTooltip
import damien.nodeworks.network.MultiProcessingHandlerSetChannelPayload
import damien.nodeworks.network.MultiProcessingHandlerSetDistributedPayload
import damien.nodeworks.network.MultiProcessingHandlerSetModePayload
import damien.nodeworks.network.MultiProcessingHandlerSetParallelPayload
import damien.nodeworks.network.MultiProcessingHandlerTogglePayload
import damien.nodeworks.network.MultiProcessingHandlerToggleTagPayload
import damien.nodeworks.compat.renderItem
import damien.nodeworks.platform.PlatformServices
import damien.nodeworks.screen.widget.ChannelPickerWidget
import damien.nodeworks.screen.widget.RecipeGridRenderer
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.client.resources.sounds.SimpleSoundInstance
import net.minecraft.network.chat.Component
import net.minecraft.sounds.SoundEvents
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.DyeColor

/**
 * Settings screen for the Multi-Processing Handler. One list of every Processing Set
 * on the parent network, each row an inline `inputs -> outputs` strip with a checkbox.
 * Checked rows sort to the top, a search box filters by set or item name, and a
 * counter shows how many of the cap are bound. Rows a script or another handler
 * already owns, and every unchecked row once the cap is reached, are greyed with the
 * reason on hover. Below the list sit the input and output channel swatches.
 *
 * The mode button beside the search box switches to Tags mode. With no tag picked the
 * list holds the recipe tags on the parent network, one short row per tag with its
 * sets' outputs, and clicking one makes it this Handler's tag. With a tag picked the
 * search box gives way to a chip naming it, a click on the chip drops the tag, and the
 * list shows every set carrying it, drawn as in Recipes mode. A set a script or another
 * handler picked on its own stays greyed there, it is not run by the tag.
 *
 * The bound list and channels are read live from the client block entity each frame.
 * The set list comes from the menu and is rebuilt only when a state sync arrives.
 */
class MultiProcessingHandlerScreen(
    menu: MultiProcessingHandlerMenu,
    playerInventory: Inventory,
    title: Component,
) : AbstractContainerScreen<MultiProcessingHandlerMenu>(menu, playerInventory, title, IMAGE_W, IMAGE_H) {

    companion object {
        private const val IMAGE_W = 176
        private const val OUTER_PAD = 6
        private const val TOP_BAR_H = 20

        private const val SEARCH_Y = TOP_BAR_H + 4
        private const val SEARCH_H = 14
        private const val COUNTER_W = 32
        private const val MODE_W = 44
        private const val SEARCH_X = OUTER_PAD
        private const val SEARCH_W = IMAGE_W - OUTER_PAD * 2 - COUNTER_W - 4 - MODE_W - 4
        private const val MODE_X = SEARCH_X + SEARCH_W + 4

        private const val LIST_Y = SEARCH_Y + SEARCH_H + 4
        private const val LIST_W = IMAGE_W - OUTER_PAD * 2
        /** A row holds the set drawn as the editor shows it, a 3×3 grid and an output column. */
        private const val ROW_H = RecipeGridRenderer.HORIZONTAL_H + 6
        private const val VISIBLE_ROWS = 3
        private const val PANEL_INNER_PAD = 2
        private const val LIST_H = VISIBLE_ROWS * ROW_H + PANEL_INNER_PAD * 2
        /** A tag row is one line: checkbox, name, then its sets' outputs and count. */
        private const val TAG_ROW_H = 18
        private const val VISIBLE_TAG_ROWS = VISIBLE_ROWS * ROW_H / TAG_ROW_H
        private const val TAG_ICONS_SHOWN = 3
        private const val SCROLL_BAR_W = 6
        private const val SCROLL_BAR_GAP = 2
        private const val SEPARATOR_OVERLAP = 2
        private const val CHECK_SIZE = 12
        private const val CHECK_PAD = 3

        private const val FOOTER_Y = LIST_Y + LIST_H + 4
        /**
         * Two rows: In beside Parallel on top, Out beside Distributed below, with the help
         * button at the end of the bottom row.
         */
        private const val TOP_ROW_Y = FOOTER_Y
        private const val BOTTOM_ROW_Y = TOP_ROW_Y + 16 + 4
        private const val FOOTER_H = BOTTOM_ROW_Y + 16 - FOOTER_Y
        private const val BUTTON_SIZE = 14
        /** The Processing Set editor's toggle, same slices and size. */
        private const val TOGGLE_W = 48
        private const val TOGGLE_H = 16
        /** Space between a label and its control, and between the toggles and the help button. */
        private const val LABEL_GAP = 4
        private const val IMAGE_H = FOOTER_Y + FOOTER_H + OUTER_PAD

        private const val LABEL_GRAY = 0xFFAAAAAA.toInt()
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val ORANGE = 0xFFFFAA00.toInt()
        private const val MISSING_RED = 0xFFCC8888.toInt()
        private const val DISABLED_OVERLAY = 0x90000000.toInt()
        private const val HOVER_OVERLAY = 0x22FFFFFF

        private const val GUIDE_REF = "nodeworks:items-blocks/multi_processing_handler.md"
    }

    /** One set with its search and sort text prepared once, not per frame. */
    private class Row(val entry: MultiProcessingHandlerOpenData.SetEntry, val searchText: String, val sortKey: String)

    private val pendingTooltipLines: MutableList<Component> = mutableListOf()
    private var pendingTooltipX = 0
    private var pendingTooltipY = 0

    private lateinit var searchBox: EditBox
    /** Survives a resize, which rebuilds the widgets. */
    private var searchText = ""
    private var inputPicker: ChannelPickerWidget? = null
    private var outputPicker: ChannelPickerWidget? = null

    private var scroll = 0
    private var draggingScrollbar = false
    private var rows: List<Row> = emptyList()
    private var visible: List<Row> = emptyList()
    private var rowsVersion = -1
    private var lastBound: List<String> = emptyList()
    /** The bound list as read once at the start of the frame. */
    private var frameBound: List<String> = emptyList()
    private var lastSearch: String? = null

    private var tagRows: List<MultiProcessingHandlerOpenData.TagEntry> = emptyList()
    /** The sets carrying the picked tag, for the Tags view once a tag is picked. */
    private var tagSetRows: List<Row> = emptyList()
    private var lastBoundTags: List<String> = emptyList()
    private var frameBoundTags: List<String> = emptyList()
    private var lastTagMode: Boolean? = null

    init {
        inventoryLabelY = -9999
        titleLabelY = -9999
    }

    override fun init() {
        super.init()
        clearWidgets()
        searchBox = EditBox(
            font, leftPos + SEARCH_X, topPos + SEARCH_Y, SEARCH_W, SEARCH_H, Component.literal("Search"),
        ).also {
            it.setMaxLength(64)
            it.setBordered(true)
            it.setTextColor(WHITE)
            it.setHint(Component.literal("Search").withStyle(ChatFormatting.DARK_GRAY))
            it.value = searchText
            it.setResponder { text -> searchText = text }
        }
        addRenderableWidget(searchBox)

        val be = entity()
        // Both swatches line up after the wider of the two labels.
        val pickerX = leftPos + OUTER_PAD + maxOf(font.width("In"), font.width("Out")) + LABEL_GAP
        val input = ChannelPickerWidget(
            x = pickerX,
            y = topPos + TOP_ROW_Y,
            initialColor = be?.inputChannel ?: DyeColor.BLUE,
            tooltipFormatter = { c -> "Inputs go to ${pretty(c)} Storage Cards" },
            onChange = { color ->
                if (color != null) {
                    PlatformServices.clientNetworking.sendToServer(
                        MultiProcessingHandlerSetChannelPayload(menu.devicePos, output = false, channelId = color.id)
                    )
                }
            },
        )
        inputPicker = input
        addRenderableWidget(input)

        val output = ChannelPickerWidget(
            x = pickerX,
            y = topPos + BOTTOM_ROW_Y,
            initialColor = be?.outputChannel ?: DyeColor.RED,
            tooltipFormatter = { c -> "Outputs come from ${pretty(c)} Storage Cards" },
            onChange = { color ->
                if (color != null) {
                    PlatformServices.clientNetworking.sendToServer(
                        MultiProcessingHandlerSetChannelPayload(menu.devicePos, output = true, channelId = color.id)
                    )
                }
            },
        )
        outputPicker = output
        addRenderableWidget(output)
    }

    private fun entity(): MultiProcessingHandlerBlockEntity? {
        val level = Minecraft.getInstance().level ?: return null
        return level.getBlockEntity(menu.devicePos) as? MultiProcessingHandlerBlockEntity
    }

    private fun pretty(color: DyeColor): String =
        color.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }

    private fun queueTooltip(mouseX: Int, mouseY: Int, vararg lines: String) {
        pendingTooltipLines.clear()
        for (line in lines) pendingTooltipLines.add(Component.literal(line))
        pendingTooltipX = mouseX
        pendingTooltipY = mouseY
    }

    // ---- State ----

    /** The bound list the screen trusts: the block entity once it has synced,
     *  otherwise what the server sent with the menu. */
    private fun boundNames(): List<String> = entity()?.savedSetNames() ?: menu.bound

    /** The one tag of tag mode as a list of none or one, so it diffs like [boundNames]. */
    private fun boundTags(): List<String> =
        listOfNotNull((entity()?.boundTag ?: menu.boundTag).takeIf { it.isNotEmpty() })

    private fun tagMode(): Boolean = entity()?.tagMode ?: menu.tagMode

    /** What the list shows: the sets of Recipes mode, the tags to pick from, or the
     *  sets of the picked tag. */
    private enum class View { RECIPES, TAG_PICK, TAG_SETS }

    private fun view(): View = when {
        !frameTagMode -> View.RECIPES
        frameBoundTags.isEmpty() -> View.TAG_PICK
        else -> View.TAG_SETS
    }

    /** The rows the list shows in the current view, and how many fit. */
    private fun rowCount(): Int = when (view()) {
        View.RECIPES -> visible.size
        View.TAG_PICK -> tagRows.size
        View.TAG_SETS -> tagSetRows.size
    }
    private fun visibleRowSlots(): Int = if (view() == View.TAG_PICK) VISIBLE_TAG_ROWS else VISIBLE_ROWS

    /** The mode as read once at the start of the frame. */
    private var frameTagMode = false

    private fun syncFromState() {
        if (menu.version != rowsVersion) {
            rowsVersion = menu.version
            rows = menu.sets.map { entry ->
                val names = (entry.set.outputs + entry.set.inputs).map { it.stack.hoverName.string }
                val output = entry.set.outputs.firstOrNull()?.stack?.hoverName?.string ?: entry.set.name
                Row(entry, (names + entry.set.name).joinToString(" ").lowercase(), output.lowercase())
            }
            lastSearch = null
        }
        val bound = boundNames()
        frameBound = bound
        val boundTags = boundTags()
        frameBoundTags = boundTags
        val mode = tagMode()
        frameTagMode = mode
        if (bound != lastBound || boundTags != lastBoundTags || searchText != lastSearch || mode != lastTagMode) {
            if ((mode != lastTagMode && lastTagMode != null) || boundTags != lastBoundTags) scroll = 0
            lastBound = bound
            lastBoundTags = boundTags
            lastSearch = searchText
            lastTagMode = mode
            rebuildVisible(bound)
            rebuildTagRows()
            rebuildTagSetRows(boundTags.firstOrNull())
        }
        // The chip stands where the search box was once a tag is picked.
        searchBox.visible = view() != View.TAG_SETS
        if (!searchBox.visible) unfocusSearchBox()
        val be = entity() ?: return
        inputPicker?.let { if (!it.expanded && it.currentColor != be.inputChannel) it.setColor(be.inputChannel) }
        outputPicker?.let { if (!it.expanded && it.currentColor != be.outputChannel) it.setColor(be.outputChannel) }
    }

    /** Checked rows first, then by output name, so a bank's bound recipes read as one
     *  block at the top and the rest stay findable. */
    private fun rebuildVisible(bound: List<String>) {
        val query = searchText.trim().lowercase()
        val boundSet = bound.toHashSet()
        visible = rows
            // A missing set's row only exists to be unchecked, so it goes once it is.
            .filter { it.entry.set.inputs.isNotEmpty() || it.entry.set.outputs.isNotEmpty() || it.entry.set.name in boundSet }
            // Only what this handler owns and what nothing handles yet. A set another
            // handler or a script has taken would only be a greyed row, and on a network
            // with hundreds of recipes those would bury the ones still to assign.
            .filter { it.entry.set.name in boundSet || it.entry.claimedBy.isEmpty() }
            .filter { query.isEmpty() || it.searchText.contains(query) }
            .sortedWith(compareBy({ it.entry.set.name !in boundSet }, { it.sortKey }, { it.entry.set.name }))
        scroll = scroll.coerceIn(0, maxScroll())
    }

    /** The tags to pick from, by name. Only shown while no tag is picked, so a tag no
     *  set carries any more has nothing to offer and stays out. */
    private fun rebuildTagRows() {
        val query = searchText.trim().lowercase()
        tagRows = menu.tags
            .filter { it.setCount > 0 }
            .filter { query.isEmpty() || it.tag.contains(query) }
            .sortedBy { it.tag }
        scroll = scroll.coerceIn(0, maxScroll())
    }

    /** Every set carrying [tag], the ones this tag runs first, then by output name. */
    private fun rebuildTagSetRows(tag: String?) {
        tagSetRows = if (tag == null) emptyList() else rows
            .filter { it.entry.recipeTag == tag }
            .sortedWith(compareBy({ it.entry.claimedBy.isNotEmpty() }, { it.sortKey }, { it.entry.set.name }))
        scroll = scroll.coerceIn(0, maxScroll())
    }

    private fun maxScroll(): Int = (rowCount() - visibleRowSlots()).coerceAtLeast(0)

    // ---- Render ----

    override fun extractBackground(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        super.extractBackground(graphics, mouseX, mouseY, partialTick)
        pendingTooltipLines.clear()
        syncFromState()
        NineSlice.WINDOW_FRAME.draw(graphics, leftPos, topPos, imageWidth, imageHeight)
        val networkColor = entity()?.networkId?.let {
            damien.nodeworks.network.NetworkSettingsRegistry.getColor(it)
        } ?: 0x888888
        NineSlice.drawTitleBar(graphics, font, title, leftPos, topPos, imageWidth, TOP_BAR_H, networkColor)
        drawCounter(graphics)
        drawModeButton(graphics, mouseX, mouseY)
        when (view()) {
            View.RECIPES -> drawList(graphics, mouseX, mouseY)
            View.TAG_PICK -> drawTagList(graphics, mouseX, mouseY)
            View.TAG_SETS -> {
                drawTagChip(graphics, mouseX, mouseY)
                drawTagSetList(graphics, mouseX, mouseY)
            }
        }
        drawFooter(graphics, mouseX, mouseY)
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick)
        inputPicker?.renderOverlay(graphics, mouseX, mouseY)
        outputPicker?.renderOverlay(graphics, mouseX, mouseY)
        if (pendingTooltipLines.isNotEmpty()) {
            graphics.renderComponentTooltip(font, pendingTooltipLines, pendingTooltipX, pendingTooltipY)
        }
    }

    private fun drawCounter(graphics: GuiGraphicsExtractor) {
        // Tags mode holds one tag, a count of it would say nothing.
        if (frameTagMode) return
        val cap = menu.maxSets
        val used = frameBound.size
        val text = "$used/$cap"
        val x = leftPos + IMAGE_W - OUTER_PAD - font.width(text)
        val y = topPos + SEARCH_Y + (SEARCH_H - font.lineHeight) / 2 + 1
        graphics.drawString(font, text, x, y, if (used >= cap) ORANGE else WHITE)
    }

    private fun modeButtonBounds(): IntArray = intArrayOf(leftPos + MODE_X, topPos + SEARCH_Y, MODE_W, SEARCH_H)

    private fun drawModeButton(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int) {
        val (bx, by, bw, bh) = modeButtonBounds().toList()
        val hover = mouseX in bx until bx + bw && mouseY in by until by + bh
        (if (hover) NineSlice.BUTTON_HOVER else NineSlice.BUTTON).draw(graphics, bx, by, bw, bh)
        val label = if (frameTagMode) "Tags" else "Recipes"
        graphics.drawString(font, label, bx + (bw - font.width(label)) / 2, by + (bh - font.lineHeight) / 2 + 1, WHITE)
        if (hover) queueTooltip(
            mouseX, mouseY,
            if (frameTagMode) "Mode: Tags" else "Mode: Recipes",
            if (frameTagMode) "Handles every set carrying the picked tag" else "Handles each checked set",
            "Click to switch, each mode keeps its own choice",
        )
    }

    private fun listInterior(): IntArray {
        val x = leftPos + OUTER_PAD + PANEL_INNER_PAD
        val y = topPos + LIST_Y + PANEL_INNER_PAD
        val w = LIST_W - PANEL_INNER_PAD * 2 - SCROLL_BAR_W - SCROLL_BAR_GAP
        return intArrayOf(x, y, w, VISIBLE_ROWS * ROW_H)
    }

    private fun drawList(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int) {
        val panelX = leftPos + OUTER_PAD
        val panelY = topPos + LIST_Y
        NineSlice.PANEL_INSET.draw(graphics, panelX, panelY, LIST_W, LIST_H)
        val (interiorX, interiorY, interiorW, _) = listInterior().toList()

        val bound = frameBound.toHashSet()
        val cap = menu.maxSets
        val full = bound.size >= cap

        for (visibleIdx in 0 until VISIBLE_ROWS) {
            val rowY = interiorY + visibleIdx * ROW_H
            drawRowBackground(graphics, interiorX, rowY, interiorW, visibleIdx, VISIBLE_ROWS, ROW_H)
            val idx = scroll + visibleIdx
            if (idx >= visible.size) continue
            val row = visible[idx]
            val name = row.entry.set.name
            val checked = name in bound
            val reason = when {
                row.entry.claimedBy.isNotEmpty() -> "Handled by ${row.entry.claimedBy}"
                !checked && full -> "Limit reached, $cap of $cap bound"
                else -> null
            }
            val rowBottom = rowY + ROW_H - SEPARATOR_OVERLAP
            val missing = drawSetRow(graphics, row, interiorX, rowY, checked)

            val hover = mouseX in interiorX until interiorX + interiorW && mouseY in rowY until rowBottom
            if (reason != null) {
                graphics.fill(interiorX, rowY, interiorX + interiorW, rowBottom, DISABLED_OVERLAY)
                if (hover) queueTooltip(mouseX, mouseY, reason)
            } else if (hover) {
                graphics.fill(interiorX, rowY, interiorX + interiorW, rowBottom, HOVER_OVERLAY)
                queueTooltip(
                    mouseX, mouseY,
                    when {
                        missing -> "No longer on the network, uncheck to drop it"
                        checked -> "Click to stop handling"
                        else -> "Click to handle"
                    },
                )
            }
        }

        if (visible.isEmpty()) {
            drawEmptyNote(graphics, if (rows.isEmpty()) "No Processing Sets." else "No matches.", VISIBLE_ROWS * ROW_H)
        }

        drawScrollbar(graphics, mouseX, mouseY)
    }

    private fun drawRowBackground(
        graphics: GuiGraphicsExtractor, x: Int, rowY: Int, w: Int, visibleIdx: Int, slots: Int, rowH: Int,
    ) {
        (if (visibleIdx % 2 == 0) NineSlice.ROW_HIGHLIGHT else NineSlice.ROW).draw(graphics, x, rowY, w, rowH)
        if (visibleIdx < slots - 1) NineSlice.SEPARATOR.draw(graphics, x, rowY + rowH - 2, w, 3)
    }

    /** A set row's checkbox and recipe strip, as both set lists draw it. Returns
     *  whether the set has left the network, drawn as a note in place of the strip. */
    private fun drawSetRow(graphics: GuiGraphicsExtractor, row: Row, interiorX: Int, rowY: Int, checked: Boolean): Boolean {
        val boxX = interiorX + CHECK_PAD
        val boxY = rowY + (ROW_H - SEPARATOR_OVERLAP - CHECK_SIZE) / 2
        NineSlice.SLOT.draw(graphics, boxX, boxY, CHECK_SIZE, CHECK_SIZE)
        if (checked) Icons.CHECKMARK.draw(graphics, boxX + 1, boxY + 1, CHECK_SIZE - 2)

        val gridX = boxX + CHECK_SIZE + 4
        val textY = rowY + (ROW_H - SEPARATOR_OVERLAP - font.lineHeight) / 2 + 1
        val missing = row.entry.set.inputs.isEmpty() && row.entry.set.outputs.isEmpty()
        if (missing) {
            graphics.drawString(font, "Recipe missing", gridX + 2, textY, MISSING_RED)
        } else {
            RecipeGridRenderer.drawHorizontal(
                graphics, font, gridX, rowY, RecipeGridRenderer.HORIZONTAL_W, ROW_H - SEPARATOR_OVERLAP, row.entry.set,
            )
        }
        return missing
    }

    /** Darkens the list and centres [text] on it, for a list with nothing to show. */
    private fun drawEmptyNote(graphics: GuiGraphicsExtractor, text: String, rowsH: Int) {
        val (interiorX, interiorY, interiorW, _) = listInterior().toList()
        val bottom = interiorY + rowsH - SEPARATOR_OVERLAP + 2
        graphics.fill(interiorX, interiorY, interiorX + interiorW + 1, bottom, 0x80000000.toInt())
        graphics.drawString(
            font, text,
            interiorX + (interiorW - font.width(text)) / 2,
            interiorY + (bottom - interiorY - font.lineHeight) / 2,
            WHITE,
        )
    }

    /** The chip naming the picked tag, where the search box and counter sit in the other views. */
    private fun tagChipBounds(): IntArray =
        intArrayOf(leftPos + SEARCH_X, topPos + SEARCH_Y, SEARCH_W, SEARCH_H)

    private fun drawTagChip(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int) {
        val tag = frameBoundTags.firstOrNull() ?: return
        val (cx, cy, cw, ch) = tagChipBounds().toList()
        val hover = mouseX in cx until cx + cw && mouseY in cy until cy + ch
        (if (hover) NineSlice.BUTTON_HOVER else NineSlice.BUTTON).draw(graphics, cx, cy, cw, ch)
        val xSize = 8
        Icons.X.draw(graphics, cx + cw - 3 - xSize, cy + (ch - xSize) / 2, xSize)
        val textY = cy + (ch - font.lineHeight) / 2 + 1
        val label = "Tag: "
        graphics.drawString(font, label, cx + 4, textY, LABEL_GRAY)
        val nameX = cx + 4 + font.width(label)
        graphics.drawString(font, font.plainSubstrByWidth(tag, cx + cw - 5 - xSize - nameX), nameX, textY, WHITE)
        if (hover) queueTooltip(mouseX, mouseY, tag, "Click to drop this tag and pick another")
    }

    /** The sets the picked tag hands to this Handler, drawn as the Recipes list draws
     *  them. Nothing here is clickable, the tag decides which sets belong. */
    private fun drawTagSetList(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int) {
        NineSlice.PANEL_INSET.draw(graphics, leftPos + OUTER_PAD, topPos + LIST_Y, LIST_W, LIST_H)
        val (interiorX, interiorY, interiorW, _) = listInterior().toList()
        val tag = frameBoundTags.firstOrNull() ?: return
        for (visibleIdx in 0 until VISIBLE_ROWS) {
            val rowY = interiorY + visibleIdx * ROW_H
            drawRowBackground(graphics, interiorX, rowY, interiorW, visibleIdx, VISIBLE_ROWS, ROW_H)
            val idx = scroll + visibleIdx
            if (idx >= tagSetRows.size) continue
            val row = tagSetRows[idx]
            val claimedBy = row.entry.claimedBy
            val handled = claimedBy.isEmpty()
            drawSetRow(graphics, row, interiorX, rowY, handled)
            val rowBottom = rowY + ROW_H - SEPARATOR_OVERLAP
            val hover = mouseX in interiorX until interiorX + interiorW && mouseY in rowY until rowBottom
            if (!handled) {
                graphics.fill(interiorX, rowY, interiorX + interiorW, rowBottom, DISABLED_OVERLAY)
                if (hover) queueTooltip(mouseX, mouseY, "Handled by $claimedBy", "It was picked on its own, so the tag does not run it")
            } else if (hover) {
                graphics.fill(interiorX, rowY, interiorX + interiorW, rowBottom, HOVER_OVERLAY)
                queueTooltip(mouseX, mouseY, "Handled through the tag $tag")
            }
        }
        if (tagSetRows.isEmpty()) drawEmptyNote(graphics, "No set carries this tag.", VISIBLE_ROWS * ROW_H)
        drawScrollbar(graphics, mouseX, mouseY)
    }

    private fun drawTagList(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int) {
        val panelX = leftPos + OUTER_PAD
        val panelY = topPos + LIST_Y
        NineSlice.PANEL_INSET.draw(graphics, panelX, panelY, LIST_W, LIST_H)
        val (interiorX, interiorY, interiorW, _) = listInterior().toList()

        for (visibleIdx in 0 until VISIBLE_TAG_ROWS) {
            val rowY = interiorY + visibleIdx * TAG_ROW_H
            drawRowBackground(graphics, interiorX, rowY, interiorW, visibleIdx, VISIBLE_TAG_ROWS, TAG_ROW_H)
            val idx = scroll + visibleIdx
            if (idx >= tagRows.size) continue
            val row = tagRows[idx]
            val reason = if (row.claimedBy.isNotEmpty()) "Handled by ${row.claimedBy}" else null
            val rowBottom = rowY + TAG_ROW_H - SEPARATOR_OVERLAP
            val innerH = TAG_ROW_H - SEPARATOR_OVERLAP

            // Right side: the count, and before it a few of the sets' outputs.
            val textY = rowY + (innerH - font.lineHeight) / 2 + 1
            val countText = if (row.setCount == 0) "none" else "${row.setCount}"
            val countX = interiorX + interiorW - 3 - font.width(countText)
            graphics.drawString(font, countText, countX, textY, if (row.setCount == 0) MISSING_RED else LABEL_GRAY)
            val icons = row.icons.take(TAG_ICONS_SHOWN)
            var iconX = countX - 2 - icons.size * 16
            val iconsStart = iconX
            for (icon in icons) {
                graphics.renderItem(icon, iconX, rowY + (innerH - 16) / 2)
                iconX += 16
            }

            val nameX = interiorX + 5
            val nameW = iconsStart - 4 - nameX
            graphics.drawString(font, font.plainSubstrByWidth(row.tag, nameW), nameX, textY, WHITE)

            val hover = mouseX in interiorX until interiorX + interiorW && mouseY in rowY until rowBottom
            if (reason != null) {
                graphics.fill(interiorX, rowY, interiorX + interiorW, rowBottom, DISABLED_OVERLAY)
                if (hover) queueTooltip(mouseX, mouseY, row.tag, reason)
            } else if (hover) {
                graphics.fill(interiorX, rowY, interiorX + interiorW, rowBottom, HOVER_OVERLAY)
                val sets = when (row.setCount) {
                    0 -> "No set carries this tag any more"
                    1 -> "1 Processing Set"
                    else -> "${row.setCount} Processing Sets"
                }
                queueTooltip(mouseX, mouseY, row.tag, sets, "Click to handle every set with this tag")
            }
        }

        if (tagRows.isEmpty()) {
            drawEmptyNote(graphics, if (menu.tags.isEmpty()) "No tagged Processing Sets." else "No matches.", VISIBLE_TAG_ROWS * TAG_ROW_H)
        }
        drawScrollbar(graphics, mouseX, mouseY)
    }

    private fun drawScrollbar(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int) {
        val (sbX, sbY, sbW, trackH) = scrollbarTrack().toList()
        NineSlice.SCROLLBAR_TRACK.draw(graphics, sbX, sbY, sbW, trackH)
        if (rowCount() > visibleRowSlots()) {
            val thumbH = thumbHeight()
            val thumbY = sbY + (trackH - thumbH) * scroll / maxScroll().coerceAtLeast(1)
            val hovered = draggingScrollbar || (mouseX in sbX until sbX + sbW && mouseY in sbY until sbY + trackH)
            (if (hovered) NineSlice.SCROLLBAR_THUMB_HOVER else NineSlice.SCROLLBAR_THUMB).draw(graphics, sbX, thumbY, sbW, thumbH)
        }
    }

    private fun scrollbarTrack(): IntArray = intArrayOf(
        leftPos + OUTER_PAD + LIST_W - PANEL_INNER_PAD - SCROLL_BAR_W,
        topPos + LIST_Y + PANEL_INNER_PAD,
        SCROLL_BAR_W,
        LIST_H - PANEL_INNER_PAD * 2,
    )

    private fun thumbHeight(): Int {
        val trackH = LIST_H - PANEL_INNER_PAD * 2
        return maxOf(12, trackH * visibleRowSlots() / rowCount().coerceAtLeast(1))
    }

    /** Puts the thumb's centre at [mouseY], for a click on the track or a drag. */
    private fun scrollToThumbCentre(mouseY: Int) {
        val max = maxScroll()
        if (max <= 0) return
        val (_, sbY, _, trackH) = scrollbarTrack().toList()
        val range = trackH - thumbHeight()
        if (range <= 0) return
        val rel = (mouseY - sbY - thumbHeight() / 2).toFloat() / range
        scroll = (rel * max).toInt().coerceIn(0, max)
    }

    /** Drops the search field's focus. The screen-level tracker is cleared too when it
     *  points here, or vanilla's same-target check would leave the field unclickable. */
    private fun unfocusSearchBox() {
        if (!searchBox.isFocused) return
        if (focused === searchBox) setFocused(null) else searchBox.isFocused = false
    }

    private fun drawFooter(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int) {
        graphics.drawString(font, "In", leftPos + OUTER_PAD, rowTextY(TOP_ROW_Y), LABEL_GRAY)
        graphics.drawString(font, "Out", leftPos + OUTER_PAD, rowTextY(BOTTOM_ROW_Y), LABEL_GRAY)

        // Parallel above Distributed, each label right-aligned before its toggle (the
        // Processing Set editor's control).
        val be = entity()
        drawToggle(
            graphics, mouseX, mouseY, parallelToggleBounds(), "Parallel", be?.parallel == true,
            "Several recipes may run through this handler at once",
            "One recipe at a time, other crafts wait or run elsewhere",
        )
        drawToggle(
            graphics, mouseX, mouseY, distributedToggleBounds(), "Distributed", be?.distributed != false,
            "A craft's batches are shared out over the machines",
            "A craft fills one machine before the next, an idle machine first",
        )

        val (hx, hy, hw, hh) = helpButtonBounds().toList()
        val helpHover = mouseX in hx until hx + hw && mouseY in hy until hy + hh
        (if (helpHover) NineSlice.BUTTON_HOVER else NineSlice.BUTTON).draw(graphics, hx, hy, hw, hh)
        Icons.QUESTION_9.drawTopLeft(graphics, hx + (hw - 9) / 2, hy + (hh - 9) / 2, 9, 9)
        if (helpHover) queueTooltip(mouseX, mouseY, "Open guidebook")
    }

    private fun drawToggle(
        graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, bounds: IntArray,
        label: String, on: Boolean, onTip: String, offTip: String,
    ) {
        val (tx, ty, tw, th) = bounds.toList()
        graphics.drawString(font, label, tx - LABEL_GAP - font.width(label), ty + (th - font.lineHeight) / 2 + 1, LABEL_GRAY)
        (if (on) NineSlice.TOGGLE_ACTIVE else NineSlice.TOGGLE_INACTIVE).draw(graphics, tx, ty, tw, th)
        if (mouseX in tx until tx + tw && mouseY in ty until ty + th) queueTooltip(mouseX, mouseY, if (on) onTip else offTip)
    }

    private fun rowTextY(rowY: Int): Int = topPos + rowY + (TOGGLE_H - font.lineHeight) / 2 + 1

    /** At the right edge, centred on the bottom row like the Out swatch and Distributed toggle. */
    private fun helpButtonBounds(): IntArray {
        val x = leftPos + IMAGE_W - OUTER_PAD - BUTTON_SIZE
        val y = topPos + BOTTOM_ROW_Y + (TOGGLE_H - BUTTON_SIZE) / 2
        return intArrayOf(x, y, BUTTON_SIZE, BUTTON_SIZE)
    }

    /** The toggles stack in one column that ends just before the help button. */
    private fun toggleX(): Int = leftPos + IMAGE_W - OUTER_PAD - BUTTON_SIZE - LABEL_GAP - TOGGLE_W

    private fun parallelToggleBounds(): IntArray = intArrayOf(toggleX(), topPos + TOP_ROW_Y, TOGGLE_W, TOGGLE_H)

    private fun distributedToggleBounds(): IntArray = intArrayOf(toggleX(), topPos + BOTTOM_ROW_Y, TOGGLE_W, TOGGLE_H)

    // ---- Input ----

    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean {
        for (picker in listOfNotNull(inputPicker, outputPicker)) {
            if (picker.expanded && picker.handleOverlayClick(event.mouseX, event.mouseY)) return true
        }
        val mx = event.mouseX.toInt()
        val my = event.mouseY.toInt()

        // A click anywhere but the search box gives the keyboard back to the screen.
        val overSearch = searchBox.visible && mx in searchBox.x until searchBox.x + searchBox.width &&
            my in searchBox.y until searchBox.y + searchBox.height
        if (!overSearch) unfocusSearchBox()
        // Right click on the search box clears it.
        if (overSearch && event.buttonNum == 1) {
            searchBox.value = ""
            searchText = ""
            return true
        }

        val (mbx, mby, mbw, mbh) = modeButtonBounds().toList()
        if (mx in mbx until mbx + mbw && my in mby until mby + mbh) {
            playClickSound()
            PlatformServices.clientNetworking.sendToServer(MultiProcessingHandlerSetModePayload(menu.devicePos, !tagMode()))
            return true
        }

        if (view() == View.TAG_SETS) {
            val (cx, cy, cw, ch) = tagChipBounds().toList()
            val tag = frameBoundTags.firstOrNull()
            if (tag != null && mx in cx until cx + cw && my in cy until cy + ch) {
                playClickSound()
                PlatformServices.clientNetworking.sendToServer(MultiProcessingHandlerToggleTagPayload(menu.devicePos, tag, false))
                return true
            }
        }

        val (sbX, sbY, sbW, sbH) = scrollbarTrack().toList()
        if (mx in sbX until sbX + sbW && my in sbY until sbY + sbH) {
            if (rowCount() > visibleRowSlots()) {
                scrollToThumbCentre(my)
                draggingScrollbar = true
            }
            return true
        }

        val (interiorX, interiorY, interiorW, interiorH) = listInterior().toList()
        val overList = mx in interiorX until interiorX + interiorW && my in interiorY until interiorY + interiorH
        if (overList && view() == View.TAG_SETS) return true
        if (overList && view() == View.TAG_PICK) {
            val idx = scroll + (my - interiorY) / TAG_ROW_H
            if (idx < tagRows.size) {
                val row = tagRows[idx]
                if (row.claimedBy.isEmpty() && row.setCount > 0) {
                    playClickSound()
                    PlatformServices.clientNetworking.sendToServer(
                        MultiProcessingHandlerToggleTagPayload(menu.devicePos, row.tag, true)
                    )
                }
            }
            return true
        }
        if (mx in interiorX until interiorX + interiorW && my in interiorY until interiorY + interiorH) {
            val idx = scroll + (my - interiorY) / ROW_H
            if (idx < visible.size) {
                val row = visible[idx]
                val name = row.entry.set.name
                val bound = boundNames()
                val checked = name in bound
                val blocked = row.entry.claimedBy.isNotEmpty() || (!checked && bound.size >= menu.maxSets)
                if (!blocked) {
                    playClickSound()
                    PlatformServices.clientNetworking.sendToServer(
                        MultiProcessingHandlerTogglePayload(menu.devicePos, name, !checked)
                    )
                }
            }
            return true
        }

        val (tx, ty, tw, th) = parallelToggleBounds().toList()
        if (mx in tx until tx + tw && my in ty until ty + th) {
            playClickSound()
            val enabled = entity()?.parallel != true
            PlatformServices.clientNetworking.sendToServer(MultiProcessingHandlerSetParallelPayload(menu.devicePos, enabled))
            return true
        }
        val (dx, dy, dw, dh) = distributedToggleBounds().toList()
        if (mx in dx until dx + dw && my in dy until dy + dh) {
            playClickSound()
            val enabled = entity()?.distributed == false
            PlatformServices.clientNetworking.sendToServer(MultiProcessingHandlerSetDistributedPayload(menu.devicePos, enabled))
            return true
        }
        val (hx, hy, hw, hh) = helpButtonBounds().toList()
        if (mx in hx until hx + hw && my in hy until hy + hh) {
            playClickSound()
            PlatformServices.guidebook.open(GUIDE_REF)
            return true
        }
        return super.mouseClicked(event, doubleClick)
    }

    override fun mouseDragged(event: MouseButtonEvent, dragX: Double, dragY: Double): Boolean {
        if (draggingScrollbar) {
            scrollToThumbCentre(event.mouseY.toInt())
            return true
        }
        return super.mouseDragged(event, dragX, dragY)
    }

    override fun mouseReleased(event: MouseButtonEvent): Boolean {
        draggingScrollbar = false
        return super.mouseReleased(event)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        val panelX = leftPos + OUTER_PAD
        val panelY = topPos + LIST_Y
        if (mouseX.toInt() in panelX..(panelX + LIST_W) && mouseY.toInt() in panelY..(panelY + LIST_H)) {
            scroll = (scroll - scrollY.toInt()).coerceIn(0, maxScroll())
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        if (event.keyCode == 256) return super.keyPressed(event)
        if (searchBox.isFocused) {
            if (event.keyCode == 257 || event.keyCode == 335) {
                if (focused === searchBox) setFocused(null) else searchBox.isFocused = false
                return true
            }
            searchBox.keyPressed(event)
            return true
        }
        return super.keyPressed(event)
    }

    private fun playClickSound() {
        Minecraft.getInstance().soundManager.play(
            SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0f)
        )
    }
}
