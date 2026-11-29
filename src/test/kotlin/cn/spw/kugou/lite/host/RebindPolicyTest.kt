package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * G19 重绑冷却纯函数判定（小星球RE 真机案例）。
 *
 * 缺陷：30s 重绑冷却只看「该曲目上次绑定时间」，把「切走又切回」当成
 * 「同曲重复检测」拦截——回跳的曲目不执行 putMeta/markCurrent，AMLL 歌词
 * 选择滞留上一首，日志每 500ms 一条「暂不提交：选择=B 当前=A」。
 *
 * 语义收窄（lead 规格）：冷却只拦「同一首的持续播放重复检测」（防宿主内部
 * 状态抖振）；**曲目与上次处理的不同（含 30s 内 A→B→A 回跳）一律完整重绑**。
 * 重试路径永远不受限。
 */
class RebindPolicyTest {

    private val COOLDOWN_MS = 30_000L

    @Test
    fun `30s内切走又切回必须完整重绑`() {
        // 真机案例：A 绑定于 T0；切到 B 又切回 A（T0+10s）。previous=B ≠ A。
        val skip = RebindPolicy.shouldSkip(
            currentId = "kugou-A",
            previouslyHandledId = "kugou-B", // 中间播过 B
            lastBoundAtMs = 0L,              // A 上次绑定在 T0
            nowMs = 10_033L,                 // 距 A 上次绑定 10s < 30s
            retrying = false,
        )
        assertFalse(skip, "回跳曲目必须完整走绑定链（putMeta→markCurrent→TTML 重提交）")
    }

    @Test
    fun `同曲连续轮询永久跳过与时间无关`() {
        // 「光年之外」案例：同曲持续播放，无论距上次绑定多久都早退
        assertTrue(
            RebindPolicy.shouldSkip("kugou-A", "kugou-A", 0L, 17_043L, false),
            "同曲 30s 内跳过",
        )
        assertTrue(
            RebindPolicy.shouldSkip("kugou-A", "kugou-A", 0L, 30_100L, false),
            "同曲 30s 过后仍跳过（窗口废除，防止假阳性重绑+日志刷屏）",
        )
    }

    @Test
    fun `同曲冷却过期不再放行重绑`() {
        assertTrue(
            RebindPolicy.shouldSkip("kugou-A", "kugou-A", 0L, 600_000L, false),
            "同曲播放 10 分钟后依旧早退——只有真实切歌/补流重试才走绑定链",
        )
    }

    @Test
    fun `重试路径永远不受冷却限制`() {
        assertFalse(
            RebindPolicy.shouldSkip("kugou-A", "kugou-A", 0L, 1_000L, retrying = true),
            "补流重试必须立即走绑定链",
        )
    }

    @Test
    fun `首次绑定无冷却记录不拦截`() {
        assertFalse(
            RebindPolicy.shouldSkip("kugou-A", null, lastBoundAtMs = 0L, nowMs = 5_000L, retrying = false),
            "没有上次处理记录（启动后第一次）直接绑定",
        )
    }

    @Test
    fun `复现真机五连切窗口每首都能重绑`() {
        // 真机 02:29:20~30 十秒切 5 次（每首 1-2 秒）。模拟序列：
        // A(绑定于 T0)→B→C→B→A，每次间隔 ~1.5-4s，全部在 30s 窗口内。
        // 旧实现里 A 的第二次与 B 的第二次都会被冷却拦下（lastBoundAt 只看自身）；
        // 新语义：previous != current 一律放行。
        var now = 0L
        var previously: String? = null
        val boundAt = HashMap<String, Long>()
        var reboundCount = 0
        val sequence = listOf("kugou-A", "kugou-B", "kugou-C", "kugou-B", "kugou-A")
        for ((i, id) in sequence.withIndex()) {
            val lastMs = boundAt[id] ?: 0L
            val skip = RebindPolicy.shouldSkip(id, previously, lastMs, now, retrying = false)
            assertFalse(skip, "第 " + (i + 1) + " 次切到 " + id + " 不应被冷却拦截（真机五连切窗口）")
            boundAt[id] = now
            previously = id
            if (i > 0) reboundCount++
            now += 2_000L
        }
        org.junit.jupiter.api.Assertions.assertEquals(4, reboundCount, "5 连切中后 4 次全部完整重绑")
    }

    @Test
    fun `同曲任意时刻恒拦而回跳恒放行组合验证`() {
        // A→A（1s，拦）→A（31s，仍拦）；A→B→A（回跳，放行）：语义互斥成立
        boundSequenceCheck("kugou-A", 1_000L, previously = "kugou-A", lastMs = 0L, expectSkip = true)
        boundSequenceCheck("kugou-A", 31_000L, previously = "kugou-A", lastMs = 0L, expectSkip = true)
        boundSequenceCheck("kugou-A", 5_000L, previously = "kugou-B", lastMs = 0L, expectSkip = false)
    }

    private fun boundSequenceCheck(id: String, now: Long, previously: String?, lastMs: Long, expectSkip: Boolean) {
        org.junit.jupiter.api.Assertions.assertEquals(
            expectSkip,
            RebindPolicy.shouldSkip(id, previously, lastMs, now, retrying = false),
        )
    }
}
