package cn.spw.kugou.lite.ui

/**
 * 发现页流式布局的纯逻辑 —— 列数自适应与瀑布流分列。
 *
 * ## 为什么独立成文件
 *
 * 这两条规则是发现页观感的核心，且必须是**可单测的纯函数**：
 * UI 层（[DiscoverPage]）只消费结果，不在组合期里做算术。
 *
 * ## 规则
 *
 * - 列数 = 可用宽度 ÷ [DISCOVER_MIN_COLUMN_WIDTH_DP]，向下取整，保底 1、封顶 [DISCOVER_MAX_COLUMNS]
 * - 分列按「轮转」：第 i 个区块进第 `i % 列数` 列。这样：
 *   1. 视觉阅读顺序与配置顺序一致（自上而下逐行扫过各列）
 *   2. 每列独立往下排 —— 矮卡片下方立刻排进下一个区块，
 *      不会像「等高行」那样在卡底撑出一块页面底色的空洞
 */

/** 每列（含区块卡片与列间距）至少要有这么宽，才会再多分一列。 */
internal const val DISCOVER_MIN_COLUMN_WIDTH_DP = 300f

/** 列数上限：内容区块最多 4 个，列再多只会让每列过窄。 */
internal const val DISCOVER_MAX_COLUMNS = 3

/**
 * 按可用宽度算列数。非法宽度（0/负数，理论不该出现）保底单列。
 */
internal fun discoverColumnCount(availableWidthDp: Float): Int {
    if (availableWidthDp <= 0f) return 1
    return (availableWidthDp / DISCOVER_MIN_COLUMN_WIDTH_DP)
        .toInt()
        .coerceIn(1, DISCOVER_MAX_COLUMNS)
}

/**
 * 按可用宽度与用户偏好列数算最终列数。
 *
 * - `preferredColumns in 1..4`：严格按用户选择的 1~4 栏排版；
 * - `preferredColumns == 0`（自动）：按可用宽度自适应 1~4 栏。
 */
internal fun discoverEffectiveColumnCount(availableWidthDp: Float, preferredColumns: Int): Int {
    if (preferredColumns in 1..4) return preferredColumns
    if (availableWidthDp <= 0f) return 1
    return (availableWidthDp / DISCOVER_MIN_COLUMN_WIDTH_DP)
        .toInt()
        .coerceIn(1, 4)
}

/**
 * 把区块 id 按列数轮转分成瀑布列（保留供既有单测兼容）。
 */
internal fun discoverFlowColumns(ids: List<String>, columns: Int): List<List<String>> {
    if (ids.isEmpty()) return emptyList()
    val cols = columns.coerceAtLeast(1)
    val buckets = List(cols) { mutableListOf<String>() }
    ids.forEachIndexed { index, id -> buckets[index % cols].add(id) }
    return buckets.filter { it.isNotEmpty() }
}

/**
 * 高度均衡瀑布流分列（最短列优先贪心分配）：
 * 每次把下一个卡片放进当前预估总高度最矮的那一列，避免出现「左边通天塔、右边一大片空洞」。
 *
 * @param ids 区块 id（已剔除通栏卡片）
 * @param columns 目标列数（1..4）
 * @param weightOf 每个卡片的预估高度权重（正整数）
 */
internal fun discoverBalancedFlowColumns(
    ids: List<String>,
    columns: Int,
    weightOf: (String) -> Int,
): List<List<String>> {
    if (ids.isEmpty()) return emptyList()
    val cols = columns.coerceIn(1, 4).coerceAtMost(ids.size)
    val buckets = List(cols) { mutableListOf<String>() }
    val heights = IntArray(cols)
    for (id in ids) {
        var best = 0
        for (i in 1 until cols) {
            if (heights[i] < heights[best]) best = i
        }
        buckets[best].add(id)
        heights[best] += weightOf(id).coerceAtLeast(1)
    }
    return buckets.filter { it.isNotEmpty() }
}

/** 发现页混合跨栏分段模型：同时支持通栏、多栏拼行（如 2栏+1栏、3栏+1栏、2栏+2栏）与 1栏均衡瀑布流。 */
internal sealed class DiscoverSegment {
    data class FullWidth(val id: String) : DiscoverSegment()
    data class SpanRow(val items: List<Pair<String, Int>>) : DiscoverSegment()
    data class Masonry(val ids: List<String>) : DiscoverSegment()
}

/**
 * 将可见区块切分为「通栏 / 多栏拼行 / 1栏均衡瀑布流」三类段落。
 *
 * - `fm` 或 `span >= pageColumns`：独占整行 [DiscoverSegment.FullWidth]；
 * - `span in 2 until pageColumns`：自动与紧邻的合适卡片（含 1 栏或其他多栏卡）拼成一行 [DiscoverSegment.SpanRow]，
 *   例如 3 栏模式下 `2栏 + 1栏` 同行并排，4 栏模式下 `2栏 + 2栏` 或 `3栏 + 1栏` 同行并排；
 * - 连续纯 `1栏` 卡片归入 [DiscoverSegment.Masonry] 走最短列优先均衡瀑布流。
 */
internal fun discoverSpanSegments(
    ids: List<String>,
    pageColumns: Int,
    spanOf: (String) -> Int,
): List<DiscoverSegment> {
    if (ids.isEmpty()) return emptyList()
    val cols = pageColumns.coerceIn(1, 4)
    val out = ArrayList<DiscoverSegment>()
    val pendingMasonry = ArrayList<String>()
    val remaining = ids.toMutableList()

    fun flushMasonry() {
        if (pendingMasonry.isNotEmpty()) {
            out.add(DiscoverSegment.Masonry(pendingMasonry.toList()))
            pendingMasonry.clear()
        }
    }

    while (remaining.isNotEmpty()) {
        val id = remaining.removeAt(0)
        val span = if (id == "fm") cols else spanOf(id).coerceIn(1, cols)
        when {
            id == "fm" || (cols > 1 && span >= cols) -> {
                flushMasonry()
                out.add(DiscoverSegment.FullWidth(id))
            }
            span > 1 -> {
                flushMasonry()
                val row = ArrayList<Pair<String, Int>>()
                row.add(id to span)
                var used = span
                // 前瞻补洞：如果当前行右侧还有剩余栏位，继续往后找能放得下的卡片自动填进来，
                // 避免 3 栏模式下「2栏 + 2栏」强行换行留出右侧整列空白空洞。
                var scan = 0
                while (used < cols && scan < remaining.size) {
                    val curId = remaining[scan]
                    val curSpan = if (curId == "fm") cols else spanOf(curId).coerceIn(1, cols)
                    if (curId != "fm" && curSpan < cols && used + curSpan <= cols) {
                        row.add(curId to curSpan)
                        used += curSpan
                        remaining.removeAt(scan)
                        if (used == cols) break
                    } else {
                        scan++
                    }
                }
                out.add(DiscoverSegment.SpanRow(row))
            }
            else -> {
                pendingMasonry.add(id)
            }
        }
    }
    flushMasonry()
    return out
}

// ---------------------------------------------------------------------------
// 二维 Bento 网格纯函数引擎（4栏=8格, 3栏=6格, 2栏=8格, 1栏=8格）
// ---------------------------------------------------------------------------

/** 返回当前发现页总栏数对应的二维网格总列数：3栏=6格，其余=8格。 */
internal fun bentoGridColumns(pageColumns: Int): Int =
    when (pageColumns.coerceIn(1, 4)) {
        3 -> 6
        else -> 8
    }

/** 把传统 `CardSize` 映射为二维网格的默认 `(w, h)` 占用格数（自动夹紧到当前网格列数）。 */
internal fun bentoDefaultSize(
    id: String,
    cardSize: cn.spw.kugou.lite.sidecar.DiscoverConfig.CardSize,
    pageColumns: Int,
): Pair<Int, Int> {
    val gridCols = bentoGridColumns(pageColumns)
    if (id == "fm") return gridCols to 2
    val cols = pageColumns.coerceIn(1, 4)
    val span = cardSize.effectiveSpan(cols)
    val w = when {
        cardSize.spanFull || (cols > 1 && span >= cols) -> gridCols
        cols == 3 -> (span * 2).coerceIn(1, 6)
        cols == 4 -> (span * 2).coerceIn(1, 8)
        cols == 2 -> (span * 4).coerceIn(1, 8)
        else -> 8
    }
    val h = if (cardSize.tall) 4 else 2
    return w.coerceIn(1, gridCols) to h
}

/** 矩形碰撞与越界检测。 */
internal fun bentoCanPlace(
    placements: Map<String, cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement>,
    ignoreId: String?,
    candidate: cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement,
    gridCols: Int,
): Boolean {
    if (candidate.col < 0 || candidate.row < 0 || candidate.w < 1 || candidate.h < 1) return false
    if (candidate.col + candidate.w > gridCols) return false
    for ((id, other) in placements) {
        if (id == ignoreId) continue
        val overlapX = candidate.col < other.col + other.w && candidate.col + candidate.w > other.col
        val overlapY = candidate.row < other.row + other.h && candidate.row + candidate.h > other.row
        if (overlapX && overlapY) return false
    }
    return true
}

/** 从上到下、从左到右扫描第一个可容纳 `(w, h)` 的空位。 */
internal fun bentoFirstFit(
    placements: Map<String, cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement>,
    w: Int,
    h: Int,
    gridCols: Int,
    maxScanRow: Int = 240,
): Pair<Int, Int> {
    val safeW = w.coerceIn(1, gridCols)
    val safeH = h.coerceAtLeast(1)
    for (r in 0..maxScanRow) {
        for (c in 0..(gridCols - safeW)) {
            val cand = cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement(c, r, safeW, safeH)
            if (bentoCanPlace(placements, ignoreId = null, candidate = cand, gridCols = gridCols)) {
                return c to r
            }
        }
    }
    val bottom = placements.values.maxOfOrNull { it.row + it.h } ?: 0
    return 0 to bottom
}

/** 保留已有合法坐标，对新增或越界/冲突卡片自动首适装箱。 */
internal fun bentoAutoPack(
    ids: List<String>,
    pageColumns: Int,
    existing: Map<String, cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement>,
    sizeOf: (String) -> cn.spw.kugou.lite.sidecar.DiscoverConfig.CardSize,
): Map<String, cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement> {
    val gridCols = bentoGridColumns(pageColumns)
    val out = LinkedHashMap<String, cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement>()
    // 第一轮：先放回已有合法且不重叠的卡片
    for (id in ids) {
        val saved = existing[id] ?: continue
        val clampedW = saved.w.coerceIn(1, gridCols)
        val clampedCol = saved.col.coerceIn(0, (gridCols - clampedW).coerceAtLeast(0))
        val cand = saved.copy(col = clampedCol, row = saved.row.coerceAtLeast(0), w = clampedW)
        if (bentoCanPlace(out, ignoreId = null, candidate = cand, gridCols = gridCols)) {
            out[id] = cand
        }
    }
    // 第二轮：给新卡片或冲突卡片按顺序首适找空位
    for (id in ids) {
        if (id in out) continue
        val (w, h) = bentoDefaultSize(id, sizeOf(id), pageColumns)
        val (c, r) = bentoFirstFit(out, w, h, gridCols)
        out[id] = cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement(c, r, w, h)
    }
    return out
}

/** 将指定卡片移动到任意 `(targetCol, targetRow)`，冲突卡片按行顺序向下避让。 */
internal fun bentoResolveMove(
    placements: Map<String, cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement>,
    movingId: String,
    targetCol: Int,
    targetRow: Int,
    gridCols: Int,
): Map<String, cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement> {
    val cur = placements[movingId] ?: return placements
    val clampedCol = targetCol.coerceIn(0, (gridCols - cur.w).coerceAtLeast(0))
    val clampedRow = targetRow.coerceAtLeast(0)
    val placed = LinkedHashMap<String, cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement>()
    placed[movingId] = cur.copy(col = clampedCol, row = clampedRow)

    val others = placements.entries
        .filter { it.key != movingId }
        .sortedWith(compareBy({ it.value.row }, { it.value.col }))
    for ((id, p) in others) {
        if (bentoCanPlace(placed, ignoreId = null, candidate = p, gridCols = gridCols)) {
            placed[id] = p
        } else {
            var nextRow = p.row + 1
            while (nextRow < p.row + 200) {
                val shifted = p.copy(row = nextRow)
                if (bentoCanPlace(placed, ignoreId = null, candidate = shifted, gridCols = gridCols)) {
                    placed[id] = shifted
                    break
                }
                nextRow++
            }
        }
    }
    return placed
}

/** 调整指定卡片占用格数 `(newW, newH)` 并自动避让冲突。 */
internal fun bentoResolveResize(
    placements: Map<String, cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement>,
    id: String,
    newW: Int,
    newH: Int,
    gridCols: Int,
): Map<String, cn.spw.kugou.lite.sidecar.DiscoverConfig.GridPlacement> {
    val cur = placements[id] ?: return placements
    val w = newW.coerceIn(1, gridCols)
    val h = newH.coerceAtLeast(1)
    val col = cur.col.coerceIn(0, (gridCols - w).coerceAtLeast(0))
    val updated = placements.toMutableMap()
    updated[id] = cur.copy(col = col, w = w, h = h)
    return bentoResolveMove(updated, id, col, cur.row, gridCols)
}
