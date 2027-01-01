package cn.spw.kugou.lite.sidecar

/**
 * 「我的歌单」翻页的纯逻辑（无网络无状态），与 [FavoritePaging] 同一套思路。
 *
 * 为什么需要它：`/user/playlist` 一页只返回 30 条（边车默认 pagesize），旧实现只拉
 * 第一页，歌单超过 30 个的用户看不到第 31 个之后的。把「解析 / 还要不要拉 / 怎么合并」
 * 抽成纯函数后，这些边界（空批、声明总数、上限保护、跨页重复）都能脱离网络单测，
 * 以后不会又退回「只拉一页」。
 *
 * 网络部分只有 [KugouApi.userPlaylistPage] 一处，其余全在本文件。
 */

/**
 * 期望页大小：边车 `handle_playlist` 的 pagesize 默认值。
 *
 * Kotlin 刻意不传 pagesize（与首页口径一致），所以这就是实际页大小；
 * 边车默认值若改了，这里要同步 —— 判定里的「满页 / 不满一页」都以它为准。
 */
internal const val USER_PLAYLIST_PAGE_SIZE = 30

/**
 * 「我的歌单」的单页结果。
 *
 * @property items 本页解析出的歌单（已按「我喜欢 → 自建 → 收藏」排好序）
 * @property rawCount 本页**原始**条数（`data.info[]` 的长度，含解析失败的条目）
 * @property declaredTotal 响应声明的总数；0 = 未知
 * @property failed 请求失败（`get` 返回 null）。**失败不是空页**：空页是服务端明确
 *   说「没有了」，失败是「不知道」，调用方必须区别对待（上一批 isFavorite 就栽在
 *   把失败当空批，红心被集体熄灭）。
 */
internal class UserPlaylistPage(
    val items: List<Playlist>,
    val rawCount: Int,
    val declaredTotal: Int,
    val failed: Boolean,
)

/**
 * 解析 `/user/playlist` 的一页响应并排序。
 *
 * 从 `KugouApi.userPlaylists` 原样抽出（字段探测优先级、系统歌单判定、排序都没动），
 * 只是为了能脱离网络单测。字段名说明见 `KugouApi.userPlaylists` 的注释。
 *
 * @return 按「我喜欢置顶 → 自建 → 收藏」排好序的歌单；结构不符时为空列表
 */
internal fun parseUserPlaylists(root: Any?): List<Playlist> {
    val info = JsonLite.dig(root, "data", "info")
    val list = JsonLite.asArray(info).orEmpty().mapNotNull { item ->
        val obj = JsonLite.asObject(item) ?: return@mapNotNull null
        // ⚠️ 收藏歌单有两个 gid，别无条件取 global_collection_id（用户反馈 #1）。
        //
        // - `global_collection_id`：自己收藏副本的 gid，下架曲目不会进副本
        //   （实测「好听的沉浸式日文歌」副本只有 16 首，列表声明 18 首）
        // - `list_create_gid`：原作者歌单的 gid，曲目完整（同例 18 首）
        //
        // MoeKoe / 官方酷狗 Lite 能拿全，就是因为收藏歌单优先用后者。
        // 自建歌单两者相同，用 global_collection_id 即可。
        val globalGid = KugouApi.firstString(obj, "global_collection_id", "specialid", "listid", "listId")
            ?: return@mapNotNull null
        val listCreateGid = KugouApi.firstString(obj, "list_create_gid").orEmpty()
        val listId = KugouApi.firstString(obj, "listid", "listId").orEmpty()
        val type = KugouApi.firstInt(obj, "type")
        val id = pickPlaylistGid(type, globalGid, listCreateGid)
        // 封面：`pic` 是主字段（含 {size} 占位）。
        // 「我喜欢」这类系统歌单没有 pic，退回创建者头像。
        val cover = KugouApi.firstString(obj, "pic", "img", "cover")
            ?: KugouApi.firstString(obj, "create_user_pic")
        Playlist(
            id = id,
            name = KugouApi.firstString(obj, "specialname", "name", "listname") ?: "未命名歌单",
            coverUrl = cover,
            // 曲目数：count / m_count 是本接口的字段；songcount 是旧版字段，留着兜底
            songCount = KugouApi.firstInt(obj, "count", "m_count", "songcount", "song_count"),
            playCount = KugouApi.firstLong(obj, "playcount", "play_count"),
            description = KugouApi.firstString(obj, "intro", "description"),
            listId = listId,
            type = type,
            listCreateGid = listCreateGid,
            source = KugouApi.firstInt(obj, "source"),
            listCreateListId = KugouApi.firstString(obj, "list_create_listid").orEmpty(),
            // 「我喜欢」= 固定 listid=2 的自建歌单（按 id 判断，不按名字：
            // 用户可能给歌单改名，但 listid 不会变）
            isFavorites = listId == KugouApi.MY_FAVORITES_LIST_ID && type == 0,
        )
    }
    return sortUserPlaylists(list)
}

/**
 * 「我喜欢置顶，然后自建，最后收藏的；同组内保持原顺序」。
 *
 * 单独抽出来是因为翻页后要对**合并结果**再排一次：每页各自排好后直接拼接，会出现
 * 「第 1 页的收藏」排在「第 2 页的自建」前面。排序是稳定的，同组内的相对顺序仍是
 * 服务端给的顺序（第 1 页在前、第 2 页在后）。
 */
internal fun sortUserPlaylists(list: List<Playlist>): List<Playlist> =
    list.sortedWith(
        compareByDescending<Playlist> { it.isFavorites }
            .thenBy { if (it.isOwn) 0 else 1 },
    )

/**
 * 响应里声明的歌单总数；拿不准返回 0（= 未知）。
 *
 * ## 口径（不臆造键名）
 *
 * 上游 MD3 的 `getAllUserPlaylists` 拉的就是同一个 `/user/playlist`，它用
 * `loadFavoritePages` 判终止，后者在 `favorite_list_paging.dart` 里依次读
 * `data.total` → `data.total_num` → 根级 `total`；本仓 [KugouApi] 的搜索 / 专辑 /
 * 我喜欢也都读 `data.total`。这里只认这三个键，其它键（比如 `count`）不读。
 *
 * 只有 > 0 才可信：0 / 负数 / 非数字 / 缺失一律当「未知」，交给
 * [userPlaylistsShouldFetchNext] 按页判定 —— 当成 0 会把整张列表判成空的。
 */
internal fun userPlaylistTotal(root: Any?): Int {
    val data = JsonLite.asObject(JsonLite.dig(root, "data")).orEmpty()
    return firstPlaylistPositiveInt(data, "total", "total_num")
        ?: firstPlaylistPositiveInt(JsonLite.asObject(root).orEmpty(), "total")
        ?: 0
}

/**
 * 还要不要拉下一页「我的歌单」。
 *
 * ## 为什么直接委托 [FavoritePaging.favoritePageIndexes]
 *
 * 续拉规则和「我喜欢」翻页是同一套（空批即停、总量到位即停、首批不满一页即停、
 * 上限保护），自己再写一份就会出现两套规则，以后修了一处漏一处。这里只补一条
 * 它没管的非法入参（`pagesFetched < 0`），其余原样委托。
 *
 * ## 三闸上限为什么沿用 20 页 / 10000 条
 *
 * - 页数上限 20：20 页 × 30 条 = 600 个歌单，足够覆盖真实账号，同时把最坏情况
 *   （上游忽略 page 参数、一直回满页）限制在 20 次请求内，不会无限请求。
 * - 条数上限 10000：与 [FavoritePaging.MAX_ITEMS] 同值的兜底，防某些接口单页
 *   返回超过 pageSize。30 条/页时它永远先被页数上限挡住，留着只为口径统一。
 *
 * @param loadedCount 已累计的**原始**条数（含解析失败的条目）。不能用解析后的条数：
 *   一页里有坏条目时会被误判成「不满一页」而提前停。
 * @param pageSize 期望页大小（[USER_PLAYLIST_PAGE_SIZE]）
 * @param declaredTotal 响应声明的总数；<= 0 视为未知
 * @param lastBatchCount 最近一页的原始条数（<= 0 → 停）
 * @param pagesFetched 已经拉过的页数
 */
internal fun userPlaylistsShouldFetchNext(
    loadedCount: Int,
    pageSize: Int,
    declaredTotal: Int,
    lastBatchCount: Int,
    pagesFetched: Int,
): Boolean {
    // 非法入参一律停：宁可少拉也不要把坏数据带进后续判定（R22 不崩）
    if (pagesFetched < 0) return false
    return FavoritePaging.favoritePageIndexes(
        loadedCount = loadedCount,
        pageSize = pageSize,
        total = declaredTotal,
        lastBatchCount = lastBatchCount,
        pagesFetched = pagesFetched,
    )
}

/**
 * 「页数上限」是不是这次停下来的原因 —— 只有是，才值得报「可能仍有未加载的歌单」。
 *
 * 三个条件缺一不可（2026-12-05，交叉复查 B-2；旧条件是「拉满 20 页且最后一页有数据」，
 * 正好 20 页拉完、甚至第 20 页失败也会误报）：
 * - 拉满了上限：**成功的**页数到了 [FavoritePaging.MAX_PAGES]。最后一页失败不算成功页，
 *   否则会和「加载失败」告警重复；
 * - 最后一页仍是满页：不满页说明服务端已经给完；
 * - 声明总数没到位：总数未知，或累计原始条数还小于声明总数。
 *
 * @param lastPageStalled 最后一页「有原始条目但没带来新歌单」而提前停了。此时停下的原因是
 *   上游重复回包而不是上限，不报触顶（避免和无新增告警同时误报）
 */
internal fun userPlaylistStoppedByCap(
    pagesFetched: Int,
    lastPageRawCount: Int,
    loaded: Int,
    declaredTotal: Int,
    lastPageStalled: Boolean,
): Boolean =
    !lastPageStalled &&
        pagesFetched >= FavoritePaging.MAX_PAGES &&
        lastPageRawCount >= USER_PLAYLIST_PAGE_SIZE &&
        (declaredTotal <= 0 || loaded < declaredTotal)

/**
 * 合并两批歌单：按稳定身份去重，保持顺序，只向尾部增长。
 *
 * 为什么要去重：翻页途中用户在别的设备新建/收藏了歌单，同一条会出现在相邻两页；
 * 不去重的话列表里会有重复项。身份是 `type` + [Playlist.listId]（listid 为空时退回
 * [Playlist.id]），见 [playlistIdentity]；两者都为空说明没有稳定身份，不并入（并入只会
 * 堆积无法区分的重复项，做法同 [mergeFavoriteKeys] 跳过空串）。
 *
 * @return 新列表：[existing] 的顺序原样保留，[incoming] 里首次出现的条目追加到尾部
 */
internal fun mergeUserPlaylists(existing: List<Playlist>, incoming: List<Playlist>): List<Playlist> {
    val out = ArrayList<Playlist>(existing.size + incoming.size)
    val seen = HashSet<String>(existing.size + incoming.size)
    for (p in existing) {
        val key = playlistIdentity(p)
        if (key.isNotEmpty() && seen.add(key)) out += p
    }
    for (p in incoming) {
        val key = playlistIdentity(p)
        if (key.isNotEmpty() && seen.add(key)) out += p
    }
    return out
}

/**
 * 歌单的稳定身份：`type` + listid，listid 为空时退回 gid；都为空返回空串（合并时跳过）。
 *
 * 为什么带 type 且以 listid 为主（2026-12-05，交叉复查 B-3）：收藏歌单的 [Playlist.id] 是
 * 原作者的 gid，账号里「自建歌单 P」与「收藏来的 P 副本」会共用同一个 id，只按 id 去重会把
 * 两条并成一条；若留下的是副本，长按弹层（只列自建）就会少一个歌单。listid 是条目在用户
 * 列表里的唯一 id，上游 MD3 的身份也带 type。
 */
private fun playlistIdentity(p: Playlist): String {
    val id = p.listId.ifBlank { p.id }
    return if (id.isEmpty()) "" else "${p.type}:$id"
}

/** 按顺序取第一个正整数；0 / 负数 / 非数字一律跳过。本文件专有（KugouApi 的 firstPositiveIntOrZeroSkips 是 private 的）。 */
private fun firstPlaylistPositiveInt(obj: Map<String, Any?>, vararg keys: String): Int? =
    keys.firstNotNullOfOrNull { k -> JsonLite.asInt(obj[k]).takeIf { it > 0 } }
