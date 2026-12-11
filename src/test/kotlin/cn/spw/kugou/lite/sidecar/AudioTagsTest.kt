package cn.spw.kugou.lite.sidecar

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 读音频文件内嵌的标题 / 歌手（旧缓存迁移用）。
 *
 * ## 为什么需要
 *
 * 旧缓存文件名只有哈希，没有曲名歌手。要按「曲名 - 歌手」改名，得先知道这首歌是谁。
 * 酷狗 CDN 下发的文件自带 ID3（TIT2 / TPE1）或 FLAC Vorbis Comment（TITLE / ARTIST）。
 * 2026-12-05 实测本机缓存：mp3 409 个里 349 个有 TIT2（UTF-16 编码为主，7 个 UTF-8），
 * 60 个没有；flac 95 个里 71 个有。有标签的可以在启动时直接改名，没有的等播到再说。
 *
 * ## 契约（本轮固化）
 *
 * - 支持 ID3v2.2 / 2.3 / 2.4，文本编码 0/1/2/3 都认；
 * - 标题与歌手**都有**才返回，否则 null（缺一半的名字是残缺的，不如不改）；
 * - 任何读不了的情况（非 ID3、unsynchronisation、截断、空白值）都返回 null，绝不抛。
 */
class AudioTagsTest {

    private fun newFile(bytes: ByteArray, name: String = "x.bin"): java.io.File =
        Files.createTempDirectory("kugou-tags").resolve(name).toFile().apply { writeBytes(bytes) }

    private fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun synchsafe(v: Int) = byteArrayOf(
        ((v ushr 21) and 0x7F).toByte(), ((v ushr 14) and 0x7F).toByte(), ((v ushr 7) and 0x7F).toByte(), (v and 0x7F).toByte(),
    )

    private fun textFrame(id: String, enc: Int, text: String, major: Int = 3, raw: ByteArray? = null): ByteArray {
        val bytes = raw ?: when (enc) {
            0 -> text.toByteArray(Charsets.ISO_8859_1)
            1 -> text.toByteArray(Charsets.UTF_16)
            2 -> text.toByteArray(Charsets.UTF_16BE)
            else -> text.toByteArray(Charsets.UTF_8)
        }
        val body = byteArrayOf(enc.toByte()) + bytes
        return when (major) {
            2 -> id.toByteArray(Charsets.ISO_8859_1).copyOf(3) +
                byteArrayOf((body.size ushr 16).toByte(), (body.size ushr 8).toByte(), body.size.toByte()) + body
            else -> id.toByteArray(Charsets.ISO_8859_1) +
                (if (major == 4) synchsafe(body.size) else be32(body.size)) + ByteArray(2) + body
        }
    }

    private fun id3(major: Int = 3, flags: Int = 0, body: ByteArray, declaredSize: Int = body.size): ByteArray =
        "ID3".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(major.toByte(), 0, flags.toByte()) +
            synchsafe(declaredSize) + body

    private fun blockHeader(type: Int, len: Int, last: Boolean) = byteArrayOf(
        (type or (if (last) 0x80 else 0)).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte(),
    )

    /** 最小 FLAC：STREAMINFO + 可选 VORBIS_COMMENT + 一点音频数据。 */
    private fun flac(comments: Map<String, String>?): ByteArray {
        var out = "fLaC".toByteArray(Charsets.US_ASCII)
        val streamInfo = ByteArray(34)
        out += blockHeader(0, streamInfo.size, last = comments == null) + streamInfo
        if (comments != null) {
            val c = FlacTagWriter.buildVorbisComment(comments)
            out += blockHeader(4, c.size, last = true) + c
        }
        return out + ByteArray(64)
    }

    // ------------------------------------------------------------ ID3

    @Test
    fun `读 ID3v2_3 的 UTF-16 标题与歌手`() {
        val tag = id3(body = textFrame("TIT2", 1, "小夜子") + textFrame("TPE1", 1, "Akie秋绘") + textFrame("TALB", 1, "专辑"))
        assertEquals(AudioTags.TitleArtist("小夜子", "Akie秋绘"), AudioTags.readTitleArtist(newFile(tag + ByteArray(100))))
    }

    @Test
    fun `帧的先后次序无关`() {
        val tag = id3(body = textFrame("TPE1", 1, "B") + textFrame("APIC", 0, "", raw = ByteArray(20)) + textFrame("TIT2", 1, "A"))
        assertEquals(AudioTags.TitleArtist("A", "B"), AudioTags.readTitleArtist(newFile(tag)))
    }

    @Test
    fun `读 UTF-8 编码的文本帧`() {
        val tag = id3(body = textFrame("TIT2", 3, "flower.") + textFrame("TPE1", 3, "LYVET李维特"))
        assertEquals(AudioTags.TitleArtist("flower.", "LYVET李维特"), AudioTags.readTitleArtist(newFile(tag)))
    }

    @Test
    fun `读 ISO-8859-1 与 UTF-16BE 编码的文本帧`() {
        val a = id3(body = textFrame("TIT2", 0, "Sweet Boy") + textFrame("TPE1", 0, "Sasablue"))
        assertEquals(AudioTags.TitleArtist("Sweet Boy", "Sasablue"), AudioTags.readTitleArtist(newFile(a)))
        val b = id3(body = textFrame("TIT2", 2, " Moon Halo") + textFrame("TPE1", 2, " HOYO-MiX "))
        assertEquals(AudioTags.TitleArtist("Moon Halo", "HOYO-MiX"), AudioTags.readTitleArtist(newFile(b)), "首尾空白去掉")
    }

    @Test
    fun `读 ID3v2_4（帧长是 synchsafe）`() {
        // 帧体超过 128 字节，synchsafe 与普通大端编码才会出现差别
        val title = "t".repeat(200)
        val tag = id3(major = 4, body = textFrame("TIT2", 3, title, major = 4) + textFrame("TPE1", 3, "某人", major = 4))
        assertEquals(AudioTags.TitleArtist(title, "某人"), AudioTags.readTitleArtist(newFile(tag)))
    }

    @Test
    fun `读 ID3v2_2（三字节帧号）`() {
        val tag = id3(major = 2, body = textFrame("TT2", 1, "旧歌", major = 2) + textFrame("TP1", 1, "旧人", major = 2))
        assertEquals(AudioTags.TitleArtist("旧歌", "旧人"), AudioTags.readTitleArtist(newFile(tag)))
    }

    @Test
    fun `带扩展头的标签也读得到`() {
        // v2.3 扩展头：4 字节长度（不含自身）+ 扩展头数据
        val ext = be32(6) + ByteArray(6)
        val tag = id3(flags = 0x40, body = ext + textFrame("TIT2", 1, "A") + textFrame("TPE1", 1, "B"))
        assertEquals(AudioTags.TitleArtist("A", "B"), AudioTags.readTitleArtist(newFile(tag)))
    }

    @Test
    fun `多个值只取第一个并去掉结尾的 NUL`() {
        // v2.3 的 UTF-16 列表：每项以 BOM 开头、$00 00 结尾
        val two = "A".toByteArray(Charsets.UTF_16) + byteArrayOf(0, 0) + "B".toByteArray(Charsets.UTF_16) + byteArrayOf(0, 0)
        val tag = id3(body = textFrame("TIT2", 1, "", raw = two) + textFrame("TPE1", 1, "B"))
        assertEquals(AudioTags.TitleArtist("A", "B"), AudioTags.readTitleArtist(newFile(tag)))
    }

    // ------------------------------------------------------------ ID3 的各种坏情况

    @Test
    fun `缺标题或缺歌手都返回 null`() {
        assertNull(AudioTags.readTitleArtist(newFile(id3(body = textFrame("TIT2", 1, "只有标题")))))
        assertNull(AudioTags.readTitleArtist(newFile(id3(body = textFrame("TPE1", 1, "只有歌手")))))
        assertNull(AudioTags.readTitleArtist(newFile(id3(body = textFrame("TXXX", 1, "x")))), "不认识的帧不算")
    }

    @Test
    fun `空白值视为没有`() {
        val tag = id3(body = textFrame("TIT2", 3, "  ") + textFrame("TPE1", 3, "B"))
        assertNull(AudioTags.readTitleArtist(newFile(tag)))
    }

    @Test
    fun `不是 ID3 或声明了 unsynchronisation 都返回 null`() {
        assertNull(AudioTags.readTitleArtist(newFile(ByteArray(64))), "裸音频数据")
        assertNull(AudioTags.readTitleArtist(newFile("ID3".toByteArray())), "只有 magic")
        val unsync = id3(flags = 0x80, body = textFrame("TIT2", 1, "A") + textFrame("TPE1", 1, "B"))
        assertNull(AudioTags.readTitleArtist(newFile(unsync)), "unsync 的帧长要还原后才能用，不支持就不读")
    }

    @Test
    fun `截断的标签不抛`() {
        val full = textFrame("TIT2", 1, "A") + textFrame("TPE1", 1, "B")
        // 声明的长度比实际大（文件被截断）
        val truncated = id3(body = full, declaredSize = full.size + 500)
        assertEquals(AudioTags.TitleArtist("A", "B"), AudioTags.readTitleArtist(newFile(truncated)), "能读到的部分照常读")
        // 声明得很大但文件只有一点点
        assertNull(AudioTags.readTitleArtist(newFile("ID3".toByteArray() + byteArrayOf(3, 0, 0, 0x7F, 0x7F, 0x7F, 0x7F))))
        // 声明的长度与帧长对不上（帧体被截掉一半）
        val half = id3(body = textFrame("TIT2", 1, "A").copyOf(12))
        assertNull(AudioTags.readTitleArtist(newFile(half)))
    }

    @Test
    fun `文件不存在返回 null`() {
        assertNull(AudioTags.readTitleArtist(java.io.File("no-such-dir-no-such-file/x.mp3")))
    }

    // ------------------------------------------------------------ FLAC

    @Test
    fun `FLAC 读 VORBIS_COMMENT 的 TITLE 与 ARTIST`() {
        val bytes = flac(mapOf("TITLE" to "恶作剧", "ARTIST" to "王蓝茵", "ALBUM" to "专辑"))
        assertEquals(AudioTags.TitleArtist("恶作剧", "王蓝茵"), AudioTags.readTitleArtist(newFile(bytes, "x.flac")))
    }

    @Test
    fun `FLAC 没有注释块或缺一半返回 null`() {
        assertNull(AudioTags.readTitleArtist(newFile(flac(null), "x.flac")), "只有插件写的 LYRICS 的那种没有标题歌手")
        assertNull(AudioTags.readTitleArtist(newFile(flac(mapOf("TITLE" to "只有标题")), "x.flac")))
        assertNull(AudioTags.readTitleArtist(newFile(flac(mapOf("LYRICS" to "[00:01.00]x")), "x.flac")))
    }

    @Test
    fun `FLAC 的注释块前面隔着 PICTURE 也读得到`() {
        // 封面块在注释块之前（插件补写时位置不固定）
        var out = "fLaC".toByteArray(Charsets.US_ASCII)
        out += blockHeader(0, 34, last = false) + ByteArray(34)
        out += blockHeader(6, 10, last = false) + ByteArray(10)
        val c = FlacTagWriter.buildVorbisComment(mapOf("TITLE" to "A", "ARTIST" to "B"))
        out += blockHeader(4, c.size, last = true) + c
        assertEquals(AudioTags.TitleArtist("A", "B"), AudioTags.readTitleArtist(newFile(out + ByteArray(32), "x.flac")))
    }
}
