package cn.spw.kugou.lite.host

/**
 * G7-④/G15 日志纪律：播放历史上报重试日志的状态门 —— 只在状态变化时放行一条。
 *
 * 现场：旧实现每个采样周期（约 700ms）都判一次「未确认成功」，只要没成功就打
 * 一条 INFO，真机 16 秒刷 25 条（用户点名「每 700ms 一条『未确认成功』也是刷屏」）。
 * 修复：进入重试态打一条，之后同状态的重复采样不再输出；确认成功（或曲目被
 * 永久跳过）即退出重试态，下一段新失败才允许再打一条；插件 stop 后 [clear]
 * 复位（新会话是新的状态段）。
 *
 * 门是**通道级**的而非曲目级：ListenReporter 的退避窗口（nextAttemptAtMs）本就
 * 按整条 CSCC 通道计（频控是通道的事，见 ListenReporter.consecutiveFailures 注释），
 * 日志门与之同粒度。纯逻辑、无依赖，单测直接驱动状态机。
 */
class ListenLogGate {
    private var inRetry = false

    /** 仅供测试观察：当前是否处于重试态。 */
    @Synchronized
    fun isInRetry(): Boolean = inRetry

    /** 一次「未确认成功」采样：进入重试态的第一次返回 true（放行日志），其后返回 false。 */
    @Synchronized
    fun onUnconfirmed(): Boolean {
        if (inRetry) return false
        inRetry = true
        return true
    }

    /** 上报成功（或曲目被永久跳过）：退出重试态，下次失败重新放行一条。 */
    @Synchronized
    fun onConfirmed() {
        inRetry = false
    }

    /** 插件 stop：会话重启，门复位（与 TrackWatcher.stop 的闸门重置对应）。 */
    @Synchronized
    fun clear() {
        inRetry = false
    }
}
