package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 队列代际：旧队列派出去的后台线程，不能再动新队列（2026-12-12，交接文档三轮 F3）。
 *
 * 补地址的线程要取流、下载，一跑好几秒。期间用户点了别的歌、整条队列换了：这个线程跑完回来
 * 还会 `updateMediaItems` —— 更新的恰好是**新队列的当前曲目**时，宿主会刷新它、打断刚开始的播放
 * （「点歌后卡一下」）。所以线程出发时领一个代际令牌，每次要动宿主之前先核对。
 */
class QueueEpochTest {

    @Test
    fun `没换队列时令牌一直有效`() {
        val epoch = QueueEpoch()
        val token = epoch.renew()
        assertFalse(epoch.isStale(token))
    }

    @Test
    fun `current 取的是此刻的令牌，取多少次都不会让手上的令牌作废`() {
        val epoch = QueueEpoch()
        val token = epoch.renew()
        assertEquals(token, epoch.current())
        assertEquals(token, epoch.current())
        assertFalse(epoch.isStale(token), "派线程出去之前领令牌，不能顺手把别人的作废")
    }

    @Test
    fun `换了队列之后旧令牌作废`() {
        val epoch = QueueEpoch()
        val old = epoch.renew()
        epoch.renew()
        assertTrue(epoch.isStale(old))
    }

    @Test
    fun `换过多次之后只有最新的令牌有效`() {
        val epoch = QueueEpoch()
        val first = epoch.renew()
        val second = epoch.renew()
        val third = epoch.renew()
        assertTrue(epoch.isStale(first))
        assertTrue(epoch.isStale(second))
        assertFalse(epoch.isStale(third))
    }
}
