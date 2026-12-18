package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 缓冲胶囊的动画计算，对照用户示例里的关键帧：
 * `spinFull 1.3s`、`pulse 1.1s`（scale .8 → 1.15、opacity .55 → 1）、
 * `blink 1.2s`（0%/80%/100% → .25，40% → 1，依次延后 160ms）。
 */
class CapsuleMotionTest {

    /** 浮点近似相等（动画是三角函数算的，不能逐位比）。 */
    private fun assertClose(expected: Float, actual: Float, tolerance: Float = 0.001f) {
        assertTrue(kotlin.math.abs(expected - actual) <= tolerance, "expected <$expected> but was <$actual>")
    }

    @Test
    fun `呼吸在 0 点最弱、半周期最强、整周期回到起点`() {
        assertClose(0.8f, capsuleDotScale(0L))
        assertClose(1.15f, capsuleDotScale(550L))
        assertClose(0.8f, capsuleDotScale(1_100L))
        assertClose(0.55f, capsuleDotAlpha(0L))
        assertClose(1f, capsuleDotAlpha(550L))
    }

    @Test
    fun `呼吸始终落在示例给的幅度之内`() {
        for (t in 0L until 1_100L step 7L) {
            val s = capsuleDotScale(t)
            assertTrue(s in 0.8f..1.15f, "scale 越界：t=$t s=$s")
            assertTrue(capsuleDotAlpha(t) in 0.55f..1f, "alpha 越界：t=$t")
        }
    }

    @Test
    fun `光带 1 点 3 秒转满一圈`() {
        assertClose(0f, capsuleSpinDegrees(0L))
        assertClose(180f, capsuleSpinDegrees(650L))
        assertClose(0f, capsuleSpinDegrees(1_300L))
    }

    @Test
    fun `三个点在 40% 处最亮、首尾最暗`() {
        // 第 0 个点：周期起点在最暗
        assertClose(0.25f, capsuleDotBlink(0L, 0))
        assertClose(1f, capsuleDotBlink(480L, 0))
        assertClose(0.25f, capsuleDotBlink(1_200L, 0))
        // 第 2 个点延后 320ms：t=800 时它正走到自己的 480ms（40%）
        assertClose(1f, capsuleDotBlink(800L, 2))
    }

    @Test
    fun `点的亮度与上浮都不会越界，负时间也能算`() {
        for (t in -2_000L..5_000L step 13L) {
            for (i in 0..2) {
                assertTrue(capsuleDotBlink(t, i) in 0.25f..1f, "blink 越界：t=$t i=$i")
                assertTrue(capsuleDotLift(t, i) in 0f..1f, "lift 越界：t=$t i=$i")
            }
        }
    }

    @Test
    fun `光带沿边缘 1 点 3 秒跑完一圈`() {
        assertClose(0f, capsuleTravel(0L))
        assertClose(0.5f, capsuleTravel(650L))
        assertClose(0f, capsuleTravel(1_300L))
    }

    @Test
    fun `圆角矩形的周长`() {
        // 没有圆角时就是普通矩形
        assertClose(300f, capsulePerimeter(100f, 50f, 0f), 0.01f)
        // 圆角把 4 个直角换成 4 个四分之一圆：直边少了 8r，多了整圆 2πr
        val r = 10f
        assertClose(300f - 8f * r + 2f * Math.PI.toFloat() * r, capsulePerimeter(100f, 50f, r), 0.01f)
    }

    @Test
    fun `百分比四舍五入并夹在 0 到 100`() {
        assertEquals(0, capsulePercent(0.004f))
        assertEquals(35, capsulePercent(0.354f))
        assertEquals(100, capsulePercent(1.4f))
        assertEquals(0, capsulePercent(-0.2f))
    }

    // ------------------------------------------------ 出现 / 消失动画（2026-12-18）

    @Test
    fun `出现进度 ease-out 从 0 到 1 并在时长后停住`() {
        assertEquals(0f, capsuleEnterProgress(0L))
        assertClose(0.875f, capsuleEnterProgress(CAPSULE_ENTER_MS / 2), 0.002f)
        assertEquals(1f, capsuleEnterProgress(CAPSULE_ENTER_MS))
        assertEquals(0f, capsuleEnterProgress(-50L))
        assertEquals(1f, capsuleEnterProgress(99_999L))
        var prev = -1f
        for (t in 0L..CAPSULE_ENTER_MS step 10L) {
            val v = capsuleEnterProgress(t)
            assertTrue(v >= prev, "进场进度必须单调不减 t=$t v=$v prev=$prev")
            prev = v
        }
    }

    @Test
    fun `退场进度 ease-in 从 1 到 0 并在时长后归零`() {
        assertEquals(1f, capsuleExitProgress(0L))
        assertClose(0.75f, capsuleExitProgress(CAPSULE_EXIT_MS / 2), 0.002f)
        assertEquals(0f, capsuleExitProgress(CAPSULE_EXIT_MS))
        assertEquals(1f, capsuleExitProgress(-50L))
        assertEquals(0f, capsuleExitProgress(99_999L))
        var prev = 2f
        for (t in 0L..CAPSULE_EXIT_MS step 10L) {
            val v = capsuleExitProgress(t)
            assertTrue(v <= prev, "退场进度必须单调不增 t=$t v=$v prev=$prev")
            prev = v
        }
    }

    @Test
    fun `出现消失的透明度 缩放与位移比例`() {
        assertEquals(0f, capsulePresenceAlpha(0f))
        assertEquals(1f, capsulePresenceAlpha(1f))
        assertEquals(0f, capsulePresenceAlpha(-0.3f))
        assertEquals(1f, capsulePresenceAlpha(2f))
        assertClose(0.92f, capsulePresenceScale(0f), 1e-5f)
        assertClose(1f, capsulePresenceScale(1f), 1e-5f)
        assertClose(0.96f, capsulePresenceScale(0.5f), 1e-5f)
        assertClose(1f, capsulePresenceOffsetRatio(0f), 1e-5f)
        assertClose(0f, capsulePresenceOffsetRatio(1f), 1e-5f)
        assertClose(0.25f, capsulePresenceOffsetRatio(0.75f), 1e-5f)
    }

    @Test
    fun `进出场时长在可见区间且退场足够看清`() {
        assertTrue(CAPSULE_ENTER_MS in 160L..300L)
        assertTrue(CAPSULE_EXIT_MS in 180L..360L)
    }

}
