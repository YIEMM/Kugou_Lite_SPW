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
 * - 行结束时刻 = 行尾时间（增强 LRC 的行尾孤立标签 / KRC 末词的开始 + 时长），
 *   `<p>` 的 end 与末词的 end 吻合，两条路径一致（2026-12-06，用户反馈「舍去了行尾部时间」）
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

        // 第 1 行：p begin = 行起点；end = 末词「脂」的结束时刻 494+247+116=857。
        // 2026-12-06 翻转（用户反馈「转换成 TTML 疑似舍去了行尾部时间」）：旧断言是
        // 行起点+行时长 2709，那等于把末词唱完之后的间奏也算进这一行，见用例 18。
        val p0 = ps[0]
        assertEquals("00:00:00.494", p0.getAttribute("begin"))
        assertEquals("00:00:00.857", p0.getAttribute("end"))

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
        // 词 2 是行内最后一个词元 → end = 它自己的时长：741+116 = 857ms。
        // 2026-12-06 翻转：旧断言是行起点+行时长 2709ms（裁定 3「末词延伸到行尾」），
        // 行时长里多出来的 1.8 秒并不是这个词在唱，见用例 18。
        assertEquals("00:00:00.857", words[1].getAttribute("end"))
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

    // ---------------------------------------------------------------- 用例 15

    /**
     * 用户反馈「转换成 TTML 歌词，疑似舍去了行尾部时间」——缓存重放（增强 LRC）路径。
     *
     * 缓存的增强 LRC（[KrcLyrics.toEnhancedLrc] 的产出）每行末尾都有一个孤立标签，
     * 它是末词的开始 + 时长，也就是这一行**唱完的时刻**。以前 fromLrc 只拿它给末词
     * 补 end，`<p>` 的 end 仍取「下一行的起点」——行尾时间等于被丢了：
     * 唱完的那一行要等到下一行开口才结束，末行更是被截成「起点 + 3000ms」，
     * 末词的 end 反而超出了它所在的 p。
     *
     * 样本取自真机缓存 `Cocopops - Ivoris.lrc` 的前三行歌词（时间、词元原样）。
     */
    @Test
    fun `增强 LRC 的行尾孤立标签就是行结束时刻`() {
        val lrc = """
            [00:01.07]<00:01.07>Let's <00:01.28>stay <00:01.49>in <00:01.73>our <00:02.00>dewdrop<00:02.67>
            [00:03.04]<00:03.04>Catch <00:03.23>it <00:03.42>and <00:03.60>we <00:03.81>cruise <00:04.22>off<00:04.53>
            [00:04.75]<00:04.75>See <00:04.96>you <00:05.18>in <00:05.39>the <00:05.63>morning <00:06.75>with <00:06.98>my <00:07.23>Cocopops<00:08.78>
        """.trimIndent()

        val ps = pList(parse(TtmlCodec.toTtml(lrc) ?: error("增强 LRC 应产出 TTML")))
        assertEquals(3, ps.size)

        // 第 1 行：行尾标签 2.670，不是下一行起点 3.040
        assertEquals("00:00:01.070", ps[0].getAttribute("begin"))
        assertEquals("00:00:02.670", ps[0].getAttribute("end"), "p 的 end 应是行尾孤立标签的时刻，而不是下一行的起点")
        // 第 2 行：行尾标签 4.530，不是下一行起点 4.750
        assertEquals("00:00:03.040", ps[1].getAttribute("begin"))
        assertEquals("00:00:04.530", ps[1].getAttribute("end"))
        // 末行：行尾标签 8.780，不再是「起点 + 3000ms」的 7.750
        assertEquals("00:00:04.750", ps[2].getAttribute("begin"))
        assertEquals("00:00:08.780", ps[2].getAttribute("end"), "末行也应唱到行尾标签为止，而不是被截成起点 + 3000ms")

        // 每行的末词 end 与所在 p 的 end 吻合（末词不会超出 p，p 也不拖到下一行）
        for (p in ps) {
            val last = contentSpans(p).last()
            assertEquals(p.getAttribute("end"), last.getAttribute("end"), "末词的 end 应与 p 的 end 吻合")
        }
    }

    // ---------------------------------------------------------------- 用例 16

    /**
     * 行尾孤立标签只在它晚于行起点时才可信：乱序 / 损坏的文件里它可能不晚于行起点，
     * 照用会产出 end 早于 begin 的 p（上游 TtmlReader 会把它压成 1ms）。这时退回老规则。
     */
    @Test
    fun `行尾孤立标签不晚于行起点时退回下一行起点`() {
        val lrc = """
            [00:05.00]<00:05.00>甲<00:05.50>乙<00:05.00>
            [00:09.00]下一行
        """.trimIndent()

        val ps = pList(parse(TtmlCodec.toTtml(lrc) ?: error("应产出 TTML")))
        assertEquals("00:00:05.000", ps[0].getAttribute("begin"))
        assertEquals("00:00:09.000", ps[0].getAttribute("end"), "行尾标签 5.000 不晚于行起点，不可信，end 取下一行起点")
        assertEquals("00:00:12.000", ps[1].getAttribute("end"), "没有行尾标签的行仍是起点 + 3000ms")
    }

    // ---------------------------------------------------------------- 用例 17

    /**
     * 行与行在时间上可以重叠（对唱、和声）：p 的 end 仍取行尾标签，不夹到下一行起点。
     * KRC 路径的 p end = 末词结束时刻，同样不看下一行——两条路径口径一致。
     */
    @Test
    fun `行尾孤立标签晚于下一行起点时不夹断`() {
        val lrc = """
            [00:01.00]<00:01.00>啊<00:01.40><00:02.50>
            [00:02.00]<00:02.00>下一行
        """.trimIndent()

        val ps = pList(parse(TtmlCodec.toTtml(lrc) ?: error("应产出 TTML")))
        assertEquals("00:00:02.500", ps[0].getAttribute("end"), "行尾标签 2.500 晚于下一行起点 2.000，不夹断")
    }

    // ---------------------------------------------------------------- 用例 18

    /**
     * 用户反馈「转换成 TTML 歌词，疑似舍去了行尾部时间」——KRC 路径。
     *
     * KRC 的行时长是「这一行占到哪里」：不少歌里它一直铺到下一行开头（间奏、换气
     * 都算在里头），末行更是铺到整首歌结束。旧规则（裁定 3）让末词一律延伸到行时长，于是：
     *   - 末词自己的演唱时长（`<偏移,时长,0>` 的时长）被丢掉，高亮被拉长到下一行才收；
     *   - `<p>` 的 end 也跟着拖到下一行 / 曲末。
     * 真机缓存实测（18 首逐字歌、1012 行）：90% 的行「末词结束 = 行时长」，旧规则无感；
     * 其余 8% 行时长更长（多 50ms 到 3 分半），正是「唱完了还亮着」的那些行。
     *
     * 新规则：末词按自己的时长收尾，`<p>` 的 end 与它吻合——与 `.lrc` 的行尾孤立标签
     * （[KrcLyrics.toEnhancedLrc] 写的「末词开始 + 时长」）是同一个时刻。
     * 样本取自真机缓存：ヨルシカ「花に亡霊」的一行、Summer Dream 的末行（秒数原样）。
     */
    @Test
    fun `KRC 末词按自己的时长收尾，p 的 end 不再拖到行时长`() {
        val krc = """
            [9200,2984]<0,300,0>風<300,300,0>を<600,316,0>待<916,118,0>っ<1034,326,0>て<1360,352,0>た
            [205435,216000]<0,5382,0>all <5382,253,0>of <5635,1675,0>world
        """.trimIndent()

        val ps = pList(parse(TtmlCodec.toTtml(krc) ?: error("KRC 应产出 TTML")))
        assertEquals(2, ps.size)

        // 第 1 行：末词「た」从 9200+1360=10560 起、唱 352ms → 10912 结束；
        // 不是按行时长收尾的 9200+2984=12184
        assertEquals("00:00:09.200", ps[0].getAttribute("begin"))
        assertEquals("00:00:10.912", ps[0].getAttribute("end"), "p 的 end 应是末词唱完的时刻，而不是行时长")
        val last0 = contentSpans(ps[0]).last()
        assertEquals("た", last0.textContent)
        assertEquals("00:00:10.560", last0.getAttribute("begin"))
        assertEquals("00:00:10.912", last0.getAttribute("end"), "末词按自己的时长收尾")

        // 非末词的规则不变：有时长 = 起点 + 时长
        val first0 = contentSpans(ps[0]).first()
        assertEquals("00:00:09.200", first0.getAttribute("begin"))
        assertEquals("00:00:09.500", first0.getAttribute("end"))

        // 末行：KRC 行时长 216 秒（铺到曲末），末词 world 只唱 1675ms
        assertEquals("00:03:25.435", ps[1].getAttribute("begin"))
        assertEquals("00:03:32.745", ps[1].getAttribute("end"), "末行唱完就结束，不再挂到曲末")
        val last1 = contentSpans(ps[1]).last()
        assertEquals("world", last1.textContent)
        assertEquals("00:03:31.070", last1.getAttribute("begin"))
        assertEquals("00:03:32.745", last1.getAttribute("end"))
    }

    // ---------------------------------------------------------------- 用例 19

    /**
     * 末词自己没有时长（`<偏移,0,0>`）时无从得知它唱到何时，仍退回行时长——
     * 这是旧规则唯一还成立的场景。
     */
    @Test
    fun `KRC 末词没有时长时仍退回行时长`() {
        val krc = "[1000,2000]<0,500,0>甲<500,0,0>乙"

        val ps = pList(parse(TtmlCodec.toTtml(krc) ?: error("应产出 TTML")))
        assertEquals(1, ps.size)
        val last = contentSpans(ps[0]).last()
        assertEquals("乙", last.textContent)
        assertEquals("00:00:03.000", last.getAttribute("end"), "末词没有时长 → 行尾 1000+2000")
        assertEquals("00:00:03.000", ps[0].getAttribute("end"))
    }

    // ---------------------------------------------------------------- 用例 20

    /**
     * 同一首歌，首次播放走 KRC、缓存后重放走增强 LRC，两条路径必须给出同一条时间轴。
     * 以前两边各算各的：KRC 路径的 p end = 行时长，LRC 路径 = 下一行起点，同一行歌词
     * 两次播放的结束时刻不一样。
     *
     * 夹具的时间都取 10ms 的整数倍：增强 LRC 只有厘秒精度，这样两条路径没有取整误差。
     */
    @Test
    fun `同一首歌走 KRC 与走缓存增强 LRC 得到同一条时间轴`() {
        val krc = """
            [1000,2000]<0,500,0>あ<500,400,0>い<900,300,0>う
            [3500,1600]<0,600,0>え<600,500,0>お
        """.trimIndent()
        val lrc = KrcLyrics.toEnhancedLrc(krc, withTranslation = false)
        assertTrue(lrc.contains("<00:02.20>"), "前提：增强 LRC 的行尾孤立标签应是末词结束 2.20，实际：\n$lrc")

        val a = pList(parse(TtmlCodec.toTtml(krc) ?: error("KRC 应产出 TTML")))
        val b = pList(parse(TtmlCodec.toTtml(lrc) ?: error("增强 LRC 应产出 TTML")))
        assertEquals(2, a.size)
        assertEquals(a.size, b.size, "两条路径的行数应相同")

        for (i in a.indices) {
            assertEquals(a[i].getAttribute("begin"), b[i].getAttribute("begin"), "第 $i 行 begin")
            assertEquals(a[i].getAttribute("end"), b[i].getAttribute("end"), "第 $i 行 end")
            fun spans(p: Element) = contentSpans(p).map { Triple(it.getAttribute("begin"), it.getAttribute("end"), it.textContent) }
            assertEquals(spans(a[i]), spans(b[i]), "第 $i 行逐字时间")
        }

        // 行结束时刻本身也钉死：末词结束 = 行起点 + 偏移 + 时长（1000+900+300 / 3500+600+500）
        assertEquals("00:00:02.200", a[0].getAttribute("end"))
        assertEquals("00:00:04.600", a[1].getAttribute("end"))
    }

    // ---------------------------------------------------------------- 用例 21

    /**
     * 交接文档 HANDOFF-amll-interop.md §5.2：KRC 分支「全空返回 null」不成立。
     * 行首时间戳在、但一个词都没有（纯伴奏行、或上游裁掉了词元的行）时，
     * 以前照样建一条空 `<p>` —— 整份只有这种行时返回的不是 null 而是一段空 TTML；
     * 夹在正常行之间时多出一个空段落。LRC 分支对同样的输入是跳过。
     */
    @Test
    fun `KRC 没有任何词的行不产出空段落`() {
        val mixed = "[1000,500]<0,500,0>你好\n[2000,300]\n[3000,200]<0,0,0>\n[4000,500]<0,500,0>世界"
        val ps = pList(parse(TtmlCodec.toTtml(mixed) ?: error("应产出 TTML")))
        assertEquals(listOf("你好", "世界"), ps.map { it.textContent })
        assertTrue(ps.none { it.textContent.isBlank() })
    }

    @Test
    fun `KRC 整份只有空行时返回 null`() {
        assertNull(TtmlCodec.toTtml("[1000,500]\n[2000,300]\n"))
        assertNull(TtmlCodec.toTtml("[1000,500]<0,0,0>\n[2000,300]   \n"))
    }

    /**
     * 空行仍要占住译文的行序下标：`KrcLyrics` 的译文数组按「有时间戳的歌词行」行序对齐，
     * 间奏行在数组里也有一格。空行要是被直接扔掉，它后面每一行的译文都会错位一行。
     */
    @Test
    fun `空行之后的译文仍然对得上`() {
        val language = "eyJjb250ZW50IjpbeyJ0eXBlIjoxLCJseXJpY0NvbnRlbnQiOltbIuS9oOWlvSJdLFtdLFsi5LiW55WMIl1dfV19"
        val krc = "[language:$language]\n" +
            "[1000,500]<0,500,0>こんにちは\n" +
            "[3000,2000]\n" +
            "[6000,500]<0,500,0>せかい"

        val ps = pList(parse(TtmlCodec.toTtml(krc) ?: error("应产出 TTML")))

        assertEquals(listOf("こんにちは", "せかい"), ps.map { p -> contentSpans(p).joinToString("") { it.textContent } })
        assertEquals("你好", roleSpan(ps[0], "x-translation")?.textContent)
        assertEquals("世界", roleSpan(ps[1], "x-translation")?.textContent)
    }

    // ---------------------------------------------------------------- 用例 22

    /**
     * 交接文档 HANDOFF-amll-interop.md §5.3 第一条：`escape` 不剔除 XML 1.0 非法字符。
     *
     * 歌词正文里混进控制字符（U+001F 以下除 \t \n \r 外的、U+FFFE / U+FFFF、落单的代理项）时，
     * 转义出来的 TTML 不再是合法 XML：AMLL 那边解析返回 null → 整首拒收，
     * 重试 3 次之后这首歌就没有歌词。这些字符全都不可见，直接丢掉即可，可见文字一个不动。
     *
     * Kotlin 源码里不能写 `\uXXXX` 转义（kapt 失败），非法字符一律用 `Char(0x…)` 拼出来。
     */
    @Test
    fun `歌词里的 XML 非法字符被丢掉，整份 TTML 仍是合法 XML`() {
        fun bad(vararg codes: Int) = buildString { codes.forEach { append(Char(it)) } }
        val bads = bad(0x00, 0x08, 0x0B, 0x0C, 0x1F, 0xFFFE, 0xFFFF, 0xD83D) // 末尾是落单的高位代理项
        val emoji = Char(0xD83D).toString() + Char(0xDE00) // 合法的代理对，必须原样保留
        val krc = "[1000,2000]<0,500,0>a${bads}b<500,500,0>c\td${Char(0xD800)}$emoji"

        val ttml = TtmlCodec.toTtml(krc) ?: error("应产出 TTML")

        // 改前这里抛 SAXParseException（An invalid XML character）
        val words = contentSpans(pList(parse(ttml))[0]).map { it.textContent }
        assertEquals(listOf("ab", "c\td$emoji"), words, "非法字符丢掉，制表符与合法的代理对留着")
    }

    /** 行内译文走的是同一个 escape：非法字符在译文里同样不能让整份 TTML 失效。 */
    @Test
    fun `译文里的 XML 非法字符同样被丢掉`() {
        val lrc = "[00:01.00]原文\n[00:01.00]译文${Char(0x02)}末${Char(0xFFFE)}尾"

        val ttml = TtmlCodec.toTtml(lrc) ?: error("应产出 TTML")

        val p = pList(parse(ttml)).single()
        assertEquals("原文", contentSpans(p).single().textContent)
        assertEquals("译文末尾", roleSpan(p, "x-translation")?.textContent)
    }
}

