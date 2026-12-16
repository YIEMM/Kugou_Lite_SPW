package cn.spw.kugou.lite.sidecar

import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ID3 写入的原子性（2026-12-13）。
 *
 * 2026-12-13 之前 [Id3CoverWriter] 是就地重写：把整首歌读进内存 → 把原文件截成 0 → 顺序写回。
 * 这几步中间进程被杀（用户关播放器、崩溃）或者磁盘写满，留下的是半截 mp3 —— 它以 `ID3` 开头、
 * 已写部分够 8KB 就能过 `isPlausibleAudio`，从此是一份永久的坏缓存，除非手动清缓存。
 * FLAC 那条路（[FlacTagWriter]）2026-12-05 起就是「临时文件 + 整体替换」，两条路要一致。
 *
 * 用例里用 [Id3CoverWriter.replaceForTest] 模拟「宿主正开着文件，改名被拒」：
 * 真宿主开着文件的情形在单测里造不出来（Java 自己打开的文件允许共享删除）。
 */
class Id3CoverWriterAtomicWriteTest {

    private val dir: File = createTempDirectory("id3atomic").toFile()

    /** 一个 JPEG 魔数开头的假封面。 */
    private val cover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 1, 2, 3, 4, 5, 6, 7)

    @AfterTest
    fun cleanUp() {
        Id3CoverWriter.replaceForTest = null
        Id3CoverWriter.beforeAudioCopyForTest = null
        dir.deleteRecursively()
    }

    /** 一个带 ID3v2.3 标签（一个 TSSE 帧）、没有封面的 mp3；音频部分长 [audioBytes]。 */
    private fun makeMp3(audioBytes: Int): File {
        val f = File(dir, "song.mp3")
        val body = "Lavf58".toByteArray(Charsets.ISO_8859_1)
        val frame = ByteArray(10 + body.size)
        "TSSE".toByteArray(Charsets.ISO_8859_1).copyInto(frame)
        frame[7] = body.size.toByte()
        body.copyInto(frame, 10)
        f.writeBytes(tagHeader(frame.size) + frame + ByteArray(audioBytes) { (it % 251).toByte() })
        return f
    }

    /** `ID3` + v2.3 + flags 0 + 同步安全的长度的标签头（10 字节）。 */
    private fun tagHeader(tagSize: Int): ByteArray = byteArrayOf(
        'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
        ((tagSize shr 21) and 0x7F).toByte(), ((tagSize shr 14) and 0x7F).toByte(),
        ((tagSize shr 7) and 0x7F).toByte(), (tagSize and 0x7F).toByte(),
    )

    /** 读出文件里标签声明的大小（不含 10 字节头）。 */
    private fun declaredTagSize(f: File): Int {
        val h = f.readBytes().copyOfRange(0, 10)
        return ((h[6].toInt() and 0x7F) shl 21) or ((h[7].toInt() and 0x7F) shl 14) or
            ((h[8].toInt() and 0x7F) shl 7) or (h[9].toInt() and 0x7F)
    }

    private fun leftOvers(): List<String> =
        dir.listFiles()?.map { it.name }?.filter { it.endsWith(".id3tmp") } ?: emptyList()

    @Test
    fun `带标签的文件：封面进了标签，音频一字不差，目录里不留临时文件`() {
        val f = makeMp3(audioBytes = 300_000)
        val audio = f.readBytes().copyOfRange(10 + 10 + "Lavf58".length, f.length().toInt())

        assertTrue(Id3CoverWriter.writeCover(f, cover, "image/jpeg"))

        assertTrue(Id3CoverWriter.hasApicFrame(f))
        val now = f.readBytes()
        assertContentEquals(audio, now.copyOfRange(10 + declaredTagSize(f), now.size))
        assertEquals(emptyList<String>(), leftOvers())
    }

    @Test
    fun `没有标签的文件：新建标签，音频一字不差`() {
        val f = File(dir, "bare.mp3")
        val audio = ByteArray(200_000) { (it % 251).toByte() }
        f.writeBytes(audio)

        assertTrue(Id3CoverWriter.writeCover(f, cover, "image/jpeg"))

        assertTrue(Id3CoverWriter.hasApicFrame(f))
        val now = f.readBytes()
        assertContentEquals(audio, now.copyOfRange(10 + declaredTagSize(f), now.size))
        assertEquals(emptyList<String>(), leftOvers())
    }

    @Test
    fun `改名被拒（宿主正开着文件）：返回 false，原文件一字不动，临时文件清掉`() {
        val f = makeMp3(audioBytes = 300_000)
        val before = f.readBytes()
        Id3CoverWriter.replaceForTest = { _, _ -> false }

        assertFalse(Id3CoverWriter.writeCover(f, cover, "image/jpeg"))

        assertContentEquals(before, f.readBytes())
        assertFalse(Id3CoverWriter.hasApicFrame(f))
        assertEquals(emptyList<String>(), leftOvers())
    }

    @Test
    fun `改名这一步抛异常：返回 false，原文件一字不动，临时文件清掉`() {
        val f = makeMp3(audioBytes = 100_000)
        val before = f.readBytes()
        Id3CoverWriter.replaceForTest = { _, _ -> throw IOException("模拟：改名时磁盘出错") }

        assertFalse(Id3CoverWriter.writeCover(f, cover, "image/jpeg"))

        assertContentEquals(before, f.readBytes())
        assertEquals(emptyList<String>(), leftOvers())
    }

    @Test
    fun `临时文件写到一半出错：原文件一字不动，不去替换，临时文件清掉`() {
        val f = makeMp3(audioBytes = 100_000)
        val before = f.readBytes()
        var replaced = 0
        Id3CoverWriter.beforeAudioCopyForTest = { throw IOException("模拟：拷音频时磁盘满") }
        Id3CoverWriter.replaceForTest = { _, _ -> replaced++; true }

        assertFalse(Id3CoverWriter.writeCover(f, cover, "image/jpeg"))

        assertContentEquals(before, f.readBytes())
        assertEquals(0, replaced, "临时文件没写完就不该去替换")
        assertEquals(emptyList<String>(), leftOvers())
    }

    @Test
    fun `没有标签的文件写到一半出错：原文件一字不动`() {
        val f = File(dir, "bare.mp3")
        val audio = ByteArray(100_000) { (it % 251).toByte() }
        f.writeBytes(audio)
        Id3CoverWriter.beforeAudioCopyForTest = { throw IOException("模拟：拷音频时磁盘满") }

        assertFalse(Id3CoverWriter.writeCover(f, cover, "image/jpeg"))

        assertContentEquals(audio, f.readBytes())
        assertEquals(emptyList<String>(), leftOvers())
    }

    @Test
    fun `歌词帧走同一条路：改名被拒时原文件一字不动`() {
        val f = makeMp3(audioBytes = 50_000)
        val before = f.readBytes()
        Id3CoverWriter.replaceForTest = { _, _ -> false }

        assertFalse(Id3CoverWriter.writeLyrics(f, "[00:01.00]测试"))

        assertContentEquals(before, f.readBytes())
        assertEquals(emptyList<String>(), leftOvers())
    }
}
