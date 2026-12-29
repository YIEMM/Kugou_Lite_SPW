package cn.spw.kugou.lite.host

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * CSCC 真实播放事件上报判定器（[ListenReporter]）纯逻辑测试（对齐 MD3Music ListenReportService）。
 *
 * 契约：
 * - 每段首个 playing 采样发一次 start（失败不阻断 end）；
 * - 播放期间仅累计真实播放时长，**不在播放中途抢先发 end**；
 * - 切歌、单曲循环重开（restartSegment=true）或 flush() 时结账：
 *   - 累计 >= thresholdSec 才发一次 end(mixsongid, actualPlayedMs)；不足直接丢弃；
 *   - 段起止 userId 不一致直接丢弃（防切号串账）；
 * - end 失败不做自动重试；
 * - 同曲重播/单曲循环允许再次上报，不再永久锁死 trackId；
 * - skip(trackId) 仅用于无有效 mixsongid 的永久跳过曲目。
 */
class ListenReporterTest {

    private fun reporter(
        thresholdSec: Int = 15,
        reportFn: (mixsongid: String, durationMs: Long) -> Boolean = { _, _ -> true },
        clock: () -> Long = { System.currentTimeMillis() },
        startFn: (mixsongid: String) -> Boolean = { _ -> true },
        userIdProvider: () -> String = { "u1" },
    ): ListenReporter = ListenReporter(
        thresholdSec = thresholdSec,
        reportFn = reportFn,
        clock = clock,
        startFn = startFn,
        userIdProvider = userIdProvider,
    )

    @Test
    fun `首个播放采样发一次 start 且播放中途不抢先发 end`() {
        val starts = mutableListOf<String>()
        val ends = mutableListOf<Pair<String, Long>>()
        val r = reporter(
            thresholdSec = 15,
            startFn = { id -> starts.add(id); true },
            reportFn = { id, d -> ends.add(id to d); true },
        )
        repeat(5) { r.onSample("kugou-1", "123", playing = true, deltaMs = 7_000L) }
        assertEquals(listOf("123"), starts, "start 只在首次 playing 采样发一次")
        assertTrue(ends.isEmpty(), "播放中途（35s）不得抢先发 end，应等切歌/播完结账")
    }

    @Test
    fun `切歌时结账上一段并上报真实完整播放时长`() {
        val ends = mutableListOf<Pair<String, Long>>()
        val r = reporter(
            thresholdSec = 15,
            reportFn = { id, d -> ends.add(id to d); true },
        )
        repeat(5) { r.onSample("kugou-1", "123", playing = true, deltaMs = 7_000L) } // 35s
        val settled = r.onSample("kugou-2", "456", playing = true, deltaMs = 1_000L)
        assertTrue(settled, "切歌应结账上一段并返回 true")
        assertEquals(listOf("123" to 35_000L), ends, "上报真实累计 35s 而非 15s 阈值")
        assertEquals("kugou-1", r.lastSettledTrackId())
        assertEquals(35_000L, r.lastSettledDurationMs())
        assertTrue(r.reportedOnce("kugou-1"))
    }

    @Test
    fun `flush 显式结账当前活跃段`() {
        val ends = mutableListOf<Pair<String, Long>>()
        val r = reporter(
            thresholdSec = 15,
            reportFn = { id, d -> ends.add(id to d); true },
        )
        r.onSample("kugou-1", "123", playing = true, deltaMs = 20_000L)
        assertTrue(ends.isEmpty())
        assertTrue(r.flush(), "flush 应结账当前段")
        assertEquals(listOf("123" to 20_000L), ends)
        assertFalse(r.flush(), "重复 flush 不应重复上报")
    }

    @Test
    fun `快速切歌不足阈值直接丢弃不发 end`() {
        val ends = mutableListOf<Pair<String, Long>>()
        val r = reporter(
            thresholdSec = 15,
            reportFn = { id, d -> ends.add(id to d); true },
        )
        r.onSample("kugou-1", "123", playing = true, deltaMs = 14_999L)
        assertFalse(r.onSample("kugou-2", "456", playing = true, deltaMs = 1_000L))
        assertTrue(ends.isEmpty(), "不足 15s 不得上报 end")
    }

    @Test
    fun `start 失败不阻断后续切歌结账 end`() {
        var ends = 0
        val r = reporter(
            thresholdSec = 10,
            reportFn = { _, _ -> ends++; true },
            startFn = { _ -> false },
        )
        r.onSample("kugou-1", "123", playing = true, deltaMs = 12_000L)
        assertTrue(r.flush())
        assertEquals(1, ends, "start 失败不阻断 end")
    }

    @Test
    fun `暂停采样不发 start 也不累计时长`() {
        var starts = 0
        var ends = 0
        val r = reporter(
            thresholdSec = 15,
            startFn = { _ -> starts++; true },
            reportFn = { _, _ -> ends++; true },
        )
        r.onSample("kugou-1", "123", playing = false, deltaMs = 60_000L)
        assertEquals(0, starts, "非播放采样不发 start")
        r.onSample("kugou-1", "123", playing = true, deltaMs = 5_000L)
        r.onSample("kugou-1", "123", playing = false, deltaMs = 60_000L)
        assertFalse(r.flush(), "暂停 60s 不计入，5s 不足阈值")
        assertEquals(0, ends)
    }

    @Test
    fun `阈值 0 完全禁用`() {
        var starts = 0
        var ends = 0
        val r = reporter(
            thresholdSec = 0,
            startFn = { _ -> starts++; true },
            reportFn = { _, _ -> ends++; true },
        )
        r.onSample("kugou-1", "123", playing = true, deltaMs = 60_000L)
        r.flush()
        assertEquals(0, starts)
        assertEquals(0, ends)
    }

    @Test
    fun `end 失败不做自动重试且标记 lastSampleFailed`() {
        var calls = 0
        val r = reporter(
            thresholdSec = 10,
            reportFn = { _, _ -> calls++; false },
        )
        r.onSample("kugou-a", "1", playing = true, deltaMs = 15_000L)
        assertFalse(r.onSample("kugou-b", "2", playing = true, deltaMs = 1_000L))
        assertEquals(1, calls, "切歌结账尝试一次")
        assertTrue(r.lastSampleFailed(), "这一拍真的发了 end 且失败")
        assertEquals("kugou-a", r.lastSettledTrackId())
        // 后续采样绝不再重试 kugou-a
        r.onSample("kugou-b", "2", playing = true, deltaMs = 1_000L)
        assertEquals(1, calls, "MD3 规范：CSCC 失败不自动重试")
        assertFalse(r.lastSampleFailed())
        assertNull(r.lastSettledTrackId())
    }

    @Test
    fun `单曲循环与同曲重播均可再次上报不被永久锁死`() {
        val starts = mutableListOf<String>()
        val ends = mutableListOf<Pair<String, Long>>()
        val r = reporter(
            thresholdSec = 15,
            startFn = { id -> starts.add(id); true },
            reportFn = { id, d -> ends.add(id to d); true },
        )
        // 第 1 遍播放 25s → 单曲循环回零（restartSegment=true）
        r.onSample("kugou-1", "123", playing = true, deltaMs = 25_000L)
        assertTrue(r.onSample("kugou-1", "123", playing = true, deltaMs = 0L, restartSegment = true))
        // 第 2 遍播放 30s → flush
        r.onSample("kugou-1", "123", playing = true, deltaMs = 30_000L)
        assertTrue(r.flush())
        assertEquals(listOf("123", "123"), starts, "两遍各自发一次 start")
        assertEquals(listOf("123" to 25_000L, "123" to 30_000L), ends, "两遍各自结账一次 end")
        assertEquals(2, r.reportedCount("kugou-1"))
    }

    @Test
    fun `切号或登出后结账直接丢弃不串账`() {
        var uid = "user-A"
        val ends = mutableListOf<Pair<String, Long>>()
        val r = reporter(
            thresholdSec = 15,
            reportFn = { id, d -> ends.add(id to d); true },
            userIdProvider = { uid },
        )
        r.onSample("kugou-1", "123", playing = true, deltaMs = 30_000L)
        uid = "user-B" // 播放中途切号
        assertFalse(r.flush(), "账号不一致应直接丢弃，不串账给 user-B")
        assertTrue(ends.isEmpty())
    }

    @Test
    fun `skip 曲目不发 start 且切换前会先结账上一段有效曲目`() {
        val starts = mutableListOf<String>()
        val ends = mutableListOf<Pair<String, Long>>()
        val r = reporter(
            thresholdSec = 10,
            startFn = { id -> starts.add(id); true },
            reportFn = { id, d -> ends.add(id to d); true },
        )
        r.onSample("kugou-good", "10", playing = true, deltaMs = 12_000L)
        assertTrue(r.skip("kugou-bad"), "首次 skip 返回 true")
        assertFalse(r.skip("kugou-bad"), "重复 skip 返回 false")
        assertEquals(listOf("10" to 12_000L), ends, "切到无效曲目 skip 时应先结账上一首有效播放")
        r.onSample("kugou-bad", "99", playing = true, deltaMs = 20_000L)
        r.flush()
        assertEquals(listOf("10"), starts, "被 skip 的曲目不发 start")
        assertEquals(1, ends.size, "被 skip 的曲目不发 end")
    }
}
