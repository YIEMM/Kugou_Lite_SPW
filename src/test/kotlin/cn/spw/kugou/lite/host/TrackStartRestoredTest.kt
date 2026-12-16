package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 「恢复的队列 / 失效地址」相关的启动判定补充（TDD，2026-12-12）。
 *
 * 1. [TrackStartPolicy.plan] 的 `startPlayback`：补地址时**不起播**。
 * 2. [switchPathIsUsable]：切歌那一刻登记的本地地址，文件已经不在了，就不能算有效。
 */
class TrackStartRestoredTest {

    @Test
    fun `默认仍然是重建并播放，原有语义不变`() {
        val plan = TrackStartPolicy.plan(TrackStartPolicy.Action.RebindAndPlay)
        assertTrue(plan.rebuildSource)
        assertTrue(plan.prepare)
        assertTrue(plan.play)
    }

    @Test
    fun `不自动起播时仍然重建音源并 prepare，只是不 play`() {
        // 接管恢复的队列：当前曲目是空占位，补上地址后要等用户自己点播放。
        // prepare 必须有：没有它宿主不会加载这个文件，用户点播放时要现加载。
        val plan = TrackStartPolicy.plan(TrackStartPolicy.Action.RebindAndPlay, startPlayback = false)
        assertTrue(plan.rebuildSource)
        assertTrue(plan.prepare)
        assertFalse(plan.play)
    }

    @Test
    fun `只补 play 的动作在不起播时什么都不做`() {
        // 地址本来就有效：宿主已经加载好了，没有「换源」这回事。
        // 唯一能做的只是 play —— 不许起播，那就一步都不要动。
        val plan = TrackStartPolicy.plan(TrackStartPolicy.Action.PlayOnly, startPlayback = false)
        assertFalse(plan.rebuildSource)
        assertFalse(plan.prepare)
        assertFalse(plan.play)
    }

    @Test
    fun `什么都不做的动作仍然什么都不做`() {
        assertFalse(TrackStartPolicy.plan(TrackStartPolicy.Action.None, startPlayback = false).rebuildSource)
    }

    private val exists: (String) -> Boolean = { it == """D:\cache\a.mp3""" }

    @Test
    fun `本地文件还在的地址有效`() {
        assertTrue(switchPathIsUsable("""D:\cache\a.mp3""", exists))
    }

    @Test
    fun `本地文件已经不在的地址无效`() {
        // 旧缓存被改名、或被淘汰之后，宿主队列里记的还是旧路径：
        // 只补 play 的话宿主去加载一个不存在的文件，整首静音
        assertFalse(switchPathIsUsable("""D:\cache\gone.mp3""", exists))
    }

    @Test
    fun `空地址无效`() {
        assertFalse(switchPathIsUsable("", exists))
        assertFalse(switchPathIsUsable("  ", exists))
    }

    @Test
    fun `直链地址本地校验不了，沿用原来的按有效处理`() {
        assertTrue(switchPathIsUsable("https://cdn.example/a.mp3", exists))
        assertTrue(switchPathIsUsable("HTTP://cdn.example/a.mp3", exists))
    }
}
