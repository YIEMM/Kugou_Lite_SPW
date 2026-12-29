package cn.spw.kugou.lite.host

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/**
 * 云端播放历史列表上传判定器（[PlayHistoryUploader]）纯逻辑与持久化测试（对齐 MD3Music PlayHistorySyncService）。
 *
 * 规格：
 * - 播放期间仅累计时长与首播 `otSec`，**切歌 / 重播 / flush 时结账**；
 * - 累计真实播放 >= 15s 且账号一致才入队上传；不足 15s 或账号不一致直接丢弃；
 * - 按 `userId` 分文件持久化待补传队列（上限 200，按 `mxid + otSec` 去重，溢出丢最旧）；
 * - 串行补传遇首条失败即停，指数退避（2s/4s/8s/15s 封顶），保留原始 `otSec`；
 * - `reset()` 仅清活跃段与退避态，不清空持久化待补传队列。
 */
class PlayHistoryUploaderTest {

    private class Fx(
        var ok: Boolean = true,
        var uid: String = "10001",
        val dir: File? = null,
        val pendingMax: Int = 200,
    ) {
        val calls = mutableListOf<Triple<String, Long, Long>>() // mxid, otSec, playedMs
        var now = 1_000_000L // ms
        val uploader = PlayHistoryUploader(
            uploadFn = { mxid, ot, played -> calls.add(Triple(mxid, ot, played)); ok },
            clock = { now },
            userIdProvider = { uid },
            persistenceDir = dir,
            pendingMax = pendingMax,
        )
        fun feed(id: String, deltaMs: Long, mxid: String = "999", restart: Boolean = false): PlayHistoryUploader.Result =
            uploader.onSample(id, mxid, playing = true, deltaMs = deltaMs, restartSegment = restart)
    }

    @Test
    fun `播放中途不抢先上传 切歌结账才上传并保留首播 ot`() {
        val f = Fx()
        assertEquals(PlayHistoryUploader.Result.IDLE, f.feed("kugou-1", 10_000))
        f.now += 10_000L
        assertEquals(PlayHistoryUploader.Result.IDLE, f.feed("kugou-1", 10_000))
        assertEquals(0, f.calls.size, "播放中途（20s）不抢先上传，等切歌/播完结账")

        f.now += 10_000L
        assertEquals(PlayHistoryUploader.Result.UPLOADED, f.feed("kugou-2", 1_000, mxid = "888"))
        assertEquals(listOf(Triple("999", 1_000L, 20_000L)), f.calls, "切歌结账：ot=段开始时刻 1000s，playedMs=实际 20s")
        assertEquals("kugou-1", f.uploader.lastUploadedTrackId())
    }

    @Test
    fun `不足 15s 快速切歌直接丢弃`() {
        val f = Fx()
        f.feed("kugou-a", 14_999, mxid = "111")
        f.now += 15_000L
        assertEquals(PlayHistoryUploader.Result.IDLE, f.feed("kugou-b", 1_000, mxid = "222"))
        assertEquals(0, f.calls.size, "不足 15s 不上历史")
    }

    @Test
    fun `暂停采样不累计时长`() {
        val f = Fx()
        f.uploader.onSample("kugou-1", "999", playing = false, deltaMs = 60_000)
        f.feed("kugou-1", 5_000)
        f.uploader.onSample("kugou-1", "999", playing = false, deltaMs = 60_000)
        assertEquals(PlayHistoryUploader.Result.IDLE, f.uploader.flush())
        assertEquals(0, f.calls.size)
    }

    @Test
    fun `失败后按指数退避重试且保留原始 ot`() {
        val f = Fx(ok = false)
        f.feed("kugou-a", 16_000, mxid = "111") // ot=1000s
        f.now += 16_000L
        assertEquals(PlayHistoryUploader.Result.IDLE, f.feed("kugou-b", 1_000, mxid = "222")) // 切歌结账 a 失败
        assertEquals(1, f.calls.size)
        assertEquals(1_000L, f.calls[0].second)
        assertTrue(f.uploader.inBackoff())
        assertTrue(f.uploader.lastSampleAttemptFailed())
        assertEquals("kugou-a", f.uploader.lastFailedTrackId())

        // 2s 退避窗口内不重试
        f.feed("kugou-b", 1_000, mxid = "222")
        assertEquals(1, f.calls.size)
        assertFalse(f.uploader.lastSampleAttemptFailed())
        assertNull(f.uploader.lastFailedTrackId())

        // 2s -> 4s -> 8s -> 15s 退避阶梯
        f.now += 2_000L
        f.feed("kugou-b", 1_000, mxid = "222")
        assertEquals(2, f.calls.size)
        assertEquals(1_000L, f.calls[1].second, "重试保留原始 ot")

        f.now += 4_000L
        f.feed("kugou-b", 1_000, mxid = "222")
        assertEquals(3, f.calls.size)

        f.now += 8_000L
        f.feed("kugou-b", 1_000, mxid = "222")
        assertEquals(4, f.calls.size)

        f.now += 15_000L
        f.ok = true
        assertEquals(PlayHistoryUploader.Result.UPLOADED, f.feed("kugou-b", 1_000, mxid = "222"))
        assertEquals(5, f.calls.size)
        assertFalse(f.uploader.inBackoff())
        assertEquals(0, f.uploader.pendingCount())
    }

    @Test
    fun `按账号持久化待补传队列 重启实例后自动补传`() {
        val tmpDir = Files.createTempDirectory("play-history-persist").toFile()
        try {
            val f1 = Fx(ok = false, uid = "88888", dir = tmpDir)
            f1.feed("kugou-a", 18_000, mxid = "101")
            f1.now += 20_000L
            f1.feed("kugou-b", 16_000, mxid = "102") // 结账 a 失败入盘
            f1.uploader.flush() // 结账 b 也入盘（退避中未发）
            assertEquals(2, f1.uploader.pendingCount())

            // reset() 仅清活跃段与退避态，绝不抹掉持久化待补传队列
            f1.uploader.reset()
            assertEquals(2, f1.uploader.pendingCount())

            // 模拟重启：用全新实例加载同一目录与同一账号
            val f2 = Fx(ok = true, uid = "88888", dir = tmpDir)
            assertEquals(2, f2.uploader.pendingCount(), "重启后应从磁盘恢复 2 条待补传")
            assertEquals(PlayHistoryUploader.Result.UPLOADED, f2.uploader.flush())
            assertEquals(listOf("101", "102"), f2.calls.map { it.first }, "应按 FIFO 串行全部补传")
            assertEquals(0, f2.uploader.pendingCount())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `账号切换时当前段丢弃不串账且不同账号队列隔离`() {
        val tmpDir = Files.createTempDirectory("play-history-uid").toFile()
        try {
            val f = Fx(ok = false, uid = "userA", dir = tmpDir)
            f.feed("kugou-a", 20_000, mxid = "101")
            f.uploader.flush() // userA 积压 1 条
            assertEquals(1, f.uploader.pendingCount())

            // 播到一半切换账号 → 该段丢弃不入 userB 队列
            f.feed("kugou-cross", 20_000, mxid = "202")
            f.uid = "userB"
            f.uploader.flush()
            assertEquals(0, f.uploader.pendingCount(), "userB 队列应为空且不接收 userA 的未结账段")

            // 切回 userA → 原本积压的 101 仍在
            f.uid = "userA"
            assertEquals(1, f.uploader.pendingCount())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `单曲循环重开会结账上一段并新开 ot`() {
        val f = Fx(ok = true)
        f.feed("kugou-1", 20_000, mxid = "555")
        f.now += 20_000L
        assertEquals(PlayHistoryUploader.Result.UPLOADED, f.feed("kugou-1", 0L, mxid = "555", restart = true))
        f.feed("kugou-1", 18_000, mxid = "555")
        assertEquals(PlayHistoryUploader.Result.UPLOADED, f.uploader.flush())
        assertEquals(2, f.calls.size)
        assertEquals(1_000L, f.calls[0].second)
        assertEquals(1_020L, f.calls[1].second)
    }

    @Test
    fun `队列溢出丢弃最旧一条并返回 DROPPED`() {
        val f = Fx(ok = false, pendingMax = 3)
        // 连续 4 首达标切歌，第 4 首入队触发溢出丢弃最旧 101
        for (i in 1..4) {
            f.now += 20_000L
            f.feed("kugou-$i", 16_000, mxid = (100 + i).toString())
        }
        val res = f.uploader.flush()
        assertEquals(PlayHistoryUploader.Result.DROPPED, res)
        assertEquals(3, f.uploader.pendingCount())

        f.ok = true
        f.now += 20_000L
        assertEquals(PlayHistoryUploader.Result.UPLOADED, f.uploader.flush())
        assertEquals(listOf("102", "103", "104"), f.calls.takeLast(3).map { it.first })
    }
}
