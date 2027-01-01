package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag

/**
 * 歌单广场模型（2026-11-07 实测，规格附录字段矩阵）。
 */
/** 广场歌单卡：`collectionId` 是 global_collection_id（进统一详情页的钥匙）。 */
data class SquarePlaylist(
    val name: String,
    val coverUrl: String?,
    val playCount: Long,
    val collectionId: String,
)

/** 广场标签（父分组的子标签）。 */
data class SquareTag(val tagId: String, val name: String)

/** 广场父分组（精选/语种/风格/场景/主题…），`children` 可为空。 */
data class SquareTagGroup(val tagId: String, val name: String, val children: List<SquareTag>)

/**
 * 歌单广场 API。
 *
 * - 标签：`/playlist/tags` → `data[]` 父分组（tag_id/tag_name/son[]）
 * - 歌单：`/top/playlist?module_id=2&category_id=&page=&pagesize=` →
 *   `data.special_list[]`（specialname/flexible_cover/imgurl/play_count/
 *   global_collection_id）+ `data.has_next`；**精选 = category_id=0**
 * - `/sheet/…` 是曲谱接口（实测），与歌单广场无关，勿用
 * - name 带 `<em>` 高亮标签 → [stripEm] 统一剥离
 */
object SquareApi {

    private const val TAG = "square"

    /** 分页结果：条目 + 是否还有下一页。 */
    data class SquarePage(
        val items: List<SquarePlaylist>,
        val hasNext: Boolean,
        /**
         * 请求没成功或响应结构不对，**不是「这个分类没有歌单」**（2026-12-12）。
         *
         * 早期 [parsePlaylists] 对「无响应」和「成功但为空」返回同样的空页，
         * 界面把网络失败显示成「这个分类暂时没有歌单」，也没有重试入口；
         * 「加载更多」失败时还会把 [hasNext] 一起清掉，按钮直接消失。
         */
        val failed: Boolean = false,
    )

    /** 父分组标签连同成败：[tags] 的返回值只有列表，失败时也是空的，分不清「没有标签」。 */
    data class TagsPage(val groups: List<SquareTagGroup>, val failed: Boolean)

    // ------------------------------------------------------------ 网络

    /** 父分组标签（只要列表；要区分失败请用 [tagsPage]）。 */
    fun tags(): List<SquareTagGroup> = tagsPage().groups

    /** 父分组标签连同成败：无响应或响应里没有 `data[]` 都算失败。 */
    fun tagsPage(): TagsPage = parseTagsPage(KugouApi.getRaw("/playlist/tags"))

    /** [tagsPage] 的纯解析部分（供单测）。 */
    internal fun parseTagsPage(root: Any?): TagsPage {
        if (root == null) return TagsPage(emptyList(), failed = true)
        val groups = parseTags(root)
        return TagsPage(groups, failed = JsonLite.asArray(JsonLite.dig(root, "data")) == null)
    }

    /** 广场歌单（分页）。 */
    fun playlists(moduleId: String = "2", categoryId: String, page: Int, pageSize: Int = 30): SquarePage =
        parsePlaylists(
            KugouApi.getRaw(
                "/top/playlist",
                mapOf(
                    "module_id" to moduleId,
                    "category_id" to categoryId,
                    "page" to page.toString(),
                    "pagesize" to pageSize.toString(),
                ),
            ),
        )

    // ------------------------------------------------------------ 纯解析

    internal fun parseTags(root: Any?): List<SquareTagGroup> {
        val arr = JsonLite.asArray(JsonLite.dig(root, "data")) ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = JsonLite.asObject(item) ?: return@mapNotNull null
            val tagId = JsonLite.asString(obj["tag_id"]) ?: return@mapNotNull null
            val name = stripEm(JsonLite.asString(obj["tag_name"]) ?: return@mapNotNull null)
            val children = JsonLite.asArray(obj["son"]).orEmpty().mapNotNull { son ->
                val s = JsonLite.asObject(son) ?: return@mapNotNull null
                val sid = JsonLite.asString(s["tag_id"]) ?: return@mapNotNull null
                SquareTag(tagId = sid, name = stripEm(JsonLite.asString(s["tag_name"]) ?: return@mapNotNull null))
            }
            SquareTagGroup(tagId = tagId, name = name, children = children)
        }
    }

    internal fun parsePlaylists(root: Any?): SquarePage {
        // 无响应（网络 / 边车）→ 失败；有响应却没有 data 对象（上游业务错误）同样是失败
        val data = JsonLite.asObject(JsonLite.dig(root, "data"))
            ?: return SquarePage(emptyList(), hasNext = false, failed = true)
        val items = JsonLite.asArray(data["special_list"]).orEmpty().mapNotNull { item ->
            val obj = JsonLite.asObject(item) ?: return@mapNotNull null
            val name = stripEm(JsonLite.asString(obj["specialname"]) ?: return@mapNotNull null)
            val gid = JsonLite.asString(obj["global_collection_id"]) ?: return@mapNotNull null
            SquarePlaylist(
                name = name,
                coverUrl = JsonLite.asString(obj["flexible_cover"]) ?: JsonLite.asString(obj["imgurl"]),
                playCount = JsonLite.asLong(obj["play_count"]),
                collectionId = gid,
            )
        }
        val hasNext = JsonLite.asInt(data["has_next"]) == 1
        Diag.info(TAG, "广场歌单 → ${items.size} 条（hasNext=$hasNext）")
        return SquarePage(items, hasNext)
    }

    /** 播放量文本：≥1万 显示「x.x万」，否则原数。 */
    internal fun playCountText(count: Long): String = when {
        count >= 10_000 -> {
            val w = count / 10_000.0
            // Locale.ROOT（N19）：de 环境下 "%.1f" 得 "1,5"，removeSuffix(".0") 失效，
            // 会显示成 "1,5万"；ar 下更是完全不可读。
            val v = if (w >= 100) w.toInt().toString() else String.format(java.util.Locale.ROOT, "%.1f", w).removeSuffix(".0")
            "${v}万"
        }
        else -> count.toString()
    }

    internal fun stripEm(s: String?): String =
        s?.replace("<em>", "")?.replace("</em>", "") ?: ""
}

/**
 * 歌单管理（写操作）：新建 / 删除 / 加歌 / 删歌 / 排序。
 *
 * ## 实测口径（裁决 R1/R4）
 *
 * - 新建：`/playlist/add?type=0&name=` → 成功返回 `data.info.listid` 与
 *   `global_collection_id`、`data.total_ver`（全局版本，后续 sort 用）
 * - **重命名不做**：`/playlist/update` 上游返回 30203（2026-11-07 实测），
 *   sidecar 受 AGPL 约束不可改 —— 等上游修复再接
 * - 删除：`/playlist/del?listid=&type=`（type=0/1 实测均可删自建歌单）；
 *   **读缓存延迟 3–8 秒** → [verifyGone] 轮询回读
 * - 加歌/删歌：`/playlist/tracks/add|del`（此前已真机验证）
 * - 所有写操作：未登录直接返回 false 不发请求
 *
 * ## 写操作一律绕过边车缓存（2026-12-12）
 *
 * 边车 apicache 按 `host + url` 缓存 120 秒、**不分读写**。写请求的 URL 每次都一样
 * （`/playlist/del?listid=9&type=0`），第二次起会被缓存直接回放，根本到不了上游：
 * 「加歌 → 删歌 → 再加同一首」的第三次就是空操作；新建同名歌单会拿回上一次的
 * listid。删除回读 [checkStillPresent] 更明显 —— 页面刚加载过的 `/user/playlist`
 * 就在缓存里，回读永远「还在」。所以下面每个请求都带 `noCache = true`。
 *
 * @return 各写操作 true = 上游受理成功（status=1）；**受理 ≠ 已生效**，
 *         删除类操作务必配 [verifyGone]。
 */
object PlaylistManage {

    private const val TAG = "playlist-manage"

    /** 新建歌单。@return 三元 (listid, globalCollectionId, 全局 total_ver)；失败返回 null。 */
    fun create(name: String): Triple<String, String, String>? {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return null
        }
        if (name.isBlank()) return null
        val root = KugouApi.getRaw("/playlist/add", mapOf("name" to name, "type" to "0"), noCache = true)
            ?: return null
        if (JsonLite.asInt(JsonLite.dig(root, "status")) != 1) {
            Diag.warn(TAG, "新建歌单失败：${JsonLite.asString(JsonLite.dig(root, "error_msg"))}")
            return null
        }
        val listid = JsonLite.asString(JsonLite.dig(root, "data", "info", "listid")) ?: return null
        val gid = JsonLite.asString(JsonLite.dig(root, "data", "info", "global_collection_id")) ?: ""
        val ver = JsonLite.asString(JsonLite.dig(root, "data", "total_ver")) ?: ""
        KugouApi.markUserPlaylistsDirty()
        Diag.info(TAG, "新建歌单「$name」listid=$listid gid=$gid")
        return Triple(listid, gid, ver)
    }

    /**
     * 收藏他人的公开歌单（`/playlist/detail` 补齐创建者信息后调 `/playlist/add` `type=1`）。
     *
     * @return 新收藏副本的 `listid`（可能为空串但非 null 表示受理成功）；失败返回 null。
     */
    fun collect(name: String, gid: String): String? {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return null
        }
        if (gid.isBlank()) return null
        var createUserId = "0"
        var createListId = "0"
        var createGid = gid
        var resolvedName = name
        runCatching {
            val detailRoot = KugouApi.getRaw("/playlist/detail", mapOf("ids" to gid), noCache = true)
            val info = JsonLite.asArray(JsonLite.dig(detailRoot, "data")).orEmpty().firstOrNull()
                ?: JsonLite.dig(detailRoot, "data")
            if (info != null) {
                JsonLite.asString(JsonLite.dig(info, "list_create_userid"))?.takeIf { it.isNotBlank() }?.let { createUserId = it }
                JsonLite.asString(JsonLite.dig(info, "list_create_listid"))?.takeIf { it.isNotBlank() }?.let { createListId = it }
                JsonLite.asString(JsonLite.dig(info, "list_create_gid"))?.takeIf { it.isNotBlank() }?.let { createGid = it }
                if (resolvedName.isBlank()) {
                    JsonLite.asString(JsonLite.dig(info, "name"))?.takeIf { it.isNotBlank() }?.let { resolvedName = it }
                }
            }
        }
        val params = mapOf(
            "name" to resolvedName.ifBlank { "收藏歌单" },
            "type" to "1",
            "source" to "1",
            "list_create_userid" to createUserId,
            "list_create_listid" to createListId,
            "list_create_gid" to createGid,
        )
        val root = KugouApi.getRaw("/playlist/add", params, noCache = true) ?: return null
        if (JsonLite.asInt(JsonLite.dig(root, "status")) != 1) {
            Diag.warn(TAG, "收藏歌单失败 gid=$gid：${JsonLite.asString(JsonLite.dig(root, "error_msg"))}")
            return null
        }
        val listid = JsonLite.asString(JsonLite.dig(root, "data", "info", "listid")).orEmpty()
        KugouApi.markUserPlaylistsDirty()
        Diag.info(TAG, "收藏歌单成功「$resolvedName」gid=$createGid -> listid=$listid")
        return listid
    }

    /**
     * 收藏专辑（走 `/playlist/add` `type=1, source=2`，以专辑 `gid` 收藏到用户云列表）。
     *
     * @return 新收藏副本的 `listid`（可能为空串但非 null 表示受理成功）；失败返回 null。
     */
    fun collectAlbum(name: String, gid: String, albumId: String = ""): String? {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return null
        }
        val cleanGid = gid.trim()
        val cleanAlbumId = albumId.trim().takeIf { it.all(Char::isDigit) && it.isNotEmpty() }.orEmpty()
        if (cleanGid.isBlank() && cleanAlbumId.isBlank()) return null
        val resolvedName = name.trim().ifBlank { "收藏专辑" }
        val params = mapOf(
            "name" to resolvedName,
            "type" to "1",
            "source" to "2",
            "list_create_userid" to "0",
            "list_create_listid" to cleanAlbumId.ifBlank { "0" },
            "list_create_gid" to cleanGid,
        )
        val root = KugouApi.getRaw("/playlist/add", params, noCache = true) ?: return null
        if (JsonLite.asInt(JsonLite.dig(root, "status")) != 1) {
            Diag.warn(
                TAG,
                "收藏专辑失败 albumId=$cleanAlbumId gid=$cleanGid：code=${JsonLite.asInt(JsonLite.dig(root, "error_code"))} msg=${JsonLite.asString(JsonLite.dig(root, "error_msg"))}",
            )
            return null
        }
        val listid = JsonLite.asString(JsonLite.dig(root, "data", "info", "listid")).orEmpty()
        KugouApi.markUserPlaylistsDirty()
        Diag.info(TAG, "收藏专辑成功「$resolvedName」albumId=$cleanAlbumId gid=$cleanGid -> listid=$listid")
        return listid
    }

    /**
     * 删除歌单（自建或收藏均可；上游受理后读缓存有延迟）。
     *
     * ## N15：为什么 type 必须由调用方传
     *
     * 上游契约（playlist.rs `/playlist/del` 分支）：`type=0` 删**自建**歌单、
     * `type=1` 删**收藏**歌单，传错会被服务端拒绝。此前这里硬编码 `type=1`，
     * 导致自建歌单（type=0）永远删不掉。
     *
     * @param type 歌单来源：0=自建、1=收藏；**缺省 1 保留旧行为兼容**（老调用点不传时仍按收藏删除）。
     */
    fun delete(listId: String, type: Int = 1): Boolean {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return false
        }
        if (listId.isBlank()) return false
        val root = KugouApi.getRaw("/playlist/del", deleteParams(listId, type), noCache = true) ?: return false
        val ok = JsonLite.asInt(JsonLite.dig(root, "status")) == 1
        if (ok) KugouApi.markUserPlaylistsDirty()
        Diag.info(TAG, "删除歌单 listId=$listId type=$type 受理=$ok")
        return ok
    }

    /**
     * 删除请求参数组装（纯函数，供 PlaylistManageDeleteParamsTest 锁定 N15 契约）。
     */
    internal fun deleteParams(listId: String, type: Int = 1): Map<String, String> =
        mapOf("listid" to listId, "type" to type.toString())

    /**
     * 加歌到歌单。
     *
     * ⚠️ **边车契约（playlist.rs:1107-1136 实测确认）**：要的是
     * `listid`（数字歌单 id）+ `data`（`歌名|hash|album_id|mixsongid` 逗号分隔多条），
     * **不是** `global_collection_id` —— 后者只用于读取曲目。
     */
    fun addTrack(listId: String, song: Song): Boolean {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return false
        }
        if (listId.isBlank()) return false
        val data = "${song.title}|${song.hash}|${song.albumId}|${song.mixSongId}"
        val root = KugouApi.getRaw(
            "/playlist/tracks/add",
            mapOf("listid" to listId, "data" to data),
            noCache = true,
        ) ?: return false
        val ok = JsonLite.asInt(JsonLite.dig(root, "status")) == 1
        if (ok) KugouApi.markPlaylistTracksDirty(listId)
        Diag.info(TAG, "加歌「${song.title}」→ listid=$listId 受理=$ok")
        return ok
    }

    /**
     * 从歌单删歌。
     *
     * ⚠️ **边车契约（playlist.rs:1156-1183 实测确认）**：参数名是
     * `fileids`（不是 `data`），值是 fileid 数字或 hash 字符串（都支持，
     * 见该函数的 `match` 分支）。
     *
     * 优先用 [Song.fileId]（只有从歌单读出的曲目才有）；没有则回退 hash。
     */
    fun delTrack(listId: String, song: Song): Boolean {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return false
        }
        if (listId.isBlank()) return false
        val fileIds = if (song.fileId > 0) song.fileId.toString() else song.hash
        if (fileIds.isBlank()) return false
        val root = KugouApi.getRaw(
            "/playlist/tracks/del",
            mapOf("listid" to listId, "fileids" to fileIds),
            noCache = true,
        ) ?: return false
        val ok = JsonLite.asInt(JsonLite.dig(root, "status")) == 1
        if (ok) KugouApi.markPlaylistTracksDirty(listId)
        Diag.info(TAG, "删歌「${song.title}」← listid=$listId 受理=$ok")
        return ok
    }

    /**
     * 删除回读轮询：读缓存延迟 3–8 秒，[isPresent] 返回 false（已消失）即成功。
     *
     * @param attempts 轮询次数（默认 5 次 × 2 秒 ≈ 覆盖实测最长延迟）
     */
    fun verifyGone(
        listId: String,
        attempts: Int = 5,
        delayMs: Long = 2_000,
        isPresent: (String) -> Boolean = { id -> checkStillPresent(id) },
    ): Boolean {
        repeat(attempts) {
            if (!isPresent(listId)) return true
            if (delayMs > 0) Thread.sleep(delayMs)
        }
        return false
    }

    /** 歌单是否仍存在（读用户歌单列表查 listid）。必须绕过缓存，见类注释。 */
    private fun checkStillPresent(listId: String): Boolean {
        // 拉不到当「还在」处理，宁误报不漏报
        val root = KugouApi.getRaw("/user/playlist", noCache = true) ?: return true
        val info = JsonLite.asArray(JsonLite.dig(root, "data", "info")).orEmpty()
        return info.any { JsonLite.asString(JsonLite.dig(it, "listid")) == listId }
    }
}
