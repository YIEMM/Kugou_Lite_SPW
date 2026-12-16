package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 点歌交接（TDD，2026-12-12）。
 *
 * ## 缺陷本体
 *
 * 点歌流程是「取流 → 下载 → 建宿主队列 → 登记新队列」。最后一步登记时，
 * 起始曲目被预先标记成「已处理」（否则监听会在播放开始约 1 秒内把它重做一遍）。
 * 但宿主切过去是**异步**的：登记之后、宿主真正切过去之前的那一两轮轮询，
 * 读到的当前曲目还是被点歌取代的旧曲目。旧曲目恰好也在新登记的队列里时
 * （同一个歌单里换歌、或接管了恢复的队列之后第一次点歌），
 * 它会被当成「切到了另一首」走完整条绑定链：暂停 → 换源 → 播放 —— 旧歌从头
 * 再响一下，随后才换成点的那首。
 *
 * 线上日志 292 次点歌里有 2 次「点歌 X」之后紧跟「检测到切歌：Y」（Y 是旧曲目）。
 *
 * ## 规则
 *
 * 登记新队列时记下「此刻宿主还停在的旧曲目」。宿主换到点选的那首之前，
 * 这首旧曲目一律不动；换过去了，交接结束。旧曲目不在新队列里时本来就
 * 是「未知曲目」，不需要本判定 —— 它只管「旧曲目也在新队列里」这个空档。
 */
class PickHandoverTest {

    @Test
    fun `登记时宿主还停在旧曲目，则旧曲目被按住`() {
        val h = PickHandover()
        h.onPick(pickedId = "kugou-NEW", currentAtPick = "kugou-OLD")
        assertTrue(h.shouldHold("kugou-OLD"))
    }

    @Test
    fun `点选的那首不被按住，它出现即交接结束`() {
        val h = PickHandover()
        h.onPick("kugou-NEW", "kugou-OLD")
        assertFalse(h.shouldHold("kugou-NEW"))
        assertFalse(h.shouldHold("kugou-OLD"), "交接已结束：之后切回旧曲目按正常流程处理")
    }

    @Test
    fun `队列里的其他曲目不受影响`() {
        val h = PickHandover()
        h.onPick("kugou-NEW", "kugou-OLD")
        assertFalse(h.shouldHold("kugou-THIRD"))
        assertTrue(h.shouldHold("kugou-OLD"), "别的曲目播过，不等于宿主已经换到点选的那首")
    }

    @Test
    fun `登记时宿主已经换到点选的那首，则没有交接`() {
        val h = PickHandover()
        h.onPick(pickedId = "kugou-NEW", currentAtPick = "kugou-NEW")
        assertFalse(h.shouldHold("kugou-OLD"), "此刻的旧曲目是上一轮播放的，不该被按住")
    }

    @Test
    fun `读不到宿主当前曲目时不按住任何曲目`() {
        val h = PickHandover()
        h.onPick(pickedId = "kugou-NEW", currentAtPick = null)
        assertFalse(h.shouldHold("kugou-OLD"))
        h.onPick(pickedId = "kugou-NEW", currentAtPick = "")
        assertFalse(h.shouldHold("kugou-OLD"))
    }

    @Test
    fun `旧曲目不是我们的曲目时不按住`() {
        // 播的是宿主本地曲库的歌：本来就走「非酷狗来源」分支，不需要交接
        val h = PickHandover()
        h.onPick(pickedId = "kugou-NEW", currentAtPick = "local-123")
        assertFalse(h.shouldHold("local-123"))
    }

    @Test
    fun `再一次点歌时以新的交接为准`() {
        val h = PickHandover()
        h.onPick("kugou-A", "kugou-OLD")
        h.onPick("kugou-B", "kugou-A")
        assertFalse(h.shouldHold("kugou-OLD"), "上一次的交接已经作废")
        assertTrue(h.shouldHold("kugou-A"))
    }

    @Test
    fun `停止监听后交接清空`() {
        val h = PickHandover()
        h.onPick("kugou-NEW", "kugou-OLD")
        h.clear()
        assertFalse(h.shouldHold("kugou-OLD"))
    }
}
