package cn.spw.kugou.lite.ui

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * 缓冲胶囊的动画计算（纯函数，便于单测逐点断言）。时间一律是「显示以来的毫秒数」。
 *
 * 样式来自用户给的示例（亚克力加载胶囊 148×44）：周期、幅度、颜色都照它的关键帧抄。
 */

/** 左侧小圆点的呼吸：`scale(.8) → scale(1.15)`，周期 1100ms，首尾相接。 */
internal fun capsuleDotScale(tMs: Long): Float {
    val u = phase(tMs, 1_100L)
    return 0.8f + 0.35f * (0.5f - 0.5f * cos((2.0 * PI * u).toFloat()))
}

/** 左侧小圆点的呼吸：`opacity .55 → 1`，与 [capsuleDotScale] 同相。 */
internal fun capsuleDotAlpha(tMs: Long): Float = 0.55f + 0.45f * ((capsuleDotScale(tMs) - 0.8f) / 0.35f)

/** 边缘光带绕一圈的转角（度）：`spinFull 1.3s linear infinite`。 */
internal fun capsuleSpinDegrees(tMs: Long): Float = 360f * phase(tMs, 1_300L)

/**
 * 右侧三个点里第 [index] 个的不透明度（0..1）：`blink 1.2s infinite`，
 * `0%,80%,100% → .25`，`40% → 1`，三个点依次延后 160ms。
 */
internal fun capsuleDotBlink(tMs: Long, index: Int): Float {
    // 延后 = 起步晚：相位减去延后（加法是「提前」，测试 CapsuleMotionTest 抓到过这个方向错误）
    val cycle = ((tMs - 160L * index) % 1_200L + 1_200L) % 1_200L
    return when (val u = cycle / 1_200f) {
        in 0f..0.4f -> lerp(0.25f, 1f, u / 0.4f)
        in 0.4f..0.8f -> lerp(1f, 0.25f, (u - 0.4f) / 0.4f)
        else -> 0.25f
    }
}

/** 第 [index] 个点上浮的像素偏移系数（0..1）：40% 时上浮 1px。 */
internal fun capsuleDotLift(tMs: Long, index: Int): Float {
    val a = capsuleDotBlink(tMs, index)
    return ((a - 0.25f) / 0.75f).coerceIn(0f, 1f)
}

/** 百分比文字：四舍五入到整数。 */
internal fun capsulePercent(fraction: Float): Int = (fraction.coerceIn(0f, 1f) * 100f).roundToInt()

private fun phase(tMs: Long, periodMs: Long): Float = ((tMs % periodMs + periodMs) % periodMs) / periodMs.toFloat()

private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)
