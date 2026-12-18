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

// ------------------------------------------------ 出现 / 消失动画（2026-12-18）

/** 出现时长：240ms（够看出淡入+上浮，又不拖慢 0% 下载进度）。 */
internal const val CAPSULE_ENTER_MS = 240L
/** 消失时长：280ms；给退场淡出+下沉足够可见的时间（真机 15fps 截帧也能抓到中间帧）。 */
internal const val CAPSULE_EXIT_MS = 280L

/** 出现进度 0→1：ease-out cubic（先快后慢），越界钳制。 */
internal fun capsuleEnterProgress(elapsedMs: Long): Float {
    val t = elapsedMs.coerceIn(0L, CAPSULE_ENTER_MS).toFloat() / CAPSULE_ENTER_MS
    val inv = 1f - t
    return 1f - inv * inv * inv
}

/** 退场进度 1→0：ease-in（先慢后快），越界钳制。与出现曲线共用同一组展示函数，退场即反向播放。 */
internal fun capsuleExitProgress(elapsedMs: Long): Float {
    val t = elapsedMs.coerceIn(0L, CAPSULE_EXIT_MS).toFloat() / CAPSULE_EXIT_MS
    return 1f - t * t
}

/** 展示进度 → 透明度（0..1）。 */
internal fun capsulePresenceAlpha(progress: Float): Float = progress.coerceIn(0f, 1f)

/** 展示进度 → 轻微缩放（0.92→1）：出现时由小放大，消失时缩小淡出。 */
internal fun capsulePresenceScale(progress: Float): Float = 0.92f + 0.08f * progress.coerceIn(0f, 1f)

/** 展示进度 → 位移比例（1→0）：出现时从下方 8dp 上浮到位，消失时下沉淡出。 */
internal fun capsulePresenceOffsetRatio(progress: Float): Float = 1f - progress.coerceIn(0f, 1f)

private fun phase(tMs: Long, periodMs: Long): Float = ((tMs % periodMs + periodMs) % periodMs) / periodMs.toFloat()

private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)
