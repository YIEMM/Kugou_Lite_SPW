package cn.spw.kugou.lite.host

/**
 * 播放历史列表上传判定器（/playhistory/upload）——纯逻辑测试。
 *
 * 根因（2026-12-06，用户报「上报成功但播放历史里看不到」）：/user/listen/report
 * （CSCC start/end）只做真实播放时长记账，**不写播放历史列表**；历史列表的写入口是
 * /playhistory/upload（rust /playhistory/v1/upload_songs，与历史页读的
 * /playhistory/v1/get_songs 同源）。MD3 的 PlayHistorySyncService 传
 * mxid=albumAudioId / ot=播放开始秒级时间戳 / 阈值 15s，实证能进历史。
 *
 * 规格：
 * - 累计真实播放 ≥ 15s（MD3 minUploadMs 同款）上传一次；不足不传（快速切歌不上历史）；
 * - ot = 本段第一次播放采样的时刻（秒级）；失败重试保留原始 ot；
 * - 切歌先结账上一段（≥15s 未传则补传；不足 15s 直接丢弃）；
 * - 失败按指数退避（2s/4s/8s/15s 封顶，通道级）；同段成功后不再重传；
 * - 结账失败进积压队列（上限 8，溢出丢最旧），退避放行后逐条补传；
 * - reset() 清空全部状态（会话重启）。
 */
class PlayHistoryUploaderTest {

    private class Fx(var ok: Boolean = true) {
        val calls = mutableListOf<Triple<String, Long, Long>>() // mxid, otSec, playedMs
        var now = 1_000_000L // ms
        val uploader = PlayHistoryUploader(
            uploadFn = { mxid, ot, played -> calls.add(Triple(mxid, ot, played)); ok },
            clock = { now },
        )
        fun feed(id: String, deltaMs: Long, mxid: String = "999"): PlayHistoryUploader.Result =
            uploader.onSample(id, mxid, playing = true, deltaMs = deltaMs)
    }

    // ---------------- 阈值与 ot ----------------

    @org.junit.jupiter.api.Test
    fun `累计达 15s 才上传且报实际累计值`() {
        val f = Fx()
        assertEquals(PlayHistoryUploader.Result.IDLE, f.feed("kugou-1", 5_000))
        assertEquals(PlayHistoryUploader.Result.IDLE, f.feed("kugou-1", 5_000))
        assertEquals(0, f.calls.size, "10s < 15s 不上传")
        assertEquals(PlayHistoryUploader.Result.UPLOADED, f.feed("kugou-1", 5_000))
        assertEquals(listOf(Triple("999", 1_000L, 15_000L)), f.calls, "playedMs 是实际累计 15s；ot=段开始 1000s")
    }

    @org.junit.jupiter.api.Test
    fun `ot 取本段第一次播放采样的时刻且重试不变`() {
        val f = Fx(ok = false)
        f.feed("kugou-1", 16_000) // 触发上传（失败）
        assertEquals(1_000L, f.calls[0].second, "ot = 段开始时刻 1000s")
        f.now += 2_000L // 走过首档退避
        f.feed("kugou-1", 1L)
        assertEquals(2, f.calls.size)
        assertEquals(1_000L, f.calls[1].second, "重试保留原始 ot（历史记「什么时候播的」）")
        assertEquals(16_001L, f.calls[1].third, "重试报最新累计值")
    }

    @org.junit.jupiter.api.Test
    fun `暂停采样不累计不触发`() {
        val f = Fx()
        f.uploader.onSample("kugou-1", "999", playing = false, deltaMs = 60_000)
        assertEquals(0, f.calls.size)
        f.feed("kugou-1", 5_000)
        assertEquals(0, f.calls.size, "暂停的 60s 不计入，5s 仍不足阈值")
    }

    @org.junit.jupiter.api.Test
    fun `同段成功后只传一次`() {
        val f = Fx()
        f.feed("kugou-1", 16_000)
        f.feed("kugou-1", 60_000)
        f.feed("kugou-1", 60_000)
        assertEquals(1, f.calls.size)
    }

    // ---------------- 切歌结账 ----------------

    @org.junit.jupiter.api.Test
    fun `切歌结账上一段失败时 日志用的失败id是上一段而非当前曲目`() {
        val f = Fx(ok = false)
        f.feed("kugou-a", 16_000) // a 首次尝试失败
        assertTrue(f.uploader.lastSampleAttemptFailed())
        assertEquals("kugou-a", f.uploader.lastFailedTrackId())
        f.now += 2_000L // 走过退避
        f.feed("kugou-b", 1_000) // 切歌：先结账 a（再次失败），再开 b 的新段
        assertTrue(f.uploader.lastSampleAttemptFailed(), "这一拍真的尝试了上传并失败")
        assertEquals("kugou-a", f.uploader.lastFailedTrackId(), "失败的是上一段 a，不是当前采样曲目 b")
        assertEquals(2, f.calls.size)
        f.now += 100L // 仍在退避窗口，b 也未达阈值：这一拍没发，不应再报未确认
        f.feed("kugou-b", 1_000)
        assertFalse(f.uploader.lastSampleAttemptFailed(), "退避窗口内没发上传不算这一拍失败")
        assertNull(f.uploader.lastFailedTrackId())
    }

    @org.junit.jupiter.api.Test
    fun `切歌时上一段凑够 15s 未传则补传`() {
        val f = Fx(ok = false)
        repeat(4) { f.feed("kugou-a", 4_000) } // 16s，第 4 个采样触发一次失败尝试
        assertEquals(1, f.calls.size)
        f.now += 2_000L // 走过退避
        f.feed("kugou-b", 5_000) // 切歌 → 结账上一段（补传），再开新段
        assertEquals(2, f.calls.size)
        assertEquals("999", f.calls[1].first)
        assertEquals(16_000L, f.calls[1].third, "报上一段的最终累计")
        assertEquals(1_000L, f.calls[1].second, "ot 仍是上一段开始时刻")
    }

    @org.junit.jupiter.api.Test
    fun `切歌时上一段不足 15s 直接丢弃`() {
        val f = Fx()
        repeat(3) { f.feed("kugou-a", 4_000) } // 12s
        f.now += 60_000L
        f.feed("kugou-b", 5_000) // 切歌
        assertEquals(0, f.calls.size, "不足 15s 不上历史（快速切歌不上）")
    }

    @org.junit.jupiter.api.Test
    fun `切歌时上一段在退避窗口内则进积压稍后补传`() {
        val f = Fx(ok = false)
        repeat(4) { f.feed("kugou-a", 4_000) } // 16s，期间一次失败（calls=1，退避 2s）
        f.feed("kugou-b", 5_000) // 切歌：退避窗口内 → 上一段进积压，不立即发
        assertEquals(1, f.calls.size)
        f.ok = true
        f.now += 2_000L // 退避到点
        assertEquals(PlayHistoryUploader.Result.UPLOADED, f.feed("kugou-b", 5_000), "积压补传成功")
        assertEquals(2, f.calls.size)
        assertEquals("999", f.calls[1].first, "补传的是积压的上一段")
        assertEquals(16_000L, f.calls[1].third, "补传保留原 ot 与最终累计")
        assertEquals(1_000L, f.calls[1].second)
    }

    // ---------------- 退避与积压上限 ----------------

    @org.junit.jupiter.api.Test
    fun `失败后按指数退避拒绝过密重试`() {
        val f = Fx(ok = false)
        f.feed("kugou-1", 16_000)
        assertEquals(1, f.calls.size, "首次达到阈值立即尝试")
        assertTrue(f.uploader.inBackoff(), "失败后处于退避态")
        // 2s 窗口内的采样不上传
        f.feed("kugou-1", 1L)
        assertEquals(1, f.calls.size)
        f.now += 2_000L
        f.feed("kugou-1", 1L)
        assertEquals(2, f.calls.size, "2s 到点重试")
        f.now += 4_000L
        f.feed("kugou-1", 1L)
        assertEquals(3, f.calls.size, "4s 到点重试")
        f.now += 8_000L
        f.feed("kugou-1", 1L)
        assertEquals(4, f.calls.size, "8s 到点重试")
        f.now += 15_000L
        f.feed("kugou-1", 1L)
        assertEquals(5, f.calls.size, "15s 到点重试")
        f.now += 15_000L
        f.feed("kugou-1", 1L)
        assertEquals(6, f.calls.size, "封顶后仍按 15s 档")
    }

    @org.junit.jupiter.api.Test
    fun `积压上限 8 溢出丢最旧`() {
        val f = Fx(ok = false)
        // 9 段（mxid 101..109），每段 15s 触发 1 次真实失败尝试；切到下一段时结算，
        // 退避挡住的段进积压。时间线：每段起步时钟 +15s 保证结算必走真实尝试。
        val ids = listOf('a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i')
        for ((index, id) in ids.withIndex()) {
            f.now += 15_000L
            val mxid = (101 + index).toString()
            repeat(3) { f.feed("kugou-$id", 5_000, mxid) } // 第 3 个采样达 15s
            f.feed("kugou-$id", 1L, mxid)
        }
        // 切到 j：结算 i（此时退避未到点 → 不发请求）→ i 入队 → 溢出丢最旧 a
        val dropped = f.feed("kugou-j", 1L, "110")
        assertEquals(PlayHistoryUploader.Result.DROPPED, dropped, "第 9 段入队溢出，丢最旧 a")
        // 调用数：a 播放中 1 次 + a..h 各 1 次结算尝试（时钟已 +15s 放行）= 9；
        // i 的结算恰在退避窗口内（不产生调用），i 进积压顶掉 a。
        assertEquals(9, f.calls.size)
        f.ok = true
        f.now += 15_000L
        f.uploader.onSample("kugou-j", "110", playing = false, deltaMs = 0) // 暂停采样也放行补传
        assertEquals(listOf("102"), f.calls.drop(9).map { it.first }, "补传从积压最旧 b（102）开始")
    }

    @org.junit.jupiter.api.Test
    fun `reset 清空全部状态`() {
        val f = Fx(ok = false)
        f.feed("kugou-1", 16_000) // 失败，进退避（ot=1000）
        f.uploader.reset()
        assertFalse(f.uploader.inBackoff(), "退避态清零")
        f.ok = true
        f.now += 2_000L
        assertEquals(PlayHistoryUploader.Result.UPLOADED, f.feed("kugou-1", 16_000), "视为全新一段立即可传")
        assertEquals(2, f.calls.size)
        assertEquals(1_002L, f.calls[1].second, "ot 用 reset 后的新时刻（now=1_002_000ms → 1002s）")
    }

    @org.junit.jupiter.api.Test
    fun `成功后退避重置新段立即可传`() {
        val f = Fx(ok = false)
        f.feed("kugou-1", 16_000) // 失败
        f.ok = true
        f.now += 2_000L
        f.feed("kugou-1", 1L) // 重试成功
        f.feed("kugou-2", 16_000, "888") // 新段：退避已清，立即可传
        assertEquals(3, f.calls.size)
        assertEquals("888", f.calls[2].first, "新段不再受上一段失败影响")
    }

    // ---------------- inBackoff（误导日志修复的判定依据） ----------------

    @org.junit.jupiter.api.Test
    fun `inBackoff 只在真实失败后为真`() {
        val f = Fx()
        assertFalse(f.uploader.inBackoff(), "未尝试过 = 不在退避态（未达阈值的静默不是失败）")
        f.ok = false
        f.feed("kugou-1", 16_000)
        assertTrue(f.uploader.inBackoff(), "真实失败后进入退避态")
        f.ok = true
        f.now += 2_000L
        f.feed("kugou-1", 1L)
        assertFalse(f.uploader.inBackoff(), "成功后退避态清零")
    }

    // ---------------- 阈值边界 ----------------

    @org.junit.jupiter.api.Test
    fun `恰好 15s 触发上传`() {
        val f = Fx()
        assertEquals(PlayHistoryUploader.Result.UPLOADED, f.feed("kugou-1", 15_000))
        assertEquals(1, f.calls.size)
    }

    @org.junit.jupiter.api.Test
    fun `14999 不触发`() {
        val f = Fx()
        assertEquals(PlayHistoryUploader.Result.IDLE, f.feed("kugou-1", 14_999))
        assertEquals(0, f.calls.size)
    }

    @org.junit.jupiter.api.Test
    fun `reset 后在途旧采样不得污染新段的计数与退避`() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.CopyOnWriteArrayList<Triple<String, Long, Long>>()
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val uploader = PlayHistoryUploader(
            uploadFn = { mxid, ot, played ->
                calls.add(Triple(mxid, ot, played))
                if (mxid == "111") {
                    entered.countDown()
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    false
                } else true
            },
            clock = { now.get() },
        )
        val old = Thread { uploader.onSample("kugou-old", "111", playing = true, deltaMs = 16_000) }
        old.start()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "旧段上传应已进入阻塞")
        uploader.reset()
        assertEquals(PlayHistoryUploader.Result.IDLE, uploader.onSample("kugou-new", "222", playing = true, deltaMs = 5_000))
        release.countDown()
        old.join(5_000)
        assertFalse(old.isAlive, "旧 onSample 应在释放后结束")
        assertFalse(uploader.inBackoff(), "旧会话在途上传失败不得把新会话推进退避")
        now.addAndGet(2_000L)
        val r = uploader.onSample("kugou-new", "222", playing = true, deltaMs = 10_000)
        assertEquals(PlayHistoryUploader.Result.UPLOADED, r)
        assertEquals(15_000L, calls.last { it.first == "222" }.third, "新段只累计自己的 5s+10s，不能把旧 onSample 的 16s 再计入")
    }

    private fun assertTrue(v: Boolean, msg: String? = null) = org.junit.jupiter.api.Assertions.assertTrue(v, msg)
    private fun assertFalse(v: Boolean, msg: String? = null) = org.junit.jupiter.api.Assertions.assertFalse(v, msg)
    private fun assertEquals(e: Any?, a: Any?, msg: String? = null) = org.junit.jupiter.api.Assertions.assertEquals(e, a, msg)
    private fun assertNull(a: Any?, msg: String? = null) = org.junit.jupiter.api.Assertions.assertNull(a, msg)
}
