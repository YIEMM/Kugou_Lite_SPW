package cn.spw.kugou.lite.host

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

// =====================================================================================
// T1#13 睡眠定时（SDD Task 5，TDD）。
//
// 核实的宿主事实（见交付报告）：Kotlin 侧**不存在**任何「播放完成」事件——
// TrackWatcher 只有 700ms 轮询 + 切歌检测，PlaybackBridge 只有 pause()/play()
// 等动作方法，没有 OnCompletion 回调可挂。所以三态语义全部降级实现：
//   * Countdown          —— 纯 deadline 判定
//   * AfterCurrentTrack  —— 借切歌事件（旧曲走完、新曲就位）作为「播完了」的
//                           唯一可观测代理，落地为 pendingStopAfterTrack 标记
//   * AfterCurrentQueue  —— 借「当前曲目已不在队列快照里 / 队列已播空」作为队列结束
//
// 全部用例共享同一条纪律：nowMillis 一律从外部传入，状态机内部
// **不读系统时钟、不 sleep、不建线程**，因此可确定性重复运行。
// =====================================================================================
class SleepTimerTest {

    @AfterTest
    fun 复位() {
        SleepTimer.resetForTest()
    }

    // ---------------------------------------------------------------- 初始态

    @Test
    fun `初始为关闭且剩余为零`() {
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
        assertEquals(0L, SleepTimer.remainingMillis())
        assertFalse(SleepTimer.tick(1_000L))
    }

    // ---------------------------------------------------------------- 倒计时

    @Test
    fun `设置倒计时后进入 Countdown 并记录 deadline`() {
        SleepTimer.setCountdown(30, 10_000L)
        val mode = SleepTimer.mode
        assertIs<SleepTimerMode.Countdown>(mode)
        assertEquals(10_000L + 30 * 60_000L, mode.deadlineMillis)
        assertEquals(30 * 60_000L, SleepTimer.remainingMillis())
    }

    @Test
    fun `倒计时未到点 tick 不触发`() {
        SleepTimer.setCountdown(10, 0L)
        assertFalse(SleepTimer.tick(1_000L))
        assertFalse(SleepTimer.tick(599_999L))
        assertIs<SleepTimerMode.Countdown>(SleepTimer.mode)
    }

    @Test
    fun `倒计时恰好到点触发一次`() {
        SleepTimer.setCountdown(1, 0L)
        assertTrue(SleepTimer.tick(60_000L))
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
    }

    @Test
    fun `倒计时越过 deadline 后重复 tick 不再触发`() {
        SleepTimer.setCountdown(1, 0L)
        assertTrue(SleepTimer.tick(60_000L))
        assertFalse(SleepTimer.tick(60_000L))
        assertFalse(SleepTimer.tick(999_999L))
    }

    @Test
    fun `剩余时间随 now 单调递减`() {
        SleepTimer.setCountdown(5, 0L)
        val a = SleepTimer.tick(1_000L).let { SleepTimer.remainingMillis() }
        SleepTimer.tick(2_000L)
        val b = SleepTimer.remainingMillis()
        SleepTimer.tick(3_000L)
        val c = SleepTimer.remainingMillis()
        assertTrue(a > b && b > c, "剩余应单调递减：$a/$b/$c")
    }

    @Test
    fun `时钟回拨不会误触发`() {
        SleepTimer.setCountdown(5, 100_000L)
        assertFalse(SleepTimer.tick(50_000L), "回拨到更早时刻绝不能被判成到点")
        assertIs<SleepTimerMode.Countdown>(SleepTimer.mode)
        assertEquals(400_000L - 50_000L, SleepTimer.remainingMillis())
        // 回拨后继续正常推进，仍在 deadline 前
        assertFalse(SleepTimer.tick(399_999L))
        assertTrue(SleepTimer.tick(400_000L), "回到真实进度后到点仍必须触发")
    }

    @Test
    fun `剩余时间不会为负`() {
        SleepTimer.setCountdown(1, 0L)
        SleepTimer.tick(60_000L) // 触发并归 Off
        assertEquals(0L, SleepTimer.remainingMillis())
        SleepTimer.setCountdown(1, 0L)
        SleepTimer.tick(120_000L)
        assertTrue(SleepTimer.remainingMillis() >= 0L)
    }

    // ---------------------------------------------------------------- 边界值

    @Test
    fun `零分钟在下一次 tick 立即到点`() {
        SleepTimer.setCountdown(0, 42_000L)
        assertTrue(SleepTimer.tick(42_000L))
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
    }

    @Test
    fun `负分钟被钳到零而不是抛出`() {
        SleepTimer.setCountdown(-30, 7_000L)
        val mode = SleepTimer.mode
        assertIs<SleepTimerMode.Countdown>(mode)
        assertEquals(7_000L, mode.deadlineMillis)
        assertTrue(SleepTimer.tick(7_000L))
    }

    @Test
    fun `超大分钟不溢出且 deadline 有界`() {
        SleepTimer.setCountdown(Int.MAX_VALUE, 0L)
        val mode = SleepTimer.mode
        assertIs<SleepTimerMode.Countdown>(mode)
        assertTrue(mode.deadlineMillis > 0L, "乘 60000 不能溢出成负 deadline")
        // 超大值不该在合理时间内触发
        assertFalse(SleepTimer.tick(1_000_000_000L))
    }

    // ---------------------------------------------------------------- cancel

    @Test
    fun `cancel 后回归关闭态`() {
        SleepTimer.setCountdown(10, 0L)
        SleepTimer.cancel()
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
    }

    @Test
    fun `cancel 后任何 tick 都不触发`() {
        SleepTimer.setCountdown(1, 0L)
        SleepTimer.cancel()
        assertFalse(SleepTimer.tick(60_000L))
        assertFalse(SleepTimer.tick(Long.MAX_VALUE))
    }

    @Test
    fun `cancel 后切歌与队列结束都不触发`() {
        SleepTimer.setAfterTrack()
        SleepTimer.cancel()
        assertFalse(SleepTimer.onTrackChanged("t1"))
        assertFalse(SleepTimer.onTrackChanged("t2"))
        assertFalse(SleepTimer.onQueueEnded())
    }

    // ---------------------------------------------------------------- 重设覆盖

    @Test
    fun `重设倒计时覆盖旧 deadline`() {
        SleepTimer.setCountdown(10, 0L)
        SleepTimer.setCountdown(2, 0L)
        val mode = SleepTimer.mode
        assertIs<SleepTimerMode.Countdown>(mode)
        assertEquals(120_000L, mode.deadlineMillis)
        assertFalse(SleepTimer.tick(100_000L), "旧 10 分钟到期点不该再触发")
    }

    @Test
    fun `倒计时切到播完当前曲后旧 deadline 失效`() {
        SleepTimer.setCountdown(1, 0L)
        SleepTimer.setAfterTrack()
        assertEquals(SleepTimerMode.AfterCurrentTrack, SleepTimer.mode)
        assertFalse(SleepTimer.tick(60_000L), "旧倒计时不能再触发")
    }

    @Test
    fun `播完当前曲切到倒计时后切歌不触发`() {
        SleepTimer.setAfterTrack()
        SleepTimer.setCountdown(5, 0L)
        SleepTimer.onTrackChanged("a")
        assertFalse(SleepTimer.onTrackChanged("b"))
        assertIs<SleepTimerMode.Countdown>(SleepTimer.mode)
    }

    // ---------------------------------------------------------------- AfterCurrentTrack

    @Test
    fun `播完当前曲设置后 tick 永不触发`() {
        SleepTimer.setAfterTrack()
        assertFalse(SleepTimer.tick(1L))
        assertFalse(SleepTimer.tick(Long.MAX_VALUE))
        assertEquals(SleepTimerMode.AfterCurrentTrack, SleepTimer.mode)
    }

    @Test
    fun `播完当前曲首次切歌只做首帧确认不触发`() {
        SleepTimer.setAfterTrack()
        // 第一帧还不知道当前是哪首：只登记，不误判成「切走了」
        assertFalse(SleepTimer.onTrackChanged("kugou-1"))
        assertEquals(SleepTimerMode.AfterCurrentTrack, SleepTimer.mode)
    }

    @Test
    fun `播完当前曲同曲轮询不触发`() {
        SleepTimer.setAfterTrack()
        SleepTimer.onTrackChanged("kugou-1")
        assertFalse(SleepTimer.onTrackChanged("kugou-1"))
        assertFalse(SleepTimer.onTrackChanged("kugou-1"))
        assertEquals(SleepTimerMode.AfterCurrentTrack, SleepTimer.mode)
    }

    @Test
    fun `播完当前曲切歌触发一次并归关闭`() {
        SleepTimer.setAfterTrack()
        SleepTimer.onTrackChanged("kugou-1")
        assertTrue(SleepTimer.onTrackChanged("kugou-2"))
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
    }

    @Test
    fun `播完当前曲触发后再次切歌不重复触发`() {
        SleepTimer.setAfterTrack()
        SleepTimer.onTrackChanged("a")
        assertTrue(SleepTimer.onTrackChanged("b"))
        assertFalse(SleepTimer.onTrackChanged("c"))
        assertFalse(SleepTimer.onTrackChanged("d"))
    }

    // ---------------------------------------------------------------- AfterCurrentQueue

    @Test
    fun `播完当前队列切歌不触发`() {
        SleepTimer.setAfterQueue()
        SleepTimer.onTrackChanged("a")
        assertFalse(SleepTimer.onTrackChanged("b"))
        assertFalse(SleepTimer.tick(99_999_999L))
        assertEquals(SleepTimerMode.AfterCurrentQueue, SleepTimer.mode)
    }

    @Test
    fun `播完当前队列队列结束触发一次`() {
        SleepTimer.setAfterQueue()
        assertTrue(SleepTimer.onQueueEnded())
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
    }

    @Test
    fun `播完当前队列重复队列结束不重复触发`() {
        SleepTimer.setAfterQueue()
        assertTrue(SleepTimer.onQueueEnded())
        assertFalse(SleepTimer.onQueueEnded())
    }

    @Test
    fun `关闭态下队列结束不触发`() {
        assertFalse(SleepTimer.onQueueEnded())
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
    }

    @Test
    fun `倒计时态下队列结束不触发`() {
        SleepTimer.setCountdown(10, 0L)
        assertFalse(SleepTimer.onQueueEnded())
        assertIs<SleepTimerMode.Countdown>(SleepTimer.mode)
    }

    @Test
    fun `播完当前曲态下队列结束不触发`() {
        SleepTimer.setAfterTrack()
        SleepTimer.onTrackChanged("a")
        assertFalse(SleepTimer.onQueueEnded())
        assertEquals(SleepTimerMode.AfterCurrentTrack, SleepTimer.mode)
    }

    // ---------------------------------------------------------------- 展示文本

    @Test
    fun `关闭态显示关闭`() {
        assertEquals("关闭", SleepTimer.displayText())
        assertEquals("定时关闭：未启用", SleepTimer.describe())
    }

    @Test
    fun `倒计时剩余显示为分秒`() {
        SleepTimer.setCountdown(3, 0L)
        SleepTimer.tick(0L)
        assertEquals("03:00", SleepTimer.displayText())
        SleepTimer.tick(61_000L)
        assertEquals("01:59", SleepTimer.displayText())
    }

    @Test
    fun `倒计时不足一分钟显示为 MM_SS 且不出现负数`() {
        SleepTimer.setCountdown(1, 0L)
        SleepTimer.tick(59_500L)
        assertEquals("00:01", SleepTimer.displayText(), "四舍五入到秒即可，绝不能出现 -1")
    }

    @Test
    fun `播完当前曲与播完队列的展示文本`() {
        SleepTimer.setAfterTrack()
        assertEquals("播完当前歌曲后", SleepTimer.displayText())
        assertTrue(SleepTimer.describe().contains("当前歌曲"))
        SleepTimer.setAfterQueue()
        assertEquals("播完当前队列后", SleepTimer.displayText())
        assertTrue(SleepTimer.describe().contains("当前队列"))
    }

    // ---------------------------------------------------------------- 综合

    @Test
    fun `完整生命周期 倒计时到点关闭再设置播完当前曲`() {
        SleepTimer.setCountdown(1, 0L)
        SleepTimer.tick(30_000L)
        assertIs<SleepTimerMode.Countdown>(SleepTimer.mode)
        assertTrue(SleepTimer.tick(60_000L))
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)

        SleepTimer.setAfterTrack()
        SleepTimer.onTrackChanged("x")
        assertTrue(SleepTimer.onTrackChanged("y"))
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
    }

    @Test
    fun `重复到点抑制 同一 deadline 连续多次 tick 只返回一次 true`() {
        SleepTimer.setCountdown(1, 0L)
        val results = (0 until 5).map { SleepTimer.tick(60_000L + it) }
        assertEquals(1, results.count { it }, "5 次 tick 只能有 1 次触发")
    }

    @Test
    fun `resetForTest 清空全部状态`() {
        SleepTimer.setAfterQueue()
        SleepTimer.onTrackChanged("a")
        SleepTimer.resetForTest()
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
        assertFalse(SleepTimer.onTrackChanged("b"), "重置后旧曲目记忆也要清掉，b 只是首帧确认")
    }
}
