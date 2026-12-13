package damien.nodeworks.integration.jei

import damien.nodeworks.network.SetInstructionGridPayload
import damien.nodeworks.network.SetProcessingApiDataPayload
import damien.nodeworks.network.SetProcessingApiSlotPayload
import damien.nodeworks.network.SetProcessingApiSlotTagPayload
import damien.nodeworks.platform.PlatformServices
import damien.nodeworks.registry.ModScreenHandlers
import damien.nodeworks.screen.InstructionSetScreenHandler
import damien.nodeworks.screen.ProcessingSetScreen
import damien.nodeworks.screen.ProcessingSetScreenHandler
import damien.nodeworks.screen.BreakerScreen
import damien.nodeworks.screen.ExportChestScreen
import damien.nodeworks.screen.PlacerScreen
import damien.nodeworks.screen.StorageCardScreen
import damien.nodeworks.screen.TransferCardScreen
import damien.nodeworks.screen.UserScreen
import mezz.jei.api.IModPlugin
import mezz.jei.api.JeiPlugin
import mezz.jei.api.constants.RecipeTypes
import mezz.jei.api.gui.builder.ITooltipBuilder
import mezz.jei.api.gui.handlers.IGhostIngredientHandler
import mezz.jei.api.gui.ingredient.IRecipeSlotView
import mezz.jei.api.gui.ingredient.IRecipeSlotsView
import mezz.jei.api.ingredients.ITypedIngredient
import mezz.jei.api.recipe.RecipeIngredientRole
import mezz.jei.api.recipe.transfer.IRecipeTransferError
import mezz.jei.api.recipe.transfer.IRecipeTransferHandler
import mezz.jei.api.ingredients.subtypes.ISubtypeInterpreter
import mezz.jei.api.recipe.transfer.IUniversalRecipeTransferHandler
import mezz.jei.api.recipe.types.IRecipeType
import mezz.jei.api.registration.IGuiHandlerRegistration
import mezz.jei.api.registration.IRecipeCatalystRegistration
import mezz.jei.api.registration.IRecipeCategoryRegistration
import mezz.jei.api.registration.IRecipeRegistration
import mezz.jei.api.registration.IRecipeTransferRegistration
import mezz.jei.api.registration.ISubtypeRegistration
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.network.chat.Component
import net.minecraft.client.renderer.Rect2i
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.crafting.CraftingRecipe
import net.minecraft.world.item.crafting.RecipeHolder
import java.util.Optional

/**
 * JEI 29.5 plugin. Three transfer handlers (Instruction Set, Processing Set,
 * Inventory Terminal), one ghost-ingredient handler on the Processing Set GUI,
 * and the Milky Soul Ball "Soul Sand Infusion" recipe category.
 *
 * 26.1 / JEI 29.5 API shifts vs the pre-migration 19.21 plugin:
 *   - `RecipeType<RecipeHolder<CraftingRecipe>>` → `IRecipeType<RecipeHolder<
 *     CraftingRecipe>>`. `RecipeTypes.CRAFTING` changed from `RecipeType<...>`
 *     to `IRecipeHolderType<CraftingRecipe>` (which extends `IRecipeType<
 *     RecipeHolder<CraftingRecipe>>`), so it's assignment-compatible.
 *   - `IGhostIngredientHandler.getTargetsTyped<I>` is unbounded in Java but
 *     Kotlin treats the generic as `I : Any` (it can't accept nullable
 *     ingredients). The bound is explicit on our override.
 */
@JeiPlugin
class NodeworksJeiPlugin : IModPlugin {

    override fun getPluginUid(): Identifier =
        Identifier.fromNamespaceAndPath("nodeworks", "jei_plugin")

    override fun registerItemSubtypes(registration: ISubtypeRegistration) {
        // Cards / sets write CUSTOM_DATA when their settings GUI closes (channel
        // colour, storage priority, recipe contents, etc.). JEI 29.5 treats any
        // components-modified ItemStack as a distinct "subtype" by default,
        // which makes the modified stack an unknown ingredient and drops the
        // JEI mod-name tooltip line. Returning null from the interpreter tells
        // JEI all variants of these items collapse to the same base ingredient,
        // which keeps the "Nodeworks" mod tag on the tooltip after a GUI cycle.
        val collapseSubtypes = ISubtypeInterpreter<ItemStack> { _, _ -> null }
        val items = listOf(
            damien.nodeworks.registry.ModItems.IO_CARD,
            damien.nodeworks.registry.ModItems.STORAGE_CARD,
            damien.nodeworks.registry.ModItems.REDSTONE_CARD,
            damien.nodeworks.registry.ModItems.OBSERVER_CARD,
            damien.nodeworks.registry.ModItems.INSTRUCTION_SET,
            damien.nodeworks.registry.ModItems.PROCESSING_SET,
        )
        for (item in items) {
            registration.registerSubtypeInterpreter(item, collapseSubtypes)
        }
    }

    override fun registerRecipeTransferHandlers(registration: IRecipeTransferRegistration) {
        registration.addRecipeTransferHandler(InstructionSetTransferHandler(), RecipeTypes.CRAFTING)
        // Universal handler so the Processing Set's [+] works for any recipe category
        //  (crafting / smelting / blasting / modded). We read the input/output roles
        //  via IRecipeSlotsView instead of pattern-matching on a concrete recipe class.
        registration.addUniversalRecipeTransferHandler(ProcessingSetTransferHandler())
        registration.addRecipeTransferHandler(InventoryTerminalTransferHandler(), RecipeTypes.CRAFTING)
        // Every other recipe type: [+] requests the output from the network's autocrafting.
        registration.addUniversalRecipeTransferHandler(InventoryTerminalCraftOutputHandler(registration.transferHelper))
    }

    override fun registerGuiHandlers(registration: IGuiHandlerRegistration) {
        registration.addGhostIngredientHandler(
            ProcessingSetScreen::class.java,
            ProcessingSetGhostHandler()
        )
        registration.addGhostIngredientHandler(
            StorageCardScreen::class.java,
            StorageCardGhostHandler()
        )
        registration.addGhostIngredientHandler(
            TransferCardScreen::class.java,
            TransferCardGhostHandler()
        )
        registration.addGhostIngredientHandler(
            ExportChestScreen::class.java,
            ExportChestGhostHandler()
        )
        registration.addGhostIngredientHandler(
            UserScreen::class.java,
            UserGhostHandler()
        )
        registration.addGhostIngredientHandler(
            BreakerScreen::class.java,
            BreakerGhostHandler()
        )
        registration.addGhostIngredientHandler(
            PlacerScreen::class.java,
            PlacerGhostHandler()
        )
        registration.addGhostIngredientHandler(
            damien.nodeworks.screen.TerminalScreen::class.java,
            TerminalScriptEditorGhostHandler()
        )
        registration.addGhostIngredientHandler(
            damien.nodeworks.screen.StorageMeterScreen::class.java,
            StorageMeterGhostHandler()
        )
        registration.addGhostIngredientHandler(
            damien.nodeworks.screen.CraftRequesterScreen::class.java,
            CraftRequesterGhostHandler()
        )
    }

    override fun registerCategories(registration: IRecipeCategoryRegistration) {
        registration.addRecipeCategories(
            MilkySoulBallRecipeCategory(registration.jeiHelpers.guiHelper)
        )
    }

    override fun registerRecipes(registration: IRecipeRegistration) {
        // Read the Soul Sand Infusion recipe set from our client-side cache.
        // Vanilla 26.1 doesn't sync the full recipe list to clients, see
        // `SoulSandInfusionClientCache` and the `RecipesReceivedEvent` hook
        // in `NeoForgeClientSetup` for how the cache stays current. The cache
        // is populated BEFORE JEI's reload callback runs (HIGHEST priority on
        // our listener), so by the time this method executes it has whatever
        // recipes the server just synced, including any data-pack additions
        // without code changes.
        val recipes = damien.nodeworks.recipe.SoulSandInfusionClientCache.recipes()
            .map { holder ->
                val recipe = holder.value()
                MilkySoulBallRecipe(recipe.heldIngredient, recipe.result.create())
            }
        registration.addRecipes(MilkySoulBallRecipeCategory.RECIPE_TYPE, recipes)
    }

    override fun registerRecipeCatalysts(registration: IRecipeCatalystRegistration) {
        registration.addRecipeCatalyst(ItemStack(Items.MILK_BUCKET), MilkySoulBallRecipeCategory.RECIPE_TYPE)
        registration.addRecipeCatalyst(ItemStack(Items.SOUL_SAND), MilkySoulBallRecipeCategory.RECIPE_TYPE)
    }

    override fun onRuntimeAvailable(runtime: mezz.jei.api.runtime.IJeiRuntime) {
        // Wire the search-bar bridge so the Inventory Terminal can mirror its
        // search box against JEI's filter text when the player has the sync
        // toggle on. Bridge stays installed for the lifetime of this runtime,
        // [onRuntimeUnavailable] clears it on resource reload / disconnect.
        val filter = runtime.ingredientFilter
        JeiSearchBridge.getter = { filter.filterText.orEmpty() }
        JeiSearchBridge.setter = { text -> filter.setFilterText(text) }
    }

    override fun onRuntimeUnavailable() {
        JeiSearchBridge.getter = null
        JeiSearchBridge.setter = null
    }
}

// ── Inventory Terminal: crafting-recipe transfer (+) ──

class InventoryTerminalTransferHandler :
    IRecipeTransferHandler<damien.nodeworks.screen.InventoryTerminalMenu, RecipeHolder<CraftingRecipe>> {

    override fun getContainerClass(): Class<out damien.nodeworks.screen.InventoryTerminalMenu> =
        damien.nodeworks.screen.InventoryTerminalMenu::class.java

    override fun getMenuType(): Optional<MenuType<damien.nodeworks.screen.InventoryTerminalMenu>> =
        Optional.of(ModScreenHandlers.INVENTORY_TERMINAL)

    override fun getRecipeType(): IRecipeType<RecipeHolder<CraftingRecipe>> = RecipeTypes.CRAFTING

    override fun transferRecipe(
        container: damien.nodeworks.screen.InventoryTerminalMenu,
        recipe: RecipeHolder<CraftingRecipe>,
        recipeSlots: IRecipeSlotsView,
        player: Player,
        maxTransfer: Boolean,
        doTransfer: Boolean
    ): IRecipeTransferError? {
        val inputSlots = recipeSlots.getSlotViews(RecipeIngredientRole.INPUT)
        val probe = probeInputs(container, player, inputSlots)
        // Ctrl+click on [+] also asks the network to autocraft whatever is missing but
        // craftable, same as AE2 and Refined Storage. Plain click only fills the grid.
        val craftMissing = probe.craftable.isNotEmpty() && damien.nodeworks.compat.hasControlDownCompat()
        if (doTransfer) {
            // (kinda grabbed from AE2, thank you for having this, don't kill me :pray:)
            // Ship the recipe id and per-slot displayed-stack
            // fallback. Server re-resolves the recipe to get the full
            // tag-expanded `Ingredient` list, so we don't enumerate every
            // accepted item over the wire. RecipeHolder.id is a
            // `ResourceKey<Recipe<?>>` in 26.1, the server rebuilds the key
            // from the flattened identifier.
            val fallback = (0 until 9).map { idx ->
                val slot = inputSlots.getOrNull(idx) ?: return@map ""
                val displayed = slot.displayedIngredient.orElse(null)?.ingredient as? ItemStack
                if (displayed == null || displayed.isEmpty) "" else
                    BuiltInRegistries.ITEM.getKey(displayed.item)?.toString().orEmpty()
            }
            PlatformServices.clientNetworking.sendToServer(
                damien.nodeworks.network.InvTerminalCraftGridPayload(
                    container.containerId,
                    recipe.id.identifier(),
                    fallback,
                )
            )
            if (craftMissing) requestMissingCrafts(container, probe.craftable)
        }

        // Probe missing on every call so the [+] button gets the cosmetic
        // highlight on hover. Returning a COSMETIC error keeps the button
        // clickable, the player can still queue a partial transfer.
        if (probe.missing.isEmpty() && probe.craftable.isEmpty()) return null
        return MissingIngredientsError(probe.missing, probe.craftable.map { it.slot }, craftMissing)
    }

    /** A recipe input nothing in stock covers, but the network can autocraft. */
    private class CraftableSlot(val slot: IRecipeSlotView, val entry: damien.nodeworks.screen.InventoryRepo.RepoEntry, val count: Int)

    private class Probe(val missing: List<IRecipeSlotView>, val craftable: List<CraftableSlot>)

    /** Opens the terminal's craft dialogue for each missing craftable input, one item per
     *  dialogue, prefilled with how many the recipe still needs. */
    private fun requestMissingCrafts(
        menu: damien.nodeworks.screen.InventoryTerminalMenu,
        craftable: List<CraftableSlot>,
    ) {
        val screen = damien.nodeworks.screen.InventoryTerminalScreen.activeScreen ?: return
        if (screen.menu !== menu) return
        val requests = LinkedHashMap<VariantKey, damien.nodeworks.screen.InventoryTerminalScreen.CraftRequest>()
        for (c in craftable) {
            val info = c.entry.info
            val key = VariantKey(info.itemId, info.componentsPatch)
            val prev = requests[key]
            requests[key] = prev?.copy(count = prev.count + c.count)
                ?: damien.nodeworks.screen.InventoryTerminalScreen.CraftRequest(info.itemId, info.name, info.componentsPatch, c.count)
        }
        screen.requestCrafts(requests.values.toList())
    }

    /**
     * For each recipe input slot, decide whether any of its accepted items can be sourced
     * from the player's inventory, the crafting grid the [+] would overwrite, the
     * network, or a finished craft held in the pinned row. Greedy first-fit with running
     * availability so one stack does not satisfy several slots. A slot nothing covers is
     * craftable when the network can autocraft one of its accepted items, else missing.
     *
     * Stock is tallied per item id and component variant. A slot that shows a plain item
     * is a plain ingredient and any variant of that item serves it, as the server fill
     * takes plain copies first and any variant after. A slot that shows a specific
     * variant is only served by that variant.
     */
    private fun probeInputs(
        menu: damien.nodeworks.screen.InventoryTerminalMenu,
        player: Player,
        inputSlots: List<IRecipeSlotView>,
    ): Probe {
        if (inputSlots.isEmpty()) return Probe(emptyList(), emptyList())

        val available = HashMap<VariantKey, Long>()
        fun add(itemId: String, patch: net.minecraft.core.component.DataComponentPatch, count: Long) {
            if (count > 0) available.merge(VariantKey(itemId, patch), count, Long::plus)
        }
        fun add(stack: ItemStack) {
            if (stack.isEmpty) return
            val id = BuiltInRegistries.ITEM.getKey(stack.item)?.toString() ?: return
            add(id, stack.componentsPatch, stack.count.toLong())
        }
        for (i in 0 until player.inventory.containerSize) add(player.inventory.getItem(i))
        for (i in 0 until 9) add(menu.craftingContainer.getItem(i))
        // Only query the repo for ids the recipe mentions, so a huge network does not pay
        // for every stored item id every probe.
        val screen = damien.nodeworks.screen.InventoryTerminalScreen.activeScreen?.takeIf { it.menu === menu }
        if (screen != null) {
            // The grid entries arrive with the craft queue's reserved counts taken out, so
            // items a finished craft holds in the pinned row only show up here. The fill
            // on the server takes from storage directly, so they are usable.
            for (queued in screen.craftQueue) add(queued.itemId, queued.componentsPatch, queued.availableCount.toLong())
            val sampled = HashSet<String>()
            for (slot in inputSlots) {
                slot.getItemStacks().forEach { stack ->
                    val id = BuiltInRegistries.ITEM.getKey(stack.item)?.toString() ?: return@forEach
                    if (sampled.add(id)) screen.repo.forEachVariant(id) { patch, count -> add(id, patch, count) }
                }
            }
        }

        val missing = mutableListOf<IRecipeSlotView>()
        val craftable = mutableListOf<CraftableSlot>()
        for (slot in inputSlots) {
            val candidates = slot.getItemStacks().toList()
            if (candidates.isEmpty()) continue  // no-ingredient slot, does not count as missing
            var satisfied = false
            for (stack in candidates) {
                val id = BuiltInRegistries.ITEM.getKey(stack.item)?.toString() ?: continue
                if (takeVariant(available, id, stack.componentsPatch, stack.count.toLong())) {
                    satisfied = true
                    break
                }
            }
            if (satisfied) continue
            val craft = screen?.let { s ->
                candidates.firstNotNullOfOrNull { stack ->
                    val id = BuiltInRegistries.ITEM.getKey(stack.item)?.toString() ?: return@firstNotNullOfOrNull null
                    s.repo.findCraftable(id, stack.componentsPatch)?.let { CraftableSlot(slot, it, stack.count) }
                }
            }
            if (craft != null) craftable.add(craft) else missing.add(slot)
        }
        return Probe(missing, craftable)
    }

    /** Item id plus components. [DataComponentPatch] compares structurally, so two
     *  Strength Potions key alike and a Fire Resistance one does not. */
    private data class VariantKey(val itemId: String, val patch: net.minecraft.core.component.DataComponentPatch)

    /** Takes [need] of [itemId] from [available]: the exact variant when [patch] names
     *  one, else the plain stock first and any variant after, drawing across variants
     *  when no single one covers the need. */
    private fun takeVariant(
        available: HashMap<VariantKey, Long>,
        itemId: String,
        patch: net.minecraft.core.component.DataComponentPatch,
        need: Long,
    ): Boolean {
        if (!patch.isEmpty) {
            val key = VariantKey(itemId, patch)
            val have = available[key] ?: 0L
            if (have < need) return false
            available[key] = have - need
            return true
        }
        val keys = available.keys.filter { it.itemId == itemId && (available[it] ?: 0L) > 0L }
            .sortedBy { if (it.patch.isEmpty) 0 else 1 }
        if (keys.sumOf { available[it] ?: 0L } < need) return false
        var left = need
        for (key in keys) {
            if (left <= 0L) break
            val have = available[key] ?: 0L
            val take = minOf(have, left)
            available[key] = have - take
            left -= take
        }
        return left <= 0L
    }
}

/** Cosmetic transfer error that highlights missing recipe slots in red and slots the
 *  network can autocraft in blue, without disabling the [+] button. Mirrors vanilla's
 *  crafting-table UX plus AE2's "Ctrl + click to craft unavailable items". */
private class MissingIngredientsError(
    private val missingSlots: List<IRecipeSlotView>,
    private val craftableSlots: List<IRecipeSlotView>,
    private val craftMissing: Boolean,
) : IRecipeTransferError {
    override fun getType(): IRecipeTransferError.Type = IRecipeTransferError.Type.COSMETIC

    override fun getButtonHighlightColor(): Int =
        if (missingSlots.isEmpty()) CRAFTABLE_BUTTON_COLOR else DEFAULT_BUTTON_COLOR

    override fun showError(
        guiGraphics: GuiGraphicsExtractor,
        mouseX: Int,
        mouseY: Int,
        recipeSlotsView: IRecipeSlotsView,
        recipeX: Int,
        recipeY: Int,
    ) {
        // `drawHighlight` paints at the slot's recipe-local coordinates, so
        // we translate to the recipe origin first or every overlay lands at
        // (0, 0) of the window. Pop after so the shift doesn't leak.
        guiGraphics.pose().pushMatrix()
        guiGraphics.pose().translate(recipeX.toFloat(), recipeY.toFloat())
        for (slot in missingSlots) slot.drawHighlight(guiGraphics, MISSING_COLOR)
        for (slot in craftableSlots) slot.drawHighlight(guiGraphics, CRAFTABLE_COLOR)
        guiGraphics.pose().popMatrix()
    }

    override fun getTooltip(tooltip: ITooltipBuilder) {
        if (missingSlots.isNotEmpty()) {
            tooltip.add(Component.translatable("tooltip.nodeworks.missing_ingredients").withStyle { it.withColor(0xFF5555) })
        }
        if (craftableSlots.isNotEmpty()) {
            val key = if (craftMissing) "tooltip.nodeworks.jei.will_craft_missing" else "tooltip.nodeworks.jei.ctrl_craft_missing"
            tooltip.add(Component.translatable(key).withStyle { it.withColor(0x5577FF) })
        }
    }

    override fun getMissingCountHint(): Int = missingSlots.size + craftableSlots.size

    companion object {
        /** Semi-transparent red wash, matches JEI's default error overlay. */
        private const val MISSING_COLOR: Int = 0x66FF0000.toInt()
        /** Blue wash for inputs the network can autocraft, same tint AE2 uses. */
        private const val CRAFTABLE_COLOR: Int = 0x400000FF
        private const val CRAFTABLE_BUTTON_COLOR: Int = 0x804040FF.toInt()
        /** JEI's own orange button tint, used while anything is plain missing. */
        private const val DEFAULT_BUTTON_COLOR: Int = 0x80FFA500.toInt()
    }
}

// ── Inventory Terminal: request the output of any other recipe (+) ──

/**
 * For recipe types the grid cannot fill (smelting, modded machines, ...), the [+] button
 * opens the terminal's craft dialogue for the recipe's output when the network can
 * autocraft it. Hidden for outputs the network has no recipe for. Crafting recipes keep
 * [InventoryTerminalTransferHandler], JEI prefers a type-specific handler over this one.
 */
class InventoryTerminalCraftOutputHandler(
    private val helper: mezz.jei.api.recipe.transfer.IRecipeTransferHandlerHelper,
) : IUniversalRecipeTransferHandler<damien.nodeworks.screen.InventoryTerminalMenu> {

    override fun getContainerClass(): Class<out damien.nodeworks.screen.InventoryTerminalMenu> =
        damien.nodeworks.screen.InventoryTerminalMenu::class.java

    override fun getMenuType(): Optional<MenuType<damien.nodeworks.screen.InventoryTerminalMenu>> =
        Optional.of(ModScreenHandlers.INVENTORY_TERMINAL)

    override fun transferRecipe(
        container: damien.nodeworks.screen.InventoryTerminalMenu,
        recipe: Any,
        recipeSlots: IRecipeSlotsView,
        player: Player,
        maxTransfer: Boolean,
        doTransfer: Boolean
    ): IRecipeTransferError? {
        val screen = damien.nodeworks.screen.InventoryTerminalScreen.activeScreen
            ?.takeIf { it.menu === container } ?: return helper.createInternalError()
        val entry = recipeSlots.getSlotViews(RecipeIngredientRole.OUTPUT).asSequence()
            .flatMap { it.getItemStacks().iterator().asSequence() }
            .firstNotNullOfOrNull { stack ->
                val id = BuiltInRegistries.ITEM.getKey(stack.item)?.toString() ?: return@firstNotNullOfOrNull null
                screen.repo.findCraftable(id, stack.componentsPatch)
            } ?: return helper.createInternalError()
        if (doTransfer) {
            val info = entry.info
            screen.requestCrafts(listOf(
                damien.nodeworks.screen.InventoryTerminalScreen.CraftRequest(info.itemId, info.name, info.componentsPatch, 1)
            ))
        }
        return CraftOutputHint(entry.info.name)
    }
}

/** Cosmetic "error" that only carries the tooltip for [InventoryTerminalCraftOutputHandler]. */
private class CraftOutputHint(private val name: String) : IRecipeTransferError {
    override fun getType(): IRecipeTransferError.Type = IRecipeTransferError.Type.COSMETIC
    override fun getButtonHighlightColor(): Int = 0x804040FF.toInt()
    override fun getTooltip(tooltip: ITooltipBuilder) {
        tooltip.add(Component.translatable("tooltip.nodeworks.jei.request_output", name).withStyle { it.withColor(0x5577FF) })
    }
}

// ── Instruction Set: crafting-recipe transfer (+) ──

class InstructionSetTransferHandler :
    IRecipeTransferHandler<InstructionSetScreenHandler, RecipeHolder<CraftingRecipe>> {

    override fun getContainerClass(): Class<out InstructionSetScreenHandler> =
        InstructionSetScreenHandler::class.java

    override fun getMenuType(): Optional<MenuType<InstructionSetScreenHandler>> =
        Optional.of(ModScreenHandlers.INSTRUCTION_SET)

    override fun getRecipeType(): IRecipeType<RecipeHolder<CraftingRecipe>> = RecipeTypes.CRAFTING

    override fun transferRecipe(
        container: InstructionSetScreenHandler,
        recipe: RecipeHolder<CraftingRecipe>,
        recipeSlots: IRecipeSlotsView,
        player: Player,
        maxTransfer: Boolean,
        doTransfer: Boolean
    ): IRecipeTransferError? {
        if (doTransfer) {
            // Stacks, not ids, so an ingredient that only matches with its components keeps them.
            val grid = Array(9) { ItemStack.EMPTY }
            val inputSlots = recipeSlots.getSlotViews(RecipeIngredientRole.INPUT)
            for ((index, slotView) in inputSlots.withIndex()) {
                if (index >= 9) break
                val displayed = slotView.displayedIngredient
                if (displayed.isPresent) {
                    val ingredient = displayed.get().ingredient
                    if (ingredient is ItemStack && !ingredient.isEmpty) {
                        grid[index] = ingredient.copyWithCount(1)
                    }
                }
            }
            PlatformServices.clientNetworking.sendToServer(
                SetInstructionGridPayload(container.containerId, grid.toList())
            )
        }
        return null
    }
}

// ── Processing Set: universal recipe transfer (+), any recipe category ──

class ProcessingSetTransferHandler : IUniversalRecipeTransferHandler<ProcessingSetScreenHandler> {

    override fun getContainerClass(): Class<out ProcessingSetScreenHandler> =
        ProcessingSetScreenHandler::class.java

    override fun getMenuType(): Optional<MenuType<ProcessingSetScreenHandler>> =
        Optional.of(ModScreenHandlers.PROCESSING_SET)

    override fun transferRecipe(
        container: ProcessingSetScreenHandler,
        recipe: Any,
        recipeSlots: IRecipeSlotsView,
        player: Player,
        maxTransfer: Boolean,
        doTransfer: Boolean
    ): IRecipeTransferError? {
        val inputSlots = recipeSlots.getSlotViews(RecipeIngredientRole.INPUT)
        val outputSlots = recipeSlots.getSlotViews(RecipeIngredientRole.OUTPUT)
        val inputOverflow = inputSlots.size - ProcessingSetScreenHandler.INPUT_SLOTS
        val outputOverflow = outputSlots.size - ProcessingSetScreenHandler.OUTPUT_SLOTS
        if (doTransfer) {
            // One packet empties every cell, then only the recipe's slots are written, by
            // backing index, so the transfer never depends on where the window is scrolled.
            PlatformServices.clientNetworking.sendToServer(
                SetProcessingApiDataPayload(container.containerId, "clear", 0, 0)
            )
            container.clearAll()
            // The recipe lands from the top row, so show the top row.
            container.scrollRow = 0
            // Input role slots → the Processing Set's input section. We read roles via
            //  IRecipeSlotsView so this works for any recipe category (crafting / smelting
            //  / modded machine), not just CraftingRecipe.
            for (index in 0 until minOf(inputSlots.size, ProcessingSetScreenHandler.INPUT_SLOTS)) {
                val slotView = inputSlots.getOrNull(index)
                val (stack, count) = extractStackAndCount(slotView)
                if (stack.isEmpty) continue
                PlatformServices.clientNetworking.sendToServer(
                    SetProcessingApiSlotPayload(container.containerId, index, stack)
                )
                // Always reset the count, stale counts from previous recipes otherwise
                //  linger when the item changes.
                PlatformServices.clientNetworking.sendToServer(
                    SetProcessingApiDataPayload(container.containerId, "input", index, count)
                )
                // A slot JEI shows several items for is a tag ingredient. Keep the tag so
                // the recipe accepts any member once substitutions are on. The server
                // clears the tag when it sets the item, so this goes after it.
                val tag = detectTag(slotView, stack)
                // Set directly on the client, its slot item only arrives with the next sync.
                container.inputTags[index] = tag
                if (tag != null) {
                    PlatformServices.clientNetworking.sendToServer(
                        SetProcessingApiSlotTagPayload(container.containerId, index, tag)
                    )
                }
            }

            // The mod's recipe object says which outputs are chance-based, JEI itself doesn't.
            val shownCount = minOf(outputSlots.size, ProcessingSetScreenHandler.OUTPUT_SLOTS)
            val shown = (0 until shownCount).map { extractStackAndCount(outputSlots.getOrNull(it)).first }
            val chance = ChanceOutputs.detect(recipe, shown)
            for (index in 0 until shownCount) {
                val (stack, count) = extractStackAndCount(outputSlots.getOrNull(index))
                if (stack.isEmpty) continue
                PlatformServices.clientNetworking.sendToServer(
                    SetProcessingApiSlotPayload(
                        container.containerId,
                        ProcessingSetScreenHandler.INPUT_SLOTS + index,
                        stack
                    )
                )
                PlatformServices.clientNetworking.sendToServer(
                    SetProcessingApiDataPayload(container.containerId, "output", index, count)
                )
            }
            // Marks go after every slot payload, so the server judges them against the whole
            // grid, and never leave a set with no guaranteed output.
            val marks = BooleanArray(shownCount) { chance.getOrElse(it) { false } && !shown[it].isEmpty }
            if (shown.indices.none { !shown[it].isEmpty && !marks[it] }) {
                shown.indices.firstOrNull { !shown[it].isEmpty }?.let { marks[it] = false }
            }
            for (index in 0 until shownCount) {
                container.outputOptional[index] = marks[index]
                if (marks[index]) {
                    PlatformServices.clientNetworking.sendToServer(
                        SetProcessingApiDataPayload(container.containerId, "optional", index, 1)
                    )
                }
            }
        }
        // A recipe wider than the set still transfers what fits. The rest is named, so the
        // player knows what the machine will also want.
        if (inputOverflow > 0 || outputOverflow > 0) {
            val parts = ArrayList<String>(2)
            if (inputOverflow > 0) parts += "$inputOverflow more input" + (if (inputOverflow == 1) "" else "s")
            if (outputOverflow > 0) parts += "$outputOverflow more output" + (if (outputOverflow == 1) "" else "s")
            val message = Component.literal("This recipe has " + parts.joinToString(" and ") + " than a Processing Set holds. The first ones were set.")
            return object : IRecipeTransferError {
                override fun getType(): IRecipeTransferError.Type = IRecipeTransferError.Type.COSMETIC
                override fun getTooltip(tooltip: mezz.jei.api.gui.builder.ITooltipBuilder) {
                    tooltip.add(message)
                }
            }
        }
        return null
    }

    /** The tag behind a JEI ingredient that shows several items: a tag of the example
     *  item whose members are exactly the shown items, so the recipe never widens past
     *  what the machine takes. Tags with the same members pick by name, so every client
     *  records the same one. Null for single-item slots and lists that match no tag. */
    private fun detectTag(slotView: IRecipeSlotView?, exemplar: ItemStack): String? {
        if (slotView == null || exemplar.isEmpty) return null
        val shown = slotView.itemStacks.map { it.item }.toList().toSet()
        if (shown.size < 2) return null
        return damien.nodeworks.card.ItemTagLookup.tagsOf(exemplar.item)
            .filter { damien.nodeworks.card.ItemTagLookup.membersOf(it).toSet() == shown }
            .minOrNull()
    }

    /**
     * Extract (stack, count) from a JEI slot view. Returns (EMPTY, 1) if the
     * slot is empty or not an ItemStack. Component-bearing items (potions,
     * enchanted books, dyed armor) are passed through with their components
     * intact since Processing Sets now key recipes on the full DataComponents
     * patch, not just itemId.
     */
    private fun extractStackAndCount(
        slotView: mezz.jei.api.gui.ingredient.IRecipeSlotView?
    ): Pair<ItemStack, Int> {
        if (slotView == null) return ItemStack.EMPTY to 1
        val displayed = slotView.displayedIngredient
        if (!displayed.isPresent) return ItemStack.EMPTY to 1
        val ingredient = displayed.get().ingredient
        if (ingredient !is ItemStack || ingredient.isEmpty) return ItemStack.EMPTY to 1
        return ingredient.copyWithCount(1) to ingredient.count.coerceAtLeast(1)
    }
}

// ── Processing Set: ghost-ingredient drag from JEI into slot ──

class ProcessingSetGhostHandler : IGhostIngredientHandler<ProcessingSetScreen> {

    override fun <I : Any> getTargetsTyped(
        gui: ProcessingSetScreen,
        ingredient: ITypedIngredient<I>,
        doStart: Boolean
    ): List<IGhostIngredientHandler.Target<I>> {
        val targets = mutableListOf<IGhostIngredientHandler.Target<I>>()

        val itemIngredient = ingredient.ingredient
        if (itemIngredient !is ItemStack) return targets

        val menu = gui.menu
        // The window cells. Each target remembers its window slot and maps it to the
        // backing cell when the drop lands, so the drop goes where the player sees it
        // whatever the grid is scrolled to.
        for (i in 0 until ProcessingSetScreenHandler.WINDOW_SLOTS) {
            val slot = menu.slots[i]
            val screenX = gui.getLeft() + slot.x
            val screenY = gui.getTop() + slot.y
            targets.add(GhostTarget(gui, i, Rect2i(screenX, screenY, 16, 16)))
        }
        return targets
    }

    override fun onComplete() {}

    private class GhostTarget<I : Any>(
        private val gui: ProcessingSetScreen,
        private val windowSlot: Int,
        private val area: Rect2i
    ) : IGhostIngredientHandler.Target<I> {

        override fun getArea(): Rect2i = area

        override fun accept(ingredient: I) {
            if (ingredient !is ItemStack || ingredient.isEmpty) return
            val slotIndex = gui.backingLinearIndex(windowSlot)
            // Carry the full stack (components and all) so dragging a
            // Potion of Strength from JEI lands as the actual variant, not
            // a bare uncraftable potion. The server's setSlotFromStack
            // copies with count=1 to fit the ghost-slot contract.
            PlatformServices.clientNetworking.sendToServer(
                SetProcessingApiSlotPayload(gui.menu.containerId, slotIndex, ingredient.copyWithCount(1))
            )
            // A new item means no tag and no optional mark, as the server will decide too.
            if (slotIndex < ProcessingSetScreenHandler.INPUT_SLOTS) gui.menu.inputTags[slotIndex] = null
            else if (slotIndex < ProcessingSetScreenHandler.TOTAL_GHOST_SLOTS) {
                gui.menu.outputOptional[slotIndex - ProcessingSetScreenHandler.INPUT_SLOTS] = false
            }
        }
    }
}

// ── Storage Card: ghost-ingredient drag from JEI onto the rule panel ──

/**
 * Lets a player drag an item from JEI anywhere onto the Storage Card's
 * filter rule panel. The dropped item's id (e.g. `minecraft:oak_planks`) is
 * appended as a new rule. Per the design, the entire panel is one drop
 * target rather than one per row, so the player doesn't have to aim for a
 * specific empty row to add a filter.
 */
class StorageCardGhostHandler : IGhostIngredientHandler<StorageCardScreen> {

    override fun <I : Any> getTargetsTyped(
        gui: StorageCardScreen,
        ingredient: ITypedIngredient<I>,
        doStart: Boolean
    ): List<IGhostIngredientHandler.Target<I>> {
        if (ingredient.ingredient !is ItemStack) return emptyList()
        val rect = gui.rulePanelDropArea() ?: return emptyList()
        return listOf(StorageCardRuleTarget(gui, Rect2i(rect[0], rect[1], rect[2], rect[3])))
    }

    override fun onComplete() {}

    private class StorageCardRuleTarget<I : Any>(
        private val gui: StorageCardScreen,
        private val area: Rect2i,
    ) : IGhostIngredientHandler.Target<I> {
        override fun getArea(): Rect2i = area
        override fun accept(ingredient: I) {
            if (ingredient !is ItemStack || ingredient.isEmpty) return
            gui.acceptGhostStack(ingredient)
        }
    }
}

/** The Transfer Card's rule panel takes JEI drops the same way the Storage Card's does. */
class TransferCardGhostHandler : IGhostIngredientHandler<TransferCardScreen> {

    override fun <I : Any> getTargetsTyped(
        gui: TransferCardScreen,
        ingredient: ITypedIngredient<I>,
        doStart: Boolean
    ): List<IGhostIngredientHandler.Target<I>> {
        if (ingredient.ingredient !is ItemStack) return emptyList()
        val rect = gui.rulePanelDropArea() ?: return emptyList()
        return listOf(TransferCardRuleTarget(gui, Rect2i(rect[0], rect[1], rect[2], rect[3])))
    }

    override fun onComplete() {}

    private class TransferCardRuleTarget<I : Any>(
        private val gui: TransferCardScreen,
        private val area: Rect2i,
    ) : IGhostIngredientHandler.Target<I> {
        override fun getArea(): Rect2i = area
        override fun accept(ingredient: I) {
            if (ingredient !is ItemStack || ingredient.isEmpty) return
            gui.acceptGhostStack(ingredient)
        }
    }
}

/**
 * Mirror of [StorageCardGhostHandler] for the Export Chest GUI
: a single drop
 * area covering the rule list panel appends the dropped item's id as a new
 * filter rule.
 */
class ExportChestGhostHandler : IGhostIngredientHandler<ExportChestScreen> {

    override fun <I : Any> getTargetsTyped(
        gui: ExportChestScreen,
        ingredient: ITypedIngredient<I>,
        doStart: Boolean
    ): List<IGhostIngredientHandler.Target<I>> {
        if (ingredient.ingredient !is ItemStack) return emptyList()
        val rect = gui.rulePanelDropArea() ?: return emptyList()
        return listOf(ExportChestRuleTarget(gui, Rect2i(rect[0], rect[1], rect[2], rect[3])))
    }

    override fun onComplete() {}

    private class ExportChestRuleTarget<I : Any>(
        private val gui: ExportChestScreen,
        private val area: Rect2i,
    ) : IGhostIngredientHandler.Target<I> {
        override fun getArea(): Rect2i = area
        override fun accept(ingredient: I) {
            if (ingredient !is ItemStack || ingredient.isEmpty) return
            gui.acceptGhostStack(ingredient)
        }
    }
}

/**
 * Ghost-ingredient handler for the User device GUI. The filter row (icon + EditBox)
 * is the single drop target; dropping replaces the filter with the dropped item's id.
 */
class UserGhostHandler : IGhostIngredientHandler<UserScreen> {

    override fun <I : Any> getTargetsTyped(
        gui: UserScreen,
        ingredient: ITypedIngredient<I>,
        doStart: Boolean
    ): List<IGhostIngredientHandler.Target<I>> {
        if (ingredient.ingredient !is ItemStack) return emptyList()
        val rect = gui.filterDropArea() ?: return emptyList()
        return listOf(UserFilterTarget(gui, Rect2i(rect[0], rect[1], rect[2], rect[3])))
    }

    override fun onComplete() {}

    private class UserFilterTarget<I : Any>(
        private val gui: UserScreen,
        private val area: Rect2i,
    ) : IGhostIngredientHandler.Target<I> {
        override fun getArea(): Rect2i = area
        override fun accept(ingredient: I) {
            if (ingredient !is ItemStack || ingredient.isEmpty) return
            gui.acceptGhostStack(ingredient)
        }
    }
}

/**
 * Mirror of [UserGhostHandler] for the Breaker GUI: a single drop area
 * covering the filter row replaces the Breaker's filter with the dropped
 * item's id (the registry id of the block that drops the item, in most
 * cases - users typing block ids directly remains the explicit path).
 */
class BreakerGhostHandler : IGhostIngredientHandler<BreakerScreen> {

    override fun <I : Any> getTargetsTyped(
        gui: BreakerScreen,
        ingredient: ITypedIngredient<I>,
        doStart: Boolean
    ): List<IGhostIngredientHandler.Target<I>> {
        if (ingredient.ingredient !is ItemStack) return emptyList()
        val rect = gui.filterDropArea() ?: return emptyList()
        return listOf(BreakerFilterTarget(gui, Rect2i(rect[0], rect[1], rect[2], rect[3])))
    }

    override fun onComplete() {}

    private class BreakerFilterTarget<I : Any>(
        private val gui: BreakerScreen,
        private val area: Rect2i,
    ) : IGhostIngredientHandler.Target<I> {
        override fun getArea(): Rect2i = area
        override fun accept(ingredient: I) {
            if (ingredient !is ItemStack || ingredient.isEmpty) return
            gui.acceptGhostStack(ingredient)
        }
    }
}

/**
 * Mirror of [BreakerGhostHandler] for the Placer GUI.
 */
class PlacerGhostHandler : IGhostIngredientHandler<PlacerScreen> {

    override fun <I : Any> getTargetsTyped(
        gui: PlacerScreen,
        ingredient: ITypedIngredient<I>,
        doStart: Boolean
    ): List<IGhostIngredientHandler.Target<I>> {
        if (ingredient.ingredient !is ItemStack) return emptyList()
        val rect = gui.filterDropArea() ?: return emptyList()
        return listOf(PlacerFilterTarget(gui, Rect2i(rect[0], rect[1], rect[2], rect[3])))
    }

    override fun onComplete() {}

    private class PlacerFilterTarget<I : Any>(
        private val gui: PlacerScreen,
        private val area: Rect2i,
    ) : IGhostIngredientHandler.Target<I> {
        override fun getArea(): Rect2i = area
        override fun accept(ingredient: I) {
            if (ingredient !is ItemStack || ingredient.isEmpty) return
            gui.acceptGhostStack(ingredient)
        }
    }
}

/**
 * Ghost-ingredient handler for the Scripting Terminal. The script editor's
 * rendered region is the drop area; dropping inserts a quoted Lua string
 * literal with the canonical `id[components]` filter form at the cursor so a
 * player can author `network:find(<dropped>)` etc. without typing the
 * variant string by hand.
 *
 * Suppresses JEI's default full-area green tint via [shouldHighlightTargets]
 * `= false`. The terminal screen draws its own small "+" marker at the caret
 * while the drag is active, and we tell the screen to skip text-selection
 * drags so dragging a JEI ingredient over the editor doesn't accidentally
 * select script text.
 */
class TerminalScriptEditorGhostHandler : IGhostIngredientHandler<damien.nodeworks.screen.TerminalScreen> {

    override fun <I : Any> getTargetsTyped(
        gui: damien.nodeworks.screen.TerminalScreen,
        ingredient: ITypedIngredient<I>,
        doStart: Boolean
    ): List<IGhostIngredientHandler.Target<I>> {
        if (ingredient.ingredient !is ItemStack) return emptyList()
        val rect = gui.editorDropArea() ?: return emptyList()
        if (doStart) gui.setJeiDragging(true)
        return listOf(TerminalEditorTarget(gui, Rect2i(rect[0], rect[1], rect[2], rect[3])))
    }

    override fun shouldHighlightTargets(): Boolean = false

    override fun onComplete() {
        // JEI only hands us back a `Screen` here on older versions, so we
        // can't query the active terminal directly. Instead the screen owns
        // its own flag and clears it on render-end / mouseRelease. Belt and
        // braces: also clear via the active-screen singleton if exposed.
        damien.nodeworks.screen.TerminalScreen.clearJeiDraggingOnActive()
    }

    private class TerminalEditorTarget<I : Any>(
        private val gui: damien.nodeworks.screen.TerminalScreen,
        private val area: Rect2i,
    ) : IGhostIngredientHandler.Target<I> {
        override fun getArea(): Rect2i = area
        override fun accept(ingredient: I) {
            if (ingredient !is ItemStack || ingredient.isEmpty) return
            gui.acceptGhostStack(ingredient)
            gui.setJeiDragging(false)
        }
    }
}

// ── Storage Meter: ghost-ingredient drag from JEI onto the target slot ──

class StorageMeterGhostHandler : IGhostIngredientHandler<damien.nodeworks.screen.StorageMeterScreen> {

    override fun <I : Any> getTargetsTyped(
        gui: damien.nodeworks.screen.StorageMeterScreen,
        ingredient: ITypedIngredient<I>,
        doStart: Boolean,
    ): List<IGhostIngredientHandler.Target<I>> {
        if (ingredient.ingredient !is ItemStack) return emptyList()
        val slotScreenX = gui.getLeft() + damien.nodeworks.screen.StorageMeterScreen.SLOT_X
        val slotScreenY = gui.getTop() + damien.nodeworks.screen.StorageMeterScreen.SLOT_Y
        return listOf(GhostTarget(gui, Rect2i(slotScreenX, slotScreenY, 16, 16)))
    }

    override fun onComplete() {}

    private class GhostTarget<I : Any>(
        private val gui: damien.nodeworks.screen.StorageMeterScreen,
        private val area: Rect2i,
    ) : IGhostIngredientHandler.Target<I> {

        override fun getArea(): Rect2i = area

        override fun accept(ingredient: I) {
            if (ingredient !is ItemStack || ingredient.isEmpty) return
            PlatformServices.clientNetworking.sendToServer(
                damien.nodeworks.network.SetStorageMeterTargetPayload(
                    gui.menu.containerId,
                    ingredient.copyWithCount(1),
                ),
            )
        }
    }
}

// ── Craft Requester: ghost-ingredient drag from JEI onto the target slot ──

class CraftRequesterGhostHandler : IGhostIngredientHandler<damien.nodeworks.screen.CraftRequesterScreen> {

    override fun <I : Any> getTargetsTyped(
        gui: damien.nodeworks.screen.CraftRequesterScreen,
        ingredient: ITypedIngredient<I>,
        doStart: Boolean,
    ): List<IGhostIngredientHandler.Target<I>> {
        if (ingredient.ingredient !is ItemStack) return emptyList()
        val slotScreenX = gui.getLeft() + damien.nodeworks.screen.CraftRequesterScreen.SLOT_X
        val slotScreenY = gui.getTop() + damien.nodeworks.screen.CraftRequesterScreen.SLOT_Y
        return listOf(GhostTarget(gui, Rect2i(slotScreenX, slotScreenY, 16, 16)))
    }

    override fun onComplete() {}

    private class GhostTarget<I : Any>(
        private val gui: damien.nodeworks.screen.CraftRequesterScreen,
        private val area: Rect2i,
    ) : IGhostIngredientHandler.Target<I> {

        override fun getArea(): Rect2i = area

        override fun accept(ingredient: I) {
            if (ingredient !is ItemStack || ingredient.isEmpty) return
            PlatformServices.clientNetworking.sendToServer(
                damien.nodeworks.network.SetCraftRequesterTargetPayload(
                    gui.menu.containerId,
                    ingredient.copyWithCount(1),
                ),
            )
        }
    }
}
