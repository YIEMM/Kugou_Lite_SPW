package cn.spw.kugou.lite.host

/**
 * G15 播放历史上报——纯逻辑判定测试。
 *
 * 规格（lead 指令）：阈值 10~300s 默认 60；0=禁用；播放时长按采样累计、暂停不累计；
 * 同会话同曲只上报一次；上报走 mock 桥（reportFn 注入），不真连网络。
 * 二轮审查追加：mixsongid 由调用方从 Song 层解析后传入（onSample 新参数）；
 * album_audio_id 型曲目走 skip() 永久跳过（不可重试终态），与瞬态失败区分。
 */
class ListenReporterTest {

    private fun reporter(
        thresholdSec: Int = 60,
        reportFn: (mixsongid: String, durationMs: Long) -> Boolean = { _, _ -> true },
    ): ListenReporter = ListenReporter(
        thresholdSec = thresholdSec,
        reportFn = reportFn,
    )

    @org.junit.jupiter.api.Test
    fun `累计达到阈值即上报一次 end 事件`() {
        val reported = mutableListOf<Pair<String, Long>>()
        val r = reporter(thresholdSec = 60) { id, d -> reported.add(id to d); true }
        // 9 次采样 × 7s = 63s ≥ 60s → 第 9 次触发，报实际累计 63s（非凑整值）
        repeat(9) { r.onSample("kugou-1", mixsongid = "123", playing = true, deltaMs = 7_000L) }
        org.junit.jupiter.api.Assertions.assertEquals(listOf("123" to 63_000L), reported)
    }

    @org.junit.jupiter.api.Test
    fun `暂停采样不累计时长`() {
        val r = reporter(thresholdSec = 60)
        repeat(5) { r.onSample("kugou-1", "123", playing = true, deltaMs = 7_000L) }
        repeat(20) { r.onSample("kugou-1", "123", playing = false, deltaMs = 7_000L) } // 暂停 140s 不计
        org.junit.jupiter.api.Assertions.assertFalse(r.reportedOnce("kugou-1"))
    }

    @org.junit.jupiter.api.Test
    fun `同会话同曲只上报一次`() {
        var calls = 0
        val r = reporter(thresholdSec = 10) { _, _ -> calls++; true }
        repeat(3) { r.onSample("kugou-9", "456", playing = true, deltaMs = 6_000L) } // 18s ≥ 10s 触发
        repeat(10) { r.onSample("kugou-9", "456", playing = true, deltaMs = 6_000L) } // 继续播不再触发
        org.junit.jupiter.api.Assertions.assertEquals(1, calls)
    }

    @org.junit.jupiter.api.Test
    fun `阈值为 0 完全禁用`() {
        var calls = 0
        val r = reporter(thresholdSec = 0) { _, _ -> calls++; true }
        repeat(100) { r.onSample("kugou-2", "789", playing = true, deltaMs = 5_000L) }
        org.junit.jupiter.api.Assertions.assertEquals(0, calls)
    }

    @org.junit.jupiter.api.Test
    fun `切歌后各自独立计数与一次性`() {
        var calls = 0
        val r = reporter(thresholdSec = 10) { _, _ -> calls++; true }
        repeat(2) { r.onSample("kugou-a", "1", playing = true, deltaMs = 6_000L) } // a 达标
        repeat(2) { r.onSample("kugou-b", "2", playing = true, deltaMs = 6_000L) } // b 达标
        repeat(2) { r.onSample("kugou-a", "1", playing = true, deltaMs = 6_000L) } // a 已报过不再报
        org.junit.jupiter.api.Assertions.assertEquals(2, calls)
    }

    @org.junit.jupiter.api.Test
    fun `上报失败允许下次达到阈值重试`() {
        var calls = 0
        val r = reporter(thresholdSec = 10) { _, _ -> calls++; false } // 桥失败
        repeat(2) { r.onSample("kugou-c", "3", playing = true, deltaMs = 6_000L) } // 触发但失败
        repeat(1) { r.onSample("kugou-c", "3", playing = true, deltaMs = 6_000L) } // 未成功不锁一次性
        org.junit.jupiter.api.Assertions.assertEquals(2, calls)
    }

    @org.junit.jupiter.api.Test
    fun `阈值边界恰好等于阈值触发`() {
        var calls = 0
        val r = reporter(thresholdSec = 60) { _, _ -> calls++; true }
        repeat(6) { r.onSample("kugou-d", "4", playing = true, deltaMs = 10_000L) } // 恰 60s
        org.junit.jupiter.api.Assertions.assertEquals(1, calls)
    }

    // ---------------- 二轮审查：skip 终态与瞬态失败分路 ----------------

    @org.junit.jupiter.api.Test
    fun `skip 后永久不再上报且不重试`() {
        var calls = 0
        val r = reporter(thresholdSec = 10) { _, _ -> calls++; true }
        assertTrue(r.skip("kugou-x"), "首次 skip 返回 true（调用方据此只 INFO 一条）")
        assertFalse(r.skip("kugou-x"), "重复 skip 返回 false（不刷屏）")
        repeat(20) { r.onSample("kugou-x", "9", playing = true, deltaMs = 6_000L) }
        assertEquals(0, calls, "skip 是不可重试终态：凑够阈值也不得上报")
        assertTrue(r.reportedOnce("kugou-x"))
    }

    @org.junit.jupiter.api.Test
    fun `skip 与上报互不干扰不同曲目`() {
        var calls = 0
        val r = reporter(thresholdSec = 10) { _, _ -> calls++; true }
        r.skip("kugou-bad")
        repeat(2) { r.onSample("kugou-good", "10", playing = true, deltaMs = 6_000L) }
        assertEquals(1, calls, "被跳过的曲目不影响其他曲目正常上报")
    }

    private fun assertTrue(v: Boolean, msg: String? = null) = org.junit.jupiter.api.Assertions.assertTrue(v, msg)
    private fun assertFalse(v: Boolean, msg: String? = null) = org.junit.jupiter.api.Assertions.assertFalse(v, msg)
    private fun assertEquals(e: Any?, a: Any?, msg: String? = null) = org.junit.jupiter.api.Assertions.assertEquals(e, a, msg)
}