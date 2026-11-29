package cn.spw.kugou.lite.host

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * G7-④/G15（TDD）：上报重试日志去重门。
 *
 * 现场：旧实现每个采样周期（~700ms）都打一条「未确认成功」，真机 16 秒 25 发
 * 刷屏。修复：只在状态变化时打——进入重试态一条，确认成功归零后下一段新失败
 * 才允许再打一条；插件 stop 后 clear 复位。
 */
class ListenLogGateTest {

    @Test
    fun `首次未确认打一条，持续未确认不再刷`() {
        val gate = ListenLogGate()
        assertFalse(gate.isInRetry())
        assertTrue(gate.onUnconfirmed(), "进入重试态：打一条")
        assertTrue(gate.isInRetry())
        assertFalse(gate.onUnconfirmed(), "退避窗口内每个采样周期都会再来：不许再打")
        assertFalse(gate.onUnconfirmed())
        assertFalse(gate.onUnconfirmed())
    }

    @Test
    fun `成功归零后再失败重新打一条`() {
        val gate = ListenLogGate()
        gate.onUnconfirmed()
        gate.onConfirmed()
        assertFalse(gate.isInRetry())
        assertTrue(gate.onUnconfirmed(), "新一段失败是状态变化：打一条")
    }

    @Test
    fun `stop 后 clear 复位`() {
        val gate = ListenLogGate()
        gate.onUnconfirmed()
        gate.clear()
        assertFalse(gate.isInRetry())
        assertTrue(gate.onUnconfirmed(), "新会话是新的状态段：放行")
    }
}
