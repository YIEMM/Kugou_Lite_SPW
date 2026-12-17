package cn.spw.kugou.lite.sidecar

import java.io.File
import java.util.Locale

/**
 * 缓存目录容量上限（用户需求 2026-11-21：默认 1 GB，LRU 淘汰）。
 *
 * 淘汰顺序 = 文件 lastModified 从旧到新（越久没用越先淘汰）。
 * 这里把 `lastModified` 当作「最近使用时间」读：前提是写缓存与命中缓存的
 * 路径都续命 mtime（AudioCache 的下载与命中路径，见 F36-R4），否则它退化为
 * 「下载时间」，天天用的文件反而最先被淘汰。
 *
 * G7（2026-11-29）：音频目录的淘汰请用 [evictAudioWithSidecars] —— 音频与
 * 同主干的歌词 / 封面 sidecar 必须同生共死；[enforce] 是通用按文件 LRU
 * （封面缩略图目录等没有 sidecar 概念的目录继续用它）。
 *
 * 两个目录里都有索引文件（[CacheIndex.FILE_NAME]）：它记录「哈希 → 文件名」，
 * 被淘汰掉等于丢了全部歌的归属。音频目录这边由 [evictAudioWithSidecars] 自己豁免；
 * 封面目录用 [enforce] 时调用方要把它放进 `keepNames`。
 */
object CacheQuota {

    /** 默认容量上限：1 GB。 */
    const val DEFAULT_LIMIT_BYTES: Long = 1L * 1024L * 1024L * 1024L

    /**
     * 强制目录总大小不超过 [limitBytes]（通用按文件 LRU）。
     *
     * @param keepNames 豁免文件名集合（如正在播放的音频、索引文件），不参与淘汰也不计入必删
     * @return 被删除的文件（按淘汰顺序）
     */
    fun enforce(
        dir: File,
        limitBytes: Long,
        keepNames: Set<String> = emptySet(),
        // 2026-12-17（A4/C）：封面目录的文件名来自「曲名 - 歌手」标签，与邻位音频文件名只差扩展名/
        // 可选 `[音质]` 后缀。传入邻位音频主干集合（小写、去后缀）即可让邻位曲目的封面一起豁免。
        keepStems: Set<String> = emptySet(),
    ): List<File> {
        val files = dir.listFiles()?.filter { it.isFile } ?: return emptyList()
        var total = files.sumOf { it.length() }
        if (total <= limitBytes) return emptyList()
        fun isKept(f: File): Boolean = f.name in keepNames ||
            (keepStems.isNotEmpty() && coverStemKey(f.name) in keepStems)
        val removable = files.filter { !isKept(it) }
        val keep = files.filter(::isKept).sumOf { it.length() }

        val evictable = removable.sortedBy { it.lastModified() }
        val removed = mutableListOf<File>()
        for (f in evictable) {
            if (total - keep <= limitBytes) break
            val size = f.length()
            if (f.delete()) {
                total -= size
                removed.add(f)
            }
        }
        return removed
    }

    /** 封面文件名的比较用主干：小写、去掉扩展名与末尾 `[128]`/`[flac]` 音质后缀。 */
    internal fun coverStemKey(fileName: String): String {
        var s = fileName.substringBeforeLast('.').lowercase(Locale.ROOT)
        val suffix = Regex("\\s*\\[[^\\]]+\\]\\s*$").find(s)
        if (suffix != null) s = s.substring(0, suffix.range.first)
        return s
    }

    /**
     * G7 三件套②（2026-11-29）：音频缓存专用 LRU 淘汰
——音频与同主干的
     * `.lrc`/`.krc`/封面原子同生共死。
     *
     * ## 为什么不能用 [enforce] 直接管 audio-cache
     *
     * enforce 把目录里所有文件（含歌词 sidecar）按体积统一参与 LRU，删谁只看
     * mtime：音频删了歌词留下（孤立歌词会被下次点歌误命中 → 歌词错配，与 R5
     * 同源），或歌词先删音频还在（无歌词）。这里以「音频条目」为淘汰单位：
     * 音频 + 同主干 sidecar 一起删；音频不在的孤立歌词作为独立条目随配额回收；
     * 音频删失败（被占用）就整组跳过，绝不留下「音频在、歌词没了」。
     *
     * ## 同一首歌的 mp3 与 flac 共用一份歌词
     *
     * 「曲名 - 歌手」命名下，同一首歌的不同音质若扩展名不同，主干相同，
     * 共用 `曲名 - 歌手.lrc`（带 `[音质]` 标签的条目有自己的主干）。所以删掉
     * 一个音频后，同主干还有别的音频活着（另一个音质、或被豁免的那一个）时，
     * sidecar 必须留下；最后一个音频删掉时才跟着删。
     *
     * @param keepNames 豁免的音频文件名（邻位保护，见 CacheEvictionGuard.keepNamesFor）；
     *   豁免音频的 sidecar 一并豁免
     * @return 被删除的音频文件（sidecar 与孤立歌词不混入返回值）
     */
    fun evictAudioWithSidecars(dir: File, limitBytes: Long, keepNames: Set<String> = emptySet()): List<File> {
        val files = dir.listFiles()?.filter { it.isFile } ?: return emptyList()
        if (files.isEmpty()) return emptyList()
        val audioFiles = files.filter { isAudioCacheFile(it) }
        fun stemOf(f: File) = f.nameWithoutExtension.lowercase(Locale.ROOT)
        val sidecars = files.filter { it.extension.lowercase() in CACHE_SIDECAR_EXTS }
            .groupBy { stemOf(it) }
        val audioStems = audioFiles.mapTo(HashSet()) { stemOf(it) }
        // 淘汰条目 = (文件, mtime)：音频条目以音频本体计，sidecar 跟着它走；
        // 孤立 sidecar / 杂项文件（cover-*、下载残留等）按单文件条目参与。
        // 索引文件永不参与：它不是缓存内容，是全部缓存的归属表。
        val entries = mutableListOf<Pair<File, Long>>()
        for (a in audioFiles) entries.add(a to a.lastModified())
        for (f in files) {
            if (f in audioFiles || f.name == CacheIndex.FILE_NAME) continue
            if (f.extension.lowercase() in CACHE_SIDECAR_EXTS && stemOf(f) in audioStems) continue
            entries.add(f to f.lastModified())
        }
        var total = files.sumOf { it.length() }
        if (total <= limitBytes) return emptyList()
        val (kept, evictable) = entries.partition { e -> e.first.name in keepNames }
        val protectedBytes = kept.sumOf { e -> e.first.length() }
        val removedAudio = mutableListOf<File>()
        for ((file, _) in evictable.sortedBy { it.second }) {
            if (total - protectedBytes <= limitBytes) break
            if (file in audioFiles) {
                // 音频先删：删失败（被占用/已消失）整组跳过，避免「音频在、歌词没了」
                // 字节必须**在删除前**捕获：File.length() 对已删除文件返回 0，
                // 删后再求和会让 total 永不下降 → 循环不 break → 连锁多删到只剩豁免
                // （真机灾难：整库被清空）。这是本函数首版踩过的坑，测试
                // CacheQuotaSidecarEvictionTest 已锁定。
                val audioBytes = file.length()
                val audioOk = runCatching { file.delete() }.getOrDefault(false) || !file.exists()
                if (!audioOk) continue
                total -= audioBytes
                removedAudio.add(file)
                val stem = stemOf(file)
                // 同主干还有别的音频活着 → sidecar 留给它
                val siblingsAlive = audioFiles.any { it != file && stemOf(it) == stem && it.exists() }
                if (!siblingsAlive) {
                    for (sc in sidecars[stem].orEmpty()) {
                        val len = sc.length()
                        if (runCatching { sc.delete() }.getOrDefault(false)) total -= len
                    }
                }
            } else {
                val len = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) total -= len
            }
        }
        return removedAudio
    }

    /** 目录总大小（字节）。 */
    fun usage(dir: File): Long = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
}
