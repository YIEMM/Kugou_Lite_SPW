package cn.spw.kugou.lite.sidecar

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 缓存索引（`audio-cache/index.tsv`）：「哈希 + 音质 → 文件名」的持久对照表。
 *
 * ## 为什么必须有它
 *
 * 文件名改成了「曲名 - 歌手」（见 CacheNamesTest），但查找不能靠曲名算：
 * 同一首歌在不同接口里的曲名/歌手写法可能不同（分隔符、空格、附注），
 * 按曲名拼路径会时准时不准 —— 不准就重新下载，磁盘里堆重复文件（BUG-07 的变种）。
 *
 * 所以身份仍是哈希 + 请求音质（与旧命名一致，BUG-08 的语义不变），
 * 文件名只是它的「显示名」，由索引维护。反过来（淘汰时由文件名找哈希）也靠它。
 *
 * ## 契约（本轮固化）
 *
 * - 每次改动立刻落盘（先写临时文件再原子替换）；进程被杀最多丢一次改动；
 * - 文件不存在、行残缺都不抛，按「没有」处理；
 * - 文件名反查与主干归属不分大小写（Windows 文件系统如此）；
 * - 分配主干时：同一首歌沿用已有的主干；**同一扩展名**已被同一首歌的别的音质
 *   占用才加 `[音质]`；与别的歌撞名加 `[哈希前 8 位]`；磁盘上有未登记的同名文件
 *   也要让位；全都撞时退回哈希本身。
 */
class CacheIndexTest {

    private fun newDir() = java.nio.file.Files.createTempDirectory("kugou-index").toFile()

    @Test
    fun `登记后落盘，重新打开读得到`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        idx.put("K1", "128", "夏空 - 高桥优", "flac")

        assertEquals(CacheIndex.Entry("K1", "128", "夏空 - 高桥优", "flac"), CacheIndex.open(dir).find("K1", "128"))
        val text = java.io.File(dir, "index.tsv").readText(Charsets.UTF_8)
        assertTrue("K1\t128\t夏空 - 高桥优\tflac" in text, "实际内容：$text")
    }

    @Test
    fun `索引文件不存在或行残缺都不抛`() {
        val dir = newDir()
        assertTrue(CacheIndex.open(dir).all().isEmpty())

        java.io.File(dir, "index.tsv").writeText("no tabs here\nK1\t128\tA - B\tmp3\n\nK2\t320\t短\n", Charsets.UTF_8)
        val idx = CacheIndex.open(dir)
        assertEquals(1, idx.all().size, "残缺行忽略")
        assertEquals("A - B", idx.find("K1", "128")?.stem)
    }

    @Test
    fun `删除与清空也落盘`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        idx.put("K1", "128", "A", "mp3")
        idx.put("K1", "320", "A [320]", "mp3")
        idx.remove("K1", "128")
        assertEquals(1, CacheIndex.open(dir).all().size)
        assertEquals("A [320]", CacheIndex.open(dir).find("K1", "320")?.stem)

        idx.clear()
        assertTrue(CacheIndex.open(dir).all().isEmpty())
    }

    @Test
    fun `按文件名反查不分大小写`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        idx.put("K", "128", "Natsu - Taka", "flac")
        assertEquals("K", idx.findByFile("NATSU - taka.flac")?.key)
        assertNull(idx.findByFile("nope.flac"))
        assertNull(idx.findByFile("Natsu - Taka.mp3"), "扩展名不同就是另一个文件")
    }

    @Test
    fun `主干归属不分大小写`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        idx.put("K", "128", "Natsu - Taka", "flac")
        assertEquals("K", idx.ownerOfStem("natsu - taka"))
        assertNull(idx.ownerOfStem("natsu - taka [128]"), "带音质标签的是另一个主干")
    }

    @Test
    fun `带音质标签的条目能还原主干`() {
        assertEquals("夏空 - 高桥优", CacheIndex.Entry("K", "128", "夏空 - 高桥优 [128]", "mp3").base)
        assertEquals("夏空 - 高桥优", CacheIndex.Entry("K", "", "夏空 - 高桥优", "mp3").base)
        assertEquals("夏空 - 高桥优.flac", CacheIndex.Entry("K", "flac", "夏空 - 高桥优", "flac").fileName)
    }

    @Test
    fun `同一首歌多个音质共用主干，同扩展名才加音质标签`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        val a = idx.allocate("K1", "128", "mp3", "夏空 - 高桥优")
        assertEquals("夏空 - 高桥优", a.stem)

        val b = idx.allocate("K1", "320", "mp3", "夏空 - 高桥优")
        assertEquals("夏空 - 高桥优 [320]", b.stem, "同是 mp3，不加标签就覆盖了")

        val c = idx.allocate("K1", "flac", "flac", "夏空 - 高桥优")
        assertEquals("夏空 - 高桥优", c.stem, "不同扩展名不撞文件")

        val reloaded = CacheIndex.open(dir)
        assertEquals("夏空 - 高桥优", reloaded.find("K1", "128")?.stem)
        assertEquals("夏空 - 高桥优 [320]", reloaded.find("K1", "320")?.stem)
        assertEquals("夏空 - 高桥优.flac", reloaded.find("K1", "flac")?.fileName)
    }

    @Test
    fun `主干一旦分给某首歌，同歌后来的音质沿用`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        idx.allocate("K1", "128", "mp3", "夏空 - 高桥优")
        // 接口这次给的歌手写法不同（分隔符变了），也不能另起一个主干
        assertEquals("夏空 - 高桥优", idx.allocate("K1", "flac", "flac", "夏空 - 高橋優").stem)
    }

    @Test
    fun `不同歌撞名时后来的加哈希前缀`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        assertEquals("夏空 - 高桥优", idx.allocate("K1", "128", "mp3", "夏空 - 高桥优").stem)
        val k2 = "003AF465F3798D8A0D8627E0E3F63160"
        assertEquals("夏空 - 高桥优 [003AF465]", idx.allocate(k2, "128", "mp3", "夏空 - 高桥优").stem)
        val k3 = "DEADBEEF00000000"
        assertEquals("夏空 - 高桥优 [DEADBEEF]", idx.allocate(k3, "128", "flac", "夏空 - 高桥优").stem, "扩展名不同也不共用主干：歌词 sidecar 是按主干共用的")
    }

    @Test
    fun `磁盘上有未登记的同名文件时让位`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        // 只有这个扩展名被占：加音质标签即可
        val sameExt = idx.allocate("K1", "128", "mp3", "夏空 - 高桥优") { stem, ext -> stem == "夏空 - 高桥优" && ext == "mp3" }
        assertEquals("夏空 - 高桥优 [128]", sameExt.stem)

        // 整个主干都被占（比如索引丢了、旧文件还在）：换主干
        val anyExt = idx.allocate("K2", "128", "mp3", "恋曲1990") { stem, _ -> stem == "恋曲1990" }
        assertEquals("恋曲1990 [K2]", anyExt.stem)
    }

    @Test
    fun `重复分配得到同一个条目`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        val first = idx.allocate("K1", "128", "mp3", "夏空 - 高桥优")
        val second = idx.allocate("K1", "128", "mp3", "别的写法")
        assertEquals(first, second, "已登记的名字不因后来的曲名写法而改")
        assertEquals(1, idx.all().size)
    }

    @Test
    fun `全都撞名时最后退回哈希本身`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        val e = idx.allocate("K1", "128", "mp3", "夏空 - 高桥优") { stem, _ -> stem != "K1" }
        assertEquals("K1", e.stem)
        assertEquals("K1.mp3", e.fileName)
    }

    @Test
    fun `同 key 同音质换了扩展名时顶掉旧条目`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        idx.put("K1", "flac", "夏空 - 高桥优", "mp3")
        idx.allocate("K1", "flac", "flac", "夏空 - 高桥优")
        assertEquals(listOf(CacheIndex.Entry("K1", "flac", "夏空 - 高桥优", "flac")), idx.entriesOf("K1"))
    }

    @Test
    fun `同一主干下顶掉一个条目后主干仍归这首歌`() {
        val dir = newDir()
        val idx = CacheIndex.open(dir)
        idx.allocate("K1", "128", "mp3", "夏空 - 高桥优")
        idx.allocate("K1", "flac", "flac", "夏空 - 高桥优")
        idx.remove("K1", "128")
        assertEquals("K1", idx.ownerOfStem("夏空 - 高桥优"), "无损那档还在，主干不能变成无主")
        // 主干一旦成了无主，别的歌就会趁虚而入，两首歌共用同一份歌词 sidecar
        assertEquals("夏空 - 高桥优 [K2]", idx.allocate("K2", "128", "mp3", "夏空 - 高桥优").stem)
    }

    @Test
    fun `open 之后再被外部改动，重新 open 能读到`() {
        val dir = newDir()
        CacheIndex.open(dir).put("K1", "128", "A", "mp3")
        val second = CacheIndex.open(dir)
        second.put("K2", "128", "B", "mp3")
        assertEquals(2, CacheIndex.open(dir).all().size)
    }
}
