package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class QueueLatticeMathTest {

    private fun assertGapless12x8(rects: List<QueueLatticeMath.CellRect>, label: String) {
        assertEquals(12, rects.size, "$label 槽位数必须为 12")
        val grid = Array(QueueLatticeMath.BLOCK_ROWS) { BooleanArray(QueueLatticeMath.BLOCK_COLS) }
        for ((idx, r) in rects.withIndex()) {
            assertTrue(r.x >= 0 && r.y >= 0 && r.w > 0 && r.h > 0, "$label slot=$idx 越界: $r")
            assertTrue(r.x + r.w <= QueueLatticeMath.BLOCK_COLS && r.y + r.h <= QueueLatticeMath.BLOCK_ROWS, "$label slot=$idx 超出 12x8: $r")
            for (y in r.y until r.y + r.h) {
                for (x in r.x until r.x + r.w) {
                    assertTrue(!grid[y][x], "$label slot=$idx 在 ($x,$y) 发生重叠")
                    grid[y][x] = true
                }
            }
        }
        for (y in 0 until QueueLatticeMath.BLOCK_ROWS) {
            for (x in 0 until QueueLatticeMath.BLOCK_COLS) {
                assertTrue(grid[y][x], "$label 在 ($x,$y) 存在空洞")
            }
        }
    }

    @Test
    fun allBaseTemplatesCover12x8Gaplessly() {
        QueueLatticeMath.TEMPLATES.forEachIndexed { idx, tpl ->
            assertGapless12x8(tpl, "Template#$idx")
        }
    }

    @Test
    fun expandedReflowCovers12x8GaplesslyForEverySlot() {
        for (slot in 0 until QueueLatticeMath.SLOTS_PER_BLOCK) {
            val reflow = QueueLatticeMath.layoutBlock(bc = 2, br = -1, expandedSlot = slot)
            assertGapless12x8(reflow, "Reflow slot=$slot")
            assertEquals(6, reflow[slot].w, "展开主砖尺寸必须为 6x6")
            assertEquals(6, reflow[slot].h, "展开主砖尺寸必须为 6x6")
        }
    }

    @Test
    fun adjacentBlocksNeverShareBaseTemplate() {
        for (br in -2..2) {
            for (bc in -2..2) {
                val cur = QueueLatticeMath.blockOrientation(bc, br).baseIdx
                val right = QueueLatticeMath.blockOrientation(bc + 1, br).baseIdx
                val down = QueueLatticeMath.blockOrientation(bc, br + 1).baseIdx
                assertTrue(cur != right, "水平相邻块不应同模板 ($bc,$br)")
                assertTrue(cur != down, "垂直相邻块不应同模板 ($bc,$br)")
            }
        }
    }

    @Test
    fun locateNearestInstanceReturnsValidMatch() {
        val key = QueueLatticeMath.locateNearestInstance(
            queueIndex = 2,
            totalEntries = 5,
            camX = 0f,
            camY = 0f,
            viewportW = 1280f,
            viewportH = 720f,
            scale = 0.76f,
        )
        assertNotNull(key)
        val geom = QueueLatticeMath.geometry(5)
        val q = QueueLatticeMath.slotQueueIndex(key.bc, key.br, key.slot, geom, 5)
        assertEquals(2, q)
    }
}
