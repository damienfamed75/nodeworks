package damien.nodeworks.script

import damien.nodeworks.network.NetworkDiscovery
import damien.nodeworks.network.NetworkSnapshot
import damien.nodeworks.platform.PlatformServices
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.crafting.CraftingInput

/**
 * Builds a craft dependency tree without actually crafting.
 * Pure read-only traversal of the recipe graph.
 */
object CraftTreeBuilder {

    data class CraftTreeNode(
        val itemId: String,
        val itemName: String,
        val count: Int,
        val source: String,       // "craft_template", "process_template", "storage", "missing"
        val templateName: String, // instruction set alias or processing set name
        val resolvedBy: String,   // "local", "subnet", "storage", ""
        val inStorage: Int,       // how many are currently in network storage
        val children: List<CraftTreeNode>,
        /** The selected Instruction Set's nine slots after substitutions. Always present
         *  for craft_template nodes, since different variants can share an output id. */
        val resolvedRecipe: List<String>? = null,
        /** For craft_template nodes whose grid keeps a slot with components: the nine
         *  slots as stacks, parallel to the recipe pattern, so the Execute op lays out
         *  the variant the recipe needs. Null when every slot is plain. */
        val resolvedStacks: List<net.minecraft.world.item.ItemStack>? = null,
        /** For process_template nodes whose Processing Set has substitutions on: the
         *  concrete item each recipe input uses in this craft, parallel to the set's
         *  inputs. Null means the set's own inputs. */
        val resolvedInputs: List<damien.nodeworks.script.RecipeIngredient>? = null,
        /** For storage nodes: pull only stacks whose components equal [componentsPatch],
         *  so a plain Processing Set input never ends up with a renamed or otherwise
         *  varied copy its step can't use. Instruction Set inputs take any variant. */
        val exactVariant: Boolean = false,
        /** For storage nodes of a set with "Metadata: Any": pull any copy of the item,
         *  whatever data it carries, and store it plain. [metadataAnyWorn] keeps a worn
         *  copy's wear, for a crafting step that can use worn copies. */
        val metadataAny: Boolean = false,
        val metadataAnyWorn: Boolean = false,
        /** For "Metadata: Any" storage nodes: at most how many buffer types the pull may
         *  fill, one per kind of copy it takes. Every other node fills one. */
        val bufferTypes: Int = 1,
        /** For craft and process nodes: how many of [count] are extra, made only because
         *  a recipe yields whole batches. They stay in the buffer, the parent doesn't
         *  use them. */
        val surplus: Int = 0,
        /** For process nodes: the guaranteed outputs other than the requested one, all
         *  batches together. The job holds them in the buffer like the main output, so
         *  [damien.nodeworks.script.cpu.CpuFeasibility] counts them toward the peak. */
        val byproductCount: Long = 0L,
        /** Buffer keys of [byproductCount], each one a type the buffer must hold. */
        val byproductKeys: List<damien.nodeworks.script.BufferKey.Key> = emptyList(),
        /** Component patch identifying the requested variant. Empty for
         *  plain items (the common case). Carries through to the planner so
         *  Pull ops can filter storage by component, e.g. asking specifically
         *  for a Strength Potion rather than "any potion".
         *
         *  Nullable for the default value to avoid eagerly loading
         *  [net.minecraft.core.component.DataComponentPatch] when a
         *  [CraftTreeNode] is constructed without specifying a patch (which
         *  is what the unit tests in `:common` do, since their runtime
         *  classpath is MC-free). Read sites should fall back to
         *  [net.minecraft.core.component.DataComponentPatch.EMPTY] when
         *  null. */
        val componentsPatch: net.minecraft.core.component.DataComponentPatch? = null,
        /** Component-aware buffer key (itemId + componentsHash). Convenience
         *  accessor for the planner's variant-keyed aggregation. The default
         *  expression branches on [componentsPatch] being null to avoid
         *  loading MC classes when no patch was supplied (test contexts). */
        val bufferKey: damien.nodeworks.script.BufferKey.Key =
            damien.nodeworks.script.BufferKey.Key(
                itemId,
                if (componentsPatch == null) ""
                else damien.nodeworks.script.BufferKey.componentsHash(componentsPatch),
            ),
    ) {
        /** Stable identity within this tree, assigned by [assignNodeIds] after construction
         *  and serialized so the client can match server-side op activity to specific nodes
         *  (avoids the "both iron branches highlight" ambiguity of itemId-based matching). */
        var nodeId: Int = -1
    }

    /** Walk [root] depth-first and assign sequential [CraftTreeNode.nodeId] values. */
    fun assignNodeIds(root: CraftTreeNode) {
        var counter = 0
        val stack = ArrayDeque<CraftTreeNode>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            n.nodeId = counter++
            // Children pushed in reverse so the assigned order matches a normal pre-order walk.
            for (i in n.children.indices.reversed()) stack.addLast(n.children[i])
        }
    }

    fun buildCraftTree(
        itemId: String,
        count: Int,
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        depth: Int = 0,
        visited: MutableSet<damien.nodeworks.script.BufferKey.Key> = mutableSetOf(),
        reserved: MutableMap<String, Int> = mutableMapOf(),
        /** Component patch of the top-level requested variant. Empty for
         *  plain crafts (the common case). Used by the recipe lookup so
         *  multiple Processing Set recipes producing the same base item
         *  (different potion types all output `minecraft:potion`) can be
         *  disambiguated. */
        componentsPatch: net.minecraft.core.component.DataComponentPatch = net.minecraft.core.component.DataComponentPatch.EMPTY,
    ): CraftTreeNode {
        val node = buildInternal(itemId, count, level, snapshot, depth, visited, reserved, StockView(level, snapshot), componentsPatch)
        if (depth == 0) assignNodeIds(node)
        return node
    }

    private fun buildInternal(
        itemId: String,
        count: Int,
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        depth: Int,
        visited: MutableSet<damien.nodeworks.script.BufferKey.Key>,
        reserved: MutableMap<String, Int>,
        stock: StockView,
        componentsPatch: net.minecraft.core.component.DataComponentPatch = net.minecraft.core.component.DataComponentPatch.EMPTY,
    ): CraftTreeNode {
        if (depth > 20) {
            return CraftTreeNode(itemId, getItemName(itemId, componentsPatch), count, "missing", "", "recursion limit", 0, emptyList(), componentsPatch = componentsPatch)
        }

        val itemName = getItemName(itemId, componentsPatch)
        // A request naming a variant only counts and reserves that variant, under the same
        // key [resolveIngredient] uses, so other variants in storage never stand in for it.
        val requestHash = damien.nodeworks.script.BufferKey.componentsHash(componentsPatch)
        val reservedKey = if (requestHash.isEmpty()) itemId else "$itemId#$requestHash"
        val inStorageTotal = if (requestHash.isEmpty()) stock.plain(itemId) else stock.variant(itemId, componentsPatch)
        val reservedAmount = reserved[reservedKey] ?: 0
        val availableFromStorage = maxOf(0, inStorageTotal - reservedAmount)

        // Prevent infinite loops for circular recipes. Key by (itemId,
        // componentsHash) so a potion-processing chain where one variant
        // crafts another (Strength <- Awkward) isn't flagged circular just
        // because they share `minecraft:potion`.
        val variantKey = damien.nodeworks.script.BufferKey.Key(
            itemId, damien.nodeworks.script.BufferKey.componentsHash(componentsPatch),
        )
        if (variantKey in visited) {
            return CraftTreeNode(itemId, itemName, count, "storage", "", "circular", availableFromStorage, emptyList(), componentsPatch = componentsPatch)
        }
        visited.add(variantKey)

        // 1. Try Instruction Set (3x3 crafting)
        val instructionMatch = findInstructionSetFor(snapshot, itemId, componentsPatch)
        if (instructionMatch != null) {
            val info = instructionMatch.instructionSet
            // The grid as stacks, so a slot that only matches with its components plans
            // and crafts that variant. A card without kept stacks reads as plain items.
            // Copies, the card info is shared across walks and a recipe may touch its input.
            // A slot kept with components is one the recipe needs that data for (a patterned
            // banner), the editor trims any it doesn't. It stays exact even with Metadata: Any,
            // which only opens up the plain slots.
            val originalStacks = info.ingredients.takeIf { it.size == 9 }?.map { it.copy() }
                ?: info.recipe.map { damien.nodeworks.card.InstructionSet.plainStack(it) }
            val alias = info.alias ?: info.outputItemId.substringAfter(':')

            // Recipes can yield >1 per craft (e.g. 1 ingot → 9 nuggets). Scale ingredient
            // demand by the number of crafts actually needed, and round the node's own
            // count up to a full batch, you can't craft fractions, so a request for 1
            // nugget via a 1→9 recipe actually produces (and delivers) 9.
            val perBatch = resolveRecipeOutputCount(originalStacks, level).coerceAtLeast(1)
            val batches = (count + perBatch - 1) / perBatch
            val actualCount = batches * perBatch

            // Swap exemplar ingredients for in-stock alternatives when the
            // pattern allows substitutions. No-op when substitutions are off.
            val (concreteStacks, swapped) = resolveSubstitutedRecipe(
                originalStacks, info.allowSubstitutions, level, snapshot, batches, reserved, visited, stock,
                metadataAny = info.metadataAny,
            )

            // Demand per variant, so two slots wanting different variants of one item
            // resolve apart and a slot kept with components only counts its own variant.
            // An id the registry no longer knows still shows up as a missing ingredient.
            val ingredientCounts = LinkedHashMap<damien.nodeworks.script.BufferKey.Key, Pair<net.minecraft.core.component.DataComponentPatch, Int>>()
            for (slot in 0 until 9) {
                val stack = concreteStacks[slot]
                val ingId = if (stack.isEmpty) info.recipe.getOrNull(slot).orEmpty()
                    else BuiltInRegistries.ITEM.getKey(stack.item).toString()
                if (ingId.isEmpty()) continue
                val patch = if (stack.isEmpty) net.minecraft.core.component.DataComponentPatch.EMPTY else stack.componentsPatch
                val key = damien.nodeworks.script.BufferKey.Key(ingId, damien.nodeworks.script.BufferKey.componentsHash(patch))
                val prev = ingredientCounts[key]
                ingredientCounts[key] = patch to ((prev?.second ?: 0) + 1)
            }

            val children = ingredientCounts.entries.flatMap { (key, entry) ->
                val (patch, ingCount) = entry
                resolveIngredient(
                    key.itemId, ingCount * batches, level, snapshot, depth, visited, reserved, stock,
                    ingredientPatch = patch,
                    exactVariant = patch.size() > 0,
                    metadataAny = info.metadataAny && patch.size() == 0,
                    metadataAnyWorn = true,
                )
            }

            val anyComponents = concreteStacks.any { !it.isEmpty && it.componentsPatch.size() > 0 }
            visited.remove(variantKey)
            return CraftTreeNode(
                itemId, itemName, actualCount, "craft_template", alias, "", availableFromStorage, children,
                resolvedRecipe = if (swapped) damien.nodeworks.card.InstructionSet.idsOf(concreteStacks) else info.recipe,
                resolvedStacks = if (anyComponents) concreteStacks else null,
                componentsPatch = componentsPatch,
                metadataAny = info.metadataAny,
                surplus = actualCount - count,
            )
        }

        // 2. Try Processing Set. When the request carries a component patch
        //    use the component-aware lookup so a Strength-potion request
        //    doesn't get routed to the Fire-resistance recipe. When multiple
        //    recipes produce the same variant (e.g. raw_iron → strength and
        //    awkward_potion → strength both on the network), pick the one
        //    whose handler is bound AND whose inputs are reachable. The
        //    naive "first match" routinely picked an unhandled or
        //    unsatisfiable recipe and surfaced confusing errors.
        val apiMatch = if (componentsPatch.size() > 0) {
            pickBestRecipe(
                snapshot.findAllProcessingApisByOutput(itemId, componentsPatch),
                level, snapshot,
            )
        } else {
            snapshot.findProcessingApi(itemId)
        }
        if (apiMatch != null) {
            val api = apiMatch.api
            val isSubnet = apiMatch.apiStorage.remoteTerminalPositions != null
            val resolvedBy = if (isSubnet) {
                val subnetName = findSubnetName(level, apiMatch.apiStorage.pos)
                if (subnetName.isNotEmpty()) "subnet: $subnetName" else "subnet"
            } else "local"

            val searchPositions = apiMatch.apiStorage.remoteTerminalPositions ?: snapshot.terminalPositions
            val handlerEngine = PlatformServices.modState.findProcessingEngine(
                level, searchPositions, api.name, apiMatch.apiStorage.remoteDimension, api
            )
            // A recipe is considered "handled" when EITHER a Lua handler is
            // registered on a connected Terminal OR a Processing Handler
            // block is bound to it on the network the recipe lives on. For a
            // local API that's [snapshot.networkId]; for a subnet API the
            // handler is registered against the provider network's id, which
            // [ProcessingApiSnapshot.remoteNetworkId] carries through from
            // the broadcast antenna's discovery.
            val handlerNetworkId = if (isSubnet) apiMatch.apiStorage.remoteNetworkId else snapshot.networkId
            val hasBlockHandler =
                damien.nodeworks.script.cpu.BlockHandlerRegistry.find(handlerNetworkId, api.name, api.recipeTag) != null
            val hasHandler = handlerEngine != null || hasBlockHandler

            // Processing APIs can yield >1 per batch (e.g. a smelting handler that produces
            // 9 nuggets per ingot). Round request up to a whole batch, same as Instruction Sets.
            // A set can make two variants of one item (Strength and Healing potions), so a
            // request with components matches the output with the same components. Any
            // other guaranteed output, the other variant included, is a byproduct below.
            val requestedHash = if (componentsPatch.size() > 0) damien.nodeworks.script.BufferKey.componentsHash(componentsPatch) else null
            val matchingOutput =
                requestedHash?.let { h ->
                    api.outputs.firstOrNull { !it.optional && it.itemId == itemId && damien.nodeworks.script.BufferKey.componentsHash(it.stack) == h }
                } ?: api.outputs.firstOrNull { !it.optional && it.itemId == itemId }
            val perBatch = matchingOutput?.count?.coerceAtLeast(1) ?: 1
            val batches = (count + perBatch - 1) / perBatch
            val actualCount = batches * perBatch

            // With substitutions on, each input is first pinned to the concrete item this
            // craft uses: a stocked or craftable tag member. Everything downstream, pulls
            // included, then works on those items.
            val resolvedInputs = if (api.fuzzy) {
                resolveProcessingInputs(api.inputs, level, snapshot, batches, reserved, visited, stock, api.metadataAny)
            } else null
            val children = (resolvedInputs ?: api.inputs).flatMap { ingr ->
                // Pass through each ingredient's componentsPatch so the
                // recursive resolveIngredient call (which generates Pull op
                // sources) can ask for the specific variant. Without this, a
                // recipe taking 1 Swiftness + 1 Fire Resistance would aggregate
                // both as "2 minecraft:potion" and pull two random potions.
                resolveIngredient(
                    ingr.itemId, ingr.count * batches, level, snapshot, depth, visited, reserved, stock,
                    ingredientPatch = ingr.stack.componentsPatch,
                    exactVariant = true,
                    metadataAny = api.metadataAny,
                )
            }

            // Prefer the caller's patch when supplied. Otherwise inherit the
            // recipe's matching output patch so a request for plain
            // "minecraft:potion" still shows the produced variant (e.g.
            // Strength) on the tree root.
            val rootPatch = if (componentsPatch.size() > 0) componentsPatch
                else matchingOutput?.stack?.componentsPatch ?: net.minecraft.core.component.DataComponentPatch.EMPTY
            val rootName = if (componentsPatch.size() > 0) itemName else getItemName(itemId, rootPatch)
            val source = if (hasHandler) "process_template" else "process_no_handler"
            // Every other guaranteed output lands in the buffer too (ProcessingJob holds
            // all non-optional outputs), so feasibility has to count it.
            val byproducts = api.outputs.filter { !it.optional && it !== matchingOutput }
            val byproductCount = byproducts.sumOf { it.count.toLong() } * batches
            val byproductKeys = byproducts
                .map { damien.nodeworks.script.BufferKey.Key(it.itemId, damien.nodeworks.script.BufferKey.componentsHash(it.stack)) }
                .distinct()
            visited.remove(variantKey)
            return CraftTreeNode(
                itemId, rootName, actualCount, source, api.name, resolvedBy, availableFromStorage, children,
                resolvedInputs = resolvedInputs,
                componentsPatch = rootPatch,
                surplus = actualCount - count,
                byproductCount = byproductCount,
                byproductKeys = byproductKeys,
            )
        }

        // 3. Fall back to storage, but only for the portion that isn't already reserved
        if (availableFromStorage >= count) {
            reserved[reservedKey] = reservedAmount + count
            visited.remove(variantKey)
            return CraftTreeNode(
                itemId, itemName, count, "storage", "", "storage", availableFromStorage, emptyList(),
                componentsPatch = componentsPatch,
            )
        }

        // 4. No recipe and no (unreserved) storage, genuinely missing
        visited.remove(variantKey)
        return CraftTreeNode(
            itemId, itemName, count, "missing", "", "", availableFromStorage, emptyList(),
            componentsPatch = componentsPatch,
        )
    }

    /**
     * Resolve a single ingredient request: split into a "from storage" node and/or a
     * recursive "to craft" subtree, respecting the reservation map to prevent double-counting
     * the same storage items across sibling ingredient requests.
     */
    private fun resolveIngredient(
        ingId: String,
        needed: Int,
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        depth: Int,
        visited: MutableSet<damien.nodeworks.script.BufferKey.Key>,
        reserved: MutableMap<String, Int>,
        stock: StockView,
        /** Component patch the ingredient declares. Empty = match any variant
         *  by itemId only (the plain-recipe path).
         *  When non-empty, the storage count and the reservation tracker key
         *  on the full [BufferKey.Key] so two ingredient slots demanding
         *  different variants of the same itemId (e.g. swiftness + fire-res
         *  potion) don't double-count or double-reserve the same storage items. */
        ingredientPatch: net.minecraft.core.component.DataComponentPatch = net.minecraft.core.component.DataComponentPatch.EMPTY,
        /** Count and pull only stacks whose components equal [ingredientPatch], a plain
         *  patch included. Processing Set steps consume one exact bucket, so anything
         *  else pulled would sit in the buffer unused. */
        exactVariant: Boolean = false,
        /** Count any copy of the item, whatever data it carries ("Metadata: Any"). Worn
         *  copies count only with [metadataAnyWorn]. */
        metadataAny: Boolean = false,
        metadataAnyWorn: Boolean = false,
    ): List<CraftTreeNode> {
        val componentsHash = damien.nodeworks.script.BufferKey.componentsHash(ingredientPatch)
        // Reservation key embeds the components hash so different variants of
        // one itemId carve independent reservation buckets. Plain ingredients
        // (empty hash) keep the old `itemId` key so existing reservation
        // counts roll forward without migration.
        val reservedKey = if (componentsHash.isEmpty()) ingId else "$ingId#$componentsHash"
        val ingInStorage = when {
            metadataAny && componentsHash.isEmpty() -> stock.anyData(ingId, metadataAnyWorn)
            componentsHash.isEmpty() && !exactVariant -> stock.plain(ingId)
            else -> stock.variant(ingId, ingredientPatch)
        }
        // "Metadata: Any" counts every copy, so every reservation on the item comes off,
        // an exact variant's included, or two branches could claim the same items.
        val ingReserved = if (metadataAny && componentsHash.isEmpty())
            reserved.entries.sumOf { (k, n) -> if (k == ingId || k.startsWith("$ingId#")) n else 0 }
        else reserved[reservedKey] ?: 0
        val ingAvailable = maxOf(0, ingInStorage - ingReserved)
        // A plain or "Metadata: Any" pull takes plain copies first, then whatever kinds are
        // left (worn copies, and for Any copies with data), each kind a buffer type of its
        // own, at most one type per copy. Pulls of one item share those kinds, so they are
        // counted together: [kindsClaimedKey] holds how many copies earlier such pulls took,
        // and each pull reports only the kinds it adds. The feasibility check counts the
        // item's plain key once, plus every extra.
        val anyPull = metadataAny && componentsHash.isEmpty()
        val kindsPull = anyPull || (componentsHash.isEmpty() && !exactVariant)
        val kindsClaimedKey = "$ingId@kinds"
        val kindsClaimed = if (kindsPull) reserved[kindsClaimedKey] ?: 0 else 0
        val anyPlainFree: Long
        val anyOtherKinds: Int
        if (kindsPull) {
            var plain = 0L
            var others = 0
            for ((patch, n) in stock.variants(ingId)) {
                val worn = damien.nodeworks.script.BufferKey.isWorn(patch)
                if (worn && anyPull && !metadataAnyWorn) continue
                if (!anyPull && !(worn && damien.nodeworks.script.BufferKey.isPlainOrWorn(patch))) {
                    if (patch.size() == 0) plain += n
                    continue
                }
                if (patch.size() == 0) plain += n else others++
            }
            // Plain copies other (exact processing) pulls claimed are not there for this one.
            val otherPlainClaims = ((reserved[ingId] ?: 0) - kindsClaimed).coerceAtLeast(0)
            anyPlainFree = (plain - otherPlainClaims).coerceAtLeast(0L)
            anyOtherKinds = others
        } else {
            anyPlainFree = 0L
            anyOtherKinds = 0
        }
        fun kindsFor(copies: Long): Int {
            if (copies <= 0L) return 0
            val rest = (copies - anyPlainFree).coerceAtLeast(0L)
            return (if (anyPlainFree > 0L) 1 else 0) + minOf(rest, anyOtherKinds.toLong()).toInt()
        }
        fun anyTypes(taking: Int): Int {
            if (!kindsPull) return 1
            reserved[kindsClaimedKey] = kindsClaimed + taking
            val before = kindsFor(kindsClaimed.toLong())
            val after = kindsFor(kindsClaimed.toLong() + taking)
            // The first pull's first kind is the plain key itself, later pulls add extras only.
            return (if (before == 0) after else 1 + after - before).coerceAtLeast(1)
        }

        return when {
            ingAvailable >= needed -> {
                reserved[reservedKey] = (reserved[reservedKey] ?: 0) + needed
                listOf(CraftTreeNode(
                    ingId, getItemName(ingId, ingredientPatch), needed, "storage", "", "storage", ingAvailable, emptyList(),
                    exactVariant = exactVariant,
                    metadataAny = metadataAny,
                    metadataAnyWorn = metadataAnyWorn,
                    bufferTypes = anyTypes(needed),
                    componentsPatch = ingredientPatch,
                ))
            }
            ingAvailable > 0 -> {
                reserved[reservedKey] = (reserved[reservedKey] ?: 0) + ingAvailable
                val fromStorage = CraftTreeNode(
                    ingId, getItemName(ingId, ingredientPatch), ingAvailable, "storage", "", "storage", ingAvailable, emptyList(),
                    exactVariant = exactVariant,
                    metadataAny = metadataAny,
                    metadataAnyWorn = metadataAnyWorn,
                    bufferTypes = anyTypes(ingAvailable),
                    componentsPatch = ingredientPatch,
                )
                val toCraft = needed - ingAvailable
                val crafted = buildInternal(
                    ingId, toCraft, level, snapshot, depth + 1, visited, reserved, stock, ingredientPatch,
                )
                listOf(fromStorage, crafted)
            }
            else -> listOf(buildInternal(
                ingId, needed, level, snapshot, depth + 1, visited, reserved, stock, ingredientPatch,
            ))
        }
    }

    /** The card for [itemId]. A plain request takes the lookup by alias and id. A request
     *  naming a variant takes the card whose output carries exactly [patch], else a card
     *  saved before outputs were stored, whose real output is unknown and may well be the
     *  variant. A card known to make a different variant is never used, so a tier 1 module
     *  request without a tier 1 card is reported missing rather than routed to the tier 2
     *  card that shares the item. */
    private fun findInstructionSetFor(
        snapshot: NetworkSnapshot,
        itemId: String,
        patch: net.minecraft.core.component.DataComponentPatch,
    ): damien.nodeworks.network.InstructionSetMatch? {
        if (patch.size() == 0) return snapshot.findInstructionSet(itemId)
        val byOutput = snapshot.findInstructionSetsByOutput(itemId)
        return byOutput.firstOrNull { it.instructionSet.outputComponents == patch }
            ?: byOutput.firstOrNull { !it.instructionSet.outputKnown }
    }

    /** Rank competing recipes that all produce the same requested variant.
     *  Returns the best candidate, or null if [candidates] is empty.
     *
     *  Score (higher is better):
     *   - +10 if a handler is bound for this recipe on its hosting network
     *   - +1  per recipe input that storage can supply
     *
     *  Ties are broken by network walk order (first match wins). This avoids
     *  the "two recipes both produce strength potion, planner picks the
     *  unhandled or unsatisfiable one and surfaces a confusing missing-input
     *  / missing-handler error" failure mode. When all candidates are
     *  equally bad, returns the first so the resulting error message is at
     *  least deterministic. */
    private fun pickBestRecipe(
        candidates: List<damien.nodeworks.network.ProcessingApiMatch>,
        level: ServerLevel,
        snapshot: NetworkSnapshot,
    ): damien.nodeworks.network.ProcessingApiMatch? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]
        var best: damien.nodeworks.network.ProcessingApiMatch? = null
        var bestScore = Int.MIN_VALUE
        for (match in candidates) {
            val api = match.api
            val isSubnet = match.apiStorage.remoteTerminalPositions != null
            val handlerNetworkId = if (isSubnet) match.apiStorage.remoteNetworkId else snapshot.networkId
            val hasLuaHandler = PlatformServices.modState.findProcessingEngine(
                level,
                match.apiStorage.remoteTerminalPositions ?: snapshot.terminalPositions,
                api.name,
                match.apiStorage.remoteDimension,
                api,
            ) != null
            val hasBlockHandler = damien.nodeworks.script.cpu.BlockHandlerRegistry.find(handlerNetworkId, api.name, api.recipeTag) != null
            var score = 0
            if (hasLuaHandler || hasBlockHandler) score += 10
            for (ingr in api.inputs) {
                val tag = ingr.tag
                val available = when {
                    api.fuzzy && tag != null -> NetworkStorageHelper.countItems(level, snapshot, "#$tag")
                    api.fuzzy || ingr.componentsHash.isEmpty() -> NetworkStorageHelper.countItems(level, snapshot, ingr.itemId)
                    else -> NetworkStorageHelper.countVariantAcrossNetwork(level, snapshot, ingr.itemId, ingr.stack.componentsPatch)
                }
                if (available >= ingr.count.toLong()) score += 1
            }
            if (score > bestScore) {
                bestScore = score
                best = match
            }
        }
        return best ?: candidates.first()
    }

    /** Find the network name of the subnet that a broadcast antenna belongs to. */
    private fun findSubnetName(level: ServerLevel, broadcastPos: net.minecraft.core.BlockPos): String {
        // The broadcast antenna is adjacent to processing storage on the provider subnet.
        // Walk adjacent blocks to find a connectable, then discover that network for its controller name.
        for (dir in net.minecraft.core.Direction.entries) {
            val adjPos = broadcastPos.relative(dir)
            if (!level.isLoaded(adjPos)) continue
            val connectable = damien.nodeworks.network.NodeConnectionHelper.getConnectable(level, adjPos)
            if (connectable != null) {
                val subnetSnapshot = NetworkDiscovery.discoverNetwork(level, adjPos)
                val controller = subnetSnapshot.controller
                if (controller != null) {
                    val controllerEntity = level.getBlockEntity(controller.pos) as? damien.nodeworks.block.entity.NetworkControllerBlockEntity
                    if (controllerEntity != null && controllerEntity.networkName.isNotEmpty()) {
                        return controllerEntity.networkName
                    }
                }
                break
            }
        }
        return ""
    }

    /** Substitution-aware version of the 9-slot recipe: walks each grid slot
     *  and swaps the exemplar item for a stocked or craftable alternative the
     *  recipe's `Ingredient` accepts. Tracks running per-slot consumption so a
     *  single recipe with 8 plank slots can spread across "4 oak + 4 birch"
     *  rather than picking 8 of one type that only has 4 in stock. No-op when
     *  the pattern has substitutions disabled. */
    private fun resolveSubstitutedRecipe(
        recipe: List<ItemStack>,
        allowSubstitutions: Boolean,
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        batches: Int,
        reserved: MutableMap<String, Int>,
        visited: Set<damien.nodeworks.script.BufferKey.Key>,
        stock: StockView,
        /** "Metadata: Any": a candidate's copies with data count as stock. */
        metadataAny: Boolean = false,
    ): Pair<List<ItemStack>, Boolean> {
        if (!allowSubstitutions) return recipe to false

        val holder = CraftingRecipeCache.find(level, recipe) ?: return recipe to false
        val placement = holder.value().placementInfo()
        val candidatesPerIngredient: List<List<String>> = placement.ingredients().map { ing ->
            @Suppress("DEPRECATION")
            ing.items().toList().mapNotNull { BuiltInRegistries.ITEM.getKey(it.value())?.toString() }
        }

        // Local reservation grows as we commit slots within this recipe and
        // composes with the outer [reserved] map so the same stock isn't
        // double-claimed across slots, sibling tree nodes, or both.
        val local = HashMap<String, Int>()
        fun availableFor(id: String): Int {
            // With "Metadata: Any" a copy with data counts too, so every reservation on the
            // item comes off, the same as the ingredient's own count.
            if (metadataAny) {
                val claimed = reserved.entries.sumOf { (k, n) -> if (k == id || k.startsWith("$id#")) n else 0 }
                return maxOf(0, stock.anyData(id, true) - claimed - (local[id] ?: 0))
            }
            val total = stock.plain(id)
            return maxOf(0, total - (reserved[id] ?: 0) - (local[id] ?: 0))
        }

        // An alternative with a recipe on this network can be crafted for the slot. One
        // already being resolved further up the tree is left out, it would only loop.
        fun craftable(id: String): Boolean =
            damien.nodeworks.script.BufferKey.Key(id, "") !in visited &&
                (snapshot.findInstructionSet(id) != null || snapshot.findProcessingApi(id) != null)

        val concrete = recipe.toMutableList()
        var swapped = false
        for (slot in 0 until 9) {
            val original = concrete[slot]
            if (original.isEmpty) continue
            // A slot kept with components is that variant alone. The candidates are bare
            // items and none of them could satisfy it.
            if (original.componentsPatch.size() > 0) continue
            val originalId = BuiltInRegistries.ITEM.getKey(original.item).toString()
            // Map the slot's authored item to its ingredient by candidate
            // membership. Indexing by slot doesn't work, the recipe's
            // [PlacementInfo] is laid out over its own bounding box, not the
            // user's 3×3 grid, so a single-ingredient recipe authored in
            // anywhere but slot 0 would otherwise miss its ingredient.
            val ingredientIdx = candidatesPerIngredient.indexOfFirst { it.contains(originalId) }
            if (ingredientIdx < 0) continue
            val candidates = candidatesPerIngredient[ingredientIdx]

            val choice = pickSlotCandidate(originalId, candidates, batches, ::availableFor, ::craftable) ?: continue
            if (choice != originalId) {
                val chosen = damien.nodeworks.card.InstructionSet.plainStack(choice)
                if (chosen.isEmpty) continue
                concrete[slot] = chosen
                swapped = true
            }
            local[choice] = (local[choice] ?: 0) + batches
        }
        return concrete to swapped
    }

    /** With substitutions on, the concrete item each Processing Set input uses for this
     *  craft, parallel to [inputs]. A tag input takes a member that is stocked, else one the
     *  network can craft, else its example item. Any other input keeps its example. Data
     *  variants are left to the "Metadata" setting. Picks reserve stock across slots so two slots
     *  never count the same items. */
    private fun resolveProcessingInputs(
        inputs: List<RecipeIngredient>,
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        batches: Int,
        reserved: Map<String, Int>,
        visited: Set<damien.nodeworks.script.BufferKey.Key>,
        stock: StockView,
        /** "Metadata: Any": a tag member's copies with data count as stock. */
        metadataAny: Boolean = false,
    ): List<RecipeIngredient> {
        val local = HashMap<String, Int>()
        // Every variant of an item counts here, so every variant's reservation comes off.
        fun reservedAll(map: Map<String, Int>, id: String): Int =
            map.entries.sumOf { (key, n) -> if (key == id || key.startsWith("$id#")) n else 0 }
        fun availableFor(id: String): Int {
            // Processing never takes a worn copy, so those don't count even with Any.
            val total = if (metadataAny) stock.anyData(id, false) else stock.plain(id)
            return maxOf(0, total - reservedAll(reserved, id) - reservedAll(local, id))
        }
        fun craftable(id: String): Boolean =
            damien.nodeworks.script.BufferKey.Key(id, "") !in visited &&
                (snapshot.findInstructionSet(id) != null || snapshot.findProcessingApi(id) != null)

        return inputs.map { ingr ->
            val needed = ingr.count * batches
            val tag = ingr.tag
            // First the item: a tag input picks among the tag's members, any other keeps its own.
            val itemId = if (tag != null) {
                val candidates = damien.nodeworks.card.ItemTagLookup.membersOf(tag)
                    .mapNotNull { BuiltInRegistries.ITEM.getKey(it)?.toString() }
                pickSlotCandidate(ingr.itemId, candidates, needed, ::availableFor, ::craftable) ?: ingr.itemId
            } else ingr.itemId
            val item = Identifier.tryParse(itemId)?.let { BuiltInRegistries.ITEM.getValue(it) }
                ?: return@map ingr
            // Only the item is substituted, never its data: a stored enchanted or renamed copy
            // is only used when the set says "Metadata: Any". A tag member other than the
            // example starts from its plain form, tags are item-based.
            val needs = if (itemId == ingr.itemId) ingr else RecipeIngredient(ItemStack(item), ingr.count)
            local[itemId] = (local[itemId] ?: 0) + needed
            needs
        }
    }

    /** Storage counts for one plan. An item id is scanned once, every variant of it in one
     *  pass, and each later question about that id is answered from that pass, so a tree
     *  of fifty ingredients walks the network's slots about fifty times rather than once
     *  per count, per candidate and per slot. Reservations are layered on by the callers,
     *  the counts here are raw. */
    private class StockView(private val level: ServerLevel, private val snapshot: NetworkSnapshot) {
        /** One item id in storage. The total comes from an identity scan that allocates
         *  nothing per slot, the per-variant map only when a variant is asked for. */
        private class Stock {
            var total: Long = -1L
            var byHash: Map<String, Pair<net.minecraft.core.component.DataComponentPatch, Long>>? = null
        }

        private val byItem = HashMap<String, Stock>()

        private fun variantsOf(itemId: String): Map<String, Pair<net.minecraft.core.component.DataComponentPatch, Long>> {
            val stock = byItem.getOrPut(itemId) { Stock() }
            stock.byHash?.let { return it }
            val byHash = variantCounts(level, snapshot, itemId)
            stock.byHash = byHash
            if (stock.total < 0L) {
                var total = 0L
                for ((patch, count) in byHash.values) {
                    if (damien.nodeworks.script.BufferKey.isPlainOrWorn(patch)) total += count
                }
                stock.total = total
            }
            return byHash
        }

        fun variants(itemId: String): Collection<Pair<net.minecraft.core.component.DataComponentPatch, Long>> =
            variantsOf(itemId).values

        /** Every copy of [itemId] a crafting step may use, plain or only worn, saturating
         *  at Int.MAX_VALUE. Enchanted, renamed or otherwise changed copies are not
         *  counted: the CPU leaves them alone, so counting them would plan a craft
         *  around items it will never take. */
        fun plain(itemId: String): Int {
            val stock = byItem.getOrPut(itemId) { Stock() }
            if (stock.total < 0L) stock.total = countPlain(itemId)
            return stock.total.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        }

        /** Every copy of [itemId] whatever data it carries, for "Metadata: Any". A worn
         *  copy counts only when [worn] is set, a step that can't use wear never gets one. */
        fun anyData(itemId: String, worn: Boolean): Int {
            var total = 0L
            for ((patch, count) in variantsOf(itemId).values) {
                if (worn || !damien.nodeworks.script.BufferKey.isWorn(patch)) total += count
            }
            return total.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        }

        fun variant(itemId: String, patch: net.minecraft.core.component.DataComponentPatch): Int {
            val count = variantsOf(itemId)[damien.nodeworks.script.BufferKey.componentsHash(patch)]?.second ?: 0L
            return count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        }

        /** Every plain or worn copy of [itemId] across the network, by item identity so a
         *  million slots cost a million reference compares and no id strings. Shared storage
         *  reached through several cards counts once. */
        private fun countPlain(itemId: String): Long {
            val item = Identifier.tryParse(itemId)?.let { BuiltInRegistries.ITEM.getOptional(it).orElse(null) } ?: return 0L
            var total = 0L
            val seen = HashSet<net.minecraft.core.BlockPos>()
            for (card in NetworkStorageHelper.getStorageCards(snapshot)) {
                val cap = card.capability as? damien.nodeworks.card.StorageSideCapability ?: continue
                if (!seen.add(cap.adjacentPos)) continue
                val storage = NetworkStorageHelper.getStorage(level, card) ?: continue
                total += try {
                    PlatformServices.storage.countStacksOfItems(storage, setOf(item)) {
                        damien.nodeworks.script.BufferKey.isPlainOrWorn(it)
                    }
                } catch (_: Exception) { 0L }
            }
            return total
        }
    }

    /** How many of each component variant of [itemId] network storage holds, each with a
     *  patch that identifies it. Shared storage reached through several cards counts once. */
    private fun variantCounts(
        level: ServerLevel,
        snapshot: NetworkSnapshot,
        itemId: String,
    ): Map<String, Pair<net.minecraft.core.component.DataComponentPatch, Long>> {
        val byHash = LinkedHashMap<String, Pair<net.minecraft.core.component.DataComponentPatch, Long>>()
        // An id the registry doesn't know is in no storage.
        val item = Identifier.tryParse(itemId)?.let { BuiltInRegistries.ITEM.getOptional(it).orElse(null) } ?: return byHash
        val seen = HashSet<net.minecraft.core.BlockPos>()
        for (card in NetworkStorageHelper.getStorageCards(snapshot)) {
            val cap = card.capability as? damien.nodeworks.card.StorageSideCapability ?: continue
            if (!seen.add(cap.adjacentPos)) continue
            val storage = NetworkStorageHelper.getStorage(level, card) ?: continue
            // Gathered per storage first, so a storage that throws part way adds nothing,
            // as before.
            val found = ArrayList<Pair<net.minecraft.core.component.DataComponentPatch, Long>>()
            try {
                PlatformServices.storage.forEachVariantOf(storage, item) { patch, count -> found += patch to count }
            } catch (_: Exception) { continue }
            for ((patch, count) in found) {
                val hash = damien.nodeworks.script.BufferKey.componentsHash(patch)
                val prev = byHash[hash]
                byHash[hash] = (prev?.first ?: patch) to ((prev?.second ?: 0L) + count)
            }
        }
        return byHash
    }

    /** Pick a candidate item id for a slot. Prefers [preferred] when it has enough
     *  stock, so authored recipes keep their intended item when nothing forces a
     *  swap, then whichever alternative has the most stock, keeping the tree's
     *  unique-types count from growing more than necessary. When nothing is
     *  stocked enough, prefers one the network can craft, so a tag recipe saved
     *  with an exotic member still crafts from the plain one the player makes. */
    private fun pickSlotCandidate(
        preferred: String,
        candidates: List<String>,
        needed: Int,
        availableFor: (String) -> Int,
        craftable: (String) -> Boolean,
    ): String? {
        if (availableFor(preferred) >= needed) return preferred
        candidates
            .filter { it != preferred }
            .maxByOrNull { availableFor(it) }
            ?.takeIf { availableFor(it) >= needed }
            ?.let { return it }
        if (craftable(preferred)) return preferred
        // Most stock first, so the least has to be crafted.
        candidates.filter { it != preferred && craftable(it) }
            .maxByOrNull { availableFor(it) }
            ?.let { return it }
        return candidates.firstOrNull { availableFor(it) > 0 }
    }

    /** Assemble the 9-slot pattern against the vanilla RecipeManager and return the per-craft
     *  output count. Returns 1 if no matching recipe (safe default, planner will still fail
     *  downstream with a clearer error). */
    private fun resolveRecipeOutputCount(recipe: List<ItemStack>, level: ServerLevel): Int {
        val holder = CraftingRecipeCache.find(level, recipe) ?: return 1
        val input = CraftingInput.of(3, 3, recipe)
        val result = holder.value().assemble(input)
        return if (result.isEmpty) 1 else result.getCount()
    }

    private fun getItemName(
        itemId: String,
        componentsPatch: net.minecraft.core.component.DataComponentPatch = net.minecraft.core.component.DataComponentPatch.EMPTY,
    ): String {
        val id = Identifier.tryParse(itemId) ?: return itemId.substringAfter(':')
        val item = BuiltInRegistries.ITEM.getValue(id) ?: return itemId.substringAfter(':')
        val stack = ItemStack(item).apply {
            if (componentsPatch.size() > 0) applyComponents(componentsPatch)
        }
        return stack.hoverName.string
    }
}
