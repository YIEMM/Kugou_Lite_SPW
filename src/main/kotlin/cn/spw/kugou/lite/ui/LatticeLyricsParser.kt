package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.KrcLyrics

/** 逐字歌词音节（绝对起始时间 + 文本 + 可选结束时间）。 */
internal data class LatticeWord(
    val startMs: Long,
    val text: String,
    val endMs: Long = Long.MAX_VALUE,
)

/** 一行同步歌词（可选逐字音节与同时间戳译文行）。 */
internal data class LatticeLyricLine(
    val timeMs: Long,
    val text: String,
    val words: List<LatticeWord> = emptyList(),
    val translation: String? = null,
    val endMs: Long = Long.MAX_VALUE,
)

/**
 * 拼接墙歌词解析器（覆盖增强 LRC、普通 LRC、双语同戳译文与原始 KRC）。
 *
 * 修复的 6 类历史问题：
 * 1. 多时间戳复用行 `[00:24.10][01:36.20]副歌` —— 拆分成多条独立时间点行
 * 2. UTF-8 BOM `\uFEFF` 与 `[offset:±ms]` 全局偏移 —— 正确剥离并应用到每行/每字时间
 * 3. 增强 LRC 首字前纯文本前缀丢失 + 行末结束戳 `<mm:ss.xx>` —— 保留前缀并算出末字 `endMs`
 * 4. 同时间戳双语/译文行冲突 —— 合并到同一行的 `translation` 字段，避免顶掉逐字高亮主行
 * 5. 原始 KRC 格式兜底 —— 通过 [KrcLyrics.toEnhancedLrc] 自动转为增强 LRC 再解析
 * 6. 逗号小数 `[00:12,340]` 与 `[hh:mm:ss.xx]` 时分秒兼容
 */
internal object LatticeLyricsParser {

    private val LEADING_STAMP_REGEX = Regex("""^\[(\d{1,3}):(\d{1,2})(?::(\d{1,2}))?(?:[.:,](\d{1,3}))?]""")
    private val OFFSET_REGEX = Regex("""^\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private val WORD_TAG_REGEX = Regex("""<(\d{1,3}):(\d{1,2})(?::(\d{1,2}))?(?:[.:,](\d{1,3}))?>""")

    private fun parseFracMs(fracRaw: String): Long = when (fracRaw.length) {
        1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
        2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
        3 -> fracRaw.toLongOrNull() ?: 0L
        else -> 0L
    }

    private fun stampToMs(m: MatchResult): Long {
        val a = m.groupValues[1].toLongOrNull() ?: 0L
        val b = m.groupValues[2].toLongOrNull() ?: 0L
        val cRaw = m.groupValues[3]
        val frac = parseFracMs(m.groupValues[4])
        return if (cRaw.isNotEmpty()) {
            val sec = cRaw.toLongOrNull() ?: 0L
            (a * 3600L + b * 60L + sec) * 1000L + frac
        } else {
            (a * 60L + b) * 1000L + frac
        }
    }

    fun parse(rawInput: String?): List<LatticeLyricLine> {
        if (rawInput.isNullOrBlank()) return emptyList()
        val strippedBom = if (rawInput.startsWith('\uFEFF')) rawInput.substring(1) else rawInput
        val normalized = if (KrcLyrics.isKrc(strippedBom)) {
            runCatching { KrcLyrics.toEnhancedLrc(strippedBom) }.getOrNull().orEmpty().ifBlank { strippedBom }
        } else {
            strippedBom
        }

        // 先扫一遍全局 [offset:±ms]
        var offsetMs = 0L
        for (line in normalized.lineSequence()) {
            val om = OFFSET_REGEX.find(line.trim())
            if (om != null) {
                offsetMs = om.groupValues[1].toLongOrNull() ?: 0L
                break
            }
        }

        val entries = ArrayList<LatticeLyricLine>()
        normalized.lineSequence().forEach { rawLine ->
            var rest = rawLine.trim()
            if (rest.isEmpty()) return@forEach

            // 提取行首全部连续时间戳（支持 [00:10.00][01:20.00]副歌）
            val timestamps = ArrayList<Long>(2)
            while (true) {
                val tm = LEADING_STAMP_REGEX.find(rest) ?: break
                timestamps.add((stampToMs(tm) + offsetMs).coerceAtLeast(0L))
                rest = rest.substring(tm.value.length)
            }
            if (timestamps.isEmpty()) return@forEach

            val body = rest.trim()
            if (body.isEmpty()) return@forEach

            // 按时间戳数量拆分；只有单时间戳时才做逐字对齐（多时间戳复用行保留纯文本，避免音节错位）
            val hasWordTags = WORD_TAG_REGEX.containsMatchIn(body)
            if (hasWordTags && timestamps.size == 1) {
                val lineTimeMs = timestamps[0]
                val tags = WORD_TAG_REGEX.findAll(body).toList()
                val rawWords = ArrayList<Pair<Long, String>>(tags.size + 1)
                var trailingEndMs = Long.MAX_VALUE

                // 保留首个标签之前的纯文本前缀（不丢字）
                val prefix = body.substring(0, tags.first().range.first)
                if (prefix.isNotEmpty()) {
                    rawWords.add(lineTimeMs to prefix)
                }

                for (i in tags.indices) {
                    val tag = tags[i]
                    val tMs = (stampToMs(tag) + offsetMs).coerceAtLeast(0L)
                    val segStart = tag.range.last + 1
                    val segEnd = if (i + 1 < tags.size) tags[i + 1].range.first else body.length
                    val segText = body.substring(segStart, segEnd)
                    if (segText.isEmpty() && i == tags.lastIndex) {
                        trailingEndMs = tMs
                    } else if (segText.isNotEmpty()) {
                        rawWords.add(tMs to segText)
                    }
                }

                val words = rawWords.mapIndexed { idx, (start, text) ->
                    val end = if (idx + 1 < rawWords.size) rawWords[idx + 1].first else trailingEndMs
                    LatticeWord(startMs = start, text = text, endMs = end)
                }
                val plain = words.joinToString("") { it.text }.trim()
                if (plain.isNotEmpty()) {
                    entries.add(LatticeLyricLine(timeMs = lineTimeMs, text = plain, words = words, endMs = trailingEndMs))
                }
            } else {
                val clean = WORD_TAG_REGEX.replace(body, "").trim()
                if (clean.isNotEmpty()) {
                    for (t in timestamps) {
                        entries.add(LatticeLyricLine(timeMs = t, text = clean))
                    }
                }
            }
        }

        if (entries.isEmpty()) return emptyList()

        // 按时间排序，并把同时间戳（±20ms）的第二行合并为 translation（优先保留带逐字标签的主行）
        val sorted = entries.sortedBy { it.timeMs }
        val merged = ArrayList<LatticeLyricLine>(sorted.size)
        for (item in sorted) {
            val prev = merged.lastOrNull()
            if (prev != null && kotlin.math.abs(item.timeMs - prev.timeMs) <= 20L) {
                val (primary, secondary) = if (prev.words.isNotEmpty() || item.words.isEmpty()) {
                    prev to item
                } else {
                    item to prev
                }
                val tr = listOfNotNull(primary.translation, secondary.text.takeIf { it != primary.text })
                    .distinct()
                    .joinToString(" / ")
                    .ifBlank { null }
                merged[merged.lastIndex] = primary.copy(translation = tr)
            } else {
                merged.add(item)
            }
        }

        // 补齐每行 endMs（若无显式行末结束戳则取下一行开始时间）
        return merged.mapIndexed { idx, line ->
            val fallbackEnd = if (idx + 1 < merged.size) merged[idx + 1].timeMs else Long.MAX_VALUE
            val resolvedEnd = if (line.endMs < Long.MAX_VALUE) line.endMs else fallbackEnd
            line.copy(endMs = resolvedEnd)
        }
    }
}
