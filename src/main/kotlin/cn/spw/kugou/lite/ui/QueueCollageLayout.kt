package cn.spw.kugou.lite.ui

/**
 * 队列拼贴墙 V3 的模板布局几何（无 Compose 依赖，纯函数可 TDD）。
 *
 * 设计移植自 SPW-CollageWall（github.com/Inefy-03/SPW-CollageWall，agent-34 逐行分析）：
 * 一个「块」是 12×8=96 格的晶格，恰好放 12 张混合尺寸的卡、精确铺满无缝无洞。
 * 块间按索引轮换 4 个模板 + 哈希镜像，相邻块必不同款。均匀网格没有这种
 * 大卡/横条/竖条的比例对比，这正是「拼贴感」的来源。
 *
 * 关键性质：布局只依赖**队列下标**（block=i/12, slot=i%12），与当前曲无关
 * → 跳播/切歌零重排，只有高亮移动，墙不闪变。
 */
data class QueueGridRect(val x: Int, val y: Int, val cols: Int, val rows: Int)

internal object QueueCollageLayout {
    const val BLOCK_COLS = 12
    const val BLOCK_ROWS = 8
    const val SLOTS_PER_BLOCK = 12

    fun blockCount(trackCount: Int): Int =
        if (trackCount <= 0) 0 else (trackCount + SLOTS_PER_BLOCK - 1) / SLOTS_PER_BLOCK

    /**
     * 第 [blockIndex] 块的 12 个矩形（含镜像）。
     *
     * 模板按块序号轮换（floorMod），镜像来自整数哈希（0x9E3779B1 乘子 +
     * 两次 xor-shift）——线性取模会产生可见周期，哈希打散。
     */
    fun layout(blockIndex: Int): List<QueueGridRect> {
        require(blockIndex >= 0)
        val variants = Templates.size
        val variant = Math.floorMod(blockIndex, variants)
        val reflection = Math.floorMod(mix(blockIndex), 4)
        return Templates[variant].map { rect ->
            QueueGridRect(
                x = if (reflection and 1 != 0) BLOCK_COLS - rect.x - rect.cols else rect.x,
                y = if (reflection and 2 != 0) BLOCK_ROWS - rect.y - rect.rows else rect.y,
                cols = rect.cols,
                rows = rect.rows,
            )
        }
    }

    private fun mix(value: Int): Int {
        var hash = value * -0x61c88647 // 0x9E3779B1
        hash = hash xor (hash ushr 15)
        hash *= 0x2C1B3C6D
        hash = hash xor (hash ushr 12)
        return hash
    }

    /**
     * 4 个基础模板：每个 12 个矩形，面积和恒等于 12×8=96（精确覆盖）。
     * 原样移植自 SPW-CollageWall 的 CollageTemplates.kt:19-24 —— 逐格验算过的
     * 数据，勿手改。
     */
    private val Templates: List<List<QueueGridRect>> = listOf(
        listOf(QueueGridRect(0, 0, 3, 2), QueueGridRect(3, 0, 6, 4), QueueGridRect(9, 0, 3, 2), QueueGridRect(0, 2, 3, 2), QueueGridRect(9, 2, 3, 4), QueueGridRect(0, 4, 4, 4), QueueGridRect(4, 4, 2, 2), QueueGridRect(6, 4, 3, 2), QueueGridRect(4, 6, 2, 2), QueueGridRect(6, 6, 2, 2), QueueGridRect(8, 6, 2, 2), QueueGridRect(10, 6, 2, 2)),
        listOf(QueueGridRect(0, 0, 2, 3), QueueGridRect(2, 0, 2, 3), QueueGridRect(4, 0, 2, 3), QueueGridRect(6, 0, 6, 4), QueueGridRect(0, 3, 6, 2), QueueGridRect(6, 4, 2, 4), QueueGridRect(8, 4, 2, 4), QueueGridRect(10, 4, 2, 2), QueueGridRect(0, 5, 2, 3), QueueGridRect(2, 5, 2, 3), QueueGridRect(4, 5, 2, 3), QueueGridRect(10, 6, 2, 2)),
        listOf(QueueGridRect(0, 0, 6, 4), QueueGridRect(6, 0, 6, 3), QueueGridRect(6, 3, 4, 3), QueueGridRect(10, 3, 2, 2), QueueGridRect(0, 4, 4, 2), QueueGridRect(4, 4, 2, 2), QueueGridRect(10, 5, 2, 3), QueueGridRect(0, 6, 2, 2), QueueGridRect(2, 6, 2, 2), QueueGridRect(4, 6, 2, 2), QueueGridRect(6, 6, 2, 2), QueueGridRect(8, 6, 2, 2)),
        listOf(QueueGridRect(0, 0, 2, 2), QueueGridRect(2, 0, 2, 2), QueueGridRect(4, 0, 4, 3), QueueGridRect(8, 0, 2, 4), QueueGridRect(10, 0, 2, 4), QueueGridRect(0, 2, 2, 3), QueueGridRect(2, 2, 2, 2), QueueGridRect(4, 3, 4, 3), QueueGridRect(2, 4, 2, 2), QueueGridRect(8, 4, 4, 4), QueueGridRect(0, 5, 2, 3), QueueGridRect(2, 6, 6, 2)),
    )
}
