package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 后台补齐队列时哪些项还要取流（TDD，2026-12-12，交接文档 HANDOFF-bugfix §3.6）。
 *
 * ## 缺陷本体
 *
 * `PlaybackBridge.fillQueuePathsAsync` 只跳过「本地有缓存」的项。续拉队列每次都会对
 * 当前曲附近最多 3 首再走一遍补齐：没有缓存、但队列项本来就有可用地址的，照样再取
 * 一次流、再取一次歌词。接管宿主恢复的队列之后更容易撞上 —— 恢复的队列项登记的
 * 都是本地文件，按旧判定它们每续拉一次就要重新取流。
 */
class QueueFillNeedsTest {

    private val local = """D:\cache\a.mp3"""

    /** 只有 local 这个文件在。 */
    private val exists: (String) -> Boolean = { it == local }

    @Test
    fun `什么都没登记的要补`() {
        assertTrue(QueueIndexPolicy.needsFill(registeredPath = null, cachedPath = null, fileExists = exists))
        assertTrue(QueueIndexPolicy.needsFill(registeredPath = "", cachedPath = null, fileExists = exists))
        assertTrue(QueueIndexPolicy.needsFill(registeredPath = "   ", cachedPath = null, fileExists = exists))
    }

    @Test
    fun `本地有缓存的不补`() {
        assertFalse(QueueIndexPolicy.needsFill(registeredPath = null, cachedPath = local, fileExists = exists))
        // 缓存与登记的地址对不上（文件被淘汰后又下了别的音质）：以缓存为准，也不用补
        assertFalse(QueueIndexPolicy.needsFill(registeredPath = """D:\cache\gone.mp3""", cachedPath = local, fileExists = exists))
    }

    @Test
    fun `登记的本地文件还在时不补`() {
        // 接管恢复的队列：每一项登记的都是本地文件，没理由再取一次流
        assertFalse(QueueIndexPolicy.needsFill(registeredPath = local, cachedPath = null, fileExists = exists))
        assertFalse(QueueIndexPolicy.needsFill(registeredPath = "  $local  ", cachedPath = null, fileExists = exists))
    }

    @Test
    fun `登记的本地文件已经不在时要补`() {
        // LRU 淘汰、旧缓存改名之后队列里记的还是老路径
        assertTrue(
            QueueIndexPolicy.needsFill(
                registeredPath = """D:\cache\gone.mp3""",
                cachedPath = null,
                fileExists = exists,
            ),
        )
    }

    @Test
    fun `登记的是直链时照旧补`() {
        // 直链有时效，换成缓存文件才稳妥；这条以前就会补，不能因为这次改动反而不补了
        assertTrue(
            QueueIndexPolicy.needsFill(
                registeredPath = "https://cdn.example/a.mp3",
                cachedPath = null,
                fileExists = exists,
            ),
        )
        assertTrue(
            QueueIndexPolicy.needsFill(
                registeredPath = "HTTP://cdn.example/a.mp3",
                cachedPath = null,
                fileExists = exists,
            ),
        )
    }
}
