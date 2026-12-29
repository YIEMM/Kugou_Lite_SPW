package cn.spw.kugou.lite.sidecar

/**
 * 一个 MV 片源：某个清晰度 + 某个编码。
 *
 * [hash] 直接喂给 /video/url 换播放地址（对齐上游 MD3 的 MvSource）。
 */
data class MvSource(
    /** 视频文件 hash，用于 /video/url 取址。 */
    val hash: String,
    /** 人类可读清晰度，如「1080P」「720P」「432P」。 */
    val label: String,
    /** 编码族，如 H.265 / H.264 / MKV。 */
    val codec: String,
    /** 文件字节数，0 表示未知。 */
    val size: Long = 0L,
)

/** 一首歌关联的一支 MV（官方优先；仅存在用户制作/UGC 视频时 [isOfficial] 为 false）。 */
data class MvInfo(
    /** /video/detail 用的视频 id。 */
    val videoId: String,
    /** 时长（秒），0 表示未知。 */
    val durationSec: Int,
    /** 全部可用清晰度，按画质从高到低。至少一项。 */
    val sources: List<MvSource>,
    /** 是否为官方曲库 MV；false 表示为用户制作/UGC 视频（播放前需弹窗确认）。 */
    val isOfficial: Boolean = true,
    /** 视频标题（用于 UGC 弹窗展示「用户制作的 XXX」）。 */
    val title: String? = null,
    /** 作者/上传者名称（可选）。 */
    val author: String? = null,
)

/**
 * MV 候选的筛选与清晰度整理 —— 纯逻辑，不触网。
 *
 * ## 为什么单独抽出来
 *
 * 「这首歌有没有 MV」直接决定右键菜单里出不出现「播放 MV」。判据放宽一点
 * （比如「有 video_id 就算」），用户就会在没 MV 的歌上看到入口、点开是空页；
 * 判据收紧一点，又会把真正能播的歌藏掉。所以这条规则必须可单测、可回归，
 * 不能写在 UI 里靠肉眼验证。
 *
 * ## 判据来源
 *
 * 对齐上游 MD3 pickCatalogMv / EchoMusic pickCatalogMv：官方发布（is_publish=1）、
 * 明确非 UGC、非平台短视频、非其他版本、时长 > 0、且至少有一个片源 hash；
 * 再按 is_recommend 降序取首个。
 *
 * ## 响应形状
 *
 * /kmr/audio/mv 的 data 是二维数组：data[0] 才是该曲的 MV 记录列表；
 * 一维数组与单对象形态也兼容。
 */
object MvCatalog {

    /** 清晰度档位 → 展示标签，按画质从高到低。 */
    private val QUALITY_ORDER = listOf(
        "fhd" to "1080P",
        "hd" to "720P",
        "qhd" to "540P",
        "sd" to "432P",
        "ld" to "270P",
    )

    /** 编码族 → 展示名。顺序即优先级：同档位 H.264 优先（浏览器/WebView 内置 HTML5 播放器通解，无需额外 HEVC 扩展）。 */
    private val CODECS = listOf(
        "h264" to "H.264",
        "h265" to "H.265",
        "mkv" to "MKV",
    )

    /**
     * 从 /kmr/audio/mv 的响应体挑出可播放的曲库 MV。
     *
     * @param body 已解析的 JSON 根对象（[JsonLite.parse] 的结果）
     * @return null 表示这首歌没有可播放的 MV —— 调用方据此隐藏右键菜单项
     */
    fun pick(body: Map<String, Any?>?): MvInfo? {
        val records = recordsOf(body)
        if (records.isEmpty()) return null

        val candidates = records.mapNotNull { toCandidate(it) }

        // ① 先挑「官方曲库 MV」——用户想看的是这首歌的官方 MV，不是饭拍/切片。
        val official = candidates.filter { it.official }
        if (official.isNotEmpty()) {
            return official.sortedByDescending { it.recommend }.first().info
        }

        // ② 没有官方 MV 时，回退到任何「确定能播」的记录。
        //
        // ## 为什么必须有这条回退（真机实测驱动）
        //
        // 上游 MD3 的 pickCatalogMv 只认官方 MV，但真机采样发现**大量歌曲只有 UGC**：
        // 例如 album_audio_id=286641727 的记录全是 is_ugc=1、is_short=4。
        // 若照搬「只认官方」，这些歌会被判成「没有 MV」，右键菜单永远不出现 ——
        // 用户明确要求「有 MV 才显示」，而 UGC 视频也是能播的 MV 内容。
        //
        // 所以策略改为：官方优先，没有官方就用可播放的 UGC，两者都没有才隐藏。
        // 判据仍要求 is_publish=1、状态正常、时长 > 0、有片源，避免把
        // 下架/空壳记录当成可播内容。
        val playable = candidates.filter { it.playable }
        if (playable.isEmpty()) return null
        return playable.sortedByDescending { it.recommend }.first().info
    }

    /** 该响应是否代表「这首歌有 MV」。语义同 [pick] != null。 */
    fun hasMv(body: Map<String, Any?>?): Boolean = pick(body) != null

    // ------------------------------------------------------------ 内部

    /** 兼容 data 的三种形态：二维数组 / 一维数组 / 单对象。 */
    private fun recordsOf(body: Map<String, Any?>?): List<Map<String, Any?>> {
        val data = body?.get("data") ?: return emptyList()
        val flat: List<Any?> = when (data) {
            is List<*> -> {
                val first = data.firstOrNull()
                if (first is List<*>) first else data
            }
            is Map<*, *> -> listOf(data)
            else -> return emptyList()
        }
        return flat.mapNotNull { JsonLite.asObject(it) }
    }

    /**
     * 单条记录的解析结果。
     *
     * - [official]：官方曲库 MV（非 UGC / 非短视频 / 非其他版本）—— 首选；
     * - [playable]：确定能播（已发布、状态正常、时长 > 0、有片源）—— 兜底。
     */
    private class Candidate(
        val official: Boolean,
        val playable: Boolean,
        val recommend: Int,
        val info: MvInfo?,
    )

    private fun toCandidate(record: Map<String, Any?>): Candidate? {
        val videoId = text(record, "video_id", "id")
        val durationSec = durationSeconds(record)
        val sources = sourcesOf(record)

        val publish = num(record["is_publish"])
        val ugc = num(record["is_ugc"])
        val short = num(record["is_short"])
        val other = num(record["is_other"])
        val status = num(record["__status"])

        // 能播的底线：已发布 + 状态正常 + 时长 > 0 + 有片源 + 有 video_id。
        //
        // 四个标记缺失时**不**一律否决：
        // 真机采样里 is_ugc/is_short 大量出现 1/4，用「必须为 0」会把可播内容全滤掉；
        // 但 is_publish 必须明确为 1（下架的不播），状态必须明确正常或缺失。
        val playable = publish == 1L &&
            (status == null || status == 1L) &&
            durationSec > 0 &&
            sources.isNotEmpty() &&
            !videoId.isNullOrBlank()

        // 官方曲库 MV：在「能播」之上再加三条排除（与上游 MD3 口径一致）。
        // 这是**优先级**判据，不是准入判据 —— 没有官方的歌仍然可以用 UGC 兜底。
        val official = playable &&
            ugc == 0L &&
            short == 0L &&
            other == 0L

        val title = text(record, "title", "video_name", "name", "mv_name")
        val author = authorText(record)
        val info = if (!videoId.isNullOrBlank()) {
            MvInfo(
                videoId = videoId,
                durationSec = durationSec,
                sources = sources,
                isOfficial = official,
                title = title,
                author = author,
            )
        } else {
            null
        }
        val recommend = if (num(record["is_recommend"]) == 1L) 1 else 0
        return Candidate(official = official, playable = playable, recommend = recommend, info = info)
    }

    /**
     * 收集清晰度片源：**每个清晰度只留一个**，同一档位按编码优先级取舍
     * （H.265 先于 H.264 先于 MKV）。
     *
     * ## 为什么不是按 hash 去重（上游的做法）
     *
     * 上游 /video/url 解析层按 hash 去重，会让 720P 同时存在 H.265 与 H.264
     * 两条记录。那对「多片源兜底」是对的，但直接拿来当清晰度切换器的数据源，
     * 用户就会看到两个「720P」，不明白区别、也选不出来。
     *
     * 这里给的是**界面用的清晰度列表**，所以按档位去重：同一档位保留优先级
     * 最高的编码，播放失败时的兜底交给 /video/url 返回的主备地址（backupdownurl）。
     */
    private fun sourcesOf(record: Map<String, Any?>): List<MvSource> {
        val byLabel = LinkedHashMap<String, MvSource>()
        for ((codecKey, codecName) in CODECS) {
            val map = JsonLite.asObject(record[codecKey]) ?: continue
            for ((qualityKey, label) in QUALITY_ORDER) {
                val hash = JsonLite.asString(map[qualityKey + "_hash"])
                if (hash.isNullOrBlank()) continue
                if (byLabel.containsKey(label)) continue
                val size = JsonLite.asLong(map[qualityKey + "_filesize"], 0L)
                byLabel[label] = MvSource(hash = hash, label = label, codec = codecName, size = size)
            }
        }
        // QUALITY_ORDER 已是从高到低，LinkedHashMap 保持该顺序
        return byLabel.values.toList()
    }

    /** duration > 1000 视为毫秒，归一为秒（上游同样口径）。 */
    private fun durationSeconds(record: Map<String, Any?>): Int {
        val raw = num(record["duration"]) ?: return 0
        if (raw <= 0) return 0
        return if (raw > 1000) (raw / 1000).toInt() else raw.toInt()
    }

    private fun num(value: Any?): Long? = when (value) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull()
        else -> null
    }

    private fun text(record: Map<String, Any?>, vararg keys: String): String? {
        for (k in keys) {
            val v = JsonLite.asString(record[k])
            if (!v.isNullOrBlank()) return v
        }
        return null
    }

    private fun authorText(record: Map<String, Any?>): String? {
        val authors = record["authors"] as? List<*>
        if (authors != null) {
            val names = authors.mapNotNull { item ->
                val obj = JsonLite.asObject(item) ?: return@mapNotNull null
                text(obj, "author_name", "name", "nickname", "user_name")
            }.filter { it.isNotBlank() }.distinct()
            if (names.isNotEmpty()) return names.joinToString(" / ")
        }
        return text(record, "author_name", "singer_name", "user_name", "uploader")
    }
}
