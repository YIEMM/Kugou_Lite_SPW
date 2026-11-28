package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Playability
import cn.spw.kugou.lite.sidecar.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * G18 队列拼贴墙：数据模型与下标映射的纯函数测试（QueueIndexPolicyTest 风格）。
 *
 * 规格第 7 条要求「重排/移除/插入的下标映射与当前曲跟踪纯函数先行」。
 * 模型移植自 Folia latticeModel.ts 的 buildLatticeTiles：
 * 每曲一张瓷砖，section 按 playhead 打标，序号角标 1-based。
 */
class QueueWallModelTest {

    /** 造一首歌：hash 即身份（trackIdOf → kugou-<hash>）。 */
    private fun song(hash: String, title: String = "歌-$hash", singer: String = "歌手", image: String? = null) =
        Song(
            fileName = "$singer - $title",
            title = title,
            singer = singer,
            hash = hash,
            durationSec = 200,
            imageUrl = image,
            fileSize = 0L,
            payType = 0,
            albumName = null,
        )

    // ------------------------------------------------ 段落打标（latticeModel.ts 的 section）

    @Test
    fun `当前曲之前是已播之后是待播`() {
        val tiles = buildQueueWallTiles(listOf(song("a"), song("b"), song("c"), song("d")), "kugou-c")
        assertEquals(
            listOf(
                QueueWallSection.Played,
                QueueWallSection.Played,
                QueueWallSection.Now,
                QueueWallSection.Upcoming,
            ),
            tiles.map { it.section },
        )
    }

    @Test
    fun `当前曲是第一首时没有已播段`() {
        val tiles = buildQueueWallTiles(listOf(song("a"), song("b")), "kugou-a")
        assertEquals(listOf(QueueWallSection.Now, QueueWallSection.Upcoming), tiles.map { it.section })
    }

    @Test
    fun `当前曲不在队列时全部按待播`() {
        val tiles = buildQueueWallTiles(listOf(song("a"), song("b")), "kugou-z")
        assertTrue(tiles.all { it.section == QueueWallSection.Upcoming }, "当前曲不在队列 → 没有 Now 段")
        assertTrue(tiles.none { it.isCurrent })
    }

    @Test
    fun `当前曲目id为空时不打当前段`() {
        val tiles = buildQueueWallTiles(listOf(song("a")), "")
        assertTrue(tiles.all { it.section == QueueWallSection.Upcoming })
    }

    @Test
    fun `空队列返回空瓷砖表`() {
        assertEquals(emptyList(), buildQueueWallTiles(emptyList(), "kugou-a"))
    }

    // ------------------------------------------------ 序号角标（1-based）

    @Test
    fun `序号角标是1位补零的队列位置`() {
        val tiles = buildQueueWallTiles((1..12).map { song("h$it") }, "kugou-none")
        assertEquals("01", tiles[0].badgeText)
        assertEquals("09", tiles[8].badgeText)
        assertEquals("12", tiles[11].badgeText)
    }

    @Test
    fun `当前曲角标带正在播放前缀`() {
        val tiles = buildQueueWallTiles(listOf(song("a"), song("b")), "kugou-b")
        // Folia 源码 padStart(2) 对所有角标统一补零（含当前曲），实现照搬
        assertEquals("正在播放 · 02", tiles[1].badgeText)
        assertEquals("01", tiles[0].badgeText)
    }

    // ------------------------------------------------ 当前曲跟踪（按 trackId 精确匹配）

    @Test
    fun `hash为空时身份回退albumAudioId`() {
        val s = Song(
            fileName = "f", title = "t", singer = "s", hash = "", durationSec = 1,
            imageUrl = null, fileSize = 0, payType = 0, albumName = null, albumAudioId = "99001",
        )
        val tiles = buildQueueWallTiles(listOf(s), "kugou-99001")
        assertEquals(QueueWallSection.Now, tiles[0].section)
    }

    @Test
    fun `队列里重复出现的同一首歌只有第一处标当前`() {
        // Folia 的 queueIndexOf 返回单个下标（playbackNeighbors.ts first-match），
        // 重复条目只有第一处是 Now；其余按位置正常打段（index>0 → Upcoming）。
        // 我们的追加入口有去重，手动重复只是防御路径：不崩溃、不误标他人。
        val tiles = buildQueueWallTiles(listOf(song("a"), song("b"), song("a")), "kugou-a")
        assertEquals(QueueWallSection.Now, tiles[0].section)
        assertEquals(QueueWallSection.Upcoming, tiles[1].section)
        assertEquals(QueueWallSection.Upcoming, tiles[2].section)
    }

    // ------------------------------------------------ 文案与封面

    @Test
    fun `歌手为空时回退专辑名再回退未知歌手`() {
        val noSinger = Song(
            fileName = "f", title = "t", singer = "", hash = "h1", durationSec = 1,
            imageUrl = null, fileSize = 0, payType = 0, albumName = "专辑A",
        )
        val noSingerNoAlbum = noSinger.copy(albumName = null)
        assertEquals("专辑A", buildQueueWallTiles(listOf(noSinger), "")[0].artist)
        assertEquals("未知歌手", buildQueueWallTiles(listOf(noSingerNoAlbum), "")[0].artist)
    }

    @Test
    fun `标题为空时回退完整文件名`() {
        val blank = Song(
            fileName = "周杰伦 - 夜曲", title = "", singer = "周杰伦", hash = "h1", durationSec = 1,
            imageUrl = null, fileSize = 0, payType = 0, albumName = null,
        )
        assertEquals("周杰伦 - 夜曲", buildQueueWallTiles(listOf(blank), "")[0].title)
    }

    @Test
    fun `封面按当前曲放大档取图`() {
        val tiles = buildQueueWallTiles(
            listOf(song("a", image = "http://img/{size}/x.jpg"), song("b", image = "http://img/{size}/y.jpg")),
            "kugou-a",
        )
        // 当前曲 2x2 放大 → 要更高分辨率（480）；普通瓷砖 240。
        assertTrue(tiles[0].coverUrl!!.contains("/480/"), "当前曲封面用 480 档：${tiles[0].coverUrl}")
        assertTrue(tiles[1].coverUrl!!.contains("/240/"), "普通瓷砖封面用 240 档：${tiles[1].coverUrl}")
    }

    @Test
    fun `无封面时coverUrl为null由UI首字占位`() {
        val tiles = buildQueueWallTiles(listOf(song("a")), "")
        assertEquals(null, tiles[0].coverUrl)
    }

    // ------------------------------------------------ 网格映射

    @Test
    fun `列数按96dp一档自适应且落在4到8`() {
        assertEquals(4, queueWallColumns(400f))
        assertEquals(6, queueWallColumns(660f))
        assertEquals(8, queueWallColumns(1000f))
        assertEquals(8, queueWallColumns(5000f))
        // 非法/极窄宽度兜底到下限，不会算出 0 列
        assertEquals(4, queueWallColumns(0f))
        assertEquals(4, queueWallColumns(-10f))
    }

    @Test
    fun `当前曲跨2x2其余单格`() {
        assertEquals(1, queueWallGridSpan(isCurrent = false, columns = 6))
        assertEquals(2, queueWallGridSpan(isCurrent = true, columns = 6))
        // 防御：列数不足 2 时不允许跨格（LazyVerticalGrid 跨格超出总列数会直接抛异常）
        assertEquals(1, queueWallGridSpan(isCurrent = true, columns = 1))
    }

    // ------------------------------------------------ 插入下一首的下标

    @Test
    fun `插入下一首落在当前曲之后`() {
        assertEquals(2, insertNextIndex(listOf("kugou-a", "kugou-b", "kugou-c"), "kugou-b"))
        assertEquals(1, insertNextIndex(listOf("kugou-a", "kugou-b"), "kugou-a"))
    }

    @Test
    fun `当前曲是最后一首时插到队尾`() {
        assertEquals(3, insertNextIndex(listOf("a", "b", "c"), "c"))
    }

    @Test
    fun `没有正在播放时退化为追加到队尾`() {
        assertEquals(3, insertNextIndex(listOf("a", "b", "c"), ""))
        assertEquals(3, insertNextIndex(listOf("a", "b", "c"), "kugou-none"))
    }

    @Test
    fun `空队列插入位置为0`() {
        assertEquals(0, insertNextIndex(emptyList(), ""))
    }
}
