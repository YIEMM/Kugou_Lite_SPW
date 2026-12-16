package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 剔除不可播曲目、重建宿主队列时「每一项用什么地址」的回归测试（TDD，2026-12-12）。
 *
 * ## 缺陷本体
 *
 * `PlaybackBridge.removeFromQueue` 建项时写的是 `cachedLocalPath(s) ?: ""` ——
 * **每一首都只用本地缓存路径**，不看这一项是不是正在播的那首。而流式播放的曲目
 * 没有本地缓存（取流成功但下载失败、或文件已被淘汰），于是重建之后当前项的
 * path 变成空串，宿主拿不到音频地址：正在播的歌当场断掉。
 *
 * 这与 `QueueIndexPolicy` 里记过的「追加时当前曲目 path 恒为空」是同一个病根，
 * 只是出在「剔除不可播曲目」这条路上 —— `appendToQueue` 当时修了，这里漏了。
 *
 * 触发条件：后台补齐时发现邻位有取不到地址的歌（dead 非空），同时当前曲目
 * 没有本地缓存。
 *
 * ## 规则
 *
 * 与 [QueueIndexPolicy.pathFor] 一致：当前曲目优先用宿主正在用的地址
 * （上次入队时登记的），本地文件已被淘汰则回退缓存路径；其余曲目只用缓存路径，
 * 没缓存留空由后台补。
 */
class PlaybackBridgeQueueRebuildTest {

    private fun song(hash: String, title: String = "歌 $hash") = Song(
        fileName = title,
        title = title,
        singer = "歌手",
        hash = hash,
        durationSec = 180,
        imageUrl = null,
        fileSize = 0,
        payType = 0,
        albumName = null,
    )

    private val a = song("A")
    private val b = song("B")
    private val c = song("C")

    private fun plan(
        remaining: List<Song>,
        currentTrackId: String?,
        live: Map<String, String> = emptyMap(),
        cached: Map<String, String> = emptyMap(),
        existing: Set<String>? = null,
    ) = PlaybackBridge.planQueueRebuild(
        remaining = remaining,
        currentTrackId = currentTrackId,
        idOf = { "kugou-${it.hash}" },
        livePathOf = { live[it] },
        cachedPathOf = { cached[it.hash] },
        fileExists = { p -> existing?.contains(p) ?: true },
    )

    @Test
    fun `当前曲目在流式播放且没有本地缓存时保留宿主正在用的直链`() {
        val p = plan(
            remaining = listOf(a, b),
            currentTrackId = "kugou-A",
            live = mapOf("kugou-A" to "https://cdn.example/a.mp3"),
        )
        assertEquals(listOf("https://cdn.example/a.mp3", ""), p.paths)
        assertEquals(0, p.startIndex)
    }

    @Test
    fun `当前曲目的登记地址是本地文件且文件还在时原样保留`() {
        val p = plan(
            remaining = listOf(a, b),
            currentTrackId = "kugou-A",
            live = mapOf("kugou-A" to """D:\cache\a-128.mp3"""),
            cached = mapOf("A" to """D:\cache\a-128.mp3"""),
            existing = setOf("""D:\cache\a-128.mp3"""),
        )
        assertEquals(listOf("""D:\cache\a-128.mp3""", ""), p.paths)
    }

    @Test
    fun `当前曲目登记的本地文件已被淘汰时回退到现在的缓存路径`() {
        val p = plan(
            remaining = listOf(a),
            currentTrackId = "kugou-A",
            live = mapOf("kugou-A" to """D:\cache\a-128.mp3"""),
            cached = mapOf("A" to """E:\moved\a-128.mp3"""),
            existing = setOf("""E:\moved\a-128.mp3"""),
        )
        assertEquals(listOf("""E:\moved\a-128.mp3"""), p.paths)
    }

    @Test
    fun `当前曲目的登记地址失效且没有缓存时留空交给正路重取流`() {
        val p = plan(
            remaining = listOf(a, b),
            currentTrackId = "kugou-A",
            live = mapOf("kugou-A" to """D:\cache\a-128.mp3"""),
            existing = emptySet(),
        )
        assertEquals(listOf("", ""), p.paths)
    }

    @Test
    fun `其余曲目只用缓存路径，没有缓存的留空`() {
        val p = plan(
            remaining = listOf(a, b, c),
            currentTrackId = "kugou-A",
            live = mapOf(
                "kugou-A" to "https://cdn.example/a.mp3",
                // B 以前入队时登记过直链，但它现在不是当前曲目：不用，留给后台重新补
                "kugou-B" to "https://cdn.example/b-old.mp3",
            ),
            cached = mapOf("C" to """D:\cache\c-128.mp3"""),
        )
        assertEquals(listOf("https://cdn.example/a.mp3", "", """D:\cache\c-128.mp3"""), p.paths)
    }

    @Test
    fun `起始下标是当前曲目在剩余列表里的位置`() {
        val p = plan(
            remaining = listOf(a, b, c),
            currentTrackId = "kugou-C",
            live = mapOf("kugou-C" to "https://cdn.example/c.mp3"),
        )
        assertEquals(2, p.startIndex)
    }

    @Test
    fun `当前曲目不在剩余列表里或读不到时起始下标落到队首`() {
        assertEquals(0, plan(listOf(a, b), currentTrackId = "kugou-Z").startIndex)
        assertEquals(0, plan(listOf(a, b), currentTrackId = null).startIndex)
        assertEquals(0, plan(listOf(a, b), currentTrackId = "").startIndex)
    }

    @Test
    fun `顺序与数量保持不变`() {
        val remaining = listOf(c, a, b)
        val p = plan(remaining, currentTrackId = "kugou-A", live = mapOf("kugou-A" to "https://cdn.example/a.mp3"))
        assertEquals(3, p.paths.size)
        assertEquals(1, p.startIndex)
        assertEquals("https://cdn.example/a.mp3", p.paths[1])
    }
}
