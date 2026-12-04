package cn.spw.kugou.lite.ui

/**
 * 榜单详情「一次拉全」的分页纯逻辑（P1：TOP500 场景）。
 *
 * ## 为什么榜单不能复用搜索/歌单那套判据
 *
 * - **搜索**（[searchHasMore]）有服务端 `total`，已加载 ≥ total 即停；
 * - **歌单**（[hasMoreAfterPage]）有 `list_info.count`，且含版权屏蔽占位，
 *   要按「翻过的位置」而不是「解析出的条数」来算；
 * - **榜单**（`/rank/audio`）实测**没有可信的 total 字段** —— `data` 下只有
 *   `songlist`/`list`/`songs` 这类数组，翻页信息缺失（详见
 *   [cn.spw.kugou.lite.sidecar.KugouApi.rankSongs] 的注释）。榜单又是**有限长度**
 *   的（TOP500 就是 500 首），所以天然有一个终止上限。
 *
 * 综合起来只有两条终止条件靠得住：
 *
 * 1. **不满页**：服务端 `page=N` 只回 37 条（< pagesize 50）说明这是最后一页；
 * 2. **到达上限**：已经攒够 [RANK_TOP_CAP]（或列表页声明的曲目数）就停。
 *
 * ## 为什么抽成纯函数
 *
 * 这些边界（空批、cap 为 0、服务端多回、记账为负）以前只能散落在 UI 的
 * if 判断里，改一处漏一处。抽出来之后 [RankPagingTest] 能把每条规则钉死，
 * UI 只负责「按结果继续拉 / 停」。
 */

/**
 * 榜单最多拉多少首 —— **TOP500 场景的上限常量**。
 *
 * ## 为什么是 500
 *
 * 酷狗榜单里最长的一类是「TOP500」（`songcount` 报 500），它就是这个页面上
 * 能出现的最大规模。再大的榜单实际也不存在，所以 500 是这套 UI 必须覆盖的上限，
 * 也是「拉全」这件事的天然终止条件：攒够 500 首就没有继续请求的意义。
 *
 * 注意它只是**上限**而不是目标：多数榜单（如 TOP100）在 100 首时就会因为
 * 「不满页」先停，不会白拉 8 页空数据。
 */
internal const val RANK_TOP_CAP = 500

/**
 * 榜单每页请求条数。
 *
 * 与 [cn.spw.kugou.lite.sidecar.KugouApi.rankSongs] 的默认值保持一致（50）。
 * 刻意不放大：榜单接口对 pagesize 的处理没有实测过的安全区间，
 * 沿用既有默认值可以保证行为不回归。
 */
internal const val RANK_PAGE_SIZE = 50

/**
 * 拉完一批之后，是否还要继续拉下一批。
 *
 * @param loadedCount 已累计加载的条数（去重后）
 * @param pageSize 每页请求条数（[RANK_PAGE_SIZE]）
 * @param lastBatchSize 刚拿到的这一批**原始**条数（不含去重，含屏蔽占位）
 * @param cap 上限（[RANK_TOP_CAP] 或 [rankSongsCap] 的返回值）
 * @return true = 继续拉；false = 停（保留已加载部分）
 */
internal fun rankSongsHasMore(
    loadedCount: Int,
    pageSize: Int,
    lastBatchSize: Int,
    cap: Int,
    serverTotal: Int = 0,
): Boolean {
    // 异常入参一律停：宁可少拉，也不要发不可控的请求。
    // 记账出错（负的 loaded / batch）时继续拉会变成死循环。
    if (loadedCount < 0 || lastBatchSize < 0) return false
    if (pageSize <= 0) return false
    // cap <= 0 表示「这个榜单不该有数据」（或调用方明确要求不拉），直接停。
    if (cap <= 0) return false
    // 空批是唯一的「铁证到底」信号：服务端这页一条都没有，再拉也是空。
    if (lastBatchSize == 0) return false
    // 已经攒够上限（或服务端窗口重叠导致冲过上限）：停。
    if (loadedCount >= cap) return false
    // 服务端给了可信总数时以它为先：已加载够数就没必要再按满页试一页。
    // （榜单实测通常没有这个字段，所以放在上限之后、满页判断之前。）
    if (serverTotal > 0) return loadedCount < serverTotal
    // 不满页 = 这是最后一页。注意用「>=」而非「==」：
    // 少数上游会按放宽后的 pagesize 回数据（> pageSize），那同样说明还有下一页。
    return lastBatchSize >= pageSize
}

/**
 * 由榜单列表页声明的曲目数推导拉取上限。
 *
 * ## 为什么不直接用 500
 *
 * 榜单列表接口（[cn.spw.kugou.lite.sidecar.KugouApi.ranks]）会返回 `songcount`。
 * TOP100 只有 100 首，若一律按 500 拉，就会在 100 首之后继续请求一堆空页 ——
 * 白白多打 8 次请求，还可能触发频控。有声明数就按声明数和 500 的较小值来。
 *
 * @param declaredCount 列表页声明的曲目数；0/负数 = 未知
 */
internal fun rankSongsCap(declaredCount: Int): Int =
    if (declaredCount in 1..RANK_TOP_CAP) declaredCount else RANK_TOP_CAP

/**
 * 头部进度文案：「已加载 N/M 首」。
 *
 * 已知上限时给百分比式的进度感，用户能判断「还在拉」而不是「就这么点」。
 *
 * @param loaded 已加载条数（负数按 0 处理，避免出现「已加载 -8/500 首」）
 * @param cap 上限
 */
internal fun rankProgressText(loaded: Int, cap: Int): String =
    "已加载 ${loaded.coerceAtLeast(0)}/${cap.coerceAtLeast(0)} 首"
