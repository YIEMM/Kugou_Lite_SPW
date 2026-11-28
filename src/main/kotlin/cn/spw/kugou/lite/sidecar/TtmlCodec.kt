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
 * - 转义：& < > " ' 全量（& 必须最先转，否则二次转义）
 *
 * ## 词元结束时刻规则（对齐 Lyrico parseKrc，见账本 R-LYRICO）
 *
 * 词元 end 规则（账本 R-LYRICO，第二条优先）：非末词元 = duration>0 ? 词起点+duration
 * : 下一词元起点；**行内最后一个词元恒 = 行起点+行时长**（延伸到行尾，避免逐字
 * 高亮在行尾出现空窗）。空文本词元**参与下一词元起点计算**但输出时跳过。
 */
object TtmlCodec {

    /** KRC 行头：[行起始ms,行时长ms]正文。 */
    private val KRC_LINE = Regex("""^\[(\d+),(\d+)](.*)$""")

    /** KRC 词元：<词相对偏移ms,词时长ms,保留位>。 */
    private val KRC_WORD = Regex("""<(\d+),(\d+),(\d+)>""")

    /** LRC 行时间戳：[mm:ss.xx] / [mm:ss] / [mm:ss.xxx]，一行可重复多个。 */
    private val LRC_TIME = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")

    /** 增强 LRC 的 <mm:ss.xx> 逐字标记（行级模式下剥成纯文本）。 */
    private val ENHANCED_WORD = Regex("""<\d{1,2}:\d{2}\.\d{1,3}>""")

    /** 逐字词 / 整行内容的输出单元。 */
    private data class Word(val startMs: Long, val endMs: Long, val text: String)

    /** 行级输出单元。 */
    private data class Line(val startMs: Long, val endMs: Long, val words: List<Word>, val lineIndex: Int)

    /**
     * 把原始歌词文本（KRC 或 LRC）转成 TTML；无有效行返回 null。
     *
     * 判定走 [KrcLyrics.isKrc]：有毫秒词元 → Word 模式；否则按 LRC 行级 → Line 模式。
     * 增强 LRC（宿主缓存重放路径的 .lrc）会落入 Line 模式——降级但正确：
     * 原始 KRC 主路径（TrackWatcher 预取 / AudioCache 登记）才是毫秒精度的来源。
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
            // 再按 Lyrico 规则补 end，输出时才跳过空文本。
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
                for ((idx, tok) in toks.withIndex()) {
                    // 裁定 3（账本 R-LYRICO 第二条优先）：末词元恒延伸到行尾——
                    // KRC 末词 duration 常只覆盖音节，其后是拖腔/间奏，按 duration
                    // 收尾会让逐字高亮在行尾留下空窗；p 的 end 与末词 end 吻合，
                    // 时间轴连续。非末词元才按 duration>0 ? 起点+duration : 下一词元起点。
                    val end = when {
                        idx + 1 == toks.size -> lineEnd
                        tok.dur > 0 -> tok.startMs + tok.dur
                        else -> toks[idx + 1].startMs
                    }
                    if (tok.text.isNotEmpty()) words.add(Word(tok.startMs, end, tok.text))
                }
            }
            lines.add(Line(lineStart, lineEnd, words, lines.size))
        }
        if (lines.isEmpty()) return null

        val hasWordTiming = lines.any { line -> line.words.any { it.startMs >= 0 } }
        val translation = KrcLyrics.extractTranslation(krc)
        val romanization = KrcLyrics.extractRomanization(krc)
        return render(lines, if (hasWordTiming) "Word" else "Line", translation, romanization)
    }

    // ------------------------------------------------------------ LRC（行级）

    private fun fromLrc(lrc: String): String? {
        // 一行可能带多个时间戳（[mm:ss][mm:ss]文本）：每个时间戳各产出一条行。
        val entries = ArrayList<Pair<Long, String>>()
        for (rawLine in lrc.lineSequence()) {
            val t = rawLine.trim()
            val matches = LRC_TIME.findAll(t).toList()
            if (matches.isEmpty()) continue
            val last = matches.last()
            val content = ENHANCED_WORD.replace(t.substring(last.range.last + 1), "").trim()
            if (content.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: continue
                val sec = m.groupValues[2].toLongOrNull() ?: 0L
                // 2 位小数是厘秒（120ms），3 位是毫秒——padEnd(3) 统一口径。
                val frac = m.groupValues[3].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                entries.add(min * 60_000 + sec * 1_000 + frac to content)
            }
        }
        if (entries.isEmpty()) return null

        // 稳定排序：多时间戳行展开后保持原有先后。
        val sorted = entries.sortedBy { it.first }
        val lines = ArrayList<Line>()
        for ((idx, e) in sorted.withIndex()) {
            // 行 end = 下一行起点；末行 +3000ms（上游 parseLrc 同款兜底）。
            val end = if (idx + 1 < sorted.size) sorted[idx + 1].first else e.first + 3_000
            lines.add(Line(e.first, end, listOf(Word(-1L, -1L, e.second)), lines.size))
        }
        return render(lines, "Line", emptyList(), emptyList())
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

    /** & < > " ' 全量转义；& 必须最先，否则实体被二次转义。 */
    private fun escape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
