package cn.spw.kugou.lite.sidecar

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [Id3CoverWriter] 对 ID3v2.4 / v2.2 标签的处理（2026-12-12，交接文档遗留缺陷 probe06）。
 *
 * v2.2 部分的契约在 2026-12-19 变过（T-D②）：以前「整个跳过」，现在需要写封面 / 歌词时
 * 先整标签升到 v2.3。升级本身的细节见 Id3v22CoverTest，这里只留两条端到端用例。
 *
 * 旧实现只认 ID3v2.3 一种帧头：帧长一律按 32 位大端读、帧区从第 10 字节开始、
 * 不认 unsynchronisation。拿它改 v2.4 标签的后果是「把用户的标签写坏」：
 *
 * - v2.4 的帧长是 syncsafe：200 字节编码成 `00 00 01 48`，按大端读成 328 ——
 *   后面的帧全部错位，`hasApicFrame` 识别不到已有封面（每次播放都重写文件），
 *   重写时原帧又按错的边界「保留」，标题 / 歌手帧被截烂；
 * - 扩展头被当成一帧、页脚被当成音频的一部分；
 * - 做过 unsync 的标签里 `FF 00` 被原样保留，还原时多出一堆 0x00。
 *
 * 本文件的测试用一个按规范写的读取器核对：**原帧逐字节保留、音频一字节不差**。
 */
class Id3CoverWriterV24Test {

    /** 假音频：夹带 0xFF 字节，专门考验「页脚 / unsync 还原」的边界。 */
    private val audio = byteArrayOf(
        0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00,
        0xFF.toByte(), 0xFF.toByte(), 0x12, 0x34, 0x56, 0x78,
    )

    /** 假 JPEG：体积超过 127 字节，保证 syncsafe 与大端编码不同。 */
    private fun cover(): ByteArray = ByteArray(300) { (it and 0x7F).toByte() }.also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[2] = 0xFF.toByte()
    }

    private fun temp(vararg parts: ByteArray): File {
        val f = File.createTempFile("id3v24", ".mp3")
        f.deleteOnExit()
        f.writeBytes(concat(*parts))
        return f
    }

    // ============================================================ v2.4 读取

    @Test
    fun `v2_4 标签追加封面：原帧逐字节保留，版本仍是 2_4`() {
        // 两个都超过 127 字节的文本帧：syncsafe 与大端编码一定不同
        val tit2 = byteArrayOf(1) + "你好，世界".toByteArray(Charsets.UTF_16) + ByteArray(200) { 0x41 }
        val tpe1 = ByteArray(300) { (0x30 + it % 10).toByte() }
        val f = temp(
            tag(4, 0, frame24("TIT2", tit2), frame24("TPE1", tpe1), padding = 16),
            audio,
        )

        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))

        val t = assertNotNull(readTag(f))
        assertEquals(4, t.major, "必须保留原标签的主版本号")
        assertEquals(0, t.flags)
        assertEquals(listOf("TIT2", "TPE1", "APIC"), t.frames.map { it.id })
        assertContentEquals(tit2, t.frames[0].body)
        assertContentEquals(tpe1, t.frames[1].body)
        assertContentEquals(audio, t.tail, "音频数据必须一字节不差")
        assertEquals(10 + t.declaredSize.toLong() + audio.size, f.length(), "帧区之外不该再有填充 / 页脚")

        assertTrue(Id3CoverWriter.hasApicFrame(f))
        // 幂等：第二次写不动文件
        val size = f.length()
        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))
        assertEquals(size, f.length(), "已有 APIC 时不应重写")
    }

    @Test
    fun `v2_4 原有的 APIC 能被识别`() {
        val existing = byteArrayOf(0, 'J'.code.toByte(), 'P'.code.toByte(), 'G'.code.toByte(), 0) +
            ByteArray(400) { 0x55 }
        val f = temp(tag(4, 0, frame24("TIT2", ByteArray(200) { 0x41 }), frame24("APIC", existing)), audio)
        assertTrue(Id3CoverWriter.hasApicFrame(f), "v2.4 的 APIC 必须被识别，否则每次播放都重写文件")
        // 识别到了就不该再写一个
        val size = f.length()
        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))
        assertEquals(size, f.length())
    }

    @Test
    fun `v2_4 带扩展头与页脚：原帧保留、音频不差、扩展头与页脚被清掉`() {
        val tit2 = ByteArray(500) { (0x41 + it % 26).toByte() }
        // v2.4 扩展头：整体长度（含自身，syncsafe）+ 标志字节数 + 标志
        val ext = syncsafe(6) + byteArrayOf(1, 0)
        val f = temp(
            tag(4, 0x40 or 0x10, frame24("TIT2", tit2), ext = ext, footer = true),
            audio,
        )
        assertEquals(listOf("TIT2"), assertNotNull(readTag(f)).frames.map { it.id }, "测试夹具本身要先合法")

        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))

        val t = assertNotNull(readTag(f))
        assertEquals(4, t.major)
        assertEquals(0, t.flags and (0x40 or 0x10), "扩展头 / 页脚标志必须清掉：$t.flags")
        assertEquals(listOf("TIT2", "APIC"), t.frames.map { it.id })
        assertContentEquals(tit2, t.frames[0].body)
        assertContentEquals(audio, t.tail, "页脚不是音频：去掉之后音频必须与原来一字节不差")
    }

    @Test
    fun `v2_4 帧级 unsynchronisation 的帧被还原并清掉标志`() {
        // 原始帧体 [01 FF FB 41 FF 00 42]，做过 unsync 之后是 [01 FF 00 FB 41 FF 00 00 42]
        val plain = byteArrayOf(1, 0xFF.toByte(), 0xFB.toByte(), 0x41, 0xFF.toByte(), 0x00, 0x42)
        val f = temp(
            tag(
                4,
                0x80,
                frame24("TIT2", unsync(plain), flags = 0x02),
                frame24("TPE1", ByteArray(200) { 0x42 }),
            ),
            audio,
        )

        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))

        val t = assertNotNull(readTag(f))
        assertEquals(0, t.flags and 0x80, "整标签 unsync 标志必须清掉")
        assertEquals(listOf("TIT2", "TPE1", "APIC"), t.frames.map { it.id })
        assertContentEquals(plain, t.frames[0].body, "帧体必须还原成 unsync 之前的样子")
        assertEquals(0, t.frames[0].flags and 0x02, "帧级 unsync 标志必须清掉")
        assertContentEquals(ByteArray(200) { 0x42 }, t.frames[1].body)
        assertContentEquals(audio, t.tail)
    }

    @Test
    fun `v2_4 带数据长度指示的帧原样保留`() {
        // 数据长度指示（标志 0x01）：帧体开头 4 字节 syncsafe 长度
        val data = ByteArray(180) { 0x5A }
        val body = syncsafe(data.size) + data
        val f = temp(tag(4, 0, frame24("TXXX", body, flags = 0x01), frame24("TPE1", ByteArray(150) { 0x42 })), audio)

        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))

        val t = assertNotNull(readTag(f))
        assertEquals(listOf("TXXX", "TPE1", "APIC"), t.frames.map { it.id })
        assertEquals(0x01, t.frames[0].flags)
        assertContentEquals(body, t.frames[0].body)
    }

    @Test
    fun `帧长按大端写的非规范 v2_4 也能正确读取`() {
        // 个别工具写 v2.4 头，帧长却按 v2.3 的大端写。按规范读会错位，必须能自适应。
        val tit2 = ByteArray(300) { (0x41 + it % 26).toByte() }
        val tpe1 = ByteArray(400) { 0x55 }
        val f = temp(tag(4, 0, frame24BE("TIT2", tit2), frame24BE("TPE1", tpe1)), audio)

        assertFalse(Id3CoverWriter.hasApicFrame(f), "夹具里没有封面")
        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))
        val t = assertNotNull(readTag(f))
        // 写出来的是规范 v2.4：非规范的帧长被纠正成 syncsafe，帧体原样
        assertEquals(listOf("TIT2", "TPE1", "APIC"), t.frames.map { it.id })
        assertContentEquals(tit2, t.frames[0].body)
        assertContentEquals(tpe1, t.frames[1].body)
        assertContentEquals(audio, t.tail)
    }

    @Test
    fun `帧长按大端写的非规范 v2_4 里的 APIC 也算已有封面`() {
        val existing = ByteArray(400) { 0x55 }
        val f = temp(tag(4, 0, frame24BE("TIT2", ByteArray(300) { 0x41 }), frame24BE("APIC", existing)), audio)
        assertTrue(Id3CoverWriter.hasApicFrame(f), "非规范 v2.4 的 APIC 也应被识别")
        val size = f.length()
        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))
        assertEquals(size, f.length(), "已有封面就不该重写")
    }

    // ============================================================ v2.3 unsync

    @Test
    fun `v2_3 标签级 unsynchronisation 的帧被还原`() {
        // v2.3：unsync 作用在整个帧区（含帧头）。构造一个帧长末字节恰好是 0xFF、
        // 标志字节是 0xE0 的帧 —— 这时帧头里也会被插进一个 0x00。
        val body = ByteArray(255) { (0x30 + it % 40).toByte() }.also {
            it[3] = 0xFF.toByte(); it[4] = 0xE0.toByte()
        }
        val frame = frame23("TIT2", body, flags = 0xE000)
        val f = temp(tag(3, 0x80, unsync(frame), padding = 8), audio)

        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))

        val t = assertNotNull(readTag(f))
        assertEquals(3, t.major)
        assertEquals(0, t.flags and 0x80)
        assertEquals(listOf("TIT2", "APIC"), t.frames.map { it.id })
        assertContentEquals(body, t.frames[0].body, "帧长末字节的 FF 之后被插入的 0x00 必须去掉")
        assertEquals(0xE000, t.frames[0].flags, "原帧标志必须保留")
        assertContentEquals(audio, t.tail)
    }

    // ============================================================ v2.2

    @Test
    fun `v2_2 标签写封面：整标签升到 v2_3，原文本帧保留，音频一字节不差`() {
        // 2026-12-19 起的契约（T-D②）：以前 v2.2 整个跳过、如实返回失败，代价是没有 PIC 的 v2.2 文件
        // 永远写不进封面。现在先整标签升到 v2.3 再写。
        val title = byteArrayOf(0) + "Hello".toByteArray(Charsets.ISO_8859_1)
        val artist = byteArrayOf(0) + "Someone".toByteArray(Charsets.ISO_8859_1)
        val f = temp(tag(2, 0, frame22("TT2", title), frame22("TP1", artist), padding = 12), audio)

        assertFalse(Id3CoverWriter.hasApicFrame(f), "前置条件：没有封面")
        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"), "v2.2 没有封面时要升级后写入")

        assertTrue(Id3CoverWriter.hasApicFrame(f), "写入后必须识别到 APIC，否则每次播放都重写文件")
        val t = assertNotNull(readTag(f))
        assertEquals(3, t.major, "必须是 v2.3 标签")
        assertEquals(listOf("TIT2", "TPE1", "APIC"), t.frames.map { it.id })
        assertContentEquals(title, t.frames[0].body, "文本帧体原样")
        assertContentEquals(artist, t.frames[1].body, "文本帧体原样")
        assertContentEquals(audio, t.tail, "音频一字节不差")
    }

    @Test
    fun `v2_2 标签升不了级时整体放弃，文件一字节不动`() {
        // v2.2 的 0x40 是「整标签压缩」，规范没有定义解压方法：这时不能碰文件。
        val original = tag(2, 0x40, frame22("TT2", byteArrayOf(0, 0x41)))
        val f = temp(original, audio)
        val before = f.readBytes()

        assertFalse(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"), "升不了级必须如实返回失败")
        assertFalse(Id3CoverWriter.writeLyrics(f, "[00:01.00]hi"))
        assertContentEquals(before, f.readBytes(), "原文件一字节不动")
    }

    @Test
    fun `v2_2 标签自带的 PIC 帧算已有封面`() {
        val pic = byteArrayOf(0, 'J'.code.toByte(), 'P'.code.toByte(), 'G'.code.toByte(), 3, 0) + ByteArray(200)
        val f = temp(tag(2, 0, frame22("TT2", ByteArray(40)), frame22("PIC", pic)), audio)
        assertTrue(Id3CoverWriter.hasApicFrame(f), "v2.2 的封面帧叫 PIC，不是 APIC")
        // 对宿主而言 PIC 本来就显示得出来：算「已有封面」，于是不会被升级改写
        val before = f.readBytes()
        assertTrue(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))
        assertContentEquals(before, f.readBytes(), "自带 PIC 的 v2.2 标签保持原样")
    }
    // ============================================================ 歌词

    @Test
    fun `歌词帧写进 v2_4 标签：原帧保留、音频不差`() {
        val tit2 = ByteArray(300) { (0x41 + it % 26).toByte() }
        val f = temp(tag(4, 0, frame24("TIT2", tit2), padding = 4), audio)

        assertTrue(Id3CoverWriter.writeLyrics(f, "[00:01.00]第一句\n[00:02.00]第二句"))

        val t = assertNotNull(readTag(f))
        assertEquals(4, t.major)
        assertEquals(listOf("TIT2", "USLT"), t.frames.map { it.id })
        assertContentEquals(tit2, t.frames[0].body)
        assertContentEquals(audio, t.tail)
    }

    @Test
    fun `未知主版本的标签不改动`() {
        val original = tag(9, 0, frame24("TIT2", ByteArray(200) { 0x41 }))
        val f = temp(original, audio)
        val before = f.readBytes()
        assertFalse(Id3CoverWriter.hasApicFrame(f))
        assertFalse(Id3CoverWriter.writeCover(f, cover(), "image/jpeg"))
        assertContentEquals(before, f.readBytes())
    }

    // ============================================================ 夹具

    private fun syncsafe(n: Int): ByteArray = byteArrayOf(
        ((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(),
        ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte(),
    )

    private fun be32(n: Int): ByteArray = byteArrayOf(
        ((n ushr 24) and 0xFF).toByte(), ((n ushr 16) and 0xFF).toByte(),
        ((n ushr 8) and 0xFF).toByte(), (n and 0xFF).toByte(),
    )

    private fun be24(n: Int): ByteArray = byteArrayOf(
        ((n ushr 16) and 0xFF).toByte(), ((n ushr 8) and 0xFF).toByte(), (n and 0xFF).toByte(),
    )

    /** ID3v2.3 帧：帧长大端。 */
    private fun frame23(id: String, body: ByteArray, flags: Int = 0): ByteArray =
        id.toByteArray(Charsets.ISO_8859_1) + be32(body.size) +
            byteArrayOf(((flags shr 8) and 0xFF).toByte(), (flags and 0xFF).toByte()) + body

    /** 规范 ID3v2.4 帧：帧长 syncsafe。[rawSize] 不传就是帧体长度。 */
    private fun frame24(id: String, body: ByteArray, flags: Int = 0, rawSize: Int = body.size): ByteArray =
        id.toByteArray(Charsets.ISO_8859_1) + syncsafe(rawSize) +
            byteArrayOf(((flags shr 8) and 0xFF).toByte(), (flags and 0xFF).toByte()) + body

    /** 非规范 v2.4 帧：帧长按大端写。 */
    private fun frame24BE(id: String, body: ByteArray): ByteArray =
        id.toByteArray(Charsets.ISO_8859_1) + be32(body.size) + byteArrayOf(0, 0) + body

    /** ID3v2.2 帧：3 字符帧名 + 3 字节大端长度。 */
    private fun frame22(id: String, body: ByteArray): ByteArray =
        id.toByteArray(Charsets.ISO_8859_1) + be24(body.size) + body

    /** 拼一个标签：头 + [扩展头] + 各帧 + 填充 [+ 页脚]。 */
    private fun tag(
        major: Int,
        flags: Int,
        vararg frames: ByteArray,
        ext: ByteArray? = null,
        padding: Int = 0,
        footer: Boolean = false,
    ): ByteArray {
        val payload = concat(*(listOfNotNull(ext) + frames.toList()).toTypedArray()) + ByteArray(padding)
        val head = "ID3".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(major.toByte(), 0, flags.toByte()) + syncsafe(payload.size)
        if (!footer) return head + payload
        val foot = "3DI".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(major.toByte(), 0, flags.toByte()) + syncsafe(payload.size)
        return head + payload + foot
    }

    /** unsynchronisation：每个 0xFF 后面插一个 0x00。 */
    private fun unsync(src: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(src.size + 8)
        for (b in src) {
            out.write(b.toInt())
            if (b == 0xFF.toByte()) out.write(0)
        }
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    // ============================================================ 规范读取器

    private class RF(val id: String, val flags: Int, val body: ByteArray)

    private class RT(
        val major: Int,
        val flags: Int,
        /** 帧区 + 填充的总长度（标签头里声明的值）。 */
        val declaredSize: Int,
        val frames: List<RF>,
        /** 标签（含页脚）之后的全部字节，正常情况下就是音频。 */
        val tail: ByteArray,
    )

    /** 按规范读标签：v2.4 帧长 syncsafe、跳过扩展头、页脚不算音频。 */
    private fun readTag(f: File): RT? {
        val all = f.readBytes()
        if (all.size < 10 || String(all, 0, 3, Charsets.ISO_8859_1) != "ID3") return null
        val major = all[3].toInt() and 0xFF
        val flags = all[5].toInt() and 0xFF
        val size = syncsafeAt(all, 6)
        val hdr = if (major == 2) 6 else 10
        val end = minOf(10 + size, all.size)
        var pos = 10
        if (major != 2 && flags and 0x40 != 0) {
            pos += if (major == 3) 4 + be32At(all, 10) else syncsafeAt(all, 10)
        }
        val frames = ArrayList<RF>()
        while (pos + hdr <= end) {
            if (all[pos] == 0.toByte()) break
            val id = String(all, pos, hdr - 6, Charsets.ISO_8859_1)
            val len = when (major) {
                2 -> be24At(all, pos + 3)
                4 -> syncsafeAt(all, pos + 4)
                else -> be32At(all, pos + 4)
            }
            val fflags = if (major == 2) 0 else ((all[pos + 8].toInt() and 0xFF) shl 8) or (all[pos + 9].toInt() and 0xFF)
            if (pos + hdr + len > end) {
                frames.add(RF("$id(越界)", fflags, ByteArray(0)))
                break
            }
            frames.add(RF(id, fflags, all.copyOfRange(pos + hdr, pos + hdr + len)))
            pos += hdr + len
        }
        val tailStart = (10 + size + if (major == 4 && flags and 0x10 != 0) 10 else 0).coerceAtMost(all.size)
        return RT(major, flags, size, frames, all.copyOfRange(tailStart, all.size))
    }

    private fun syncsafeAt(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0x7F) shl 21) or ((b[i + 1].toInt() and 0x7F) shl 14) or
            ((b[i + 2].toInt() and 0x7F) shl 7) or (b[i + 3].toInt() and 0x7F)

    private fun be32At(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) shl 24) or ((b[i + 1].toInt() and 0xFF) shl 16) or
            ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)

    private fun be24At(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) shl 16) or ((b[i + 1].toInt() and 0xFF) shl 8) or (b[i + 2].toInt() and 0xFF)
}
