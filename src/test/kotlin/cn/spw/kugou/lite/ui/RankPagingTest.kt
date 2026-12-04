package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 榜单详情「一次拉全」分页判定的回归测试（TDD 先行，P1 榜单拉全）。
 *
 * ## 为什么榜单不能照抄搜索/歌单的分页判据
 *
 * - **搜索**有服务端 `total`，已加载 ≥ total 即停（[searchHasMore]）；
 * - **歌单**有 `list_info.count`，但含版权屏蔽占位，要按「翻过的位置」算
 *   （[hasMoreAfterPage]）；
 * - **榜单**（`/rank/audio`）实测**不返回可信 total**，而且榜单是有限长度
 *   （TOP500 = 500 首）。所以只能按「本页是否满页」续拉 —— 满页说明后面
 *   大概率还有；不满页说明服务端已经给到底了。
 *
 * 只用「满页」一条还不够：满页但已经攒够上限（TOP500 的 500 首）时继续拉
 * 就是无意义请求，甚至会撞上服务端对超大页的截断/频控。所以再用 [cap]
 * 兜底 —— 上限是榜单的**天然终止条件**。
 *
 * 这些边界（空批 / cap 为 0 / 负数 / 服务端多回）以前没有函数承载，
 * 只能靠 UI 里散落的 if 判断，改一处漏一处，因此抽成纯函数钉住。
 */
class RankPagingTest {

    // ------------------------------------------------ 满页续拉

    @Test
    fun `满页且未到上限则续拉`() {
        assertTrue(
            rankSongsHasMore(loadedCount = 50, pageSize = 50, lastBatchSize = 50, cap = 500),
            "第 1 页满 50 首、上限 500，必须继续拉",
        )
    }

    @Test
    fun `首屏就拿到 50 首应继续`() {
        // 首屏之前一手都没拉过：loaded 与 lastBatch 相等是常态
        assertTrue(rankSongsHasMore(loadedCount = 50, pageSize = 50, lastBatchSize = 50, cap = RANK_TOP_CAP))
    }

    // ------------------------------------------------ 不满页停

    @Test
    fun `不满页即到底`() {
        // 服务端只回 37 首（< 50）：说明这是最后一页
        assertFalse(rankSongsHasMore(loadedCount = 87, pageSize = 50, lastBatchSize = 37, cap = 500))
    }

    @Test
    fun `服务端多回也算满页继续`() {
        // 容错：某些上游按 pagesize 放宽返回（> pageSize），照样视为「有下一页」
        assertTrue(rankSongsHasMore(loadedCount = 120, pageSize = 50, lastBatchSize = 60, cap = 500))
    }

    // ------------------------------------------------ 空批停

    @Test
    fun `空批立即停`() {
        // 空页是唯一的「铁证到底」信号，必须停，否则死循环
        assertFalse(rankSongsHasMore(loadedCount = 50, pageSize = 50, lastBatchSize = 0, cap = 500))
    }

    @Test
    fun `首屏空批也不拉`() {
        assertFalse(rankSongsHasMore(loadedCount = 0, pageSize = 50, lastBatchSize = 0, cap = 500))
    }

    // ------------------------------------------------ 上限（TOP500 场景）

    @Test
    fun `达到 500 上限必须停`() {
        // TOP500：满页但已经攒够 500 首，再拉就超纲
        assertFalse(rankSongsHasMore(loadedCount = 500, pageSize = 50, lastBatchSize = 50, cap = 500))
    }

    @Test
    fun `超过上限同样停`() {
        // 服务端窗口重叠/去重失效都可能让 loaded 冲过 cap，也必须停
        assertFalse(rankSongsHasMore(loadedCount = 530, pageSize = 50, lastBatchSize = 50, cap = 500))
    }

    @Test
    fun `距上限还差一页则继续`() {
        // 450 + 满页 50 = 500，正好够到上限，这一页应该拉
        assertTrue(rankSongsHasMore(loadedCount = 450, pageSize = 50, lastBatchSize = 50, cap = 500))
    }

    // ------------------------------------------------ 异常值

    @Test
    fun `cap 为 0 视为不要数据`() {
        assertFalse(rankSongsHasMore(loadedCount = 0, pageSize = 50, lastBatchSize = 50, cap = 0))
    }

    @Test
    fun `cap 为负数视为不要数据`() {
        assertFalse(rankSongsHasMore(loadedCount = 10, pageSize = 50, lastBatchSize = 50, cap = -1))
    }

    @Test
    fun `pageSize 非法不拉`() {
        assertFalse(rankSongsHasMore(loadedCount = 50, pageSize = 0, lastBatchSize = 50, cap = 500))
        assertFalse(rankSongsHasMore(loadedCount = 50, pageSize = -10, lastBatchSize = 50, cap = 500))
    }

    @Test
    fun `loadedCount 为负不拉`() {
        // 记账出错时宁可停下（保留已加载部分），也不要发出不可控的请求
        assertFalse(rankSongsHasMore(loadedCount = -1, pageSize = 50, lastBatchSize = 50, cap = 500))
    }

    @Test
    fun `lastBatchSize 为负不拉`() {
        assertFalse(rankSongsHasMore(loadedCount = 50, pageSize = 50, lastBatchSize = -5, cap = 500))
    }

    // ------------------------------------------------ 上限推导：声明曲目数 → cap

    @Test
    fun `声明曲目数小于默认上限时以声明数为准`() {
        // 榜单列表页给了 songcount（如 100），没必要为了 500 一直拉空页
        assertEquals(100, rankSongsCap(declaredCount = 100))
    }

    @Test
    fun `声明曲目数超过 500 时封顶到 500`() {
        // TOP500 这类榜单：列表页 songcount 可能报 500，甚至更多；对外一律封顶
        assertEquals(RANK_TOP_CAP, rankSongsCap(declaredCount = 800))
    }

    @Test
    fun `声明曲目数未知时用默认上限`() {
        assertEquals(RANK_TOP_CAP, rankSongsCap(declaredCount = 0))
        assertEquals(RANK_TOP_CAP, rankSongsCap(declaredCount = -3))
    }

    // ------------------------------------------------ 服务端总数（有才信）

    @Test
    fun `有服务端总数时以它为准续拉`() {
        // 第 1 页满 50 首，但服务端说共有 120 首 → 继续
        assertTrue(
            rankSongsHasMore(
                loadedCount = 50, pageSize = 50, lastBatchSize = 50, cap = 500, serverTotal = 120,
            ),
        )
    }

    @Test
    fun `已加载够服务端总数就停`() {
        assertFalse(
            rankSongsHasMore(
                loadedCount = 120, pageSize = 50, lastBatchSize = 50, cap = 500, serverTotal = 120,
            ),
        )
    }

    @Test
    fun `服务端总数优先于满页判定`() {
        // 不满页但总数说还有：仍然继续（服务端窗口可能少回）
        assertTrue(
            rankSongsHasMore(
                loadedCount = 40, pageSize = 50, lastBatchSize = 40, cap = 500, serverTotal = 120,
            ),
        )
    }

    @Test
    fun `上限仍然优先于服务端总数`() {
        // 声称 800 首，但 UI 上限是 500（TOP500），到 500 必须停
        assertFalse(
            rankSongsHasMore(
                loadedCount = 500, pageSize = 50, lastBatchSize = 50, cap = 500, serverTotal = 800,
            ),
        )
    }

    // ------------------------------------------------ 原始条数（屏蔽占位）

    @Test
    fun `按原始条数判满页避免被屏蔽占位误导`() {
        // 请求 50 条，4 条是屏蔽占位，只解析出 46 首。
        // 若用「解析条数 < 50 → 到底」就会提前停；按原始 50 条判满页才对。
        assertTrue(
            rankSongsHasMore(loadedCount = 46, pageSize = 50, lastBatchSize = 50, cap = 500),
            "原始 50 条仍是满页，必须继续",
        )
    }

    // ------------------------------------------------ 进度文案

    @Test
    fun `进度文案显示已加载与上限`() {
        assertEquals("已加载 120/500 首", rankProgressText(loaded = 120, cap = RANK_TOP_CAP))
    }

    @Test
    fun `进度文案不显示负数`() {
        assertEquals("已加载 0/500 首", rankProgressText(loaded = -8, cap = RANK_TOP_CAP))
    }
}
