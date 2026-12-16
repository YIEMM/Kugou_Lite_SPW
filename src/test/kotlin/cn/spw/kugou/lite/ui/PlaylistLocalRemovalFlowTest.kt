package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 「我的音乐」连续删除 / 失败重试时，本地剔除名单该留谁（2026-12-13，独立复查 PlaylistPage 删除流程）。
 *
 * ## 缺陷本体
 *
 * 以前「删除确认之后触发的那次重拉」只要拿到结果就把**整份**名单清空。名单里可能还有
 * 别的歌单的回读确认线程在跑（它们各自的重拉还没发出去）。于是：
 *
 * - 连续删除 A、B：A 的确认线程先结束 → 重拉 → 清空整份名单 → B 这时服务端读缓存还没更新，
 *   B 从界面上闪回来，直到 B 自己的确认线程结束才再次消失；
 * - A 的重拉失败 → 用户点「点击重试」拿到结果 → 同样清空整份名单，在跑的 B 被提前放出来。
 *
 * ## 规则
 *
 * 重拉拿到结果时只解除「回读确认已经结束」的那些；还在确认中的继续剔除，等它们自己的那次重拉。
 */
class PlaylistLocalRemovalFlowTest {

    @Test
    fun `连续删除：A 的确认线程触发的重拉拿到结果，还在确认中的 B 不解除`() {
        assertEquals(
            setOf("B"),
            locallyRemovedAfterReload(
                current = setOf("A", "B"),
                freshResultArrived = true,
                unhideOnFresh = true,
                awaitingVerify = setOf("B"),
            ),
        )
    }

    @Test
    fun `重拉失败后点重试拿到结果：还在确认中的歌单继续剔除`() {
        assertEquals(
            setOf("B"),
            locallyRemovedAfterReload(
                current = setOf("A", "B"),
                freshResultArrived = true,
                unhideOnFresh = true,
                awaitingVerify = setOf("B"),
            ),
        )
    }

    @Test
    fun `各自的确认都结束了：名单清空，以服务端为准`() {
        assertEquals(
            emptySet<String>(),
            locallyRemovedAfterReload(
                current = setOf("A", "B"),
                freshResultArrived = true,
                unhideOnFresh = true,
                awaitingVerify = emptySet(),
            ),
        )
    }

    @Test
    fun `确认全部结束但重拉还没拿到结果：保持剔除`() {
        assertEquals(
            setOf("A", "B"),
            locallyRemovedAfterReload(
                current = setOf("A", "B"),
                freshResultArrived = false,
                unhideOnFresh = true,
                awaitingVerify = emptySet(),
            ),
        )
    }

    @Test
    fun `不是删除之后的那次重拉：名单不动`() {
        assertEquals(
            setOf("A", "B"),
            locallyRemovedAfterReload(
                current = setOf("A", "B"),
                freshResultArrived = true,
                unhideOnFresh = false,
                awaitingVerify = setOf("B"),
            ),
        )
    }

    @Test
    fun `不在剔除名单里的确认中 id 不会被凭空加进来`() {
        assertEquals(
            emptySet<String>(),
            locallyRemovedAfterReload(
                current = setOf("A"),
                freshResultArrived = true,
                unhideOnFresh = true,
                awaitingVerify = setOf("X"),
            ),
        )
    }
}
