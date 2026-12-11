package cn.spw.kugou.lite.sidecar

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「等对方下载」时也要有进度（用户 2026-12-05「切歌为什么没有真实百分比」）。
 *
 * 切到一首**正被队列补齐 / 预载线程下载**的歌时，切歌这边不是下载的主人，
 * 只是在 [AudioCache.awaitPeerDownload] 里等文件落盘。旧实现这条路没有任何进度可报，
 * 缓冲条只能显示来回滑动；而下载的主人（后台线程）自己不显示界面。
 *
 * 做法：下载线程把「已下 / 总长」登记到一个公共表，等的一方自己去读。
 */
class DownloadProgressTest {

    private lateinit var dir: File

    @BeforeTest
    fun setUp() {
        dir = java.nio.file.Files.createTempDirectory("dl-progress").toFile()
        AudioCache.configure(dir)
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** 一个「看起来是完整音频」的文件：越过无损体积下限且带 FLAC 魔数（见 isPlausibleAudio）。 */
    private fun writePlausible(target: File) {
        // 2026-12-11 起无损容器有 1MB 命中下限（MIN_LOSSLESS_BYTES），
        // 夹具体积必须越过它，否则会被「截断无损」判据正确拒绝
        val bytes = ByteArray((AudioCache.MIN_LOSSLESS_BYTES + 4L * 1024L).toInt())
        "fLaC".toByteArray(Charsets.US_ASCII).copyInto(bytes)
        target.writeBytes(bytes)
    }

    @Test
    fun `等待对端下载时能读到对方登记的进度`() {
        val target = File(dir, "ABC-flac.flac")
        val key = target.name
        assertTrue(AudioCache.acquireInFlightForTest(key), "前置条件：本线程先占住，待会儿让另一个线程当主人")
        AudioCache.releaseInFlightForTest(key)

        // 下载的主人：占住单飞键，登记几档进度，然后落盘
        val owner = Thread {
            AudioCache.acquireInFlightForTest(key)
            AudioCache.setProgressForTest(key, 3_000_000L, 12_000_000L)
            Thread.sleep(400)
            AudioCache.setProgressForTest(key, 9_000_000L, 12_000_000L)
            Thread.sleep(400)
            writePlausible(target)
            AudioCache.clearProgressForTest(key)
            AudioCache.releaseInFlightForTest(key)
        }
        owner.start()

        val seen = CopyOnWriteArrayList<Float>()
        val got = AudioCache.awaitPeerDownload(target, timeoutMs = 5_000L) { seen.add(it) }
        owner.join(5_000)

        assertEquals(target, got, "等到了对方的文件")
        assertTrue(seen.any { it in 0.24f..0.26f }, "应读到 25% 那一档，实际：$seen")
        assertTrue(seen.any { it in 0.74f..0.76f }, "应读到 75% 那一档，实际：$seen")
    }

    @Test
    fun `对端没有登记进度时等待方不报任何进度`() {
        val target = File(dir, "XYZ-flac.flac")
        val seen = CopyOnWriteArrayList<Float>()
        Thread {
            Thread.sleep(300)
            writePlausible(target)
        }.apply { start() }.join(5_000)

        AudioCache.awaitPeerDownload(target, timeoutMs = 5_000L) { seen.add(it) }

        assertEquals(emptyList<Float>(), seen.toList())
    }
}
