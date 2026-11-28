package cn.spw.kugou.lite.sidecar

import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource

/**
 * [TtmlCodec] 的测试。
 *
 * 锁定 AMLL 互通契约（docs/TTML互通.md + 上游 TtmlWriter 金样本）：
 * - 根元素属性与金样本逐字一致（xmlns / xmlns:ttm / xmlns:itunes / itunes:timing）
 * - 时间戳 %02d:%02d:%02d.%03d（Locale.ROOT，允许 >1 小时）
 * - 词时刻 = 行起点 + 词偏移；词元 end 按 Lyrico parseKrc 规则
 * - 转义 & < > " ' 全量，输出可被标准 XML 解析器无错解析
 * - 译文行与原文行同起点（R6——TTML 里译文是行内 x-translation span，无独立时间轴）
 * - 译文行数不足时按行序对齐、不越界
 */
class TtmlCodecTest {

    private companion object {
        const val TTML_NS = "http://www.w3.org/ns/ttml"
        const val TTM_NS = "http://www.w3.org/ns/ttml#metadata"
        const val ITUNES_NS = "http://music.apple.com/lyric-ttml-internal"
    }

    /** 输出必须能被标准 XML 解析器（namespace-aware）无错解析——AMLL 端即此读法。 */
    private fun parse(ttml: String): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        return factory.newDocumentBuilder().parse(InputSource(StringReader(ttml)))
    }

    private fun pList(doc: Document): List<Element> {
        val nl = doc.documentElement.getElementsByTagNameNS(TTML_NS, "p")
        return (0 until nl.length).map { nl.item(it) as Element }
    }

    /** 无 ttm:role 的 span = 逐字词 / 整行内容 span。 */
    private fun contentSpans(p: Element): List<Element> {
        val nl = p.getElementsByTagNameNS(TTML_NS, "span")
        return (0 until nl.length)
            .map { nl.item(it) as Element }
            .filter { it.getAttributeNS(TTM_NS, "role").isEmpty() }
    }

    private fun roleSpan(p: Element, role: String): Element? {
        val nl = p.getElementsByTagNameNS(TTML_NS, "span")
        return (0 until nl.length)
            .map { nl.item(it) as Element }
            .firstOrNull { it.getAttributeNS(TTM_NS, "role") == role }
    }

    /** 构造带 [language:] 段的 KRC：type=0 罗马音 + type=1 译文 + 两行逐字。 */
    private fun krcWithLanguage(translation: List<String>, roman: List<String>): String {
        fun arr(lines: List<String>) = lines.joinToString(",", "[", "]") { "\"$it\"" }
        val json = "{\"content\":[" +
            "{\"lyricContent\":${arr(roman)},\"type\":0,\"language\":0}," +
            "{\"lyricContent\":${arr(translation)},\"type\":1,\"language\":0}" +
            "]}"
        val b64 = java.util.Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        return """
            [id:${'$'}00000000]
            [ti:测试曲]
            [language:$b64]
            [494,2215]<0,247,0>臙<247,116,0>脂
            [23129,5561]<0,169,0>え<169,978,0>？
        """.trimIndent()
    }

    // ---------------------------------------------------------------- 用例 1

    @Test
    fun `KRC 转逐字 TTML：根元素属性、词 span、译文与罗马音`() {
        val ttml = TtmlCodec.toTtml(
            krcWithLanguage(translation = listOf("胭脂", "哎？"), roman = listOf("en zhi ", "e ?")),
        ) ?: error("两行 KRC 应产出 TTML")

        assertTrue(ttml.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"), "应以 XML 声明开头，实际：\n$ttml")

        val doc = parse(ttml) // XML 解析无错是本用例断言的一部分
        val root = doc.documentElement
        assertEquals("tt", root.localName)
        assertEquals(TTML_NS, root.namespaceURI)
        assertEquals("Word", root.getAttributeNS(ITUNES_NS, "timing"), "KRC 有逐字词，timing 应为 Word")

        val ps = pList(doc)
        assertEquals(2, ps.size)

        // 第 1 行：p begin/end = 行起点 / 行起点+行时长（494+2215=2709）
        val p0 = ps[0]
        assertEquals("00:00:00.494", p0.getAttribute("begin"))
        assertEquals("00:00:02.709", p0.getAttribute("end"))

        // 词 span：每个词有 begin/end，文本精确保留
        val words0 = contentSpans(p0)
        assertEquals(2, words0.size)
        assertTrue(words0.all { it.hasAttribute("begin") && it.hasAttribute("end") }, "逐字 span 必须带 begin/end")
        assertEquals("臙", words0[0].textContent)
        assertEquals("脂", words0[1].textContent)

        // 译文：行内 x-translation span，文本等于译文；无独立 begin（与原文行同起点，R6）
        val tr0 = roleSpan(p0, "x-translation")
        assertEquals("胭脂", tr0?.textContent, "p0 译文应为译文数组第 1 条")
        assertNull(tr0?.getAttributeNode("begin"), "译文 span 不得有独立时间轴")

        // 罗马音：p1 行内 x-roman span（罗马音数组第 2 条，与行序对齐）
        val roman1 = roleSpan(ps[1], "x-roman")
        assertEquals("e ?", roman1?.textContent, "p1 罗马音应为罗马音数组第 2 条")
    }

    // ---------------------------------------------------------------- 用例 2

    @Test
    fun `词时刻等于行起点加词偏移`() {
        val ttml = TtmlCodec.toTtml(krcWithLanguage(emptyList(), emptyList())) ?: error("应产出 TTML")
        val p0 = pList(parse(ttml))[0]
        val words = contentSpans(p0)

        // 行起点 494ms；词 1 偏移 0 → 494ms；词 2 偏移 247 → 494+247=741ms
        assertEquals("00:00:00.494", words[0].getAttribute("begin"))
        assertEquals("00:00:00.741", words[1].getAttribute("begin"))
        // 词 1 duration=247>0 且非末词元 → end = 起点+duration = 741ms（恰为词 2 起点）
        assertEquals("00:00:00.741", words[0].getAttribute("end"))
        // 词 2 是行内最后一个词元 → end 固定 = 行起点+行时长 = 494+2215 = 2709ms（裁定 3）
        assertEquals("00:00:02.709", words[1].getAttribute("end"))
    }

    // ---------------------------------------------------------------- 用例 3

    @Test
    fun `普通 LRC 转行级 TTML`() {
        val lrc = """
            [00:03.75]愛舐め上手
            [00:08.20]二行目
            [00:12.00]<00:12.00>い<00:12.14>や
        """.trimIndent()

        val ttml = TtmlCodec.toTtml(lrc) ?: error("LRC 应产出 TTML")
        val doc = parse(ttml)
        assertEquals("Line", doc.documentElement.getAttributeNS(ITUNES_NS, "timing"), "无逐字词 → Line")

        val ps = pList(doc)
        assertEquals(3, ps.size)

        // 行 end = 下一行起点；整行一个 span 且不带时间
        assertEquals("00:00:03.750", ps[0].getAttribute("begin"))
        assertEquals("00:00:08.200", ps[0].getAttribute("end"))
        assertEquals("00:00:08.200", ps[1].getAttribute("begin"))
        assertEquals("00:00:12.000", ps[1].getAttribute("end"))
        // 末行 end = 起点 + 3000ms
        assertEquals("00:00:12.000", ps[2].getAttribute("begin"))
        assertEquals("00:00:15.000", ps[2].getAttribute("end"))

        val lineSpan = contentSpans(ps[0]).single()
        assertEquals("愛舐め上手", lineSpan.textContent)
        assertTrue(!lineSpan.hasAttribute("begin") && !lineSpan.hasAttribute("end"), "行级 span 不带时间")

        // 增强 LRC 的 <mm:ss.xx> 逐字标记应剥除，只留纯文本
        assertEquals("いや", contentSpans(ps[2]).single().textContent)
    }

    // ---------------------------------------------------------------- 用例 4

    @Test
    fun `特殊字符全量转义且不破坏 XML 解析`() {
        val krc = "[1000,1000]<0,500,0>a&b<c>d\"e'f"
        val ttml = TtmlCodec.toTtml(krc) ?: error("应产出 TTML")

        // 转义后的实体必须出现（& 必须最先转，否则二次转义）
        assertTrue(ttml.contains("a&amp;b&lt;c&gt;d&quot;e&apos;f"), "应含全量转义实体，实际：\n$ttml")

        // 解析无错且文本还原为原文字面
        val span = contentSpans(pList(parse(ttml))[0]).single()
        assertEquals("a&b<c>d\"e'f", span.textContent)
    }

    // ---------------------------------------------------------------- 用例 5

    @Test
    fun `跨小时与临界时间戳格式正确`() {
        val krc = """
            [3599999,500]<0,300,0>甲
            [3600000,500]<0,300,0>乙
            [3661250,500]<0,300,0>丙
        """.trimIndent()

        val ps = pList(parse(TtmlCodec.toTtml(krc) ?: error("应产出 TTML")))
        // 3599999ms = 59:59.999（小时位补 0）；3600000ms 起进入 1 小时区；3661250ms = 1:01:01.250
        assertEquals("00:59:59.999", ps[0].getAttribute("begin"))
        assertEquals("01:00:00.000", ps[1].getAttribute("begin"))
        assertEquals("01:01:01.250", ps[2].getAttribute("begin"))
    }

    // ---------------------------------------------------------------- 用例 6

    @Test
    fun `空输入或无有效行返回 null`() {
        assertNull(TtmlCodec.toTtml(""))
        assertNull(TtmlCodec.toTtml("   \n \t "))
        assertNull(TtmlCodec.toTtml("纯文本，没有时间戳"))
        assertNull(TtmlCodec.toTtml("[id:1]\n[ti:只有元信息]"))
        assertNull(TtmlCodec.toTtml("[00:01.00]")) // 有时间戳但无文本内容
    }

    // ---------------------------------------------------------------- 用例 7

    @Test
    fun `译文行数不足时按行序对齐不越界`() {
        val ttml = TtmlCodec.toTtml(krcWithLanguage(translation = listOf("只有一条"), roman = emptyList()))
            ?: error("应产出 TTML")
        val ps = pList(parse(ttml))
        assertEquals(2, ps.size)

        assertEquals("只有一条", roleSpan(ps[0], "x-translation")?.textContent, "第 1 行吃到唯一的译文")
        assertNull(roleSpan(ps[1], "x-translation"), "第 2 行无译文，不得越界取值")
        assertNull(roleSpan(ps[0], "x-roman"))
    }
}
