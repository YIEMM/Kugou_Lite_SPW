package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * 下载失败的日志不能带出取流地址（TDD，2026-12-13）。
 *
 * ## 缺陷本体
 *
 * 取流地址带着签名（查询串里的 key / signature，有的 CDN 把签名直接放在路径里）。
 * [AudioCache] 下载遇到非 2xx 时记 `下载 HTTP <状态码>：<地址前 60 个字符>…` ——
 * 地址短一点的话签名整个在这 60 个字符里，日志文件里就留下了一枚可用的取流凭证。
 *
 * 日志文件跟着用户反馈走（导出、贴到 issue 里），所以地址的任何一段都不该进日志。
 */
class AudioCacheLogLeakTest {

    @AfterTest
    fun cleanUp() {
        AudioCache.hostQueuePaths = null
        Settings.resetForTest()
    }

    @Test
    fun `下载遇到非 2xx 时日志里没有取流地址`() {
        Settings.resetForTest()
        AudioCache.configure(Files.createTempDirectory("kugou-cache-log").toFile())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.sendResponseHeaders(403, -1)
            ex.close()
        }
        server.start()
        try {
            // 签名故意放得很靠前：地址全长不到 60 个字符，旧实现会把它整条抄进日志。
            // 每次运行都不一样：日志文件在多次运行之间是续写的，上一轮（红灯）留下的那行不能算到这一轮头上。
            val secret = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
            val url = "http://127.0.0.1:${server.address.port}/$secret/s.mp3?key=$secret"
            val stream = StreamInfo(url, backupUrls = emptyList(), bitRate = 0, fileSize = 0, extName = "mp3", durationSec = 0)
            val song = Song(
                fileName = "t - s", title = "t", singer = "s", hash = "", durationSec = 0, imageUrl = null,
                fileSize = 0, payType = 0, albumName = null, albumAudioId = "LEAK",
            )

            // 只核对这次下载之后新写进去的那一段日志
            val logFile = Diag.logFileForTest
            val mark = logFile.length()
            assertNull(AudioCache.ensureLocal(song, stream, lyrics = null))
            val log = logFile.inputStream().use { input ->
                var skipped = 0L
                while (skipped < mark) {
                    val n = input.skip(mark - skipped)
                    if (n <= 0) break
                    skipped += n
                }
                input.readBytes().toString(Charsets.UTF_8)
            }

            assertFalse(log.contains(secret), "取流地址带签名，不能进日志")
            assertFalse(log.contains("/s.mp3?key="), "取流地址的路径与查询串同样不能进日志")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `地址摘要_只留主机名`() {
        val secret = "s3cr3t0123456789"
        assertEquals(
            "webfs.cloud.kugou.com",
            AudioCache.urlHostForLog("https://webfs.cloud.kugou.com/$secret/part/0/968/mp3/128/a.mp3?key=$secret&signature=$secret"),
        )
        assertEquals("127.0.0.1", AudioCache.urlHostForLog("http://127.0.0.1:59687/s.mp3?key=$secret"))
    }

    @Test
    fun `地址摘要_解析不了也不抛，更不会把原地址吐出来`() {
        val secret = "s3cr3t0123456789"
        for (bad in listOf("", "not a url ?key=$secret", "/relative/$secret", "http://?key=$secret")) {
            val summary = AudioCache.urlHostForLog(bad)
            assertFalse(summary.contains(secret), "解析不了的地址：$summary")
        }
    }
}
