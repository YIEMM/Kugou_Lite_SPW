package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.host.SleepTimer
import cn.spw.kugou.lite.host.SleepTimerMode
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// =====================================================================================
// T1#13 睡眠定时的**设置页纯函数**测试。
//
// 锁三件容易回归的事：
// 1) 选项表与状态机的映射（点哪一行 = 设什么）；
// 2) 选中判定按「种类」而不是结构相等 —— Countdown 带 deadline，
//    用 == 会让点了 30 分钟却没有任何一行高亮；
// 3) 剩余时间文案的边界（负数、不足一分钟、进位）。
// =====================================================================================
class SleepTimerUiTest {

    @AfterTest
    fun 复位() {
        SleepTimer.resetForTest()
    }

    @Test
    fun `选项表包含四个互斥项且顺序固定`() {
        assertEquals(4, sleepTimerOptions.size)
        assertEquals(SleepTimerMode.Off, sleepTimerOptions[0].mode)
        assertTrue(sleepTimerOptions[1].mode is SleepTimerMode.Countdown)
        assertEquals(SleepTimerMode.AfterCurrentTrack, sleepTimerOptions[2].mode)
        assertEquals(SleepTimerMode.AfterCurrentQueue, sleepTimerOptions[3].mode)
    }

    @Test
    fun `选项标签与说明都非空`() {
        for (o in sleepTimerOptions) {
            assertTrue(o.label.isNotBlank(), "标签不能为空")
            assertTrue(o.hint.isNotBlank(), "说明不能为空：${o.label}")
        }
    }

    @Test
    fun `点关闭项等于取消`() {
        SleepTimer.setAfterTrack()
        applySleepTimerOption(SleepTimerMode.Off, 0L)
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
    }

    @Test
    fun `点倒计时项使用默认分钟数`() {
        applySleepTimerOption(SleepTimerMode.Countdown(0L), 1_000L)
        val m = SleepTimer.mode
        assertTrue(m is SleepTimerMode.Countdown)
        assertEquals(1_000L + SLEEP_TIMER_DEFAULT_MINUTES * 60_000L, (m as SleepTimerMode.Countdown).deadlineMillis)
    }

    @Test
    fun `点播完当前曲与播完队列分别落对应状态`() {
        applySleepTimerOption(SleepTimerMode.AfterCurrentTrack, 0L)
        assertEquals(SleepTimerMode.AfterCurrentTrack, SleepTimer.mode)
        applySleepTimerOption(SleepTimerMode.AfterCurrentQueue, 0L)
        assertEquals(SleepTimerMode.AfterCurrentQueue, SleepTimer.mode)
    }

    @Test
    fun `选中判定按种类而不是结构相等`() {
        val live = SleepTimerMode.Countdown(999_999L)
        val option = SleepTimerMode.Countdown(0L)
        assertFalse(option == live, "前提：两者结构上不相等")
        assertTrue(sleepTimerKindMatches(option, live), "但种类相同，必须判为选中")
    }

    @Test
    fun `不同种类互不匹配`() {
        assertFalse(sleepTimerKindMatches(SleepTimerMode.Off, SleepTimerMode.AfterCurrentTrack))
        assertFalse(sleepTimerKindMatches(SleepTimerMode.AfterCurrentTrack, SleepTimerMode.AfterCurrentQueue))
        assertFalse(sleepTimerKindMatches(SleepTimerMode.Countdown(0L), SleepTimerMode.Off))
        assertFalse(sleepTimerKindMatches(SleepTimerMode.AfterCurrentQueue, SleepTimerMode.Countdown(0L)))
    }

    @Test
    fun `剩余文案把毫秒格式化成分秒`() {
        assertEquals("30:00", formatSleepRemaining(30 * 60_000L))
        assertEquals("01:59", formatSleepRemaining(119_000L))
        assertEquals("00:01", formatSleepRemaining(1L))
        assertEquals("00:00", formatSleepRemaining(0L))
    }

    @Test
    fun `剩余文案对负值钳零不出现负号`() {
        assertEquals("00:00", formatSleepRemaining(-5_000L))
        assertEquals("00:00", formatSleepRemaining(Long.MIN_VALUE))
    }

    @Test
    fun `状态文案覆盖四态`() {
        assertEquals("定时关闭：未启用", sleepTimerStatusText(SleepTimerMode.Off, 0L))
        assertEquals("定时关闭：05:00 后", sleepTimerStatusText(SleepTimerMode.Countdown(0L), 300_000L))
        assertEquals("定时关闭：播完当前歌曲后", sleepTimerStatusText(SleepTimerMode.AfterCurrentTrack, 0L))
        assertEquals("定时关闭：播完当前队列后", sleepTimerStatusText(SleepTimerMode.AfterCurrentQueue, 0L))
    }

    @Test
    fun `尾随文字关闭态是勾其余是短标签或时间`() {
        assertEquals("✓", sleepTimerTrailingText(SleepTimerMode.Off, 0L))
        assertEquals("30:00", sleepTimerTrailingText(SleepTimerMode.Countdown(0L), 1_800_000L))
        assertEquals("本曲", sleepTimerTrailingText(SleepTimerMode.AfterCurrentTrack, 0L))
        assertEquals("队列", sleepTimerTrailingText(SleepTimerMode.AfterCurrentQueue, 0L))
    }

    @Test
    fun `默认分钟数是 30`() {
        assertEquals(30, SLEEP_TIMER_DEFAULT_MINUTES)
    }
}
