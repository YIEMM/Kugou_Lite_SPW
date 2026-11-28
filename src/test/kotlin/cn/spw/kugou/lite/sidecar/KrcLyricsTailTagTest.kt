package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// 行尾孤立标签：每行最后一个词后面补一个只有时间、没有文本的结束戳
//
// 用户给的 Lyrico-Plugins 样例：
//   [00:00:01]<00:00:01>1<00:00:02>2<00:00:03>3<00:00:04>4<00:00:05>
// 末尾的 <00:00:05> 后面没有字，是第 4 个词的结束时间。
//
// 此前产出是：
//   [00:00.20]<00:00.20>昔<00:00.36>涟...<00:03.79>MiX
// 末尾有字却没有收尾时间戳 —— 每个词只输出自己的开始时间。
//
// 根因：WORD_PATTERN 是 <start,dur,0> 三元组，实现只取了 groupValues[1]（start），
// groupValues[2]（duration）被整个丢弃，末词的结束时间无从得知。
//
// 口径（沿用 ac6b752 已裁定、与 Lyrico 一致）：
//   - 每个词仍只写自己的开始戳；
//   - 仅在行末追加一个孤立时间戳，值 = 末词开始 + 末词时长；
//   - 该戳后面不带任何文本。
class KrcLyricsTailTagTest {

    private fun krc(vararg lines: String): String = buildString {
        appendLine("[ti:测试]")
        appendLine("[offset:0]")
        for (l in lines) appendLine(l)
    }

    @Test
    fun `行末补一个只有时间的结束戳`() {
        // 行首 1000；两词：offset 0 时长 500，offset 500 时长 400。
        // 末词结束 = 1000+500+400 = 1900ms → 00:01.90
        val src = krc("[1000,900]<0,500,0>你<500,400,0>好")
        val lrc = KrcLyrics.toEnhancedLrc(src, withTranslation = false)
        assertTrue(
            lrc.contains("<00:01.00>你<00:01.50>好<00:01.90>"),
            "行末应补末词结束戳 <00:01.90>：" + lrc,
        )
    }

    @Test
    fun `结束戳后面不带任何文本`() {
        val src = krc("[1000,900]<0,500,0>你<500,400,0>好")
        val lrc = KrcLyrics.toEnhancedLrc(src, withTranslation = false)
        val body = lrc.lineSequence().first { it.startsWith("[00:01.00]") }
        assertTrue(body.endsWith("<00:01.90>"), "该行必须以结束戳收尾：" + body)
    }

    @Test
    fun `多行各自补自己的结束戳`() {
        val src = krc(
            "[1000,900]<0,500,0>你<500,400,0>好",
            "[5000,900]<0,300,0>世<300,600,0>界",
        )
        val lrc = KrcLyrics.toEnhancedLrc(src, withTranslation = false)
        assertTrue(lrc.contains("<00:01.90>"), "第一行结束戳应为 00:01.90：" + lrc)
        // 第二行：5000+300+600 = 5900 → 00:05.90
        assertTrue(lrc.contains("<00:05.90>"), "第二行结束戳应为 00:05.90：" + lrc)
    }

    @Test
    fun `只有一行以结束戳收尾`() {
        val src = krc("[1000,900]<0,500,0>你<500,400,0>好")
        val lrc = KrcLyrics.toEnhancedLrc(src, withTranslation = false)
        val withTail = lrc.lineSequence().filter { it.endsWith(">") }.count()
        assertEquals(1, withTail, "只应有一行以结束戳收尾：" + lrc)
    }
}
