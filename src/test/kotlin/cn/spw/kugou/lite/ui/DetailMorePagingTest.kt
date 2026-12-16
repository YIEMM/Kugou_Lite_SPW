package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 详情页「加载更多」某一页**失败**之后页码和「还有没有下一页」怎么记（2026-12-13）。
 *
 * ## 缺陷本体
 *
 * 歌单 / 广场 / 专辑 / 榜单详情的续拉不区分成败：这一页失败（抛异常，或接口回 failed=true 的空页）
 * 也照样把页码加一，再按「这页 0 条」判成到底。一次网络抖动就让列表半截结束：
 * 「加载更多」按钮随 hasMore 一起消失，头部还写着「声明 122 首」，用户没有办法续拉。
 *
 * ## 规则
 *
 * 失败的页不算「翻过」：页码停在失败之前，hasMore 保持真 —— 留着的「加载更多」就是重试入口，
 * 点下去请求的还是刚才失败的那一页。
 */
class DetailMorePagingTest {

    @Test
    fun `第 2 页失败：页码停在 1，下次仍请求第 2 页`() {
        assertEquals(1, detailPageAfterFailedMore(pageBeforeRequest = 1).page)
    }

    @Test
    fun `第 2 页失败：仍算还有下一页，加载更多按钮留着当重试入口`() {
        assertTrue(detailPageAfterFailedMore(pageBeforeRequest = 1).hasMore)
    }

    @Test
    fun `翻了很多页之后失败：页码同样不前进`() {
        val step = detailPageAfterFailedMore(pageBeforeRequest = 7)
        assertEquals(7, step.page)
        assertFalse(step.page == 8)
        assertTrue(step.hasMore)
    }
}
