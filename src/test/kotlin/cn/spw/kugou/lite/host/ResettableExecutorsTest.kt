package cn.spw.kugou.lite.host

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

/** 2026-12-17（A4）：执行器关闭后再次提交必须懒重建，不能 RejectedExecutionException。 */
class ResettableExecutorsTest {

    @Test
    fun `单线程执行器 shutdown 后再提交自动重建并执行`() {
        val ex = ResettableExecutor("test-resettable-executor")
        try {
            repeat(3) { round ->
                val latch = CountDownLatch(1)
                ex.execute { latch.countDown() }
                assertTrue(latch.await(5, TimeUnit.SECONDS), "第 $round 轮执行超时")
                ex.shutdown()
            }
        } finally { ex.shutdown() }
    }

    @Test
    fun `定时执行器 shutdown 后再调度自动重建并执行`() {
        val ex = ResettableScheduledExecutor("test-resettable-scheduled")
        try {
            repeat(3) { round ->
                val latch = CountDownLatch(1)
                ex.schedule({ latch.countDown() }, 1, TimeUnit.MILLISECONDS)
                assertTrue(latch.await(5, TimeUnit.SECONDS), "第 $round 轮调度超时")
                ex.shutdown()
            }
        } finally { ex.shutdown() }
    }
}
