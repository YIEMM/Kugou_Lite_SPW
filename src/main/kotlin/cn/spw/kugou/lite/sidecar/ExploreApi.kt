package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 探索类接口：播放历史 / 歌手扩展 / 每日推荐历史 / 风格推荐。
 *
 * ## 实测口径（2026-11-07，规格附录字段矩阵）
 *
 * - `/user/history`：`data.songs[]`（每条 `ot` = unix 秒 + `info{…}`），
 *   `data.has_more`。**返回顺序不是时间序**，这里按 `ot` 降序重排后再按
 *   本地日期分组——用户看到的是「今天 / 昨天 / …」而不是乱序。
 *   `info.timelen` 是**毫秒**，转成秒。
 *   **翻页靠 `bp` 游标**（下一页游标见 [historyNextBp]）：边车 `handle_history`
 *   只转发 userid/token/bp，`page`/`pagesize` 会被丢弃。
 * - `/artist/detail`：`data`（author_name/author_id/sizable_avatar/album_count/
 *   song_count/fansnums/intro/user_status）。
 * - `/artist/albums`：`data[]` + **顶层** `total`。
 * - `/artist/follow|unfollow`：请求成功但 `user_status` 不回变（裁决 R3）→
 *   状态由 UI 层乐观维护，本对象只负责发请求。
 * - `/everyday/history`：`data.lists[]`（date=YYYYMMDD / history_title / song_list[]）。
 * - `/everyday/style/recommend?tagid=`：`data.song_list[]`（time_length 是**秒**）。
 *
 * 歌曲条目字段在 style/recommend 与 everyday/history 里完全一致，
 * 与 `SearchApi` 用的别名不同，所以这里单独解析（不硬塞进 KugouApi.parseSong）。
 */
object ExploreApi {

    private const val TAG = "explore"

    /** 播放历史的一天（按本地时区分组）。 */
    data class HistoryDay(val dateKey: String, val label: String, val songs: List<Song>)

    /** 播放历史的一条记录：`ot` = 播放时刻（unix 秒）。 */
    data class HistoryEntry(val ot: Long, val song: Song)

    /**
     * 播放历史的一页（游标翻页）。
     *
     * [failed] = 这次请求根本没成功（网络 / 边车 / 登录态），**不是空页**：
     * 空页要判到底，失败页要保留旧数据、游标不前进等重试——两者不能混。
     */
    data class HistoryPage(
        val entries: List<HistoryEntry>,
        val nextBp: String?,
        val failed: Boolean,
    )

    /** 歌手详情（数字概览 + 关注状态）。 */
    data class ArtistDetail(
        val id: String,
        val name: String,
        val avatarUrl: String?,
        val albumCount: Int,
        val songCount: Int,
        val fansNums: Long,
        val intro: String?,
        val userStatus: Int,
    )

    /**
     * 歌手专辑分页（total 在顶层，不在 data 里）。
     *
     * [failed] = 这次请求根本没成功（网络 / 边车 / 登录态），**不是空页**；
     * 口径同 [HistoryPage.failed] 与 `KugouApi.SongPage.failed`。
     */
    data class AlbumPage(val total: Int, val items: List<AlbumBrief>, val failed: Boolean = false)

    /** 每日推荐历史的一天。 */
    data class EverydayDay(val dateKey: String, val title: String, val songs: List<Song>)

    // ------------------------------------------------------------ 网络

    /**
     * 播放历史的一页（游标翻页）。
     *
     * ## 为什么是 bp 不是 page
     *
     * 边车 `handle_history` 只转发 `userid/token/bp`——旧实现传的 `page`/`pagesize`
     * 在边车就被丢弃，所以永远只拿到第一页。下一页游标取自上一页响应
     * （[historyNextBp]）。首页不带 `bp`：与旧实现的请求在上游层面等价，只是去掉了
     * 边车本来就会丢弃的 `page`/`pagesize`。边车 apicache 按 URL 缓存，所以升级后
     * 首屏会 miss 一次，无害。
     *
     * ## 首页绕过缓存（2026-12-12）
     *
     * 播完的歌由 [KugouApi.uploadPlayHistory] 上报。首页请求不带 `bp`，URL 恒定，
     * 会命中边车 2 分钟的缓存 —— 于是「刚播完 → 打开播放历史」看不到刚才那首，
     * 要等缓存过期（交接文档实测：14:10:45 上传，14:11:46 刷新仍看不到）。
     * 所以首页带 `noCache`；翻页的 URL 每次游标都不同，照常吃缓存。
     *
     * @param bp 下一页游标；null / 空 = 第一页
     * @return 无响应时 [HistoryPage.failed]（**不是空页**），调用方据此保留旧数据、提示重试
     */
    fun historyPage(bp: String? = null): HistoryPage {
        val cursor = bp?.takeIf { it.isNotBlank() }
        val params = cursor?.let { mapOf("bp" to it) } ?: emptyMap()
        val root = KugouApi.getRaw("/user/history", params, noCache = cursor == null)
        if (root == null) {
            // R22：失败必须可诊断。在请求现场记（此刻 lastError 最准），不当空页
            Diag.warn(TAG, "播放历史 bp=${bp ?: "首页"} 请求无响应：${KugouApi.lastError}")
            return HistoryPage(emptyList(), nextBp = null, failed = true)
        }
        val page = parseHistoryPage(root)
        Diag.info(TAG, "播放历史 bp=${bp ?: "首页"} → ${page.entries.size} 条（nextBp=${page.nextBp ?: "无"}）")
        return page
    }

    /** 歌手详情。 */
    fun artistDetail(id: String): ArtistDetail? =
        parseArtistDetail(KugouApi.getRaw("/artist/detail", mapOf("id" to id)))

    /** 歌手专辑列表。无响应时 [AlbumPage.failed]（**不是空页**），调用方据此提示而不是显示「暂无专辑」。 */
    fun artistAlbums(id: String, page: Int = 1, pageSize: Int = 30): AlbumPage {
        val root = KugouApi.getRaw(
            "/artist/albums",
            mapOf("id" to id, "page" to page.toString(), "pagesize" to pageSize.toString()),
        )
        if (root == null) {
            // R22：失败必须可诊断。在请求现场记（此刻 lastError 最准），不当空页；原因经脱敏再进日志。
            Diag.warn(TAG, "歌手专辑 id=$id 第 $page 页 请求无响应：${KugouApi.redactForLog(KugouApi.lastError ?: "未知原因")}")
        }
        return parseArtistAlbums(root)
    }

    /**
     * 关注歌手。返回上游受理结果（true = status 1）。
     *
     * 写请求一律 `noCache`（2026-12-12）：边车缓存不分读写、按 URL 回放 2 分钟，
     * 「关注 → 取关 → 再关注」的第三次不打缓存就会被直接回放成上一次的回包。
     */
    fun follow(id: String): Boolean {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return false
        }
        val root = KugouApi.getRaw("/artist/follow", mapOf("id" to id), noCache = true) ?: return false
        val ok = JsonLite.asInt(JsonLite.dig(root, "status")) == 1
        Diag.info(TAG, "关注歌手 $id 受理=$ok")
        return ok
    }

    /** 取关歌手（同样绕过缓存，见 [follow]）。 */
    fun unfollow(id: String): Boolean {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return false
        }
        val root = KugouApi.getRaw("/artist/unfollow", mapOf("id" to id), noCache = true) ?: return false
        val ok = JsonLite.asInt(JsonLite.dig(root, "status")) == 1
        Diag.info(TAG, "取关歌手 $id 受理=$ok")
        return ok
    }

    /** 已关注歌手条目（`/user/follow`）。 */
    data class FollowedArtist(
        val id: String,
        val name: String,
        val avatarTemplate: String?,
        val fansCount: Long = 0L,
    ) {
        fun avatarUrl(px: Int = 240): String? {
            val u = avatarTemplate?.trim()?.takeIf { it.isNotBlank() } ?: return null
            return u.replace("{size}", px.toString())
        }
    }

    /** 已关注歌手列表结果。 */
    data class FollowedArtistsResult(
        val artists: List<FollowedArtist>,
        val failed: Boolean = false,
    )

    /** 获取当前登录用户关注的歌手列表（`/user/follow`）。 */
    fun userFollowedArtists(page: Int = 1, pageSize: Int = 100): FollowedArtistsResult {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return FollowedArtistsResult(emptyList(), failed = true)
        }
        val root = KugouApi.getRaw(
            "/user/follow",
            mapOf("page" to page.toString(), "pagesize" to pageSize.toString()),
        ) ?: return FollowedArtistsResult(emptyList(), failed = true)
        val arr = JsonLite.asArray(JsonLite.dig(root, "data", "lists"))
            ?: JsonLite.asArray(JsonLite.dig(root, "data", "info"))
            ?: JsonLite.asArray(JsonLite.dig(root, "data"))
            ?: return FollowedArtistsResult(emptyList(), failed = false)
        val seen = HashSet<String>()
        val result = ArrayList<FollowedArtist>(arr.size)
        for (raw in arr) {
            val obj = JsonLite.asObject(raw) ?: continue
            val singerId = KugouApi.firstString(obj, "singerid", "singer_id", "author_id")
                ?.takeIf { it.isNotBlank() && it != "0" }
                ?: continue
            if (!seen.add(singerId)) continue
            val name = KugouApi.firstString(obj, "nickname", "author_name", "singername", "name")
                ?: continue
            val avatar = KugouApi.firstString(obj, "pic", "k_pic", "avatar", "imgurl", "sizable_avatar")
            val fans = KugouApi.firstLong(obj, "fans_count", "fanscount", "fans")
            result.add(FollowedArtist(id = singerId, name = name, avatarTemplate = avatar, fansCount = fans))
        }
        Diag.info(TAG, "关注歌手第 $page 页 → ${result.size} 位")
        return FollowedArtistsResult(result, failed = false)
    }

    /** 每日推荐历史（按接口给定顺序，已是新→旧）。 */
    fun everydayHistory(): List<EverydayDay> =
        parseEverydayHistory(KugouApi.getRaw("/everyday/history"))

    /** 风格推荐（tagid 如 S14=华语流行）。 */
    fun styleRecommend(tagId: String): List<Song> =
        parseStyleRecommend(KugouApi.getRaw("/everyday/style/recommend", mapOf("tagid" to tagId)))

    // ------------------------------------------------------------ 纯解析

    /** 播放历史整表（单页口径）：条目按 `ot` 降序 + 本地日期分组。委托 [parseHistoryPage] + [groupHistoryDays]。 */
    internal fun parseHistory(root: Any?): List<HistoryDay> {
        val days = groupHistoryDays(parseHistoryPage(root).entries)
        Diag.info(TAG, "播放历史 → ${days.size} 天 / ${days.sumOf { it.songs.size }} 首")
        return days
    }

    /** 下一页游标可能落在的键，按优先级排列（上游 MD3 kugou_models.dart 同序）。 */
    private val HISTORY_BP_KEYS = listOf("bp", "next_bp", "nextBp", "cursor")

    /**
     * 提取下一页游标：先看 `data` 内、再看响应顶层；每层按 bp / next_bp / nextBp / cursor
     * 的顺序取第一个「非空且不为 "0"」的值，都没有 = 没有下一页。
     *
     * 为什么不信 `has_more`：它只说明「服务端还有」，但边车只认 `bp`——没有游标就无从翻页。
     * 取值走 [JsonLite.asString]：游标可能是数字，直接 toString 会把整数变成科学计数法。
     */
    internal fun historyNextBp(root: Any?): String? {
        val top = JsonLite.asObject(root) ?: return null
        val containers = listOfNotNull(JsonLite.asObject(top["data"]), top)
        for (container in containers) {
            for (key in HISTORY_BP_KEYS) {
                val value = JsonLite.asString(container[key])?.trim() ?: continue
                if (value.isNotEmpty() && value != "0") return value
            }
        }
        return null
    }

    /**
     * 解析播放历史的一页：条目按 `ot` 降序（服务端不保证时间序）+ 下一页游标。
     *
     * `root == null`（[KugouApi.getRaw] 无响应）→ [HistoryPage.failed]。
     * 不能当成空页：空页意味着「到底了」，而失败页要保留旧数据、游标不前进等重试
     * （收藏分页在同类问题上栽过——失败被当空页，后面的页永远拉不到）。
     *
     * **空页即到底**：解析后没有条目就不带游标，哪怕响应里给了非零的 `bp`。
     * 空页是「到底」的唯一无条件信号——服务端若回「空列表 + 新游标」，照搬游标会让
     * 触底自动翻页无人值守地连打到页数上限（上游 MD3 listen_stats_provider.dart
     * 有同款守卫；与 ArtistPaging / FavoritePaging 的「空批即停」同口径）。
     */
    internal fun parseHistoryPage(root: Any?): HistoryPage {
        if (root == null) return HistoryPage(emptyList(), nextBp = null, failed = true)
        val data = JsonLite.asObject(JsonLite.dig(root, "data"))
        val raw = JsonLite.asArray(data?.get("songs")).orEmpty()

        val entries = raw.mapNotNull { item ->
            val obj = JsonLite.asObject(item) ?: return@mapNotNull null
            val ot = JsonLite.asLong(obj["ot"])
            val info = JsonLite.asObject(obj["info"]) ?: return@mapNotNull null
            val song = parseSongEntry(info) ?: return@mapNotNull null
            if (ot <= 0) return@mapNotNull null
            HistoryEntry(ot, song)
        }.sortedByDescending { it.ot } // 页内按时间降序；跨页的整体重排在 groupHistoryDays

        // 空页即到底（见上方 KDoc）：「空」按解析后的条目算，整页都是脏条目同样算到底
        return HistoryPage(entries, if (entries.isEmpty()) null else historyNextBp(root), failed = false)
    }

    /**
     * 按本地日期分组。**先整体按 `ot` 降序重排**再分组：翻页后的条目来自多页合并，
     * 第 2 页可能含与第 1 页末尾同一天的记录——直接拼接各页自己的分组会让同一天
     * 出现两次、顺序错乱，所以分组只认「重排后的扁平条目」。
     */
    internal fun groupHistoryDays(entries: List<HistoryEntry>): List<HistoryDay> {
        if (entries.isEmpty()) return emptyList()

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val out = ArrayList<HistoryDay>()
        var currentKey: String? = null
        var bucket = ArrayList<Song>()
        var bucketDate: LocalDate? = null

        fun flush() {
            if (bucket.isNotEmpty()) {
                out.add(HistoryDay(dateKey = currentKey ?: "", label = dayLabel(bucketDate, today), songs = bucket.toList()))
            }
        }

        for (e in entries.sortedByDescending { it.ot }) { // 稳定排序：同 ot 的相对顺序不变
            val date = Instant.ofEpochSecond(e.ot).atZone(zone).toLocalDate()
            val key = date.toString()
            if (key != currentKey) {
                flush()
                currentKey = key
                bucket = ArrayList()
                bucketDate = date
            }
            bucket.add(e.song)
        }
        flush()
        return out
    }

    /** 「今天」「昨天」「M月d日」——按本地日期算，跨天边界用它而不是字符串比较。 */
    internal fun dayLabel(date: LocalDate?, today: LocalDate): String {
        if (date == null) return ""
        val diff = java.time.temporal.ChronoUnit.DAYS.between(date, today)
        return when (diff) {
            0L -> "今天"
            1L -> "昨天"
            2L -> "前天"
            else -> "${date.monthValue}月${date.dayOfMonth}日"
        }
    }

    internal fun parseArtistDetail(root: Any?): ArtistDetail? {
        val d = JsonLite.asObject(JsonLite.dig(root, "data")) ?: return null
        val name = JsonLite.asString(d["author_name"]) ?: return null
        val id = JsonLite.asString(d["author_id"]) ?: ""
        return ArtistDetail(
            id = id,
            name = name,
            avatarUrl = JsonLite.asString(d["sizable_avatar"]),
            albumCount = JsonLite.asInt(d["album_count"]),
            songCount = JsonLite.asInt(d["song_count"]),
            fansNums = JsonLite.asLong(d["fansnums"]),
            intro = JsonLite.asString(d["intro"]),
            userStatus = JsonLite.asInt(d["user_status"]),
        )
    }

    internal fun parseArtistAlbums(root: Any?): AlbumPage {
        // 无响应 = 请求失败，不是「该歌手没有专辑」（2026-12-13）：与 [parseHistoryPage] 同一口径。
        if (root == null) return AlbumPage(0, emptyList(), failed = true)
        val total = JsonLite.asInt(JsonLite.dig(root, "total"))
        val items = JsonLite.asArray(JsonLite.dig(root, "data")).orEmpty().mapNotNull { item ->
            val obj = JsonLite.asObject(item) ?: return@mapNotNull null
            val name = JsonLite.asString(obj["album_name"]) ?: return@mapNotNull null
            AlbumBrief(
                id = JsonLite.asString(obj["album_id"]) ?: "",
                name = name,
                artist = JsonLite.asString(obj["author_name"]) ?: "",
                coverUrl = JsonLite.asString(obj["sizable_cover"]),
            )
        }
        return AlbumPage(total, items)
    }

    internal fun parseEverydayHistory(root: Any?): List<EverydayDay> {
        val lists = JsonLite.asArray(JsonLite.dig(root, "data", "lists")) ?: return emptyList()
        return lists.mapNotNull { item ->
            val obj = JsonLite.asObject(item) ?: return@mapNotNull null
            val dateKey = JsonLite.asString(obj["date"]) ?: return@mapNotNull null
            val title = JsonLite.asString(obj["history_title"]) ?: dateKey
            val songs = JsonLite.asArray(obj["song_list"]).orEmpty().mapNotNull { s ->
                JsonLite.asObject(s)?.let { parseSongEntry(it) }
            }
            EverydayDay(dateKey = dateKey, title = title, songs = songs)
        }
    }

    internal fun parseStyleRecommend(root: Any?): List<Song> {
        val list = JsonLite.asArray(JsonLite.dig(root, "data", "song_list")) ?: return emptyList()
        return list.mapNotNull { s -> JsonLite.asObject(s)?.let { parseSongEntry(it) } }
    }

    /**
     * 解析歌曲条目。
     *
     * ⚠️ 同一首曲在两类接口里**字段名不同**（实测）：
     *
     * | 字段 | `/user/history` 的 `info` | `/everyday/…`、`/artist/…` |
     * |---|---|---|
     * | 歌名 | `name` | `songname` |
     * | 歌手 | `singername` | `author_name` |
     * | 时长 | `timelen`（**毫秒**） | `time_length`（**秒**） |
     * | 封面 | `cover` | `sizable_cover` |
     *
     * 因此这里按「先 A 后 B」依次回退，并且**时长单独判定**：
     * 一个 281000 的 `timelen` 绝不能当成 281000 秒。
     */
    internal fun parseSongEntry(obj: Map<String, Any?>): Song? {
        val title = JsonLite.asString(obj["songname"])
            ?: JsonLite.asString(obj["name"])
            ?: return null
        val hash = JsonLite.asString(obj["hash"]) ?: ""
        // 取流键的别名与 KugouApi.parseSong 同一套：有的接口不给 album_audio_id、只给 mixsongid
        val albumAudioId = JsonLite.asString(obj["album_audio_id"])
            ?: JsonLite.asString(obj["albumAudioId"])
            ?: JsonLite.asString(obj["mixsongid"])
            ?: JsonLite.asString(obj["MixSongID"])
            ?: ""

        // 两个取流键都没有 => 这首歌点不了，不要放进列表（与 KugouApi.parseSong 同一口径）：
        // streamUrl 对它只会报「缺少取流标识」，留在列表里是点了没反应的死条目。
        // 以前这里照收不误（BugProbeTest probe10 锁的就是两套解析口径不一致，2026-12-12 翻转）。
        if (hash.isBlank() && albumAudioId.isBlank()) return null

        // 时长：time_length 是秒；timelen 是毫秒，需要 /1000。
        //
        // 判定必须看**值是否可用**而不是「键是否存在」（N20）：
        // 上游常给 `time_length: ""`，asInt("")==0 会把后面有效的
        // 毫秒字段整条挡住，导致播放历史整页时长 `--:--`。
        val durationSec = when {
            JsonLite.asInt(obj["time_length"]) > 0 -> JsonLite.asInt(obj["time_length"])
            JsonLite.asLong(obj["timelen"]) > 0L ->
                (JsonLite.asLong(obj["timelen"]) / 1000L).toInt()
            else -> 0
        }

        return Song(
            fileName = JsonLite.asString(obj["filename"]) ?: title,
            title = title,
            singer = JsonLite.asString(obj["author_name"])
                ?: JsonLite.asString(obj["singername"])
                ?: "",
            hash = hash,
            durationSec = durationSec,
            imageUrl = JsonLite.asString(obj["sizable_cover"])
                ?: JsonLite.asString(obj["cover"]),
            fileSize = JsonLite.asLong(obj["file_size"]),
            payType = JsonLite.asInt(obj["pay_type"]),
            albumName = JsonLite.asString(obj["album_name"]),
            albumAudioId = albumAudioId,
            albumId = JsonLite.asString(obj["album_id"]) ?: "",
            mixSongId = JsonLite.asString(obj["mixsongid"]) ?: "",
        )
    }
}
