package cn.spw.kugou.lite.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 模板布局几何锁定：精确覆盖 96 格、槽位=队列下标、镜像保序。
 */
class QueueCollageLayoutTest {

    @Test
    fun `每个模板精确覆盖12x8格无洞无重叠`() {
        // 前 8 块覆盖 4 模板 × 全部 4 种镜像组合的并集
        for (b in 0 until 8) {
            val covered = Array(8) { IntArray(12) }
            for (r in QueueCollageLayout.layout(b)) {
                assertTrue(r.cols > 0 && r.rows > 0)
                assertTrue(r.x >= 0 && r.x + r.cols <= 12, "块$b 越界 x=${r.x} cols=${r.cols}")
                assertTrue(r.y >= 0 && r.y + r.rows <= 8, "块$b 越界 y=${r.y} rows=${r.rows}")
                for (cy in r.y until r.y + r.rows) {
                    for (cx in r.x until r.x + r.cols) {
                        assertEquals(0, covered[cy][cx], "块$b 格($cy,$cx) 被重复覆盖")
                        covered[cy][cx] = 1
                    }
                }
            }
            val holes = covered.flatMap { row -> row.filter { it == 0 } }.size
            assertEquals(0, holes, "块$b 有 $holes 个洞")
        }
    }

    @Test
    fun `块计数与槽位映射`() {
        assertEquals(0, QueueCollageLayout.blockCount(0))
        assertEquals(1, QueueCollageLayout.blockCount(12))
        assertEquals(2, QueueCollageLayout.blockCount(13))
        assertEquals(3, QueueCollageLayout.blockCount(30))
    }

    @Test
    fun `负块索引被拒绝`() {
        assertThrows(IllegalArgumentException::class.java) { QueueCollageLayout.layout(-1) }
    }

    @Test
    fun `相邻块模板不同(拼贴感来源)`() {
        // variant=floorMod(i,4) 保证相邻 4 块各用一款
        assertTrue(QueueCollageLayout.layout(0) != QueueCollageLayout.layout(1))
        assertTrue(QueueCollageLayout.layout(1) != QueueCollageLayout.layout(2))
    }
}
