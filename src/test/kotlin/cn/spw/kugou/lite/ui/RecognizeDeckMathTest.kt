package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecognizeDeckMathTest {

    @Test
    fun centroidCenteredForCollapsedAndExpandedStates() {
        val collapsed = RecognizeDeckMath.computeDeckPoses(total = 4, activeIndex = 0, expand = 0f)
        val expanded = RecognizeDeckMath.computeDeckPoses(total = 4, activeIndex = 0, expand = 1f)

        assertEquals(0f, collapsed.map { it.offsetX }.average().toFloat(), 0.001f)
        assertEquals(0f, expanded.map { it.offsetX }.average().toFloat(), 0.001f)
        assertTrue(collapsed[0].isActive)
        assertFalse(collapsed[1].isActive)
        assertTrue(collapsed[0].zIndex > collapsed[1].zIndex)
    }

    @Test
    fun expandedSpreadIsWiderThanCollapsedStack() {
        val collapsed = RecognizeDeckMath.computeDeckPoses(total = 4, activeIndex = 0, expand = 0f)
        val expanded = RecognizeDeckMath.computeDeckPoses(total = 4, activeIndex = 0, expand = 1f)

        val collapsedSpan = collapsed[0].offsetX - collapsed[3].offsetX
        val expandedSpan = expanded[0].offsetX - expanded[3].offsetX
        assertTrue(expandedSpan > collapsedSpan * 2f)
    }

    @Test
    fun swipeNextIndexWrapsAround() {
        assertEquals(1, RecognizeDeckMath.swipeNextIndex(0, 4, -120f))
        assertEquals(3, RecognizeDeckMath.swipeNextIndex(0, 4, 120f))
        assertEquals(0, RecognizeDeckMath.swipeNextIndex(0, 4, 20f))
    }

    @Test
    fun pulseRingAndSoundBarsStayInBounds() {
        val r0 = RecognizeDeckMath.pulseRingState(elapsedMs = 0L, ringIndex = 0)
        val r1 = RecognizeDeckMath.pulseRingState(elapsedMs = 200L, ringIndex = 1)
        assertEquals(1f, r0.scale, 0.001f)
        assertEquals(0f, r1.alpha, 0.001f)

        for (i in 0..6) {
            val h = RecognizeDeckMath.soundBarFraction(level = 0.8f, barIndex = i, elapsedMs = 500L)
            assertTrue(h in 0.2f..1f)
        }
    }

    @Test
    fun continuousPositionInterpolatesSmoothlyBetweenCards() {
        val p0 = RecognizeDeckMath.computeContinuousPoses(total = 4, activePos = 0f, expand = 0f)
        val pMid = RecognizeDeckMath.computeContinuousPoses(total = 4, activePos = 0.5f, expand = 0f)
        val p1 = RecognizeDeckMath.computeContinuousPoses(total = 4, activePos = 1f, expand = 0f)

        // 中间态卡片 1 应位于起点与终点之间，不能瞬移
        assertTrue(pMid[1].offsetX > p0[1].offsetX)
        assertTrue(pMid[1].offsetX < p1[1].offsetX)
        // 刚刚切走的卡片 0 应有离场弧线位移（比静止时更偏右）
        assertTrue(pMid[0].offsetX > p0[0].offsetX)
    }
}
