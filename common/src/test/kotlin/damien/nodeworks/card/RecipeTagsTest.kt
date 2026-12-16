package damien.nodeworks.card

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RecipeTagsTest {

    @Test
    fun `normalize lowercases trims and keeps tag characters`() {
        assertEquals("smelting", RecipeTags.normalize("  Smelting "))
        assertEquals("ore_tier-2", RecipeTags.normalize("Ore Tier-2"))
        assertEquals("ore_tier", RecipeTags.normalize("ore   tier"))
        assertEquals("abc", RecipeTags.normalize("a!b@c#"))
        assertEquals("", RecipeTags.normalize("   "))
        assertEquals("", RecipeTags.normalize("!!!"))
    }

    @Test
    fun `normalize cuts at the length cap without a trailing underscore`() {
        val long = "a".repeat(RecipeTags.MAX_LENGTH + 10)
        assertEquals(RecipeTags.MAX_LENGTH, RecipeTags.normalize(long).length)
        val cutAtSpace = "a".repeat(RecipeTags.MAX_LENGTH - 1) + " b"
        assertEquals("a".repeat(RecipeTags.MAX_LENGTH - 1), RecipeTags.normalize(cutAtSpace))
    }

    @Test
    fun `normalize is stable`() {
        for (raw in listOf("Smelting", "ore tier 2", "x_y-z", "")) {
            val once = RecipeTags.normalize(raw)
            assertEquals(once, RecipeTags.normalize(once))
        }
    }

    @Test
    fun `suggest puts prefix matches before other matches`() {
        val known = listOf("blasting", "smelting", "smoking", "ore_smelting", "crushing")
        assertEquals(listOf("smelting", "smoking", "ore_smelting"), RecipeTags.suggest(known, "sm"))
        assertEquals(listOf("smelting", "ore_smelting"), RecipeTags.suggest(known, "smel"))
    }

    @Test
    fun `suggest lists everything for empty text and leaves out the exact text`() {
        val known = listOf("smoking", "blasting", "smoking")
        assertEquals(listOf("blasting", "smoking"), RecipeTags.suggest(known, ""))
        assertEquals(emptyList<String>(), RecipeTags.suggest(known, "smoking"))
    }

    @Test
    fun `suggest matches typed text the way it is saved`() {
        assertEquals(listOf("ore_smelting"), RecipeTags.suggest(listOf("ore_smelting"), "Ore S"))
    }
}
