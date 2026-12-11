package cn.spw.kugou.lite.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 缓冲胶囊边缘细线的像素级检查：离屏画到一张位图上再读像素，不开窗口。
 *
 * 背景：用户 2026-12-05 真机反馈「乱飘」—— 旧画法把整个描边形状转起来，转出来的圆角矩形
 * 和胶囊轮廓对不上，光带画飞了。这里规定三件事：
 *
 * 1. **亮色只准落在胶囊轮廓上**（任何时刻、任何进度）；
 * 2. 等待光带**确实在沿边缘跑**，长度约是周长的 28%；
 * 3. 下载时亮线与轨道线**一样粗**，并且只亮到进度为止。
 *
 * 这个用例也是新画法（虚线 + 负相位、裁剪）第一次真正经过 Skia 的地方：
 * 绘制期抛异常宿主会直接终止进程，必须在测试里先画一遍，不能等真机。
 */
// 登记 Compose 图形实现的入口是 compose-ui 的内部接口（宿主正常启动时由它自己调用）。
// 只在这个测试类里用；Compose 升级后若入口变了，这里是第一个编译不过的地方。
@OptIn(InternalComposeUiApi::class)
class BufferCapsuleEdgeTest {

    private val scope = CanvasDrawScope()

    /** 胶囊的四条边（按中点取样）。 */
    private enum class Edge { TOP, RIGHT, BOTTOM, LEFT }

    /** 一帧的「亮色」掩码：主描边画实了（α ≥ 0.9）且是青紫强调色的像素。光晕（α 0.22）与轨道线不算。 */
    private class Frame(val lit: BooleanArray, val width: Int, val height: Int) {
        val litCount: Int get() = lit.count { it }

        /** 亮像素的中心坐标（像素左上角 + 0.5）。 */
        fun litPoints(): List<Offset> = buildList {
            for (i in lit.indices) {
                if (lit[i]) add(Offset((i % width) + 0.5f, (i / width) + 0.5f))
            }
        }

        fun isLit(p: Offset): Boolean {
            val x = p.x.toInt()
            val y = p.y.toInt()
            return x in 0 until width && y in 0 until height && lit[y * width + x]
        }

        /** 这条边的中点上有没有亮色：沿描边横截面扫一小段（躲开抗锯齿的半透明边）。 */
        fun litOnEdge(edge: Edge): Boolean {
            val reach = INSET_PX.toInt() + 3
            return when (edge) {
                Edge.TOP -> litPoints().any { it.x.toInt() == width / 2 && it.y < reach }
                Edge.BOTTOM -> litPoints().any { it.x.toInt() == width / 2 && it.y >= height - reach }
                Edge.LEFT -> litPoints().any { it.y.toInt() == height / 2 && it.x < reach }
                Edge.RIGHT -> litPoints().any { it.y.toInt() == height / 2 && it.x >= width - reach }
            }
        }
    }

    private fun render(progress: Float, tMs: Long, waiting: Boolean, rotateDegrees: Float = 0f): Frame {
        val bitmap = ImageBitmap(WIDTH_PX, HEIGHT_PX)
        scope.draw(Density(density = DENSITY), LayoutDirection.Ltr, Canvas(bitmap), Size(WIDTH_PX.toFloat(), HEIGHT_PX.toFloat())) {
            if (rotateDegrees == 0f) {
                drawCapsuleEdge(progress, tMs, waiting, trackColor = Color.White)
            } else {
                // 旧画法：把描边形状整个旋转
                rotate(rotateDegrees) {
                    drawCapsuleEdge(progress, tMs, waiting, trackColor = Color.White)
                }
            }
        }
        val pixels = bitmap.toPixelMap()
        val lit = BooleanArray(WIDTH_PX * HEIGHT_PX) { i ->
            val c = pixels[i % WIDTH_PX, i / WIDTH_PX]
            // 强调色 5AC8FA / 7B6CFF 都是「蓝明显多于红」；白色的轨道线与光晕靠透明度排除
            c.alpha >= 0.9f && c.blue > c.red + 0.2f
        }
        return Frame(lit, WIDTH_PX, HEIGHT_PX)
    }

    /** 点到胶囊轮廓（描边中心线）的有向距离，外正内负，单位像素。 */
    private fun signedDistance(p: Offset): Float {
        val inset = INSET_PX
        val radius = RADIUS_DP * DENSITY - inset
        val qx = abs(p.x - WIDTH_PX / 2f) - (WIDTH_PX / 2f - inset - radius)
        val qy = abs(p.y - HEIGHT_PX / 2f) - (HEIGHT_PX / 2f - inset - radius)
        val outside = sqrt(max(qx, 0f) * max(qx, 0f) + max(qy, 0f) * max(qy, 0f))
        return outside + min(max(qx, qy), 0f) - radius
    }

    /** 轮廓上比例 [u]（0..1）处的点：沿描边中心线、顺时针，从顶边左端起。 */
    private fun pointAt(u: Float): Offset {
        val w = WIDTH_PX - 2 * INSET_PX
        val h = HEIGHT_PX - 2 * INSET_PX
        val r = RADIUS_DP * DENSITY - INSET_PX
        val straightX = w - 2 * r
        val straightY = h - 2 * r
        val arc = (PI / 2 * r).toFloat()
        var s = ((u % 1f) + 1f) % 1f * (2 * straightX + 2 * straightY + 4 * arc)
        fun take(length: Float): Boolean {
            if (s < length) return true
            s -= length
            return false
        }
        fun onArc(cx: Float, cy: Float, startAngle: Double) =
            Offset(cx + (cos(startAngle + s / r) * r).toFloat(), cy + (sin(startAngle + s / r) * r).toFloat())
        val p = when {
            take(straightX) -> Offset(r + s, 0f)
            take(arc) -> onArc(w - r, r, -PI / 2)
            take(straightY) -> Offset(w, r + s)
            take(arc) -> onArc(w - r, h - r, 0.0)
            take(straightX) -> Offset(w - r - s, h)
            take(arc) -> onArc(r, h - r, PI / 2)
            take(straightY) -> Offset(0f, h - r - s)
            else -> onArc(r, r, PI)
        }
        return p + Offset(INSET_PX, INSET_PX)
    }

    /** 轮廓上等距采样点里亮着的那些的序号。 */
    private fun litSamples(tMs: Long): Set<Int> {
        val f = render(progress = 0f, tMs = tMs, waiting = true)
        return (0 until SAMPLES).filter { f.isLit(pointAt(it / SAMPLES.toFloat())) }.toSet()
    }

    @Test
    fun `等待光带任何时刻都贴着胶囊轮廓`() {
        for (t in 0L until 1_300L step 65L) {
            val frame = render(progress = 0f, tMs = t, waiting = true)
            assertTrue(frame.litCount > 0, "t=$t：应有亮色")
            val off = frame.litPoints().filter { abs(signedDistance(it)) > ON_CONTOUR_TOLERANCE_PX }
            assertTrue(off.isEmpty(), "t=$t：有 ${off.size} 个亮像素离开了胶囊轮廓，例如 ${off.take(3)}")
        }
    }

    @Test
    fun `旧画法（把描边形状整个旋转）会被「贴着轮廓」检查抓出来`() {
        // 检查本身的辨别力：如果连旋转后的描边都判为「贴着轮廓」，上面那条断言就是空的
        val frame = render(progress = 0f, tMs = 200L, waiting = true, rotateDegrees = 20f)
        val off = frame.litPoints().count { abs(signedDistance(it)) > ON_CONTOUR_TOLERANCE_PX }
        assertTrue(off > 0, "旋转 20° 后的描边应当离开轮廓，实际离开的亮像素数为 0")
    }

    @Test
    fun `等待光带沿边缘跑，长度约为周长的 28%`() {
        val start = litSamples(tMs = 0L)
        val quarter = litSamples(tMs = 325L)
        val half = litSamples(tMs = 650L)

        val fraction = start.size / SAMPLES.toFloat()
        assertTrue(fraction in 0.24f..0.32f, "光带应约占周长的 28%，实际 ${"%.2f".format(fraction)}（${start.size}/$SAMPLES）")

        // 转过 1/4 圈：与原位置基本错开；转过半圈：完全不重叠。
        // 两帧自己也必须各有一段 28% 的光带 —— 否则「不重叠」会空过（光带在那一侧整段消失时也一样不重叠）
        for ((label, lit) in listOf("转 1/4 圈" to quarter, "转半圈" to half)) {
            val f = lit.size / SAMPLES.toFloat()
            assertTrue(f in 0.24f..0.32f, "$label 后光带仍应约占周长的 28%，实际 ${"%.2f".format(f)}（${lit.size}/$SAMPLES）")
        }
        assertTrue(start.intersect(quarter).size <= SAMPLES * 6 / 100, "转 1/4 圈后光带应当基本离开原位置")
        assertTrue(start.intersect(half).isEmpty(), "转半圈后光带不应留在原位置")
    }

    @Test
    fun `等待光带绕满一圈：每八分之一圈都有一段，顶边底边左右两端都轮得到`() {
        val seen = mutableSetOf<Edge>()
        for (eighth in 0 until 8) {
            val tMs = 1_300L * eighth / 8
            val lit = litSamples(tMs = tMs)
            val fraction = lit.size / SAMPLES.toFloat()
            assertTrue(fraction in 0.24f..0.32f, "t=${tMs}ms：光带应约占周长的 28%，实际 ${"%.0f".format(fraction * 100)}%（${lit.size}/$SAMPLES）")
            val frame = render(progress = 0f, tMs = tMs, waiting = true)
            Edge.entries.filter { frame.litOnEdge(it) }.forEach { seen.add(it) }
        }
        assertEquals(Edge.entries.toSet(), seen, "光带应绕满一整圈")
    }

    @Test
    fun `下载时亮线只亮到进度为止`() {
        assertTrue(render(progress = 0f, tMs = 0L, waiting = false).litCount == 0, "进度为 0 时不应有亮色")

        val inset = INSET_PX
        val outlineWidth = WIDTH_PX - 2 * inset
        for (p in listOf(0.2f, 0.5f, 0.83f)) {
            val frame = render(progress = p, tMs = 0L, waiting = false)
            val reach = inset + outlineWidth * p
            val points = frame.litPoints()
            assertTrue(points.isNotEmpty(), "p=$p：应有亮色")
            val beyond = points.filter { it.x > reach + ON_CONTOUR_TOLERANCE_PX }
            assertTrue(beyond.isEmpty(), "p=$p：亮色越过了进度线 ${"%.1f".format(reach)}px，例如 ${beyond.take(3)}")
            val off = points.filter { abs(signedDistance(it)) > ON_CONTOUR_TOLERANCE_PX }
            assertTrue(off.isEmpty(), "p=$p：有 ${off.size} 个亮像素离开了胶囊轮廓")
        }
    }

    @Test
    fun `下载时亮线和轨道线一样粗：轮廓外侧的半边也要亮`() {
        val frame = render(progress = 0.5f, tMs = 0L, waiting = false)
        val inset = INSET_PX
        val points = frame.litPoints()
        // 顶边 / 底边的中段（远离圆角）
        val topOuter = points.any { it.y + 0.5f < inset && it.x in 40f..100f }
        val bottomOuter = points.any { it.y + 0.5f > HEIGHT_PX - inset && it.x in 40f..100f }
        assertTrue(topOuter, "顶边轮廓外侧应有亮色（描边以轮廓为中心线，内外各伸一半）")
        assertTrue(bottomOuter, "底边轮廓外侧应有亮色")
    }

    @Test
    fun `下载到 60% 时左端顶边底边已亮、右端不亮；100% 时整圈都亮`() {
        // 亮线按横坐标从左到右展开：同一时刻顶边和底边亮到一样的位置
        val partly = render(progress = 0.6f, tMs = 0L, waiting = false)
        for (edge in listOf(Edge.LEFT, Edge.TOP, Edge.BOTTOM)) {
            assertTrue(partly.litOnEdge(edge), "60% 时 $edge 应已亮")
        }
        assertFalse(partly.litOnEdge(Edge.RIGHT), "60% 时 ${Edge.RIGHT} 不应亮")

        val full = render(progress = 1f, tMs = 0L, waiting = false)
        for (edge in Edge.entries) {
            assertTrue(full.litOnEdge(edge), "100% 时 $edge 应当亮")
        }
    }

    private companion object {
        /**
         * 注册 Compose 的桌面图形实现（Skiko）。它是进程级的静态登记，重复注册会抛
         * 「已注册了另一个实例」，所以整个测试进程只做这一次。
         */
        private val graphicsRegistered: Unit = registerSkikoComposeImplementation()

        /** 与 [BufferCapsule] 一致的几何（dp），按 2 倍密度画。 */
        const val DENSITY = 2f
        const val WIDTH_DP = 148
        const val HEIGHT_DP = 44
        const val RADIUS_DP = 22
        const val STROKE_DP = 1.7f
        const val SAMPLES = 360

        val WIDTH_PX = (WIDTH_DP * DENSITY).toInt()
        val HEIGHT_PX = (HEIGHT_DP * DENSITY).toInt()
        val INSET_PX = STROKE_DP * DENSITY

        /** 亮像素中心到轮廓中心线的最大距离：描边半宽 + 1px 抗锯齿余量。 */
        const val ON_CONTOUR_TOLERANCE_PX = STROKE_DP * DENSITY / 2f + 1f
    }
}
