package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.ExploreApi.HistoryEntry

/**
 * 播放历史「bp 游标翻页」的纯逻辑（HistoryPagingTest 钉住）。
 *
 * 为什么单独抽出来：翻页状态机（合并去重 / 该不该拉 / footer 是否进视口）全是
 * 可枚举的分支，放在 Composable 里只能靠真机滚到底验证；抽成纯函数后
 * 「游标不前进即停」「失败不清数据」这些规则可以逐条用用例锁住。
 */

/** footer 几何判定的提前量（px）：与 SearchPage / DiscoverAutoload 同一数值（≈ 末尾三行）。 */
internal const val HISTORY_FOOTER_SLACK_PX = 200f

/**
 * 自动翻页的页数上限。
 *
 * 为什么要有：触底自动翻页是无人值守的循环，只靠「没有游标」收尾不够 ——
 * 服务端若每页都回一个新游标却一直吐重复数据（或每次只回一条），去重后列表
 * 不再增长，但请求会无限发下去。按「已成功加载的页数」封顶，最坏 20 次请求后
 * 必然停下；正常账号一页几十条，20 页早已覆盖一次浏览会话能看到的最远处。
 * 与 QueueExtend.ALL_AT_ONCE_MAX_PAGES 同一数量级。
 */
internal const val HISTORY_MAX_PAGES = 20

/**
 * 去重键 = 歌曲身份 + 播放时刻。
 *
 * 身份段直接复用 [discoverSongKey]（同包 internal：hash 优先，为空退回 album_audio_id，
 * 与刷歌推荐 / 私人 FM 的去重同一口径）。两个 id 都缺（极少见）时它回 null，这里退回
 * 「歌名|歌手」，保证两条不同的脏记录不会因为都缺 id 而被误并成一条。
 * 再加 `ot`：同一首歌听两次是两条记录。
 */
internal fun historyEntryKey(entry: HistoryEntry): String =
    (discoverSongKey(entry.song) ?: entry.song.title + "|" + entry.song.singer) + "@" + entry.ot

/**
 * 把下一页合并进已有条目：按 [historyEntryKey] 去重后**整体**按 `ot` 降序。
 *
 * - 翻页边界的服务端窗口可能重叠（上一页末尾与下一页开头是同一批记录），重复的只留一份；
 * - 整体重排而不是直接追加：服务端不保证时间序，第 2 页可能夹带比第 1 页末尾更新的记录；
 *   `sortedByDescending` 是稳定排序，同 `ot` 条目的既有相对顺序不变。
 *
 * 纯函数：不改写入参，返回新列表。
 */
internal fun mergeHistoryEntries(existing: List<HistoryEntry>, incoming: List<HistoryEntry>): List<HistoryEntry> {
    val seen = HashSet<String>((existing.size + incoming.size) * 2)
    val out = ArrayList<HistoryEntry>(existing.size + incoming.size)
    for (e in existing) if (seen.add(historyEntryKey(e))) out.add(e)
    for (e in incoming) if (seen.add(historyEntryKey(e))) out.add(e)
    return out.sortedByDescending { it.ot }
}

/**
 * 该不该发下一页请求。以下任一命中即停（返回 false）：
 *
 * - `nextBp` 为空：没有下一页（到底）；
 * - `loading`：上一次还在飞，不重复发；
 * - `failed`：上一次失败，等用户点「点击重试」清掉标记后再发（不自动重试，
 *   否则滚动事件会连环打失败请求）；
 * - `nextBp == requestedBp`：**游标不前进** —— 服务端回的下一页游标与刚才请求用的
 *   游标相同，再拉还是同一页，会死循环；
 * - `lastPageAddedNothing`：**整页重复** —— 上一页回来合并后没有新增。游标 A→B→A
 *   震荡、回显游标的变体每次都满足 `nextBp != requestedBp`，只比较上一个游标拦不住，
 *   没有新增还继续翻就是在原地打转、照样会打到页数上限。停的只是**自动翻页**：
 *   用户重进页面会从首页重新拉。
 * - `pagesLoaded` 达到 [HISTORY_MAX_PAGES]：无人值守循环的封顶（见常量说明）。
 *
 * @param requestedBp 产出当前 `nextBp` 的那次请求所用的游标；首页不带 bp，所以是 null
 * @param lastPageAddedNothing 最近一次成功的翻页合并后是否 0 新增；首页回填后为 false
 */
internal fun historyShouldLoadMore(
    nextBp: String?,
    loading: Boolean,
    failed: Boolean,
    requestedBp: String?,
    pagesLoaded: Int,
    lastPageAddedNothing: Boolean = false,
    maxPages: Int = HISTORY_MAX_PAGES,
): Boolean {
    if (nextBp.isNullOrBlank()) return false
    if (loading || failed) return false
    if (nextBp == requestedBp) return false
    if (lastPageAddedNothing) return false
    if (pagesLoaded >= maxPages) return false
    return true
}

/**
 * footer 几何判定：footer 顶部进入视口（含提前量）即认为「接近末尾」。
 *
 * [footerY] 是 footer 顶部在根坐标系里的 y（onGloballyPositioned 的 positionInRoot），
 * [rootHeightPx] 是视口高度。与 searchFooterReached / discoverFooterReached 同款：
 * 本页面是整页滚动（插件拿不到 ScrollState），只能靠 footer 位置做几何判定。
 * 视口高度非法（0 / 负，宿主布局异常）时不触发；未布局时的初值 +∞ 自然不满足。
 */
internal fun historyFooterReached(
    footerY: Float,
    rootHeightPx: Int,
    slackPx: Float = HISTORY_FOOTER_SLACK_PX,
): Boolean {
    if (rootHeightPx <= 0) return false
    return footerY < rootHeightPx + slackPx
}
