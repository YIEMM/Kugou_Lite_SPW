package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 点歌防抖（真机缺陷 2026-11-28 21:52 案的 D3 方向）。
 *
 * 同一次点击被 Compose 重组触发两次回调（21:52:36.058 与 .188 两条「点歌」
 * 日志），两条完整流水线并发跑：重复取流、重复下载 24MB、并发收尾互相删
 * 文件（见 AudioCacheSingleFlightTest）、重复建队。组件层无法可靠根治重组
 * 重复回调，按 lead 要求做**幂等**：同一（队列签名, 下标）在窗口期内只放行
 * 一次。
 */
class PickGuardTest {

    @Test
    fun `窗口期内同一首歌的重复点击只放行一次`() {
        val key = "queue-abc:3"
        assertTrue(PickGuard.shouldProceed(key, nowMs = 1_000), "首次点击必须放行")
        assertFalse(PickGuard.shouldProceed(key, nowMs = 1_500), "窗口内重复点击必须拦下")
        assertFalse(PickGuard.shouldProceed(key, nowMs = 1_799), "窗口边界内仍拦")
    }

    @Test
    fun `窗口过期后同一首歌可以再次点播`() {
        val key = "queue-xyz:0"
        assertTrue(PickGuard.shouldProceed(key, nowMs = 2_000))
        assertTrue(PickGuard.shouldProceed(key, nowMs = 2_000 + PickGuard.WINDOW_MS), "过窗后重新放行")
    }

    @Test
    fun `不同歌曲互不影响`() {
        assertTrue(PickGuard.shouldProceed("q:0", nowMs = 1_000))
        assertTrue(PickGuard.shouldProceed("q:1", nowMs = 1_010), "不同下标不互斥")
        assertTrue(PickGuard.shouldProceed("other:0", nowMs = 1_020), "不同队列不互斥")
    }
}
