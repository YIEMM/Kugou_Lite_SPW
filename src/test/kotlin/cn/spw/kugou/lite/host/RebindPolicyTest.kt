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
    fun `同曲连续轮询仍被冷却拦截`() {
        // 宿主内部抖振：同一首被再次判定为切歌（previous==current），30s 内跳过
        val skip = RebindPolicy.shouldSkip(
            currentId = "kugou-A",
            previouslyHandledId = "kugou-A",
            lastBoundAtMs = 0L,
            nowMs = 17_043L,
            retrying = false,
        )
        assertTrue(skip, "同曲抖振仍走冷却（回归保护）")
    }

    @Test
    fun `同曲但冷却已过则重新绑定`() {
        assertFalse(
            RebindPolicy.shouldSkip("kugou-A", "kugou-A", 0L, 30_100L, false),
            "冷却期过（>30s）不再拦截",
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
    fun `同曲且30s内仍是唯一被拦场景组合验证`() {
        // A→A（1s，拦）→A（31s，放行）：三条语义在同一序列里互斥成立
        var now = 0L
        boundSequenceCheck("kugou-A", now, previously = "kugou-A", lastMs = 0L, expectSkip = true)
        now = 31_000L
        boundSequenceCheck("kugou-A", now, previously = "kugou-A", lastMs = 0L, expectSkip = false)
    }

    private fun boundSequenceCheck(id: String, now: Long, previously: String?, lastMs: Long, expectSkip: Boolean) {
        org.junit.jupiter.api.Assertions.assertEquals(
            expectSkip,
            RebindPolicy.shouldSkip(id, previously, lastMs, now, retrying = false),
        )
    }
}
