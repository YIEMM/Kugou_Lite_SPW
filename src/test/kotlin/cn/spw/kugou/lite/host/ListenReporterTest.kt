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
        clock: () -> Long = { System.currentTimeMillis() },
        startFn: (mixsongid: String) -> Boolean = { _ -> true },
    ): ListenReporter = ListenReporter(
        thresholdSec = thresholdSec,
        reportFn = reportFn,
        clock = clock,
        startFn = startFn,
    )

    // ---------------- 2026-12-06 增：start 事件（用户报「上报成功但历史看不到」） ----------------
    // 诊断：MD3（实证可进历史）报 start+end 成对开会话；我们只发孤 end，服务端
    // 接受（status 1）但不记账。新契约：每曲目首个播放采样先发 start（一次），
    // 失败不重试（MD3 同款），end 照旧。

    @org.junit.jupiter.api.Test
    fun `首个播放采样发一次 start`() {
        val starts = mutableListOf<String>()
        val r = reporter(thresholdSec = 60, startFn = { id -> starts.add(id); true })
        repeat(5) { r.onSample("kugou-1", "123", playing = true, deltaMs = 7_000L) }
        org.junit.jupiter.api.Assertions.assertEquals(listOf("123"), starts, "start 只发一次，且在首次播放采样")
    }

    @org.junit.jupiter.api.Test
    fun `start 失败不影响后续 end 上报`() {
        var ends = 0
        val r = reporter(thresholdSec = 10, reportFn = { _, _ -> ends++; true }, startFn = { _ -> false })
        repeat(2) { r.onSample("kugou-1", "123", playing = true, deltaMs = 6_000L) }
        assertEquals(1, ends, "start 失败不阻断 end")
        assertTrue(r.reportedOnce("kugou-1"))
    }

    @org.junit.jupiter.api.Test
    fun `暂停采样不发 start`() {
        var starts = 0
        val r = reporter(thresholdSec = 60, startFn = { _ -> starts++; true })
        r.onSample("kugou-1", "123", playing = false, deltaMs = 7_000L)
        assertEquals(0, starts, "非播放采样不 start")
    }

    @org.junit.jupiter.api.Test
    fun `skip 过的曲目不发 start`() {
        var starts = 0
        val r = reporter(thresholdSec = 60, startFn = { _ -> starts++; true })
        r.skip("kugou-bad")
        repeat(3) { r.onSample("kugou-bad", "123", playing = true, deltaMs = 7_000L) }
        assertEquals(0, starts, "永久跳过的曲目不 start")
    }

    @org.junit.jupiter.api.Test
    fun `不同曲目各自 start 一次`() {
        val starts = mutableListOf<String>()
        val r = reporter(thresholdSec = 60, startFn = { id -> starts.add(id); true })
        r.onSample("kugou-1", "11", playing = true, deltaMs = 1_000L)
        r.onSample("kugou-1", "11", playing = true, deltaMs = 1_000L)
        r.onSample("kugou-2", "22", playing = true, deltaMs = 1_000L)
        org.junit.jupiter.api.Assertions.assertEquals(listOf("11", "22"), starts)
    }

    @org.junit.jupiter.api.Test
    fun `阈值 0 禁用时不发 start`() {
        var starts = 0
        val r = reporter(thresholdSec = 0, startFn = { _ -> starts++; true })
        r.onSample("kugou-1", "123", playing = true, deltaMs = 7_000L)
        assertEquals(0, starts, "禁用 = 完全不采样")
    }

    @org.junit.jupiter.api.Test
    fun `累计达到阈值即上报一次 end 事件`() {
        val reported = mutableListOf<Pair<String, Long>>()
        val r = reporter(thresholdSec = 60, reportFn = { id, d -> reported.add(id to d); true } )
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
        val r = reporter(thresholdSec = 10, reportFn = { _, _ -> calls++; true } )
        repeat(3) { r.onSample("kugou-9", "456", playing = true, deltaMs = 6_000L) } // 18s ≥ 10s 触发
        repeat(10) { r.onSample("kugou-9", "456", playing = true, deltaMs = 6_000L) } // 继续播不再触发
        org.junit.jupiter.api.Assertions.assertEquals(1, calls)
    }

    @org.junit.jupiter.api.Test
    fun `阈值为 0 完全禁用`() {
        var calls = 0
        val r = reporter(thresholdSec = 0, reportFn = { _, _ -> calls++; true } )
        repeat(100) { r.onSample("kugou-2", "789", playing = true, deltaMs = 5_000L) }
        org.junit.jupiter.api.Assertions.assertEquals(0, calls)
    }

    @org.junit.jupiter.api.Test
    fun `切歌后各自独立计数与一次性`() {
        var calls = 0
        val r = reporter(thresholdSec = 10, reportFn = { _, _ -> calls++; true } )
        repeat(2) { r.onSample("kugou-a", "1", playing = true, deltaMs = 6_000L) } // a 达标
        repeat(2) { r.onSample("kugou-b", "2", playing = true, deltaMs = 6_000L) } // b 达标
        repeat(2) { r.onSample("kugou-a", "1", playing = true, deltaMs = 6_000L) } // a 已报过不再报
        org.junit.jupiter.api.Assertions.assertEquals(2, calls)
    }

    @org.junit.jupiter.api.Test
    fun `上报失败允许下次达到阈值重试`() {
        var calls = 0
        var now = 0L
        val r = reporter(thresholdSec = 10, reportFn = { _, _ -> calls++; false }, clock = { now })
        r.onSample("kugou-c", "3", playing = true, deltaMs = 12_000L) // 达标即试（calls=1）
        now += 2_000L // 走过首档退避
        r.onSample("kugou-c", "3", playing = true, deltaMs = 0L) // 未成功不锁一次性（calls=2）
        org.junit.jupiter.api.Assertions.assertEquals(2, calls)
    }

    @org.junit.jupiter.api.Test
    fun `阈值边界恰好等于阈值触发`() {
        var calls = 0
        val r = reporter(thresholdSec = 60, reportFn = { _, _ -> calls++; true } )
        repeat(6) { r.onSample("kugou-d", "4", playing = true, deltaMs = 10_000L) } // 恰 60s
        org.junit.jupiter.api.Assertions.assertEquals(1, calls)
    }

    // ---------------- 二轮审查：skip 终态与瞬态失败分路 ----------------

    @org.junit.jupiter.api.Test
    fun `skip 后永久不再上报且不重试`() {
        var calls = 0
        val r = reporter(thresholdSec = 10, reportFn = { _, _ -> calls++; true } )
        assertTrue(r.skip("kugou-x"), "首次 skip 返回 true（调用方据此只 INFO 一条）")
        assertFalse(r.skip("kugou-x"), "重复 skip 返回 false（不刷屏）")
        repeat(20) { r.onSample("kugou-x", "9", playing = true, deltaMs = 6_000L) }
        assertEquals(0, calls, "skip 是不可重试终态：凑够阈值也不得上报")
        assertTrue(r.reportedOnce("kugou-x"))
    }

    @org.junit.jupiter.api.Test
    fun `skip 与上报互不干扰不同曲目`() {
        var calls = 0
        val r = reporter(thresholdSec = 10, reportFn = { _, _ -> calls++; true } )
        r.skip("kugou-bad")
        repeat(2) { r.onSample("kugou-good", "10", playing = true, deltaMs = 6_000L) }
        assertEquals(1, calls, "被跳过的曲目不影响其他曲目正常上报")
    }

    private fun assertTrue(v: Boolean, msg: String? = null) = org.junit.jupiter.api.Assertions.assertTrue(v, msg)
    private fun assertFalse(v: Boolean, msg: String? = null) = org.junit.jupiter.api.Assertions.assertFalse(v, msg)
    private fun assertEquals(e: Any?, a: Any?, msg: String? = null) = org.junit.jupiter.api.Assertions.assertEquals(e, a, msg)

    // ---------------- G15 打磨：失败重试指数退避（真机 02:55 复测后） ----------------

    @org.junit.jupiter.api.Test
    fun `失败后按指数退避拒绝过密重试`() {
        // 真机日志：16 秒内重试 25 次（每轮询周期 700ms 一次）——仓库注释自证
        // 酷狗频控 4 秒 20+ 次即全挂。新语义：失败后 2s→4s→8s→15s（封顶），
        // 退避窗口内的采样只累计时长、不发起上报。
        var calls = 0
        var now = 0L
        val r = reporter(thresholdSec = 10, reportFn = { _, _ -> calls++; false }, clock = { now })
        r.onSample("kugou-r", "1", playing = true, deltaMs = 12_000L)
        assertEquals(1, calls, "首次达到阈值立即尝试")
        // 退避序列 2s/4s/8s/15s：窗口内的尝试应被拒绝
        assertFalse(r.shouldAttemptNow(), "2s 退避未到不重试")
        now += 2_000L
        assertTrue(r.shouldAttemptNow(), "2s 退避到点可重试（第 2 次）")
        r.onSample("kugou-r", "1", playing = true, deltaMs = 0L)
        assertEquals(2, calls)
        assertFalse(r.shouldAttemptNow(), "第 2 次失败后 4s 退避未到不重试")
        now += 4_000L
        assertTrue(r.shouldAttemptNow(), "4s 到点可重试（第 3 次）")
        r.onSample("kugou-r", "1", playing = true, deltaMs = 0L)
        assertEquals(3, calls)
        assertFalse(r.shouldAttemptNow(), "第 3 次失败后 8s 退避未到")
        now += 8_000L
        assertTrue(r.shouldAttemptNow(), "8s 到点（第 4 次）")
        r.onSample("kugou-r", "1", playing = true, deltaMs = 0L)
        assertEquals(4, calls)
        assertFalse(r.shouldAttemptNow(), "第 4 次失败后 15s 退避未到")
        now += 15_000L
        assertTrue(r.shouldAttemptNow(), "15s 到点（第 5 次，封顶档）")
        r.onSample("kugou-r", "1", playing = true, deltaMs = 0L)
        assertEquals(5, calls)
        // 封顶：之后每次失败仍只等 15s
        assertFalse(r.shouldAttemptNow(), "封顶后仍 15s")
        now += 15_000L
        assertTrue(r.shouldAttemptNow())
    }

    @org.junit.jupiter.api.Test
    fun `成功后退避重置`() {
        var now = 0L
        var fail = true
        val r = reporter(thresholdSec = 10, reportFn = { _, _ -> !fail }, clock = { now })
        r.onSample("kugou-s", "1", playing = true, deltaMs = 12_000L) // 失败（calls=1）
        assertFalse(r.shouldAttemptNow(), "失败后退避窗口生效")
        now += 2_000L
        assertTrue(r.shouldAttemptNow(), "走完退避可再试")
        fail = false // 恢复正常：这次上报成功
        r.onSample("kugou-s", "1", playing = true, deltaMs = 0L) // 成功 → 一次性锁
        assertTrue(r.reportedOnce("kugou-s"), "成功后锁一次性")
        // 成功后下一首全新曲目：退避已重置，立即可试
        r.onSample("kugou-s2", "9", playing = true, deltaMs = 12_000L)
        assertTrue(r.reportedOnce("kugou-s2"), "退避状态已清，新曲达标即报")
    }

    // ---------------- 2026-12-06 增：inBackoff（误导日志修复的判定依据） ----------------
    // 旧调用方拿 !reportedOnce(id) 当失败依据 → 每曲在时长没攒够时也打一条
    // 「未确认成功（保留累计值…重试）」。新契约：只有真实尝试且失败才算重试态。

    @org.junit.jupiter.api.Test
    fun `inBackoff 只在真实失败后为真`() {
        var now = 0L
        var fail = true
        val r = reporter(thresholdSec = 10, reportFn = { _, _ -> !fail }, clock = { now })
        assertFalse(r.inBackoff(), "未尝试过 = 不在重试态（未达阈值的静默不是失败）")
        r.onSample("kugou-1", "1", playing = true, deltaMs = 3_000L) // 3s < 10s，还没到阈值
        assertFalse(r.inBackoff(), "未达阈值的采样不产生失败")
        r.onSample("kugou-1", "1", playing = true, deltaMs = 9_000L) // 12s ≥ 10s → 尝试 → 失败
        assertTrue(r.inBackoff(), "真实失败后进入重试态")
        fail = false
        now += 2_000L
        r.onSample("kugou-1", "1", playing = true, deltaMs = 0L) // 重试成功
        assertFalse(r.inBackoff(), "成功后重试态清零")
    }
}
