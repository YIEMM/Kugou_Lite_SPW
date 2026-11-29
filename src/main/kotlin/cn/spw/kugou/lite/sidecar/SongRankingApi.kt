package cn.spw.kugou.lite.sidecar

/**
 * 歌曲成绩单（SDD T6，/song/ranking）。
 *
 * ## 数据来源与字段口径
 *
 * - 端点：rust 边车 `misc.rs::handle_song_ranking` 纯透传到
 *   `/grow/v1/song_ranking/play_page/ranking_info`，参数只有 `album_audio_id`
 *   （即 MixSongID），匿名可用（MD3 kugou_api_client.dart L1644-1656 同口径）。
 * - 实测响应（MD3 kugou_models.dart L2587-2665 注释）：
 *   `data.title1`（如「已上榜 4/17」）+ `data.title2`（平台总述文案）+
 *   `data.info[]`（各平台成就卡：platform / platform_name / ranking_num /
 *   ranking_times / last_time / platform_logo）。
 *   **上游没有「变化方向」字段**——ranking_num 只是当前名次快照，不要臆造。
 *
 * ## 为什么解析必须全防御
 *
 * 成绩单是展示型功能，不在播放主链路上。上游任一字段缺失或类型漂移
 * （数字变字符串是历史常态，见 `JsonLite.asInt` 的注释）都不允许把异常
 * 抛进 UI 崩掉弹层——失败语义统一收敛为「空列表 / null → 弹层显空态」。
 */
object SongRankingApi {

    /** 单个平台的榜单成绩（data.info[] 一条）。 */
    data class RankingEntry(
        val platform: Int,
        val platformName: String,
        /** 当前名次（ranking_num）；0/缺失 = 暂无排名快照，由 UI 判定显「暂无排名」。 */
        val rankingNum: Int,
        /** 累计上榜次数（ranking_times）。 */
        val rankingTimes: Int,
        /** 最近上榜时间原始字符串（last_time），格式上游定，不加工。 */
        val lastTime: String,
        /** 平台 logo（platform_logo），可能为空。 */
        val logoUrl: String?,
    )

    /** 成绩单汇总：标题行 + 各平台条目。 */
    data class SongRanking(
        /** 顶部标题：实测上游只发 title1（如「已上榜 4/17」），title 为旧口径兜底。 */
        val title: String,
        /** 平台总述文案（title2）。 */
        val summary: String,
        val entries: List<RankingEntry>,
    )

    // ------------------------------------------------------------ 网络

    /**
     * 拉取歌曲成绩单。网络失败 / 非 2xx 由 [KugouApi.getRaw] 统一兜底返回 null，
     * 再经 [parse] 归一为 null（弹层显空态），失败原因已写入 KugouApi.lastError。
     */
    fun fetch(albumAudioId: String): SongRanking? {
        if (albumAudioId.isBlank()) return null
        return parse(
            KugouApi.getRaw("/song/ranking", mapOf("album_audio_id" to albumAudioId)),
        )
    }

    // ------------------------------------------------------------ 纯解析

    /** 解析响应根。data 缺失/不是对象时返回 null（弹层显空态）。 */
    internal fun parse(root: Any?): SongRanking? {
        val data = JsonLite.asObject(JsonLite.dig(root, "data")) ?: return null
        // 串行验证踩坑（R15）：此前「title/title1 都缺 → return null」的早退，
        // 让防御用例（上游只回 info 没回标题的畸形响应）在测试的 parse(root)!!
        // 处炸 NPE —— 真实根因不是条目解析，而是这条早退把「有 data 即有效」
        // 的契约收紧成了「有标题才有效」。现在 title 缺省空串，data 对象存在
        // 即视为有效响应；空态判定统一交给 entries.isEmpty()（弹层显「暂无榜单成绩」）。
        // MD3 实测：响应只有 title1；title 是旧口径兜底。
        val title = JsonLite.asString(data["title"])
            ?: JsonLite.asString(data["title1"]).orEmpty()
        val summary = JsonLite.asString(data["title2"]).orEmpty()
        // 防御：非对象条目（字符串/null/脏数据）→ asObject 返回 null →
        // parseEntry 返回 null → mapNotNull 跳过，等价于「?: continue」
        val entries = JsonLite.asArray(data["info"]).orEmpty().mapNotNull { item ->
            parseEntry(JsonLite.asObject(item))
        }
        return SongRanking(title = title, summary = summary, entries = entries)
    }

    /** 单条成就卡；非对象条目直接跳过（防御：上游塞过字符串/脏数据）。 */
    private fun parseEntry(obj: Map<String, Any?>?): RankingEntry? {
        if (obj == null) return null
        return RankingEntry(
            platform = JsonLite.asInt(obj["platform"]),
            // platform_name 优先（实测口径），camelCase 是历史兜底
            platformName = JsonLite.asString(obj["platform_name"] ?: obj["platformName"]).orEmpty(),
            rankingNum = JsonLite.asInt(obj["ranking_num"] ?: obj["rankingNum"]),
            rankingTimes = JsonLite.asInt(obj["ranking_times"] ?: obj["rankingTimes"]),
            lastTime = JsonLite.asString(obj["last_time"] ?: obj["lastTime"]).orEmpty(),
            logoUrl = JsonLite.asString(obj["platform_logo"] ?: obj["logo_pic"] ?: obj["logo"]),
        )
    }
}
