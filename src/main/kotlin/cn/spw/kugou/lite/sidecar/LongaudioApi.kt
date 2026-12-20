package cn.spw.kugou.lite.sidecar

/**
 * 有声书 / 长音频（第二阶段 T-H）。
 *
 * ## 数据来源与字段口径
 *
 * 全部走 rust 边车已注册的路由（sidecar/rust/src/modules/longaudio.rs 与
 * search_mixed.rs，纯透传，无字段加工）；本文件只做 KugouApi.getRaw 调用 + 纯解析。
 *
 * 各端点在响应里的位置（与 MD3 kugou_provider.dart L3092-3350 逐一对齐）：
 *
 * - daily/recommend：data.list / info / albums（data 不是对象时取根本身），不分页
 * - rank/recommend：data[] 每项的 albums[]（data 是对象时取 list / info），不分页
 * - vip / week recommend：data.list / info（data 不是对象时取根本身），不分页
 * - tag/list：data[0].son[]（tag_id / tag_name），不分页
 * - album/list：data.data_list[] + data.is_end（1 = 到底）
 * - album/detail：data[0]（请求体 fields 指定了 album_name / intro / author_name 等）
 * - album/audios：data[]（或 data.audios / list / audio_list）；原始条数 >= pagesize 则还有下一页
 * - search/audiobook：data.lists[]，字段是 PascalCase（AlbumID / AlbumName / SingerName）
 *
 * ## 为什么解析必须全防御
 *
 * 有声书是展示型功能，不在播放主链路上。上游任一字段缺失或类型漂移都不允许把异常
 * 抛进 UI 崩掉页面。失败语义统一收敛为「null / 空列表 + failed 标志」：页面据此显示
 * 「加载失败（点击重试）」，而不是把失败当成空列表（空列表会被当成「到底」）。
 */
object LongaudioApi {

    const val PATH_DAILY = "/longaudio/daily/recommend"
    const val PATH_RANK = "/longaudio/rank/recommend"
    const val PATH_VIP = "/longaudio/vip/recommend"
    const val PATH_WEEK = "/longaudio/week/recommend"
    const val PATH_TAG_LIST = "/longaudio/tag/list"
    const val PATH_ALBUM_LIST = "/longaudio/album/list"
    const val PATH_ALBUM_DETAIL = "/longaudio/album/detail"
    const val PATH_ALBUM_AUDIOS = "/longaudio/album/audios"
    const val PATH_SEARCH = "/search/audiobook"

    /** 分类列表请求失败时的统一回包（标失败 + 到底，页面不会继续翻页）。 */
    private val FAILED_LIST_PAGE = AlbumListPage(emptyList(), isEnd = true, failed = true)

    private val HTML_TAG = Regex("<[^>]*>")

    // ------------------------------------------------------------ 模型

    /** 一张听书专辑（一本书）。 */
    data class LongaudioAlbum(
        val id: String,
        val name: String,
        /** 封面模板 URL，含 {size} 占位符；缺失为 null。 */
        val coverTemplate: String?,
        val author: String?,
        val audioCount: Int,
        /** 简介（详情接口才有；列表项通常没有）。 */
        val intro: String?,
        val category: String = "",
        val authors: List<String> = emptyList(),
    )

    /** 听书专辑下的一个音频（章节）。 */
    data class LongaudioAudio(
        /** 酷狗文件哈希；可能为空（部分章节只给 album_audio_id）。 */
        val hash: String,
        val name: String,
        val author: String,
        /** 时长（秒）。 */
        val durationSec: Int,
        val coverTemplate: String?,
        val albumAudioId: String,
        val albumId: String,
        /** false = 付费章节（fail_process_128 / fail_process 非 0），不进播放队列。 */
        val canPlay: Boolean,
    ) {
        /**
         * 转成播放队列用的 [Song]。取流走现有的 [Song.streamQuery]（hash 优先，
         * 兜底 album_audio_id），不在这里自己拼地址。
         *
         * @param albumName 专辑名；缺省为 null（由调用方从列表项带过来）
         * @param albumCover 专辑封面；缺省时用章节自己的封面，再没有为 null
         * @param albumId 缺省用章节自带的 album_id
         */
        fun toSong(albumName: String? = null, albumCover: String? = null, albumId: String = this.albumId): Song = Song(
            // 有声书章节没有「文件名」概念，留空即可（UI 不展示这个字段）
            fileName = "",
            title = name,
            singer = author,
            hash = hash,
            durationSec = durationSec,
            imageUrl = albumCover ?: coverTemplate,
            fileSize = 0L,
            payType = 0,
            albumName = albumName,
            albumAudioId = albumAudioId,
            albumId = albumId,
        )
    }

    /** 听书分类（tag/list 的 son[] 一项）。 */
    data class LongaudioTag(val tagId: Int, val name: String, val channel: Int)

    /** 推荐区块 / 搜索的结果。 */
    data class AlbumResult(
        val items: List<LongaudioAlbum>,
        val failed: Boolean = false,
        val error: String? = null,
    )

    /** 分类 / 免费库列表的一页。 */
    data class AlbumListPage(
        val items: List<LongaudioAlbum>,
        /** true = 没有下一页。 */
        val isEnd: Boolean,
        val failed: Boolean = false,
        val error: String? = null,
    )

    data class AlbumDetailResult(
        val album: LongaudioAlbum?,
        val failed: Boolean,
        val error: String? = null,
    ) {
        companion object {
            val EMPTY = AlbumDetailResult(album = null, failed = false)
        }
    }

    data class AudioPage(
        val audios: List<LongaudioAudio>,
        val hasMore: Boolean,
        /** 本页原始条数（含付费 / 无效条目）；分页判据用它而不是 audios.size。 */
        val rawCount: Int,
        val failed: Boolean = false,
        val error: String? = null,
    )

    // ------------------------------------------------------------ 网络

    /** 一次请求的失败原因：优先用边车写的 lastError，没有就给通用文案。 */
    private fun failure(message: String?): String = message?.takeIf { it.isNotBlank() } ?: "加载失败"

    fun fetchDaily(): AlbumResult = parseDaily(KugouApi.getRaw(PATH_DAILY))
    fun fetchRank(): AlbumResult = parseRank(KugouApi.getRaw(PATH_RANK))
    fun fetchVip(): AlbumResult = parseVip(KugouApi.getRaw(PATH_VIP))
    fun fetchWeek(): AlbumResult = parseWeek(KugouApi.getRaw(PATH_WEEK))
    fun fetchTagList(): List<LongaudioTag> = parseTagList(KugouApi.getRaw(PATH_TAG_LIST))

    fun fetchAlbumList(
        tagId: Int = 906,
        page: Int = 1,
        pageSize: Int = 20,
        sort: Int = 0,
        gender: Int = 0,
        status: Int = 0,
    ): AlbumListPage = parseAlbumList(
        KugouApi.getRaw(PATH_ALBUM_LIST, albumListParams(tagId, page, pageSize, sort, gender, status)),
    )

    fun fetchAlbumDetail(albumId: String): AlbumDetailResult {
        // 空 id 不发请求：边车会把它当成空数组转发，拿回来的必是失败，白等一轮
        if (albumId.isBlank()) return AlbumDetailResult(null, failed = true, error = "专辑 id 为空")
        val root = KugouApi.getRaw(PATH_ALBUM_DETAIL, detailParams(albumId))
        val album = parseAlbumDetail(root)
        return if (album != null) {
            AlbumDetailResult(album, failed = false)
        } else {
            AlbumDetailResult(null, failed = true, error = failure(KugouApi.lastError))
        }
    }

    fun fetchAlbumAudios(albumId: String, page: Int = 1, pageSize: Int = 30): AudioPage {
        if (albumId.isBlank()) {
            return AudioPage(emptyList(), hasMore = false, rawCount = 0, failed = true, error = "专辑 id 为空")
        }
        val root = KugouApi.getRaw(PATH_ALBUM_AUDIOS, audiosParams(albumId, page, pageSize))
        val parsed = parseAudios(root, pageSize)
        // 解析失败时把边车写的原因带出去（请求失败 / 非 JSON），页面照着显示
        return if (parsed.failed) parsed.copy(error = failure(KugouApi.lastError)) else parsed
    }

    fun search(keyword: String, page: Int = 1, pageSize: Int = 10): AlbumResult {
        if (keyword.isBlank()) return AlbumResult(emptyList(), failed = true, error = "关键词为空")
        return parseSearch(KugouApi.getRaw(PATH_SEARCH, searchParams(keyword, page, pageSize)))
    }

    // ------------------------------------------------------------ 纯解析

    /** 依次取第一个存在的字符串字段（数字会被转成纯数字串）。 */
    private fun firstString(obj: Map<String, Any?>, vararg keys: String): String? {
        for (k in keys) JsonLite.asString(obj[k])?.let { return it }
        return null
    }

    /** 字符串归一：缺失 / 空串 / 纯空白 → null。 */
    private fun nonBlank(s: String?): String? = s?.trim()?.takeIf { it.isNotEmpty() }

    /** 把一串原始条目解析成专辑；非对象 / 无 id 的条目跳过。 */
    private fun asAlbums(list: Any?): List<LongaudioAlbum> =
        JsonLite.asArray(list).orEmpty().mapNotNull { parseAlbum(it) }

    internal fun parseAlbum(item: Any?): LongaudioAlbum? {
        val obj = JsonLite.asObject(item) ?: return null
        // 字段与兜底顺序对照 MD3 KugouLongAudioAlbum.fromJson（kugou_models.dart L3190-3218）
        val id = nonBlank(firstString(obj, "id", "album_id", "albumid")) ?: return null
        val name = firstString(obj, "name", "album_name", "albumname", "title").orEmpty()
        val cover = firstString(obj, "sizable_cover", "img", "imgurl", "cover")
        val author = nonBlank(firstString(obj, "author", "author_name", "singer"))
        val count = JsonLite.asInt(
            obj["audio_count"] ?: obj["audiocount"] ?: obj["audio_total"] ?: obj["songcount"],
        )
        val intro = nonBlank(firstString(obj, "intro", "mix_intro", "full_intro"))
        val authors = JsonLite.asArray(obj["authors"]).orEmpty().mapNotNull {
            nonBlank(JsonLite.asString(JsonLite.dig(it, "author_name")))
        }
        return LongaudioAlbum(
            id = id,
            name = name,
            coverTemplate = nonBlank(cover),
            author = author,
            audioCount = count,
            intro = intro,
            category = firstString(obj, "category").orEmpty(),
            authors = authors,
        )
    }

    internal fun parseAudio(item: Any?): LongaudioAudio? {
        val obj = JsonLite.asObject(item) ?: return null
        val hash = firstString(obj, "hash", "play_hash").orEmpty()
        val albumAudioId = firstString(obj, "album_audio_id", "audio_id", "mixsongid").orEmpty()
        // hash 与 album_audio_id 都没有：点了也取不到流，按无效条目丢弃
        if (hash.isBlank() && albumAudioId.isBlank()) return null
        val name = firstString(obj, "audio_name", "filename", "song_name", "title").orEmpty()
        val author = firstString(obj, "author_name", "singer_name").orEmpty()
        val duration = normalizeDuration(
            JsonLite.asInt(
                obj["timelength"] ?: obj["timelength_128"] ?: obj["timelength_320"] ?: obj["timelength_high"] ?: obj["duration"],
            ),
        )
        // 封面字段在 trans_param.union_cover（听书章节无顶层 img 字段）；顶层 img 等是兜底
        val cover = nonBlank(
            firstString(obj, "sizable_cover", "img", "imgurl", "cover")
                ?: JsonLite.asString(JsonLite.dig(obj, "trans_param", "union_cover")),
        )
        return LongaudioAudio(
            hash = hash,
            name = name,
            author = author,
            durationSec = duration,
            coverTemplate = cover,
            albumAudioId = albumAudioId,
            albumId = firstString(obj, "album_id").orEmpty(),
            canPlay = isCanPlay(obj),
        )
    }

    /**
     * fail_process_128（默认 128k 播放音质）非 0 = 付费章节；字段缺失时兜底 fail_process
     *（MD3 _isLongAudioCanPlay，kugou_models.dart L3294-3303）。
     * 「字段存在且为 0」与「字段缺失」要分开：前者可播，后者才去看另一个字段。
     */
    private fun isCanPlay(obj: Map<String, Any?>): Boolean {
        val v128 = obj["fail_process_128"]
        if (v128 != null) return JsonLite.asInt(v128) == 0
        val v = obj["fail_process"]
        return v == null || JsonLite.asInt(v) == 0
    }

    /**
     * 毫秒单位的时长归一成秒。阈值与 MD3 _normalizeDuration 一致（大于 10000 秒视为毫秒）：
     * 有声书单章可达 40 分钟以上，阈值取得太低会把正常的秒数误除。
     */
    private fun normalizeDuration(raw: Int): Int = if (raw > 10_000) raw / 1000 else raw

    internal fun parseDaily(root: Any?): AlbumResult {
        val obj = JsonLite.asObject(root) ?: return AlbumResult(emptyList(), failed = true)
        val data = JsonLite.asObject(obj["data"]) ?: obj
        return AlbumResult(asAlbums(data["list"] ?: data["info"] ?: data["albums"]))
    }

    /** vip / week 共用：data 是对象时取 list|info，否则取根本身。 */
    private fun parseListSection(root: Any?): AlbumResult {
        val obj = JsonLite.asObject(root) ?: return AlbumResult(emptyList(), failed = true)
        val data = JsonLite.asObject(obj["data"]) ?: obj
        return AlbumResult(asAlbums(data["list"] ?: data["info"]))
    }

    internal fun parseVip(root: Any?): AlbumResult = parseListSection(root)

    internal fun parseWeek(root: Any?): AlbumResult = parseListSection(root)

    internal fun parseRank(root: Any?): AlbumResult {
        val obj = JsonLite.asObject(root) ?: return AlbumResult(emptyList(), failed = true)
        val data = obj["data"] ?: return AlbumResult(emptyList())
        val albums = ArrayList<LongaudioAlbum>()
        // 正常 data 是数组，每项含 albums[]；上游改成对象时兜底取 list|info
        val list = JsonLite.asArray(data)
        if (list != null) {
            for (item in list) albums.addAll(asAlbums(JsonLite.asObject(item)?.get("albums")))
        } else {
            val o = JsonLite.asObject(data)
            if (o != null) albums.addAll(asAlbums(o["list"] ?: o["info"]))
        }
        return AlbumResult(albums)
    }

    internal fun parseTagList(root: Any?): List<LongaudioTag> {
        val obj = JsonLite.asObject(root) ?: return emptyList()
        val data = obj["data"] ?: return emptyList()
        // 正常 data 是数组取首项；上游把它改成对象（历史常态）时兜底取其 son
        val top = JsonLite.asArray(data)?.firstOrNull() ?: data
        val topObj = JsonLite.asObject(top) ?: return emptyList()
        val son = JsonLite.asArray(topObj["son"]) ?: return emptyList()
        val channel = JsonLite.asInt(topObj["channel"])
        val out = ArrayList<LongaudioTag>()
        for (item in son) {
            val o = JsonLite.asObject(item) ?: continue
            val name = nonBlank(JsonLite.asString(o["tag_name"])) ?: continue
            // MD3 只认数字形态的 tag_id：字符串里的纯数字（"5"）也接受，非数字（"abc"）跳过
            val idValue = o["tag_id"] ?: continue
            if (idValue !is Number && idValue.toString().trim().toIntOrNull() == null) continue
            out.add(LongaudioTag(JsonLite.asInt(idValue), name, channel))
        }
        return out
    }

    internal fun parseAlbumList(root: Any?): AlbumListPage {
        val obj = JsonLite.asObject(root) ?: return FAILED_LIST_PAGE
        val data = JsonLite.asObject(obj["data"]) ?: return FAILED_LIST_PAGE
        val list = JsonLite.asArray(data["data_list"]) ?: return FAILED_LIST_PAGE
        // 空页 = 到底（否则 is_end 缺失时会对空列表无限翻页）；is_end == 1 也到底
        val isEnd = list.isEmpty() || JsonLite.asInt(data["is_end"]) == 1
        return AlbumListPage(asAlbums(list), isEnd)
    }

    internal fun parseAlbumDetail(root: Any?): LongaudioAlbum? {
        val obj = JsonLite.asObject(root) ?: return null
        val data = obj["data"] ?: return null
        // 正常 data 是数组取首项；兜底：data 是以 album_id 为键的对象时取第一个子对象
        val first = JsonLite.asArray(data)?.firstOrNull()
            ?: JsonLite.asObject(data)?.values?.firstOrNull { JsonLite.asObject(it) != null }
        return parseAlbum(first)
    }

    internal fun parseAudios(root: Any?, pageSize: Int): AudioPage {
        val obj = JsonLite.asObject(root) ?: return failedAudios()
        val data = obj["data"]
        val list = JsonLite.asArray(data)
            // 正常 data 是数组；兜底 data.audios | list | audio_list
            ?: JsonLite.asObject(data)?.let { o -> JsonLite.asArray(o["audios"] ?: o["list"] ?: o["audio_list"]) }
            ?: return failedAudios()
        return pageOf(list, pageSize)
    }

    private fun failedAudios(): AudioPage =
        AudioPage(emptyList(), hasMore = false, rawCount = 0, failed = true)

    /** 把一页原始条目转成 [AudioPage]：分页判据用原始条数，不受付费 / 无效条目过滤影响。 */
    private fun pageOf(list: List<Any?>, pageSize: Int): AudioPage {
        val audios = list.mapNotNull { parseAudio(it) }
        // 满页 = 很可能还有下一页（上游没有 total）；空页 = 到底。pageSize 非法时不猜，直接停
        val hasMore = list.isNotEmpty() && pageSize > 0 && list.size >= pageSize
        return AudioPage(audios, hasMore, rawCount = list.size)
    }

    internal fun parseSearch(root: Any?): AlbumResult {
        val obj = JsonLite.asObject(root) ?: return AlbumResult(emptyList(), failed = true)
        // 没结果时上游给的是空对象（没有 lists）：这是「无结果」，不是失败
        val lists = JsonLite.asArray(JsonLite.dig(obj, "data", "lists")) ?: return AlbumResult(emptyList())
        // 搜索返回的是章节，按 AlbumID 聚合成专辑（同专辑只留首次出现，保持上游顺序）
        val byId = LinkedHashMap<String, LongaudioAlbum>()
        for (item in lists) {
            val o = JsonLite.asObject(item) ?: continue
            val id = nonBlank(JsonLite.asString(o["AlbumID"])) ?: continue
            val name = nonBlank(stripHtml(JsonLite.asString(o["AlbumName"]))) ?: continue
            if (byId.containsKey(id)) continue
            val cover = nonBlank(JsonLite.asString(JsonLite.dig(o, "trans_param", "union_cover")))
                ?: nonBlank(JsonLite.asString(o["Image"]))
            byId[id] = LongaudioAlbum(
                id = id,
                name = name,
                coverTemplate = cover,
                author = nonBlank(stripHtml(JsonLite.asString(o["SingerName"]))),
                audioCount = 0,
                intro = null,
            )
        }
        return AlbumResult(byId.values.toList())
    }

    /** 去掉搜索结果里的高亮标签（MD3 _stripHtmlTags 同义）；入参可空，空值原样返回。 */
    private fun stripHtml(s: String?): String? = s?.let { HTML_TAG.replace(it, "") }

    // ------------------------------------------------------------ 请求参数

    internal fun albumListParams(
        tagId: Int,
        page: Int,
        pageSize: Int,
        sort: Int = 0,
        gender: Int = 0,
        status: Int = 0,
    ): Map<String, String> = mapOf(
        "tag_id" to tagId.toString(),
        "page" to page.toString(),
        "page_size" to pageSize.toString(),
        "sort" to sort.toString(),
        "gender" to gender.toString(),
        "status" to status.toString(),
    )

    internal fun audiosParams(albumId: String, page: Int, pageSize: Int): Map<String, String> = mapOf(
        "album_id" to albumId,
        "page" to page.toString(),
        "pagesize" to pageSize.toString(),
    )

    internal fun detailParams(albumId: String): Map<String, String> = mapOf("album_id" to albumId)

    internal fun searchParams(keyword: String, page: Int, pageSize: Int): Map<String, String> = mapOf(
        "keyword" to keyword,
        "page" to page.toString(),
        "pagesize" to pageSize.toString(),
    )

}
