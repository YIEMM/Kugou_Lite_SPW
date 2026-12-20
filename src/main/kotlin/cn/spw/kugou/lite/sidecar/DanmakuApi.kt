package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag

/**
 * 歌曲弹幕 / MV 弹幕（T-F，/song/barrage、/video/barrage 及其 /send）。
 *
 * ## 数据来源与字段口径
 *
 * - 端点都在 rust 边车（`modules/song_barrage.rs` / `video_barrage.rs`，已就绪，本层不改边车）。
 *   列表参数：歌曲按 `hash`（或 `special_id`），MV 按 `hash`（或 `video_id`）；`page` / `pagesize`。
 * - 实测响应（MD3 kugou_api_client.dart L3763-3792 注释）：条目数组在**顶层 `list`**，
 *   `status=1` / `err_code=0`，`childrenid` 是 **JSON 数字**（空池时是空串）。
 * - 条目是评论池形态：`content` / `id` / `user_name` / `like{likenum}`。**没有任何播放位置字段**
 *   —— `addtime` 是发表墙上的时间，拿它当弹幕时间点会让所有弹幕堆在开头。
 *   所以时间轴必须合成（见 [parseList]），`durationMs` 未知时宁可不出弹幕。
 * - 歌曲弹幕 `pagesize` 实测硬上限 50（请求 100 也只回 50 条），要更多只能翻页。
 *
 * ## 为什么全防御
 *
 * 弹幕是锦上添花的功能，不在播放主链路上。上游任何字段缺失 / 类型漂移都不允许把异常
 * 抛进 UI：读取失败归一为空列表 / null，发送失败归一为 [SendResult]（`ok=false` + 可读文案），
 * 一律不抛异常。
 */
object DanmakuApi {

    private const val TAG = "danmaku"

    /** 弹幕池单页条数上限（MD3 实测硬上限）。 */
    internal const val PAGE_SIZE = 50

    /** 最多串行翻几页：实测热歌池 count≈180，取前 150 条密度已够铺满整首歌。 */
    internal const val MAX_PAGES = 3

    /** 合成时间轴时最多保留的条目数（对齐 MD3 `spreadBarrage(maxCount: 200)`）。 */
    internal const val MAX_SPREAD = 200

    /** 原生时间字段的候选键（上游将来带时间即自动生效，MD3 `parseDanmakuList` 同款）。 */
    private val TIME_KEYS = listOf("time", "progress", "timepoint", "position", "offset", "playat")

    // ------------------------------------------------------------ 模型

    /** 一条弹幕。 */
    data class DanmakuItem(
        /** 相对播放起点的出现时间（毫秒）。 */
        val timeMs: Long,
        val text: String,
        /** 昵称；缺失为空串。 */
        val user: String,
        val likes: Int,
        /** 弹幕 id；缺失为空串。 */
        val id: String = "",
    )

    /** 一条时间轴：按 [DanmakuItem.timeMs] 升序。 */
    data class DanmakuList(
        val items: List<DanmakuItem>,
        /** 弹幕池资源 id（响应顶层 `childrenid`）；发送时要回传，取不到为空串。 */
        val specialId: String,
        /** 资源名（歌曲名 / MV 名）；取不到为空串。 */
        val name: String = "",
    )

    /** 发送结果。永远不抛异常：失败时 `ok=false` 且 [message] 非空。 */
    data class SendResult(
        val ok: Boolean,
        /** 上游业务错误码；成功或拿不到时为 null。 */
        val errorCode: Int?,
        /** 面向用户的失败原因；成功时为空串。 */
        val message: String,
        /** 风控事件 id（20028 二次验证）；不涉及风控时为 null。 */
        val verificationEventId: String? = null,
    )

    // ------------------------------------------------------------ 读取

    /**
     * 拉取歌曲弹幕并铺成时间轴。
     *
     * @param durationMs 歌曲时长；**非正数直接返回 null** —— 时长未知就没法合成时间轴，
     *   宁可不出弹幕也不能全堆在开头。
     * @return 失败 / 空池 / 时长未知返回 null，失败原因在 [KugouApi.lastError]
     */
    fun fetchSong(hash: String, durationMs: Long): DanmakuList? =
        fetchPages("/song/barrage", "hash", hash, durationMs)

    /** 拉取 MV 弹幕并铺成时间轴；口径同 [fetchSong]。 */
    fun fetchVideo(mvHash: String, durationMs: Long): DanmakuList? =
        fetchPages("/video/barrage", "hash", mvHash, durationMs)

    /**
     * 串行翻页并聚合。某页失败 / 空就停，**用已聚到的数据继续铺** —— 第 1 页到手就有弹幕可看，
     * 比整池放弃好。跨页按 id 去重（上游翻页会重复回同一条）。
     */
    private fun fetchPages(path: String, key: String, value: String, durationMs: Long): DanmakuList? {
        if (value.isBlank() || durationMs <= 0L) return null
        val seen = HashSet<String>()
        val merged = ArrayList<Any?>()
        var specialId = ""
        var name = ""
        for (page in 1..MAX_PAGES) {
            val root = KugouApi.getRaw(path, mapOf(key to value, "page" to page.toString(), "pagesize" to PAGE_SIZE.toString()))
            if (root == null) break
            val pageItems = extractItems(root)
            if (pageItems.isEmpty()) break
            val head = JsonLite.asObject(root)
            specialId = JsonLite.asString(head?.get("childrenid")).orEmpty()
            name = extractName(head)
            for (it in pageItems) {
                val id = JsonLite.asString((it as? Map<*, *>)?.get("id")).orEmpty()
                // 无 id 的条目不去重（无法判定是否同一条，宁可重复也不能漏）
                if (id.isNotEmpty() && !seen.add(id)) continue
                merged += it
            }
        }
        if (merged.isEmpty()) {
            // 拿到了 childrenid 但没有条目：空池也是有效响应（发送时要回传 specialId）
            return if (specialId.isEmpty()) null else DanmakuList(emptyList(), specialId, name)
        }
        // 聚合后一次性铺时间轴：逐页铺会让每页各自占满整条时间轴、互相叠字
        return parseList(mapOf("list" to merged, "childrenid" to specialId, "name" to name), durationMs)
    }

    // ------------------------------------------------------------ 发送

    /**
     * 发送歌曲弹幕。
     *
     * ## 为什么不能自动重试
     *
     * 发布成功即产生真实公开内容，重试会重复发布 —— 与边车 `handle_send` 的安全边界一致。
     * 本方法只发一次，失败原样归一为 [SendResult]。
     *
     * @param timeMs 弹幕时间点。歌曲弹幕池底层是评论池，**上游没有时间点字段**，
     *   这个值当前不参与请求；保留在签名里是为了上游将来支持时不必改调用方。
     */
    fun sendSong(hash: String, timeMs: Long, text: String, name: String = "", mixsongid: String = ""): SendResult {
        val content = text.trim()
        if (content.isEmpty()) return SendResult(false, null, "弹幕内容不能为空")
        if (hash.isBlank()) return SendResult(false, null, "缺少歌曲 hash")
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return SendResult(false, null, "需要登录酷狗账号")
        }
        // 走「非 2xx 也保留 body」的入口：边车把业务错误（敏感词、需验证）包成 HTTP 502，
        // 普通 getRaw/postRaw 对非 2xx 一律回 null，错误码会全丢，用户只能看到「发送失败」。
        val params = buildMap {
            put("content", content)
            put("hash", hash)
            if (name.isNotBlank()) put("name", name)
            if (mixsongid.isNotBlank()) put("mixsongid", mixsongid)
        }
        val body = KugouApi.postJsonAllowBizError("/song/barrage/send", params)
            ?: return SendResult(false, null, KugouApi.lastError ?: "网络异常，请稍后重试")
        val result = parseSend(body.body)
        Diag.info(TAG, "歌曲弹幕发送：ok=${result.ok} code=${result.errorCode}")
        return result
    }

    /** 发送 MV 弹幕。边车口径是 **GET + 无签名**（与歌曲的 POST 不同），同样只发一次、不重试。 */
    fun sendVideo(mvHash: String, text: String, name: String = "", pid: String = ""): SendResult {
        val content = text.trim()
        if (content.isEmpty()) return SendResult(false, null, "弹幕内容不能为空")
        if (mvHash.isBlank()) return SendResult(false, null, "缺少 MV hash")
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return SendResult(false, null, "需要登录酷狗账号")
        }
        val params = buildMap {
            put("content", content)
            put("hash", mvHash)
            if (name.isNotBlank()) put("name", name)
            if (pid.isNotBlank()) put("pid", pid)
        }
        // 写请求必须绕过边车 apicache：同一句话发两次 URL 相同，走缓存第二次根本到不了上游。
        val body = KugouApi.getJsonAllowBizError("/video/barrage/send", params, noCache = true)
            ?: return SendResult(false, null, KugouApi.lastError ?: "网络异常，请稍后重试")
        val result = parseSend(body.body)
        Diag.info(TAG, "MV 弹幕发送：ok=${result.ok} code=${result.errorCode}")
        return result
    }

    // ------------------------------------------------------------ 纯解析

    /**
     * 解析一份弹幕列表响应为时间轴。
     *
     * 1. 先按原生时间字段解析（上游将来带时间即自动生效）；
     * 2. 未命中时按「热评优先 + 居中均匀铺开」合成（MD3 `spreadBarrage` 的规则）：
     *    点赞降序、id 升序（id 作次级键，同赞数时排序才确定，不会每次刷新抖动），
     *    截断到 [MAX_SPREAD]，第 i 条（共 n 条）落在 `durationMs * (i + 0.5) / n`。
     *    用居中而不是从 0 开始，是为了让稀疏弹幕池（实测某 MV 仅 1 条）出现在中段，
     *    而不是开头一闪而过。
     *
     * [durationMs] 非正数且没有原生时间字段时返回空时间轴。
     */
    internal fun parseList(root: Any?, durationMs: Long): DanmakuList {
        val obj = JsonLite.asObject(root)
        val specialId = JsonLite.asString(obj?.get("childrenid")).orEmpty()
        val name = extractName(obj)
        val items = extractItems(root)
        val native = ArrayList<DanmakuItem>()
        val pool = ArrayList<DanmakuItem>()
        for (raw in items) {
            val m = raw as? Map<*, *> ?: continue
            val text = pickString(m, "content", "text", "msg", "danmaku").trim()
            if (text.isEmpty()) continue
            val id = pickString(m, "id", "danmaku_id", "dmid", "commentid")
            val likes = likeCount(m["like"])
            val user = pickString(m, "user_name", "username", "nickname").let { if (it == "null") "" else it }
            val time = pickLong(m, TIME_KEYS)
            if (time != null) {
                if (time < 0) continue
                native += DanmakuItem(time, text, user, likes, id)
            } else {
                pool += DanmakuItem(0L, text, user, likes, id)
            }
        }
        if (native.isNotEmpty()) {
            native.sortWith(compareBy({ it.timeMs }, { it.id }))
            return DanmakuList(native, specialId, name)
        }
        if (durationMs <= 0L || pool.isEmpty()) return DanmakuList(emptyList(), specialId, name)
        pool.sortWith(compareByDescending<DanmakuItem> { it.likes }.thenBy { it.id })
        val limited = pool.take(MAX_SPREAD)
        val n = limited.size
        val spread = limited.mapIndexed { i, item ->
            item.copy(timeMs = Math.round(durationMs.toDouble() * (i + 0.5) / n))
        }.sortedBy { it.timeMs }
        return DanmakuList(spread, specialId, name)
    }

    /** 取数组主体：裸数组 / 顶层 `list`（实测） / 嵌在 `data` 或 `result` 里的数组。 */
    internal fun extractItems(root: Any?): List<Any?> = when (root) {
        is List<*> -> root
        is Map<*, *> -> {
            for (key in listOf("list", "data", "result", "comments")) {
                val v = root[key]
                if (v is List<*>) return v
                if (v is Map<*, *>) {
                    val nested = extractItems(v)
                    if (nested.isNotEmpty()) return nested
                }
            }
            emptyList()
        }
        else -> emptyList()
    }

    /** 资源名：顶层 `childrenname`，或首条的 `special_child_name` / `song_show_text`（边车 `extract_resolved_resource` 同口径）。 */
    private fun extractName(obj: Map<*, *>?): String {
        if (obj == null) return ""
        val head = JsonLite.asString(obj["childrenname"])
        if (!head.isNullOrBlank()) return head
        val first = extractItems(obj).firstOrNull() as? Map<*, *> ?: return ""
        return pickString(first, "special_child_name", "song_show_text")
    }

    /** 发送结果解析，对齐 MD3 `CommentSendResult.fromJson`。成功判据 `status==1` 且错误码缺省或为 0。 */
    internal fun parseSend(root: Any?): SendResult {
        val obj = JsonLite.asObject(root) ?: return SendResult(false, null, "网络异常，请稍后重试")
        val status = JsonLite.asInt(obj["status"], -1)
        val errorCode = intOrNull(obj["error_code"]) ?: intOrNull(obj["err_code"])
        if (status == 1 && (errorCode == null || errorCode == 0)) return SendResult(true, null, "")
        val event = eventOf(obj["ssaCode"]) ?: eventOf((obj["data"] as? Map<*, *>)?.get("event_id"))
        if ((errorCode == 20028 || errorCode == 60045) && event != null) {
            return SendResult(false, errorCode, "请完成安全验证后再次发送", event)
        }
        val msg = messageOf(obj["msg"]) ?: messageOf(obj["error_msg"]) ?: messageOf(obj["message"])
        if (msg != null) return SendResult(false, errorCode, msg)
        // transport 失败时 msg 是空对象且无错误码
        if (errorCode == null || errorCode == 0) return SendResult(false, errorCode, "请求未送达或上游无响应，请稍后重试")
        return SendResult(false, errorCode, "发布失败（错误码 $errorCode）")
    }

    // ------------------------------------------------------------ 小工具

    private fun pickString(m: Map<*, *>, vararg keys: String): String {
        for (k in keys) {
            val v = m[k] ?: continue
            val s = JsonLite.asString(v) ?: continue
            if (s.isNotBlank()) return s
        }
        return ""
    }

    private fun pickLong(m: Map<*, *>, keys: List<String>): Long? {
        for (k in keys) {
            val v = m[k] ?: continue
            val l = JsonLite.asLong(v, Long.MIN_VALUE)
            if (l != Long.MIN_VALUE) return l
        }
        return null
    }

    /** `like` 可能是数字，也可能是对象 `{likenum, count, haslike}`。 */
    private fun likeCount(like: Any?): Int = when (like) {
        is Number -> like.toInt()
        is Map<*, *> -> {
            val v = like["likenum"] ?: like["count"]
            if (v is Number) v.toInt() else (v as? String)?.trim()?.toIntOrNull() ?: 0
        }
        else -> 0
    }

    private fun intOrNull(v: Any?): Int? = when (v) {
        null -> null
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }

    private fun eventOf(v: Any?): String? = (v as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun messageOf(v: Any?): String? = (v as? String)?.trim()?.takeIf { it.isNotEmpty() }
}
