package cn.spw.kugou.lite.ui

/**
 * 歌手页「一次拉全」的纯逻辑（P1 歌手页拉全）。
 *
 * ## 为什么需要
 *
 * 早期 [`ArtistPage`] 只调一次 `KugouApi.artistSongs(artistId)` /
 * `ExploreApi.artistAlbums(artistId)`，两个接口默认 `pageSize = 30`，
 * 于是界面**永远只显示 30 首歌 / 30 张专辑**，第 31 首之后对用户不可见，
 * 也没有任何「还有更多」的提示 —— 用户以为歌手就这么点作品。
 *
 * 现在改成「先出第一页 → 后台循环追加后续页」，判定条件全部收在这里做纯函数，
 * UI 只消费结果，便于单测（与 [`QueueExtend`] 的分页判据同一思路）。
 *
 * ## 与 [`hasMorePages`] 的区别
 *
 * [`hasMorePages`] 只按「已加载条数 vs 服务端总数」判断，要求调用方自己
 * 处理「总数未知」。歌手页多一个未知总数场景（`/artist/audios` 早期实现
 * 拿不到 total），并且需要「本页是否拉满」作为保守判据；同时还要防
 * 「服务端少回 1 条但确实还有下一页」之外的另一种坑 —— **空批死循环**。
 * 所以单独开一个函数，而不是硬套 [`hasMorePages`]。
 */

/**
 * 歌手「热门歌曲」一次拉全时每页请求的条数。
 *
 * 与 [`KugouApi.artistSongs`] 的默认值保持一致（30）：改大页大小并不能
 * 保证服务端就给那么多（酷狗对 pagesize 有内部上限），反而让「本页是否拉满」
 * 这个未知总数判据更容易误判成已到底。
 */
internal const val ARTIST_SONGS_PAGE_SIZE = 30

/**
 * 歌手「专辑」一次拉全时每页请求的条数。
 *
 * 与 [`ExploreApi.artistAlbums`] 的默认值保持一致（30）。专辑有服务端
 * 声明的 total（在响应顶层），所以这里不依赖「是否拉满」判据。
 */
internal const val ARTIST_ALBUMS_PAGE_SIZE = 30

/**
 * 歌手页最多翻多少页（歌曲与专辑共用）。
 *
 * ## 为什么要有上限
 *
 * 头部榜单级歌手（周杰伦、林俊杰等）单曲动辄 1000+ 首，专辑也有 100+ 张。
 * 「一次拉全」会变成几十次串行请求：
 *
 * - 每个请求 100–300 ms，30 页 = 3–9 秒，期间界面一直转圈
 * - 连续高频请求会触发酷狗频控（详情页已有实测教训：连发 20+ 次后全部
 *   返回 status=3），一旦被限流，**已经拿到的部分也会显示成加载失败**
 * - 几百行表格一次性布局，滚动明显掉帧
 *
 * 10 页 = 300 首 / 300 张，覆盖了绝大多数歌手的可见作品量；真超过这个量时
 * 用户点「播放全部」也只播到前 300 首，但界面仍可用、不会卡死。
 * 需要更多时可以把这个常量调大，判据函数本身不依赖具体数值。
 */
internal const val ARTIST_MAX_PAGES = 10

/**
 * 拉完一批之后，是否还要继续追加下一页。
 *
 * ## 三种判据（按优先级）
 *
 * 1. **本批为空 → 停**。服务端已经没数据了，继续请求只会拿到空批，
 *    不加这一条就会变成死循环（每轮都「还有更多」）。
 * 2. **total 已知（> 0）→ 按 total 判**：`loadedCount < total` 才继续。
 *    这是唯一能正确处理「服务端本页少回几条」的判据 —— 请求 30 条可能
 *    只回 28 条（版权屏蔽占位被过滤），用「是否拉满」判会提前收工，
 *    第 29 首之后永远拉不到（歌单页踩过同样的坑，见 [`hasMoreAfterPage`]）。
 * 3. **total 未知 → 按「本批是否拉满」判**（保守）：本批
 *    `lastBatchSize == pageSize` 说明很可能还有下一页；不满则视为到底。
 *    保守的意思是「宁可少请求一次，也不无限试探」—— 但配合判据 1，
 *    即使服务端每次都回满页，也会在拿到空批时自然停下。
 *
 * @param loadedCount 当前**已累计**加载条数（含本批）
 * @param pageSize 每页请求大小；<= 0 视为配置错误，直接停
 * @param lastBatchSize 最近一批实际拿到的条数
 * @param total 服务端声明的总数；null / <= 0 表示未知
 */
internal fun artistSongsHasMore(
    loadedCount: Int,
    pageSize: Int,
    lastBatchSize: Int,
    total: Int?,
): Boolean {
    // 配置异常：页大小非正时无从判断，直接停（防除零/死循环）
    if (pageSize <= 0) return false
    // 空批 = 服务端真的没数据了，这是唯一无条件的停止信号
    if (lastBatchSize <= 0) return false
    // 累计条数为负是脏数据，保守停
    if (loadedCount < 0) return false
    // total 已知：以它为准，能正确处理「本页少回」
    val declared = total ?: 0
    if (declared > 0) return loadedCount < declared
    // total 未知：只看本批是否拉满（保守判据）
    return lastBatchSize >= pageSize
}

/**
 * 是否还应该继续翻下一页（上限保护）。
 *
 * 与 [`artistSongsHasMore`] **分开**判：前者回答「数据层面还有没有」，
 * 这里回答「还允不允许再请求」。两者都为 true 才发起下一次请求。
 *
 * @param pageIndex 已经完成的页数（1 = 刚拉完第 1 页）
 * @param maxPages 允许的最大页数（[ARTIST_MAX_PAGES]）
 */
internal fun shouldContinueArtistPaging(pageIndex: Int, maxPages: Int): Boolean {
    if (pageIndex <= 0) return false
    if (maxPages <= 0) return false
    return pageIndex < maxPages
}

/**
 * 「正在加载剩余 N 首…」里 N 的计算。
 *
 * total 已知时给出精确剩余数；未知时返回 null，由界面退化成
 * 「正在加载更多…」—— **不要瞎猜一个数字**，猜错比不显示更让人困惑。
 *
 * @param loadedCount 已加载条数
 * @param total 服务端声明总数；null / <= 0 表示未知
 */
internal fun artistRemainingHint(loadedCount: Int, total: Int?): Int? {
    val declared = total ?: return null
    if (declared <= 0) return null
    val remain = declared - loadedCount
    return if (remain > 0) remain else null
}
