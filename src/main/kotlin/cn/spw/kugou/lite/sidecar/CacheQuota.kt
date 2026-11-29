package cn.spw.kugou.lite.sidecar

import java.io.File

/**
 * 缓存目录容量上限（用户需求 2026-11-21：默认 1 GB，LRU 淘汰）。
 *
 * 淘汰顺序 = 文件 lastModified 从旧到新（越久没用越先淘汰）。
 * 这里把 `lastModified` 当作「最近使用时间」读：前提是写缓存与命中缓存的
 * 路径都续命 mtime（AudioCache 的下载与命中路径，见 F36-R4），否则它退化为
 * 「下载时间」，天天用的文件反而最先被淘汰。
 *
 * G7（2026-11-29）：音频目录的淘汰请用 [evictAudioWithSidecars] —— 音频与
 * 同名歌词 sidecar 必须同生共死；[enforce] 是通用按文件 LRU（封面等没有
 * sidecar 概念的目录继续用它）。
 */
object CacheQuota {

    /** 默认容量上限：1 GB。 */
    const val DEFAULT_LIMIT_BYTES: Long = 1L * 1024L * 1024L * 1024L

    /** 音频缓存目录与音频同生共死的歌词 sidecar 扩展名（小写）。 */
    private val SIDECAR_EXTS = setOf("lrc", "krc")

    /**
     * 强制目录总大小不超过 [limitBytes]（通用按文件 LRU）。
     *
     * @param keepNames 豁免文件名集合（如正在播放的音频），不参与淘汰也不计入必删
     * @return 被删除的文件（按淘汰顺序）
     */
    fun enforce(dir: File, limitBytes: Long, keepNames: Set<String> = emptySet()): List<File> {
        val files = dir.listFiles()?.filter { it.isFile } ?: return emptyList()
        var total = files.sumOf { it.length() }
        if (total <= limitBytes) return emptyList()
        val removable = files.filter { it.name !in keepNames }
        val keep = files.filter { it.name in keepNames }.sumOf { it.length() }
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

    /**
     * G7 三件套②（2026-11-29）：音频缓存专用 LRU 淘汰——音频与同名 `.lrc`/`.krc`
     * 原子同生共死。
     *
     * ## 为什么不能用 [enforce] 直接管 audio-cache
     *
     * enforce 把目录里所有文件（含歌词 sidecar）按体积统一参与 LRU，删谁只看
     * mtime：音频删了歌词留下（孤立歌词会被下次点歌误命中 → 歌词错配，与 R5
     * 同源），或歌词先删音频还在（无歌词）。这里以「音频条目」为淘汰单位：
     * 音频 + 同名 sidecar 一起删；音频不在的孤立歌词作为独立条目随配额回收；
     * 音频删失败（被占用）就整组跳过，绝不留下「音频在、歌词没了」。
     *
     * @param keepNames 豁免的音频文件名（邻位保护，见 CacheEvictionGuard.keepNamesFor）；
     *   豁免音频的 sidecar 一并豁免
     * @return 被删除的音频文件（sidecar 与孤立歌词不混入返回值）
     */
    fun evictAudioWithSidecars(dir: File, limitBytes: Long, keepNames: Set<String> = emptySet()): List<File> {
        val files = dir.listFiles()?.filter { it.isFile } ?: return emptyList()
        if (files.isEmpty()) return emptyList()
        val audioFiles = files.filter { f ->
            f.extension.lowercase() in CACHE_AUDIO_EXTS &&
                !f.name.startsWith("cover-") && !f.name.endsWith(".part")
        }
        val audioStems = audioFiles.mapTo(HashSet()) { it.nameWithoutExtension }
        // 淘汰条目 = (待删文件组, mtime)：音频条目头部是音频本体（sidecar 跟组同删）；
        // 孤立 sidecar / 杂项文件（cover-*、下载残留等）按单文件条目参与。
        val entries = mutableListOf<Pair<List<File>, Long>>()
        for (a in audioFiles) {
            val sidecars = files.filter {
                it.extension.lowercase() in SIDECAR_EXTS && it.nameWithoutExtension == a.nameWithoutExtension
            }
            entries.add((listOf(a) + sidecars) to a.lastModified())
        }
        for (f in files) {
            if (f in audioFiles) continue
            if (f.extension.lowercase() in SIDECAR_EXTS && f.nameWithoutExtension in audioStems) continue
            entries.add(listOf(f) to f.lastModified())
        }
        var total = files.sumOf { it.length() }
        if (total <= limitBytes) return emptyList()
        val (kept, evictable) = entries.partition { e -> e.first[0].name in keepNames }
        val protectedBytes = kept.sumOf { e -> e.first.sumOf { it.length() } }
        val removedAudio = mutableListOf<File>()
        for (e in evictable.sortedBy { it.second }) {
            if (total - protectedBytes <= limitBytes) break
            val group = e.first
            val audio = group.first()
            // 音频先删：删失败（被占用/已消失）整组跳过，避免「音频在、歌词没了」
            // 字节必须**在删除前**捕获：File.length() 对已删除文件返回 0，
            // 删后再求和会让 total 永不下降 → 循环不 break → 连锁多删到只剩豁免
            // （真机灾难：整库被清空）。这是本函数首版踩过的坑，测试
            // CacheQuotaSidecarEvictionTest 已锁定。
            val groupBytes = group.sumOf { it.length() }
            val audioOk = runCatching { audio.delete() }.getOrDefault(false) || !audio.exists()
            if (!audioOk) continue
            if (group.size > 1) group.drop(1).forEach { runCatching { it.delete() } }
            total -= groupBytes
            if (audio.extension.lowercase() in CACHE_AUDIO_EXTS) removedAudio.add(audio)
        }
        return removedAudio
    }

    /** 目录总大小（字节）。 */
    fun usage(dir: File): Long = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
}