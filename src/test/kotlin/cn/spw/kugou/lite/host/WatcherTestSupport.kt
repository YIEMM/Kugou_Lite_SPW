package cn.spw.kugou.lite.host

import kotlin.test.assertTrue

/**
 * 驱动切歌监听循环的用例共用的小工具。
 *
 * ## 为什么要等轮询线程退出
 *
 * [TrackWatcher.stop] 只是让循环「下一轮不再开始」，在途的那一轮还会跑完。它跑的那几毫秒里，
 * 下一个用例可能已经把桩换成了自己的（`restoredFillForTest` 这些都是 object 上的全局变量），
 * 于是上一首的收尾调到了下一个用例的桩。2026-12-12 压测时抓到过一次：上一个用例接管的收尾
 * 往下一个用例的 `fills` 里塞了一项，那个用例断言「不该补地址」就红了。
 * 所以凡是在用例前后停监听的地方都走 [stopIdle]，不直接调 [TrackWatcher.stop]。
 */
internal object WatcherTestSupport {

    /** 等到 [condition] 成立；超过 [timeoutMs] 抛断言错误。 */
    fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "等待超时：$what")
            Thread.sleep(20)
        }
    }

    /** 停监听，并等它的轮询线程真正退出。 */
    fun stopIdle() {
        val alive = TrackWatcher.startedLoopGenerationsForTest - TrackWatcher.endedLoopGenerationsForTest
        TrackWatcher.stop()
        if (alive.isNotEmpty()) {
            await("轮询线程退出（代际 $alive）") { TrackWatcher.endedLoopGenerationsForTest.containsAll(alive) }
        }
    }
}
