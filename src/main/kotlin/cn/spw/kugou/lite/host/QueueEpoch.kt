package cn.spw.kugou.lite.host

import java.util.concurrent.atomic.AtomicInteger

/**
 * 队列代际（2026-12-12，交接文档三轮 F3）。
 *
 * 补地址的线程要取流、下载，一跑好几秒。期间用户点了别的歌、整条队列换了：这个线程跑完回来
 * 还会 `updateMediaItems` —— 更新的恰好是**新队列的当前曲目**时，宿主会刷新它、打断刚开始的播放
 * （「点歌后卡一下」）；它发现的「不可播」也会被从新队列里剔除。
 *
 * 所以线程出发时领一个代际令牌，每次要动宿主之前先核对（[isStale]）。
 */
internal class QueueEpoch {
    private val counter = AtomicInteger()

    /** 队列换了（新点歌 / 监听重启）：让之前发出去的令牌全部作废，返回新令牌。 */
    fun renew(): Int = counter.incrementAndGet()

    /** 此刻的令牌（派后台线程出去之前领一个，见 [isStale]）。 */
    fun current(): Int = counter.get()

    /** 这个令牌是不是已经过期（发出去之后队列又换过）。 */
    fun isStale(token: Int): Boolean = counter.get() != token
}
