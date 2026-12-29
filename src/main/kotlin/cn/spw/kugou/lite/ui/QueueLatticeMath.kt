package cn.spw.kugou.lite.ui

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Folia Lattice 无限队列拼接墙 —— 纯数学几何与布局引擎。
 *
 * 完整对齐 `Folia-CE/folia-web` 核心常量与算法：
 * - 单元 `128px` + 缝隙 `8px`（步长 `136px`）
 * - 每块 `12×8` 格（`1632×1088` 世界单位），恰好 12 个无空洞槽位
 * - 4 个基础模板 × 4 种镜像变换 = 16 种确定性块朝向（相邻块绝不共用基础模板）
 * - 展开主砖原地放大为 `6×6`（`808×808`），**仅重排所在块内 12 个槽位**，零级联推动外块
 */
internal object QueueLatticeMath {

    const val CELL_SIZE = 128f
    const val GAP = 8f
    const val PITCH = CELL_SIZE + GAP // 136f
    const val BLOCK_COLS = 12
    const val BLOCK_ROWS = 8
    const val SLOTS_PER_BLOCK = 12
    const val BLOCK_W = BLOCK_COLS * PITCH // 1632f
    const val BLOCK_H = BLOCK_ROWS * PITCH // 1088f
    const val INNER_W = BLOCK_W - GAP // 1624f
    const val INNER_H = BLOCK_H - GAP // 1080f
    const val OVERSCAN = 420f
    const val FIELD_ASPECT = 2.2f
    const val DRAG_THRESHOLD_PX = 7f
    const val MAX_RENDERED_INSTANCES = 600

    data class CellRect(val x: Int, val y: Int, val w: Int, val h: Int)

    /** 块内连续浮点世界坐标矩形（范围严格落在 `[0, INNER_W] × [0, INNER_H]`）。 */
    data class WorldRect(val x: Float, val y: Float, val w: Float, val h: Float)

    data class BlockOrientation(val baseIdx: Int, val refIdx: Int)

    data class Geometry(val blocksPerRow: Int, val blockRows: Int, val cellSlots: Int)

    data class InstanceKey(val bc: Int, val br: Int, val slot: Int) {
        val id: String get() = "$bc:$br:$slot"
    }

    data class PlacedInstance(
        val key: InstanceKey,
        val queueIndex: Int,
        val worldX: Float,
        val worldY: Float,
        val worldW: Float,
        val worldH: Float,
        val isExpanded: Boolean,
    )

    /** 4 个无空洞 12×8 基础模板（每个恰好 12 槽位、面积 96 格）。 */
    val TEMPLATES: List<List<CellRect>> = listOf(
        // T0
        listOf(
            CellRect(0, 0, 3, 4), CellRect(3, 0, 4, 4), CellRect(7, 0, 2, 2), CellRect(9, 0, 3, 2),
            CellRect(7, 2, 3, 2), CellRect(10, 2, 2, 2), CellRect(0, 4, 2, 2), CellRect(2, 4, 3, 2),
            CellRect(5, 4, 2, 4), CellRect(7, 4, 3, 4), CellRect(10, 4, 2, 4), CellRect(0, 6, 5, 2),
        ),
        // T1
        listOf(
            CellRect(0, 0, 4, 4), CellRect(4, 0, 2, 2), CellRect(6, 0, 3, 2), CellRect(9, 0, 3, 4),
            CellRect(4, 2, 2, 2), CellRect(6, 2, 3, 2), CellRect(0, 4, 3, 2), CellRect(3, 4, 2, 4),
            CellRect(5, 4, 4, 4), CellRect(9, 4, 3, 2), CellRect(0, 6, 3, 2), CellRect(9, 6, 3, 2),
        ),
        // T2
        listOf(
            CellRect(0, 0, 2, 4), CellRect(2, 0, 3, 2), CellRect(5, 0, 4, 4), CellRect(9, 0, 3, 2),
            CellRect(2, 2, 3, 2), CellRect(9, 2, 3, 4), CellRect(0, 4, 3, 4), CellRect(3, 4, 2, 2),
            CellRect(5, 4, 2, 2), CellRect(7, 4, 2, 4), CellRect(3, 6, 4, 2), CellRect(9, 6, 3, 2),
        ),
        // T3
        listOf(
            CellRect(0, 0, 3, 2), CellRect(3, 0, 3, 4), CellRect(6, 0, 4, 2), CellRect(10, 0, 2, 4),
            CellRect(0, 2, 3, 4), CellRect(6, 2, 2, 2), CellRect(8, 2, 2, 4), CellRect(3, 4, 3, 2),
            CellRect(6, 4, 2, 4), CellRect(8, 6, 4, 2), CellRect(0, 6, 6, 2), CellRect(10, 4, 2, 2),
        ),
    )

    /** 块内原地 6×6 展开重排基准布局（6×6 主砖 36 格 + 11 配角槽 60 格 = 96 格无空洞）。 */
    val REFLOW_BASE: List<CellRect> = listOf(
        CellRect(0, 0, 6, 6), // 主砖（808×808 世界单位）
        CellRect(6, 0, 2, 2), CellRect(8, 0, 2, 2), CellRect(10, 0, 2, 2),
        CellRect(6, 2, 3, 2), CellRect(9, 2, 3, 2),
        CellRect(6, 4, 2, 4), CellRect(8, 4, 2, 4), CellRect(10, 4, 2, 4),
        CellRect(0, 6, 2, 2), CellRect(2, 6, 2, 2), CellRect(4, 6, 2, 2),
    )

    /** 响应式缩放（对齐 Folia PosterWall.tsx）。 */
    fun scaleForWidth(widthDp: Float): Float = when {
        widthDp < 640f -> 0.52f
        widthDp < 1100f -> 0.64f
        else -> 0.76f
    }

    private fun floorMod(n: Int, m: Int): Int {
        val r = n % m
        return if (r < 0) r + m else r
    }

    /** 32-bit 坐标哈希（无状态，任意负/正整数块坐标稳定映射）。 */
    fun mixBlockCoords(bc: Int, br: Int): Int {
        var h = (bc * 0x9e3779b1.toInt()) xor (br * 0x85ebca6b.toInt())
        h = (h xor (h ushr 16)) * 0x2c1b3c6d
        return (h xor (h ushr 15)) and 0x7FFFFFFF
    }

    fun reflectRect(r: CellRect, ref: Int): CellRect {
        val fx = if ((ref and 1) != 0) BLOCK_COLS - r.x - r.w else r.x
        val fy = if ((ref and 2) != 0) BLOCK_ROWS - r.y - r.h else r.y
        return CellRect(fx, fy, r.w, r.h)
    }

    fun blockOrientation(bc: Int, br: Int): BlockOrientation {
        val baseIdx = floorMod(bc + br * 2, 4)
        val refIdx = mixBlockCoords(bc, br) % 4
        return BlockOrientation(baseIdx, refIdx)
    }

    /** 返回某块内 12 个槽位的整数格子坐标；当 [expandedSlot] >= 0 时做 6×6 块内无重叠重排。 */
    fun layoutBlock(bc: Int, br: Int, expandedSlot: Int = -1): List<CellRect> {
        val ori = blockOrientation(bc, br)
        val base = TEMPLATES[ori.baseIdx].map { reflectRect(it, ori.refIdx) }
        if (expandedSlot !in 0 until SLOTS_PER_BLOCK) return base

        val orig = base[expandedSlot]
        val cx = orig.x + orig.w / 2f
        val cy = orig.y + orig.h / 2f
        val rFlip = (if (cx > BLOCK_COLS / 2f) 1 else 0) or (if (cy > BLOCK_ROWS / 2f) 2 else 0)

        val out = MutableList(SLOTS_PER_BLOCK) { REFLOW_BASE[0] }
        out[expandedSlot] = reflectRect(REFLOW_BASE[0], rFlip)
        var k = 1
        for (i in 0 until SLOTS_PER_BLOCK) {
            if (i == expandedSlot) continue
            out[i] = reflectRect(REFLOW_BASE[k++], rFlip)
        }
        return out
    }

    private fun reflectWorldRect(r: WorldRect, ref: Int): WorldRect {
        val fx = if ((ref and 1) != 0) INNER_W - r.x - r.w else r.x
        val fy = if ((ref and 2) != 0) INNER_H - r.y - r.h else r.y
        return WorldRect(fx, fy, r.w, r.h)
    }

    /**
     * 将 [count] 个无重叠矩形严丝合缝地排入 `[x, x+w] × [y, y+h]`（相邻缝隙严格等于 [GAP]），
     * 自动挑选令子砖宽高比最接近 1:1 的行数，避免出现极窄细条。
     */
    private fun packRegion(x: Float, y: Float, w: Float, h: Float, count: Int): List<WorldRect> {
        if (count <= 0) return emptyList()
        if (count == 1) return listOf(WorldRect(x, y, w, h))

        var bestRows = 1
        var bestScore = Float.POSITIVE_INFINITY
        for (rows in 1..count) {
            val rh = (h - GAP * (rows - 1)) / rows
            if (rh <= 40f) continue
            val maxCols = (count + rows - 1) / rows
            val minCw = (w - GAP * (maxCols - 1)) / maxCols
            if (minCw <= 40f) continue
            val minCols = count / rows
            val maxCw = (w - GAP * (minCols.coerceAtLeast(1) - 1)) / minCols.coerceAtLeast(1)
            val dist1 = maxOf(minCw / rh, rh / minCw)
            val dist2 = maxOf(maxCw / rh, rh / maxCw)
            val score = maxOf(dist1, dist2)
            if (score < bestScore) {
                bestScore = score
                bestRows = rows
            }
        }

        val out = ArrayList<WorldRect>(count)
        val baseCols = count / bestRows
        val extraRows = count % bestRows
        val rh = (h - GAP * (bestRows - 1)) / bestRows
        for (row in 0 until bestRows) {
            val cols = baseCols + if (row < extraRows) 1 else 0
            val cw = (w - GAP * (cols - 1)) / cols
            val ry = y + row * (rh + GAP)
            for (col in 0 until cols) {
                val rx = x + col * (cw + GAP)
                out.add(WorldRect(rx, ry, cw, rh))
            }
        }
        return out
    }

    /**
     * 返回某块内 12 个槽位的块内世界坐标矩形：
     * - 未指定 [expandAspect]（或接近 1:1）时，沿用经典整数格 `12×8` 模板与 `6×6` 重排；
     * - 指定任意连续宽高比 [expandAspect]（如 16:9、21:9、4:3、9:16、2.39:1 等任意比例）时，
     *   按精确比例生成主砖 `(heroW, heroH)`，并将剩余 L 形区域拆分为右区 / 下区 / 右下角三块
     *   动态排满其余 11 张邻居封面，**100% 零重叠、零黑缝、严格对齐块边界 `1624×1080`**。
     */
    fun layoutBlockWorld(
        bc: Int,
        br: Int,
        expandedSlot: Int = -1,
        expandAspect: Float? = null,
    ): List<WorldRect> {
        if (expandedSlot !in 0 until SLOTS_PER_BLOCK || expandAspect == null || expandAspect <= 0f || kotlin.math.abs(expandAspect - 1f) < 0.04f) {
            return layoutBlock(bc, br, expandedSlot).map { r ->
                WorldRect(r.x * PITCH, r.y * PITCH, r.w * PITCH - GAP, r.h * PITCH - GAP)
            }
        }

        val ori = blockOrientation(bc, br)
        val base = TEMPLATES[ori.baseIdx].map { reflectRect(it, ori.refIdx) }
        val orig = base[expandedSlot]
        val cx = orig.x + orig.w / 2f
        val cy = orig.y + orig.h / 2f
        val rFlip = (if (cx > BLOCK_COLS / 2f) 1 else 0) or (if (cy > BLOCK_ROWS / 2f) 2 else 0)

        val ratio = expandAspect.coerceIn(0.45f, 2.60f)
        val maxHeroW = 1220f
        val maxHeroH = 816f
        val targetArea = 680_000f
        var heroW = sqrt(targetArea * ratio)
        var heroH = heroW / ratio
        if (heroW > maxHeroW) {
            heroW = maxHeroW
            heroH = heroW / ratio
        }
        if (heroH > maxHeroH) {
            heroH = maxHeroH
            heroW = heroH * ratio
        }

        val remW = INNER_W - heroW - GAP
        val remH = INNER_H - heroH - GAP
        val areaR = remW * heroH
        val areaB = heroW * remH
        val areaC = remW * remH
        val totalRem = (areaR + areaB + areaC).coerceAtLeast(1f)

        val nC = ((11f * areaC / totalRem).roundToInt()).coerceIn(1, 3)
        val remSlots = SLOTS_PER_BLOCK - 1 - nC
        val nR = ((remSlots * areaR / (areaR + areaB).coerceAtLeast(1f)).roundToInt()).coerceIn(2, remSlots - 2)
        val nB = remSlots - nR

        val companions = ArrayList<WorldRect>(SLOTS_PER_BLOCK - 1)
        companions.addAll(packRegion(heroW + GAP, 0f, remW, heroH, nR))
        companions.addAll(packRegion(0f, heroH + GAP, heroW, remH, nB))
        companions.addAll(packRegion(heroW + GAP, heroH + GAP, remW, remH, nC))

        val heroRect = reflectWorldRect(WorldRect(0f, 0f, heroW, heroH), rFlip)
        val out = MutableList(SLOTS_PER_BLOCK) { heroRect }
        var k = 0
        for (i in 0 until SLOTS_PER_BLOCK) {
            if (i == expandedSlot) continue
            out[i] = reflectWorldRect(companions[k++], rFlip)
        }
        return out
    }

    fun geometry(totalEntries: Int): Geometry {
        val safeTotal = totalEntries.coerceAtLeast(1)
        val blocks = ceil(safeTotal.toDouble() / SLOTS_PER_BLOCK).toInt().coerceAtLeast(1)
        val bpr = if (blocks <= 1) 1 else sqrt(FIELD_ASPECT * blocks * BLOCK_ROWS / BLOCK_COLS).roundToInt().coerceAtLeast(1)
        val brs = ceil(blocks.toDouble() / bpr).toInt().coerceAtLeast(1)
        return Geometry(blocksPerRow = bpr, blockRows = brs, cellSlots = bpr * brs * SLOTS_PER_BLOCK)
    }

    fun slotQueueIndex(bc: Int, br: Int, slot: Int, geom: Geometry, totalEntries: Int): Int {
        if (totalEntries <= 0) return 0
        val lc = floorMod(bc, geom.blocksPerRow)
        val lr = floorMod(br, geom.blockRows)
        val cellSlot = (lr * geom.blocksPerRow + lc) * SLOTS_PER_BLOCK + slot
        return floorMod(cellSlot, totalEntries)
    }

    /**
     * 裁剪当前视口 + 动态预加载边距内可见的海报实例：
     * - 真正落在视口内的砖块（`inView`）始终 **100% 全量渲染**，避免任何分辨率/缩放比下出现缺行黑边
     * - 屏外缓冲（`overscanOnly`）按当前 `scale` 动态收放边距与数量预算，并按距视口中心从近到远填充
     * - 始终保留展开主砖并置于列表末尾（最顶层绘制）
     */
    fun visibleInstances(
        camX: Float,
        camY: Float,
        viewportW: Float,
        viewportH: Float,
        scale: Float,
        totalEntries: Int,
        expanded: InstanceKey?,
        expandAspect: Float? = null,
    ): List<PlacedInstance> {
        if (totalEntries <= 0 || scale <= 0.01f) return emptyList()
        val geom = geometry(totalEntries)
        val viewLeft = -camX / scale
        val viewTop = -camY / scale
        val viewRight = (viewportW - camX) / scale
        val viewBottom = (viewportH - camY) / scale
        val viewCenterX = (viewLeft + viewRight) * 0.5f
        val viewCenterY = (viewTop + viewBottom) * 0.5f

        // 缩放越远（scale 越小），收紧屏外 overscan 屏幕像素宽度，避免 420/0.28 拉出海量屏外砖块
        val effectiveOverscan = (OVERSCAN * scale.coerceIn(0.35f, 1.0f)).coerceIn(140f, OVERSCAN)
        val left = (-camX - effectiveOverscan) / scale
        val top = (-camY - effectiveOverscan) / scale
        val right = (viewportW - camX + effectiveOverscan) / scale
        val bottom = (viewportH - camY + effectiveOverscan) / scale

        val bMinX = floor(left / BLOCK_W).toInt()
        val bMaxX = floor(right / BLOCK_W).toInt()
        val bMinY = floor(top / BLOCK_H).toInt()
        val bMaxY = floor(bottom / BLOCK_H).toInt()

        val inView = ArrayList<PlacedInstance>(128)
        val overscanOnly = ArrayList<PlacedInstance>(64)
        var expandedPlaced: PlacedInstance? = null

        for (br in bMinY..bMaxY) {
            for (bc in bMinX..bMaxX) {
                val expSlot = if (expanded != null && expanded.bc == bc && expanded.br == br) expanded.slot else -1
                val rects = layoutBlockWorld(bc, br, expSlot, expandAspect)
                for (slot in 0 until SLOTS_PER_BLOCK) {
                    val r = rects[slot]
                    val wx = bc * BLOCK_W + r.x
                    val wy = br * BLOCK_H + r.y
                    val ww = r.w
                    val wh = r.h
                    val isExp = expSlot == slot
                    if (!isExp && (wx + ww < left || wx > right || wy + wh < top || wy > bottom)) continue
                    val placed = PlacedInstance(
                        key = InstanceKey(bc, br, slot),
                        queueIndex = slotQueueIndex(bc, br, slot, geom, totalEntries),
                        worldX = wx,
                        worldY = wy,
                        worldW = ww,
                        worldH = wh,
                        isExpanded = isExp,
                    )
                    if (isExp) {
                        expandedPlaced = placed
                    } else {
                        val isInViewport = !(wx + ww < viewLeft || wx > viewRight || wy + wh < viewTop || wy > viewBottom)
                        if (isInViewport) {
                            inView.add(placed)
                        } else {
                            overscanOnly.add(placed)
                        }
                    }
                }
            }
        }

        // 动态计算屏外缓冲预算：放大时多预加载保证拖拽跟手，缩小时收敛缓冲节省开销
        val overscanBudget = (inView.size * (0.35f + 0.45f * scale.coerceIn(0.28f, 1.5f))).toInt()
            .coerceIn(24, 240)
        if (overscanOnly.size > overscanBudget) {
            overscanOnly.sortBy { item ->
                val dx = item.worldX + item.worldW * 0.5f - viewCenterX
                val dy = item.worldY + item.worldH * 0.5f - viewCenterY
                dx * dx + dy * dy
            }
        }

        val overscanCount = overscanOnly.size.coerceAtMost(overscanBudget)
        val result = ArrayList<PlacedInstance>(inView.size + overscanCount + 1)
        result.addAll(inView)
        for (i in 0 until overscanCount) {
            result.add(overscanOnly[i])
        }
        if (expandedPlaced != null) {
            result.add(expandedPlaced)
        }
        return result
    }

    /** 查找距视口中心最近的某首歌副本（用于初始进入与切歌自动平滑飞行）。 */
    fun locateNearestInstance(
        queueIndex: Int,
        totalEntries: Int,
        camX: Float,
        camY: Float,
        viewportW: Float,
        viewportH: Float,
        scale: Float,
    ): InstanceKey? {
        if (totalEntries <= 0 || scale <= 0.01f) return null
        val targetQ = floorMod(queueIndex, totalEntries)
        val geom = geometry(totalEntries)
        val vcx = (viewportW / 2f - camX) / scale
        val vcy = (viewportH / 2f - camY) / scale
        val cbc = (vcx / BLOCK_W - 0.5f).roundToInt()
        val cbr = (vcy / BLOCK_H - 0.5f).roundToInt()

        var best: InstanceKey? = null
        var bestDist = Float.POSITIVE_INFINITY
        for (br in (cbr - 1)..(cbr + 1)) {
            for (bc in (cbc - 1)..(cbc + 1)) {
                val rects = layoutBlock(bc, br, -1)
                for (slot in 0 until SLOTS_PER_BLOCK) {
                    if (slotQueueIndex(bc, br, slot, geom, totalEntries) != targetQ) continue
                    val r = rects[slot]
                    val dx = bc * BLOCK_W + (r.x + r.w / 2f) * PITCH - vcx
                    val dy = br * BLOCK_H + (r.y + r.h / 2f) * PITCH - vcy
                    val d = dx * dx + dy * dy
                    if (d < bestDist) {
                        bestDist = d
                        best = InstanceKey(bc, br, slot)
                    }
                }
            }
        }
        return best ?: InstanceKey(cbc, cbr, 0)
    }

    /** 计算使指定海报居中的目标相机偏移 `(camX, camY)`。 */
    fun cameraToCenter(
        key: InstanceKey,
        expanded: InstanceKey?,
        viewportW: Float,
        viewportH: Float,
        scale: Float,
        expandAspect: Float? = null,
    ): Pair<Float, Float> {
        val expSlot = if (expanded != null && expanded.bc == key.bc && expanded.br == key.br) expanded.slot else -1
        val r = layoutBlockWorld(key.bc, key.br, expSlot, expandAspect)[key.slot]
        val cx = key.bc * BLOCK_W + r.x + r.w / 2f
        val cy = key.br * BLOCK_H + r.y + r.h / 2f
        return (viewportW / 2f - cx * scale) to (viewportH / 2f - cy * scale)
    }
}
