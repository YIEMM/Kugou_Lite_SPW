package cn.spw.kugou.lite.sidecar

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 下载完整性判定的第三个输入：流的结束方式（[StreamEnd]）。
 *
 * ## 为什么光有长度不够
 *
 * 下载走 `HttpURLConnection` 直连 CDN。响应带 Content-Length 时，收到的字节数必须与它严格相等；
 * chunked 响应没有长度，取流接口也可能没声明文件大小 —— 这时「收到了多少字节」说明不了任何问题，
 * 唯一的信号是流**怎么结束的**：
 *
 * - 对端正常收尾（chunked 的终止块、定长响应读满）：`read` 返回 -1；
 * - 块中途断开：JDK 抛 `IOException: Premature EOF`（graalvm-25 实测：只要在终止块之前关连接，
 *   不管是否恰好断在块边界，都抛，不会静默返回 -1）。
 *
 * 旧判据没有「结束方式」这个输入，「半截文件判不完整」靠的是**读异常没人吞、直接走 catch** 这条
 * 隐含约定。谁把读异常接在循环里（比如想保留已下载的部分），约定就断了：
 * 长度未知 + 截断 = 「至少有内容」= 永久坏缓存。这里把约定写进签名。
 *
 * 后半是端到端的定界用例（裸 TCP 服务器回 chunked 响应），两种收尾各一条。
 */
class ChunkedTruncationTest {

    @AfterTest
    fun cleanUp() {
        AudioCache.hostQueuePaths = null
        Settings.resetForTest()
    }

    private fun song(key: String) = Song(
        fileName = "$key - 歌手",
        title = key,
        singer = "歌手",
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
        val base = Files.createTempDirectory("kugou-cache-chunked").toFile()
        AudioCache.configure(base)
        return base
    }

    // ------------------------------------------------------------ 判据

    @Test
    fun `长度未知且流被中止：不完整`() {
        // 响应头 -1 / 0、取流接口 0 / -1：两个基准都没有。这时「收到了 3 万字节」不代表文件是 完整的
        assertFalse(AudioCache.downloadLooksComplete(received = 30_166, contentLength = -1, declaredStreamSize = -1, streamEnd = StreamEnd.ABORTED))
        assertFalse(AudioCache.downloadLooksComplete(received = 30_166, contentLength = 0, declaredStreamSize = 0, streamEnd = StreamEnd.ABORTED))
        assertFalse(AudioCache.downloadLooksComplete(received = 5_000_000, contentLength = -1, declaredStreamSize = 0, streamEnd = StreamEnd.ABORTED))
    }

    @Test
    fun `长度未知且正常读到流尾：至少有内容就算完整（既有行为）`() {
        assertTrue(AudioCache.downloadLooksComplete(received = 30_166, contentLength = -1, declaredStreamSize = 0, streamEnd = StreamEnd.CLEAN_EOF))
        // 不传结束方式 = 正常读到流尾，与旧的三参调用一致
        assertTrue(AudioCache.downloadLooksComplete(received = 30_166, contentLength = -1, declaredStreamSize = 0))
        assertTrue(AudioCache.downloadLooksCompleteForTest(30_166, -1, -1))
    }

    @Test
    fun `有长度基准时仍按长度比对，结束方式不改变结论`() {
        assertTrue(AudioCache.downloadLooksComplete(5_000_000, 5_000_000, 0, StreamEnd.ABORTED))
        assertTrue(AudioCache.downloadLooksComplete(5_000_000, 5_000_000, 0, StreamEnd.CLEAN_EOF))
        assertFalse(AudioCache.downloadLooksComplete(800_000, 5_000_000, 0, StreamEnd.ABORTED))
        assertFalse(AudioCache.downloadLooksComplete(800_000, 5_000_000, 0, StreamEnd.CLEAN_EOF))
        // 响应头没给长度时，取流接口声明的文件大小是第二基准，同样不看结束方式
        assertFalse(AudioCache.downloadLooksComplete(30_166, -1, 31_457_280, StreamEnd.ABORTED))
        assertTrue(AudioCache.downloadLooksComplete(31_457_280, -1, 31_457_280, StreamEnd.ABORTED))
    }

    @Test
    fun `零字节无论怎样结束都不完整`() {
        assertFalse(AudioCache.downloadLooksComplete(0, -1, 0, StreamEnd.CLEAN_EOF))
        assertFalse(AudioCache.downloadLooksComplete(0, -1, 0, StreamEnd.ABORTED))
    }

    // ------------------------------------------------------------ 端到端

    @Test
    fun `chunked 块中途断开且长度未知：半截文件不进缓存`() {
        val base = base()
        RawServer(chunked(TestAudio.mp3(), terminate = false)).use { server ->
            assertNull(AudioCache.ensureLocal(song("CUT"), stream(server.url)), "截断的下载必须如实失败")
        }
        val dir = File(base, "audio-cache")
        val names = dir.listFiles()!!.map { it.name }
        assertFalse(names.any { it.endsWith(".mp3") }, "半截文件不能当成缓存：$names")
        assertFalse(names.any { it.endsWith(".part") }, "part 文件要清掉：$names")
        // 目标名是下载前就分配的（并发双跑靠它拿到同一个文件），失败后不撤是既有设计；
        // 要守住的是：之后没有任何一条路径把半截文件当成缓存交出去。
        assertNull(AudioCache.localFileOrNull(song("CUT")), "不能把半截文件当成缓存命中")
    }

    @Test
    fun `chunked 正常收尾且长度未知：照常缓存`() {
        base()
        val audio = TestAudio.mp3()
        RawServer(chunked(audio, terminate = true)).use { server ->
            val local = assertNotNull(AudioCache.ensureLocal(song("OK"), stream(server.url)))
            assertContentEquals(audio, local.readBytes())
            // 第二次命中缓存，不再打扰服务器
            assertEquals(local, AudioCache.ensureLocal(song("OK"), stream(server.url)))
            assertEquals(1, server.requests.get())
        }
    }

    // ------------------------------------------------------------ 夹具

    /**
     * 裸 TCP 服务器：每来一个连接就读完请求头、原样回 [response]，然后关连接。
     * JDK 自带的 HttpServer 关响应时会补终止块，发不出「没有终止块」的 chunked 响应，所以自己写。
     */
    private class RawServer(private val response: ByteArray) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())

        /** 收到的连接数。 */
        val requests = AtomicInteger()

        init {
            Thread {
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (e: IOException) {
                        break
                    }
                    requests.incrementAndGet()
                    try {
                        socket.use { s ->
                            s.soTimeout = 5_000
                            // 先把请求头读完再回：对端还没发完就收到 FIN 的话，有的协议栈会直接 RST
                            val input: InputStream = s.getInputStream()
                            var tail = 0
                            while (true) {
                                val c = input.read()
                                if (c < 0) break
                                tail = (tail shl 8) or c
                                if (tail == 0x0D0A0D0A) break
                            }
                            s.getOutputStream().use { out ->
                                out.write(response)
                                out.flush()
                            }
                        }
                    } catch (e: IOException) {
                        // 对端先关了连接，不用管
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
        }

        val url: String get() = "http://127.0.0.1:${server.localPort}/a.mp3"

        override fun close() {
            server.close()
        }
    }

    /**
     * 把 [data] 编成 chunked 响应（没有 Content-Length）。
     * [terminate] = false 时最后一块只发一半就断开：声明 1234 字节、只给 100 字节，没有终止块。
     */
    private fun chunked(data: ByteArray, terminate: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        val crlf = byteArrayOf(0x0D, 0x0A)
        out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Type: audio/mpeg\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        val body = if (terminate) data.size else data.size - 1234
        var at = 0
        while (at < body) {
            val n = minOf(4096, body - at)
            out.write(Integer.toHexString(n).toByteArray(Charsets.ISO_8859_1))
            out.write(crlf)
            out.write(data, at, n)
            out.write(crlf)
            at += n
        }
        if (terminate) {
            out.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        } else {
            out.write("4d2\r\n".toByteArray(Charsets.ISO_8859_1))
            out.write(data, at, 100)
        }
        return out.toByteArray()
    }
}
