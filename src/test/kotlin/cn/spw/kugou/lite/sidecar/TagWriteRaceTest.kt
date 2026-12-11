package cn.spw.kugou.lite.sidecar

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 写标签的并发安全（用户 2026-12-05 13:54 报「夏空不能播放」，既有缺陷）。
 *
 * ## 根因
 *
 * 切到一首**正被后台补齐线程下载**的 FLAC：下载落盘后，下载持有者、等待方
 * （`awaitPeerDownload` 返回后同样调 `ensureMetadata`）、预载线程一起进入
 * `FlacTagWriter.writeTags`。它没有锁，所有线程共用固定临时名 `<名>.flactmp`，
 * 改名失败时还回退 `file.delete()`。于是 A 的临时文件被 B 截断重写、B 改名时临时文件
 * 已被 A 拿走 → 改名失败 → **把刚下好的完好的目标文件删掉** → 宿主加载失败。
 *
 * 真机证据：`元数据写回失败（rename）` 当天 7 次，每次紧跟同一文件一次成功写入，
 * 随后同一文件被重新下载。
 *
 * ## 三条要求
 *
 * 1. 同一文件的写标签串行（每文件一把锁）；
 * 2. 临时文件名每次唯一，固定名的位置被占也不受影响；
 * 3. 改名失败绝不删除完好的目标，任何路径都不留 `.flactmp`。
 */
class TagWriteRaceTest {

    private lateinit var dir: File

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)

    @BeforeTest
    fun setUp() {
        dir = java.nio.file.Files.createTempDirectory("tagwrite-race").toFile()
        FlacTagWriter.beforeRenameHookForTest = null
    }

    @AfterTest
    fun tearDown() {
        FlacTagWriter.beforeRenameHookForTest = null
        dir.deleteRecursively()
    }

    /** 最小合法 FLAC：fLaC + STREAMINFO + 音频占位。 */
    private fun flacFile(name: String = "a.flac", audio: String = "AUDIO_DATA_PLACEHOLDER"): File {
        val f = File(dir, name)
        java.io.ByteArrayOutputStream().use { out ->
            out.write("fLaC".toByteArray(Charsets.US_ASCII))
            out.write(byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x22.toByte()))
            out.write(ByteArray(34))
            out.write(audio.toByteArray(Charsets.US_ASCII))
            f.writeBytes(out.toByteArray())
        }
        return f
    }

    private val audio = "AUDIO_DATA_PLACEHOLDER".toByteArray(Charsets.US_ASCII)

    private fun typesOf(f: File) = FlacTagReader.readBlocks(f).map { it.type }

    /** 块链之后剩下的应当正好是原样的音频占位。 */
    private fun assertAudioIntact(f: File) {
        val bytes = f.readBytes()
        val start = FlacTagReader.audioDataStart(f).toInt()
        assertTrue(bytes.size >= start + audio.size, "音频数据被截断：$start + ${audio.size} > ${bytes.size}")
        assertTrue(bytes.copyOfRange(bytes.size - audio.size, bytes.size).contentEquals(audio), "音频数据被改坏")
    }

    private fun assertNoResidue() {
        assertEquals(emptyList(), dir.list()!!.filter { it.endsWith(".flactmp") }, "不应留下 .flactmp")
    }

    /**
     * 让**第一个**走到改名前的工作线程停在 [parked] 上；之后的线程照常通过。
     * 返回「已有线程停在那儿」的信号。
     */
    private class Parked {
        val parked = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private fun parkFirstWriter(): Parked {
        val p = Parked()
        val calls = AtomicInteger()
        FlacTagWriter.beforeRenameHookForTest = {
            if (calls.incrementAndGet() == 1) {
                p.parked.countDown()
                p.release.await()
            }
        }
        return p
    }

    /** 等线程 A 停在改名前，再启动线程 B，断言 B 被挡住；最后放行 A，等两个线程都结束。 */
    private fun assertSecondWriterWaits(a: Thread, b: Thread, bDone: AtomicBoolean) {
        val gate = parkFirstWriter()
        try {
            a.start()
            assertTrue(gate.parked.await(5, TimeUnit.SECONDS), "线程 A 没走到改名前")
            b.start()
            // A 的临时文件已写完但还没改名。B 这时进来，必须等：它若也去写，写的正是 A 的临时文件
            b.join(1_500)
            assertFalse(bDone.get(), "A 还没写完，B 不应该已经写完 —— 两个线程在同时写同一个文件")
        } finally {
            gate.release.countDown()
            a.join(5_000)
            b.join(10_000)
        }
    }

    @Test
    fun `一个线程正在写标签时另一个线程为同一文件写标签必须等它写完`() {
        val f = flacFile()
        val a = AtomicBoolean(false)
        val b = AtomicBoolean(false)
        val ta = Thread { a.set(FlacTagWriter.writeTags(f, jpeg, "image/jpeg", null)) }
        val tb = Thread { b.set(FlacTagWriter.writeTags(f, null, null, "[00:01.00]测试")) }
        assertSecondWriterWaits(ta, tb, b)
        assertTrue(a.get(), "A 应写入成功")
        assertTrue(b.get(), "B 应写入成功")
        assertEquals(listOf(0, 6, 4), typesOf(f), "A 的封面和 B 的歌词都要在")
        val vc = FlacTagReader.readBlocks(f).first { it.type == 4 }
        assertEquals("[00:01.00]测试", FlacTagReader.parseVorbisComment(vc)["LYRICS"])
        assertAudioIntact(f)
        assertNoResidue()
    }

    @Test
    fun `固定名字的 flactmp 位置被别的文件占着时仍能写入`() {
        val f = flacFile()
        // 旧实现固定写 <名>.flactmp；这里让这个位置是个目录，旧实现一开文件就失败
        assertTrue(File(dir, "a.flac.flactmp").mkdir(), "前置条件：占住固定临时名")

        assertTrue(FlacTagWriter.writeTags(f, jpeg, "image/jpeg", null), "临时文件名必须每次唯一")

        assertEquals(listOf(0, 6), typesOf(f))
        assertAudioIntact(f)
    }

    @Test
    fun `先到的线程已经写好封面后后来的线程只补自己缺的`() {
        val f = flacFile()
        assertTrue(FlacTagWriter.writeTags(f, jpeg, "image/jpeg", null))
        assertTrue(FlacTagWriter.writeTags(f, null, null, "[00:01.00]测试"))

        assertEquals(listOf(0, 6, 4), typesOf(f))
        assertAudioIntact(f)
        assertNoResidue()
    }

    @Test
    fun `改名失败时绝不删除完好的目标文件`() {
        val f = flacFile()
        val original = f.readBytes()
        // Windows：目标被别的进程（这里是宿主的替身）打开着且不允许共享删除时，改名覆盖会失败。
        // 非Windows上这一步可能直接成功，那样的环境验证不了这条路径，直接跳过。
        // 用 NIO 通道占着目标 —— 宿主播放器就是这样读文件的。2026-12-05 探针实测：
        // 这种占用下改名被拒，而随后的 delete 会成功。旧实现的回退正是
        // 「改名失败 → file.delete()」，删掉的就是宿主正在加载的完好的缓存。
        java.nio.channels.FileChannel.open(f.toPath(), java.nio.file.StandardOpenOption.READ).use { held ->
            held.read(java.nio.ByteBuffer.allocate(1))
            val ok = FlacTagWriter.writeTags(f, jpeg, "image/jpeg", null)
            if (ok) return
            assertTrue(f.isFile, "目标文件必须还在 —— 旧实现在这一步把它删了")
            assertTrue(f.readBytes().contentEquals(original), "目标文件必须原封不动")
        }
        assertNoResidue()
        // 占用解除后再写就好了：这次失败只是晚一步，不是永久丢文件
        assertTrue(FlacTagWriter.writeTags(f, jpeg, "image/jpeg", null))
        assertEquals(listOf(0, 6), typesOf(f))
        assertAudioIntact(f)
        assertNoResidue()
    }

    @Test
    fun `ensureMetadata 对同一文件的两次调用也是串行的`() {
        val f = flacFile()
        // 没有 hash、没有封面地址：coverBytesOf 直接返回 null，不会联网，只写歌词
        val song = Song(
            fileName = "x", title = "夏空", singer = "测试", hash = "", durationSec = 200,
            imageUrl = null, fileSize = 0, payType = 0, albumName = null,
        )
        val a = AtomicBoolean(false)
        val b = AtomicBoolean(false)
        val ta = Thread { AudioCache.ensureMetadata(song, f, "[00:01.00]甲"); a.set(true) }
        val tb = Thread { AudioCache.ensureMetadata(song, f, "[00:01.00]乙"); b.set(true) }
        assertSecondWriterWaits(ta, tb, b)
        assertTrue(a.get() && b.get())
        val vc = FlacTagReader.readBlocks(f).first { it.type == 4 }
        assertEquals("[00:01.00]乙", FlacTagReader.parseVorbisComment(vc)["LYRICS"], "后写的歌词生效")
        assertAudioIntact(f)
        assertNoResidue()
    }
}
