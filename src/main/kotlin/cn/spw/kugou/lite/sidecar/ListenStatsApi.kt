package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag

/**
 * 听歌数据 API（第二阶段 T-G）。
 *
 * 承接边车已注册、Kotlin 侧此前未引用的展示型接口：
 *
 * | 功能 | 边车路由 | 上游（sidecar/rust） |
 * |---|---|---|
 * | 听歌等级 | GET /user/grade/info | userinfo.user.kugou.com /v2/get_grade_info（查询模式） |
 * | 听歌排行 | GET /user/listen?type= | listenservice /v2/get_list |
 * | 听歌偏好 | GET /user/preference、POST /user/preference/update | userpreferservice get/update_user_conf |
 * | 月度 VIP 记录 | GET /youth/month/vip/record | /youth/v1/activity/get_month_vip_record |
 * | 已购单曲 / 专辑 | GET /user/purchased/songs、/user/purchased/albums | openapi copyright get_goods / get_album_goods |
 * | 听歌动态 | GET /youth/dynamic | /youth/v3/user/get_dynamic |
 *
 * ## 范围（T-G 简报）
 *
 * **只做只读展示 + 偏好开关**。涉及 VIP 领取 / 签到 / 升级的写操作**不在这里**
 * —— 已由 [WelfareApi] 承接，不重复。
 *
 * ## 参数口径（照 rust handler，Kotlin 只拼 query）
 *
 * - [KugouApi.getRaw] / [KugouApi.postRaw] 都把参数拼进 **query**（不是 body）并自动
 *   追加 token / userid；rust 侧按「参数或 cookie」取值，所以这里不用也不能自己传身份。
 * - 偏好更新：rust body_or_param 先看 body 再看 query 顶层，白名单 10 个字段，
 *   **逐个字符串化**（数组会被 stringify）。这里只传 mode/gender/age/lang/style/song_lang
 *   六个，字符串原样放 query（URLEncoder 由 buildUrl 负责）。
 * - 等级：d_sec 与 diff_sec **同时**出现才进上报模式；这里永远不传 → 纯查询，
 *   不会动用户的听歌时长记账。
 * - 月度记录：rust 固定发 latest_limit=100，**不透传 month**（MD3 传了 month，
 *   但本仓边车不认）—— 所以拿到的是最近 100 条，由界面按当月过滤。
 *
 * ## 失败 ≠ 空（对齐 HANDOFF §18 的界面重试规范）
 *
 * 每个解析函数都把「这次请求没成功」与「成功但确实没有数据」分开：
 * - 无响应（网络 / 边车未就绪 / 非 2xx）→ null 或 failed = true；
 * - 有响应但 status != 1 或 error_code != 0（业务错误，含未登录）→ 同上；
 * - 有响应、业务成功、列表为空 → 空列表且 failed = false。
 *
 * 界面据此显示「加载失败，点击重试」而不是「暂无数据」—— 后者会让用户以为账号里
 * 真的什么都没有。
 */
object ListenStatsApi {

    private const val TAG = "stats"

    /** 已购单曲每页条数（与 MD3 purchased_page 同口径；边车默认 50 太大）。 */
    const val PURCHASED_SONG_PAGE_SIZE = 30

    /** 已购专辑每页条数（MD3 同口径）。 */
    const val PURCHASED_ALBUM_PAGE_SIZE = 15

    // ------------------------------------------------------------ 模型

    /** 听歌等级（/user/grade/info 查询模式，v2/lite 协议；字段见 MD3 KugouGradeInfo）。 */
    data class GradeInfo(
        /** 服务器累计听歌时长（秒）。 */
        val dSec: Long,
        /** 时长（秒，与 dSec 近似，取其一展示）。 */
        val duration: Long,
        /** 当前等级。 */
        val pGrade: Int,
        /** 当前成长值 / 积分。 */
        val pCurrentPoint: Int,
        /** 本级所需成长值。 */
        val pGradePoint: Int,
        /** 下一等级。 */
        val pNextGrade: Int,
        /** 升到下一级所需成长值。 */
        val pNextGradePoint: Int,
        /** 服务器时间（上游字符串，原样保留）。 */
        val serverTime: String,
    ) {
        /**
         * 到下一级的进度（0..1）。
         *
         * 与 MD3 _gradeProgress 同口径：cur / next 后夹紧。分母为 0 或负数时
         * 返回 0 而不是 NaN / Infinity —— 进度条控件拿到 NaN 会画出整条满格。
         */
        fun progressToNext(): Float {
            val next = pNextGradePoint
            if (next <= 0) return 0f
            return (pCurrentPoint.toFloat() / next).coerceIn(0f, 1f)
        }
    }

    /** 听歌排行里的一首歌。 */
    data class RankedSong(
        val song: Song,
        /** 云端听歌次数；上游未提供时为 null（UI 只显示排名）。 */
        val playCount: Int?,
    )

    /** 听歌排行（/user/listen）。[failed] 表示请求没成功，不是「没有记录」。 */
    data class ListenRanking(
        /** 0 = 最近一周前 120 首，1 = 全部累计前 120 首。 */
        val type: Int,
        val songs: List<RankedSong>,
        val failed: Boolean = false,
    )

    /** 听歌偏好（/user/preference 的 data）。 */
    data class UserPreference(
        /** 推荐模式：空 = 未设置 / 0 默认 / 1 熟悉 / 2 尝鲜。 */
        val mode: String,
        /** 性别 id：空 = 未设置 / 1 女 / 2 男。 */
        val gender: String,
        /** 年龄段 id（见 MD3 _ageOptions）。 */
        val age: String,
        /** 语言偏好权重（标签 id → 权重），> 50 视为启用。 */
        val lang: Map<String, Int>,
        /** 风格偏好权重，> 50 视为启用。 */
        val style: Map<String, Int>,
        /** 歌曲推荐强度（标签 id → 0-100）：0 屏蔽 / 50 默认 / 100 加大。 */
        val songLang: Map<String, Int>,
    )

    /** 偏好更新的结果。 */
    data class UpdateResult(val ok: Boolean, val message: String)

    /** 月度 VIP 记录里的一条。 */
    data class VipRecordEntry(
        /** 领取日期，已归一化为 yyyy-MM-dd；上游没给或无法解析时为空串。 */
        val day: String,
        /** 会员类型：svip 概念版 / tvip 畅听；上游没给时为空串。 */
        val vipType: String,
    )

    /** 月度 VIP 记录（/youth/month/vip/record）。 */
    data class VipRecordPage(val entries: List<VipRecordEntry>, val failed: Boolean = false)

    /** 已购单曲：能直接进播放流程的 [Song] + 展示用元信息。 */
    data class PurchasedSong(
        val song: Song,
        /** 价格文案（上游有就带；没有为空串）。 */
        val price: String,
        /** 购买时间原文（上游有就带；没有为空串）。 */
        val boughtAt: String,
    )

    /** 已购专辑。 */
    data class PurchasedAlbum(
        val albumId: String,
        val name: String,
        val singer: String,
        val coverUrl: String?,
    )

    /**
     * 已购列表的一页（单曲与专辑共用）。
     *
     * [total] 为 0 表示上游没给总数，此时 [hasMore] 恒 false —— 退化为「无更多」，
     * 不再无限加载（与 MD3 PurchasedList.hasMore 同口径）。
     */
    data class PurchasedPage<T>(
        val items: List<T>,
        val total: Int,
        val failed: Boolean = false,
    ) {
        val hasMore: Boolean get() = !failed && total > 0 && items.size < total
    }

    /** 听歌动态里的一条。 */
    data class DynamicEntry(
        /** 动态文案（上游未给时为空串，UI 回退显示用户名）。 */
        val text: String,
        val userName: String,
        val coverUrl: String?,
        /** 时间戳（秒）；上游未给时为 0（UI 不显示时间）。 */
        val timestampSec: Long,
    )

    /** 听歌动态（/youth/dynamic）。 */
    data class Dynamics(val entries: List<DynamicEntry>, val failed: Boolean = false)

    // ------------------------------------------------------------ 网络

    /**
     * 听歌等级 / 经验 / 累计时长。失败返回 null（原因见 [KugouApi.lastError]）。
     *
     * noCache：等级与时长需要实时，绕过 rust apicache 的 2 分钟回放（MD3 同款）。
     */
    fun fetchGrade(): GradeInfo? {
        val g = parseGrade(KugouApi.getRaw("/user/grade/info", noCache = true))
        Diag.info("[$TAG] 等级 → " + (g?.let { "LV.${it.pGrade} 时长${it.dSec}s 成长值${it.pCurrentPoint}/${it.pNextGradePoint}" } ?: "失败：${KugouApi.lastError}"))
        return g
    }

    /** 听歌偏好。失败返回 null。noCache：偏好按账号隔离，缓存键不含 token。 */
    fun fetchPreference(): UserPreference? {
        val p = parsePreference(KugouApi.getRaw("/user/preference", noCache = true))
        Diag.info("[$TAG] 偏好 → " + (p?.let { "mode=${it.mode} gender=${it.gender} age=${it.age} lang=${it.lang.size} style=${it.style.size} songLang=${it.songLang.size}" } ?: "失败：${KugouApi.lastError}"))
        return p
    }

    /**
     * 更新听歌偏好（只提交传入的非 null 字段；空串 = 清除该项，是上游语义）。
     *
     * lang / style / songLang 传 **JSON 字符串**（如 {"1":100}），与 MD3
     * updateUserPreference 同口径。未登录直接返回失败，不发请求（写操作不白跑）。
     */
    fun updatePreference(
        mode: String? = null,
        gender: String? = null,
        age: String? = null,
        lang: String? = null,
        style: String? = null,
        songLang: String? = null,
    ): UpdateResult {
        if (!AuthStore.isLoggedIn) return UpdateResult(ok = false, message = "请先登录")
        val params = LinkedHashMap<String, String>()
        mode?.let { params["mode"] = it }
        gender?.let { params["gender"] = it }
        age?.let { params["age"] = it }
        lang?.let { params["lang"] = it }
        style?.let { params["style"] = it }
        songLang?.let { params["song_lang"] = it }
        if (params.isEmpty()) return UpdateResult(ok = false, message = "偏好没有变化")
        return parseUpdateResult(KugouApi.postRaw("/user/preference/update", params))
    }

    /** 月度 VIP 领取记录（最近 100 条；边车不认 month 参数）。 */
    fun fetchMonthVipRecord(): VipRecordPage {
        val page = parseVipRecord(KugouApi.getRaw("/youth/month/vip/record", noCache = true))
        Diag.info("[$TAG] 月度记录 → " + (if (page.failed) "失败：${KugouApi.lastError}" else "${page.entries.size} 条"))
        return page
    }

    /** 已购单曲（分页）。 */
    fun fetchPurchasedSongs(page: Int = 1, pageSize: Int = PURCHASED_SONG_PAGE_SIZE): PurchasedPage<PurchasedSong> =
        parsePurchasedSongs(
            KugouApi.getRaw(
                "/user/purchased/songs",
                mapOf("page" to page.coerceAtLeast(1).toString(), "pagesize" to pageSize.toString()),
            ),
        )

    /** 已购专辑（分页）。 */
    fun fetchPurchasedAlbums(page: Int = 1, pageSize: Int = PURCHASED_ALBUM_PAGE_SIZE): PurchasedPage<PurchasedAlbum> =
        parsePurchasedAlbums(
            KugouApi.getRaw(
                "/user/purchased/albums",
                mapOf("page" to page.coerceAtLeast(1).toString(), "pagesize" to pageSize.toString()),
            ),
        )

    /**
     * 听歌排行。
     *
     * @param type 0 = 最近一周前 120 首，1 = 全部累计前 120 首（边车 q_num(q, type, 0)）。
     */
    fun fetchListenRanking(type: Int): ListenRanking {
        val r = parseListenRanking(
            KugouApi.getRaw("/user/listen", mapOf("type" to type.toString()), noCache = true),
            type,
        )
        Diag.info("[$TAG] 排行(type=${type}) → " + (if (r.failed) "失败：${KugouApi.lastError}" else "${r.songs.size} 首"))
        return r
    }

    /** 听歌动态。 */
    fun fetchDynamics(): Dynamics {
        val d = parseDynamics(KugouApi.getRaw("/youth/dynamic", noCache = true))
        Diag.info("[$TAG] 动态 → " + (if (d.failed) "失败：${KugouApi.lastError}" else "${d.entries.size} 条"))
        return d
    }

    // ------------------------------------------------------------ 纯解析

    /** 业务是否成功：status 缺失视为成功（部分接口不回），有则必须为 1；error_code 有则必须为 0。 */
    internal fun bizOk(root: Any?): Boolean {
        val obj = JsonLite.asObject(root) ?: return false
        val status = obj["status"]
        if (status != null && JsonLite.asInt(status, -1) != 1) return false
        val err = obj["error_code"] ?: obj["errcode"] ?: obj["err_code"]
        if (err != null && JsonLite.asInt(err, -1) != 0) return false
        return true
    }

    /**
     * 取数据层。MD3 惯例是「data 不是 Map 时退回根节点」（部分接口把字段直接放根上）；
     * 但这里收紧一步：**data 键存在却不是对象**（字符串 / 数组）说明响应结构不对，
     * 按失败处理返回 null —— 否则会从根节点解析出一堆 0，界面把畸形响应当成「等级 0」。
     */
    private fun dataOrRoot(root: Any?): Map<String, Any?>? {
        val obj = JsonLite.asObject(root) ?: return null
        if (obj.containsKey("data")) return JsonLite.asObject(obj["data"])
        return obj
    }

    internal fun parseGrade(root: Any?): GradeInfo? {
        if (!bizOk(root)) return null
        val data = dataOrRoot(root) ?: return null
        fun long(vararg keys: String): Long =
            keys.firstNotNullOfOrNull { k -> data[k]?.let { JsonLite.asLong(it) } } ?: 0L
        fun int(vararg keys: String): Int =
            keys.firstNotNullOfOrNull { k -> data[k]?.let { JsonLite.asInt(it) } } ?: 0
        return GradeInfo(
            dSec = long("d_sec", "dSec"),
            duration = long("duration"),
            pGrade = int("p_grade", "pGrade"),
            pCurrentPoint = int("p_current_point", "pCurrentPoint"),
            pGradePoint = int("p_grade_point", "pGradePoint"),
            pNextGrade = int("p_next_grade", "pNextGrade"),
            pNextGradePoint = int("p_next_grade_point", "pNextGradePoint"),
            serverTime = KugouApi.firstString(data, "servertime", "serverTime").orEmpty(),
        )
    }

    internal fun parsePreference(root: Any?): UserPreference? {
        if (!bizOk(root)) return null
        val data = dataOrRoot(root) ?: return null
        return UserPreference(
            mode = KugouApi.firstString(data, "mode").orEmpty(),
            gender = KugouApi.firstString(data, "gender").orEmpty(),
            age = KugouApi.firstString(data, "age").orEmpty(),
            lang = parseWeightMap(data["lang"]),
            style = parseWeightMap(data["style"]),
            songLang = parseWeightMap(data["song_lang"]),
        )
    }

    /**
     * 解析 {标签id:权重}：上游给的是 **JSON 字符串**（MD3 实测），也可能直接是对象。
     * 非 JSON / 非对象 → 空 map；值不是数字 → 跳过该键（不猜）。
     */
    internal fun parseWeightMap(raw: Any?): Map<String, Int> {
        val decoded = when (raw) {
            is String -> if (raw.isBlank()) return emptyMap() else runCatching { JsonLite.parse(raw) }.getOrNull()
            else -> raw
        }
        val obj = JsonLite.asObject(decoded) ?: return emptyMap()
        val out = LinkedHashMap<String, Int>()
        obj.forEach { (k, v) ->
            if (v == null) return@forEach
            // 与 MD3 _coerceWeightMap 同口径：数字直接取整；字符串必须能整体解析成整数
            val n = (v as? Number)?.toInt() ?: JsonLite.asString(v)?.trim()?.toIntOrNull() ?: return@forEach
            out[k] = n
        }
        return out
    }

    internal fun parseUpdateResult(root: Any?): UpdateResult {
        if (root == null) return UpdateResult(false, KugouApi.lastError ?: "保存失败，请稍后重试")
        if (!bizOk(root)) {
            val obj = JsonLite.asObject(root)
            val msg = KugouApi.firstString(obj ?: emptyMap(), "error_msg", "msg", "message", "error")
            return UpdateResult(false, msg ?: "保存失败")
        }
        return UpdateResult(true, "偏好已更新")
    }

    internal fun parseVipRecord(root: Any?): VipRecordPage {
        if (root == null || !bizOk(root)) return VipRecordPage(emptyList(), failed = true)
        // 列表位置多候选：data.list（实测）/ data.record_list（兜底）/ 根级 list
        val data = JsonLite.asObject(JsonLite.dig(root, "data"))
        val rootObj = JsonLite.asObject(root)
        val arr = JsonLite.asArray(data?.get("list"))
            ?: JsonLite.asArray(data?.get("record_list"))
            ?: JsonLite.asArray(rootObj?.get("list"))
            ?: return VipRecordPage(emptyList(), failed = true)
        val entries = arr.mapNotNull { item ->
            val obj = JsonLite.asObject(item) ?: return@mapNotNull null
            // 没有可识别日期的条目无法落到日历上，丢弃（MD3 同口径：dm == null → continue）
            val day = normalizeDate(JsonLite.asString(obj["day"])) ?: return@mapNotNull null
            VipRecordEntry(day = day, vipType = JsonLite.asString(obj["vip_type"]).orEmpty())
        }
        return VipRecordPage(entries)
    }

    /**
     * 日期归一化 → yyyy-MM-dd。
     *
     * 接受：2026-06-07 / 2026/6/7 / 秒级或毫秒级时间戳（纯数字且 > 1e9 视为时间戳，
     * 与 MD3 day > 1000000000 同判据）。其余返回 null。
     * 用系统时区换算时间戳：与 MD3 DateTime.fromMillisecondsSinceEpoch（本地时区）一致。
     */
    internal fun normalizeDate(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        s.toLongOrNull()?.let { n ->
            if (n > 1_000_000_000L) {
                val ms = if (n > 10_000_000_000_000L) n else n * 1000L
                val d = runCatching {
                    java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                }.getOrNull()
                return d?.toString()
            }
            return null
        }
        val m = DATE_RE.find(s) ?: return null
        val year = m.groupValues[1].toIntOrNull() ?: return null
        val month = m.groupValues[2].toIntOrNull() ?: return null
        val day = m.groupValues[3].toIntOrNull() ?: return null
        if (month !in 1..12 || day !in 1..31) return null
        return runCatching { java.time.LocalDate.of(year, month, day).toString() }.getOrNull()
    }

    /** 在 data（或根）下按候选键找条目数组；null 表示没找到。 */
    private fun findArray(root: Any?, vararg keys: String): List<Any?>? {
        // data 直接是数组（MD3 purchasedGoodsList）
        JsonLite.asArray(JsonLite.dig(root, "data"))?.let { return it }
        val scopes = listOfNotNull(JsonLite.asObject(JsonLite.dig(root, "data")), JsonLite.asObject(root))
        for (scope in scopes) for (k in keys) JsonLite.asArray(scope[k])?.let { return it }
        return null
    }

    /** 取第一个正整数（total / count / total_count），0 = 没有。 */
    private fun firstPositiveInt(vararg values: Any?): Int =
        values.firstNotNullOfOrNull { v -> v?.let { JsonLite.asInt(it) }?.takeIf { it > 0 } } ?: 0

    internal fun parsePurchasedSongs(root: Any?): PurchasedPage<PurchasedSong> {
        if (root == null || !bizOk(root)) return PurchasedPage(emptyList(), 0, failed = true)
        val arr = findArray(root, "goods", "info", "audio_list", "list", "songs")
            ?: return PurchasedPage(emptyList(), 0, failed = true)
        val data = JsonLite.asObject(JsonLite.dig(root, "data"))
        val rootObj = JsonLite.asObject(root)
        val total = firstPositiveInt(data?.get("total"), data?.get("count"), data?.get("total_count"))
            .takeIf { it > 0 }
            ?: firstPositiveInt(rootObj?.get("total"), rootObj?.get("count"))
        val items = arr.mapNotNull { item -> JsonLite.asObject(item)?.let { parsePurchasedSong(it) } }
        return PurchasedPage(items, total)
    }

    /** 单条已购单曲；取不到 hash 返回 null（不留空 id 脏数据，MD3 同口径）。 */
    private fun parsePurchasedSong(obj: Map<String, Any?>): PurchasedSong? {
        val audio = JsonLite.asObject(obj["audio_info"]) ?: emptyMap()
        val hash = KugouApi.firstString(audio, "hash", "hash_128", "hash_320", "hash_high", "hash_flac")
            ?: KugouApi.firstString(obj, "hash", "fileHash", "FileHash")
            ?: return null
        val title = KugouApi.firstString(obj, "songname", "audio_name", "name", "FileName") ?: "未知歌曲"
        val singer = KugouApi.firstString(obj, "author_name", "singername", "artist_name")
            ?: KugouApi.firstString(audio, "author_name")
            ?: "未知歌手"
        val album = KugouApi.firstString(audio, "album_name") ?: KugouApi.firstString(obj, "album_name") ?: ""
        // audio_info.duration 与其余候选都是毫秒
        val durationMs = firstPositiveInt(audio["duration"], obj["duration"], obj["time_length"])
        val albumId = KugouApi.firstString(audio, "album_id") ?: KugouApi.firstString(obj, "album_id") ?: ""
        val albumAudioId = KugouApi.firstString(obj, "album_audio_id", "good_scid", "mixsongid") ?: ""
        val cover = normalizeCover(
            KugouApi.firstString(obj, "album_cover") ?: KugouApi.firstString(audio, "album_cover")
                ?: KugouApi.firstString(obj, "cover", "sizable_cover", "img", "imgurl"),
        )
        return PurchasedSong(
            song = Song(
                fileName = if (singer.isBlank()) title else "$singer - $title",
                title = title,
                singer = singer,
                hash = hash,
                durationSec = durationMs / 1000,
                imageUrl = cover,
                fileSize = 0L,
                payType = 0,
                albumName = album,
                albumAudioId = albumAudioId,
                albumId = albumId,
                mixSongId = KugouApi.firstString(obj, "mixsongid") ?: "",
            ),
            price = KugouApi.firstString(obj, "price", "pay_price", "amount") ?: "",
            boughtAt = KugouApi.firstString(obj, "buy_time", "create_time", "purchase_time") ?: "",
        )
    }

    internal fun parsePurchasedAlbums(root: Any?): PurchasedPage<PurchasedAlbum> {
        if (root == null || !bizOk(root)) return PurchasedPage(emptyList(), 0, failed = true)
        val arr = findArray(root, "goods", "info", "albums", "album_list", "list")
            ?: return PurchasedPage(emptyList(), 0, failed = true)
        val data = JsonLite.asObject(JsonLite.dig(root, "data"))
        val total = firstPositiveInt(data?.get("total"), data?.get("count"), data?.get("total_count"))
        val items = arr.mapNotNull { item ->
            val obj = JsonLite.asObject(item) ?: return@mapNotNull null
            val albumId = KugouApi.firstString(obj, "album_id", "albumid", "AlbumID", "id") ?: return@mapNotNull null
            PurchasedAlbum(
                albumId = albumId,
                name = KugouApi.firstString(obj, "album_name", "albumname", "AlbumName", "name") ?: "未知专辑",
                singer = KugouApi.firstString(obj, "singer_name", "singerName", "singername", "artist_name", "author_name") ?: "",
                coverUrl = normalizeCover(KugouApi.firstString(obj, "cover", "album_cover", "sizable_cover", "img", "imgurl", "pic")),
            )
        }
        return PurchasedPage(items, total)
    }

    /** 封面归一化（MD3 purchased_parser._cover 同口径）：{size} → 400；// 开头补 https。 */
    internal fun normalizeCover(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        val sized = s.replace("{size}", "400")
        return if (sized.startsWith("//")) "https:" + sized else sized
    }

    internal fun parseListenRanking(root: Any?, type: Int): ListenRanking {
        if (root == null || !bizOk(root)) return ListenRanking(type, emptyList(), failed = true)
        val arr = findArray(root, "lists", "info", "list", "songs", "data", "items")
            ?: return ListenRanking(type, emptyList(), failed = true)
        return ListenRanking(type, arr.mapNotNull { parseRankedSong(it) })
    }

    /**
     * 单条排行 → [RankedSong]。
     *
     * 歌曲字段可能在条目本身，也可能包在 info / song / data / base 里
     * （/user/history 的条目就是包在 info 里）；次数在**条目层**（不在内层）。
     */
    private fun parseRankedSong(item: Any?): RankedSong? {
        val entry = JsonLite.asObject(item) ?: return null
        val inner = listOf("info", "song", "data", "base")
            .firstNotNullOfOrNull { JsonLite.asObject(entry[it]) }
        val songMap = if (inner != null && KugouApi.firstString(inner, "hash", "Hash", "album_audio_id") != null) inner else entry
        val hash = KugouApi.firstString(songMap, "hash", "Hash", "FileHash") ?: return null
        // 次数候选（MD3 _listenItemPlayCount）：> 0 才算有
        val playCount = listOf("listen_count", "count", "play_count", "playcount", "score", "pc")
            .firstNotNullOfOrNull { k -> entry[k]?.let { JsonLite.asInt(it) }?.takeIf { it > 0 } }
        return RankedSong(songFromMap(songMap, hash), playCount)
    }

    /** 把酷狗各口径的歌曲字段归一成 [Song]（搜索 / 歌单 / 榜单 / 听歌记录字段名不一）。 */
    private fun songFromMap(obj: Map<String, Any?>, hash: String): Song {
        var singer = KugouApi.firstString(obj, "singername", "author_name", "singer_name", "SingerName", "artist_name") ?: ""
        val rawName = KugouApi.firstString(obj, "songname", "song_name", "SongName", "name", "filename", "FileName", "audio_name")
        // 「歌手 - 歌名.mp3」形态：拆出歌手与歌名（与 KugouApi.splitCompositeName 同款语义，内联以免依赖私有函数）。
        // 实机样本只有 filename 没有 singername，歌手必须从文件名拆出来，否则整列歌手为空。
        var title = rawName ?: ""
        if (title.contains(" - ")) {
            val parts = title.split(" - ", limit = 2)
            val lhs = parts[0].trim()
            val rhs = parts[1].trim()
            if (singer.isBlank()) singer = lhs
            if (singer.isBlank() || lhs == singer) title = rhs
        }
        title = title.replace(Regex("\\.[A-Za-z0-9]{2,5}$"), "").trim()
        val durationMs = firstPositiveInt(obj["timelen"], obj["time_length"], obj["duration"])
        return Song(
            fileName = if (singer.isBlank()) title else "$singer - $title",
            title = title,
            singer = singer,
            hash = hash,
            durationSec = durationMs / 1000,
            imageUrl = normalizeCover(KugouApi.firstString(obj, "cover", "img", "imgurl", "sizable_cover", "album_cover")),
            fileSize = 0L,
            payType = 0,
            albumName = KugouApi.firstString(obj, "album_name") ?: "",
            albumAudioId = KugouApi.firstString(obj, "album_audio_id", "mixsongid", "MixSongID") ?: "",
            albumId = KugouApi.firstString(obj, "album_id") ?: "",
            mixSongId = KugouApi.firstString(obj, "mixsongid", "MixSongID") ?: "",
        )
    }

    internal fun parseDynamics(root: Any?): Dynamics {
        if (root == null || !bizOk(root)) return Dynamics(emptyList(), failed = true)
        val arr = findArray(root, "list", "info", "dynamic_list", "items")
            ?: return Dynamics(emptyList(), failed = true)
        val entries = arr.mapNotNull { item ->
            val obj = JsonLite.asObject(item) ?: return@mapNotNull null
            val user = JsonLite.asObject(obj["user_info"])
            val text = KugouApi.firstString(obj, "content", "text", "msg", "desc", "title") ?: ""
            val userName = KugouApi.firstString(obj, "nickname", "nick_name", "user_name", "username")
                ?: user?.let { KugouApi.firstString(it, "nickname", "nick_name") }
                ?: ""
            val cover = normalizeCover(
                KugouApi.firstString(obj, "avatar", "avatar_url", "user_avatar", "cover", "img")
                    ?: user?.let { KugouApi.firstString(it, "avatar", "avatar_url") },
            )
            // 时间戳归一到秒：> 1e10 视为毫秒（MD3 _listenItemTimestampSec 同判据）
            val ts = listOf("create_time", "add_time", "timestamp", "time", "create_at", "pub_time")
                .firstNotNullOfOrNull { k -> obj[k]?.let { JsonLite.asLong(it) }?.takeIf { it > 0L } }
                ?: 0L
            val tsSec = if (ts > 10_000_000_000L) ts / 1000L else ts
            // 全空条目没有可展示内容 → 丢弃
            if (text.isBlank() && userName.isBlank() && cover == null) return@mapNotNull null
            DynamicEntry(text = text, userName = userName, coverUrl = cover, timestampSec = tsSec)
        }
        return Dynamics(entries)
    }

    private val DATE_RE = Regex("(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})$")
}
