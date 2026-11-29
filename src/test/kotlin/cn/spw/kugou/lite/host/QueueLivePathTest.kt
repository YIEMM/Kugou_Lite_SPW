package cn.spw.kugou.lite.host

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * G7 三件套②（TDD）：队列路径消费前校验文件存在性。
 *
 * 现场：lastQueuedPath 里登记着某曲的本地缓存路径，但文件已被 LRU 淘汰/手动删除。
 * 旧实现把死路径原样交给宿主 → 「未载入歌曲」；补流重试只覆盖「取流失败」，
 * 不覆盖「登记在、文件没了」。修复：消费点先过 [QueueIndexPolicy.isUsablePath]，
 * 死登记经 pathFor(liveUsable=false) 回落缓存路径/留空 —— 宿主加载失败后由
 * TrackWatcher 正路重取流（现场重新取流），而不是拿着失效路径无声。
 */
class QueueLivePathTest {

    @Test
    fun `登记在但文件被删 → 不可用`() {
        assertFalse(QueueIndexPolicy.isUsablePath("C:/cache/DEAD-128.mp3") { false })
    }

    @Test
    fun `文件在 → 可用`() {
        assertTrue(QueueIndexPolicy.isUsablePath("C:/cache/OK-128.mp3") { true })
    }

    @Test
    fun `http 直链不做文件系统校验`() {
        assertTrue(QueueIndexPolicy.isUsablePath("https://srv/x.mp3") { false })
        assertTrue(QueueIndexPolicy.isUsablePath("http://srv/x.mp3") { false })
    }

    @Test
    fun `空或空串路径不可用`() {
        assertFalse(QueueIndexPolicy.isUsablePath(null) { true })
        assertFalse(QueueIndexPolicy.isUsablePath("  ") { true })
    }

    @Test
    fun `死登记经 pathFor 回落缓存路径（现场重取流的前提）`() {
        val path = QueueIndexPolicy.pathFor(
            isCurrent = true,
            lastQueuedPath = "C:/cache/DEAD-128.mp3",
            cachedPath = "C:/cache/DEAD-320.mp3",
            liveUsable = QueueIndexPolicy.isUsablePath("C:/cache/DEAD-128.mp3") { false },
        )
        assertEquals("C:/cache/DEAD-320.mp3", path, "live 失效必须回落缓存，而不是把死路径交给宿主")
    }

    @Test
    fun `死登记且无缓存 → 留空由 TrackWatcher 正路重取流`() {
        val path = QueueIndexPolicy.pathFor(
            isCurrent = true,
            lastQueuedPath = "gone.mp3",
            cachedPath = null,
            liveUsable = false,
        )
        assertEquals("", path, "留空 = 宿主加载失败 = TrackWatcher 补流重试路径接管")
    }

    @Test
    fun `默认 liveUsable=true 保持旧语义（既有 QueueIndexPolicyTest 兼容）`() {
        assertEquals("live.mp3", QueueIndexPolicy.pathFor(isCurrent = true, lastQueuedPath = "live.mp3", cachedPath = "c.mp3"))
    }
}
