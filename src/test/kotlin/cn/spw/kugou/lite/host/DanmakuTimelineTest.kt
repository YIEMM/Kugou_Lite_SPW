package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.DanmakuApi.DanmakuItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [DanmakuTimeline] 纯逻辑测试：visibleAt 边界、限流、过滤。
 */
class DanmakuTimelineTest {

    /** timeMs 收 Number：用例里 `1_000 + it` 是 Int，免得到处写 L 后缀。 */
    private fun item(timeMs: Number, id: String, text: String = "弹幕", likes: Int = 0) =
        DanmakuItem(timeMs = timeMs.toLong(), text = text, user = "u", likes = likes, id = id)

    // ------------------------------------------------------------ visibleAt

    @Test
    fun `visibleAt_窗口左闭右闭`() {
        val items = listOf(item(9_999, "a"), item(10_000, "b"), item(10_500, "c"), item(11_000, "d"), item(11_001, "e"))
        val visible = DanmakuTimeline.visibleAt(items, positionMs = 10_000L, windowMs = 1_000L)
        assertEquals(listOf("b", "c", "d"), visible.map { it.id })
    }

    @Test
    fun `visibleAt_空输入_负窗口_零窗口`() {
        val items = listOf(item(500, "a"), item(4_999, "b"), item(5_000, "c"))
        assertEquals(listOf("a"), DanmakuTimeline.visibleAt(items, 0L, 1_000L).map { it.id })
        assertEquals(listOf("a", "b", "c"), DanmakuTimeline.visibleAt(items, 0L, 5_000L).map { it.id })
        assertEquals(emptyList(), DanmakuTimeline.visibleAt(emptyList(), 0L, 1_000L))
        // 负窗口 = 关闭；零窗口只取恰好落在该时刻的条目
        assertEquals(emptyList(), DanmakuTimeline.visibleAt(items, 0L, -1L))
        // 零窗口 = 只看 position 这一刻，区间退化为单点
        assertEquals(emptyList(), DanmakuTimeline.visibleAt(items, 0L, 0L))
        assertEquals(listOf("a"), DanmakuTimeline.visibleAt(items, 500L, 0L).map { it.id })
    }

    @Test
    fun `visibleAt_超出条数上限时按点赞降采样_保留高赞`() {
        val items = (0 until 40).map { item(1_000 + it, "id$it", likes = it % 7) }
        val visible = DanmakuTimeline.visibleAt(items, 1_000L, 100L)
        assertEquals(DanmakuTimeline.MAX_VISIBLE, visible.size)
        val keptMax = visible.maxOf { it.likes }
        val dropped = items.filter { it.id !in visible.map { v -> v.id } }
        // 被丢的一定不比留下的更热
        assertTrue(dropped.all { it.likes <= keptMax })
    }

    @Test
    fun `visibleAt_限流结果仍按时间排序`() {
        val items = (0 until 30).map { item(1_000 + it * 10, "id$it", likes = 30 - it) }
        val visible = DanmakuTimeline.visibleAt(items, 1_000L, 500L)
        assertEquals(20, visible.size)
        assertTrue(visible.zipWithNext().all { (a, b) -> a.timeMs <= b.timeMs })
    }

    @Test
    fun `visibleAt_限流必须按点赞而非时间_晚出现的高赞不能被丢`() {
        // 前 30 条零赞、按时间排开；最后 1 条 99 赞但出现得最晚。
        // 若限流是「按时间取前 20」，这条高赞必被丢；只有按点赞才能留下它。
        val cold = (0 until 30).map { item(1_000L + it * 10L, "cold$it", likes = 0) }
        val hot = item(5_000L, "hot", likes = 99)
        val visible = DanmakuTimeline.visibleAt(cold + hot, 1_000L, 10_000L)
        assertEquals(DanmakuTimeline.MAX_VISIBLE, visible.size)
        assertTrue(visible.any { it.id == "hot" }, "高赞条目必须保留，无论它出现得多晚")
        assertTrue(visible.count { it.likes == 0 } == DanmakuTimeline.MAX_VISIBLE - 1)
        // 结果仍按时间升序：高赞虽被保留，位置仍由它的出现时间决定
        assertEquals("hot", visible.last().id)
    }
    @Test
    fun `visibleAt_边界值不抛`() {
        val items = (0 until 30).map { item(1_000 + it * 10, "id$it", likes = 30 - it) }
        DanmakuTimeline.visibleAt(items, 0L, 0L)
        DanmakuTimeline.visibleAt(items, -5L, 1_000L)
        DanmakuTimeline.visibleAt(items, Long.MAX_VALUE / 2, Long.MAX_VALUE / 2)
    }

    // ------------------------------------------------------------ 过滤

    @Test
    fun `过滤_空文本与超长文本被丢弃_首尾空白被裁剪`() {
        val items = listOf(
            item(1_000, "blank", "   "),
            item(2_000, "empty", ""),
            item(3_000, "long", "超".repeat(DanmakuTimeline.MAX_TEXT_LENGTH + 1)),
            item(4_000, "edge", "恰".repeat(DanmakuTimeline.MAX_TEXT_LENGTH)),
            item(5_000, "ok", "  带空白  "),
        )
        val visible = DanmakuTimeline.visibleAt(items, 0L, 20_000L)
        assertEquals(listOf("edge", "ok"), visible.map { it.id })
        assertEquals("带空白", visible[1].text)
        // 原列表未被改动
        assertEquals("  带空白  ", items[4].text)
    }

    @Test
    fun `sanitize_只做过滤与裁剪_不改顺序`() {
        val items = listOf(item(1_000, "a", " x "), item(2_000, "b", ""), item(3_000, "c", "y"))
        assertEquals(listOf("a", "c"), DanmakuTimeline.sanitize(items).map { it.id })
        assertEquals("x", DanmakuTimeline.sanitize(items)[0].text)
        assertEquals(emptyList(), DanmakuTimeline.sanitize(emptyList()))
    }

    @Test
    fun `sanitize_换行与控制字符被压成单行`() {
        // 弹幕是单行滚动文字：条目里夹换行会把一行撑成多行、压住歌词
        val items = listOf(item(1_000, "n", "上排\n下排"), item(2_000, "t", "a\tb"))
        assertEquals(listOf("上排 下排", "a b"), DanmakuTimeline.sanitize(items).map { it.text })
    }
}
