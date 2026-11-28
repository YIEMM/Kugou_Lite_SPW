package cn.spw.kugou.lite.host

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// =====================================================================================
// R-4（审查 agent-24）：feedBridge 轮询等待抽成可注入时钟的纯逻辑函数。
// 真机缺陷 2026-11-28 22:21 快速连切案：慢路径投喂在 AMLL 还没切到本曲时
// 忙等 1.2 秒，期间用户已切下一首，旧代码把歌词喂给了错误的当前曲目。
// 两条路径必须由测试锁定：切歌立即退出（不睡满）/ 等满且仍是本曲才提交。
// =====================================================================================
class FeedBridgeWaitTest {

    @Test
    fun `切歌后立即退出不再睡满`() {
        val sleeps = AtomicInteger(0)
        // 第 2 次复查时 AMLL 已切到别的歌
        var calls = 0
        val visible = LyricsRegistry.waitUntilVisible(
            trackId = "kugou-A",
            pollIntervalMs = 10,
            timeoutMs = 60_000,
            currentUriProvider = { if (++calls >= 2) "kugou-B" else "kugou-A" },
            sleeper = { sleeps.incrementAndGet() },
        )
        assertFalse(visible, "AMLL 已切歌必须立即放弃本轮")
        assertEquals(1, sleeps.get(), "切歌后不得继续睡满（应只复查 1 轮）")
    }

    @Test
    fun `等满且仍是本曲才算可见`() {
        val sleeps = AtomicInteger(0)
        val visible = LyricsRegistry.waitUntilVisible(
            trackId = "kugou-A",
            pollIntervalMs = 10,
            timeoutMs = 100,
            currentUriProvider = { "kugou-A" },
            sleeper = { sleeps.incrementAndGet() },
        )
        assertTrue(visible, "AMLL 一直停在本曲，等满应提交")
        assertTrue(sleeps.get() > 0, "等满路径必须有轮询发生")
    }

    @Test
    fun `currentUri 为 null 视为已切歌`() {
        val visible = LyricsRegistry.waitUntilVisible(
            trackId = "kugou-A",
            pollIntervalMs = 10,
            timeoutMs = 100,
            currentUriProvider = { null },
            sleeper = { },
        )
        assertFalse(visible, "AMLL 无当前曲目（reset/停播）时必须立即放弃")
    }
}
