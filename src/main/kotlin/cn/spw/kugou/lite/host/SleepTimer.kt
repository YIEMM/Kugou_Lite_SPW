package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag

/**
 * 睡眠定时的三种状态。
 *
 * ## 为什么只有三态、没有「应用内退出」之类的第四态
 *
 * 上游 md3 的 SleepTimerMode 还有 endOfTrack / batterySaver 等行为位，
 * 但那是 App 自己的播放器。本插件跑在 Salt Player 宿主里：
 * - 插件**无权**结束宿主进程，也不该偷偷停掉宿主后台服务；
 * - 能做的动作只有一个 —— 调 PlaybackController.pause()。
 *
 * 所以这里只保留「什么时候该 pause」这一个可执行语义，其余交给展示层。
 */
sealed interface SleepTimerMode {
    /** 未启用。 */
    data object Off : SleepTimerMode

    /** 倒计时：到 [deadlineMillis]（绝对时刻，由调用方用同源时钟给出）即 pause。 */
    data class Countdown(val deadlineMillis: Long) : SleepTimerMode

    /** 播完当前这一首就 pause：用「切歌」作为「这首唱完了」的唯一可观测信号。 */
    data object AfterCurrentTrack : SleepTimerMode

    /** 播完当前队列就 pause：用「队列结束」信号触发。 */
    data object AfterCurrentQueue : SleepTimerMode
}

/**
 * 睡眠定时状态机（SDD Task 5 / T1#13）。
 *
 * ## 宿主能力核实结论（决定了本类的形态）
 *
 * 2026-12-04 对 Kotlin 侧做了全量核查：
 * - TrackWatcher：700ms 轮询 + readCurrentTrackId() 与上一次 id 对比，
 *   **只在「曲目 id 变了」时**往下走；没有任何 onCompletion /
 *   onPlaybackStateChanged 之类的完成事件。
 * - PlaybackBridge：只有 pause()/prepare()/play() 的反射句柄与
 *   ensureController()，**没有**向插件暴露播放结束回调。
 * - 宿主 PlaybackController 上能反射到的是动作方法，不是监听器注册口。
 *
 * 结论：Kotlin 侧**不存在**「播放完成事件」。
 * 因此不去反射猜宿主新 API（脆弱且无从验证），改用可观测代理：
 * - 倒计时 → 纯 deadline 判定（调度器每拍调 tick）；
 * - 播完当前曲 → pendingStopAfterTrack 标记，由 onTrackChanged 触发；
 * - 播完队列 → onQueueEnded，由 TrackWatcher 判定当前曲已不在队列时投递。
 *
 * ## 纯函数约束（可稳定单测的前提）
 *
 * - 时间一律由调用方传入 nowMillis，本类**不读系统时钟**；
 * - 不 sleep、不建线程、不持有调度器；
 * - 全部状态是普通可变字段，测试间用 resetForTest 隔离。
 *
 * 这样 SleepTimerTest 可以在毫秒级确定性跑完全部用例，
 * 也不会因为 CI 机器慢而偶发红。
 *
 * ## 一旦触发就归 Off，天然抑制重复触发
 *
 * 所有触发路径都先把 mode 置 Off 再返回 true，所以「tick 连续调用」、
 * 「切歌后队列结束」这类连续事件最多只会有一次 true —— 调用方无需再去重。
 */
object SleepTimer {

    private const val TAG = "sleep-timer"

    /** 每分钟毫秒数。 */
    private const val MS_PER_MINUTE = 60_000L

    /** 当前状态。 */
    @Volatile
    var mode: SleepTimerMode = SleepTimerMode.Off
        private set

    /**
     * 最近一次 tick / remainingMillis 观测到的 now（毫秒）。
     *
     * 只用来算展示剩余时间；不参与触发判定（判定直接比 deadline），
     * 这样即使调用方忘了先 tick 也能正确显示。
     */
    @Volatile
    private var lastNowMillis: Long = 0L

    /**
     * AfterCurrentTrack 的锚点：设置那一刻正在播放的曲目 id。
     *
     * 空串表示「还不知道当前是哪首」：第一次 onTrackChanged 只做登记不触发。
     * 否则用户在「正在播 A」时打开定时，TrackWatcher 下一拍回报 A，
     * 会被误判成「A 已播完切到了 A」——一设置就暂停，完全错。
     */
    @Volatile
    private var anchorTrackId: String = ""

    // ---------------------------------------------------------------- 设置

    /**
     * 设置倒计时。
     *
     * @param minutes 分钟数；**负值钳到 0**（下一次 tick 立即到点）。
     *   超大值走 Long 乘法而非 Int，避免 Int.MAX_VALUE * 60000 溢出成负数。
     * @param nowMillis 调用方给的当前时刻（必须与后续 tick 同源）。
     */
    fun setCountdown(minutes: Int, nowMillis: Long) {
        val safeMinutes = if (minutes < 0) 0L else minutes.toLong()
        // 用 Long 乘法：Int.MAX_VALUE * 60_000 ≈ 1.3e14，仍在 Long 范围内
        val span = safeMinutes * MS_PER_MINUTE
        val deadline = if (Long.MAX_VALUE - nowMillis < span) Long.MAX_VALUE else nowMillis + span
        mode = SleepTimerMode.Countdown(deadline)
        lastNowMillis = nowMillis
        anchorTrackId = ""
        Diag.info(TAG, "设置倒计时 $safeMinutes 分钟（deadline=$deadline）")
    }

    /** 设置为「播完当前这一首后暂停」。锚点由第一次 onTrackChanged 登记。 */
    fun setAfterTrack() {
        mode = SleepTimerMode.AfterCurrentTrack
        anchorTrackId = ""
        Diag.info(TAG, "设置为播完当前歌曲后暂停")
    }

    /** 设置为「播完当前队列后暂停」。 */
    fun setAfterQueue() {
        mode = SleepTimerMode.AfterCurrentQueue
        anchorTrackId = ""
        Diag.info(TAG, "设置为播完当前队列后暂停")
    }

    /**
     * 取消定时。
     *
     * 同时清锚点：用户关掉再打开「播完当前曲」时必须重新确认当前曲，
     * 不能沿用上一轮的旧锚点（否则一设置就可能立刻触发）。
     */
    fun cancel() {
        val was = mode
        mode = SleepTimerMode.Off
        anchorTrackId = ""
        if (was != SleepTimerMode.Off) Diag.info(TAG, "已取消睡眠定时（原状态=$was）")
    }

    // ---------------------------------------------------------------- 事件

    /**
     * 调度器每拍调用一次。
     *
     * @return true 表示**本次**需要执行 pause；调用方据此调 PlaybackBridge.pause，
     *   其余情况一律 false。
     *
     * 只有 Countdown 会被 tick 触发：AfterCurrentTrack / AfterCurrentQueue
     * 属于「等一个事件」，时间流逝本身不构成条件。
     */
    fun tick(nowMillis: Long): Boolean {
        lastNowMillis = nowMillis
        val current = mode
        if (current !is SleepTimerMode.Countdown) return false
        if (nowMillis < current.deadlineMillis) return false
        // 先归 Off 再返回 true：这是「只触发一次」的唯一保证点。
        // 所有触发路径共用这个顺序（见 onTrackChanged / onQueueEnded）。
        mode = SleepTimerMode.Off
        anchorTrackId = ""
        Diag.info(TAG, "倒计时到点，暂停播放")
        return true
    }

    /**
     * TrackWatcher 报告当前曲目变了（含首次登记）。
     *
     * @return true 表示此刻该 pause。
     *
     * **第一次调用只登记锚点**：TrackWatcher 的轮询本身无状态（它不知道
     * 计时是什么时候开始的），首帧确认是唯一的防误触发手段。
     */
    fun onTrackChanged(newTrackId: String): Boolean {
        val current = mode
        if (current !== SleepTimerMode.AfterCurrentTrack) return false
        if (anchorTrackId.isEmpty()) {
            anchorTrackId = newTrackId
            return false
        }
        if (newTrackId == anchorTrackId) return false
        mode = SleepTimerMode.Off
        anchorTrackId = ""
        Diag.info(TAG, "当前歌曲已播完（切到 $newTrackId），暂停播放")
        return true
    }

    /**
     * 当前队列播完了。
     *
     * @return true 表示此刻该 pause。
     *
     * 只有 AfterCurrentQueue 关心这个事件；倒计时和播完当前曲都不理会，
     * 否则「队列播完但用户还设着倒计时」会被提前掐掉。
     */
    fun onQueueEnded(): Boolean {
        if (mode !== SleepTimerMode.AfterCurrentQueue) return false
        mode = SleepTimerMode.Off
        anchorTrackId = ""
        Diag.info(TAG, "当前队列已播完，暂停播放")
        return true
    }

    // ---------------------------------------------------------------- 展示

    /**
     * 剩余毫秒（永不为负）。
     *
     * 非 Countdown 状态一律 0：AfterCurrentTrack 的剩余时间是「这首还剩多久」，
     * 插件拿不到宿主真实剩余，**不编造** —— 返回 0 并由 UI 显示固定文案。
     */
    fun remainingMillis(): Long {
        val current = mode
        if (current !is SleepTimerMode.Countdown) return 0L
        val left = current.deadlineMillis - lastNowMillis
        return if (left > 0) left else 0L
    }

    /**
     * 设置页用的短标签。
     *
     * 倒计时用 MM:SS；超过 99 分钟也不进位成小时 —— 睡眠定时很少超过 100 分钟，
     * 换成 1:40:00 反而更难一眼读。
     */
    fun displayText(): String = when (val current = mode) {
        SleepTimerMode.Off -> "关闭"
        is SleepTimerMode.Countdown -> formatMmSs(current.deadlineMillis - lastNowMillis)
        SleepTimerMode.AfterCurrentTrack -> "播完当前歌曲后"
        SleepTimerMode.AfterCurrentQueue -> "播完当前队列后"
    }

    /** 设置页用的一句话状态描述（带「定时关闭：」前缀，避免与别的行混淆）。 */
    fun describe(): String = when (val current = mode) {
        SleepTimerMode.Off -> "定时关闭：未启用"
        is SleepTimerMode.Countdown -> "定时关闭：${formatMmSs(current.deadlineMillis - lastNowMillis)} 后"
        SleepTimerMode.AfterCurrentTrack -> "定时关闭：播完当前歌曲后"
        SleepTimerMode.AfterCurrentQueue -> "定时关闭：播完当前队列后"
    }

    // ---------------------------------------------------------------- 测试

    /** 单测隔离用：把状态机恢复到初始态。 */
    fun resetForTest() {
        mode = SleepTimerMode.Off
        anchorTrackId = ""
        lastNowMillis = 0L
    }

    /**
     * 秒级格式化。
     *
     * 用**向上取整**而不是截断：剩 59.5 秒显示 00:01 比 00:59 更符合
     * 「还剩 1 秒」的直觉，也保证不会出现面板显示 00:00 却还没触发的空窗。
     * 负数一律钳成 0（时钟回拨或到点瞬间都可能出现负差值）。
     */
    private fun formatMmSs(rawLeft: Long): String {
        val left = if (rawLeft > 0) rawLeft else 0L
        val totalSec = (left + 999L) / 1000L
        val minutes = totalSec / 60L
        val seconds = totalSec % 60L
        return buildString {
            if (minutes < 10) append("0")
            append(minutes)
            append(":")
            if (seconds < 10) append("0")
            append(seconds)
        }
    }
}
