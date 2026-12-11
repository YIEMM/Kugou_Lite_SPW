package cn.spw.kugou.lite.sidecar

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 「音频文件里有没有内嵌封面」的统一入口（TDD，4c）。
 *
 * ## 背景
 *
 * 4b 的 `coverRefreshable` 用 `Id3CoverWriter.hasApicFrame` 判断，而它只认 `ID3` 文件头：
 * FLAC 以 `fLaC` 开头，对它恒为 false。于是 FLAC 在空占位重建路径上既不等宿主、
 * 也不重读、也不探测 —— 而重建是托管加载、宿主不读封面，封面永远是占位。
 * 用户曲库几乎全是无损，所以这是阻断性缺陷。
 *
 * 两种格式的封面位置不同：MP3 是 ID3 的 APIC 帧；FLAC 是 METADATA_BLOCK 链里
 * type = 6 的 PICTURE 块，而且它在块链里的位置不固定，必须遍历全部块：
 * 插件自己的 `FlacTagWriter.writeTags` 把缺失的 PICTURE 补在末尾，随后若还要补
 * 歌词、且原文件没有 VORBIS_COMMENT，歌词块会排在 PICTURE **之后**。
 */
class EmbeddedCoverTest {

    private lateinit var dir: File

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)

    @BeforeTest
    fun setUp() {
        dir = java.nio.file.Files.createTempDirectory("embedded-cover").toFile()
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** METADATA_BLOCK：类型 + 块体（不含 4 字节头）。 */
    private class Block(val type: Int, val body: ByteArray)

    private fun streamInfo() = Block(0, ByteArray(34))
    private fun picture() = Block(6, FlacTagWriter.buildPicture(jpeg, "image/jpeg"))
    private fun vorbisComment() = Block(4, FlacTagWriter.buildVorbisComment(mapOf("LYRICS" to "[00:01.00]测试")))
    private fun padding(size: Int = 16) = Block(1, ByteArray(size))

    /** 最小合法 FLAC：`fLaC` + 给定的块链（last 标志打在最后一个块上）+ 给定的尾部字节。 */
    private fun flac(name: String, blocks: List<Block>, tail: ByteArray = "AUDIO_DATA_PLACEHOLDER".toByteArray(Charsets.US_ASCII)): File {
        val f = File(dir, name)
        java.io.ByteArrayOutputStream().use { out ->
            out.write("fLaC".toByteArray(Charsets.US_ASCII))
            blocks.forEachIndexed { i, b ->
                val len = b.body.size
                // 块头 4 字节：1 位 last 标志 + 7 位类型 + 24 位长度
                out.write((if (i == blocks.lastIndex) 0x80 else 0x00) or b.type)
                out.write(len shr 16 and 0xFF)
                out.write(len shr 8 and 0xFF)
                out.write(len and 0xFF)
                out.write(b.body)
            }
            out.write(tail)
            f.writeBytes(out.toByteArray())
        }
        return f
    }

    private fun flac(name: String, vararg blocks: Block): File = flac(name, blocks.toList())

    /** 一个只有 TSSE 帧、没有 APIC 的 ID3v2.3 标签 + 假音频。 */
    private fun mp3WithoutApic(name: String): File {
        val f = File(dir, name)
        val body = "Lavf58".toByteArray(Charsets.ISO_8859_1)
        val frame = ByteArray(10 + body.size)
        "TSSE".toByteArray(Charsets.ISO_8859_1).copyInto(frame)
        frame[6] = ((body.size shr 8) and 0xFF).toByte()
        frame[7] = (body.size and 0xFF).toByte()
        body.copyInto(frame, 10)
        java.io.ByteArrayOutputStream().use { out ->
            val tagSize = frame.size
            out.write("ID3".toByteArray(Charsets.ISO_8859_1))
            out.write(3); out.write(0); out.write(0)
            out.write(((tagSize shr 21) and 0x7F))
            out.write(((tagSize shr 14) and 0x7F))
            out.write(((tagSize shr 7) and 0x7F))
            out.write((tagSize and 0x7F))
            out.write(frame)
            out.write(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0, 0, 0))
            f.writeBytes(out.toByteArray())
        }
        return f
    }

    @Test
    fun `MP3 有 APIC 帧时有内嵌封面`() {
        val f = File(dir, "with-apic.mp3")
        f.writeBytes(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0, 0, 0))
        assertTrue(Id3CoverWriter.writeCover(f, jpeg, "image/jpeg"), "前置条件：封面要写进去")

        assertTrue(EmbeddedCover.hasEmbeddedCover(f))
    }

    @Test
    fun `MP3 没有 APIC 帧时没有内嵌封面`() {
        // 有 ID3 标签、有别的帧，就是没有 APIC
        assertFalse(EmbeddedCover.hasEmbeddedCover(mp3WithoutApic("no-apic.mp3")))

        // 完全没有标签的裸音频也一样
        val raw = File(dir, "raw.mp3")
        raw.writeBytes(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0, 0, 0))
        assertFalse(EmbeddedCover.hasEmbeddedCover(raw))
    }

    @Test
    fun `FLAC 有 PICTURE 块时有内嵌封面`() {
        val f = flac("with-picture.flac", streamInfo())
        assertTrue(FlacTagWriter.writeTags(f, picture = jpeg, mime = "image/jpeg", lyrics = null), "前置条件：封面要写进去")

        assertTrue(
            EmbeddedCover.hasEmbeddedCover(f),
            "FLAC 以 fLaC 开头，只认 ID3 的判定对它恒为 false —— 这正是 4c 要修的缺陷",
        )
    }

    @Test
    fun `FLAC 没有 PICTURE 块时没有内嵌封面`() {
        assertFalse(EmbeddedCover.hasEmbeddedCover(flac("bare.flac", streamInfo())))

        // 有歌词块不等于有封面
        assertFalse(EmbeddedCover.hasEmbeddedCover(flac("lyrics-only.flac", streamInfo(), vorbisComment())))
    }

    @Test
    fun `PICTURE 不在块链末尾时也能找到`() {
        // 块链必须遍历完：PICTURE 后面还挂着别的块时，只看末尾会漏掉
        val f = flac(
            "picture-in-middle.flac",
            streamInfo(),
            vorbisComment(),
            picture(),
            padding(),
        )
        assertTrue(EmbeddedCover.hasEmbeddedCover(f))
    }

    @Test
    fun `非音频、空文件、不存在的文件都按没有封面处理`() {
        val text = File(dir, "notes.txt")
        text.writeText("这不是音频")
        assertFalse(EmbeddedCover.hasEmbeddedCover(text))

        val empty = File(dir, "empty.flac")
        empty.writeBytes(ByteArray(0))
        assertFalse(EmbeddedCover.hasEmbeddedCover(empty))

        assertFalse(EmbeddedCover.hasEmbeddedCover(File(dir, "missing.flac")))
    }

    @Test
    fun `块链被截断时按没有封面处理且不抛`() {
        // 块头声明的长度超出文件：这个块不完整，封面不可用
        val f = File(dir, "truncated.flac")
        java.io.ByteArrayOutputStream().use { out ->
            out.write("fLaC".toByteArray(Charsets.US_ASCII))
            out.write(0x00); out.write(0x00); out.write(0x00); out.write(0x22) // STREAMINFO，非最后
            out.write(ByteArray(34))
            out.write(0x06); out.write(0x7F); out.write(0xFF); out.write(0xFF) // PICTURE，长度远超文件
            out.write(ByteArray(8))
            f.writeBytes(out.toByteArray())
        }
        assertFalse(EmbeddedCover.hasEmbeddedCover(f))
    }

    @Test
    fun `带 last 标志的块之后就不再当块链解析`() {
        // 块链到 last 标志为止；后面的音频帧里碰巧出现 06 00 00 00 02 也不算 PICTURE
        val f = flac(
            "audio-looks-like-picture.flac",
            listOf(streamInfo()),
            tail = byteArrayOf(0x06, 0x00, 0x00, 0x02, 0x11, 0x22, 0x33),
        )
        assertFalse(EmbeddedCover.hasEmbeddedCover(f))
    }

    @Test
    fun `读文件时抛异常也按没有封面处理，不向外抛`() {
        val explosive = object : File(dir, "boom.flac") {
            override fun isFile(): Boolean = error("读文件头时出错")
        }
        assertFalse(EmbeddedCover.hasEmbeddedCover(explosive))
    }

    @Test
    fun `与 FlacTagReader 的块链解析结论一致`() {
        // 自己走块头是为了不把整个文件读进内存（见 EmbeddedCover 的说明）；
        // 这里用现有的整文件解析对照，确保两边对块链的理解相同。
        val files = listOf(
            flac("a.flac", streamInfo()),
            flac("b.flac", streamInfo(), vorbisComment()),
            flac("c.flac", streamInfo(), vorbisComment(), picture(), padding()),
            flac("d.flac", streamInfo(), picture(), padding(), vorbisComment()),
            // PICTURE 前后都有别的块
            flac("e.flac", streamInfo(), Block(3, ByteArray(18)), vorbisComment(), padding(), picture()),
            // 插件写入器的产出：缺失的 PICTURE 补在末尾，随后补的歌词块排在它之后
            flac("g.flac", streamInfo(), Block(3, ByteArray(18)), picture(), vorbisComment()),
            flac("f.flac", streamInfo(), padding(), Block(127, ByteArray(4))),
        )
        for (f in files) {
            val fromReader = FlacTagReader.readBlocks(f).any { it.type == 6 }
            assertEquals(fromReader, EmbeddedCover.hasEmbeddedCover(f), f.name)
        }
        // 其中至少有一个是「有封面」，否则上面的对照是空话
        assertTrue(files.any { FlacTagReader.readBlocks(it).any { b -> b.type == 6 } })
    }
}
