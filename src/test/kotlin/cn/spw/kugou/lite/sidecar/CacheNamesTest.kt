package cn.spw.kugou.lite.sidecar

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 缓存文件按「曲名 - 歌手」起名（用户需求 2026-12-05）。
 *
 * ## 为什么改
 *
 * 用户有歌词显示软件，要按歌名在缓存目录里找文件。旧命名 `<hash>-<音质>.<ext>`
 * 对人和对第三方软件都是不透明的。新命名：
 *
 * ```text
 * 音频   曲名 - 歌手.<ext>
 * 歌词   曲名 - 歌手.lrc / .krc   （与音频同主干，宿主按同名 .lrc 读）
 * 封面   曲名 - 歌手.jpg
 * ```
 *
 * ## 契约（本轮固化）
 *
 * - 文件名里不许出现 Windows 不允许的字符；`/ \ : * ? " < > |` 换成**对应全角**
 *   （看着还是那个标题，比下划线可读），控制字符换成空格；
 * - 主干有长度上限，截断不劈开代理对；
 * - 末尾的点与空白去掉（Windows 会悄悄吃掉，名字就对不上）；
 * - 保留设备名（CON / NUL / COM1 …）加前导下划线；
 * - 旧命名 `<key>-<quality>.<ext>` 仍要认得出来（迁移旧缓存用）。
 */
class CacheNamesTest {

    // ------------------------------------------------------------ 主干

    @Test
    fun `主干是 曲名 - 歌手`() {
        assertEquals("夏空 - 高桥优", displayBase("夏空", "高桥优", fallback = "003AF465"))
        assertEquals("舒伯特玫瑰 - 蓝心羽、翁梓铭", displayBase("舒伯特玫瑰", "蓝心羽、翁梓铭", fallback = "X"))
    }

    @Test
    fun `歌手为空时只用曲名，不留悬空的分隔符`() {
        assertEquals("夏空", displayBase("夏空", "", fallback = "003AF465"))
        assertEquals("夏空", displayBase("夏空", "   ", fallback = "003AF465"))
    }

    @Test
    fun `曲名歌手都没有时退回哈希`() {
        assertEquals("003AF465", displayBase("", "", fallback = "003AF465"))
        assertEquals("003AF465", displayBase("  ", "\t", fallback = "003AF465"))
    }

    @Test
    fun `曲名为空时用歌手`() {
        assertEquals("高桥优", displayBase("", "高桥优", fallback = "003AF465"))
    }

    @Test
    fun `Windows 不允许的字符换成对应全角`() {
        // 标题里的 '/'（如「ハロ/ハワユ」）直接进文件名会变成子目录
        assertEquals(
            "a／b＼c：d＊e？f＂g＜h＞i｜j",
            displayBase("a/b\\c:d*e?f\"g<h>i|j", "", fallback = "X"),
        )
    }

    @Test
    fun `控制字符换成空格`() {
        // 上游标题里混进换行/制表符/不可见字符时不能原样进文件名
        assertEquals("a b", displayBase("a" + 1.toChar() + "b", "", fallback = "X"))
        assertEquals("a b c", displayBase("a\tb\nc", "", fallback = "X"))
    }

    @Test
    fun `合法的符号原样保留`() {
        val title = "心碎“感觉至上”（feat. 某人） — 夜、更に『符号』!@#%^&()[]{}+=',;~"
        assertEquals(title, displayBase(title, "", fallback = "X"))
    }

    @Test
    fun `末尾的点与空白去掉`() {
        assertEquals("夏空 - 高桥优", displayBase("夏空... ", "高桥优 .", fallback = "X"))
        assertEquals("abc", displayBase("", "abc...", fallback = "X"))
    }

    @Test
    fun `主干超长时截断到上限且不劈开代理对`() {
        val long = "x".repeat(300)
        val base = displayBase(long, "", fallback = "X")
        assertEquals(MAX_BASE_UNITS, base.length)
        assertTrue(base.length <= 120, "上限必须给「 [音质]」「.flac」「.123.part」留余量")

        // 119 个字符 + 一个代理对（2 个 UTF-16 单元）= 121，截到 120 会把代理对劈开
        val pair = String(Character.toChars(0x1D11E))
        val almost = "a".repeat(MAX_BASE_UNITS - 1) + pair
        val cut = displayBase(almost, "", fallback = "X")
        assertEquals(MAX_BASE_UNITS - 1, cut.length, "宁可少一位，也不能留下半个代理对")
        assertFalse(cut.last().isHighSurrogate())
    }

    @Test
    fun `保留设备名加下划线`() {
        assertEquals("_CON", displayBase("CON", "", fallback = "X"))
        assertEquals("_nul", displayBase("nul", "", fallback = "X"))
        assertEquals("_COM1", displayBase("COM1", "", fallback = "X"))
        assertEquals("_lpt9", displayBase("lpt9.", "", fallback = "X"), "先去掉末尾的点再判设备名")
        // 带分隔符的不可能是设备名，原样
        assertEquals("CON - x", displayBase("CON", "x", fallback = "X"))
    }

    @Test
    fun `兜底哈希也要净化`() {
        // fallback 来自 cacheStemOf，理论上已净化；这里防御性验证不留路径字符
        val base = displayBase("", "", fallback = "../../etc/passwd")
        assertFalse(base.contains('/'))
        assertFalse(base.contains('\\'))
        assertFalse(base.contains(".."))
        assertTrue(base.isNotBlank())
    }

    // ------------------------------------------------------------ 条目主干

    @Test
    fun `音质标签只在需要时加在方括号里`() {
        assertEquals("夏空 - 高桥优", entryStem("夏空 - 高桥优", null))
        assertEquals("夏空 - 高桥优", entryStem("夏空 - 高桥优", ""))
        assertEquals("夏空 - 高桥优 [128]", entryStem("夏空 - 高桥优", "128"))
    }

    // ------------------------------------------------------------ 旧命名

    @Test
    fun `认得旧命名 hash-音质 扩展名`() {
        val n = parseLegacyAudioName("003AF465F3798D8A0D8627E0E3F63160-320.mp3")
        assertEquals(LegacyName("003AF465F3798D8A0D8627E0E3F63160", "320", "mp3"), n)
        assertEquals(LegacyName("H", "flac", "flac"), parseLegacyAudioName("H-flac.flac"))
        assertEquals(LegacyName("H", "128", "mp3"), parseLegacyAudioName("H-128.MP3"), "扩展名不分大小写")
    }

    @Test
    fun `曲名命名与非音频文件不算旧命名`() {
        assertNull(parseLegacyAudioName("夏空 - 高桥优.flac"), "主干含空白：净化后的 key 不可能有")
        assertNull(parseLegacyAudioName("H.mp3"), "没有音质段（更早的旧命名，无法判断音质）")
        assertNull(parseLegacyAudioName("H-128.lrc"), "歌词不是音频")
        assertNull(parseLegacyAudioName("cover-H.img"))
        assertNull(parseLegacyAudioName("H-128.mp3.42.part"), "下载半成品")
        assertNull(parseLegacyAudioName("夏空 - 高桥优 [128].mp3"))
    }

    @Test
    fun `旧命名拼法与 cacheName 一致`() {
        assertEquals("H-128.mp3", legacyAudioName("H", "128", "mp3"))
        assertEquals("H-128.mp3", cacheName("H", "128", "mp3"))
    }

    // ------------------------------------------------------------ 杂项

    @Test
    fun `音质有高低之分，淘汰与迁移都按它排`() {
        assertTrue(qualityRank("flac") > qualityRank("320"))
        assertTrue(qualityRank("320") > qualityRank("128"))
        assertTrue(qualityRank("128") > qualityRank("viper"))
        assertEquals(qualityRank("viper"), qualityRank(""))
    }

    @Test
    fun `封面扩展名按文件头判断`() {
        assertEquals("jpg", imageExt(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0, 0)))
        assertEquals(
            "png",
            imageExt(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)),
        )
        assertEquals("gif", imageExt("GIF89a".toByteArray(Charsets.US_ASCII)))
        assertEquals("img", imageExt(byteArrayOf(1, 2, 3)), "认不出来保留原来的 .img")
    }

    @Test
    fun `保护名单里的路径不分大小写与斜杠方向`() {
        // 宿主队列里的路径与我们拼的路径必须能对上，哪怕写法不同
        assertEquals(
            normalizeCachePath(File("D:/Kugou_Lite_SPW/audio-cache/A-320.mp3")),
            normalizeCachePath(File("d:\\kugou_lite_spw\\AUDIO-CACHE\\a-320.mp3")),
        )
    }
}
