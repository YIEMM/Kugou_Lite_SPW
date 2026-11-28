package cn.spw.kugou.lite.host

import kotlin.math.max

// =====================================================================================
// 预载窗口算法（G10 修订版：双向跟随窗口 + 前向不足回退）。
//
// 需求（用户原话）：「跟随当前正在播放的歌曲，获取播放列表中当前播放的前 7 首
// + 后 7 首（如果前面的歌曲数量不足或已有缓存时，只获取后面的 15 首）」。
//
// 纯函数无状态：时间/线程/网络全部由调用方管理，本对象只算「该载哪些下标」。
// 返回顺序即预载顺序：先向后（升序，更可能被播到），再向前（从近到远）；
// 回退时按用户原话「只获取后面的 15 首」——前向候选整体放弃。
// =====================================================================================
object PreloadPolicy {

    /** 向前预载数（用户原话固定 7）；UI 副标题引用。 */
    const val FORWARD_FIXED = 7

    /** 前向不足回退时的向后扩展上限（用户原话固定 15）。 */
    const val FALLBACK_FIXED = 15

    /**
     * 计算预载窗口。
     *
     * @param current 当前播放下标（0-based）
     * @param length 队列长度
     * @param backward 向后预载数（用户可配 0..20，默认 7）
     * @param forward 向前预载数（固定 7）
     * @param fallbackBackward 前向不足时的向后扩展上限（固定 15）
     * @param isCached 下标 → 是否已缓存/不可播（跳过、不占窗口位、
     *   其数量参与前向不足判定）
     * @return 应预载的下标序列（不含当前曲目；先向后升序、再向前从近到远；
     *   回退时仅向后）
     */
    fun windowIndices(
        current: Int,
        length: Int,
        backward: Int,
        forward: Int,
        fallbackBackward: Int,
        isCached: (Int) -> Boolean,
    ): List<Int> {
        if (length <= 0 || current !in 0 until length) return emptyList()
        if (backward <= 0) return emptyList()

        // 前向「可载」数量不足（结构性不足或已缓存）→ 按用户原话只向后扩到
        // fallbackBackward，放弃前向（避免低概率回跳占用下载带宽）。
        val fwdAvailable = (0 until current).count { !isCached(it) }
        val fallback = fwdAvailable < forward
        val effBackward = if (fallback) fallbackBackward else backward

        // 向后：从 current+1 起取 effBackward 个未缓存的（越界截断，已缓存跳过不占位）
        val backIdx = mutableListOf<Int>()
        var i = current + 1
        while (i < length && backIdx.size < effBackward) {
            if (!isCached(i)) backIdx.add(i)
            i++
        }
        if (fallback) return backIdx

        // 向前：从近到远（回跳概率随距离衰减）
        val fwd = (current - 1 downTo max(0, current - forward)).filter { !isCached(it) }
        return backIdx + fwd
    }
}
