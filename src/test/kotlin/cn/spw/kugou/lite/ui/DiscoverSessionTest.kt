package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * 刷歌推荐会话（跨路由保留）回归测试。
 *
 * 背景（用户报告 2026-11-28）：详情页返回 Home 后 DiscoverPage 组合销毁重建，
 * remember 的区块批次与换一批游标全部归零，LaunchedEffect 重拉 homeDiscover(0)
 * ——区块被刷新成新一批。DiscoverSession 把 state 与游标提升为全局单例，
 * 组合销毁不再丢失。
 */
class DiscoverSessionTest {

    /** 全局单例：多次引用同一实例（组合销毁重建后 state 不丢的前提）。 */
    @Test
    fun `discoverState是全局单例`() {
        assertSame(DiscoverSession.discover, DiscoverSession.discover)
    }

    /** 批次写入后跨引用保留（模拟路由往返：离开组合再回来，值仍在）。 */
    @Test
    fun `批次跨路由保留`() {
        fun song(hash: String) = Song(
            fileName = "x - $hash", title = hash, singer = "x", hash = hash,
            durationSec = 200, imageUrl = null, fileSize = 0L, payType = 0, albumName = null,
        )
        val batch = listOf(song("h1"), song("h2"))
        DiscoverSession.discover.value = Async.Success(batch)
        assertEquals(Async.Success(batch), DiscoverSession.discover.value)
        // 清理：不留全局态污染其他测试
        DiscoverSession.discover.value = Async.Idle
        DiscoverSession.playNum = 0
    }

    /** 游标初始 0；换一批推进逻辑复用 discoverPlayNumAfter（此处只锁会话字段读写）。 */
    @Test
    fun `游标会话级读写`() {
        DiscoverSession.playNum = 8
        assertEquals(8, DiscoverSession.playNum)
        DiscoverSession.playNum = 0
        assertEquals(0, DiscoverSession.playNum)
    }
}
