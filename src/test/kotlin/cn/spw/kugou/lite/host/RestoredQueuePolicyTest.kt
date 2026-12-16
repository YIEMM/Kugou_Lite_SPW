package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.trackIdOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 宿主重启后恢复的队列：怎么认、怎么还原成曲目、当前曲目要不要补地址（TDD，2026-12-12）。
 *
 * ## 缺陷本体（交接文档 HANDOFF-2026-12-migration.b1.md 九-11）
 *
 * 切歌监听只在点开插件页点歌之后才启动，而且只认**本进程**登记过的队列。SPW 重启后
 * 宿主自己恢复了上次的队列，插件这边一无所知：
 *
 * - 当前曲目只是停在那儿，封面歌词全靠文件内嵌的标签；
 * - 队列里其余曲目如果是空占位（重启前来不及补地址），切过去没有声音；
 * - 缓冲条、邻位淘汰豁免、预载，全都因为「队列未登记」而不工作。
 *
 * 要接管就得先把队列项还原成 [Song]。队列项里只有 id、标题、歌手、专辑、地址这六样，
 * 取流键要靠 id 反推：我们的 id 是 `kugou-<hash 或 album_audio_id>`。
 */
class RestoredQueuePolicyTest {

    private fun fields(
        id: String,
        title: String = "歌 $id",
        artist: String = "歌手",
        album: String = "",
        path: String = "",
    ) = PiscesItemText.Fields(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumArtist = "",
        path = path,
    )

    private val hashA = "8A1516CDE6354A097E7F5393BCC4F13C"
    private val hashB = "4787B1D00DAF2B4B60DBA61270D20D20"

    // ------------------------------------------------------------ id 反推

    @Test
    fun `32 位十六进制的 id 还原成 hash`() {
        val song = RestoredQueuePolicy.songOf(fields("kugou-$hashA"))
        assertNotNull(song)
        assertEquals(hashA, song.hash)
        assertEquals("", song.albumAudioId)
    }

    @Test
    fun `小写的十六进制同样是 hash`() {
        val song = RestoredQueuePolicy.songOf(fields("kugou-${hashA.lowercase()}"))
        assertNotNull(song)
        assertEquals(hashA.lowercase(), song.hash, "大小写原样保留，缓存键与 id 都靠它逐字符对上")
    }

    @Test
    fun `纯数字 id 还原成 album_audio_id`() {
        val song = RestoredQueuePolicy.songOf(fields("kugou-967249675"))
        assertNotNull(song)
        assertEquals("", song.hash)
        assertEquals("967249675", song.albumAudioId)
    }

    @Test
    fun `还原后的曲目 id 与队列项 id 逐字符一致`() {
        for (id in listOf("kugou-$hashA", "kugou-967249675", "kugou-abc", "kugou-${hashA.lowercase()}")) {
            val song = RestoredQueuePolicy.songOf(fields(id))
            assertNotNull(song, id)
            assertEquals(id, trackIdOf(song), "对不上就永远匹配不到缓存，也永远被当成未知曲目")
        }
    }

    @Test
    fun `既不是 32 位十六进制也不是纯数字时按 hash 保留`() {
        val song = RestoredQueuePolicy.songOf(fields("kugou-abc"))
        assertNotNull(song)
        assertEquals("abc", song.hash)
    }

    @Test
    fun `不是我们的曲目 id 时不还原`() {
        assertNull(RestoredQueuePolicy.songOf(fields("local-123")))
        assertNull(RestoredQueuePolicy.songOf(fields("kugou-")))
        assertNull(RestoredQueuePolicy.songOf(fields("")))
    }

    // ------------------------------------------------------------ 元数据

    @Test
    fun `标题歌手专辑照搬，其余元数据留空`() {
        val song = RestoredQueuePolicy.songOf(
            fields("kugou-$hashA", title = "回る空うさぎ", artist = "日向电工", album = "专辑"),
        )
        assertNotNull(song)
        assertEquals("回る空うさぎ", song.title)
        assertEquals("日向电工", song.singer)
        assertEquals("专辑", song.albumName)
        assertEquals(0, song.durationSec, "队列项里没有时长，不能编一个")
        assertNull(song.imageUrl)
        assertFalse(song.hasMixSongIdForTest(), "没有 mixsongid 时播放历史上报按「跳过」处理，不能拿 hash 冒充")
    }

    @Test
    fun `空标题时用文件名兜底，界面不至于空白`() {
        val song = RestoredQueuePolicy.songOf(fields("kugou-$hashA", title = "", artist = "歌手"))
        assertNotNull(song)
        assertTrue(song.fileName.isNotBlank())
    }

    // ------------------------------------------------------------ 整条队列

    @Test
    fun `当前曲目按 id 定位`() {
        val q = listOf(fields("kugou-$hashA"), fields("kugou-$hashB"), fields("kugou-967249675"))
        val plan = RestoredQueuePolicy.plan(q, currentId = "kugou-967249675", enabled = true)
        assertNotNull(plan)
        assertEquals(2, plan.currentIndex)
        assertEquals(listOf("kugou-$hashA", "kugou-$hashB", "kugou-967249675"), plan.songs.map { trackIdOf(it) })
    }

    @Test
    fun `当前曲目不在队列里时不接管`() {
        val q = listOf(fields("kugou-$hashA"))
        assertNull(RestoredQueuePolicy.plan(q, currentId = "kugou-$hashB", enabled = true))
    }

    @Test
    fun `空队列不接管`() {
        assertNull(RestoredQueuePolicy.plan(emptyList(), currentId = "kugou-$hashA", enabled = true))
    }

    @Test
    fun `队列里有认不出的条目时整条不接管`() {
        // 认不全就对不上下标（预载、邻位豁免都按下标算），宁可先不管
        val q = listOf(fields("kugou-$hashA"), fields("local-1"), fields("kugou-$hashB"))
        assertNull(RestoredQueuePolicy.plan(q, currentId = "kugou-$hashA", enabled = true))
    }

    @Test
    fun `队列项的地址按 id 登记，空地址不登记`() {
        val q = listOf(
            fields("kugou-$hashA", path = """D:\cache\a.mp3"""),
            fields("kugou-$hashB"),
            fields("kugou-967249675", path = "https://cdn.example/c.mp3"),
        )
        val plan = RestoredQueuePolicy.plan(q, currentId = "kugou-$hashA", enabled = true)
        assertNotNull(plan)
        assertEquals(
            mapOf("kugou-$hashA" to """D:\cache\a.mp3""", "kugou-967249675" to "https://cdn.example/c.mp3"),
            plan.paths,
        )
    }

    @Test
    fun `总开关关着时不接管`() {
        val q = listOf(fields("kugou-$hashA"))
        assertNull(RestoredQueuePolicy.plan(q, currentId = "kugou-$hashA", enabled = false))
    }

    // ------------------------------------------------------------ 当前曲目要不要补地址

    private val exists: (String) -> Boolean = { it == """D:\cache\a.mp3""" }

    @Test
    fun `本地文件还在的当前曲目不处理`() {
        assertEquals(
            RestoredQueuePolicy.CurrentAction.LEAVE_AS_IS,
            RestoredQueuePolicy.actionFor("""D:\cache\a.mp3""", exists),
        )
    }

    @Test
    fun `空占位的当前曲目要补地址`() {
        assertEquals(RestoredQueuePolicy.CurrentAction.FILL_PLACEHOLDER, RestoredQueuePolicy.actionFor("", exists))
        assertEquals(RestoredQueuePolicy.CurrentAction.FILL_PLACEHOLDER, RestoredQueuePolicy.actionFor("   ", exists))
    }

    @Test
    fun `直链地址重启后多半已过期，按空占位补`() {
        assertEquals(
            RestoredQueuePolicy.CurrentAction.FILL_PLACEHOLDER,
            RestoredQueuePolicy.actionFor("https://cdn.example/a.mp3", exists),
        )
    }

    @Test
    fun `登记的本地文件已经不在时按空占位补`() {
        assertEquals(
            RestoredQueuePolicy.CurrentAction.FILL_PLACEHOLDER,
            RestoredQueuePolicy.actionFor("""D:\cache\gone.mp3""", exists),
        )
    }

    private fun Song.hasMixSongIdForTest(): Boolean = mixSongId.isNotBlank()

    // ------------------------------------------------------------ 补全信息（TDD，2026-12-12）

    /** 接口里搜出来的一首完整曲目（带全部 id / 封面 / 时长）。 */
    private fun found(title: String, hash: String) = Song(
        fileName = "$title - 歌手",
        title = title,
        singer = "歌手",
        hash = hash,
        durationSec = 245,
        imageUrl = "http://img/{size}/a.jpg",
        fileSize = 1_000_000,
        payType = 1,
        albumName = "专辑",
        albumAudioId = "966846",
        mixSongId = "966846",
    )

    @Test
    fun `hash 型的还原曲目缺上报用的 id，需要补全`() {
        assertTrue(RestoredQueuePolicy.needsEnrichment(RestoredQueuePolicy.songOf(fields("kugou-$hashA"))!!))
    }

    @Test
    fun `纯数字 id 的还原曲日本来就有上报用的 id，不用补全`() {
        assertFalse(RestoredQueuePolicy.needsEnrichment(RestoredQueuePolicy.songOf(fields("kugou-967249675"))!!))
    }

    @Test
    fun `不缺 id 的曲目不用补全`() {
        assertFalse(RestoredQueuePolicy.needsEnrichment(found("歌", hashA)))
    }

    @Test
    fun `搜到同一首时补齐缺的字段，身份不变`() {
        val restored = RestoredQueuePolicy.songOf(fields("kugou-$hashA", title = "回る空うさぎ", artist = "日向电工"))!!

        val merged = RestoredQueuePolicy.enrich(restored, found("回る空うさぎ (Off Vocal)", hashA.uppercase()))

        assertNotNull(merged)
        assertEquals("966846", merged.albumAudioId, "播放历史上报用的 id")
        assertEquals("966846", merged.mixSongId)
        assertEquals("http://img/{size}/a.jpg", merged.imageUrl, "封面（AMLL 封面直供要用）")
        assertEquals(245, merged.durationSec)
        assertEquals("专辑", merged.albumName)
        assertEquals(trackIdOf(restored), trackIdOf(merged), "队列项 id 不能变，否则登记表、歌词登记全部对不上")
        assertEquals(hashA, merged.hash, "hash 大小写原样保留")
        assertEquals("回る空うさぎ", merged.title, "显示用的还是宿主队列里记着的那个")
        assertEquals("日向电工", merged.singer)
    }

    @Test
    fun `搜到的不是同一首时不补`() {
        val restored = RestoredQueuePolicy.songOf(fields("kugou-$hashA", title = "歌"))!!

        // 同名同歌手也不能认：搜到的可能是翻唱、现场版、另一个音源
        assertNull(RestoredQueuePolicy.enrich(restored, found("歌", hashB)))
        assertNull(RestoredQueuePolicy.enrich(restored, found("歌", "")))
    }

    @Test
    fun `已经不缺的曲目不补`() {
        assertNull(RestoredQueuePolicy.enrich(found("歌", hashA), found("歌", hashA)))
    }
}
