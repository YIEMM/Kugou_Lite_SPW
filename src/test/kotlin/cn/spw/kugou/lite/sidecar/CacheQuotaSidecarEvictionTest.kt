package cn.spw.kugou.lite.sidecar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * G7 三件套②（TDD）：LRU 淘汰音频时必须**原子清除**同名 lrc/krc。
 *
 * 为什么 sidecar 要连带：早期把 .lrc/.krc 当独立文件参与 LRU，mtime 与音频
 * 不同步（歌词总是后写），会出现「音频删了歌词还在」（孤立歌词白占盘、被下次
 * 点歌误命中 → 歌词错配）或「歌词先删音频还在」（无歌词）。音频与其 sidecar
 * 必须同生共死。邻位豁免（±4 首）见 host.CacheEvictionGuardTest。
 */
class CacheQuotaSidecarEvictionTest {

    private fun file(dir: File, name: String, size: Int, mtime: Long) =
        File(dir, name).apply { writeBytes(ByteArray(size)); setLastModified(mtime) }

    @Test
    fun `淘汰音频连带清除同名歌词文件`(@TempDir dir: File) {
        file(dir, "AAA-128.mp3", 100, 1_000L)
        file(dir, "AAA-128.lrc", 30, 1_000L)
        file(dir, "AAA-128.krc", 30, 1_000L)
        file(dir, "BBB-128.mp3", 100, 2_000L)
        val removed = CacheQuota.evictAudioWithSidecars(dir, limitBytes = 150L)
        assertEquals(listOf("AAA-128.mp3"), removed.map { it.name }, "返回值只含被淘汰音频")
        assertFalse(File(dir, "AAA-128.mp3").exists())
        assertFalse(File(dir, "AAA-128.lrc").exists(), "lrc 必须随音频原子清除")
        assertFalse(File(dir, "AAA-128.krc").exists(), "krc 必须随音频原子清除")
        assertTrue(File(dir, "BBB-128.mp3").exists())
    }

    @Test
    fun `keepNames 豁免音频其 sidecar 不许误删`(@TempDir dir: File) {
        file(dir, "AAA-128.mp3", 100, 1_000L)
        file(dir, "AAA-128.lrc", 30, 1_000L)
        val removed = CacheQuota.evictAudioWithSidecars(dir, limitBytes = 50L, keepNames = setOf("AAA-128.mp3"))
        assertTrue(removed.isEmpty())
        assertTrue(File(dir, "AAA-128.mp3").exists())
        assertTrue(File(dir, "AAA-128.lrc").exists(), "豁免音频的 sidecar 不许误删")
    }

    @Test
    fun `孤立 sidecar（音频已不在）随配额回收但不进音频返回值`(@TempDir dir: File) {
        file(dir, "GHOST-128.lrc", 500, 1_000L)
        val removed = CacheQuota.evictAudioWithSidecars(dir, limitBytes = 100L)
        assertTrue(removed.isEmpty(), "孤立歌词不是音频")
        assertFalse(File(dir, "GHOST-128.lrc").exists(), "孤立歌词不应长期占盘")
    }

    @Test
    fun `限额内零淘汰`(@TempDir dir: File) {
        file(dir, "A-128.mp3", 100, 1_000L)
        file(dir, "A-128.lrc", 30, 1_000L)
        assertTrue(CacheQuota.evictAudioWithSidecars(dir, limitBytes = 10_000L).isEmpty())
        assertTrue(File(dir, "A-128.mp3").exists())
        assertTrue(File(dir, "A-128.lrc").exists())
    }

    @Test
    fun `新音频先于旧音频被保护（LRU 顺序按音频 mtime）`(@TempDir dir: File) {
        file(dir, "OLD-128.mp3", 100, 1_000L)
        file(dir, "OLD-128.lrc", 10, 5_000L) // sidecar mtime 更新也不影响整组按音频 mtime 排序
        file(dir, "NEW-128.mp3", 100, 9_000L)
        val removed = CacheQuota.evictAudioWithSidecars(dir, limitBytes = 150L)
        assertEquals(listOf("OLD-128.mp3"), removed.map { it.name }, "旧的整组先走（以音频 mtime 计）")
        assertFalse(File(dir, "OLD-128.lrc").exists(), "sidecar 随旧音频整组同删")
        assertTrue(File(dir, "NEW-128.mp3").exists())
    }

    // ------------------------------------------------------------ 「曲名 - 歌手」命名带来的一主干多音频

    @Test
    fun `同一首歌的 mp3 与 flac 共用主干：删一个不删歌词，最后一个删了才删`(@TempDir dir: File) {
        file(dir, "夏空 - 高桥优.flac", 100, 9_000L)
        file(dir, "夏空 - 高桥优.mp3", 100, 1_000L)
        file(dir, "夏空 - 高桥优.lrc", 30, 1_000L)
        file(dir, "夏空 - 高桥优.jpg", 20, 1_000L)

        assertTrue(CacheQuota.evictAudioWithSidecars(dir, 250L).isEmpty(), "总量 250，限额内")

        val removed = CacheQuota.evictAudioWithSidecars(dir, 200L)
        assertEquals(listOf("夏空 - 高桥优.mp3"), removed.map { it.name }, "最旧的 mp3 先走")
        assertTrue(File(dir, "夏空 - 高桥优.lrc").exists(), "flac 还在用这份歌词")
        assertTrue(File(dir, "夏空 - 高桥优.jpg").exists(), "封面同理")

        val rest = CacheQuota.evictAudioWithSidecars(dir, 120L)
        assertEquals(listOf("夏空 - 高桥优.flac"), rest.map { it.name })
        assertFalse(File(dir, "夏空 - 高桥优.lrc").exists(), "最后一个音频走了，歌词跟着走")
        assertFalse(File(dir, "夏空 - 高桥优.jpg").exists())
    }

    @Test
    fun `同主干的一个音频被豁免时歌词也不删`(@TempDir dir: File) {
        file(dir, "夏空 - 高桥优.flac", 100, 9_000L)
        file(dir, "夏空 - 高桥优.mp3", 100, 1_000L)
        file(dir, "夏空 - 高桥优.lrc", 30, 1_000L)

        val removed = CacheQuota.evictAudioWithSidecars(dir, 50L, keepNames = setOf("夏空 - 高桥优.flac"))

        assertEquals(listOf("夏空 - 高桥优.mp3"), removed.map { it.name })
        assertTrue(File(dir, "夏空 - 高桥优.lrc").exists(), "歌词属于被豁免的那一个也有的主干")
    }

    @Test
    fun `封面随音频删除`(@TempDir dir: File) {
        file(dir, "夏空 - 高桥优.mp3", 100, 1_000L)
        file(dir, "夏空 - 高桥优.jpg", 20, 1_000L)

        val removed = CacheQuota.evictAudioWithSidecars(dir, 50L)

        assertEquals(listOf("夏空 - 高桥优.mp3"), removed.map { it.name })
        assertFalse(File(dir, "夏空 - 高桥优.jpg").exists())
    }

    @Test
    fun `索引文件永不被淘汰`(@TempDir dir: File) {
        file(dir, CacheIndex.FILE_NAME, 40, 1_000L) // 最旧
        file(dir, "夏空 - 高桥优.mp3", 100, 9_000L)

        val removed = CacheQuota.evictAudioWithSidecars(dir, 60L)

        assertEquals(listOf("夏空 - 高桥优.mp3"), removed.map { it.name })
        assertTrue(File(dir, CacheIndex.FILE_NAME).exists(), "索引是全部缓存的归属表，删了等于丢歌")
    }

    @Test
    fun `通用 enforce 靠 keepNames 保住索引文件`(@TempDir dir: File) {
        file(dir, CacheIndex.FILE_NAME, 40, 1_000L)
        file(dir, "封面.jpg", 100, 9_000L)

        val removed = CacheQuota.enforce(dir, 60L, keepNames = setOf(CacheIndex.FILE_NAME))

        assertEquals(listOf("封面.jpg"), removed.map { it.name })
        assertTrue(File(dir, CacheIndex.FILE_NAME).exists())
    }
}
