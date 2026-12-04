package cn.spw.kugou.lite.sidecar

/**
 * 收藏/歌单列表翻页判定（纯函数，无网络无状态）。
 *
 * 为什么需要它：酷狗「我喜欢」接口默认一页最多 500 首。旧实现只拉了第一页就
 * 当全量用，收藏超过 500 首后会出现两个线上问题：
 *  1. 红心误判——第 501 首之后不在缓存里，界面显示「未收藏」；
 *  2. 取消收藏失败——找不到目标曲目的 fileId，删除请求根本发不出去。
 * 把「还要不要继续拉」抽成纯函数后，边界（总量未知 / 空批 / 上限保护 / 非法入参）
 * 都能脱离网络单测，避免以后又退回「只拉一页」。
 *
 * ## 判定时必须用 SongPage.rawCount，不能用 songs.size
 *
 * 歌单里被版权屏蔽的曲目会以占位项返回，解析后会被过滤掉。若用解析后的
 * 条数判断「这页是不是满的」，一次屏蔽就能把「还有下一页」误判成「已到底」，
 * 结果第 501 首之后的歌照样漏掉 —— 症状和没改之前一模一样。
 *
 * ## total 的语义
 *
 * 服务端给的 total 只在 >0 时可信；0 或负数一律当作「未知」，不能当成
 * 「0 首」而提前停（否则整张收藏夹会被判成空的）。
 */

/** 收藏/歌单翻页的统一参数：一处定义，三处调用点共用。 */
object FavoritePaging {
    /** 单页请求条数。500 是上游 gid 接口的实测上限，再大也不会多返回。 */
    const val PAGE_SIZE = 500

    /** 翻页次数上限：20 页 × 500 = 10000 首，足够覆盖真实收藏夹，又能防分页异常死循环。 */
    const val MAX_PAGES = 20

    /** 累计条数上限，与 [MAX_PAGES] 互为兜底（某些接口可能单页返回超过 pageSize）。 */
    const val MAX_ITEMS = 10_000

    /**
     * 该不该继续拉下一页（面向调用点的封装）。
     *
     * 与顶层 [favoriteShouldFetchNext] 的关系：这里只做「上限闸 + total 归一化」，
     * 真正的续拉判定仍然委托给它 —— 单测覆盖的是同一份逻辑，不会出现两套规则。
     *
     * @param loadedCount 已累计的**原始**条数（含被屏蔽的占位项）
     * @param total 服务端声明的总数；<=0 视为未知
     * @param lastBatchCount 最近一页的**原始**条数（空批 → 停）
     * @param pagesFetched 已经拉过的页数
     */
    fun favoritePageIndexes(
        loadedCount: Int,
        pageSize: Int,
        total: Int,
        lastBatchCount: Int,
        pagesFetched: Int,
    ): Boolean {
        // 三闸：页数上限、条数上限、以及底层判定。任何一闸说停就停。
        if (pagesFetched >= MAX_PAGES) return false
        if (loadedCount >= MAX_ITEMS) return false
        return favoriteShouldFetchNext(
            loaded = loadedCount,
            pageSize = pageSize,
            // total<=0 是「未知」而不是「0 首」—— 当成 0 会让收藏夹直接判定为空。
            total = total.takeIf { it > 0 },
            lastBatchSize = lastBatchCount,
            maxPages = MAX_PAGES,
        )
    }
}

/**
 * 还要不要继续拉下一页。
 *
 * @param loaded 已经累积到的条目数（原始条数）
 * @param pageSize 每页条数
 * @param total 接口返回的总量；null 表示服务端没给
 * @param lastBatchSize 最近一批实际拿到的条数（默认等于 pageSize，即假定满页）
 * @param maxPages 翻页次数上限，防止服务端分页异常时死循环
 */
fun favoriteShouldFetchNext(
    loaded: Int,
    pageSize: Int,
    total: Int? = null,
    lastBatchSize: Int = pageSize,
    maxPages: Int = 20,
): Boolean {
    // 非法入参一律停：宁可少拉也不要把坏数据写进缓存（R22 不崩）
    if (pageSize <= 0 || loaded < 0) return false
    // 空批说明服务端已经没有更多数据了，即使 loaded 看起来还是满页
    if (lastBatchSize <= 0) return false
    // 服务端给了总量：拉满即停
    if (total != null && loaded >= total) return false
    // 上限保护：换算成「页数」比较，避免 pageSize*maxPages 溢出后再被负数绕过
    val safeMaxPages = if (maxPages <= 0) 1 else maxPages
    val loadedPages = loaded / pageSize
    if (loadedPages >= safeMaxPages) return false
    // 首批就凑不满一页：服务端已经到底了（不足一页不可能还有下一页）。
    // 注意 lastBatchSize 默认等于 pageSize，光看它会把「37 首的收藏夹」误判成还有下一页，
    // 所以这里以实际累计到的 loaded 为准。总量明确偏大时不套用这条启发式。
    if (loaded < pageSize && (total == null || total <= pageSize)) return false
    // 满页说明后面可能还有；总量未满也继续
    return lastBatchSize >= pageSize || total == null || loaded < total
}

/**
 * 合并多页收藏 key（hash 或 albumAudioId）。
 *
 * 为什么要去重：翻页过程中服务端可能因为并发改动让同一首歌出现在相邻两页，
 * 用 Set 合并既去重也保证红心判定是 O(1)；空字符串会污染判定，直接跳过。
 */
fun mergeFavoriteKeys(batches: List<Set<String>>): Set<String> {
    if (batches.isEmpty()) return emptySet()
    val out = LinkedHashSet<String>()
    for (batch in batches) {
        for (key in batch) {
            if (key.isNotEmpty()) out.add(key)
        }
    }
    return out
}
