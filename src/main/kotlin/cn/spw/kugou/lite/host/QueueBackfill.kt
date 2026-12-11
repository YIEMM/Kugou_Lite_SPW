package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.trackIdOf

/**
 * 「哪些队列项该把缓存地址回填进去」的判定。
 *
 * ## 为什么需要（用户 2026-12-05 真机）
 *
 * 「切歌不管有没有缓存，都会显示未载入歌曲；只有最开始点的那首和后面两首不会。」
 *
 * 建队列时只有已缓存的歌有真实地址，其余是空壳，之后靠两条路补：
 *
 * - 队列补齐线程只补 `QUEUE_FILL_AHEAD = 3` 首，并回填地址 —— 正好是「点的那首加后面两首」；
 * - 预载线程往后下十几首，**却从不回填地址**。
 *
 * 于是第 4 首之后，不管缓存里有没有文件，在宿主队列里永远是空壳。切过去宿主拿到空地址、
 * 提示「未载入歌曲」，要等切歌监听（700ms 轮询）发现「其实有缓存」、补地址、重建音源才出声。
 *
 * ## 规则
 *
 * - 登记地址（`lastQueuedPath`）为空 **且** 缓存里有文件 → 回填；
 * - 登记地址已有（本地或 HTTP 直链）→ 不动，避免重复更新；
 * - 还没有缓存 → 没有地址可填，不回填；
 * - **当前正在播的那首绝不动**：`updateMediaItems` 更新当前项会打断正在播放的音频
 *   （与 [PlaybackBridge] 队列补齐跳过当前项是同一条约束）。
 */
internal object QueueBackfillPolicy {

    /**
     * 挑出该回填的 (歌曲, 本地地址)，保持 [songs] 的顺序。
     *
     * @param currentTrackId 当前曲目 id；null 或空串表示「没有在播的酷狗曲目」
     * @param registeredPath 该曲目登记的地址（`lastQueuedPath`），可能为 null / 空串
     * @param cachedPath 该曲目缓存文件的绝对路径；没有缓存返回 null
     */
    fun select(
        songs: List<Song>,
        currentTrackId: String?,
        registeredPath: (Song) -> String?,
        cachedPath: (Song) -> String?,
    ): List<Pair<Song, String>> {
        val current = currentTrackId?.takeIf { it.isNotBlank() }
        val out = ArrayList<Pair<Song, String>>()
        for (song in songs) {
            val id = trackIdOf(song)
            if (id == current) continue
            if (!registeredPath(song).isNullOrBlank()) continue
            val path = cachedPath(song) ?: continue
            out.add(song to path)
        }
        return out
    }
}
