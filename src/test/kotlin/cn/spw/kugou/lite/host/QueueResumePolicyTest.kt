package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 不得不重建宿主队列时，怎么把当前曲目恢复原样（2026-12-12，交接文档三轮 X2 / F1）。
 *
 * ## 为什么要恢复
 *
 * 宿主处理 `setPlaybackQueue` 时固定重载当前曲目：位置回到 0、播放状态被清。
 * 以前 `removeFromQueue` 重建之后只调了 `prepare()` —— 而宿主的 `prepare()` 在播放器层
 * 就是 `seek(0)`，不会起播。于是刚点的歌被按停在 0 秒（真机日志：`isPlaying=false position=8ms`
 * 一停 6–25 秒，直到用户重新点一次）。
 *
 * ## 规则
 *
 * - 位置已经播过一小段（≥ [QueueResumePolicy.MIN_SEEK_MS]）才值得补 seek；刚起播的不补；
 * - 原来在播就补 play，原来暂停的不补；宿主报不出播放状态时按「在播」处理（宁多播不哑）；
 * - 重建之后过一会儿复查：位置还明显落在目标前面，说明 seek 没生效，再补一次。
 *   宿主的挂起 seek 可能因为曲目实例换了而被丢弃，不能只发一次就不管。
 */
class QueueResumePolicyTest {

    @Test
    fun `现场：当前曲目读不到就没有可恢复的`() {
        assertNull(QueueResumePolicy.scene(trackId = "", positionMs = 30_000L, hostPlaying = true))
        assertNull(QueueResumePolicy.scene(trackId = null, positionMs = 30_000L, hostPlaying = true))
        assertEquals(
            QueueResumePolicy.Scene("kugou-A", 30_000L, wasPlaying = true),
            QueueResumePolicy.scene("kugou-A", 30_000L, hostPlaying = true),
        )
    }

    @Test
    fun `读不到位置按 0 算，读不到播放状态按在播算`() {
        val s = QueueResumePolicy.scene("kugou-A", positionMs = null, hostPlaying = null)!!
        assertEquals(0L, s.positionMs)
        assertTrue(s.wasPlaying)
    }

    @Test
    fun `刚起播的曲目重建后不用补 seek`() {
        assertFalse(QueueResumePolicy.shouldSeek(QueueResumePolicy.Scene("kugou-A", 0L, true)))
        assertFalse(QueueResumePolicy.shouldSeek(QueueResumePolicy.Scene("kugou-A", QueueResumePolicy.MIN_SEEK_MS - 1, true)))
        assertTrue(QueueResumePolicy.shouldSeek(QueueResumePolicy.Scene("kugou-A", QueueResumePolicy.MIN_SEEK_MS, true)))
        assertTrue(QueueResumePolicy.shouldSeek(QueueResumePolicy.Scene("kugou-A", 320_163L, true)))
    }

    @Test
    fun `原来在播就补 play，原来暂停就不补`() {
        val playing = QueueResumePolicy.Scene("kugou-A", 30_000L, wasPlaying = true)
        val paused = QueueResumePolicy.Scene("kugou-A", 30_000L, wasPlaying = false)
        assertTrue(QueueResumePolicy.shouldPlay(playing, hostPlaying = false))
        assertFalse(QueueResumePolicy.shouldPlay(playing, hostPlaying = true))
        assertFalse(QueueResumePolicy.shouldPlay(paused, hostPlaying = false))
        assertFalse(QueueResumePolicy.shouldPlay(paused, hostPlaying = null))
    }

    @Test
    fun `宿主报不出播放状态时按在播处理`() {
        val playing = QueueResumePolicy.Scene("kugou-A", 30_000L, wasPlaying = true)
        assertTrue(QueueResumePolicy.shouldPlay(playing, hostPlaying = null))
    }

    @Test
    fun `复查时补 play 要有证据：位置还落在目标前面`() {
        val scene = QueueResumePolicy.Scene("kugou-A", 13_485L, wasPlaying = true)
        assertTrue(QueueResumePolicy.shouldReplay(scene, observedMs = 127L, hostPlaying = false, firstRecheck = true))
        assertTrue(QueueResumePolicy.shouldReplay(scene, observedMs = 8_251L, hostPlaying = false, firstRecheck = false))
        // 位置没回去、但已经在播了：只需要补 seek，不重复 play
        assertFalse(QueueResumePolicy.shouldReplay(scene, observedMs = 127L, hostPlaying = true, firstRecheck = true))
    }

    @Test
    fun `位置已经到位却没在播：不补 play（分不清是不是用户自己按了暂停）`() {
        val scene = QueueResumePolicy.Scene("kugou-A", 30_000L, wasPlaying = true)
        assertFalse(QueueResumePolicy.shouldReplay(scene, observedMs = 30_200L, hostPlaying = false, firstRecheck = true))
        assertFalse(QueueResumePolicy.shouldReplay(scene, observedMs = 45_000L, hostPlaying = false, firstRecheck = false))
        // 读不到位置：同样没有证据
        assertFalse(QueueResumePolicy.shouldReplay(scene, observedMs = null, hostPlaying = false, firstRecheck = true))
    }

    @Test
    fun `刚起播的那一场没有位置可对：只在第一次复查补一次 play`() {
        val scene = QueueResumePolicy.Scene("kugou-A", 500L, wasPlaying = true)
        assertTrue(QueueResumePolicy.shouldReplay(scene, observedMs = 620L, hostPlaying = false, firstRecheck = true))
        assertFalse(QueueResumePolicy.shouldReplay(scene, observedMs = 620L, hostPlaying = false, firstRecheck = false))
        // 宿主报不出播放状态也算没在播（宁多播不哑）
        assertTrue(QueueResumePolicy.shouldReplay(scene, observedMs = null, hostPlaying = null, firstRecheck = true))
    }

    @Test
    fun `原来暂停的、或者宿主已在播的：复查时都不补 play`() {
        val paused = QueueResumePolicy.Scene("kugou-A", 30_000L, wasPlaying = false)
        val playing = QueueResumePolicy.Scene("kugou-A", 30_000L, wasPlaying = true)
        assertFalse(QueueResumePolicy.shouldReplay(paused, observedMs = 127L, hostPlaying = false, firstRecheck = true))
        assertFalse(QueueResumePolicy.shouldReplay(playing, observedMs = 127L, hostPlaying = true, firstRecheck = true))
    }

    @Test
    fun `复查时位置已经到了目标附近：seek 生效了，不用再补`() {
        // 位置采样最多滞后一个轮询周期多一点，这点误差在容差里
        val scene = QueueResumePolicy.Scene("kugou-A", 30_000L, wasPlaying = true)
        assertFalse(QueueResumePolicy.needsReseek(scene, observedMs = 30_400L))
        assertFalse(QueueResumePolicy.needsReseek(scene, observedMs = 29_000L))
        assertFalse(
            QueueResumePolicy.needsReseek(scene, observedMs = 30_000L - QueueResumePolicy.RESEEK_TOLERANCE_MS),
            "正好落在容差边界上不算",
        )
    }

    @Test
    fun `复查时位置还落在目标前面很远：seek 没生效，再补一次`() {
        val scene = QueueResumePolicy.Scene("kugou-A", 13_485L, wasPlaying = true)
        assertTrue(QueueResumePolicy.needsReseek(scene, observedMs = 127L))
        assertTrue(QueueResumePolicy.needsReseek(scene, observedMs = 8_251L))
    }

    @Test
    fun `已经切到别的歌、或者读不到位置时不补`() {
        val scene = QueueResumePolicy.Scene("kugou-A", 13_485L, wasPlaying = true)
        assertFalse(QueueResumePolicy.needsReseek(scene, observedMs = null))
    }

    @Test
    fun `本来就不用补 seek 的，复查时也不补`() {
        assertFalse(QueueResumePolicy.needsReseek(QueueResumePolicy.Scene("kugou-A", 0L, true), observedMs = 0L))
        assertFalse(QueueResumePolicy.needsReseek(QueueResumePolicy.Scene("kugou-A", 800L, true), observedMs = 100L))
    }
}
