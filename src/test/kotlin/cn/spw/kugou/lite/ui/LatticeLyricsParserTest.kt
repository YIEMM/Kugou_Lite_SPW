package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LatticeLyricsParserTest {

    @Test
    fun parsesWordByWordEnhancedLrcWithPrefixAndTrailingEndTag() {
        val raw = "[00:06.86]Hey <00:07.00>别<00:07.36>独<00:07.54>自<00:08.10>"
        val lines = LatticeLyricsParser.parse(raw)
        assertEquals(1, lines.size)
        val line = lines[0]
        assertEquals("Hey 别独自", line.text)
        assertEquals(4, line.words.size)
        assertEquals("Hey ", line.words[0].text)
        assertEquals(6860L, line.words[0].startMs)
        assertEquals("自", line.words[3].text)
        assertEquals(8100L, line.words[3].endMs)
        assertEquals(8100L, line.endMs)
    }

    @Test
    fun expandsMultiTimestampChorusLine() {
        val raw = "[00:10.00][01:20.50]重复副歌\n[00:20.00]主歌"
        val lines = LatticeLyricsParser.parse(raw)
        assertEquals(3, lines.size)
        assertEquals(10_000L, lines[0].timeMs)
        assertEquals("重复副歌", lines[0].text)
        assertEquals(20_000L, lines[1].timeMs)
        assertEquals(80_500L, lines[2].timeMs)
        assertEquals("重复副歌", lines[2].text)
    }

    @Test
    fun stripsBomAndAppliesGlobalOffset() {
        val raw = "\uFEFF[offset:500]\n[00:01.00]<00:01.00>你<00:01.50>好<00:02.00>"
        val lines = LatticeLyricsParser.parse(raw)
        assertEquals(1, lines.size)
        assertEquals(1500L, lines[0].timeMs)
        assertEquals(1500L, lines[0].words[0].startMs)
        assertEquals(2000L, lines[0].words[1].startMs)
        assertEquals(2500L, lines[0].endMs)
    }

    @Test
    fun mergesSameTimestampTranslationWithoutBreakingKaraokeWords() {
        val raw = """
            [00:06.86]<00:06.86>君<00:07.10>が<00:07.30>好<00:07.60>き<00:08.00>
            [00:06.86]我喜欢你
        """.trimIndent()
        val lines = LatticeLyricsParser.parse(raw)
        assertEquals(1, lines.size)
        assertEquals("君が好き", lines[0].text)
        assertTrue(lines[0].words.isNotEmpty())
        assertEquals("我喜欢你", lines[0].translation)
    }

    @Test
    fun supportsCommaDecimalAndHoursPrefix() {
        val raw = "[01:02:03,450]超时长歌词"
        val lines = LatticeLyricsParser.parse(raw)
        assertEquals(1, lines.size)
        assertEquals((3600 + 120 + 3) * 1000L + 450L, lines[0].timeMs)
        assertNotNull(lines[0].text)
    }
}
