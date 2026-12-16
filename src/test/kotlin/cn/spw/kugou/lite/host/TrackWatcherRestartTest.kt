package cn.spw.kugou.lite.host

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 切歌监听的启停（TDD，2026-12-12）。
 *
 * ## 缺陷本体
 *
 * 轮询执行器是一个 `val`：`stop()` 把它 `shutdownNow()`，之后再 `start()` 就抛
 * `RejectedExecutionException`（BugProbeTest probe13 一直锁着这个缺陷）。
 * 以前监听只在点歌后启动、进程退出前只停一次，所以没人在意；现在插件一启动
 * 就要起监听（接管宿主恢复的队列），插件停用再启用 = stop 之后再 start，
 * 必须能重来。
 *
 * ## 另一个连带缺陷
 *
 * 只换执行器还不够：`start()` 只看 `running`。旧一代循环正卡在一次很长的处理里
 * （下载、重建音源）时 stop 再 start，`running` 又变回 true，旧循环醒来后会
 * 接着轮询 —— 两个循环并存，每次切歌处理两遍。所以每次 start 带一个代际号，
 * 旧循环醒来发现代际不符就退出。
 */
class TrackWatcherRestartTest {

    @BeforeTest
    fun setUp() {
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.stop()
    }

    @AfterTest
    fun tearDown() {
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.stop()
    }

    private fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "等待超时：$what")
            Thread.sleep(20)
        }
    }

    @Test
    fun `停止之后可以再次启动，轮询照常进行`() {
        val rounds = AtomicInteger()
        TrackWatcher.loopIterationHookForTest = { rounds.incrementAndGet() }
        TrackWatcher.start()
        await("第一次启动后的首轮轮询") { rounds.get() >= 1 }
        TrackWatcher.stop()

        val before = rounds.get()
        TrackWatcher.start()
        await("第二次启动后的轮询") { rounds.get() > before }
    }

    @Test
    fun `运行中重复启动不会多起一个循环`() {
        val rounds = AtomicInteger()
        TrackWatcher.loopIterationHookForTest = { rounds.incrementAndGet() }
        TrackWatcher.start()
        val gen = TrackWatcher.loopGenerationForTest()
        TrackWatcher.start()
        TrackWatcher.start()
        await("首轮轮询") { rounds.get() >= 1 }
        TrackWatcher.stop()
        await("循环退出") { gen in TrackWatcher.endedLoopGenerationsForTest }
        assertEquals(
            listOf(gen),
            TrackWatcher.endedLoopGenerationsForTest.filter { it >= gen },
            "同一个运行期只应该有一个循环退出",
        )
    }

    @Test
    fun `旧一代循环正忙时停止再启动，它醒来后退出而不是与新一代并存`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        // 第一代：卡在循环里（模拟一次很长的下载）
        TrackWatcher.loopIterationHookForTest = {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        TrackWatcher.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS), "第一代循环没有跑起来")
        val first = TrackWatcher.loopGenerationForTest()

        TrackWatcher.stop()
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.start()
        val second = TrackWatcher.loopGenerationForTest()
        assertNotEquals(first, second)
        await("第二代循环开始轮询") { second in TrackWatcher.startedLoopGenerationsForTest }

        release.countDown()

        await("第一代循环退出") { first in TrackWatcher.endedLoopGenerationsForTest }
        assertFalse(second in TrackWatcher.endedLoopGenerationsForTest, "第二代循环应该还活着")
    }

    @Test
    fun `每启动一次代际号都往前走`() {
        TrackWatcher.start()
        val first = TrackWatcher.loopGenerationForTest()
        TrackWatcher.start()
        assertEquals(first, TrackWatcher.loopGenerationForTest(), "运行中重复启动不换代")
        TrackWatcher.stop()
        TrackWatcher.start()
        assertNotEquals(first, TrackWatcher.loopGenerationForTest())
    }

    @Test
    fun `停止后已登记的队列与待重试状态都清空`() {
        TrackWatcher.stop()
        assertTrue(TrackWatcher.snapshot().isEmpty())
        assertNull(TrackWatcher.restoredPendingForTest())
    }
}
