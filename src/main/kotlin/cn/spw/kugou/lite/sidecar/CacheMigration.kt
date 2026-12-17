package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.File
import java.util.Locale

/**
 * 旧缓存（`<hash>-<音质>.<ext>`）收编到「曲名 - 歌手」下（用户需求 2026-12-05）。
 *
 * ## 为什么要有这一步
 *
 * 命名规则改了，但磁盘上已有几百首按旧命名缓存的歌曲（本机实测 492 个音频、5.1 GB）。
 * 不收编的话它们永远命中不了，全部重新下载一遍，旧文件还留着占盘。
 *
 * ## 两个入口，同一套收编逻辑（[adoptLegacyCache]）
 *
 * 1. **播放时收编**：`AudioCache.localFileOrNull` / `ensureLocal` 在索引里找不到时，
 *    按旧命名再探一次，找到就改名。这时手里有 `Song`，曲名歌手是现成的；
 * 2. **后台扫描**（[sweepLegacyCache]）：启动后与每次换队列后各跑一轮，按音频文件
 *    **内嵌的**标题/歌手标签（[AudioTags]）改名。没有标签的文件留给入口 1。
 *
 * ## 宿主正在引用的文件不能动
 *
 * 宿主重启后会恢复上次的播放队列，队列项里记的是旧的哈希文件名。把这些文件改了名，
 * 恢复出来的队列就全部指向不存在的文件 —— 升级后第一件事就是「原来的队列播不了」。
 * 所以后台扫描拿 `TrackWatcher.hostQueueLocalPaths` 的结果做豁免；读不到队列状态时
 * 这轮干脆不改名（调用方负责），播放时收编不受影响（那时队列正在被重建，新路径
 * 会一起写进去）。
 */

/** 路径的比较口径：绝对路径、小写、反斜杠（Windows 文件系统不分大小写）。 */
internal fun normalizeCachePath(file: File): String =
    file.absolutePath.lowercase(Locale.ROOT).replace('/', '\\')

/**
 * 目录里**没在索引里登记**的文件主干 → 它们占用的扩展名。
 * 起新名字时给它们让位：可能是索引丢失前的旧文件，不能想当然当成同一首歌去覆盖。
 */
internal fun unregisteredStems(dir: File, index: CacheIndex): Map<String, MutableSet<String>> {
    val out = HashMap<String, MutableSet<String>>()
    val files = dir.listFiles() ?: return out
    for (f in files) {
        if (!f.isFile) continue
        val n = f.name
        if (n == CacheIndex.FILE_NAME || n.endsWith(".part") || n.endsWith(".flactmp") || n.endsWith(".tmp")) continue
        if (index.findByFile(n) != null) continue
        out.getOrPut(f.nameWithoutExtension.lowercase(Locale.ROOT)) { mutableSetOf() }
            .add(f.extension.lowercase(Locale.ROOT))
    }
    return out
}

/** 「这个主干（配这个扩展名）在磁盘上有没有没登记的文件」。`ext == null` 表示任意扩展名。 */
private fun Map<String, MutableSet<String>>.taken(
    stem: String,
    ext: String?,
): Boolean {
    val exts = this[stem.lowercase(Locale.ROOT)] ?: return false
    return ext == null || ext.lowercase(Locale.ROOT) in exts
}

/** 起名字时用的让位判定（给 [CacheIndex.allocate]）。 */
internal fun takenOnDisk(dir: File, index: CacheIndex): (String, String?) -> Boolean {
    val unregistered = unregisteredStems(dir, index)
    return { stem, ext -> unregistered.taken(stem, ext) }
}

/**
 * 把一份旧命名的缓存改名到曲名下并登记进索引。
 *
 * 一起动的有三样：音频、同名歌词 sidecar、这首歌的封面（旧命名是 `cover-<hash>.img`）。
 * 同一首歌的另一个音质已经先改过名时，歌词/封面以先到的那份为准，旧的那份是重复，
 * 清掉（歌词例外：旧的那份版本更新就替换，见 [needsLrcRewrite]）。
 *
 * @param lock 与并发收编、新下载起名共用的锁（[AudioCache] 持有）
 * @param protectedPaths 宿主队列正在引用的文件（[normalizeCachePath] 口径）；在名单里的不改名。
 *   播放时收编原先假定「播到它的时候队列正在被重建」，但接管宿主恢复的队列之后，
 *   队列里**其余**的项还指着旧文件名，改了名它们就指向不存在的文件。
 * @return 改名后的音频；改名失败（正被宿主占用等）或在保护名单里返回 null —— 索引不留痕，旧文件原样可用
 */
internal fun adoptLegacyCache(
    dir: File,
    index: CacheIndex,
    lock: Any,
    key: String,
    quality: String,
    ext: String,
    title: String,
    artist: String,
    protectedPaths: Set<String> = emptySet(),
): File? = synchronized(lock) {
    // 别的线程可能刚收编过同一份
    index.find(key, quality)?.let { e ->
        val f = File(dir, e.fileName)
        if (AudioCache.isPlausibleAudio(f)) return f
    }
    val legacy = File(dir, legacyAudioName(key, quality, ext))
    if (!AudioCache.isPlausibleAudio(legacy)) return null
    if (normalizeCachePath(legacy) in protectedPaths) {
        Diag.info(AudioCache.TAG, "旧缓存被宿主队列引用，暂不改名：${legacy.name}")
        return null
    }
    val entry = index.allocate(key, quality, ext, displayBase(title, artist, key), takenOnDisk(dir, index))
    val target = File(dir, entry.fileName)
    if (!legacy.renameTo(target)) {
        // 宿主正开着这个文件时 Windows 不许改名：登记撤回，调用方照常用旧文件
        index.remove(key, quality)
        Diag.info(AudioCache.TAG, "旧缓存改名失败（文件被占用，稍后再试）：${legacy.name}")
        return null
    }
    moveSidecars(dir, "$key-$quality", entry.stem)
    moveLegacyCover(dir, key, entry.stem)
    Diag.info(AudioCache.TAG, "旧缓存已改名为曲名：${legacy.name} → ${target.name}")
    target
}

/** 旧主干的歌词 / 封面挪到新主干下。 */
internal fun moveSidecars(dir: File, oldStem: String, newStem: String) {
    if (oldStem.equals(newStem, ignoreCase = true)) return
    for (ext in CACHE_SIDECAR_EXTS) {
        val old = File(dir, "$oldStem.$ext")
        if (!old.isFile) continue
        val new = File(dir, "$newStem.$ext")
        if (!new.exists()) {
            runCatching { old.renameTo(new) }
            continue
        }
        // 同一首歌的另一个音质已经有一份同名的
        val replace = ext == "lrc" && runCatching {
            needsLrcRewrite(new.readText(Charsets.UTF_8)) && !needsLrcRewrite(old.readText(Charsets.UTF_8))
        }.getOrDefault(false)
        if (replace) runCatching { replaceByMove(old, new) } else runCatching { old.delete() }
    }
}

/** 旧命名的封面 `cover-<hash>.img` 挪到歌名下，扩展名按文件头改成 jpg / png。 */
internal fun moveLegacyCover(dir: File, key: String, newStem: String) {
    val old = File(dir, "cover-$key.img")
    if (!old.isFile || old.length() == 0L) return
    val bytes = runCatching { old.readBytes() }.getOrNull() ?: return
    val new = File(dir, "$newStem.${imageExt(bytes)}")
    if (new.exists()) {
        runCatching { old.delete() } // 重复的一份
        return
    }
    runCatching { old.renameTo(new) }
}

/** 一轮后台扫描的结果。 */
internal data class LegacySweepResult(
    /** 成功改名的音频数。 */
    val renamed: Int = 0,
    /** 宿主队列正在引用、这轮没动的。 */
    val protectedCount: Int = 0,
    /** 文件里没有标题/歌手标签的，等播到那首歌再改。 */
    val noTags: Int = 0,
    /** 改名失败（被占用等）的。 */
    val failed: Int = 0,
    /** 索引里已有别的登记或不是旧命名文件，不需要动的。 */
    val skipped: Int = 0,
) {
    val touched: Boolean get() = renamed + protectedCount + noTags + failed > 0
}

/**
 * 后台扫描：把目录里旧命名的音频按内嵌标签改名。
 *
 * 顺序是「同一首歌里音质高的先改」：光杆主干 `曲名 - 歌手` 给高音质，同扩展名的
 * 低音质拿到 `曲名 - 歌手 [128]`（不同扩展名不撞，各用光杆主干）。
 *
 * @param protectedPaths 不许动的文件（[normalizeCachePath] 口径）
 * @param readTags 读内嵌标题歌手；返回 null 表示读不到，这个文件这轮不动
 */
internal fun sweepLegacyCache(
    dir: File,
    index: CacheIndex,
    lock: Any,
    protectedPaths: Set<String>,
    readTags: (File) -> AudioTags.TitleArtist?,
    // 2026-12-17（A4/C）：长扫描期间宿主可能换队列/补地址（几十分钟的扫描尤其明显）。
    // 传了 provider 就每个文件改名之前重新读一次当前保护名单（读不到按受保护处理，宁可不改）。
    protectedPathsProvider: (() -> Set<String>?)? = null,
): LegacySweepResult {

    val files = dir.listFiles()?.filter { it.isFile } ?: return LegacySweepResult()
    val legacy = files
        .mapNotNull { f -> parseLegacyAudioName(f.name)?.let { f to it } }
        // 索引里有登记的是「曲名恰好长得像旧命名」的文件，不是旧缓存
        .filter { (f, _) -> index.findByFile(f.name) == null }
        .sortedWith(
            compareBy<Pair<File, LegacyName>> { it.second.key }
                .thenByDescending { qualityRank(it.second.quality) }
                .thenByDescending { it.first.lastModified() },
        )
    var renamed = 0
    var protected = 0
    var noTags = 0
    var failed = 0
    var skipped = 0
    for ((f, info) in legacy) {
        val currentProtected: Set<String>? = if (protectedPathsProvider != null) {
            runCatching { protectedPathsProvider.invoke() }.getOrNull()
        } else {
            protectedPaths
        }
        if (currentProtected == null || normalizeCachePath(f) in currentProtected) {
            protected++
            continue
        }

        if (index.find(info.key, info.quality) != null) {
            // 这首歌这一档已经登记在别的文件名下：这份是索引丢失时留下的重复，不碰
            skipped++
            continue
        }
        val tags = runCatching { readTags(f) }.getOrNull()
        if (tags == null) {
            noTags++
            continue
        }
        val moved = runCatching {
            adoptLegacyCache(dir, index, lock, info.key, info.quality, info.ext, tags.title, tags.artist)
        }.getOrNull()
        if (moved != null) renamed++ else failed++
    }
    return LegacySweepResult(renamed, protected, noTags, failed, skipped)
}
