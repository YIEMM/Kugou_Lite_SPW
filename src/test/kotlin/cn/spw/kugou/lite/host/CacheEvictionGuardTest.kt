package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.Settings
import cn.spw.kugou.lite.sidecar.Song
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * G7 三件套①③（TDD）：邻位豁免窗口 + 歌词登记原子清除。
 *
 * 用户原话：LRU 淘汰必须原子清除三件套（mp3 + lrc/krc + LyricsRegistry 登记），
 * 或淘汰前检查该文件是否在当前播放队列邻位 ±4 首，在则跳过。
 */
class CacheEvictionGuardTest {

    private fun song(hash: String) = Song(
        fileName = "s - $hash", title = "t$hash", singer = "s", hash = hash,
        durationSec = 200, imageUrl = null, fileSize = 0L, payType = 0, albumName = null,
    )

    // ---- ①邻位豁免（keepNamesFor）----

    @Test
    fun `邻位文件名进入豁免集（多容器扩展名）`() {
        val queue = (0 until 10).map { song("H$it") }
        val keep = CacheEvictionGuard.keepNamesFor(queue, "kugou-H3", radius = 2, quality = "128")
        assertTrue("H2-128.mp3" in keep)
        assertTrue("H3-128.flac" in keep, "当前曲自身必豁免")
        assertTrue("H4-128.m4a" in keep)
        assertFalse("H0-128.mp3" in keep, "±2 之外不豁免")
        assertFalse("H6-128.mp3" in keep)
        assertFalse("H3-999.mp3" in keep, "音质档按当前请求档命名")
    }

    @Test
    fun `当前曲不在队列返回空集（零豁免，行为同旧）`() {
        val queue = (0 until 4).map { song("H$it") }
        assertTrue(CacheEvictionGuard.keepNamesFor(queue, "kugou-NOPE", quality = "128").isEmpty())
    }

    @Test
    fun `半径默认 4（用户原话 ±4 首）`() {
        assertEquals(4, CacheEvictionGuard.NEIGHBOR_RADIUS)
        val queue = (0 until 30).map { song("H$it") }
        val keep = CacheEvictionGuard.keepNamesFor(queue, "kugou-H10", quality = "128")
        assertTrue("H6-128.mp3" in keep)
        assertTrue("H14-128.mp3" in keep)
        assertFalse("H5-128.mp3" in keep)
        assertFalse("H15-128.mp3" in keep)
    }

    // ---- ③登记清除（unregisterEvicted）----

    @Test
    fun `被淘汰音频反推 trackId 并移除歌词登记`() {
        LyricsRegistry.put("kugou-G7DEAD1", "[00:01.00]x")
        LyricsRegistry.put("kugou-G7DEAD2", "[00:01.00]y")
        LyricsRegistry.putMeta("kugou-G7DEAD1", "t", "a", "al", 1000L)
        val ids = CacheEvictionGuard.unregisterEvicted(
            listOf(File("G7DEAD1-128.mp3"), File("G7DEAD2-320.flac"), File("OTHER-128.mp3")),
        )
        assertTrue("kugou-G7DEAD1" in ids)
        assertTrue("kugou-G7DEAD2" in ids)
        assertTrue("kugou-OTHER" in ids)
        assertNull(LyricsRegistry.get("kugou-G7DEAD1"), "音频已淘汰，登记必须同步移除（防悬空登记/歌词错配）")
        assertNull(LyricsRegistry.get("kugou-G7DEAD2"))
    }

    @Test
    fun `sidecar 与封面混入淘汰清单时不许误清登记`() {
        LyricsRegistry.put("kugou-KEEPME", "[00:01.00]keep")
        val ids = CacheEvictionGuard.unregisterEvicted(
            listOf(File("KEEPME-128.lrc"), File("KEEPME-128.krc"), File("cover-KEEPME.img"), File("KEEPME.part")),
        )
        assertTrue(ids.isEmpty(), "非音频文件不触发登记清除")
        assertTrue(LyricsRegistry.get("kugou-KEEPME") != null, "登记不许被 sidecar/封面误清")
    }

    @Test
    fun `登记移除后不制造假『无歌词』终态且等待快速返回空`() {
        LyricsRegistry.put("kugou-GONE9", "[00:01.00]z")
        CacheEvictionGuard.unregisterEvicted(listOf(File("GONE9-128.mp3")))
        assertNull(LyricsRegistry.awaitLyrics("kugou-GONE9", timeoutMs = 10))
        assertFalse(LyricsRegistry.noLyricsContainsForTest("kugou-GONE9"), "remove 不许制造假无歌词终态")
    }

    @Test
    fun `空清单安全`() {
        assertTrue(CacheEvictionGuard.unregisterEvicted(emptyList()).isEmpty())
    }

    // ---- 缓存改叫「曲名 - 歌手」之后（2026-12-05）----

    @Test
    fun `已改名为曲名的缓存也在邻位豁免集里`() {
        // 用真实的 AudioCache：先让旧缓存被收编（这首歌收编后叫 tH3 - s.mp3），再算豁免集
        Settings.resetForTest()
        val base = java.nio.file.Files.createTempDirectory("kugou-g7-names").toFile()
        AudioCache.configure(base)
        val q = Settings.requestQuality()
        cn.spw.kugou.lite.sidecar.TestAudio.write(File(base, "audio-cache"), "H3-$q.mp3", cn.spw.kugou.lite.sidecar.TestAudio.mp3())
        assertTrue(AudioCache.localFileOrNull(song("H3")) != null)

        val keep = CacheEvictionGuard.keepNamesFor((0 until 4).map { song("H$it") }, "kugou-H3", quality = q)

        assertTrue("tH3 - s.mp3" in keep, "索引里登记的曲名命名")
        assertTrue("H3-$q.mp3" in keep, "还没收编的旧命名也在")
    }

    @Test
    fun `淘汰已改名的音频能反查到哈希并清登记，索引登记一并撤掉`() {
        Settings.resetForTest()
        val base = java.nio.file.Files.createTempDirectory("kugou-g7-renamed").toFile()
        AudioCache.configure(base)
        val dir = File(base, "audio-cache")
        val q = Settings.requestQuality()
        cn.spw.kugou.lite.sidecar.TestAudio.write(dir, "GONE-$q.mp3", cn.spw.kugou.lite.sidecar.TestAudio.mp3())
        val adopted = AudioCache.localFileOrNull(song("GONE"))
        assertEquals("tGONE - s.mp3", adopted?.name)
        LyricsRegistry.put("kugou-GONE", "[00:01.00]x")

        val dropped = cn.spw.kugou.lite.sidecar.CacheQuota.evictAudioWithSidecars(dir, 1L)
        val ids = CacheEvictionGuard.unregisterEvicted(dropped)

        assertEquals(setOf("kugou-GONE"), ids, "文件名里没有哈希，靠索引反查")
        assertNull(LyricsRegistry.get("kugou-GONE"))
        assertNull(cn.spw.kugou.lite.sidecar.CacheIndex.open(dir).find("GONE", q), "登记撤掉，不留悬空条目")
    }
}
