package cn.spw.kugou.lite.sidecar

import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ID3v2.2 标签的封面 / 歌词写入（T-D②）：整标签升到 v2.3。
 *
 * ## 根因
 *
 * v2.2 的封面帧叫 `PIC`。旧实现两处口径不一致：`hasApicFrame` 把 PIC 算作「已有封面」，
 * 而 `writeCover` 一看是 v2.2 就放弃（帧头是 3 字符帧名 + 3 字节帧长，按 v2.3 重写等于把标签写坏）。
 * 于是没有 PIC 的 v2.2 文件永远写不进封面。
 *
 * ## 方案
 *
 * 不「保留 v2.2 标签、再另加一个 v2.3 标签」—— 那样文件里有两个 ID3 头，宿主的 jaudiotagger
 * 只读第一个，新写的等于没写。改成在**需要写封面或歌词**时把整个标签升到 v2.3：帧名按规范对照表
 * 换成 4 字符，文本帧体原样；PIC 的「3 字符图片格式」换成 MIME。升级后的标签走既有的 v2.3
 * 写入路径（临时文件 + 整体替换），任何一步失败原文件不动。
 */
class Id3v22CoverTest {

    @AfterTest
    fun cleanUp() {
        Id3CoverWriter.replaceForTest = null
        Id3CoverWriter.beforeAudioCopyForTest = null
    }

    /** 假音频（标签之后的全部字节），夹带 0xFF 字节考验边界。 */
    private val audio = byteArrayOf(
        0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00,
        0xFF.toByte(), 0xFF.toByte(), 0x12, 0x34, 0x56, 0x78,
    )

    /** 假 JPEG：体积超过 127 字节，保证帧长编码不是平凡情形。 */
    private val cover = ByteArray(300) { (it and 0x7F).toByte() }.also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[2] = 0xFF.toByte()
    }

    private val jpegApicBody: ByteArray get() =
        byteArrayOf(0) + "image/jpeg".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, 3, 0) + cover

    private fun temp(vararg parts: ByteArray): File = File.createTempFile("id3v22", ".mp3").also {
        it.deleteOnExit()
        it.writeBytes(concat(*parts))
    }

    // ------------------------------------------------------------ 纯转换

    @Test
    fun `纯转换：TT2+TYE+PIC 的最小 v2_2 标签输出合法 v2_3`() {
        val title = byteArrayOf(0) + "Hello".toByteArray(Charsets.ISO_8859_1)
        val year = byteArrayOf(0) + "1999".toByteArray(Charsets.ISO_8859_1)
        val out = Id3CoverWriter.upgradeV22ToV23(
            tag22(frame22("TT2", title), frame22("TYE", year), frame22("PIC", picBody(cover)))
        )

        val t = readTag(out)
        assertEquals(3, t.major, "必须升到 v2.3")
        assertEquals(0, t.flags, "v2.2 的标志位不带到 v2.3")
        assertEquals(out.size - 10, t.declaredSize, "标签头声明的大小必须与实际帧区一致")
        assertEquals(listOf("TIT2", "TYER", "APIC"), t.frames.map { it.id })
        assertContentEquals(title, t.frames[0].body, "文本帧体原样")
        assertContentEquals(year, t.frames[1].body, "年份字符串原样放进 TYER")
        assertContentEquals(jpegApicBody, t.frames[2].body)
        assertEquals(0, t.tail.size, "纯函数只产出标签本身")
    }

    @Test
    fun `纯转换的结果能被既有解析器读出，帧名真的是 APIC`() {
        val out = Id3CoverWriter.upgradeV22ToV23(tag22(frame22("TT2", ByteArray(40)), frame22("PIC", picBody(cover))))
        assertTrue(Id3CoverWriter.hasApicFrame(temp(out, audio)))
        // hasApicFrame 对 v2.2 的 PIC 也放行，所以还要单独钉住版本与帧名
        val t = readTag(out)
        assertEquals(3, t.major, "必须是 v2.3 标签")
        assertEquals(listOf("TIT2", "APIC"), t.frames.map { it.id }, "帧名必须是 APIC，不能还是 PIC")
    }

    @Test
    fun `纯转换：其余帧按规范对照表映射，帧体原样`() {
        val text = linkedMapOf(
            "TP1" to "TPE1", "TP2" to "TPE2", "TP3" to "TPE3", "TP4" to "TPE4", "TPA" to "TPOS",
            "TAL" to "TALB", "TRK" to "TRCK", "TRC" to "TSRC", "TCO" to "TCON", "TPB" to "TPUB",
            "TT1" to "TIT1", "TT3" to "TIT3", "TXT" to "TEXT", "TXX" to "TXXX", "TDA" to "TDAT",
            "TOR" to "TORY", "TRD" to "TRDA", "TSS" to "TSSE", "TEN" to "TENC",
        )
        val bodies = text.keys.map { id -> id to ByteArray(5 + id.length) { (it * 7).toByte() } }
        val comBody = byteArrayOf(0) + "eng".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + "hi".toByteArray(Charsets.ISO_8859_1)
        val ultBody = byteArrayOf(1, 0, 0) + "chi".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, 0) + "词".toByteArray(Charsets.UTF_16)
        val urlBody = "http://example.com/a".toByteArray(Charsets.ISO_8859_1)
        val extra = listOf("COM" to comBody, "ULT" to ultBody, "WAF" to urlBody, "CNT" to ByteArray(4))

        val out = Id3CoverWriter.upgradeV22ToV23(
            tag22(*bodies.map { frame22(it.first, it.second) }.toTypedArray(), *extra.map { frame22(it.first, it.second) }.toTypedArray())
        )

        val t = readTag(out)
        assertEquals(3, t.major)
        assertEquals(text.values + listOf("COMM", "USLT", "WOAF", "PCNT"), t.frames.map { it.id })
        bodies.forEachIndexed { i, (id, body) -> assertContentEquals(body, t.frames[i].body, id) }
        assertContentEquals(comBody, t.frames[bodies.size].body)
        assertContentEquals(ultBody, t.frames[bodies.size + 1].body)
        assertContentEquals(urlBody, t.frames[bodies.size + 2].body)
        assertContentEquals(ByteArray(4), t.frames[bodies.size + 3].body)
    }

    @Test
    fun `纯转换：PIC 的格式串换成 MIME，UTF-16 描述按双字节对齐找终止符`() {
        // UTF-16 描述「一」(U+4E00)：低字节是 00。这里断言的是按 APIC 布局拆出来的字段 ——
        // 描述、图片各是哪些字节。说明：这个用例杀不掉「按单字节找终止符」的变异，因为
        // 描述 + 终止符 + 图片是同一段字节原样重排，切点不同输出相同（等价变异，见实现处注释）。
        val descUtf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x4E, 0x00, 0x00, 0x00)
        val out = Id3CoverWriter.upgradeV22ToV23(
            tag22(
                frame22("PIC", picBody(cover, format = "PNG")),
                frame22("PIC", picBody(cover, format = "BMP", type = 0)),
                frame22("PIC", picBody(cover, format = "PNG", encoding = 1, description = descUtf16))
            )
        )

        val t = readTag(out)
        assertEquals(listOf("APIC", "APIC", "APIC"), t.frames.map { it.id })
        assertContentEquals(byteArrayOf(0) + "image/png".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, 3, 0) + cover, t.frames[0].body)
        assertContentEquals(byteArrayOf(0) + "image/bmp".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, 0, 0) + cover, t.frames[1].body)

        // 第三个帧不能只比整段字节：描述 + 终止符 + 图片只是原样重排，终止符切错了整段字节也一样。
        // 要按 APIC 的布局把字段拆开，看图片到底从哪个字节开始 —— 切错的后果是图片开头被塞进「A」和两个 0。
        val utf16 = Apic.parse(t.frames[2].body)
        assertEquals(1, utf16.encoding)
        assertEquals("image/png", utf16.mime)
        assertEquals(3, utf16.pictureType)
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x4E, 0x00), utf16.description, "描述是「一」，在双字节边界上结束")
        assertContentEquals(cover, utf16.image, "图片数据必须一字节不差")
    }

    @Test
    fun `纯转换：无法识别的帧丢弃，不抛异常`() {
        // ZZZ 不是 v2.2 帧；EQU→EQUA、BUF→RBUF、POP→POPM 的帧体布局与 v2.3 不同（宿主解析 EQUA / RBUF
        // 直接抛异常，POPM 的播放次数定长变变长），不能原样搬；CRM 是加密帧
        val link = byteArrayOf(0x54, 0x54, 0x32, 0) // LNK 实测帧体与 v2.3 的 LINK 相同，应当保留
        val out = Id3CoverWriter.upgradeV22ToV23(
            tag22(
                frame22("ZZZ", ByteArray(9) { 0x55 }),
                frame22("TT2", byteArrayOf(0, 0x41)),
                frame22("EQU", ByteArray(4)),
                frame22("BUF", ByteArray(3)),
                frame22("POP", byteArrayOf(0x61, 0x40, 0x62, 0, 0, 0, 0, 5)),
                frame22("CRM", byteArrayOf(0)),
                frame22("LNK", link),
            )
        )

        val t = readTag(out)
        assertEquals(3, t.major)
        assertEquals(listOf("TIT2", "LINK"), t.frames.map { it.id })
        assertContentEquals(link, t.frames[1].body)
    }

    @Test
    fun `纯转换：不是 v2_2 标签或带压缩标志时抛参数异常，交给上层放弃`() {
        assertFailsWith<IllegalArgumentException> {
            Id3CoverWriter.upgradeV22ToV23("ID3".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(3, 0, 0, 0, 0, 0, 5))
        }
        // v2.2 的 0x40 是「整标签压缩」，没有定义解压方法
        assertFailsWith<IllegalArgumentException> {
            Id3CoverWriter.upgradeV22ToV23(tag22(frame22("TT2", byteArrayOf(0, 0x41)), flags = 0x40))
        }
    }

    // ------------------------------------------------------------ 端到端

    @Test
    fun `端到端：v2_2 文件写封面后整标签升到 v2_3，APIC 可读，音频一字节不差`() {
        val f = temp(
            tag22(frame22("TT2", byteArrayOf(0, 72, 105)), frame22("TYE", byteArrayOf(0, 0x39, 0x39)), padding = 12),
            audio,
        )

        assertTrue(Id3CoverWriter.writeCover(f, cover, "image/jpeg"), "v2.2 没有封面时要升级后写入")

        assertTrue(Id3CoverWriter.hasApicFrame(f), "写入后必须识别到 APIC，否则每次播放都重写文件")
        val t = readTag(f.readBytes())
        assertEquals(3, t.major)
        assertEquals(listOf("TIT2", "TYER", "APIC"), t.frames.map { it.id })
        assertContentEquals(byteArrayOf(0, 72, 105), t.frames[0].body)
        assertContentEquals(byteArrayOf(0, 0x39, 0x39), t.frames[1].body)
        assertContentEquals(jpegApicBody, t.frames[2].body)
        assertContentEquals(audio, t.tail, "音频帧字节不变")
    }

    @Test
    fun `端到端：含未知帧的 v2_2 标签不抛异常，其余帧照常升级`() {
        val f = temp(
            tag22(frame22("ZZZ", ByteArray(9) { 0x55 }), frame22("TT2", byteArrayOf(0, 0x41)), frame22("EQU", ByteArray(4))),
            audio,
        )

        assertTrue(Id3CoverWriter.writeCover(f, cover, "image/jpeg"))

        val t = readTag(f.readBytes())
        assertEquals(3, t.major)
        assertEquals(listOf("TIT2", "APIC"), t.frames.map { it.id })
        assertContentEquals(audio, t.tail)
    }

    @Test
    fun `端到端：写歌词同样触发升级，重复写不再改文件`() {
        val f = temp(tag22(frame22("TT2", byteArrayOf(0, 0x41)), frame22("PIC", picBody(cover))), audio)

        assertTrue(Id3CoverWriter.writeLyrics(f, "[00:01.00]第一句"))

        val once = f.readBytes()
        val t = readTag(once)
        assertEquals(3, t.major)
        assertEquals(listOf("TIT2", "APIC", "USLT"), t.frames.map { it.id })
        assertContentEquals(jpegApicBody, t.frames[1].body)
        assertContentEquals(audio, t.tail)

        assertTrue(Id3CoverWriter.writeLyrics(f, "[00:01.00]第一句"))
        assertContentEquals(once, f.readBytes(), "已有 USLT 就不重复写")
    }

    @Test
    fun `端到端：v2_2 自带 PIC 时算已有封面，文件一字节不动`() {
        val f = temp(tag22(frame22("PIC", picBody(cover))), audio)
        val before = f.readBytes()

        assertTrue(Id3CoverWriter.hasApicFrame(f), "对宿主而言 PIC 本来就显示得出来")
        assertTrue(Id3CoverWriter.writeCover(f, cover, "image/jpeg"))
        assertContentEquals(before, f.readBytes())
    }

    @Test
    fun `端到端：升级写回失败时原文件一字节不动`() {
        val f = temp(tag22(frame22("TT2", byteArrayOf(0, 0x41))), audio)
        val before = f.readBytes()
        Id3CoverWriter.replaceForTest = { _, _ -> false }

        assertFalse(Id3CoverWriter.writeCover(f, cover, "image/jpeg"))
        assertContentEquals(before, f.readBytes())
        assertTrue(
            f.parentFile.listFiles()!!.none { it != f && it.name.startsWith(f.name) },
            "临时文件要清掉",
        )
    }

    @Test
    fun `端到端：v2_2 标签带压缩或 unsync 标志时不升级，文件一字节不动`() {
        val f = temp(tag22(frame22("TT2", byteArrayOf(0, 0x41)), flags = 0x40), audio)
        val before = f.readBytes()

        assertFalse(Id3CoverWriter.writeCover(f, cover, "image/jpeg"))
        assertContentEquals(before, f.readBytes())
    }

    // ------------------------------------------------------------ 夹具

    private class F(val id: String, val body: ByteArray)

    /** 按 ID3v2.3 规范拆开的 APIC 帧体。 */
    private class Apic(val encoding: Int, val mime: String, val pictureType: Int, val description: ByteArray, val image: ByteArray) {
        companion object {
            fun parse(b: ByteArray): Apic {
                val encoding = b[0].toInt()
                var mimeEnd = 1
                while (b[mimeEnd] != 0.toByte()) mimeEnd++
                val mime = String(b, 1, mimeEnd - 1, Charsets.ISO_8859_1)
                val type = b[mimeEnd + 1].toInt()
                val wide = encoding == 1
                var d = mimeEnd + 2
                val step = if (wide) 2 else 1
                while (d + step <= b.size) {
                    if ((0 until step).all { b[d + it] == 0.toByte() }) break
                    d += step
                }
                return Apic(encoding, mime, type, b.copyOfRange(mimeEnd + 2, d), b.copyOfRange(d + step, b.size))
            }
        }
    }

    private class Tag(
        val major: Int,
        val flags: Int,
        /** 标签头里声明的大小。 */
        val declaredSize: Int,
        val frames: List<F>,
        /** 标签之后的全部字节，正常情况下就是音频。 */
        val tail: ByteArray,
    )

    private fun syncsafe(n: Int) = byteArrayOf(
        ((n ushr 21) and 0x7F).toByte(), ((n ushr 14) and 0x7F).toByte(),
        ((n ushr 7) and 0x7F).toByte(), (n and 0x7F).toByte(),
    )

    private fun be24(n: Int) = byteArrayOf(((n ushr 16) and 0xFF).toByte(), ((n ushr 8) and 0xFF).toByte(), (n and 0xFF).toByte())

    /** ID3v2.2 帧：3 字符帧名 + 3 字节大端长度，没有标志位。 */
    private fun frame22(id: String, body: ByteArray) = id.toByteArray(Charsets.ISO_8859_1) + be24(body.size) + body

    /** v2.2 PIC 帧体：encoding(1) + 图片格式(3) + 图片类型(1) + 描述（含终止符）+ 图片数据。 */
    private fun picBody(
        data: ByteArray,
        format: String = "JPG",
        type: Int = 3,
        description: ByteArray = byteArrayOf(0),
        encoding: Int = 0,
    ): ByteArray = byteArrayOf(encoding.toByte()) + format.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(type.toByte()) + description + data

    /** ID3v2.2 标签：头 + 各帧 + 填充。 */
    private fun tag22(vararg frames: ByteArray, flags: Int = 0, padding: Int = 0): ByteArray {
        val payload = concat(*frames) + ByteArray(padding)
        return "ID3".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(2, 0, flags.toByte()) + syncsafe(payload.size) + payload
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun syncsafeAt(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0x7F) shl 21) or ((b[i + 1].toInt() and 0x7F) shl 14) or
            ((b[i + 2].toInt() and 0x7F) shl 7) or (b[i + 3].toInt() and 0x7F)

    private fun be32At(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) shl 24) or ((b[i + 1].toInt() and 0xFF) shl 16) or
            ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)

    /** 按规范读一个 v2.3 标签：帧长大端；帧区之后的全部是音频。 */
    private fun readTag(bytes: ByteArray): Tag {
        assertEquals("ID3", String(bytes, 0, 3, Charsets.ISO_8859_1), "必须是 ID3 标签")
        val major = bytes[3].toInt() and 0xFF
        val flags = bytes[5].toInt() and 0xFF
        val size = syncsafeAt(bytes, 6)
        val end = minOf(10 + size, bytes.size)
        val frames = ArrayList<F>()
        var pos = 10
        while (pos + 10 <= end) {
            if (bytes[pos] == 0.toByte()) break
            val id = String(bytes, pos, 4, Charsets.ISO_8859_1)
            val len = be32At(bytes, pos + 4)
            if (len < 0 || pos + 10 + len > end) {
                frames += F("$id(越界:$len)", ByteArray(0))
                break
            }
            frames += F(id, bytes.copyOfRange(pos + 10, pos + 10 + len))
            pos += 10 + len
        }
        return Tag(major, flags, size, frames, bytes.copyOfRange(end, bytes.size))
    }
}
