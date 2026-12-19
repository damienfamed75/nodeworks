package damien.nodeworks.script.preset

import damien.nodeworks.platform.ResourceKind
import damien.nodeworks.script.FilterRule
import net.minecraft.core.HolderLookup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [RuleSet.exactItemIds] against what [FilterRule.parse] really returns for every rule
 * shape. A stocker counts only the items this names, so it must never leave out an item a
 * rule can match: every parsed [FilterRule.Item] an allow rule reaches through `$item:`
 * must be in the result, and any rule that can match more than listed items makes it null.
 */
class RuleSetExactItemsTest {

    companion object {
        /** The vanilla item and component registries, as a world would have them. */
        val registries: HolderLookup.Provider by lazy {
            net.minecraft.SharedConstants.tryDetectVersion()
            net.minecraft.server.Bootstrap.bootStrap()
            HolderLookup.Provider.create(
                java.util.stream.Stream.of(
                    net.minecraft.core.registries.BuiltInRegistries.ITEM,
                    net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_TYPE,
                    net.minecraft.core.registries.BuiltInRegistries.POTION,
                ),
            )
        }
    }

    private fun parse(rule: String) = FilterRule.parse(rule, registries)
    private fun ids(vararg rules: String) = RuleSet.exactItemIds(rules.map(::parse))

    /** The items [rule] can match, read off the parse tree the way the matcher reads it:
     *  null for more than a list of items. */
    private fun reachableItems(rule: FilterRule): Set<String>? = when (rule) {
        is FilterRule.Item -> setOf(rule.itemId)
        is FilterRule.Kinded -> if (rule.kind == ResourceKind.ITEM) reachableItems(rule.inner) else emptySet()
        is FilterRule.Invalid -> emptySet()
        else -> null
    }

    private val shapes = listOf(
        "minecraft:cobblestone",
        "cobblestone",
        "minecraft:potion[minecraft:potion_contents={potion:\"minecraft:strength\"}]",
        "minecraft:stone[",
        "\$item:minecraft:cobblestone",
        "\$item:\$item:\$item:\$item:minecraft:cobblestone",
        "\$item:\$item:\$item:\$item:\$item:minecraft:cobblestone",
        "\$fluid:minecraft:water",
        "\$item:\$fluid:minecraft:water",
        "\$fluid:*",
        "#minecraft:logs",
        "#Bad Tag",
        "/^.*_ore$/",
        "/[/",
        "minecraft:*",
        "*",
        "",
        "nodeworks_test:no_such_item",
        "\$item:#minecraft:logs",
        "\$item:*",
    )

    @Test
    fun everyShapeKeepsEveryItemItCanMatch() {
        for (text in shapes) {
            val rule = parse(text)
            val expected = reachableItems(rule)
            assertEquals(expected, RuleSet.exactItemIds(listOf(rule)), "rule '$text' parsed as $rule")
        }
    }

    @Test
    fun everyPairKeepsEveryItemEitherCanMatch() {
        for (a in shapes) for (b in shapes) {
            val ra = parse(a)
            val rb = parse(b)
            val ea = reachableItems(ra)
            val eb = reachableItems(rb)
            val expected = if (ea == null || eb == null) null else ea + eb
            assertEquals(expected, RuleSet.exactItemIds(listOf(ra, rb)), "rules '$a' + '$b'")
        }
    }

    @Test
    fun plainIdsAndSigilsUpToTheLimit() {
        assertEquals(setOf("minecraft:cobblestone"), ids("minecraft:cobblestone"))
        // Not resolved here: matching compares the full registry key, so exactItems drops it.
        assertEquals(setOf("cobblestone"), ids("cobblestone"))
        for (depth in 1..4) {
            assertEquals(setOf("minecraft:cobblestone"), ids("\$item:".repeat(depth) + "minecraft:cobblestone"), "depth $depth")
        }
    }

    @Test
    fun pastTheSigilLimitTheRuleMatchesNothing() {
        val rule = parse("\$item:".repeat(5) + "minecraft:cobblestone")
        assertEquals(emptySet<String>(), RuleSet.exactItemIds(listOf(rule)))
        assertEquals(setOf("minecraft:dirt"), ids("\$item:".repeat(9) + "minecraft:cobblestone", "minecraft:dirt"))
    }

    @Test
    fun fluidAndInvalidRulesAddNoItem() {
        assertEquals(emptySet<String>(), ids("\$fluid:minecraft:water"))
        assertEquals(setOf("minecraft:dirt"), ids("\$fluid:minecraft:water", "minecraft:dirt"))
        assertEquals(setOf("minecraft:dirt"), ids("#Bad Tag", "minecraft:dirt"))
        assertEquals(setOf("minecraft:dirt"), ids("/[/", "minecraft:dirt"))
    }

    @Test
    fun anythingWiderThanItemsIsNotExact() {
        for (wide in listOf("*", "", "#minecraft:logs", "/^.*_ore$/", "minecraft:*", "\$item:*", "\$item:#minecraft:logs")) {
            assertNull(ids(wide), wide)
            assertNull(ids("minecraft:dirt", wide), "dirt + $wide")
        }
    }

    @Test
    fun anEmptyAllowListMeansEverything() {
        assertNull(RuleSet.exactItemIds(emptyList()))
    }

    @Test
    fun componentRulesNameTheirItemWhenTheyParse() {
        val rule = parse("minecraft:potion[minecraft:potion_contents={potion:\"minecraft:strength\"}]")
        val got = RuleSet.exactItemIds(listOf(rule))
        assertTrue(rule is FilterRule.Item && rule.componentsPatch != null, "parsed as $rule")
        assertEquals(setOf("minecraft:potion"), got)
        // A component part that doesn't parse makes the rule Invalid: it matches nothing.
        val broken = parse("minecraft:potion[minecraft:potion_contents={potion:")
        assertEquals(reachableItems(broken), RuleSet.exactItemIds(listOf(broken)))
    }
}
