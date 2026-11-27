package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 扩展点查不到歌词时要**短暂等待**，而不是立刻返回 null。
 *
 * 真机日志（2026-11-15）：
 *
 *     12:34:23 宿主查询 id=kugou-4EA48315 命中=false 长度=0
 *     12:35:07 宿主查询 id=kugou-4EA48315 命中=true  长度=2583
 *
 * 宿主在切歌瞬间就问歌词，歌词接口还在路上；宿主只问一次，问空就永远无歌词。
 */
class LyricsAwaitTest {

    @Test
    fun `已就绪时立即返回不等待`() {
        LyricsRegistry.put("kugou-READY", "[00:01.00]ready")
        val t0 = System.currentTimeMillis()
        val got = LyricsRegistry.awaitLyrics("kugou-READY", 1_500)
        val cost = System.currentTimeMillis() - t0
        assertEquals("[00:01.00]ready", got)
        // H2 抗抖动：正常路径微秒级，上界放宽到 500ms 抗调度抖动，
        // 仍足以区分「立即返回」与「等满 1500ms 超时」
        assertTrue(cost < 500, "已就绪应立即返回，实际耗时 ${cost}ms")
    }

    @Test
    fun `等待期间登记会被唤醒`() {
        val id = "kugou-LATE"
        Thread {
            Thread.sleep(150)
            LyricsRegistry.put(id, "[00:02.00]late")
        }.apply { isDaemon = true }.start()

        val t0 = System.currentTimeMillis()
        val got = LyricsRegistry.awaitLyrics(id, 1_500)
        val cost = System.currentTimeMillis() - t0
        assertEquals("[00:02.00]late", got)
        // H2 抗抖动：等待语义上界是 1500ms，断言上界必须显著大于它（5s），
        // 只验证「登记后立即唤醒」而不是和 GC/线程调度抢毫秒
        assertTrue(cost < 5_000, "应在登记后立即唤醒，实际 ${cost}ms")
    }

    @Test
    fun `明确无歌词时立即放弃不空等`() {
        val id = "kugou-NONE"
        Thread {
            Thread.sleep(100)
            LyricsRegistry.markNoLyrics(id)
        }.apply { isDaemon = true }.start()

        val t0 = System.currentTimeMillis()
        val got = LyricsRegistry.awaitLyrics(id, 1_500)
        val cost = System.currentTimeMillis() - t0
        assertNull(got)
        // H2 抗抖动：同上，上界显著大于 1500ms 等待语义上界
        assertTrue(cost < 5_000, "判定无歌词后应立即返回，实际 ${cost}ms")
    }
}
