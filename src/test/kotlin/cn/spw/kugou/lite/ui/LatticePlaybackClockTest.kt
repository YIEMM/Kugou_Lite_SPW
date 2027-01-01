package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LatticePlaybackClockTest {

    @Test
    fun `连续播放时宿主小幅滞后采样既不回弹也不卡住冻结`() {
        val clock = LatticePlaybackClock()
        var now = 1_000L
        assertEquals(10_000L, clock.update("t1", 10_000L, isPlaying = true, nowMs = now))

        // 按 33ms 帧步进推进约 500ms
        repeat(15) {
            now += 33L
            clock.update("t1", 10_000L, isPlaying = true, nowMs = now)
        }
        val beforeLagSample = clock.positionMs
        assertTrue(beforeLagSample >= 10_480L, "推进后应接近 10495ms，实际=$beforeLagSample")

        // 宿主上报滞后 180ms 的采样（10_320ms）：既不能回弹，下一帧也不能原地冻结
        now += 33L
        val onLagSample = clock.update("t1", 10_320L, isPlaying = true, nowMs = now)
        assertTrue(onLagSample > beforeLagSample, "滞后采样瞬间应保持微速前进而非回弹或冻结：$beforeLagSample -> $onLagSample")

        now += 33L
        val nextFrame = clock.update("t1", 10_320L, isPlaying = true, nowMs = now)
        assertTrue(nextFrame > onLagSample, "后续帧必须持续平滑推进而非卡死：$onLagSample -> $nextFrame")
    }

    @Test
    fun `宿主大幅回拖仍立即跟随`() {
        val clock = LatticePlaybackClock()
        clock.update("t1", 90_000L, isPlaying = true, nowMs = 1_000L)
        assertEquals(45_000L, clock.update("t1", 45_000L, isPlaying = true, nowMs = 1_033L))
    }

    @Test
    fun `主动 seek 锁定期忽略未收敛的旧宿主位置且平滑推进`() {
        val clock = LatticePlaybackClock()
        clock.update("t1", 10_000L, isPlaying = true, nowMs = 1_000L)

        clock.requestSeek(60_000L, nowMs = 1_200L)
        assertEquals(60_000L, clock.positionMs)

        // 宿主异步尚未生效，仍回报旧位置 10_200ms → 维持平滑前进，不回弹
        val p1 = clock.update("t1", 10_200L, isPlaying = true, nowMs = 1_233L)
        assertTrue(p1 > 60_000L, "seek 锁定期应继续平滑推进，实际=$p1")

        // 宿主收敛到 60_050ms → 解锁且不回弹
        val p2 = clock.update("t1", 60_050L, isPlaying = true, nowMs = 1_266L)
        assertTrue(p2 > p1, "收敛后应持续向前推进，实际=$p1 -> $p2")
    }

    @Test
    fun `暂停后恢复播放不会用旧时间戳瞬间前跳`() {
        val clock = LatticePlaybackClock()
        clock.update("t1", 20_000L, isPlaying = true, nowMs = 1_000L)
        clock.update("t1", 20_000L, isPlaying = false, nowMs = 1_033L)
        val resumed = clock.update("t1", 20_000L, isPlaying = true, nowMs = 11_033L)
        assertTrue(resumed in 20_000L..20_250L, "暂停恢复不应瞬间前跳，实际=$resumed")
    }

    @Test
    fun `切歌时立即清空旧位置`() {
        val clock = LatticePlaybackClock()
        clock.update("t1", 50_000L, isPlaying = true, nowMs = 1_000L)
        assertEquals(0L, clock.update("t2", null, isPlaying = true, nowMs = 1_033L))
    }
}
