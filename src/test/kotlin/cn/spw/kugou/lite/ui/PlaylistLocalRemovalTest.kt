package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 「我的歌单」的本地剔除名单什么时候解除（2026-12-12，交接文档三轮 N4）。
 *
 * ## 缺陷本体
 *
 * 删除成功后先把这一项从界面上拿掉（服务端读缓存有延迟，马上重拉会把它又拉回来）。但这份名单
 * 以前**从不清空**：删除其实没在服务端生效（或回读确认超时）时，这个歌单在本次打开期间
 * 再也不会出现 —— 用户以为删掉了，重开页面它又回来了，想再删一次都找不到。
 *
 * ## 规则
 *
 * 删除确认之后触发的那次重拉拿到结果了，就以服务端为准：名单清空。
 * 结果还没到之前保持剔除（刚删的歌不会闪回来）；别的时候拿到的结果不动名单。
 */
class PlaylistLocalRemovalTest {

    @Test
    fun `删除确认后触发的重拉拿到新结果：剔除名单清空，以服务端为准`() {
        assertEquals(
            emptySet<String>(),
            locallyRemovedAfterReload(current = setOf("123"), freshResultArrived = true, unhideOnFresh = true),
        )
    }

    @Test
    fun `结果还没到：保持剔除，刚删的歌不会闪回来`() {
        assertEquals(
            setOf("123"),
            locallyRemovedAfterReload(current = setOf("123"), freshResultArrived = false, unhideOnFresh = true),
        )
    }

    @Test
    fun `不是删除之后的那次重拉拿到结果：名单不动`() {
        assertEquals(
            setOf("123"),
            locallyRemovedAfterReload(current = setOf("123"), freshResultArrived = true, unhideOnFresh = false),
        )
    }
}
