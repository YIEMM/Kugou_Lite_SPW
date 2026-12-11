package cn.spw.kugou.lite.host

/**
 * 阻塞式、有界的「等宿主应用队列项」。
 *
 * ## 为什么重建音源之前要等
 *
 * 插件重建音源是「托管加载」：宿主在 `onLoaded` 回调里跳过封面读取
 * （`managed == true` 时直接 return），所以这次封面只能由插件自己重读。
 * 而 `refreshCurrentCover()` 读的是 `player.currentMediaItem` —— 宿主处理
 * `updateMediaItems` 这条异步命令时，才把新地址换进队列项和播放器的当前对象。
 * 重读抢在前面，读到的就是空占位：重读落空，还要吃 5 秒冷却。
 *
 * 所以先等宿主把队列项用上（判定见 [CoverRefreshGate]），再重建音源，最后立刻重读。
 * 重建本身不依赖这次等待；文件里没有封面可重读时不等
 * （见 [CoverRefreshPolicy.shouldWaitForHostApply]）。
 *
 * ## 为什么是阻塞的
 *
 * 调用方（切歌监听线程）下一步就是重建音源，中间没有别的事可做；等待本身
 * 每 [HOST_APPLY_POLL_MS] 读一次宿主队列状态，期间切歌立刻就能发现（一个轮询
 * 周期内以 [Outcome.SWITCHED_AWAY] 返回，不会拖到上限）。上限即 [CoverRefreshGate] 的超时。
 *
 * 时钟、休眠、读数全部注入，测试里用假时钟驱动，不读系统时钟、不真睡。
 */
internal class CoverRefreshWaiter(
    private val gate: CoverRefreshGate = CoverRefreshGate(),
) {

    /** 等待的结果。 */
    enum class Outcome {
        /** 宿主已把这一项用上（队列状态里连续两次匹配）。 */
        APPLIED,

        /** 到上限仍没等到；调用方照常往下走，封面交给之后的探测兜底。 */
        TIMED_OUT,

        /** 宿主已切到别的曲目，调用方应放弃为旧曲目做的事。 */
        SWITCHED_AWAY,
    }

    /**
     * 等宿主队列里的当前曲目变成 [trackId] 且 path 等于 [expectedPath]。
     *
     * 首次立即判定一次，之后每 [HOST_APPLY_POLL_MS] 一次；[CoverRefreshGate] 的
     * 超时即 [Outcome.TIMED_OUT]。同一个实例只用于一次等待 —— 内部的 gate 记着
     * 首次调用的时刻。
     *
     * [read] 抛异常按「读不到」处理（等价于返回 null），不让一次反射失败中断等待。
     * [sleep] 抛出的 `InterruptedException` 原样上抛：线程被中断时放弃等待，由调用方处理。
     *
     * @param now 当前时刻（毫秒）；必须随 [sleep] 前进
     * @param sleep 休眠给定的毫秒数
     * @param read 读宿主队列状态里的 (当前曲目 id, path)；读不到返回 null
     */
    fun await(
        trackId: String,
        expectedPath: String,
        now: () -> Long,
        sleep: (Long) -> Unit,
        read: () -> Pair<String, String>?,
    ): Outcome {
        while (true) {
            // 读数抛异常按「读不到」处理：一次反射失败不该中断等待
            val identity = try {
                read()
            } catch (t: Throwable) {
                null
            }
            when (gate.decide(now(), identity?.first, identity?.second, trackId, expectedPath)) {
                CoverRefreshGate.Decision.CANCEL -> return Outcome.SWITCHED_AWAY

                CoverRefreshGate.Decision.KEEP_WAITING -> sleep(HOST_APPLY_POLL_MS)

                // REFRESH_NOW 有两个来源：连续两次匹配，或等待已超时。
                // 最后一次读数匹配只可能是前者 —— 超时那条路走的时候读数必然不匹配。
                CoverRefreshGate.Decision.REFRESH_NOW -> {
                    val applied = identity?.first == trackId && identity.second == expectedPath
                    return if (applied) Outcome.APPLIED else Outcome.TIMED_OUT
                }
            }
        }
    }
}
