package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.SearchResult
import cn.spw.kugou.lite.sidecar.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 搜索单曲 tab 分页纯逻辑的回归测试（TDD 先行，Task 2）。
 *
 * ## 锁定四条规则
 *
 * 1. **下一页页码 = 已请求过的页数 + 1**。刻意不用 MD3 kugou_provider.dart:863
 *    的「本地条数 ~/ 30 + 1」整除法：酷狗服务端对 pagesize 有内部上限、可能少回
 *    （PlaylistPagingTest 记录过请求 50 只回 48 的实例），本地条数整除会在少回的页上
 *    算错页码、反复重拉同一页。服务端 page=N 就回第 N 页窗口，按「请求过几页」记账
 *    不会错位。
 * 2. **hash 去重合并**：翻页边界的服务端窗口可能重叠，同 hash 只保留首次出现，
 *    原列表顺序不动（不打断滚动位置）。hash 为空的歌无法标识身份，直接保留。
 * 3. **total 终止判定**：已加载数 ≥ 服务端 total 或本页为空 → 到底。
 *    total 未知（0）也停止 —— 与歌单续拉（QueueExtend.hasMorePages「未知但有数据
 *    就继续试」）不同：搜索页 footer 常驻视口会自动反复触发，「未知就继续」在这里
 *    等于死循环拉取；而 /search 有歌时必回 total（KugouApi.search 缺省用 songs.size
 *    兜底），total=0 只可能是空页。
 * 4. **footer 几何判定**：footer 顶部进入视口（含 200px 提前量）即触发，与
 *    MD3 search_page.dart L597 的 maxScrollExtent-200 同一数值。
 */
class SearchPagingTest {

    private fun song(hash: String, title: String = "歌") = Song(
        fileName = title,
        title = title,
        singer = "歌手",
        hash = hash,
        durationSec = 180,
        imageUrl = null,
        fileSize = 0,
        payType = 0,
        albumName = null,
    )

    // ------------------------------------------------ 下一页页码

    @Test
    fun `已请求1页则下一页是2`() {
        assertEquals(2, searchNextPage(1))
    }

    @Test
    fun `已请求3页则下一页是4`() {
        assertEquals(4, searchNextPage(3))
    }

    @Test
    fun `非法入参按未请求过处理`() {
        assertEquals(1, searchNextPage(0))
        assertEquals(1, searchNextPage(-3))
    }

    // ------------------------------------------------ hash 去重合并

    @Test
    fun `新歌按原顺序追加到尾部`() {
        val existing = listOf(song("h1", "A"), song("h2", "B"))
        val batch = listOf(song("h3", "C"), song("h4", "D"))
        val merged = searchMergeSongs(existing, batch)
        assertEquals(listOf("A", "B", "C", "D"), merged.map { it.title })
    }

    @Test
    fun `同hash的歌只保留首次出现`() {
        val existing = listOf(song("h1", "A"), song("h2", "B"))
        val batch = listOf(song("h2", "B重复"), song("h3", "C"))
        val merged = searchMergeSongs(existing, batch)
        assertEquals(listOf("A", "B", "C"), merged.map { it.title })
    }

    @Test
    fun `原列表不被改写且顺序保留`() {
        val existing = listOf(song("h1", "A"), song("h2", "B"))
        val merged = searchMergeSongs(existing, listOf(song("h3", "C")))
        assertEquals(listOf("A", "B", "C"), merged.map { it.title })
        // 纯函数：入参列表本身不能被改
        assertEquals(2, existing.size)
    }

    @Test
    fun `空hash无法标识身份直接保留`() {
        val existing = listOf(song("h1", "A"))
        val batch = listOf(song("", "无hash"), song("", "无hash2"))
        val merged = searchMergeSongs(existing, batch)
        assertEquals(3, merged.size)
    }

    @Test
    fun `整批重复时结果等于原列表`() {
        val existing = listOf(song("h1", "A"), song("h2", "B"))
        val merged = searchMergeSongs(existing, listOf(song("h1", "A撇"), song("h2", "B撇")))
        assertEquals(2, merged.size)
        assertEquals(listOf("A", "B"), merged.map { it.title })
    }

    @Test
    fun `空批次原样返回`() {
        val existing = listOf(song("h1", "A"))
        assertEquals(existing, searchMergeSongs(existing, emptyList()))
    }

    // ------------------------------------------------ total 终止判定

    @Test
    fun `未拉满total时还有下一页`() {
        assertTrue(searchHasMore(total = 120, loaded = 30))
        assertTrue(searchHasMore(total = 31, loaded = 30))
    }

    @Test
    fun `已拉满total时到底`() {
        assertFalse(searchHasMore(total = 30, loaded = 30))
    }

    @Test
    fun `超过total时视为到底`() {
        assertFalse(searchHasMore(total = 100, loaded = 130))
    }

    @Test
    fun `total未知时停止防死循环`() {
        assertFalse(searchHasMore(total = 0, loaded = 30))
    }

    @Test
    fun `空页停止`() {
        assertFalse(searchHasMore(total = 100, loaded = 0))
    }

    // ------------------------------------------------ 空响应收敛（lead 裁决 A）

    @Test
    fun `上游返回null必须显式报错不能当空页`() {
        // null = 登录失效/网络层失败，与「没有数据」是两回事：
        // 报错走 onFailure 让 footer 显示「点击重试」，分页记账不推进、可重试
        val e = assertFailsWith<IllegalStateException> { searchPageOrError(null) }
        assertTrue(e.message!!.contains("无响应"))
    }

    @Test
    fun `非空响应原样透传`() {
        val r = SearchResult(listOf(song("h1")), total = 30)
        assertEquals(r, searchPageOrError(r))
    }

    // ------------------------------------------------ footer 几何判定

    @Test
    fun `footer进入视口含提前量即触发`() {
        // 视口高 800px，提前量 200px：footer 顶部在 950px（视口底缘下方 150px）就该触发
        assertTrue(searchFooterReached(footerY = 950f, rootHeightPx = 800))
        assertTrue(searchFooterReached(footerY = 800f, rootHeightPx = 800))
    }

    @Test
    fun `footer远在视口外不触发`() {
        assertFalse(searchFooterReached(footerY = 1500f, rootHeightPx = 800))
    }

    @Test
    fun `视口高度非法时不触发`() {
        assertFalse(searchFooterReached(footerY = 0f, rootHeightPx = 0))
        assertFalse(searchFooterReached(footerY = 0f, rootHeightPx = -1))
    }

    // ------------------------------------------------ 翻页回包的过期判定（2026-12-12）

    @Test
    fun `同一轮搜索的翻页回包不过期`() {
        assertFalse(searchPageIsStale(requestGen = 3, currentGen = 3))
    }

    /**
     * 缺陷本体：旧关键词的翻页**失败**在新关键词搜索之后才到达。此前只有成功分支
     * 比对关键词，失败无条件落地 → 新关键词头上出现「加载失败，点击重试」，
     * 而且它的自动翻页被这个错误挡住（错误非空时触发器直接返回）。
     */
    @Test
    fun `换了关键词之后旧关键词的翻页回包过期`() {
        // 第 1 轮搜「A」并翻页（轮次 1）→ 改搜「B」（轮次 2）→ A 的回包到达
        assertTrue(searchPageIsStale(requestGen = 1, currentGen = 2))
    }

    @Test
    fun `同一个关键词重新搜索后上一轮的翻页回包也过期`() {
        // 搜「A」（轮次 5）→ 翻页在途 → 回车重搜「A」（轮次 6）
        assertTrue(searchPageIsStale(requestGen = 5, currentGen = 6))
    }
}
