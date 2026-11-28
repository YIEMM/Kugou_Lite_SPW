package cn.spw.kugou.lite.host

/**
 * G20「未载入歌曲」弹窗收口——队列 path 补齐顺序的纯函数。
 *
 * 宿主在切歌瞬间立即按队列项 path 加载，path 未就绪即弹「未载入歌曲」。
 * 补齐顺序按「距当前下标的环距」升序（邻位优先；同距时自动连播方向即
 * 后向优先），把最可能被点到的曲目排最前，压缩弹窗窗口。总量不变，
 * 不增加频控风险。
 */
internal object QueueFillOrder {

    /**
     * 把候选下标按距 [current] 的环距升序排列（去重；当前曲自身排除）。
     * 同距时后向（current+k，自动连播方向）排在前向（current-k）之前。
     */
    fun byRingDistance(current: Int, length: Int, candidates: Collection<Int>): List<Int> {
        if (length <= 0) return emptyList()
        return candidates.asSequence()
            .filter { it != current && it in 0 until length }
            .distinct()
            .sortedWith(
                compareBy(
                    { d -> ringDistance(d, current, length) },
                    { it <= current }, // 同距：后向(false=0)排前向(true=1)
                ),
            )
            .toList()
    }

    /** 下标 [index] 到 [current] 的环距（首尾相接）。 */
    private fun ringDistance(index: Int, current: Int, length: Int): Int {
        val raw = Math.abs(index - current)
        return minOf(raw, length - raw)
    }
}
