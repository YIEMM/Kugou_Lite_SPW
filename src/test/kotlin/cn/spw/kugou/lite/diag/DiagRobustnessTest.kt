package cn.spw.kugou.lite.diag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 2026-12-17（A4/H）：脱敏规则编译失败与日志出口兜底必须有确定性用例。 */
class DiagRobustnessTest {

    @Test
    fun `坏正则返回 null 而不抛 正常正则照常编译`() {
        assertNull(Diag.patternOrNull("("), "非法正则应被吞掉返回 null，不能拖垮 Diag 类初始化")
        assertNull(Diag.patternOrNull("[a-"))
        val ok = Diag.patternOrNull("(?i)token")
        assertNotNull(ok)
        assertTrue(ok.containsMatchIn("access_TOKEN=1"))
        assertFalse(ok.containsMatchIn("普通日志"))
    }

    @Test
    fun `脱敏函数自己抛异常时整条换成占位 原文与凭证都不落盘`() {
        val marker = "SENSITIVE-RAW-${System.nanoTime()}"
        try {
            Diag.redactForTest = { throw IllegalStateException("模拟脱敏规则炸了") }
            Diag.info("token=$marker")
        } finally {
            Diag.redactForTest = null
        }
        val tail = Diag.logFileForTest.readLines().takeLast(5).joinToString("\n")
        assertTrue(tail.contains("这条日志脱敏失败，整条不落盘"), "出口应写占位行，实际末尾：$tail")
        assertFalse(tail.contains(marker), "原始敏感文本绝不能落盘")
    }
}
