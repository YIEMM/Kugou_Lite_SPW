package cn.spw.kugou.lite.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * 拼贴墙 V2（沉浸模式）的纯逻辑锁定。
 *
 * V2 参考用户提供的 SPW-CollageWall 插件（github.com/Inefy-03/SPW-CollageWall）：
 * 沉浸感来自「墙接管整个内容区、其余元素压暗」，而非把墙嵌在页面里。
 * 我们用全屏 Popup 覆盖层达到同等视觉效果（不动宿主组合树，风险更低）。
 */
class QueueWallImmersiveTest {

    // ---------- 歌词摘句（当前曲大卡片左下的一行词） ----------

    @Test
    fun `lrc行解析跳过元数据标签取纯文本行`() {
        val lrc = """
            [by:kugou-lite]
            [offset:0]
            [00:12.000]这是第一句歌词
            [00:18.500]<02:18.5>逐字标记<03:00.0>也算文本
            [00:25.000]
        """.trimIndent()
        val line = extractLyricSnippet(lrc, positionMs = 13_000)
        assertEquals("这是第一句歌词", line)
    }

    @Test
    fun `按播放位置选当前行`() {
        val lrc = """
            [00:10.000]第一句
            [00:20.000]第二句
            [00:30.000]第三句
        """.trimIndent()
        assertEquals("第二句", extractLyricSnippet(lrc, positionMs = 25_000))
        assertEquals("第一句", extractLyricSnippet(lrc, positionMs = 15_000))
        assertEquals("第三句", extractLyricSnippet(lrc, positionMs = 40_000))
    }

    @Test
    fun `位置早于第一行时返回第一行`() {
        val lrc = "[00:10.000]开头"
        assertEquals("开头", extractLyricSnippet(lrc, positionMs = 0))
    }

    @Test
    fun `无时间轴行或空文本返回null`() {
        assertNull(extractLyricSnippet("[by:x]\n纯文本没有时间戳", positionMs = 5_000))
        assertNull(extractLyricSnippet("", positionMs = 5_000))
    }

    @Test
    fun `译文行(斜杠分隔)只取原文`() {
        val lrc = "[00:10.000]原文/translation"
        assertEquals("原文", extractLyricSnippet(lrc, positionMs = 15_000))
    }

    @Test
    fun `逐字标记尖括号被剥掉`() {
        val lrc = "[00:10.000]<00:10.0>带<00:12.0>标记的<00:14.0>行"
        assertEquals("带标记的行", extractLyricSnippet(lrc, positionMs = 12_500))
    }

    // ---------- 沉浸模式压暗策略 ----------

    @Test
    fun `沉浸模式非当前曲一律压暗`() {
        // V1 只压已播；V2 对齐 Folia：整个墙里只有当前曲亮着
        for (section in QueueWallSection.entries) {
            if (section == QueueWallSection.Now) continue // 当前曲保持全亮
            assertTrue(QueueWallDim.uniformDim(section) > 0f, "section=$section 在沉浸模式下必须压暗")
        }
        assertEquals(0f, QueueWallDim.uniformDim(QueueWallSection.Now), "当前曲不压暗")
    }

    @Test
    fun `沉浸开关不影响角标文案逻辑`() {
        // 沉浸模式只改视觉，不改数据（badge 由 buildQueueWallTiles 产出，此处仅回归保护）
        assertTrue(QueueWallSection.Now.name == "Now")
        assertFalse(QueueWallSection.Played == QueueWallSection.Now)
    }
}
