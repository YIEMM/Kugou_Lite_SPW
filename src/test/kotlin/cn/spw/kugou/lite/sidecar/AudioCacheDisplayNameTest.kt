package cn.spw.kugou.lite.sidecar

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 缓存文件按「曲名 - 歌手」命名（用户需求 2026-12-05）。
 *
 * ## 契约（本轮固化）
 *
 * ```text
 * 查找   哈希 + 请求音质 → 索引（index.tsv）→ 文件名；索引里没有再按旧命名找
 * 新下载 文件名 = 曲名 - 歌手.<ext>，写进索引
 * 旧缓存 下次访问时改名收编（音频 + 歌词 + 封面一起），之后按索引命中
 * 后台   扫描旧命名文件，按内嵌标签改名；宿主队列在用的不动；没标签的等播放时
 * ```
 *
 * 测试里的歌一律用 `albumAudioId` 当键、`hash` 留空：这样 `coverUrlOf` 不会去联网
 * 补搜封面（见 TagWriteRaceTest 的同类说明）。
 */
class AudioCacheDisplayNameTest {

    private val freshLrc = "[by:KugouLite/$LRC_GENERATOR_VERSION]\n[00:01.00]x\n"

    private fun song(key: String, title: String = "夏空", singer: String = "高桥优") = Song(
        fileName = "$title - $singer",
        title = title,
        singer = singer,
        hash = "",
        durationSec = 0,
        imageUrl = null,
        fileSize = 0,
        payType = 0,
        albumName = null,
        albumAudioId = key,
    )

    private fun stream(url: String, size: Long = 0L) = StreamInfo(
        url = url, backupUrls = emptyList(), bitRate = 0, fileSize = size, extName = "mp3", durationSec = 0,
    )

    private fun base(): File {
        Settings.resetForTest()
        val base = Files.createTempDirectory("kugou-cache-name").toFile()
        AudioCache.configure(base)
        return base
    }

    private fun dir(base: File) = File(base, "audio-cache")

    /** 当前请求音质下的旧命名文件名。 */
    private fun legacy(key: String, ext: String) = cacheName(key, Settings.requestQuality(), ext)

    @AfterTest
    fun cleanUp() {
        AudioCache.hostQueuePaths = null
        Settings.resetForTest()
    }

    // ------------------------------------------------------------ 播放时收编

    @Test
    fun `旧命名的缓存在下次访问时改名为 曲名 - 歌手`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "H-$q.mp3", TestAudio.mp3())
        File(dir, "H-$q.lrc").writeText(freshLrc)
        File(dir, "H-$q.krc").writeText("[krc]")
        TestAudio.write(dir, "cover-H.img", TestAudio.jpeg())

        val hit = AudioCache.localFileOrNull(song("H"))

        assertEquals("夏空 - 高桥优.mp3", hit?.name)
        assertFalse(File(dir, "H-$q.mp3").exists(), "旧文件已改名，不留两份")
        assertTrue(File(dir, "夏空 - 高桥优.lrc").isFile, "歌词跟音频同主干（宿主按同名 .lrc 读）")
        assertTrue(File(dir, "夏空 - 高桥优.krc").isFile)
        assertTrue(File(dir, "夏空 - 高桥优.jpg").isFile, "封面随歌，扩展名按文件头")
        assertFalse(File(dir, "cover-H.img").exists())
    }

    @Test
    fun `收编后按索引命中，索引落盘，重开也命中`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "H-$q.mp3", TestAudio.mp3())

        val first = AudioCache.localFileOrNull(song("H"))
        assertEquals("夏空 - 高桥优.mp3", first?.name)
        assertEquals("夏空 - 高桥优.mp3", CacheIndex.open(dir).find("H", q)?.fileName, "登记落盘")

        // 换个「会话」：重新 configure，索引从盘上读回来
        AudioCache.configure(base)
        val again = AudioCache.localFileOrNull(song("H"))
        assertEquals("夏空 - 高桥优.mp3", again?.name)
    }

    @Test
    fun `接口换了歌手写法也命中同一个文件`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "H-$q.mp3", TestAudio.mp3())

        val a = AudioCache.localFileOrNull(song("H", singer = "蓝心羽、翁梓铭"))
        val b = AudioCache.localFileOrNull(song("H", singer = "蓝心羽/翁梓铭", title = "舒伯特玫瑰 "))

        assertEquals(a, b, "同一首歌（同一个键）不因曲名写法不同再起一个文件")
        assertEquals(1, dir.listFiles()!!.count { it.extension == "mp3" })
    }

    @Test
    fun `不同歌但曲名歌手相同不互相覆盖`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "A-$q.mp3", TestAudio.mp3())
        TestAudio.write(dir, "B-$q.mp3", TestAudio.mp3())

        val a = AudioCache.localFileOrNull(song("A"))
        val b = AudioCache.localFileOrNull(song("B"))

        assertEquals("夏空 - 高桥优.mp3", a?.name)
        assertEquals("夏空 - 高桥优 [B].mp3", b?.name, "后来的加哈希前缀")
        assertTrue(a!!.isFile && b!!.isFile)
    }

    @Test
    fun `同一首歌多个音质：不同扩展名共用主干与歌词，同扩展名加音质标签`() {
        val base = base()
        val dir = dir(base)
        TestAudio.write(dir, "H-320.mp3", TestAudio.mp3())
        File(dir, "H-320.lrc").writeText(freshLrc)
        TestAudio.write(dir, "H-flac.flac", TestAudio.flac())
        TestAudio.write(dir, "H-128.mp3", TestAudio.mp3())

        Settings.setQuality(Settings.Quality.LOSSLESS)
        val flac = AudioCache.localFileOrNull(song("H"))
        assertEquals("夏空 - 高桥优.flac", flac?.name, "最先被访问的音质拿光杆主干")
        assertFalse(File(dir, "夏空 - 高桥优.lrc").exists(), "flac 自己没带歌词")

        Settings.setQuality(Settings.Quality.HIGH)
        val mp3 = AudioCache.localFileOrNull(song("H"))
        assertEquals("夏空 - 高桥优.mp3", mp3?.name, "扩展名不同不撞文件，也是光杆主干")
        assertTrue(File(dir, "夏空 - 高桥优.lrc").isFile, "320 那档的歌词挪到了共用主干下")

        Settings.setQuality(Settings.Quality.STANDARD)
        val low = AudioCache.localFileOrNull(song("H"))
        assertEquals("夏空 - 高桥优 [128].mp3", low?.name, "同是 mp3：加音质标签，不覆盖 320 那份")
        assertTrue(File(dir, "夏空 - 高桥优.flac").isFile && File(dir, "夏空 - 高桥优.mp3").isFile)
    }

    @Test
    fun `标题里的非法字符换成全角，没有歌手时不留分隔符`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "H-$q.mp3", TestAudio.mp3())

        val hit = AudioCache.localFileOrNull(song("H", title = "ハロ/ハワユ", singer = ""))

        assertEquals("ハロ／ハワユ.mp3", hit?.name)
    }

    // ------------------------------------------------------------ 新下载

    @Test
    fun `新下载的文件按曲名命名并登记，第二次不再下载`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        val bytes = TestAudio.mp3()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var served = 0
        server.createContext("/a.mp3") { ex ->
            served++
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/a.mp3"
            val local = AudioCache.ensureLocal(song("DL"), stream(url, bytes.size.toLong()), lyrics = null)

            assertEquals("夏空 - 高桥优.mp3", local?.name)
            assertEquals(bytes.size.toLong(), local?.length())
            assertEquals("夏空 - 高桥优.mp3", CacheIndex.open(dir).find("DL", q)?.fileName)

            // 再来一次：命中，不打扰服务器
            val again = AudioCache.ensureLocal(song("DL"), stream(url, bytes.size.toLong()), lyrics = null)
            assertEquals(local, again)
            assertEquals(1, served)
        } finally {
            server.stop(0)
        }
    }

    // ------------------------------------------------------------ 封面

    @Test
    fun `封面缓存文件跟着音频走并写进标签`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "H-$q.mp3", TestAudio.mp3())
        TestAudio.write(dir, "cover-H.img", TestAudio.jpeg())

        val hit = AudioCache.ensureLocal(song("H"), stream(""), lyrics = null)

        assertEquals("夏空 - 高桥优.mp3", hit?.name)
        assertTrue(File(dir, "夏空 - 高桥优.jpg").isFile)
        assertTrue(Id3CoverWriter.hasApicFrame(hit!!), "封面写进了音频标签")
        assertFalse(File(dir, "cover-H.img").exists())
    }

    @Test
    fun `上次没挪走的 cover-哈希 点 img 在补元数据时归位`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "H-$q.mp3", TestAudio.mp3())
        // 先收编（这次没有封面可挪）
        val hit = AudioCache.localFileOrNull(song("H"))!!
        assertEquals("夏空 - 高桥优.mp3", hit.name)
        // 之后旧命名的封面才出现（比如上次改名时它正被占用）
        TestAudio.write(dir, "cover-H.img", TestAudio.jpeg())

        val same = AudioCache.ensureLocal(song("H"), stream(""), lyrics = null)

        assertEquals(hit, same)
        assertTrue(File(dir, "夏空 - 高桥优.jpg").isFile, "归到歌名下")
        assertFalse(File(dir, "cover-H.img").exists())
        assertTrue(Id3CoverWriter.hasApicFrame(hit))
    }

    // ------------------------------------------------------------ 清单与删除

    @Test
    fun `清单带歌名，删除条目连索引登记一起撤`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "H-$q.mp3", TestAudio.mp3())
        File(dir, "H-$q.lrc").writeText(freshLrc)
        TestAudio.write(dir, "cover-H.img", TestAudio.jpeg())
        AudioCache.localFileOrNull(song("H"))

        val entries = AudioCache.entries()

        assertEquals(1, entries.size)
        assertEquals("夏空 - 高桥优", entries[0].title)
        assertEquals(q, entries[0].quality)
        assertEquals("mp3", entries[0].ext)
        assertEquals(setOf("夏空 - 高桥优.lrc", "夏空 - 高桥优.jpg"), entries[0].sidecars.map { it.name }.toSet())

        assertTrue(AudioCache.deleteEntry(entries[0].audio))
        assertNull(CacheIndex.open(dir).find("H", q), "登记撤掉，下次按未缓存处理")
        assertFalse(File(dir, "夏空 - 高桥优.lrc").exists())
        assertFalse(File(dir, "夏空 - 高桥优.jpg").exists())
    }

    @Test
    fun `清除缓存连索引一起清`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "H-$q.mp3", TestAudio.mp3())
        AudioCache.localFileOrNull(song("H"))

        AudioCache.clear()

        assertTrue(dir.listFiles()!!.none { it.extension == "mp3" })
        assertTrue(CacheIndex.open(dir).all().isEmpty())
        assertNull(AudioCache.localFileOrNull(song("H")))
    }

    // ------------------------------------------------------------ 后台扫描

    @Test
    fun `后台扫描按内嵌标签改名，没标签的等播到再改`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "A-$q.mp3", TestAudio.mp3("小夜子", "Akie秋绘"))
        File(dir, "A-$q.lrc").writeText(freshLrc)
        TestAudio.write(dir, "B-$q.mp3", TestAudio.mp3())

        val r = AudioCache.runLegacySweep()

        assertNotNull(r)
        assertEquals(1, r.renamed)
        assertEquals(1, r.noTags)
        assertTrue(File(dir, "小夜子 - Akie秋绘.mp3").isFile)
        assertTrue(File(dir, "小夜子 - Akie秋绘.lrc").isFile)
        assertFalse(File(dir, "A-$q.mp3").exists())
        assertTrue(File(dir, "B-$q.mp3").exists(), "没有标签的不动")

        // 播到那首歌时（这时知道曲名歌手）再改
        assertEquals("夏空 - 高桥优.mp3", AudioCache.localFileOrNull(song("B"))?.name)
    }

    @Test
    fun `宿主队列正在用的文件扫描时不动，队列不用了再改`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "A-$q.mp3", TestAudio.mp3("小夜子", "Akie秋绘"))
        val playing = File(dir, "A-$q.mp3")
        AudioCache.hostQueuePaths = { setOf(normalizeCachePath(playing)) }

        val r = AudioCache.runLegacySweep()

        assertNotNull(r)
        assertEquals(1, r.protectedCount)
        assertEquals(0, r.renamed)
        assertTrue(playing.isFile, "宿主恢复的队列还指着它")

        AudioCache.hostQueuePaths = { emptySet() }
        val later = AudioCache.runLegacySweep()

        assertNotNull(later)
        assertEquals(1, later.renamed)
        assertFalse(playing.exists())
        assertTrue(File(dir, "小夜子 - Akie秋绘.mp3").isFile)
    }

    @Test
    fun `读不到宿主队列时这一轮不改名`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "A-$q.mp3", TestAudio.mp3("小夜子", "Akie秋绘"))
        AudioCache.hostQueuePaths = { null }

        assertNull(AudioCache.runLegacySweep())
        assertTrue(File(dir, "A-$q.mp3").isFile, "不知道哪些文件正被引用，干脆不动")
    }

    @Test
    fun `同一首歌两个音质：高音质拿光杆主干，同扩展名的低音质加标签`() {
        val base = base()
        val dir = dir(base)
        TestAudio.write(dir, "A-128.mp3", TestAudio.mp3("小夜子", "Akie秋绘"))
        TestAudio.write(dir, "A-320.mp3", TestAudio.mp3("小夜子", "Akie秋绘"))

        val r = AudioCache.runLegacySweep()

        assertNotNull(r)
        assertEquals(2, r.renamed)
        val idx = CacheIndex.open(dir)
        assertEquals("小夜子 - Akie秋绘.mp3", idx.find("A", "320")?.fileName)
        assertEquals("小夜子 - Akie秋绘 [128].mp3", idx.find("A", "128")?.fileName)
        assertTrue(File(dir, "小夜子 - Akie秋绘.mp3").isFile)
        assertTrue(File(dir, "小夜子 - Akie秋绘 [128].mp3").isFile)
    }

    @Test
    fun `曲名恰好长得像旧命名的文件不被扫描误认`() {
        val base = base()
        val dir = dir(base)
        val q = Settings.requestQuality()
        TestAudio.write(dir, "XYZ-$q.mp3", TestAudio.mp3())
        // 歌名就是「ABC-128」、没有歌手 → 收编后的文件名恰好是旧命名的样子
        AudioCache.localFileOrNull(song("XYZ", title = "ABC-128", singer = ""))
        assertTrue(File(dir, "ABC-128.mp3").isFile)

        val r = AudioCache.runLegacySweep()

        assertNotNull(r)
        assertEquals(0, r.renamed)
        assertTrue(File(dir, "ABC-128.mp3").isFile, "索引里有登记的文件不是旧缓存")
    }
}
