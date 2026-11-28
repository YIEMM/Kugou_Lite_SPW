package cn.spw.kugou.lite.host

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// =====================================================================================
// A-4（审查 agent-24）：AMLL 停用（R23 开关关）时 feedBridge 不得走桥——
// 旧路径 offer 会把桥 worker 拉起来空转（Snapshot 没推→AMLL 拒→rejected），
// 歌词被静默吞掉。停用时跳过投喂是正确行为；宿主直投链路（R5 精确匹配）
// 不受影响。
// =====================================================================================
class FeedBridgeDisabledTest {

    @BeforeTest
    fun setUp() {
        AmllExternalPlayback.reset()
        AmllBridge.close()
    }

    @AfterTest
    fun tearDown() {
        AmllExternalPlayback.reset()
        AmllBridge.close()
    }

    @Test
    fun `停用态 put 后桥保持空转`() {
        // 前提：走真实 R23 路径关掉开关（setEnabled(false) 即用户关「AMLL适配」）
        AmllExternalPlayback.setEnabled(false)
        assertFalse(AmllExternalPlayback.isEnabledForTest, "前提：R23 开关已关")
        LyricsRegistry.putMeta(
            trackId = "kugou-A4", title = "停用曲", artist = "测试",
            album = "专辑", durationMs = 60_000, coverUrl = null)
        LyricsRegistry.put("kugou-A4", "[1000,2000]行")
        // 停用态：不建立 selection（桥空转、无 worker）
        assertEquals(null, AmllBridge.currentSelectionForTest(), "停用态不得登记桥 selection")
    }

    @Test
    fun `启用态 put 正常登记`() {
        AmllExternalPlayback.setEnabled(true)
        assertTrue(AmllExternalPlayback.isEnabledForTest, "前提：R23 开关已开")
        LyricsRegistry.putMeta(
            trackId = "kugou-A4B", title = "启用曲", artist = "测试",
            album = "专辑", durationMs = 60_000, coverUrl = null)
        // 门禁前提：put 只对「当前曲目」投喂（N22 防预取串歌），先标当前
        LyricsRegistry.markCurrent("kugou-A4B")
        LyricsRegistry.put("kugou-A4B", "[1000,2000]行")
        // 投喂走 deferred.execute 异步分支（R-4 轮询等待），断言须轮询等它落地
        var picked: Pair<String, Long>? = null
        repeat(40) {
            picked = AmllBridge.currentSelectionForTest()
            if (picked != null) return@repeat
            Thread.sleep(50)
        }
        assertEquals("kugou-A4B", picked?.first, "启用态照常登记")
    }
}
