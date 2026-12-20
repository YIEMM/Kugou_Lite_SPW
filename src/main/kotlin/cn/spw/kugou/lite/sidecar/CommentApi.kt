package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * 评论接口（第二阶段 T-E：歌曲 / 歌单 / 专辑评论 + 楼层 + 写操作）。
 *
 * ## 数据来源与字段口径
 *
 * - 端点全部由 rust 边车提供（`comment_music.rs` / `comment_more.rs` / `comment_send.rs`），
 *   本文件只做 `KugouApi.getRaw` / `postJsonAllowBizError` 调用 + 纯解析，不碰网络库。
 * - 列表形状对照 MD3 `kugou_models.dart` L1093-1335（`KugouCommentList` / `KugouComment` /
 *   `CommentImage` 的字段候选顺序）。
 * - 写结果形状对照 MD3 `comment_send_result.dart`：只看 body 字段不看 HTTP 状态码，因为
 *   边车把上游业务错误统一包成 **502 + 原始 JSON**（入参错误是 400）。
 *
 * ## 为什么写操作必须走 [KugouApi.postJsonAllowBizError]
 *
 * 普通 [KugouApi.postRaw] 对非 2xx 一律返回 null：风控（20028 / 60045）与业务错误码会
 * 全部丢失，界面只能说「发送失败」。福利模块踩过同一个坑（见该入口的注释），这里不重蹈。
 *
 * ## 安全边界（与 rust 侧 `comment_send.rs` 对齐）
 *
 * - **绝不自动重试**：评论发布成功即产生真实公开内容，重试可能重复发布。
 * - 日志不记录评论正文、token、cookie。
 */
object CommentApi {

    private const val TAG = "comment"

    /** 评论池 code（与 rust `comment_send.rs` 的常量一致；楼层读取需显式带）。 */
    private const val SONG_CODE = "fc4be23b4e972707f36b8a828a93ba8a"
    private const val PLAYLIST_CODE = "ca53b96fe5a1d9c22d71c8f522ef7c4f"
    private const val ALBUM_CODE = "94f1792ced1df89aa68a7939eaf2efca"

    /** 评论用户名缺失时的兜底（MD3 同口径）。 */
    internal const val ANONYMOUS_USER = "匿名用户"

    data class CommentImage(val url: String, val width: Int = 0, val height: Int = 0)

    data class CommentItem(
        val id: String = "",
        val userId: String = "",
        val userName: String = "",
        val avatarUrl: String? = null,
        val content: String = "",
        val likeCount: Int = 0,
        /** 评论时间，秒级时间戳（上游给日期串时按北京时间解析）。 */
        val timeSec: Long = 0L,
        val isSinger: Boolean = false,
        /** 在置顶区（歌手评论 / 精彩评论栏）；主列表里的同一条也标真，界面据此去重。 */
        val isPinned: Boolean = false,
        val isHot: Boolean = false,
        val images: List<CommentImage> = emptyList(),
        val replyCount: Int = 0,
        /** 评论区 id（条目的 special_child_id）：发楼层回复 / 删除时必传。 */
        val specialChildId: String = "",
        val code: String = "",
        /** 楼中楼回复的父级回复 id；空串 = 直接回复楼主（上游 pid=0 归一为空串）。 */
        val parentId: String = "",
    )

    data class CommentPage(
        val items: List<CommentItem> = emptyList(),
        val hotItems: List<CommentItem> = emptyList(),
        val total: Int = 0,
        val page: Int = 1,
        val pageSize: Int = 30,
        val hasMore: Boolean = false,
        val childrenId: String = "",
        val classifyList: List<ClassifyGroup> = emptyList(),
        val hotwordList: List<Hotword> = emptyList(),
    )

    data class ClassifyGroup(val typeId: String = "", val name: String = "", val count: Int = 0)

    data class Hotword(val word: String = "", val count: Int = 0)

    enum class CommentResource { SONG, PLAYLIST, ALBUM }

    /**
     * 写操作失败归一。
     *
     * - [NOT_LOGGED_IN]：未登录，或上游 20017 / 20018（登录过期）
     * - [RISK_CONTROL]：风控 20028 / 60045（可能带验证事件 id）
     * - [NETWORK]：边车连不上 / 回了不可解析的 body（请求可能根本没送达）
     * - [BUSINESS]：其余业务错误码（含入参 400、敏感词等）
     * - [OK]：status == 1 且 error_code 为 0 或缺省
     */
    enum class WriteKind { NOT_LOGGED_IN, RISK_CONTROL, NETWORK, BUSINESS, OK }

    data class WriteResult(
        val kind: WriteKind,
        val ok: Boolean = false,
        val errorCode: Int? = null,
        val message: String = "",
        /** 风控事件 id：优先 body 顶层的 ssaCode，其次 data.event_id。 */
        val verificationEventId: String? = null,
    )

    // ------------------------------------------------------------ 网络：读

    /** 歌曲评论（加权混排的主列表；childrenId 供「最热」与楼层接口使用）。 */
    fun fetchMusicComments(mixsongid: String, page: Int = 1, pageSize: Int = 30, code: String? = null): CommentPage? {
        if (mixsongid.isBlank()) return null
        val params = buildMap {
            put("mixsongid", mixsongid)
            put("page", page.toString())
            put("pagesize", pageSize.toString())
            code?.takeIf { it.isNotBlank() }?.let { put("code", it) }
        }
        return parsePage(KugouApi.getRaw("/comment/music", params), page, pageSize)
    }

    /** 歌曲评论「最热」标签页：必传评论区 id（上游不接受用 mixsongid 代替）。 */
    fun fetchTopLiked(childrenId: String, page: Int = 1, pageSize: Int = 30): CommentPage? {
        if (childrenId.isBlank()) return null
        return parsePage(
            KugouApi.getRaw("/comment/music/topliked", pageParams(childrenId, page, pageSize)),
            page,
            pageSize,
        )
    }

    /** 分类评论：与主列表是两个不同列表，不返回歌手评论 / 精彩评论。 */
    fun fetchClassify(mixsongid: String, typeId: String, page: Int = 1, pageSize: Int = 20): CommentPage? {
        if (mixsongid.isBlank()) return null
        val params = buildMap {
            put("mixsongid", mixsongid)
            put("type_id", typeId)
            put("page", page.toString())
            put("pagesize", pageSize.toString())
            put("sort", "1")
        }
        return parsePage(KugouApi.getRaw("/comment/music/classify", params), page, pageSize)
    }

    /** 热词评论。 */
    fun fetchHotword(mixsongid: String, hotword: String, page: Int = 1, pageSize: Int = 30): CommentPage? {
        if (mixsongid.isBlank() || hotword.isBlank()) return null
        val params = buildMap {
            put("mixsongid", mixsongid)
            put("hot_word", hotword)
            put("page", page.toString())
            put("pagesize", pageSize.toString())
        }
        return parsePage(KugouApi.getRaw("/comment/music/hotword", params), page, pageSize)
    }

    /** 歌单评论。 */
    fun fetchPlaylistComments(id: String, page: Int = 1, pageSize: Int = 30): CommentPage? {
        if (id.isBlank()) return null
        return parsePage(KugouApi.getRaw("/comment/playlist", pageParams(id, page, pageSize)), page, pageSize)
    }

    /** 专辑评论。 */
    fun fetchAlbumComments(id: String, page: Int = 1, pageSize: Int = 30): CommentPage? {
        if (id.isBlank()) return null
        return parsePage(KugouApi.getRaw("/comment/album", pageParams(id, page, pageSize)), page, pageSize)
    }

    /**
     * 楼层（楼中楼）回复。边车走 replylist（按时间倒序）。
     *
     * @param code 评论池 code；歌曲可缺省，歌单 / 专辑务必带上条目自带的 code（决定上游走哪个服务）。
     */
    fun fetchFloor(
        specialId: String,
        tid: String,
        code: String? = null,
        mixsongid: String? = null,
        page: Int = 1,
        pageSize: Int = 50,
    ): CommentPage? {
        if (specialId.isBlank() || tid.isBlank()) return null
        val params = buildMap {
            put("special_id", specialId)
            put("tid", tid)
            put("page", page.toString())
            put("pagesize", pageSize.toString())
            code?.takeIf { it.isNotBlank() }?.let { put("code", it) }
            mixsongid?.takeIf { it.isNotBlank() }?.let { put("mixsongid", it) }
        }
        return parsePage(KugouApi.getRaw("/comment/floor", params), page, pageSize)
    }

    private fun pageParams(id: String, page: Int, pageSize: Int): Map<String, String> = buildMap {
        put("id", id)
        put("page", page.toString())
        put("pagesize", pageSize.toString())
    }

    // ------------------------------------------------------------ 网络：写

    /** 发歌曲顶层评论。只给 mixsongid 时由边车先查一次评论列表解析 special_id 与歌名。 */
    fun sendMusic(content: String, mixsongid: String? = null, specialId: String? = null, name: String? = null): WriteResult {
        val prepared = prepareWrite(
            content,
            "content" to content,
            "mixsongid" to mixsongid,
            "special_id" to specialId,
            "name" to name,
        )
        return dispatch(prepared, "/comment/music/send")
    }

    /** 发歌单顶层评论。 */
    fun sendPlaylist(id: String, content: String, name: String? = null): WriteResult {
        val prepared = prepareWrite(content, "content" to content, "playlist_id" to id, "name" to name)
        return dispatch(prepared, "/comment/playlist/send")
    }

    /** 发专辑顶层评论。 */
    fun sendAlbum(id: String, content: String, name: String? = null): WriteResult {
        val prepared = prepareWrite(content, "content" to content, "album_id" to id, "name" to name)
        return dispatch(prepared, "/comment/album/send")
    }

    /**
     * 楼层回复。引用后缀「//@用户名:原评论」由 rust 边车拼接（`with_quote_suffix`），这里只透传
     * [replyUserName] / [replyContent]，不重复拼。
     */
    fun sendFloor(
        specialId: String,
        tid: String,
        content: String,
        resource: CommentResource = CommentResource.SONG,
        pid: String? = null,
        mixsongid: String? = null,
        name: String? = null,
        replyUserName: String? = null,
        replyContent: String? = null,
    ): WriteResult {
        val prepared = prepareWrite(
            content,
            "content" to content,
            "special_id" to specialId,
            "tid" to tid,
            "name" to name,
            "resource_type" to resource.name.lowercase(),
            "pid" to pid,
            "mixsongid" to mixsongid,
            "reply_user_name" to replyUserName,
            "reply_content" to replyContent,
        )
        return dispatch(prepared, "/comment/floor/send")
    }

    /**
     * 删除评论（歌曲 / 歌单 / 专辑共用 `/comment/music/del`）。
     *
     * @param specialId 务必取列表项的 specialChildId（不要用发送响应里的 special_id）；
     *   只给 mixsongid 时由边车先查一次评论列表反查。
     * @param tid 删楼中楼回复时必传（所属顶层评论 id）。
     */
    fun delete(
        cid: String,
        specialId: String? = null,
        mixsongid: String? = null,
        tid: String? = null,
        resource: CommentResource = CommentResource.SONG,
        code: String? = null,
    ): WriteResult {
        val prepared = prepareWrite(
            "__delete__",
            "cid" to cid,
            "special_id" to specialId,
            "mixsongid" to mixsongid,
            "tid" to tid,
            "resource_type" to resource.name.lowercase(),
            "code" to code,
        )
        return dispatch(prepared, "/comment/music/del")
    }

    /** 写操作共用的前置检查结果：[REJECTED] 带着具体原因，[READY] 带着压缩后的参数。 */
    private sealed interface Prepared {
        class REJECTED(val result: WriteResult) : Prepared

        class READY(val params: Map<String, String>) : Prepared
    }

    /**
     * 写操作前置检查：未登录 → [WriteKind.NOT_LOGGED_IN]（一个请求都不发）；正文全空白 → 
     * [WriteKind.BUSINESS]（边车对空 content 也回 400，这里省一次往返）。参数丢弃 null 与空串。
     */
    private fun prepareWrite(content: String, vararg pairs: Pair<String, String?>): Prepared {
        if (!AuthStore.isLoggedIn) {
            lastError = "请先登录后再发表评论"
            return Prepared.REJECTED(WriteResult(WriteKind.NOT_LOGGED_IN, message = "请先登录后再发表评论"))
        }
        // 删除没有正文，用占位串跳过空白检查
        if (content != "__delete__" && content.isBlank()) {
            lastError = COMMENT_EMPTY
            return Prepared.REJECTED(WriteResult(WriteKind.BUSINESS, message = COMMENT_EMPTY))
        }
        if (pairs.any { it.first == "cid" && it.second.isNullOrBlank() }) {
            lastError = "缺少评论 ID"
            return Prepared.REJECTED(WriteResult(WriteKind.BUSINESS, message = "缺少评论 ID"))
        }
        lastError = null
        return Prepared.READY(compact(pairs))
    }

    /** 丢掉 null 与空白值，避免把空值当参数发给边车（边车对空 content 直接 400）。 */
    private fun compact(pairs: Array<out Pair<String, String?>>): Map<String, String> = buildMap {
        for ((k, v) in pairs) {
            val v = v ?: continue
            if (v.isNotBlank()) put(k, v)
        }
    }

    /** 前置检查被拒 → 原样返回原因；通过 → 发一次写请求。 */
    private fun dispatch(prepared: Prepared, path: String): WriteResult =
        if (prepared is Prepared.REJECTED) prepared.result
        else write(path, (prepared as Prepared.READY).params)

    /** 真正发写请求：只打一次，不重试。 */
    private fun write(path: String, params: Map<String, String>): WriteResult = try {
        val resp = KugouApi.postJsonAllowBizError(path, params)
        parseWrite(resp, loggedIn = true)
    } catch (e: Exception) {
        // 写请求任何异常都不许抛进界面；归一为网络失败（请求可能没送达，由用户决定是否重发）
        Diag.warn(TAG, "$path 写请求异常：${e.javaClass.simpleName}")
        WriteResult(WriteKind.NETWORK, message = "发送失败，请稍后重试")
    }

    /** 最近一次写操作失败的文案（给界面显示）；成功时为 null。 */
    @Volatile
    var lastError: String? = null
        private set

    internal const val COMMENT_EMPTY = "评论内容不能为空"

    // ------------------------------------------------------------ 纯解析：列表

    /** 解析响应根。没有可识别的列表容器时返回 null（界面显空态）。 */
    internal fun parsePage(root: Any?, page: Int, pageSize: Int): CommentPage? {
        val obj = JsonLite.asObject(root) ?: return null
        // 上游业务错误（status=0）：边车会包成 502，读入口拿不到 body；这里锁纯函数口径
        if (JsonLite.asInt(obj["status"], 1) == 0) return null
        // MD3：data = json.data ?? json；data 缺省时根即 data
        val data = JsonLite.asObject(obj["data"]) ?: obj
        // 没有任何列表键的畸形响应 → null
        val hasList = data.containsKey("list") || data.containsKey("comments") ||
            data.containsKey("weight_list") || data.containsKey("hot_list") ||
            data.containsKey("star_cmts") || data.containsKey("star_comment")
        if (!hasList) return null
        val items = parseItemList(data["list"] ?: data["comments"])
        val pinnedIds = HashSet<String>()
        val hot = ArrayList<CommentItem>()
        // 置顶区 = 歌手评论（star_cmts / star_comment）+ 精彩评论（weight_list / hot_list），按 id 去重，歌手在前
        for (c in parseGroup(data["star_cmts"] ?: data["star_comment"], isStar = true)) {
            if (pinnedIds.add(c.id)) hot += c
        }
        for (c in parseGroup(data["weight_list"] ?: data["hot_list"], isHot = true)) {
            if (pinnedIds.add(c.id)) hot += c
        }
        val pinned = hot.map { it.copy(isPinned = true) }
        // 主列表里同一条也标「在置顶区」，界面据此去重
        val main = items.map { if (it.id.isNotEmpty() && pinnedIds.contains(it.id)) it.copy(isPinned = true) else it }
        return CommentPage(
            items = main,
            hotItems = pinned,
            total = firstInt(data, "total", "count", "comment_count", "comments_num"),
            page = page,
            pageSize = pageSize,
            hasMore = computeHasMore(page, pageSize, main.size, total0(data)),
            childrenId = firstString(data, "childrenid") ?: firstString(obj, "childrenid") ?: "",
            classifyList = parseClassify(data["classify"]),
            hotwordList = parseHotwords(data["hotword_list"] ?: data["hot_words"]),
        )
    }

    private fun total0(data: Map<String, Any?>): Int =
        firstInt(data, "total", "count", "comment_count", "comments_num")

    /** hasMore：total 已知 → 累计 < total 且本页非空；total 未知（0）→ 只看是否满页。 */
    internal fun computeHasMore(page: Int, pageSize: Int, pageItems: Int, total: Int): Boolean {
        if (pageItems == 0) return false
        val seen = page.toLong() * pageSize
        if (total <= 0) return pageItems >= pageSize
        return seen < total
    }

    private fun parseGroup(raw: Any?, isStar: Boolean = false, isHot: Boolean = false): List<CommentItem> =
        JsonLite.asArray(
            when (val v = raw) {
                is Map<*, *> -> v["list"]
                else -> v
            },
        ).orEmpty().mapNotNull { parseComment(JsonLite.asObject(it), isStar = isStar, isHot = isHot) }

    private fun parseItemList(raw: Any?): List<CommentItem> =
        JsonLite.asArray(raw).orEmpty().mapNotNull { parseComment(JsonLite.asObject(it)) }

    /** 单条评论；字段缺失回默认值，类型漂移归一，非对象条目跳过。 */
    private fun parseComment(obj: Map<String, Any?>?, isStar: Boolean = false, isHot: Boolean = false): CommentItem? {
        if (obj == null) return null
        val user = JsonLite.asObject(obj["user"])
        val like = JsonLite.asObject(obj["like"])
        val vinfo9 = JsonLite.asObject(obj["vinfo9"])
        val id = firstString(obj, "commentid", "id") ?: ""
        // 歌手评论：is_star / isAuthor / vinfo9.singer_status==4 任一成立
        val singer = isStar ||
            JsonLite.asBoolean(obj["is_star"]) ||
            JsonLite.asBoolean(obj["isAuthor"] ?: obj["is_author"]) ||
            JsonLite.asInt(JsonLite.dig(vinfo9, "singer_status")) == 4
        val avatar = firstString(obj, "user_pic", "user_img", "avatar")
            ?: firstString(user, "avatar", "pic", "img")
        return CommentItem(
            id = id,
            userId = firstString(obj, "user_id", "userid", "kugouid") ?: "",
            userName = firstString(obj, "user_name", "username", "nickname")
                ?: firstString(user, "name", "nickname") ?: ANONYMOUS_USER,
            avatarUrl = avatar,
            content = firstString(obj, "content", "comment_text") ?: "",
            likeCount = JsonLite.asInt(like?.get("count") ?: obj["like_count"] ?: obj["likes"] ?: obj["like_num"] ?: obj["reply_like_count"]),
            timeSec = parseCommentTime(obj["createtime"] ?: obj["addtime"] ?: obj["time"]),
            isSinger = singer,
            isHot = isHot || JsonLite.asBoolean(obj["is_hot"]) || JsonLite.asBoolean(obj["isHot"]),
            images = parseImages(obj["images"]),
            replyCount = JsonLite.asInt(obj["reply_num"] ?: obj["reply_count"]),
            specialChildId = firstString(obj, "special_child_id", "special_id", "specialId", "childrenid") ?: "",
            code = firstString(obj, "code") ?: "",
            // pid=0 / 缺省 = 直接回复楼主 → 归一为空串
            parentId = firstString(obj, "pid")?.takeUnless { it == "0" } ?: "",
        )
    }

    /** 评论时间：秒级时间戳（整数或 "1726024693.0"），或北京时间日期串「2024-09-11 08:38:13」。 */
    internal fun parseCommentTime(raw: Any?): Long {
        if (raw == null) return 0L
        if (raw is Number) return raw.toLong()
        val text = JsonLite.asString(raw)?.trim().orEmpty()
        if (text.isEmpty()) return 0L
        if (text.equals("null", true)) return 0L
        val asTs = text.toLongOrNull() ?: text.toDoubleOrNull()?.toLong()
        if (asTs != null) return asTs
        val m = DATE_RE.matchEntire(text) ?: return 0L
        val g = m.groupValues
        return try {
            ZonedDateTime.of(
                g[1].toInt(), g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].ifEmpty { "0" }.toInt(), 0,
                ZoneOffset.ofHours(8),
            ).toEpochSecond()
        } catch (e: RuntimeException) {
            0L
        }
    }

    private val DATE_RE = Regex("^(\\d{4})-(\\d{1,2})-(\\d{1,2})[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?")

    /** 图片列表：非数组 → 空；无 url 的元素跳过；url 保持原样（http 不改写，见 MD3 注释）。 */
    private fun parseImages(raw: Any?): List<CommentImage> =
        JsonLite.asArray(raw).orEmpty().mapNotNull { e ->
            val o = JsonLite.asObject(e) ?: return@mapNotNull null
            val url = firstString(o, "url", "img", "pic")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            CommentImage(url, JsonLite.asInt(o["width"]), JsonLite.asInt(o["height"]))
        }

    /** 分类分组（show_classify=1 时响应带 classify）。 */
    private fun parseClassify(raw: Any?): List<ClassifyGroup> =
        JsonLite.asArray(raw).orEmpty().mapNotNull { e ->
            val o = JsonLite.asObject(e) ?: return@mapNotNull null
            ClassifyGroup(
                typeId = firstString(o, "type_id", "typeid", "id") ?: "",
                name = firstString(o, "name", "type_name", "typename") ?: "",
                count = JsonLite.asInt(o["count"] ?: o["comment_count"]),
            )
        }

    /** 热词（show_hotword_list=1 时响应带 hotword_list）。 */
    private fun parseHotwords(raw: Any?): List<Hotword> =
        JsonLite.asArray(raw).orEmpty().mapNotNull { e ->
            val o = JsonLite.asObject(e) ?: return@mapNotNull null
            val word = firstString(o, "hot_word", "word", "name")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            Hotword(word, JsonLite.asInt(o["count"] ?: o["num"]))
        }

    // ------------------------------------------------------------ 纯解析：写结果

    /**
     * 写结果归一（对照 MD3 `comment_send_result.dart`，只看 body 字段不看 HTTP 状态码）。
     *
     * - 没拿到 body：已登录 → 网络；未登录 → 未登录
     * - 风控：20028 / 60045
     * - 登录过期：20017 / 20018 → 未登录
     * - 成功：status == 1 且 error_code ∈ {null, 0}
     */
    internal fun parseWrite(resp: KugouApi.UpstreamBody?, loggedIn: Boolean): WriteResult {
        val body = JsonLite.asObject(resp?.body) ?: return networkOrLogin(loggedIn)
        val status = JsonLite.asInt(body["status"], -1)
        val errorCode = firstIntOrNull(body, "error_code", "err_code", "errcode")
        val evt = firstString(body, "ssaCode") ?: JsonLite.asString(JsonLite.dig(body, "data", "event_id"))
        val msg = firstString(body, "msg", "error_msg", "message", "error")
        // 风控优先：边车把风控响应也包成 502，必须先于「业务错误」判断
        if (errorCode == 60045 || errorCode == 20028) return WriteResult(
            WriteKind.RISK_CONTROL, errorCode = errorCode,
            message = msg ?: "请完成安全验证后再次发送",
            verificationEventId = evt?.takeIf { it.isNotBlank() },
        )
        if (!loggedIn || errorCode == 20017 || errorCode == 20018) return WriteResult(
            WriteKind.NOT_LOGGED_IN, errorCode = errorCode,
            message = msg ?: "登录已过期，请重新登录",
        )
        if (status == 1 && (errorCode == null || errorCode == 0)) {
            return WriteResult(WriteKind.OK, ok = true)
        }
        // 非 2xx 且 body 为空对象 → 没拿到有效响应（transport 失败）
        if (resp?.httpStatus?.let { it !in 200..299 } == true && body.isEmpty()) return networkOrLogin(loggedIn)
        return WriteResult(
            WriteKind.BUSINESS,
            errorCode = errorCode,
            message = msg ?: if (errorCode != null) "发布失败（错误码 $errorCode）" else "请求未送达或上游无响应，请稍后重试",
        )
    }

    private fun networkOrLogin(loggedIn: Boolean): WriteResult =
        if (loggedIn) WriteResult(WriteKind.NETWORK, message = "网络异常，请稍后重试")
        else WriteResult(WriteKind.NOT_LOGGED_IN, message = "请先登录")

    // ------------------------------------------------------------ 取值辅助

    private fun firstString(obj: Map<String, Any?>?, vararg keys: String): String? {
        if (obj == null) return null
        for (k in keys) {
            val v = JsonLite.asString(obj[k])?.takeIf { it.isNotEmpty() }
            if (v != null) return v
        }
        return null
    }

    private fun firstInt(obj: Map<String, Any?>, vararg keys: String): Int {
        for (k in keys) {
            val v = obj[k]
            if (v != null) return JsonLite.asInt(v)
        }
        return 0
    }

    /** 第一个能读成整数的候选；都读不出 → null。 */
    private fun firstIntOrNull(obj: Map<String, Any?>, vararg keys: String): Int? {
        for (k in keys) {
            val v = obj[k] ?: continue
            val s = JsonLite.asString(v)?.trim() ?: continue
            val n = s.toIntOrNull() ?: s.toDoubleOrNull()?.toInt()
            if (n != null) return n
        }
        return null
    }
}
