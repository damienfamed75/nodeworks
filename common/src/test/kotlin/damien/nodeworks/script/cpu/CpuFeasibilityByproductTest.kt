package damien.nodeworks.script.cpu

import damien.nodeworks.script.BufferKey
import damien.nodeworks.script.CraftTreeBuilder.CraftTreeNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CpuFeasibilityByproductTest {

    private fun storage(itemId: String, count: Int) = CraftTreeNode(
        itemId = itemId, itemName = itemId, count = count, source = "storage",
        templateName = "", resolvedBy = "storage", inStorage = count, children = emptyList(),
    )

    private fun node(
        itemId: String, count: Int, source: String, children: List<CraftTreeNode>,
        byproductCount: Long = 0L, byproductKeys: List<BufferKey.Key> = emptyList(),
    ) = CraftTreeNode(
        itemId = itemId, itemName = itemId, count = count, source = source,
        templateName = itemId, resolvedBy = "local", inStorage = 0, children = children,
        byproductCount = byproductCount, byproductKeys = byproductKeys,
    )

    /** 192 logs → 192 stripped logs + 192 bark (guaranteed) → 768 planks. */
    private fun planksFromStrippedLogs() = node(
        "test:planks", 768, "craft_template",
        listOf(
            node(
                "test:stripped_log", 192, "process_template",
                listOf(storage("test:log", 192)),
                byproductCount = 192L,
                byproductKeys = listOf(BufferKey.Key("test:bark", "")),
            ),
        ),
    )

    @Test
    fun guaranteedByproductsCountTowardThePeak() {
        // Logs 192, then +192 bark from the process step, then +576 from 192 → 768 planks.
        val a = CpuFeasibility.analyze(planksFromStrippedLogs())
        assertEquals(960L, a.peakBufferCount)
        assertFalse(CpuFeasibility.check(a, 768L, 64).ok)
        assertTrue(CpuFeasibility.check(a, 960L, 64).ok)
    }

    @Test
    fun byproductTypesCountTowardTypeCapacity() {
        // planks, stripped log, log, bark.
        val a = CpuFeasibility.analyze(planksFromStrippedLogs())
        assertEquals(4, a.uniqueTypes)
        assertFalse(CpuFeasibility.check(a, 10_000L, 3).ok)
    }
}
