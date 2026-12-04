package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 封面加载失败后的重试与并发去重（TDD，用户报告：无缓存时偶发不加载封面）。
 *
 * ## 两个叠加根因（读 CoverLoader.load 与 rememberCover 得出）
 *
 * 1. **并发去重把后来者永久丢弃**：load() 里 `if (!inFlight.add(url)) return` ——
 *    同一 URL 已有人在下时，后来者**直接 return 且不调用 onLoaded**。
 *    列表里两行同封面（同专辑）、或重组让 LaunchedEffect 重跑，都会撞上：
 *    先到者成功则他没事，先到者**失败**则后来者永远收不到回调 -> 封面永久空白。
 *
 * 2. **失败后不重试**：rememberCover 只在 bitmap == null 时发起一次 load，
 *    而 LaunchedEffect(url, visible) 的 key 没变就不会重跑。
 *    首次因限流/网络抖动失败 -> 这一行的封面到死都是空的（滚走再滚回也不重试）。
 *
 * 本测试锁定「重试预算」这层纯逻辑（不碰 Compose、不碰网络）。
 */
class CoverLoadRetryTest {

    @Test
    fun `首次失败后允许重试`() {
        val plan = coverRetryPlan(failuresSoFar = 1)
        assertTrue(plan.shouldRetry, "失败一次后应允许重试")
        assertTrue(plan.delayMs > 0, "重试必须带退避延迟，否则会打爆限流")
    }

    @Test
    fun `连续失败达到上限后不再重试`() {
        val plan = coverRetryPlan(failuresSoFar = COVER_MAX_RETRIES)
        assertFalse(plan.shouldRetry, "达到上限必须停手，避免无限重试打爆限流")
    }

    @Test
    fun `退避延迟随失败次数递增`() {
        val first = coverRetryPlan(failuresSoFar = 1).delayMs
        val third = coverRetryPlan(failuresSoFar = 3).delayMs
        assertTrue(third > first, "退避应递增：" + first + " -> " + third)
    }

    @Test
    fun `退避延迟有上限`() {
        val huge = coverRetryPlan(failuresSoFar = COVER_MAX_RETRIES).delayMs
        assertTrue(huge <= COVER_RETRY_MAX_DELAY_MS, "退避不得超过上限，否则用户等太久")
    }

    @Test
    fun `零失败时不需要重试`() {
        assertFalse(coverRetryPlan(failuresSoFar = 0).shouldRetry, "没失败过就没有重试概念")
    }

    @Test
    fun `负数失败次数按零处理`() {
        assertFalse(coverRetryPlan(failuresSoFar = -1).shouldRetry)
    }

    @Test
    fun `并发去重时后来者也应收到回调`() {
        // 旧实现：inFlight 已含该 url -> 直接 return，onLoaded 永不调用。
        // 新约定：返回 attach=true 表示「挂到在途请求上，成功/失败都要回调」。
        assertTrue(coverJoinInFlight(alreadyInFlight = true).attach, "后来者必须挂上在途请求，不能静默丢弃")
        assertFalse(coverJoinInFlight(alreadyInFlight = false).attach, "没有在途请求时由自己发起")
    }

    @Test
    fun `上限常量取值合理`() {
        assertEquals(3, COVER_MAX_RETRIES, "重试上限取 3：普通抖动够用，又不至于打爆限流")
        assertTrue(COVER_RETRY_MAX_DELAY_MS in 1000..10_000)
    }
}
