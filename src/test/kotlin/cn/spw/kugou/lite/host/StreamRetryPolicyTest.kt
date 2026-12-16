package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 补流失败重试策略（BUG-05）。
 *
 * ## 背景
 *
 * 切歌补流失败后，失败曲目仍是宿主的「当前曲目」：
 * `pollOnce` 的 `currentId == previous` 早退让它**永远不会被重试**，
 * 用户听到的是持续静音（比审计原描述「30 秒内不重试」更严重）。
 *
 * [StreamRetryPolicy] 把重试判定抽成纯状态机：
 * 延迟触发（默认 5 秒）+ 次数上限（默认 3 次）+ 曲目切换时作废。
 */
class StreamRetryPolicyTest {

    @Test
    fun `失败后冷却期内不重试`() {
        val p = StreamRetryPolicy(delayMs = 5_000, maxRetries = 3)
        p.onFailure("A", nowMs = 1_000)

        assertFalse(p.dueRetry("A", nowMs = 3_000), "冷却未到不应重试")
        assertFalse(p.dueRetry("B", nowMs = 9_000), "只对失败的那首重试")
        assertTrue(p.dueRetry("A", nowMs = 6_000), "冷却过后应允许重试")
    }

    @Test
    fun `每次失败后冷却重新计时`() {
        val p = StreamRetryPolicy(delayMs = 5_000, maxRetries = 3)
        p.onFailure("A", nowMs = 0)
        p.markAttempted()
        p.onFailure("A", nowMs = 2_000) // 第一次重试又失败

        assertFalse(p.dueRetry("A", nowMs = 5_000), "应从最近一次失败起重新冷却")
        assertTrue(p.dueRetry("A", nowMs = 7_000))
    }

    @Test
    fun `次数用尽后不再重试`() {
        val p = StreamRetryPolicy(delayMs = 1_000, maxRetries = 3)
        p.onFailure("A", nowMs = 0)
        repeat(3) {
            val at = 10_000L + it * 1_000L // 每次失败后冷却 1s，重试时刻依次顺延
            assertTrue(p.dueRetry("A", nowMs = at))
            p.markAttempted()
            p.onFailure("A", nowMs = at)
        }

        assertFalse(p.dueRetry("A", nowMs = 99_000), "重试 3 次后必须放弃，不能无限静音循环")
        assertTrue(p.exhausted("A", nowMs = 99_000), "用尽后应报告放弃，供日志输出与状态清理")
        p.onResolved()
        assertFalse(p.exhausted("A", nowMs = 99_000), "清理后不再报告")
    }

    @Test
    fun `成功后清除重试状态`() {
        val p = StreamRetryPolicy(delayMs = 1_000, maxRetries = 3)
        p.onFailure("A", nowMs = 0)
        p.onResolved()

        assertFalse(p.dueRetry("A", nowMs = 9_000), "成功后不应再重试")
        assertFalse(p.exhausted("A", nowMs = 9_000))
    }

    @Test
    fun `换曲目时旧的重试作废`() {
        val p = StreamRetryPolicy(delayMs = 1_000, maxRetries = 3)
        p.onFailure("A", nowMs = 0)
        p.onFailure("B", nowMs = 1_000) // 用户切到另一首，它也失败

        assertFalse(p.dueRetry("A", nowMs = 9_000), "只重试当前失败曲目")
        assertTrue(p.dueRetry("B", nowMs = 9_000))
        assertEquals(0, p.attemptCount("B"), "换曲目后次数从零计")
    }

    // ------------------------------------------------------------ 等边车（2026-12-12，交接文档 HANDOFF-bugfix §2.5）
    //
    // 「边车没起来」造成的失败不是这首曲目的毛病。按普通失败处理的话，三次重试全落在
    // 边车 30 秒启动冷却里（每 5 秒一次，20 秒内耗尽），一次都没真正取到流就被判「用尽，放弃」。

    @Test
    fun `等边车的失败：边车不可用就不算到点，一可用就到点`() {
        val p = StreamRetryPolicy(delayMs = 5_000, maxRetries = 3)
        p.onFailure("A", nowMs = 1_000, waitForSidecar = true)

        assertFalse(p.dueRetry("A", nowMs = 999_000, sidecarAvailable = false), "边车还没起来，等多久重试都是白试")
        assertTrue(p.dueRetry("A", nowMs = 1_001, sidecarAvailable = true), "边车一可用就到点，不必等满 5 秒冷却")
        assertTrue(p.isWaitingForSidecar("A"))
    }

    @Test
    fun `等边车的失败不占用重试次数，也不会被判为用尽`() {
        val p = StreamRetryPolicy(delayMs = 5_000, maxRetries = 3)
        p.onFailure("A", nowMs = 0)
        repeat(3) { p.markAttempted() }
        assertTrue(p.exhausted("A", nowMs = 99_000))

        // 上面的失败其实是边车没起来造成的
        p.onFailure("A", nowMs = 99_000, waitForSidecar = true)

        assertFalse(p.exhausted("A", nowMs = 999_999), "等边车不是这首曲目的毛病，不能据此放弃")
        assertTrue(p.dueRetry("A", nowMs = 99_000, sidecarAvailable = true), "次数也还回来")
    }

    @Test
    fun `等边车的重试反复失败也不会耗尽次数`() {
        val p = StreamRetryPolicy(delayMs = 5_000, maxRetries = 3)
        repeat(10) {
            p.onFailure("A", nowMs = it * 30_000L, waitForSidecar = true)
            assertTrue(p.dueRetry("A", nowMs = it * 30_000L, sidecarAvailable = true), "第 ${it + 1} 轮：冷却过了就该再试着起边车")
            p.markAttempted()
        }
        assertFalse(p.exhausted("A", nowMs = 999_999))
    }

    @Test
    fun `等边车期间就算重试次数记满了，也不判用尽`() {
        val p = StreamRetryPolicy(delayMs = 5_000, maxRetries = 3)
        p.onFailure("A", nowMs = 0, waitForSidecar = true)
        // 调用方每重试一次记一次；期间没有新的失败登记
        repeat(3) { p.markAttempted() }

        assertFalse(p.exhausted("A", nowMs = 999_000), "只要还在等边车，就不该打「用尽，放弃」")
    }

    @Test
    fun `边车起来之后的真实失败恢复普通的次数限制`() {
        val p = StreamRetryPolicy(delayMs = 5_000, maxRetries = 3)
        p.onFailure("A", nowMs = 0, waitForSidecar = true)
        // 重试：边车起来了，这次是取流自己失败
        assertTrue(p.dueRetry("A", nowMs = 0, sidecarAvailable = true))
        p.markAttempted()
        p.onFailure("A", nowMs = 10_000)

        assertFalse(p.isWaitingForSidecar("A"))
        assertFalse(p.dueRetry("A", nowMs = 14_999), "真实失败照旧等冷却")
        assertTrue(p.dueRetry("A", nowMs = 15_000))
        p.markAttempted()
        p.onFailure("A", nowMs = 15_000)
        assertTrue(p.dueRetry("A", nowMs = 20_000))
        p.markAttempted()
        assertFalse(p.dueRetry("A", nowMs = 99_000), "连等边车那次在内，三次之后不再重试")
        assertTrue(p.exhausted("A", nowMs = 99_000))
    }

    @Test
    fun `换曲目或成功之后不再记着「等边车」`() {
        val p = StreamRetryPolicy(delayMs = 5_000, maxRetries = 3)
        p.onFailure("A", nowMs = 0, waitForSidecar = true)
        p.onFailure("B", nowMs = 0)

        assertFalse(p.isWaitingForSidecar("A"))
        assertFalse(p.isWaitingForSidecar("B"), "B 的失败与边车无关")
        assertTrue(p.dueRetry("B", nowMs = 5_000, sidecarAvailable = false), "普通失败不看边车")

        p.onFailure("A", nowMs = 10_000, waitForSidecar = true)
        p.onResolved()
        assertFalse(p.isWaitingForSidecar("A"))
    }
}
