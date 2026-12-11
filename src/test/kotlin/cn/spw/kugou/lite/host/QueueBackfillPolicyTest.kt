package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 队列地址回填（用户 2026-12-05 真机：「切歌不管有没有缓存，都会显示未载入歌曲，
 * 只有最开始点的那首和后面两首不会」）。
 *
 * ## 根因
 *
 * 建队列时只有已缓存的歌有真实地址，其余是空壳，之后靠两条路补：
 * 队列补齐线程只补 3 首（`QUEUE_FILL_AHEAD`）并回填地址；预载线程往后下十几首，
 * **却从不回填地址**。于是第 4 首之后，不管缓存里有没有文件，在宿主队列里永远是空壳 ——
 * 切过去宿主拿到空地址、提示「未载入歌曲」，要等切歌监听发现「其实有缓存」再重建音源。
 *
 * ## 做法
 *
 * 预载一批结束后，把「登记地址是空、但缓存里已经有文件」的歌的地址一次性写回队列。
 */
class QueueBackfillPolicyTest {

    private fun song(hash: String) = Song(
        fileName = "s - $hash", title = hash, singer = "s", hash = hash,
        durationSec = 200, imageUrl = null, fileSize = 0L, payType = 0, albumName = null,
    )

    private val a = song("A")
    private val b = song("B")
    private val c = song("C")
    private val d = song("D")

    @Test
    fun `登记地址为空且已有缓存的歌曲要回填`() {
        val picked = QueueBackfillPolicy.select(
            songs = listOf(a),
            currentTrackId = null,
            registeredPath = { null },
            cachedPath = { "C:/cache/A.flac" },
        )
        assertEquals(listOf(a to "C:/cache/A.flac"), picked)
    }

    @Test
    fun `登记地址已有的不重复回填`() {
        val picked = QueueBackfillPolicy.select(
            songs = listOf(a),
            currentTrackId = null,
            registeredPath = { "C:/cache/A.flac" },
            cachedPath = { "C:/cache/A.flac" },
        )
        assertEquals(emptyList(), picked)
    }

    @Test
    fun `还没有缓存的不回填`() {
        val picked = QueueBackfillPolicy.select(
            songs = listOf(a),
            currentTrackId = null,
            registeredPath = { "" },
            cachedPath = { null },
        )
        assertEquals(emptyList(), picked)
    }

    @Test
    fun `当前正在播的那首绝不动`() {
        // 更新当前项会打断正在播放的音频（fillQueuePathsAsync 的同一约束）
        val picked = QueueBackfillPolicy.select(
            songs = listOf(a, b),
            currentTrackId = "kugou-A",
            registeredPath = { "" },
            cachedPath = { "C:/cache/${it.hash}.flac" },
        )
        assertEquals(listOf(b to "C:/cache/B.flac"), picked)
    }

    @Test
    fun `只挑出该回填的并保持队列顺序`() {
        val registered = mapOf("kugou-A" to "", "kugou-B" to "http://x/B", "kugou-C" to "", "kugou-D" to "")
        val cached = mapOf("kugou-A" to "C:/cache/A.flac", "kugou-B" to "C:/cache/B.flac", "kugou-C" to "C:/cache/C.flac")
        val picked = QueueBackfillPolicy.select(
            songs = listOf(d, c, b, a),
            currentTrackId = null,
            registeredPath = { registered["kugou-${it.hash}"] },
            cachedPath = { cached["kugou-${it.hash}"] },
        )
        assertEquals(listOf(c to "C:/cache/C.flac", a to "C:/cache/A.flac"), picked)
    }
}
