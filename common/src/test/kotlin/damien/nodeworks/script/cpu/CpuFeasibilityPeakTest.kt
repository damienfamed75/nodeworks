package damien.nodeworks.script.cpu

import damien.nodeworks.script.BufferKey
import damien.nodeworks.script.CraftTreeBuilder.CraftTreeNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CpuFeasibilityPeakTest {

    private fun storage(itemId: String, count: Int, bufferKey: BufferKey.Key? = null): CraftTreeNode =
        CraftTreeNode(
            itemId = itemId,
            itemName = itemId.substringAfter(':'),
            count = count,
            source = "storage",
            templateName = "",
            resolvedBy = "storage",
            inStorage = count,
            children = emptyList(),
            bufferKey = bufferKey ?: BufferKey.Key(itemId, ""),
        )

    private fun craft(itemId: String, count: Int, children: List<CraftTreeNode>): CraftTreeNode =
        CraftTreeNode(
            itemId = itemId,
            itemName = itemId.substringAfter(':'),
            count = count,
            source = "craft_template",
            templateName = itemId.substringAfter(':'),
            resolvedBy = "local",
            inStorage = 0,
            children = children,
        )

    /** The stabilizer ×40 tree from the reported failure, counts taken from the
     *  player's Instruction Sets. The CPU in the world save holds 3840 items. */
    private fun stabilizerTree(): CraftTreeNode = craft(
        "nodeworks:stabilizer", 40,
        listOf(
            craft(
                "nodeworks:substrate", 160,
                listOf(
                    storage("minecraft:deepslate", 320),
                    storage("minecraft:gravel", 160),
                    storage("minecraft:redstone", 160),
                    storage("minecraft:clay_ball", 80),
                ),
            ),
            craft("minecraft:snow_block", 80, listOf(storage("minecraft:snowball", 320))),
            craft("minecraft:packed_ice", 80, listOf(storage("minecraft:ice", 720))),
            craft(
                "minecraft:blue_ice", 40,
                listOf(craft("minecraft:packed_ice", 360, listOf(storage("minecraft:ice", 3240)))),
            ),
        ),
    )

    @Test
    fun stabilizerTreeNeedsEveryLeafInTheBufferAtOnce() {
        // The CPU pulls every ingredient at the start, so the buffer must hold all
        // 5000 leaf items together. The old check only saw the largest node (3240
        // ice) and let this through to fail on the CPU.
        assertEquals(5000L, CpuFeasibility.peakBufferCount(stabilizerTree()))
        val result = CpuFeasibility.check(stabilizerTree(), 3840L, 87)
        assertFalse(result.ok)
        assertTrue(result.reason.orEmpty().contains("5000"), "reason was: ${result.reason}")
        assertTrue(result.reason.orEmpty().contains("3840"), "reason was: ${result.reason}")
        assertTrue(CpuFeasibility.check(stabilizerTree(), 5000L, 87).ok)
    }

    @Test
    fun twoBranchesNeedingTheSameItemAddUpInTheBuffer() {
        // Each branch alone is 2000, under a 3840 buffer, but both branches'
        // ice is pulled at the start.
        val tree = craft(
            "test:root", 1,
            listOf(
                craft("test:left", 2000, listOf(storage("minecraft:ice", 2000))),
                craft("test:right", 2000, listOf(storage("minecraft:ice", 2000))),
            ),
        )
        assertEquals(4000L, CpuFeasibility.peakBufferCount(tree))
        assertFalse(CpuFeasibility.check(tree, 3840L, 87).ok)
    }

    @Test
    fun aStepThatExpandsGrowsTheBuffer() {
        // 100 iron blocks into 900 ingots: 100 pulled, then 800 more once crafted.
        val tree = craft(
            "test:root", 1,
            listOf(craft("minecraft:iron_ingot", 900, listOf(storage("minecraft:iron_block", 100)))),
        )
        assertEquals(900L, CpuFeasibility.peakBufferCount(tree))
        assertFalse(CpuFeasibility.check(tree, 899L, 87).ok)
        assertTrue(CpuFeasibility.check(tree, 900L, 87).ok)
    }

    @Test
    fun totalAcrossTypesAddsUpInTheBuffer() {
        val tree = craft(
            "test:root", 1,
            listOf(storage("minecraft:iron_ingot", 2000), storage("minecraft:copper_ingot", 2000)),
        )
        assertEquals(4000L, CpuFeasibility.peakBufferCount(tree))
        assertFalse(CpuFeasibility.check(tree, 3840L, 87).ok)
    }

    @Test
    fun oneLeafLargerThanTheBufferIsRejected() {
        val tree = craft("test:root", 1, listOf(storage("minecraft:ice", 5000)))
        val result = CpuFeasibility.check(tree, 3840L, 87)
        assertFalse(result.ok)
        assertEquals(5000L, result.peakBufferCount)
    }

    @Test
    fun componentVariantsCountAsSeparateBufferTypes() {
        val tree = craft(
            "test:root", 1,
            listOf(
                storage("minecraft:potion", 1, BufferKey.Key("minecraft:potion", "variant-a")),
                storage("minecraft:potion", 1, BufferKey.Key("minecraft:potion", "variant-b")),
            ),
        )
        // Root plus two potion variants is three buffer types, not two.
        assertEquals(3, CpuFeasibility.check(tree, 3840L, 87).uniqueTypes)
        assertFalse(CpuFeasibility.check(tree, 3840L, 2).ok)
    }

    @Test
    fun wornPullCountsEachKindOfCopyAsAType() {
        // A plain pull of 40 tools that may come as 40 different wear levels can fill
        // 40 buffer types, not one.
        val tools = CraftTreeNode(
            itemId = "test:tool", itemName = "tool", count = 40, source = "storage",
            templateName = "", resolvedBy = "storage", inStorage = 40, children = emptyList(),
            bufferKey = BufferKey.Key("test:tool", ""), bufferTypes = 40,
        )
        val tree = craft("test:root", 1, listOf(tools))
        assertEquals(41, CpuFeasibility.check(tree, 3840L, 87).uniqueTypes)
        assertFalse(CpuFeasibility.check(tree, 3840L, 40).ok)
        assertTrue(CpuFeasibility.check(tree, 3840L, 41).ok)
    }

    @Test
    fun metadataAnyPullCountsEachKindOfCopyAsAType() {
        // An "Any" pull of 40 seeds that may come as 40 different stat combinations
        // can fill 40 buffer types, not one.
        val seeds = CraftTreeNode(
            itemId = "test:seed", itemName = "seed", count = 40, source = "storage",
            templateName = "", resolvedBy = "storage", inStorage = 40, children = emptyList(),
            bufferKey = BufferKey.Key("test:seed", ""), metadataAny = true, bufferTypes = 40,
        )
        val tree = craft("test:root", 1, listOf(seeds))
        assertEquals(41, CpuFeasibility.check(tree, 3840L, 87).uniqueTypes)
        assertFalse(CpuFeasibility.check(tree, 3840L, 40).ok)
        assertTrue(CpuFeasibility.check(tree, 3840L, 41).ok)
    }

    @Test
    fun batchSurplusStaysInTheBuffer() {
        // 22 coal blocks make 198 coal, the torches use 192. The 6 spare coal stay.
        val coal = CraftTreeNode(
            itemId = "minecraft:coal", itemName = "coal", count = 198, source = "craft_template",
            templateName = "coal", resolvedBy = "local", inStorage = 0,
            children = listOf(storage("minecraft:coal_block", 22)), surplus = 6,
        )
        val tree = craft("minecraft:torch", 768, listOf(storage("minecraft:stick", 192), coal))
        // Leaves 214, coal grows 176, torches grow 768 - (192 + 192) = 384.
        assertEquals(774L, CpuFeasibility.peakBufferCount(tree))
        assertFalse(CpuFeasibility.check(tree, 773L, 87).ok)
    }
}
