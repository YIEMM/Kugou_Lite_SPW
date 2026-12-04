package cn.spw.kugou.lite.host

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

// =====================================================================================
// T1#13 睡眠定时「接线层」测试（TDD，与 SleepTimerTest 分开）。
//
// SleepTimerTest 锁纯逻辑；本类锁**注入边界**：状态机判完 true 之后，
// 接线层到底调了几次暂停、会不会重复调、异常会不会把别的路径带崩。
// 全程用桩替换 pauseAction / clock，不加载宿主类、不碰真实时钟。
// =====================================================================================
class SleepTimerWiringTest {

    private var pauseCount = 0
    private var now = 0L

    private fun installStubs() {
        pauseCount = 0
        now = 0L
        SleepTimerWiring.pauseAction = { pauseCount++; true }
        SleepTimerWiring.clock = { now }
    }

    @AfterTest
    fun 复位() {
        SleepTimerWiring.resetForTest()
    }

    @Test
    fun `倒计时到点只调一次 pause`() {
        installStubs()
        SleepTimer.setCountdown(1, now)
        now = 60_000L
        SleepTimerWiring.onTrackChanged("kugou-a") // 与倒计时无关，不得误触发
        assertEquals(0, pauseCount)

        SleepTimerWiring.tickOnce()
        assertEquals(1, pauseCount, "到点必须真的调一次 pause")
        SleepTimerWiring.tickOnce()
        SleepTimerWiring.tickOnce()
        assertEquals(1, pauseCount, "重复 tick 不得重复 pause")
    }

    @Test
    fun `播完当前曲切换时调一次 pause`() {
        installStubs()
        SleepTimer.setAfterTrack()
        SleepTimerWiring.onTrackChanged("kugou-1") // 首帧登记，不暂停
        assertEquals(0, pauseCount)
        SleepTimerWiring.onTrackChanged("kugou-2")
        assertEquals(1, pauseCount)
        SleepTimerWiring.onTrackChanged("kugou-3") // 已归 Off，不得再暂停
        assertEquals(1, pauseCount)
    }

    @Test
    fun `队列结束只调一次 pause`() {
        installStubs()
        SleepTimer.setAfterQueue()
        SleepTimerWiring.onQueueEnded()
        assertEquals(1, pauseCount)
        SleepTimerWiring.onQueueEnded()
        assertEquals(1, pauseCount)
    }

    @Test
    fun `关闭态下事件不调 pause`() {
        installStubs()
        SleepTimerWiring.onTrackChanged("kugou-1")
        SleepTimerWiring.onTrackChanged("kugou-2")
        SleepTimerWiring.onQueueEnded()
        assertEquals(0, pauseCount)
    }

    @Test
    fun `暂停动作抛异常不会把接线层带崩`() {
        installStubs()
        SleepTimerWiring.pauseAction = { throw IllegalStateException("宿主动作炸了") }
        SleepTimer.setAfterQueue()
        // 关键：不能抛出。TrackWatcher 的轮询线程约定是任何异常都不能漏出去，
        // 漏一次整条切歌监听静默死掉。
        SleepTimerWiring.onQueueEnded()
        assertEquals(SleepTimerMode.Off, SleepTimer.mode)
    }

    @Test
    fun `暂停返回 false 只记日志不影响状态`() {
        installStubs()
        SleepTimerWiring.pauseAction = { false }
        SleepTimer.setAfterQueue()
        SleepTimerWiring.onQueueEnded()
        assertEquals(SleepTimerMode.Off, SleepTimer.mode, "暂停失败也视为定时已消费，不重试")
    }

    @Test
    fun `未到点 tick 不 pause`() {
        installStubs()
        SleepTimer.setCountdown(5, now)
        now = 60_000L
        SleepTimerWiring.tickOnce()
        assertEquals(0, pauseCount)
        now = 299_999L
        SleepTimerWiring.tickOnce()
        assertEquals(0, pauseCount)
    }

    @Test
    fun `tick 周期为 1 秒且 resetForTest 不启动线程`() {
        installStubs()
        assertEquals(1_000L, SleepTimerWiring.TICK_MS)
        SleepTimerWiring.resetForTest()
        assertFalse(SleepTimerWiring.started)
    }
}
