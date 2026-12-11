package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.CacheIndex
import cn.spw.kugou.lite.sidecar.CacheEntry
import com.sun.net.httpserver.HttpServer
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 封面缩略图的磁盘文件按标签命名（用户需求 2026-12-05：缓存里的图片也按歌名）。
 *
 * 缩略图按**封面网址**缓存，一张专辑图被专辑里所有的歌共用，所以用的是第一次
 * 请求它的那一行给的标签，对应关系记在 `cover-cache/index.tsv`。
 *
 * 断言只看磁盘与索引，不看回调里的位图：解码要 AWT / Skiko，不是这里要测的东西。
 */
class CoverLoaderNamingTest {

    private fun base(): File {
        CoverLoader.clearMemory()
        val base = Files.createTempDirectory("kugou-cover-name").toFile()
        CoverLoader.configure(base)
        return base
    }

    private fun dir(base: File) = File(base, "cover-cache")

    private fun png(): ByteArray {
        val out = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", out)
        return out.toByteArray()
    }

    /** CoverLoader 的磁盘键：网址 SHA-1 前 16 位（N14）。 */
    private fun key(url: String): String =
        MessageDigest.getInstance("SHA-1").digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    /** 同步等一次加载结束。 */
    private fun loadSync(url: String, label: String?) {
        val done = CountDownLatch(1)
        CoverLoader.load(url, label) { done.countDown() }
        assertTrue(done.await(15, TimeUnit.SECONDS), "加载没有结束：$url")
    }

    @AfterTest
    fun cleanUp() {
        CoverLoader.clearMemory()
    }

    @Test
    fun `旧命名的缩略图在下次用到时改成歌名`() {
        val base = base()
        val dir = dir(base)
        val url = "http://example.invalid/cover/240/a.jpg"
        File(dir, "${key(url)}.img").writeBytes(png())

        loadSync(url, label = "夏空 - 高桥优")

        assertTrue(File(dir, "夏空 - 高桥优.png").isFile, "扩展名按文件头")
        assertFalse(File(dir, "${key(url)}.img").exists(), "旧文件已改名")
        assertEquals("夏空 - 高桥优.png", CacheIndex.open(dir).find(key(url), "")?.fileName)
    }

    @Test
    fun `已登记的缩略图按索引命中，别的标签也不另存`() {
        val base = base()
        val dir = dir(base)
        val url = "http://example.invalid/cover/240/a.jpg"
        File(dir, "${key(url)}.img").writeBytes(png())
        loadSync(url, label = "夏空 - 高桥优")

        // 同一张专辑图，另一首歌的行再用同一个网址
        loadSync(url, label = "别的歌 - 某人")

        assertEquals(listOf("夏空 - 高桥优.png"), dir.listFiles()!!.filter { it.extension == "png" }.map { it.name })
        assertEquals("夏空 - 高桥优.png", CacheIndex.open(dir).find(key(url), "")?.fileName)
    }

    @Test
    fun `没有标签时旧文件保持原样`() {
        val base = base()
        val dir = dir(base)
        val url = "http://example.invalid/cover/240/a.jpg"
        File(dir, "${key(url)}.img").writeBytes(png())

        loadSync(url, label = null)

        assertTrue(File(dir, "${key(url)}.img").isFile, "不知道给谁用的，不改名")
        assertTrue(CacheIndex.open(dir).all().isEmpty())
    }

    @Test
    fun `新下载的缩略图按标签命名并登记`() {
        val base = base()
        val dir = dir(base)
        val bytes = png()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/c.jpg") { ex ->
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/c.jpg"

            loadSync(url, label = "舒伯特玫瑰 - 蓝心羽、翁梓铭")

            assertTrue(File(dir, "舒伯特玫瑰 - 蓝心羽、翁梓铭.png").isFile)
            assertEquals("舒伯特玫瑰 - 蓝心羽、翁梓铭.png", CacheIndex.open(dir).find(key(url), "")?.fileName)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `不同网址同一标签不互相覆盖`() {
        val base = base()
        val dir = dir(base)
        val a = "http://example.invalid/cover/120/a.jpg"
        val b = "http://example.invalid/cover/500/a.jpg"
        File(dir, "${key(a)}.img").writeBytes(png())
        File(dir, "${key(b)}.img").writeBytes(png())

        loadSync(a, label = "夏空 - 高桥优")
        loadSync(b, label = "夏空 - 高桥优")

        val names = dir.listFiles()!!.filter { it.extension == "png" }.map { it.name }.toSet()
        assertEquals(setOf("夏空 - 高桥优.png", "夏空 - 高桥优 [${key(b).take(8)}].png"), names)
    }

    // ------------------------------------------------------------ 缓存管理页的标题

    @Test
    fun `缓存管理页按歌名显示条目，旧命名只显示哈希前缀`() {
        fun entry(name: String, title: String, quality: String) =
            CacheEntry(audio = File(name), sidecars = emptyList(), quality = quality, ext = "mp3", totalBytes = 0L, title = title)

        assertEquals("夏空 - 高桥优（flac）", cacheLabel(entry("夏空 - 高桥优.flac", "夏空 - 高桥优", "flac")))
        assertEquals("夏空 - 高桥优", cacheLabel(entry("夏空 - 高桥优.mp3", "夏空 - 高桥优", "")))
        assertEquals(
            "缓存 003AF465…（320）",
            cacheLabel(entry("003AF465F3798D8A0D8627E0E3F63160-320.mp3", "003AF465F3798D8A0D8627E0E3F63160", "320")),
        )
    }
}
