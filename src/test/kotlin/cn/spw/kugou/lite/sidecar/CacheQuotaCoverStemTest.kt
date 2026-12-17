package cn.spw.kugou.lite.sidecar

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 2026-12-17（A4/C）：封面目录的邻位曲目豁免（按邻位音频主干匹配）。 */
class CacheQuotaCoverStemTest {

    private fun file(dir: File, name: String, size: Int, mtime: Long): File {
        val f = File(dir, name)
        f.writeBytes(ByteArray(size))
        f.setLastModified(mtime)
        return f
    }

    @Test
    fun `封面主干匹配邻位曲目时不被 LRU 淘汰`() {
        val dir = Files.createTempDirectory("cover-keep").toFile()
        try {
            val old = System.currentTimeMillis() - 100_000L
            val keep = file(dir, "小夜子 - Akie秋绘 [128].jpg", 1000, old + 3_000)
            val removableA = file(dir, "别的歌 - 别人.jpg", 1000, old + 1_000)
            val removableB = file(dir, "第三个 - 人.jpg", 1000, old + 2_000)
            val keepStems = setOf(CacheQuota.coverStemKey("小夜子 - Akie秋绘.flac"))
            val removed = CacheQuota.enforce(dir, limitBytes = 700, keepStems = keepStems)
            assertTrue(keep.isFile, "邻位曲目的封面必须保留")
            assertEquals(setOf(removableA, removableB), removed.toSet(), "非邻位封面按 LRU 淘汰到配额内")
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `封面主干比较忽略扩展名与音质后缀`() {
        assertEquals("小夜子 - akie秋绘", CacheQuota.coverStemKey("小夜子 - Akie秋绘 [128].jpg"))
        assertEquals("小夜子 - akie秋绘", CacheQuota.coverStemKey("小夜子 - Akie秋绘.flac"))
    }
}
