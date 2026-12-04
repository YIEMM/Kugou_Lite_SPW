package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 睡眠定时的接线层（SDD Task 5 / T1#13）。
 *
 * 把纯逻辑状态机 [SleepTimer] 接到真实宿主上：
 * - **时间**：单线程调度器每 [TICK_MS] 调一次 SleepTimer.tick；
 * - **切歌**：由 TrackWatcher 的轮询链路调 [onTrackChanged]；
 * - **队列结束**：由 TrackWatcher 判定「当前曲已不在已登记队列里」时调 [onQueueEnded]；
 * - **动作**：状态机返回 true 就调 [PlaybackBridge.pause]。
 *
 * ## 为什么 tick 周期是 1 秒而不是跟着 700ms 轮询
 *
 * 倒计时的用户可见精度是分钟级，1 秒完全够；跟轮询走会把一个纯 UI 定时
 * 绑死在音频链路的节奏上（轮询将来调整会连带改定时）。代价是最多晚 1 秒暂停，
 * 对「睡觉时停止播放」这个场景无感。
 *
 * ## 线程与异常纪律
 *
 * 调度线程是 daemon，且**任何异常都不许漏出去** —— 漏一次 ScheduledExecutor
 * 就会静默取消后续所有执行（定时到了不暂停，用户只会觉得「这功能坏了」，
 * 而日志里什么都没有）。所以 tick 整体包在 runCatching 里。
 *
 * ## 持久化：故意不持久化
 *
 * 睡眠定时是「这一次想听着睡着」的一次性意图，冷启动后还挂着倒计时
 * 反而会莫名其妙把歌停掉。所以状态只在进程内，[stop] 即清空（见交付报告）。
 */
object SleepTimerWiring {

    private const val TAG = "sleep-timer"

    /** 调度精度。见类文档「为什么 1 秒」。 */
    const val TICK_MS = 1_000L

    private var executor: ScheduledExecutorService? = null

    /**
     * 暂停动作的注入点。
     *
     * 默认直连 [PlaybackBridge.pause]；测试可替换成计数器桩，
     * 从而在**不加载宿主类**的前提下验证「到点只 pause 一次」。
     */
    @Volatile
    internal var pauseAction: () -> Boolean = { PlaybackBridge.pause() }

    /** 当前时间来源。默认系统时钟；测试注入固定值以满足纯函数约束。 */
    @Volatile
    internal var clock: () -> Long = { System.currentTimeMillis() }

    /** 是否已启动（供 UI 判断要不要显示定时面板，不参与逻辑）。 */
    @Volatile
    var started: Boolean = false
        private set

    /** 启动调度器。重复调用安全（宿主热重载会重入）。 */
    fun start() {
        if (executor != null) return
        val ex = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "kugou-lite-sleep-timer").apply {
                isDaemon = true
                // 优先级压到最低：定时判定绝不该和音频链路抢 CPU
                priority = Thread.MIN_PRIORITY
            }
        }
        ex.scheduleWithFixedDelay({ tickOnce() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        executor = ex
        started = true
        Diag.info(TAG, "睡眠定时调度已启动（每 ${TICK_MS}ms 判定一次）")
    }

    /**
     * 停止调度器并清空状态。
     *
     * 为什么不保留状态：插件被卸载/宿主退出后，残留的倒计时没有任何意义，
     * 下次注入时若直接触发会在用户毫无预期的情况下暂停播放。
     */
    fun stop() {
        runCatching { executor?.shutdownNow() }
        executor = null
        started = false
        SleepTimer.cancel()
    }

    /**
     * 调度线程的每一拍。
     *
     * 对测试可见（internal）：把「判断 + 执行暂停」这条完整路径也纳入单测，
     * 否则测试只能验证状态机的返回值，验不到「接线层真的调了 pause」。
     */
    internal fun tickOnce() {
        try {
            val fire = SleepTimer.tick(clock())
            if (fire) firePause("倒计时到点")
        } catch (t: Throwable) {
            // 绝不能让异常冒出去：ScheduledExecutorService 会在任务抛异常后
            // 静默停止后续调度，定时从此永久失效且日志无痕。
            Diag.warn(TAG, "tick 异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ---------------------------------------------------------------- 事件入口

    /** TrackWatcher 每次确认「当前曲目变了」时调用。 */
    fun onTrackChanged(trackId: String) {
        try {
            if (SleepTimer.onTrackChanged(trackId)) firePause("播完当前歌曲")
        } catch (t: Throwable) {
            Diag.warn(TAG, "切歌判定异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** TrackWatcher 判定当前队列已播完时调用。 */
    fun onQueueEnded() {
        try {
            if (SleepTimer.onQueueEnded()) firePause("播完当前队列")
        } catch (t: Throwable) {
            Diag.warn(TAG, "队列结束判定异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** 执行暂停。失败只记日志：到点了就是到点了，不重试（会反复打断）。 */
    private fun firePause(reason: String) {
        val ok = runCatching { pauseAction() }.getOrElse {
            Diag.warn(TAG, "暂停动作异常（${reason}）：${it.javaClass.simpleName}: ${it.message}")
            false
        }
        if (ok) Diag.info(TAG, "睡眠定时生效（${reason}），已暂停")
        else Diag.warn(TAG, "睡眠定时生效（${reason}），但暂停未执行成功")
    }

    // ---------------------------------------------------------------- 测试

    /** 单测隔离：恢复默认注入并清空状态机。 */
    fun resetForTest() {
        runCatching { executor?.shutdownNow() }
        executor = null
        started = false
        pauseAction = { PlaybackBridge.pause() }
        clock = { System.currentTimeMillis() }
        SleepTimer.resetForTest()
    }
}
