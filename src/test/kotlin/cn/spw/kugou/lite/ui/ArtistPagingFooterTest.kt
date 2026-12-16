package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 歌手页续拉某一页**失败**之后页脚怎么提示（2026-12-13）。
 *
 * ## 缺陷本体
 *
 * 热门歌曲 / 专辑的续拉失败时把 hasMore 一并清掉，页脚只剩一行「后续加载失败」，
 * 列表停在半截，没有任何办法再拉 —— 只能退出重进。
 *
 * ## 规则
 *
 * 失败的页不算翻过（[detailPageAfterFailedMore]），hasMore 保持真，此时页脚文案必须带
 * 「点击重试」（它就是重试入口）；若确实没有下一页，文案不承诺重试。
 */
class ArtistPagingFooterTest {

    @Test
    fun `失败后仍有下一页：提示带点击重试，页脚就是重试入口`() {
        val text = artistMoreFailedHint(loaded = 30, unit = "首", loadError = "网络请求失败", hasMore = true)
        assertEquals("已加载 30 首，后续加载失败：网络请求失败，点击重试", text)
    }

    @Test
    fun `失败后已没有下一页：只提示失败，不承诺重试`() {
        val text = artistMoreFailedHint(loaded = 30, unit = "张", loadError = "网络请求失败", hasMore = false)
        assertEquals("已加载 30 张，后续加载失败：网络请求失败", text)
        assertFalse(text.contains("点击重试"))
    }

    @Test
    fun `失败提示跟着 hasMore 走：同一条规则对歌曲与专辑都成立`() {
        // 歌手页两个续拉回调共用同一条结论（失败的页不算翻过，hasMore 保持真）和同一条文案规则。
        val step = detailPageAfterFailedMore(pageBeforeRequest = 1)
        assertEquals(1, step.page)
        assertTrue(step.hasMore)
        val songHint = artistMoreFailedHint(loaded = 30, unit = "首", loadError = "x", hasMore = step.hasMore)
        val albumHint = artistMoreFailedHint(loaded = 30, unit = "张", loadError = "x", hasMore = step.hasMore)
        assertTrue(songHint.endsWith("，点击重试"))
        assertTrue(albumHint.endsWith("，点击重试"))
    }
}
