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

        // 带词元的行：词元被切成逐字 span（不再是「剥标记后塞一个整行 span」）。
        // 这是 Task 3 之后的语义：LRC 行里的 <mm:ss.xx> 词元是真实的逐字时间，
        // 直接丢掉等于浪费信息；切成逐字 span 才能让 AMLL 逐字高亮。
        // 断言拼回整行文本不变，且每个 span 都带时间轴。
        val wordSpans = contentSpans(ps[2])
        assertEquals("いや", wordSpans.joinToString("") { it.textContent }, "逐字文本拼回整行应不变")
        assertTrue(wordSpans.size >= 2, "带词元的行应切成多个逐字 span，实际=" + wordSpans.size)
        assertTrue(wordSpans.all { it.hasAttribute("begin") }, "逐字 span 必须各带 begin")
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

    // ---------------------------------------------------------------- 用例 8

    /**
     * 把 p 的 `HH:MM:SS.mmm` 属性解析成毫秒，便于断言「时长」而不只是字面时间戳。
     */
    private fun msOf(p: Element, attr: String): Long {
        val v = p.getAttribute(attr) // HH:MM:SS.mmm
        val hms = v.substringBefore('.')
        val ms = v.substringAfter('.', "0").toLong()
        val hh = hms.substringBefore(':').toLong()
        val mm = hms.substringAfter(':').substringBefore(':').toLong()
        val ss = hms.substringAfterLast(':').toLong()
        return ((hh * 60 + mm) * 60 + ss) * 1_000 + ms
    }

    /**
     * 与 KrcLyrics.toEnhancedLrc 真实输出同形的增强 LRC：
     * 行头方括号时间戳 + `<mm:ss.cc>` 逐字标记，译文行**紧随其后且时间戳完全相同**（R6）。
     *
     * 宿主缓存重放路径（AudioCache 写盘 → PlaybackBridge 注册表未命中时原样读回）
     * 读到的就是这个形状；它不含 `<ms,ms,0>` 词元，所以走 fromLrc 的 Line 模式。
     */
    private val ENHANCED_LRC = """
        [offset:0]
        [00:12.34]<00:12.34>不<00:12.60>小<00:12.90>心
        [00:12.34]不小心说出
        [00:15.00]<00:15.00>想
        [00:15.00]想留在你身边
    """.trimIndent()

    @Test
    fun `增强 LRC 同 ts 的译文行合入主行后主行时长正常`() {
        val ttml = TtmlCodec.toTtml(ENHANCED_LRC) ?: error("增强 LRC 应产出 TTML")
        val ps = pList(parse(ttml))

        // 同 ts 的译文行不得再各建一条 <p>：那样原文行 begin == end（零时长），
        // 译文行反而占满整段。
        assertEquals(2, ps.size, "同 ts 的译文行应合入原文行，而不是独立成行")

        // 主行 end = 下一个**严格大于**本行起点的时间戳（15.000），不是同 ts 的译文行。
        assertEquals("00:00:12.340", ps[0].getAttribute("begin"))
        assertEquals("00:00:15.000", ps[0].getAttribute("end"))

        val duration = msOf(ps[0], "end") - msOf(ps[0], "begin")
        assertEquals(2_660L, duration, "主行时长应为 12.340 → 15.000")
        assertTrue(duration > 1L, "主行不得被压成零时长（上游 TtmlReader 的 maxOf(start+1, end) 会兜底成 1ms）")

        // 正文 span = 剥掉 <mm:ss.cc> 词元后的原文
        assertEquals("不小心", contentSpans(ps[0]).joinToString("") { it.textContent })

        // 末行（15.000）仍是起点 + 3000ms 兜底
        assertEquals("00:00:15.000", ps[1].getAttribute("begin"))
        assertEquals("00:00:18.000", ps[1].getAttribute("end"))
        assertEquals("想", contentSpans(ps[1]).joinToString("") { it.textContent })
    }

    // ---------------------------------------------------------------- 用例 9

    @Test
    fun `增强 LRC 的译文只作为行内 x-translation span 不产生独立 p 行`() {
        val ttml = TtmlCodec.toTtml(ENHANCED_LRC) ?: error("增强 LRC 应产出 TTML")
        val ps = pList(parse(ttml))

        // 译文是行内 role span，挂在原文行上，无独立时间轴。
        val tr0 = roleSpan(ps[0], "x-translation")
        assertEquals("不小心说出", tr0?.textContent, "同 ts 的第二条应作为该行译文")
        assertNull(tr0?.getAttributeNode("begin"), "译文 span 不得有独立时间轴")
        assertNull(tr0?.getAttributeNode("end"), "译文 span 不得有独立时间轴")

        assertEquals("想留在你身边", roleSpan(ps[1], "x-translation")?.textContent)

        // 译文不得出现在正文 span 里（否则就是主副文本倒置）。
        val mainTexts = ps.map { p -> contentSpans(p).joinToString("") { it.textContent } }
        assertTrue(mainTexts.none { it.contains("不小心说出") }, "译文不能留在正文 span，实际：$mainTexts")
        assertTrue(mainTexts.none { it.contains("想留在你身边") }, "译文不能留在正文 span，实际：$mainTexts")

        // 译文只出现一次：整份输出里没有第二条独立 <p> 承载它。
        assertEquals(
            1,
            Regex(Regex.escape("不小心说出")).findAll(ttml).count(),
            "译文文本在输出里只应出现一次（行内 span）",
        )
    }

    // ---------------------------------------------------------------- 用例 10

    @Test
    fun `无译文的普通 LRC 行为不变`() {
        val lrc = """
            [00:01.00]第一行
            [00:04.50]第二行
        """.trimIndent()

        val doc = parse(TtmlCodec.toTtml(lrc) ?: error("LRC 应产出 TTML"))
        assertEquals("Line", doc.documentElement.getAttributeNS(ITUNES_NS, "timing"))

        val ps = pList(doc)
        assertEquals(2, ps.size, "无译文的普通 LRC 仍是一行一个 <p>")
        assertEquals("00:00:01.000", ps[0].getAttribute("begin"))
        assertEquals("00:00:04.500", ps[0].getAttribute("end"), "行 end 仍取下一行起点")
        assertEquals("第一行", contentSpans(ps[0]).single().textContent)

        // 没有同 ts 的第二条时不得凭空长出译文 span。
        assertTrue(ps.all { roleSpan(it, "x-translation") == null }, "无译文输入不得产出 x-translation")
        assertTrue(ps.all { roleSpan(it, "x-roman") == null }, "无罗马音输入不得产出 x-roman")
    }

    // ---------------------------------------------------------------- 用例 11

    @Test
    fun `末行无后继时仍按 3000ms 兜底`() {
        val ps = pList(parse(TtmlCodec.toTtml("[00:10.00]唯一一行") ?: error("应产出 TTML")))
        assertEquals(1, ps.size)
        assertEquals("00:00:10.000", ps[0].getAttribute("begin"))
        assertEquals("00:00:13.000", ps[0].getAttribute("end"), "末行 end = 起点 + 3000ms")
        assertEquals(3_000L, msOf(ps[0], "end") - msOf(ps[0], "begin"))
    }

    // ---------------------------------------------------------------- 用例 12

    @Test
    fun `一行多时间戳仍展开为多行且不互相吞并`() {
        val lrc = """
            [00:01.00][00:02.00]同一句
            [00:05.00]末行
        """.trimIndent()

        val ps = pList(parse(TtmlCodec.toTtml(lrc) ?: error("应产出 TTML")))
        assertEquals(3, ps.size, "第一个源行展开成两条 <p>，加末行共三条")

        assertEquals("00:00:01.000", ps[0].getAttribute("begin"))
        assertEquals("00:00:02.000", ps[0].getAttribute("end"), "end 取下一个严格更大的 ts")
        assertEquals("00:00:02.000", ps[1].getAttribute("begin"))
        assertEquals("00:00:05.000", ps[1].getAttribute("end"))
        assertEquals("同一句", contentSpans(ps[1]).single().textContent)
        assertEquals("00:00:08.000", ps[2].getAttribute("end"))

        // 时间戳重复但内容相同的同一句不得被当成译文。
        assertTrue(ps.all { roleSpan(it, "x-translation") == null }, "多时间戳展开不得产出译文 span")
    }

    // ---------------------------------------------------------------- 用例 13

    /**
     * 行尾孤立标签（Lyrico 规则，用户给的样例）：
     * `[00:00:01]<00:00:01>1<00:00:02>2<00:00:03>3<00:00:04>4<00:00:05>`
     *
     * 最后一个词元 `<00:00:05>` **后面没有任何文本**（孤立标签）。它必须
     * **参与时间边界计算**，但**不得输出成空 span**（空 span 会把逐字高亮的
     * 最后一格清空，AMLL 端也会多一个无内容节点）。
     *
     * 本用例只锁「不产生空 span」；末可见词 end 的取值由用例 14 单独锁定。
     */
    @Test
    fun `行尾孤立标签不产生空 span`() {
        val lrc = "[00:00:01]<00:00:01>1<00:00:02>2<00:00:03>3<00:00:04>4<00:00:05>"

        val ps = pList(parse(TtmlCodec.toTtml(lrc) ?: error("应产出 TTML")))
        assertEquals(1, ps.size, "只有一行，应只产出一个 <p>")

        val texts = contentSpans(ps[0]).map { it.textContent }
        assertEquals(listOf("1", "2", "3", "4"), texts, "孤立标签不得变成空文本 span")
        assertTrue(texts.none { it.isBlank() }, "任一 span 都不得为空文本")
    }

    // ---------------------------------------------------------------- 用例 14

    /**
     * 行尾孤立标签的时间边界：上一**可见**词 "4" 的 end 必须延伸到孤立标签
     * 起点（5.000），不能停在 4 的 duration 上——否则逐字高亮在 4s~5s 之间空窗。
     */
    @Test
    fun `行尾孤立标签：末可见词的 end 延伸到孤立标签起点`() {
        val lrc = "[00:00:01]<00:00:01>1<00:00:02>2<00:00:03>3<00:00:04>4<00:00:05>"

        val ps = pList(parse(TtmlCodec.toTtml(lrc) ?: error("应产出 TTML")))
        val spans = contentSpans(ps[0])

        val last = spans.last()
        assertEquals("4", last.textContent)
        assertEquals(
            "00:00:05.000",
            last.getAttribute("end"),
            "末可见词 4 的 end 应延伸到孤立标签起点 5.000",
        )
    }
}

