package damien.nodeworks.script

import net.minecraft.core.component.DataComponentPatch
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.crafting.CraftingInput
import net.minecraft.world.item.crafting.CraftingRecipe
import net.minecraft.world.item.crafting.RecipeHolder
import net.minecraft.world.item.crafting.RecipeType
import net.minecraft.world.level.Level
import java.lang.ref.WeakReference

/**
 * Remembers which crafting recipe a 3x3 grid matches, for craft planning.
 *
 * `RecipeManager.getRecipeFor` tests the grid against every crafting recipe in the game,
 * thousands in a big modpack, and a craft tree asks it at least once for every Instruction
 * Set step on every plan. An Instruction Set's grid never changes, so the answer only
 * changes when recipes or tags reload. The cache keys on the grid's items, counts and
 * components plus the dimension, and empties itself when the server's recipe manager is
 * replaced (a datapack reload builds a new one), when tags reload and when the server stops.
 *
 * A recipe's `matches` may also look at the world (saved map data, a mod's progression
 * gate), so a remembered match is checked again with that one recipe before it is used,
 * which costs one recipe test instead of thousands. A remembered miss only lasts
 * [MISS_TTL_TICKS], and a match [HIT_TTL_TICKS]: a recipe the world unlocks may outrank
 * the remembered one for the same grid while that one still matches. Matches remembered
 * together expire together, so only a few of those that still match are looked up
 * again per tick and the rest stay in use until a later tick. One that missed its turn
 * queues up. Each tick [RESERVED_REFRESHES_PER_TICK] refreshes are kept for the
 * longest-queued grids and [FREE_REFRESHES_PER_TICK] go to whichever ask first, so every
 * queued grid gets its turn whatever order grids are asked in, and grids no longer asked
 * for only hold up the kept ones. A grid not asked for within [OWED_TTL_TICKS] gives up
 * its turn and its match, so its next lookup is a full one.
 */
object CraftingRecipeCache {

    private const val MAX_ENTRIES = 4096

    /** How long "no recipe matches this grid" is trusted, 5 s at 20 tps. Long enough to
     *  cover every lookup of one plan, short enough that a recipe a world change unlocks
     *  is picked up soon. */
    private const val MISS_TTL_TICKS = 100L

    /** How long a match is trusted before the full lookup runs again, 1 min at 20 tps. */
    private const val HIT_TTL_TICKS = 1200L

    /** Full lookups per tick for expired matches that still match: this many go to the
     *  longest-waiting queued grids, as many again to whichever grids ask first. */
    private const val RESERVED_REFRESHES_PER_TICK = 2
    private const val FREE_REFRESHES_PER_TICK = 2

    private var refreshTick = Long.MIN_VALUE

    /** An expired match waiting for a refresh: its place in the queue ([seq], counted up)
     *  and when its grid was last asked for (to drop grids no longer in use). */
    private class Owed(val seq: Long, var lastAsked: Long)

    private val owed = HashMap<Key, Owed>()
    private var nextSeq = 0L

    /** This tick's longest-waiting queued grids, each sure of a refresh when asked for. */
    private val reserved = HashSet<Key>()
    private var freeLeft = 0

    /** How long an owed turn waits for its grid to be asked for again, 6 min at 20 tps. */
    private const val OWED_TTL_TICKS = 6 * HIT_TTL_TICKS

    /** A lookup result: the recipe, or null for a miss, remembered at game tick [at]. */
    private class Entry(val holder: RecipeHolder<CraftingRecipe>?, val at: Long)

    private data class Slot(val item: Item, val count: Int, val patch: DataComponentPatch)
    private data class Key(val dimension: ResourceKey<Level>, val slots: List<Slot?>)

    /** The recipe manager the entries came from. A different instance means a reload. */
    private var owner: WeakReference<Any>? = null

    private val entries = object : LinkedHashMap<Key, Entry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>?): Boolean =
            size > MAX_ENTRIES
    }

    /** The crafting recipe the nine-slot [grid] matches, or null if none does. */
    @Synchronized
    fun find(level: ServerLevel, grid: List<ItemStack>): RecipeHolder<CraftingRecipe>? {
        val rm = level.recipeAccess() ?: return null
        if (owner?.get() !== rm) {
            entries.clear()
            owed.clear()
            reserved.clear()
            owner = WeakReference(rm)
        }
        val key = Key(level.dimension(), grid.map { if (it.isEmpty) null else Slot(it.item, it.count, it.componentsPatch) })
        val now = level.gameTime
        val input = CraftingInput.of(3, 3, grid)
        val cached = entries[key]
        if (cached != null) {
            val holder = cached.holder
            val age = now - cached.at
            if (holder != null) {
                if (holder.value().matches(input, level)) {
                    if (age in 0 until HIT_TTL_TICKS) return holder
                    if (refreshTick != now) {
                        refreshTick = now
                        freeLeft = FREE_REFRESHES_PER_TICK
                        // A grid not asked for in a long time gives up its turn and its
                        // remembered match, so it stops holding the others up, and if it is
                        // ever asked for again that lookup is a full one.
                        val lapse = owed.entries.iterator()
                        while (lapse.hasNext()) {
                            val (k, o) = lapse.next()
                            if (now - o.lastAsked in 0 until OWED_TTL_TICKS && entries.containsKey(k)) continue
                            entries.remove(k)
                            lapse.remove()
                        }
                        // The longest waiting, by queue place, so ties can't come up and
                        // the order grids are asked in doesn't matter: the oldest one is
                        // refreshed whenever it is asked for.
                        reserved.clear()
                        owed.entries.sortedBy { it.value.seq }.take(RESERVED_REFRESHES_PER_TICK)
                            .mapTo(reserved) { it.key }
                    }
                    val waiting = owed[key]
                    if (waiting != null) waiting.lastAsked = now
                    when {
                        reserved.remove(key) -> {}
                        freeLeft > 0 -> freeLeft--
                        else -> {
                            // Queue up (keeping its place if already queued) and use the
                            // remembered recipe for now.
                            if (waiting == null) owed[key] = Owed(nextSeq++, now)
                            return holder
                        }
                    }
                }
            } else if (age in 0 until MISS_TTL_TICKS) {
                return null
            }
        }
        val found = rm.getRecipeFor(RecipeType.CRAFTING, input, level).orElse(null)
        entries[key] = Entry(found, now)
        owed.remove(key)
        return found
    }

    /** Forget every entry. Called when tags reload and when the server stops. */
    @Synchronized
    fun clear() {
        entries.clear()
        owed.clear()
        reserved.clear()
        owner = null
    }
}
