package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.trackIdOf

/**
 * 队列拼贴墙（G18）的数据模型与下标映射 —— 全部纯函数，UI 只消费结果。
 *
 * ## 设计依据（Folia Lattice，亲读源码）
 *
 * 移植自 `folia-major-main/src/components/app/lattice/latticeModel.ts` 的
 * `buildLatticeTiles`：队列每曲一张瓷砖，按 playhead 打 section 标
 * （played=已播 / now=正在播 / upcoming=待播），序号角标是 1-based 队列位置。
 *
 * ## 与 Folia 的取舍（MVP 降级，规格许可）
 *
 * - Folia 用「无限周期晶格 + 块内换齿轮让位 + 相机跟随」自由画布；
 *   我们落在外层 SaltScreen 的滚动容器里，没有自由视口，改用
 *   LazyVerticalGrid + 当前曲 GridItemSpan(2)（2x2 放大）+ 高亮描边，
 *   视觉等价于 Folia「当前曲放大、其余让位」的静帧。
 * - 「相机跟随」降级为 animateScrollToItem 滚到当前曲（见 QueueWallPage）。
 * - Folia 的去重在队列 controller 层；我们的去重放在追加入口
 *   （QueueWallOps.appendToEnd/insertAsNext 拒绝已在队列中的歌）。
 */

/** 瓷砖相对播放头的段落（latticeModel.ts 的 LatticeSection）。 */
enum class QueueWallSection { Played, Now, Upcoming }

/** 一张瓷砖：队列一首歌的墙内投影。 */
data class QueueWallTile(
    /** 队列下标（0-based），跳播时传给 playSongsFromQueue。 */
    val queueIndex: Int,
    /** 左上角角标文案：普通曲为 1-based 补零序号；当前曲带「正在播放 · 」前缀。 */
    val badgeText: String,
    val title: String,
    val artist: String,
    /** 封面地址（已替换 {size}）；null = 由 UI 用歌名首字占位。 */
    val coverUrl: String?,
    val section: QueueWallSection,
) {
    /** 是否当前播放曲（决定 2x2 跨格与描边）。 */
    val isCurrent: Boolean get() = section == QueueWallSection.Now
}

/**
 * 队列 → 瓷砖表（latticeModel.ts buildLatticeTiles 的 Kotlin 移植）。
 *
 * @param queue 队列全部歌曲（顺序即播放顺序）
 * @param currentTrackId 当前播放曲目 id（trackIdOf 产物，空串 = 没有播放）
 */
internal fun buildQueueWallTiles(queue: List<Song>, currentTrackId: String): List<QueueWallTile> {
    val currentAt = queue.indexOfFirst { trackIdOf(it) == currentTrackId }.takeIf { it >= 0 } ?: -1
    return queue.mapIndexed { index, song ->
        val section = when {
            currentAt >= 0 && index == currentAt -> QueueWallSection.Now
            currentAt >= 0 && index < currentAt -> QueueWallSection.Played
            else -> QueueWallSection.Upcoming
        }
        val badge = if (section == QueueWallSection.Now) {
            "正在播放 · " + (index + 1).toString().padStart(2, '0')
        } else {
            (index + 1).toString().padStart(2, '0')
        }
        QueueWallTile(
            queueIndex = index,
            badgeText = badge,
            // 标题缺失回退完整文件名（残缺数据不画空砖）
            title = song.title.ifBlank { song.fileName },
            // 歌手缺失回退专辑名再回退「未知歌手」（对齐 Folia getSongArtistLabel 的兜底链）
            artist = song.singer.ifBlank { song.albumName.orEmpty().ifBlank { "未知歌手" } },
            coverUrl = song.coverUrl(if (section == QueueWallSection.Now) 480 else 240),
            section = section,
        )
    }
}

/**
 * 网格列数：按 96dp 一档自适应，4~8 列（规格第 1 条）。
 * 660dp 内容宽（884px 窗口实测）出 6 列，瓷砖约 110dp。
 */
internal fun queueWallColumns(availableWidthDp: Float): Int {
    if (availableWidthDp <= 0f) return QUEUE_WALL_MIN_COLUMNS
    return (availableWidthDp / QUEUE_WALL_TILE_TARGET_DP)
        .toInt()
        .coerceIn(QUEUE_WALL_MIN_COLUMNS, QUEUE_WALL_MAX_COLUMNS)
}

/** 瓷砖目标宽度（列宽含间距）：96dp 一档。 */
internal const val QUEUE_WALL_TILE_TARGET_DP = 96f

/** 列数下限：再窄也保 4 列，避免出现巨型瓷砖。 */
internal const val QUEUE_WALL_MIN_COLUMNS = 4

/** 列数上限：再多瓷砖过小、歌名读不了。 */
internal const val QUEUE_WALL_MAX_COLUMNS = 8

/**
 * 当前曲跨格数：普通 1 格，当前曲 2x2（LazyVerticalGrid 的 GridItemSpan(2)）。
 *
 * 列数 < 2 时返回 1：跨格超出总列数会让 LazyVerticalGrid 直接抛异常。
 */
internal fun queueWallGridSpan(isCurrent: Boolean, columns: Int): Int {
    if (!isCurrent) return 1
    return if (columns >= 2) 2 else 1
}

/**
 * 「插入下一首」的目标下标：当前曲之后一位；没有正在播放时退化为追加到队尾。
 *
 * 纯函数供两处共用：QueueWallOps.insertAsNext 组装新列表、UI 侧展示插入位置。
 *
 * @param queueIds 队列每曲的 trackId（顺序不变）
 * @param currentTrackId 当前播放曲目 id；空串或不在队列 = 退化追加
 * @return 新歌插入位置（0-based；等于 queueIds.size 表示追加到末尾）
 */
internal fun insertNextIndex(queueIds: List<String>, currentTrackId: String): Int {
    val idx = queueIds.indexOf(currentTrackId)
    return if (idx >= 0) idx + 1 else queueIds.size
}

/** 网格高度：宿主外框自带滚动容器（SaltScreen），内部网格必须有界高度才能滚。 */
internal const val QUEUE_WALL_VIEWPORT_HEIGHT_DP = 560
