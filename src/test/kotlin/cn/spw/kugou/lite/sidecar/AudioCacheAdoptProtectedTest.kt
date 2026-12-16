package cn.spw.kugou.lite.sidecar

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 播放时收编旧缓存，必须避开宿主队列正在引用的文件（TDD，2026-12-12）。
 *
 * ## 缺陷本体
 *
 * `AudioCache.localFileOrNull` 命不中索引时会按旧命名（`<键>-<音质>.<ext>`）再找一次，
 * 找到就顺手改名成「曲名 - 歌手」并登记。代码里的假定是「播到它的时候队列正在被重建，
 * 新路径会一起写进去」。这只对**当前这一首**成立：队列里其余的项没有被重写，
 * 它们记着的还是旧文件名。改了名，那些项就指向不存在的文件。
 *
 * 以前不会踩到：队列一登记，3 秒后的后台扫描就把没人引用的旧文件都改掉了，
 * 轮到播放时收编的旧文件基本都是刚建队的那一批。接管宿主重启后恢复的队列之后
 * 就不一样了 —— 恢复出来的队列里每一项都记着旧文件名，而它们恰恰因为「被队列引用」
 * 没有被后台扫描改名。
 */
class AudioCacheAdoptProtectedTest {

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

    private fun setUp(): File {
        Settings.resetForTest()
        val base = Files.createTempDirectory("kugou-cache-adopt").toFile()
        AudioCache.configure(base)
        return File(base, "audio-cache")
    }

    @AfterTest
    fun cleanUp() {
        AudioCache.hostQueuePaths = null
        Settings.resetForTest()
    }

    @Test
    fun `宿主队列还在引用的旧命名文件不改名，照常交出去用`() {
        val dir = setUp()
        val q = Settings.requestQuality()
        val legacyName = cacheName("H", q, "mp3")
        TestAudio.write(dir, legacyName, TestAudio.mp3())
        AudioCache.hostQueuePaths = { setOf(normalizeCachePath(File(dir, legacyName))) }

        val hit = AudioCache.localFileOrNull(song("H"))

        assertNotNull(hit)
        assertEquals(legacyName, hit.name, "宿主队列里记的是这个名字，必须原样交出去")
        assertTrue(File(dir, legacyName).isFile)
        assertFalse(File(dir, "夏空 - 高桥优.mp3").exists())
        assertNull(CacheIndex.open(dir).find("H", q), "没改名就不登记，否则下次会去找一个不存在的新名字")
    }

    @Test
    fun `不在宿主队列里的旧命名文件照常收编`() {
        val dir = setUp()
        val q = Settings.requestQuality()
        TestAudio.write(dir, "H-$q.mp3", TestAudio.mp3())
        AudioCache.hostQueuePaths = { setOf(normalizeCachePath(File(dir, "别的歌-$q.mp3"))) }

        val hit = AudioCache.localFileOrNull(song("H"))

        assertEquals("夏空 - 高桥优.mp3", hit?.name)
        assertFalse(File(dir, "H-$q.mp3").exists())
    }

    @Test
    fun `读不到宿主队列时不动旧文件`() {
        // 不知道谁在被引用，宁可先不改：旧文件名照常能播，改错了恢复的队列就播不了
        val dir = setUp()
        val q = Settings.requestQuality()
        val legacyName = cacheName("H", q, "mp3")
        TestAudio.write(dir, legacyName, TestAudio.mp3())
        AudioCache.hostQueuePaths = { null }

        val hit = AudioCache.localFileOrNull(song("H"))

        assertEquals(legacyName, hit?.name)
        assertTrue(File(dir, legacyName).isFile)
    }

    @Test
    fun `没有装配宿主队列来源时保持原行为`() {
        // 生产环境插件启动时总会装配；没装配（测试、或装配前的调用）没有理由拒绝改名
        val dir = setUp()
        val q = Settings.requestQuality()
        TestAudio.write(dir, "H-$q.mp3", TestAudio.mp3())
        AudioCache.hostQueuePaths = null

        val hit = AudioCache.localFileOrNull(song("H"))

        assertEquals("夏空 - 高桥优.mp3", hit?.name)
    }
}
