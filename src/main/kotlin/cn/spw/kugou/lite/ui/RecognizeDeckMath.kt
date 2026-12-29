package cn.spw.kugou.lite.ui

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/** 单张层叠识曲卡片的排版与视觉状态（纯数据，便于单测）。 */
internal data class DeckCardPose(
    val offsetX: Float,
    val offsetY: Float,
    val rotationDeg: Float,
    val scale: Float,
    val zIndex: Float,
    val brightness: Float,
    val isActive: Boolean,
)

/** 声波扩散环的单帧状态。 */
internal data class PulseRingState(
    val scale: Float,
    val alpha: Float,
)

/**
 * 听歌识曲层叠卡片的核心几何与动画计算（纯函数）。
 *
 * ## 兼顾「美观」与「丝滑性能」的关键设计
 *
 * 使用**连续浮点游标 `activePos`**（而非离散 `Int`）：
 * - 当滚轮/拖拽/长按浏览把目标游标从 `0` 切到 `1` 时，单个弹簧驱动 `activePos` 从 `0.0 → 1.0`；
 * - 每张卡片按它在圆环上的连续相对距离 `rel` 平滑滑动、旋转、缩放与交叉叠放；
 * - 切卡过程中顶层卡先平滑向左下方滑出微拱，后方卡同步向前补位 ——
 *   无需为每张卡创建 4 个独立弹簧，也无需每帧重组，在 **`graphicsLayer` 绘制阶段**即可跑满 60/120fps！
 */
internal object RecognizeDeckMath {

    const val PULSE_PERIOD_MS = 1800L
    const val PULSE_STAGGER_MS = 550L
    const val SWIPE_THRESHOLD_PX = 80f

    /** 计算每张卡片在离散或连续游标 [activePos] 与展开度 [expand]（0..1）下的位姿。 */
    fun computeDeckPoses(
        total: Int,
        activeIndex: Int,
        expand: Float,
        swipeX: Float = 0f,
        swipeRotation: Float = 0f,
        maxVisible: Int = 5,
    ): List<DeckCardPose> = computeContinuousPoses(
        total = total,
        activePos = activeIndex.toFloat(),
        expand = expand,
        swipeX = swipeX,
        swipeRotation = swipeRotation,
        browseOffsetX = 0f,
        maxVisible = maxVisible,
    )

    /** 连续游标版本：支持滚轮/拖拽/长按展开浏览的丝滑过渡动画。 */
    fun computeContinuousPoses(
        total: Int,
        activePos: Float,
        expand: Float,
        swipeX: Float = 0f,
        swipeRotation: Float = 0f,
        browseOffsetX: Float = 0f,
        maxVisible: Int = 5,
    ): List<DeckCardPose> {
        if (total <= 0) return emptyList()
        val e = expand.coerceIn(0f, 1f)
        val deckScale = 1f - e * 0.12f
        val n = total.toFloat()

        val rels = FloatArray(total)
        val stackX = FloatArray(total)
        val stackY = FloatArray(total)
        val stackRot = FloatArray(total)
        val stackScale = FloatArray(total)
        val expX = FloatArray(total)
        val expY = FloatArray(total)
        val expRot = FloatArray(total)
        val expScale = FloatArray(total)
        val zArr = FloatArray(total)

        var sumSX = 0f
        var sumSY = 0f
        var sumEX = 0f
        var sumEY = 0f

        for (i in 0 until total) {
            // 连续环绕距离 rel ∈ [0, total)
            var rel = (i - activePos) % n
            if (rel < 0f) rel += n
            rels[i] = rel

            // 当一张刚被切走的卡落在 (total - 1, total) 区间时，让它短暂从右侧优雅弧线回落到牌底
            val isExiting = total > 1 && rel > total - 1f
            val effectiveRel = if (isExiting) {
                // exitT: 0 (刚离开前排) -> 1 (落入最末位置)
                val exitT = total - rel
                val frontDepth = exitT * (min(total - 1, maxVisible).toFloat())
                frontDepth
            } else {
                min(rel, maxVisible.toFloat())
            }

            // 折叠态扑克叠牌（缩小离场弧线幅度，避免窄窗口下卡片甩出右边缘）
            val sArcX = if (isExiting) {
                val exitT = total - rel
                sin(exitT * PI).toFloat() * 58f - effectiveRel * 28f
            } else {
                -effectiveRel * 28f
            }
            val sArcY = if (isExiting) {
                val exitT = total - rel
                -sin(exitT * PI).toFloat() * 12f - effectiveRel * 4f
            } else {
                -effectiveRel * 4f
            }
            val sArcRot = if (isExiting) {
                val exitT = total - rel
                sin(exitT * PI).toFloat() * 5f - effectiveRel * 3.5f
            } else {
                -effectiveRel * 3.5f
            }

            stackX[i] = sArcX
            stackY[i] = sArcY
            stackRot[i] = sArcRot
            stackScale[i] = (1f - effectiveRel * 0.032f).coerceAtLeast(0.8f)

            // 展开态宽间距扇形叠牌
            val eArcY = -effectiveRel * 10f + effectiveRel * effectiveRel * 3.0f
            expX[i] = -effectiveRel * 104f
            expY[i] = eArcY
            expRot[i] = -effectiveRel * 6.0f
            expScale[i] = (0.96f - effectiveRel * 0.022f).coerceAtLeast(0.78f)

            zArr[i] = if (isExiting) {
                val exitT = total - rel
                if (exitT < 0.35f) 101f else (100f - effectiveRel)
            } else {
                100f - rel
            }

            // 质心只用稳态线性项累加，避免离场弧线把整叠牌来回晃动
            val steadyRel = min(if (isExiting) total - rel else rel, maxVisible.toFloat())
            sumSX += -steadyRel * 28f
            sumSY += -steadyRel * 4f
            sumEX += -steadyRel * 104f
            sumEY += -steadyRel * 10f + steadyRel * steadyRel * 3.0f
        }

        val meanSX = sumSX / total
        val meanSY = sumSY / total
        val meanEX = sumEX / total
        val meanEY = sumEY / total

        // 最近游标者视为当前主卡
        val nearestIdx = (0 until total).minByOrNull { i ->
            val r = rels[i]
            min(r, n - r)
        } ?: 0

        return List(total) { i ->
            val isTop = i == nearestIdx
            val rel = rels[i]
            val dist = min(rel, n - rel)

            var tx = (stackX[i] - meanSX) * (1f - e) + (expX[i] - meanEX) * e
            var ty = (stackY[i] - meanSY) * (1f - e) + (expY[i] - meanEY) * e
            var trot = stackRot[i] * (1f - e) + expRot[i] * e
            var tscale = (stackScale[i] * (1f - e) + expScale[i] * e) * deckScale

            // 展开态长按拖拽的横向跟随
            tx += browseOffsetX * e

            // 折叠态顶层卡片跟随左右拖拽，同时后方卡片做视差联动（前移、回正、轻微放大与提亮），
            // 避免拖走主卡时后方牌组僵硬静止。
            val swipeProgress = (abs(swipeX) / 180f).coerceIn(0f, 1f)
            if (isTop && e < 0.2f) {
                tx += swipeX
                ty += abs(swipeX) * 0.05f
                trot += swipeRotation
                tscale *= 1f + min(abs(swipeX) / 1000f, 0.03f)
            } else if (!isTop && e < 0.2f) {
                // 后方第 rel 张卡按视差比例向「前一张槽位」平滑补位
                val follow = swipeProgress * (1f - e / 0.2f)
                tx += follow * 28f
                ty += follow * 4f
                trot += follow * 3.5f
                tscale *= 1f + follow * 0.032f
            }

            val brightness = if (isTop) {
                1f
            } else {
                val base = if (e > 0.35f) 0.88f - dist * 0.09f else 0.95f - dist * 0.08f
                val lift = if (e < 0.2f) swipeProgress * 0.08f else 0f
                (base + lift).coerceIn(0.60f, 1f)
            }

            DeckCardPose(
                offsetX = tx,
                offsetY = ty,
                rotationDeg = trot,
                scale = tscale,
                zIndex = zArr[i],
                brightness = brightness,
                isActive = isTop,
            )
        }
    }

    /** 根据水平拖拽距离计算切换后的卡片索引。 */
    fun swipeNextIndex(
        currentIndex: Int,
        total: Int,
        dragDx: Float,
        threshold: Float = SWIPE_THRESHOLD_PX,
    ): Int {
        if (total <= 1) return 0
        val safe = ((currentIndex % total) + total) % total
        return when {
            dragDx < -threshold -> (safe + 1) % total
            dragDx > threshold -> (safe - 1 + total) % total
            else -> safe
        }
    }

    /** 计算第 [ringIndex] 个声波扩散环的缩放与透明度（ease-out cubic）。 */
    fun pulseRingState(elapsedMs: Long, ringIndex: Int): PulseRingState {
        val shifted = elapsedMs - ringIndex * PULSE_STAGGER_MS
        if (shifted < 0L) return PulseRingState(scale = 1f, alpha = 0f)
        val u = ((shifted % PULSE_PERIOD_MS).toFloat() / PULSE_PERIOD_MS.toFloat()).coerceIn(0f, 1f)
        val eased = 1f - (1f - u) * (1f - u) * (1f - u)
        return PulseRingState(
            scale = 1f + eased * 1.1f,
            alpha = (1f - eased) * 0.65f,
        )
    }

    /** 计算 7 根律动音频条的高度比例（0.2..1.0），融合真实环回音量 [level]。 */
    fun soundBarFraction(level: Float, barIndex: Int, elapsedMs: Long): Float {
        val clamped = level.coerceIn(0f, 1f)
        val phase = elapsedMs / 180.0 + barIndex * 0.72
        val wave = 0.5f + 0.5f * sin(phase).toFloat()
        val weight = when (barIndex) {
            3 -> 1.0f
            2, 4 -> 0.85f
            1, 5 -> 0.65f
            else -> 0.45f
        }
        val base = 0.2f + 0.25f * wave * weight
        val reactive = clamped * 0.75f * (0.4f + 0.6f * wave) * weight
        return (base + reactive).coerceIn(0.2f, 1f)
    }
}
