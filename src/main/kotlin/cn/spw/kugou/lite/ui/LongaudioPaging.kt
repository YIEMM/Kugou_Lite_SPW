package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.LongaudioApi.LongaudioAudio
import cn.spw.kugou.lite.sidecar.Song

/**
 * 有声书分页 / 章节行的纯逻辑（T-H）。
 *
 * 判定全部抽成纯函数，页面（AudiobookPage / AudiobookAlbumPage）只负责编排 ——
 * 与 ArtistPaging / HistoryPaging 同一思路：边界与文案在这里用用例钉死，
 * 页面侧只持有 MutableState 并调用。
 */

/** 专辑详情页章节列表每页条数（边车 /longaudio/album/audios 默认 pagesize 同值）。 */
internal const val AUDIOBOOK_PAGE_SIZE = 30

/** 章节列表最多请求的页数：防止超长专辑（上千集）被滚动事件无限拉页。 */
internal const val AUDIOBOOK_MAX_PAGES = 40

/** 免费库 / 分类列表每页条数（边车 /longaudio/album/list 默认 page_size 同值）。 */
internal const val AUDIOBOOK_FREE_PAGE_SIZE = 20

/** 免费库列表最多请求的页数。 */
internal const val AUDIOBOOK_FREE_MAX_PAGES = 25

/** 边车 /longaudio/album/list 的默认分类（906 = 有声小说）。 */
internal const val AUDIOBOOK_TAG_ALL = 906

/** 已请求 pagesLoaded 页则下一页页码是 pagesLoaded + 1；一页都没请求过（含负数脏值）从 1 开始。 */
internal fun audiobookNextPage(pagesLoaded: Int): Int = if (pagesLoaded < 1) 1 else pagesLoaded + 1

/**
 * 把新一批条目按 key 去重后追加到尾部（同键只保留首次出现）。
 *
 * key 为空（null / 空串 / 空白）的条目无法判重，一律保留：宁可多显示一条，
 * 也不把没有键的正常条目静默丢掉。不改写入参，恒返回新列表。
 */
internal fun <T> mergeDistinctByKey(existing: List<T>, incoming: List<T>, keyOf: (T) -> String?): List<T> {
    if (incoming.isEmpty()) return existing
    val seen = HashSet<String>()
    for (item in existing) normalizeKey(keyOf(item))?.let { seen.add(it) }
    val out = ArrayList<T>(existing.size + incoming.size)
    out.addAll(existing)
    for (item in incoming) {
        val key = normalizeKey(keyOf(item))
        // key == null 表示无法判重 → 保留；否则首次出现才保留
        if (key == null || seen.add(key)) out.add(item)
    }
    return out
}

private fun normalizeKey(key: String?): String? = key?.trim()?.takeIf { it.isNotEmpty() }

/** 章节列表的一行：待入队的 [Song] 与它在专辑里的原始序号（1 起）。 */
internal data class AudiobookChapterRow(val song: Song, val ordinal: Int)

/**
 * 把章节列表转成可播放行：过滤付费章节、按取流键去重、序号取原始位置。
 *
 * - 过滤：[LongaudioAudio.canPlay] 为 false（fail_process 非 0 = 付费章节）不进列表也不进队列；
 * - 取流键：hash 或 album_audio_id 至少有一个，否则点了也取不到流（Song.canStream 同口径）；
 * - 去重：hash 与 album_audio_id 两个键任一重复即视为同一章；
 * - 序号：用原始列表位置而不是过滤后的下标，隐藏的付费章节照样占号，
 *   与书的真实章节号一致（缺口由 [audiobookHiddenChapterText] 的提示说明）。
 */
internal fun audiobookChapterRows(audios: List<LongaudioAudio>): List<AudiobookChapterRow> {
    // hash 与 album_audio_id 两个键都登记：不同页对同一章给出的键可能不同
    //（一页带 hash，另一页只有 album_audio_id），只按「优先用的那个键」判重会漏掉跨键重复
    val seenHashes = HashSet<String>()
    val seenAudioIds = HashSet<String>()
    val out = ArrayList<AudiobookChapterRow>(audios.size)
    for ((index, audio) in audios.withIndex()) {
        if (!audio.canPlay) continue
        val song = audio.toSong()
        // hash 或 album_audio_id 至少有一个才能取流，否则点了也没反应
        if (!song.canStream) continue
        val dup = song.hash.isNotBlank() && !seenHashes.add(song.hash)
        val dupId = song.albumAudioId.isNotBlank() && !seenAudioIds.add(song.albumAudioId)
        if (dup || dupId) continue
        out.add(AudiobookChapterRow(song, index + 1))
    }
    return out
}

/**
 * 该不该向边车发下一页请求。
 *
 * 四个闸门同时满足才发：上游说还有下一页、当前没在加载、上一次没失败、未到页数上限。
 * 失败后不自动重试：滚动事件会连环打失败请求，等用户点「点击重试」清掉 failed 再说。
 * maxPages <= 0 视为非法，一律不发。
 */
internal fun audiobookShouldLoadMore(
    hasMore: Boolean,
    loading: Boolean,
    failed: Boolean,
    pagesLoaded: Int,
    maxPages: Int = AUDIOBOOK_MAX_PAGES,
): Boolean = hasMore && !loading && !failed && maxPages > 0 && pagesLoaded < maxPages

/** 「作者 · N 集」；缺哪段省哪段，两段都缺给空串。 */
internal fun audiobookAlbumMeta(author: String?, audioCount: Int): String {
    val parts = listOfNotNull(
        author?.trim()?.takeIf { it.isNotEmpty() },
        if (audioCount > 0) "$audioCount 集" else null,
    )
    return parts.joinToString(" · ")
}

/** 隐藏了 n 个付费章节时的提示文案；n <= 0 不提示。 */
internal fun audiobookHiddenChapterText(hidden: Int): String? =
    if (hidden > 0) "已隐藏 $hidden 个付费章节" else null
