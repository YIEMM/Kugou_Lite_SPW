package cn.spw.kugou.lite.sidecar

import java.util.Locale

/**
 * KRC/LRC → 原始 TTML 转换器（纯函数，无副作用）。
 *
 * ## 为什么存在
 *
 * AMLL into SPW 的 JMX 互通接口（type=TtmlReceiver,version=1）吃**原始 TTML**。
 * 苹果风逐字动画需要毫秒级词元时间，而 [KrcLyrics.toEnhancedLrc] 的增强 LRC
 * 只有厘秒（%02d:%02d.%02d）——直接拿注册表里的增强 LRC 转 TTML 会白白丢 10ms/词。
 * 本转换器直接从**原始 KRC**（毫秒词元）出发，不经增强 LRC 中转。
 *
 * ## 输出契约（对齐上游 AMLL TtmlWriter 金样本，TtmlReader 校验）
 *
 * - 根：`<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
 *   xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word|Line">`
 * - 逐字词：`<span begin="HH:MM:SS.mmm" end="...">词</span>`；整行时整行一个无时间 span
 * - 译文：行内 `<span ttm:role="x-translation">译</span>`——**无独立时间轴**，
 *   与原文行同起点（R6 精神的 TTML 版：译文挂在行内而不是独立行）
 * - 罗马音：行内 `<span ttm:role="x-roman">`
 * - 时间戳：`%02d:%02d:%02d.%03d`（Locale.ROOT，时:分:秒.毫秒，允许 >1 小时）
 * - 转义：& < > " ' 全量（& 必须最先转，否则二次转义）；XML 1.0 非法字符丢弃，输出必须是合法 XML
 *
 * ## 行结束时刻 = 末词唱完的时刻（2026-12-06，用户反馈「转换成 TTML 疑似舍去了行尾部时间」）
 *
 * 词元 end：非末词元 = duration>0 ? 词起点+duration : 下一词元起点；**末词元 = 词起点
 * +duration**（时长缺失才退回行时长）；`<p>` 的 end 与末词吻合。增强 LRC 路径取行尾
 * 孤立标签（[KrcLyrics.toEnhancedLrc] 写的就是「末词开始 + 时长」），两条路径口径一致。
 *
 * 为什么不再「末词延伸到行尾」（旧裁定 R-LYRICO 第二条，2026-12-06 撤销）：KRC 的
 * 行时长是「这一行占到哪里」，不少歌里它一直铺到下一行开头（间奏、换气都算在里头），
 * 末行更是铺到曲末。真机缓存实测（18 首逐字歌、1012 行）90% 的行「末词结束 = 行时长」，
 * 旧规则只在其余 8% 的行上起作用——把末词的高亮拉长 50ms 到 3 分半（唱完了还亮着），
 * `<p>` 的 end 也跟着拖到下一行 / 曲末，正是用户说的「舍去了行尾部时间」。
 * 空文本词元**参与下一词元起点计算**但输出时跳过。
 */
object TtmlCodec {

    /** KRC 行头：[行起始ms,行时长ms]正文。 */
    private val KRC_LINE = Regex("""^\[(\d+),(\d+)](.*)$""")

    /** KRC 词元：<词相对偏移ms,词时长ms,保留位>。 */
    private val KRC_WORD = Regex("""<(\d+),(\d+),(\d+)>""")

    /** LRC 行时间戳：[mm:ss.xx] / [mm:ss] / [mm:ss.xxx]，一行可重复多个。 */
    private val LRC_TIME = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")

    /**
     * 增强 LRC 的逐字标记（行级模式下从正文里剥掉）。
     *
     * ## 为什么小数部分是可选的
     *
     * 宿主自产的增强 LRC 永远是 `<mm:ss.xx>`——[KrcLyrics.formatTimeInner] 写死了
     * `%02d:%02d.%02d`，小数必在。真机 6 个缓存 .lrc 共 2492 个词元**全部**带小数，
     * 无小数形态 0 例。
     *
     * 但外部来源（用户手放的 .lrc、Lyrico 那套写入器）会产出 **`<mm:ss>` 无小数**形态，
     * 例如 `[00:00:01]<00:00:01>1<00:00:02>2<00:00:03>3<00:00:04>4<00:00:05>`。
     * 旧正则强制要求 `\.\d{1,3}`，匹配不上这类词元 → 整串标记被当成歌词正文输出，
     * 用户看到的就是 `<00:00:01>1<00:00:02>2…` 这行原始标记（实测复现）。
     *
     * 所以小数部分必须可省略；同时支持毫秒（3 位）与厘秒（2 位）的既有形态不变。
     */
    private val ENHANCED_WORD = Regex("""<(?:\d{1,2}:)?\d{1,3}:\d{2}(?:\.\d{1,3})?>""")

    /** 逐字词 / 整行内容的输出单元。 */
    private data class Word(val startMs: Long, val endMs: Long, val text: String)

    /** 行级输出单元。 */
    private data class Line(val startMs: Long, val endMs: Long, val words: List<Word>, val lineIndex: Int)

    /**
     * LRC 收集阶段的一条：行起点 + 纯文本正文 + 该行的逐字单元。
     *
     * [cells] 为空表示这行没有词元（普通 LRC / 纯文本译文行），按整行一个 span 输出；
     * 非空时按逐字 span 输出，元素是 (绝对时刻ms, 文本)。
     */
    private data class Entry(
        val startMs: Long,
        val text: String,
        val cells: List<Pair<Long, String>>,
    )

    /**
     * 解析 LRC 时间戳为绝对毫秒。
     *
     * 入参既可能是行首的 `[mm:ss.xx]` 方括号（[LRC_TIME] 的 match），也可能是正文里的
     * `<mm:ss.xx>` 词元尖括号——两种壳都要剥掉再解析。
     *
     * 小数位口径：2 位是**厘秒**（×10ms，`[00:12.34]` → 340ms），3 位是毫秒，
     * 1 位按十分之一秒（×100ms），无小数即 0。
     */
    private fun lrcStampMs(token: String): Long {
        val inner = token.trim('[', ']', '<', '>')
        // 支持两种段数：
        //   MM:SS[.xx]         —— 宿主增强 LRC 与标准 LRC
        //   HH:MM:SS[.xx]      —— Lyrico 那套写入器（用户给的样例就是这种）
        val colonParts = inner.substringBefore('.').split(':')
        val mm = when (colonParts.size) {
            3 -> colonParts[0].toLongOrNull() ?: 0L
            2 -> colonParts[0].toLongOrNull() ?: 0L
            else -> 0L
        }
        val secText: String
        val min: Long
        if (colonParts.size >= 3) {
            // HH:MM:SS：第一段当小时，第二段当分
            min = mm * 60 + (colonParts[1].toLongOrNull() ?: 0L)
            secText = colonParts[2]
        } else if (colonParts.size == 2) {
            min = mm
            secText = colonParts[1]
        } else {
            min = 0L
            secText = colonParts.firstOrNull() ?: "0"
        }
        val sec = secText.toLongOrNull() ?: 0L
        val fracRaw = inner.substringAfter('.', "")
        // 两位是厘秒（×10ms），三位是毫秒；无小数即 0。
        val frac = when (fracRaw.length) {
            0 -> 0L
            1 -> fracRaw.toLongOrNull()?.times(100) ?: 0L
            2 -> fracRaw.toLongOrNull()?.times(10) ?: 0L
            else -> fracRaw.take(3).toLongOrNull() ?: 0L
        }
        return min * 60_000 + sec * 1_000 + frac
    }

    /**
     * 把原始歌词文本（KRC 或 LRC）转成 TTML；无有效行返回 null。
     *
     * 判定走 [KrcLyrics.isKrc]：有毫秒词元 → Word 模式；否则按 LRC 行级 → Line 模式。
     * 增强 LRC（宿主缓存重放路径的 .lrc）会落入 Line 模式——降级但正确：
     * 原始 KRC 主路径（TrackWatcher 预取 / AudioCache 登记）才是毫秒精度的来源。
     *
     * Line 模式下同一时间戳的多条记录会归并为一行：第一条作正文、其余作行内
     * 译文（增强 LRC 的译文行与原文行同 ts，详 [fromLrc] 的注释）。
     *
     * `[offset:N]` **不参与计算**，时间戳一律照原样：与 [KrcLyrics.toEnhancedLrc] 同一口径
     * （它只是把这一行原样带进增强 LRC，不据此平移时间）。宿主重放增强 LRC 与本转换器
     * 读到的是同一组时间，两条路径不会因为这个值差出一个偏移。
     */
    fun toTtml(raw: String): String? {
        if (raw.isBlank()) return null
        return if (KrcLyrics.isKrc(raw)) fromKrc(raw) else fromLrc(raw)
    }

    // ------------------------------------------------------------ KRC（毫秒逐字）

    private fun fromKrc(krc: String): String? {
        val lines = ArrayList<Line>()
        for (rawLine in krc.lineSequence()) {
            val t = rawLine.trim()
            val m = KRC_LINE.find(t) ?: continue
            val lineStart = m.groupValues[1].toLongOrNull() ?: continue
            val lineDur = m.groupValues[2].toLongOrNull() ?: 0L
            val lineEnd = lineStart + lineDur
            val body = m.groupValues[3]

            // 先收集全部词元（含空文本——它们的起点是下一词元的边界），
            // 再补 end（规则见类注释「行结束时刻」），输出时才跳过空文本。
            data class Tok(val startMs: Long, val dur: Long, val text: String)
            val toks = ArrayList<Tok>()
            val matches = KRC_WORD.findAll(body).toList()
            for ((idx, wm) in matches.withIndex()) {
                val offset = wm.groupValues[1].toLongOrNull() ?: 0L
                val dur = wm.groupValues[2].toLongOrNull() ?: 0L
                val textStart = wm.range.last + 1
                val textEnd = if (idx + 1 < matches.size) matches[idx + 1].range.first else body.length
                val text = if (textStart < textEnd) body.substring(textStart, textEnd) else ""
                toks.add(Tok(lineStart + offset, dur, text))
            }

            val words = ArrayList<Word>()
            if (toks.isEmpty()) {
                // 无词元标记的 KRC 行：整行一个无时间 span（上游 TtmlWriter 对
                // word.timed=false 的行正是这个形状）。
                if (body.isNotBlank()) words.add(Word(-1L, -1L, body))
            } else {
                // 末词 = 最后一个带非空白文本的词元，它唱完的时刻就是行尾时间。
                // 孤立的空白词元（有的 KRC 把空格单列成一个时长为 0 的词元）不算末词。
                val tailIdx = toks.indexOfLast { it.text.isNotBlank() }
                val tailEnd = if (tailIdx < 0) lineEnd else toks[tailIdx].let { if (it.dur > 0) it.startMs + it.dur else lineEnd }
                for ((idx, tok) in toks.withIndex()) {
                    // 末词按自己的时长收尾（见类注释「行结束时刻」）；没有时长才退回行时长。
                    // 非末词元仍是 duration>0 ? 起点+duration : 下一词元起点。
                    val end = when {
                        idx == tailIdx -> tailEnd
                        // 末词之后的空白词元跟着末词结束，不越过 p 的 end
                        idx > tailIdx -> maxOf(tok.startMs, tailEnd)
                        tok.dur > 0 -> tok.startMs + tok.dur
                        else -> toks[idx + 1].startMs
                    }
                    if (tok.text.isNotEmpty()) words.add(Word(tok.startMs, end, tok.text))
                }
            }
            // 行结束 = 唱到最后一个词的时刻（末词之后的空白词元与它同时结束）。
            // 无逐字时间的整行 span（startMs < 0）仍用行时长。
            val lineDone = if (words.any { it.startMs >= 0 }) words.maxOf { it.endMs } else lineEnd
            lines.add(Line(lineStart, lineDone, words, lines.size))
        }
        // 一个词都没有的行不产出空段落（交接文档 HANDOFF-amll-interop.md §5.2）：
        // 只有行首时间戳、没有词元的行（伴奏、或词元被裁掉）以前照样产出空的 `<p>`，
        // 整份只有这种行时返回的是一段空 TTML 而不是 null，与 LRC 分支的语义不一致。
        //
        // 这一行仍留在 [lines] 里占住下标，由 [render] 跳过：KrcLyrics 的译文数组按
        // 「有时间戳的歌词行」行序对齐（见 [render]），直接跳过会让它后面所有行的译文错位一行。
        if (lines.none { it.words.isNotEmpty() }) return null

        val hasWordTiming = lines.any { line -> line.words.any { it.startMs >= 0 } }
        val translation = KrcLyrics.extractTranslation(krc)
        val romanization = KrcLyrics.extractRomanization(krc)
        return render(lines, if (hasWordTiming) "Word" else "Line", translation, romanization)
    }

    // ------------------------------------------------------------ LRC（行级）

    private fun fromLrc(lrc: String): String? {
        // 一行可能带多个时间戳（[mm:ss][mm:ss]文本）：每个时间戳各产出一条行。
        val entries = ArrayList<Entry>()
        for (rawLine in lrc.lineSequence()) {
            val t = rawLine.trim()
            val matches = LRC_TIME.findAll(t).toList()
            if (matches.isEmpty()) continue
            val last = matches.last()
            val bodyRaw = t.substring(last.range.last + 1)

            // 先按词元切出逐字单元；没有词元就是普通整行 LRC。
            // 词元时间是**绝对时刻**（Lyrico 与宿主增强 LRC 口径一致），不是行内偏移。
            val cells = ArrayList<Pair<Long, String>>()
            val wordMatches = ENHANCED_WORD.findAll(bodyRaw).toList()
            for ((idx, wm) in wordMatches.withIndex()) {
                val textStart = wm.range.last + 1
                val textEnd = if (idx + 1 < wordMatches.size) wordMatches[idx + 1].range.first else bodyRaw.length
                val text = if (textStart < textEnd) bodyRaw.substring(textStart, textEnd) else ""
                cells.add(lrcStampMs(wm.value) to text)
            }
            // 正文纯文本 = 剥掉全部词元标记后的内容（用于「有没有字」的判定与译文行识别）。
            val content = ENHANCED_WORD.replace(bodyRaw, "").trim()
            if (content.isEmpty()) continue

            // 词元文本拼起来必须与剥标记后的正文一致，否则这行不是「词元 + 文本」结构
            // （例如正文里本来就有 < > 之类），退回整行模式，避免把字吃掉。
            val wordsText = cells.joinToString("") { it.second }
            val usableCells = if (wordsText.trim() == content) cells else emptyList()

            for (m in matches) {
                entries.add(Entry(lrcStampMs(m.value), content, usableCells))
            }
        }
        if (entries.isEmpty()) return null

        // 稳定排序：多时间戳行展开后保持原有先后。同一时间戳内「谁先出现」
        // 靠这个稳定性决定——KrcLyrics.toEnhancedLrc 正是「原文行在前、
        // 译文行紧随其后」，排序不稳定就会把主副文本认反。
        val sorted = entries.sortedBy { it.startMs }

        // ------------------------------------------------------------------
        // 为什么要按时间戳归并（R6 留下的伤疤，务必别再拆开）
        //
        // 增强 LRC 的译文行**复用原文行的时间戳**，这是宿主歌词模型的硬性要求：
        // 宿主靠「相同时间戳」把紧随其后的一行识别成上一行的副文本
        // （pureSubText），逐字单元来自主文本行。所以 AudioCache 写出的 .lrc
        // 里，每对有译文的歌词都是这样紧挨着的两条：
        //
        //     [00:12.34]<00:12.34>不<00:12.60>小<00:12.90>心
        //     [00:12.34]不小心说出
        //
        // 这种 .lrc 只有 <mm:ss.xx> 词元、没有 <ms,ms,0> 词元，
        // KrcLyrics.isKrc 判 false，App 重启后从缓存重放时**必然**走到本函数
        // （PlaybackBridge 注册表未命中就把这个文件原样读回来）——生产常态路径。
        //
        // 旧实现在这里「同 ts 各建一行」，行 end 又取「下一条记录的起点」：
        // 原文行的 end 等于它自己的 begin（零时长），译文行反而吃满整段，
        // 主副文本倒置；上游 TtmlReader 再用 maxOf(start + 1, end) 兜底，
        // 把原文行压成 1ms —— 真机表现就是「原文闪一下、译文占满整个时长」。
        //
        // 正确形状：同一时间戳的第一条是**正文行**，其余几条合并成该行的
        // **行内译文**（render 输出的 ttm:role="x-translation" span，无独立
        // 时间轴），译文不再独立成 <p>。
        // ------------------------------------------------------------------

        /** 同一时间戳归并后的一组：第一条为正文，其余为行内译文（按出现顺序）。 */
        data class Group(
            val ts: Long,
            val mainText: String,
            val cells: List<Pair<Long, String>>,
            val subTexts: List<String>,
        )

        val groups = ArrayList<Group>()
        var i = 0
        while (i < sorted.size) {
            val ts = sorted[i].startMs
            val mainText = sorted[i].text
            val subs = ArrayList<String>()
            var j = i + 1
            while (j < sorted.size && sorted[j].startMs == ts) {
                val sub = sorted[j].text
                // 与正文一字不差（同一句被重复打了两个相同时间戳）不算译文，
                // 否则内容会在行内凭空出现第二遍。
                if (sub != mainText) subs.add(sub)
                j++
            }
            groups.add(Group(ts, mainText, sorted[i].cells, subs))
            i = j
        }

        val lines = ArrayList<Line>(groups.size)
        // 与 lines 下标对齐（render 按 line.lineIndex 取用）；空串 = 该行无译文。
        val translation = ArrayList<String>(groups.size)
        for ((idx, g) in groups.withIndex()) {
            // 行结束时刻，依次看三处（2026-12-06，用户反馈「转换成 TTML 疑似舍去了行尾部时间」）：
            //   1. 行尾孤立标签：宿主写出的增强 LRC 每行末尾都有，它是末词的开始 + 时长，
            //      也就是这一行唱完的时刻。以前只拿它给末词补 end，p 的 end 仍取下一行
            //      起点——唱完的那行要等下一行开口才结束，末行还被截成「起点 + 3000ms」。
            //      只在它晚于行起点时才可信（乱序文件里照用会产出 end 早于 begin 的 p）。
            //   2. 下一个**严格大于**本行起点的时间戳。取「下一条记录」会撞上同 ts 的译文行，
            //      把正文行压成零时长（见上面的说明）。
            //   3. 末行 +3000ms（上游 parseLrc 同款兜底）。
            val nextStart = if (idx + 1 < groups.size) groups[idx + 1].ts else g.ts + 3_000
            val tail = g.cells.lastOrNull()?.takeIf { it.second.isEmpty() }?.first
            val end = if (tail != null && tail > g.ts) tail else nextStart

            // 有词元 → 逐字 span；无词元 → 整行一个无时间 span（原行为不变）。
            val words: List<Word> = if (g.cells.isEmpty()) {
                listOf(Word(-1L, -1L, g.mainText))
            } else {
                // 时间边界规则与 fromKrc 一致：每个词元的 end 取「下一个词元的起点」，
                // 末**可见**词按行尾收。行尾孤立标签（只有时间戳、其后无文本）
                // 因此只贡献下界、自己不产出 span —— 这正是「孤立标签参与边界计算
                // 但不产生空 span」的实现点（用户样例 <00:00:04>4<00:00:05>）。
                g.cells.mapIndexedNotNull { ci, (start, text) ->
                    if (text.isEmpty()) {
                        null
                    } else {
                        val nextStart = g.cells.getOrNull(ci + 1)?.first
                        Word(start, nextStart ?: end, text)
                    }
                }
            }
            lines.add(Line(g.ts, end, words, lines.size))
            // 增强 LRC 正常只有一条译文；若同一 ts 上还堆了多条（异常输入），
            // 按出现顺序用空格连成一段，避免丢内容。
            translation.add(g.subTexts.joinToString(" "))
        }
        // 时间模式恒为 "Line"：宿主与上游都按「LRC = 行级」读这份输出，
        // 逐字 span 是否存在由 span 上有没有 begin 表达，不由 timing 属性表达。
        // （早期这里若按「有没有词元」翻转成 Word，会把普通 LRC 的根属性改坏。）
        return render(lines, "Line", translation, emptyList())
    }

    // ------------------------------------------------------------ 渲染

    private fun render(
        lines: List<Line>,
        timing: String,
        translation: List<String>,
        romanization: List<String>,
    ): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
        append("<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\" ")
        append("xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\" itunes:timing=\"").append(timing).append("\">")
        append("<body><div>")
        for (line in lines) {
            // 没有任何词的行不产出空段落；它留在列表里只是为了占住译文的行序下标（见 fromKrc）
            if (line.words.isEmpty()) continue
            append("<p begin=\"").append(stamp(line.startMs)).append("\" end=\"").append(stamp(line.endMs)).append("\">")
            for (word in line.words) {
                append("<span")
                if (word.startMs >= 0) {
                    append(" begin=\"").append(stamp(word.startMs)).append("\" end=\"").append(stamp(word.endMs)).append("\"")
                }
                append('>').append(escape(word.text)).append("</span>")
            }
            // 译文/罗马音：行内 role span，无独立时间轴（与原文行同起点，R6 精神）。
            // KrcLyrics 的数组按「有时间的歌词行」行序对齐，空串=该行无译文。
            translation.getOrNull(line.lineIndex)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                append("<span ttm:role=\"x-translation\">").append(escape(it)).append("</span>")
            }
            romanization.getOrNull(line.lineIndex)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                append("<span ttm:role=\"x-roman\">").append(escape(it)).append("</span>")
            }
            append("</p>")
        }
        append("</div></body></tt>")
    }

    /** HH:MM:SS.mmm（Locale.ROOT，>1 小时自然进位；负值钳 0）。 */
    private fun stamp(ms: Long): String {
        val v = ms.coerceAtLeast(0)
        return String.format(
            Locale.ROOT, "%02d:%02d:%02d.%03d",
            v / 3_600_000, v / 60_000 % 60, v / 1_000 % 60, v % 1_000,
        )
    }

    /**
     * & < > " ' 全量转义；& 必须最先，否则实体被二次转义。
     *
     * 另外，XML 1.0 不允许的字符直接丢掉（2026-12-12，交接文档 HANDOFF-amll-interop.md §5.3）：
     * 控制字符里只留 \t \n \r，其余 U+0000–U+001F、U+FFFE / U+FFFF、落单的代理项全都不可见，
     * 留着却会让整份 TTML 不再是合法 XML —— AMLL 那边解析失败、**整首拒收**
     * （重试 3 次后这首歌就没有歌词了）。合法的代理对（emoji 之类）按码点读，原样保留。
     */
    private fun escape(s: String): String {
        val legal = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (isXmlChar(cp)) legal.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return legal.toString()
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    /** XML 1.0 的 Char 产生式：`#x9 | #xA | #xD | [#x20-#xD7FF] | [#xE000-#xFFFD] | [#x10000-#x10FFFF]`。 */
    private fun isXmlChar(cp: Int): Boolean =
        cp == 0x9 || cp == 0xA || cp == 0xD ||
            cp in 0x20..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF
}
