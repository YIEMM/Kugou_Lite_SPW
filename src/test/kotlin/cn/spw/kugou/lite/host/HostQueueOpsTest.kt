package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 宿主队列动作的反射接线（2026-12-12，交接文档三轮 F1 / X2）。
 *
 * 变长参数的反射调用很容易写错（要自己建数组），所以用方法形状与真宿主一致的假控制器
 * （[FakeHostController]）把 [HostQueueOps] 真正跑一遍。
 *
 * ## 宿主 1.20.0 的字节码事实（`javap` 核对）
 *
 * - `removeMediaItems(PiscesMediaItem...)`：增量删除，按 id 匹配；只有当前曲目本身被删掉时
 *   才会重载播放器，删后面的歌不碰正在播的；
 * - `seekTo(long)`：播放器就绪则立刻跳，没就绪先挂起、就绪后再跳。
 */
class HostQueueOpsTest {

    @Test
    fun `增量删除：按变长参数把要删的项交给 removeMediaItems`() {
        val ctrl = FakeHostController()
        val ops = HostQueueOps(ctrl)

        assertTrue(ops.canRemoveIncrementally)
        assertTrue(ops.remove(listOf("a", "b")))
        assertEquals(listOf("remove:a,b"), ctrl.calls)
    }

    @Test
    fun `没有 removeMediaItems 的旧宿主：如实报告没有，不抛`() {
        val ops = HostQueueOps(LegacyHostController())

        assertFalse(ops.canRemoveIncrementally)
        assertFalse(ops.remove(listOf("a")))
    }

    @Test
    fun `宿主的删除调用抛异常时返回失败，由调用方回退到整体重建`() {
        val ops = HostQueueOps(BrokenRemoveHostController())

        assertTrue(ops.canRemoveIncrementally, "方法是在的")
        assertFalse(ops.remove(listOf("a")))
    }

    @Test
    fun `seekTo 传的是长整型位置，play 无参`() {
        val ctrl = FakeHostController()
        val ops = HostQueueOps(ctrl)

        assertTrue(ops.canSeek)
        ops.seekTo(30_000L)
        ops.play()
        assertEquals(listOf("seek:30000", "play"), ctrl.calls)
    }

    @Test
    fun `没有 seekTo 的旧宿主：seekTo 是空操作，不抛`() {
        val ctrl = LegacyHostController()
        val ops = HostQueueOps(ctrl)

        assertFalse(ops.canSeek)
        ops.seekTo(30_000L)
        assertTrue(ctrl.calls.isEmpty())
    }

    @Test
    fun `整体重建传的是列表和起始下标`() {
        val ctrl = FakeHostController()
        val ops = HostQueueOps(ctrl)

        assertTrue(ops.setQueue(listOf("a", "b", "c"), startIndex = 1))
        assertEquals(listOf("set:3:1"), ctrl.calls)
    }
}
