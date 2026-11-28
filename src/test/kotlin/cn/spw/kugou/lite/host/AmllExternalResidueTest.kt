package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.ObjectName
import javax.management.openmbean.CompositeData
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// =====================================================================================
// 第 ⑥ 项：本地文件场景外部源残留（P2）。
//
// 缺陷链：播本地文件时（TrackWatcher.pollOnce 对非 kugou- 前缀直接跳过）没有任何
// 路径调 AmllExternalPlayback.clear()；同时 getSnapshot 的 updatedAtNanos 若每次
// 读取现取，AMLL 的 15s 过期判定（System.nanoTime() - updated !in 0..15s 即丢）
// 永不触发 → 外部模式永久卡死在上一首酷狗歌，AMLL 界面与宿主播放内容脱节。
//
// 修复（实现在③④⑥过程中分步落地，这里用契约测试整体锁定）：
// 1. updatedAtNanos 必须是「采样时打点」——停止采样（播本地文件）后快照时间戳
//    不再刷新，AMLL 15s 内自行判定过期；
// 2. TrackWatcher 检测到非 kugou 曲目时主动 clear()（此路径需要宿主环境，真机验证）；
// 3. clear 后快照 active=false、Lyrics=null（这部分在 AmllLyricsPropertyTest 已锁定）。
// =====================================================================================
class AmllExternalResidueTest {

    private val server = ManagementFactory.getPlatformMBeanServer()

    @BeforeTest
    fun setUp() {
        runCatching { AmllExternalPlayback.reset() }
        runCatching { AmllExternalPlayback.close() }
        runCatching { if (server.isRegistered(NAME)) server.unregisterMBean(NAME) }
    }

    @AfterTest
    fun tearDown() {
        runCatching { AmllExternalPlayback.reset() }
        runCatching { AmllExternalPlayback.close() }
        runCatching { if (server.isRegistered(NAME)) server.unregisterMBean(NAME) }
    }

    private fun snapshot(): CompositeData? =
        runCatching { server.getAttribute(NAME, "Snapshot") as? CompositeData }.getOrNull()

    @Test
    fun `updatedAtNanos 是采样打点而非读取现取`() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-R1", "t", "a", "al", 1000, 0, true)
        // 无 reportProgress 时 updatedAtNanos 兜底现取；一旦采样过，就固定为采样时刻。
        AmllExternalPlayback.reportProgress(1000, 1.0f)
        val s1 = snapshot()!!["updatedAtNanos"] as Long
        // 停止采样（模拟切去播本地文件）：多次读快照，updatedAtNanos 必须保持不变
        // ——这是 AMLL 15s 过期判定得以触发的前提。
        Thread.sleep(50)
        val s2 = snapshot()!!["updatedAtNanos"] as Long
        assertEquals(s1, s2, "停止采样后 updatedAtNanos 必须冻结（读取现取会让 AMLL 过期判定永不触发）")
        assertTrue(System.nanoTime() - s2 > 0, "时间戳必须是过去时刻")
    }

    @Test
    fun `clear 后外部源立即退出外部模式`() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-R2", "t", "a", "al", 1000, 0, true)
        AmllExternalPlayback.reportProgress(5000, 1.0f)
        assertTrue(snapshot()!!["active"] == true)
        // 模拟 TrackWatcher 检测到非 kugou 曲目时的清理路径
        AmllExternalPlayback.clear()
        val snap = snapshot()!!
        assertEquals(false, snap["active"], "clear 后 active 必须 false（AMLL 退回原生界面）")
        assertEquals(false, snap["playing"], "clear 后 playing 必须 false")
    }

    private companion object {
        val NAME: ObjectName =
            ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,provider=" + AmllExternalPlayback.PROVIDER)
    }
}
