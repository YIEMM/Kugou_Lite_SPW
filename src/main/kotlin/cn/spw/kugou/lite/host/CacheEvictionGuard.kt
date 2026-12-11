package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.CACHE_AUDIO_EXTS
import cn.spw.kugou.lite.sidecar.Settings
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.cacheStemOf
import cn.spw.kugou.lite.sidecar.trackIdOf
import java.io.File

/**
 * G7 三件套的纯函数层（不碰磁盘）：
 * - ①邻位豁免：[keepNamesFor] 计算「当前播放队列当前曲 ±[NEIGHBOR_RADIUS] 首」的
 *   缓存文件名集合，喂给 CacheQuota.evictAudioWithSidecars 的 keepNames
 *   （用户原话：淘汰前检查该文件是否在当前播放队列邻位 ±4 首，在则跳过）；
 * - ③登记清除：[unregisterEvicted] 把被淘汰音频反推 trackId 并移除歌词登记。
 * （②sidecar 连带在 CacheQuota.evictAudioWithSidecars；②路径校验在
 * QueueIndexPolicy.isUsablePath。）
 *
 * 为什么必须清登记：音频被 LRU 淘汰后登记若还留着，宿主按 id 查询会拿到
 * 「幽灵歌词」（音频已不在，歌词与任何可播内容都对不上），rawById/metaById
 * 也成了悬空数据。删文件与清登记在同一刀里完成，否则就是新的错配源（R5 同源）。
 */
object CacheEvictionGuard {

    /** 邻位保护半径（用户原话：当前播放队列邻位 ±4 首）。 */
    const val NEIGHBOR_RADIUS = 4

    /**
     * 邻位保护豁免集：邻位曲目按「当前请求音质档」枚举全部可能的缓存文件名
     * （AudioCache.localFileOrNull 查找时就是按这些名字找的，口径一致）。
     * 当前曲不在队列（启动期/歌单外播放）返回空集 —— 零豁免，行为与旧版一致。
     *
     * 文件名由 [fileNames] 给出，默认问 AudioCache：索引里登记的「曲名 - 歌手」名，
     * 加上旧命名的全部容器扩展名（还没收编的旧缓存）。测试里 AudioCache 未配置时
     * 就只有旧命名那部分。
     */
    fun keepNamesFor(
        queue: List<Song>,
        currentTrackId: String,
        radius: Int = NEIGHBOR_RADIUS,
        quality: String = Settings.requestQuality(),
        fileNames: (key: String, quality: String) -> Set<String> = AudioCache::fileNamesFor,
    ): Set<String> {
        val idx = queue.indexOfFirst { trackIdOf(it) == currentTrackId }
        if (idx < 0) return emptySet()
        val names = HashSet<String>()
        val c = idx.coerceIn(0, queue.lastIndex)
        for (d in -radius..radius) {
            val i = c + d
            if (i < 0 || i > queue.lastIndex) continue
            val stem = cacheStemOf(queue[i].hash, queue[i].albumAudioId) ?: continue
            names.addAll(fileNames(stem, quality))
        }
        return names
    }

    /**
     * @param evicted 淘汰清单（可混入 sidecar/封面文件，内部按音频扩展名过滤；
     *   传混合列表是安全的）
     * @return 反推出的 trackId 集合（供调用方日志）
     */
    fun unregisterEvicted(evicted: List<File>): Set<String> {
        val ids = HashSet<String>()
        for (f in evicted) {
            if (f.extension.lowercase() !in CACHE_AUDIO_EXTS) continue
            // 文件属于哪首歌：问索引（曲名命名），再退回旧命名 `<hash>-<音质>` 的解析。
            // 都认不出（比如索引丢了）就漏清 —— 宁可漏清也不能误清别的曲目。
            val key = runCatching { AudioCache.keyOfCacheFile(f) }.getOrNull() ?: continue
            runCatching { AudioCache.forgetFile(f) }
            val id = "kugou-$key"
            LyricsRegistry.remove(id)
            ids.add(id)
        }
        return ids
    }
}
