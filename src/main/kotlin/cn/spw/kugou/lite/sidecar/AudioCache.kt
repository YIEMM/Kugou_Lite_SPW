package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

/**
 * 音频下载缓存。
 *
 * ## 为什么必须下载成本地文件
 *
 * 宿主对「曲库外的 HTTP 曲目」经常**根本不去打开** —— 这来自 SPW_connect_Moe
 * 网易云插件的实证注释：
 *
 * > Detects a selected HTTP item that the host never opens.
 * > **Position/Ready are not audio evidence.**
 *
 * 表现是：播放栏显示歌名、播控按钮齐全、SMTC 也有曲目信息，但
 * `PlaybackStatus = Stopped`，宿主从未发起取流。
 *
 * 本地文件路径是宿主最成熟的播放通路，不依赖外部音源机制。所以取流成功后
 * 先把音频下载到插件数据目录，再用本地绝对路径入队。
 *
 * ## 缓存策略
 *
 * 缓存的**身份**是取流键（hash / album_audio_id）+ 请求音质，因此：
 * - 同一首歌重复播放**不重复下载**
 * - 不同音质档位是不同的键，互不覆盖
 *
 * 文件的**名字**则是「曲名 - 歌手」（用户需求 2026-12-05，有歌词显示软件要按歌名
 * 找文件），由 [CacheIndex] 维护「键 + 音质 → 文件名」的对照：
 *
 * ```text
 * 夏空 - 高桥优.flac   音频        夏空 - 高桥优.lrc / .krc   歌词（与音频同主干）
 * 夏空 - 高桥优.jpg    封面        夏空 - 高桥优 [128].mp3    同一首歌的另一个同为 mp3 的音质
 * ```
 *
 * 查找永远按键走索引，不按曲名算：同一首歌在不同接口里的曲名写法可能不同，
 * 按曲名拼路径会时准时不准。旧命名 `<hash>-<音质>.<ext>` 的缓存在下次访问时
 * 被收编改名（见 CacheMigration）。
 *
 * 下载用 `.part` 临时文件 + 原子改名：下载中断不会留下半截文件被误当成完整音频。
 */
/**
 * 歌词文件生成器版本。
 *
 * 每改一次歌词生成逻辑（尤其是译文提取）就 +1 —— 旧版本的 `.lrc`
 * 会因此被重写，不会永远留着无译文的旧文件（用户反馈「有些歌词没有翻译」）。
 *
 * - v2：KRC `[language:]` 译文提取（type=1）
 * - v3：加版本戳 + 陈旧缓存失效。v2 之前写出的文件没有戳，
 *   而「已有非空 .lrc 就跳过」让它们永远不会被新代码覆盖。
 * - v4：头部始终补 `[offset:]`、丢弃酷狗内部 `[id:]`。
 *   缺 `[offset:]` 的歌词宿主会判为「无歌词」（用户反馈「人是猫」）。
 *   旧缓存带着 v3 的戳，必须升级版本号才能让它们被重写。
 * - v5：丢弃 `[total:]`。它的值是 0 时宿主把歌词时长算成 0，
 *   直接判为「无歌词」（用户反馈「第一次播放仍然没有歌词」，
 *   带 `[total:0]` 的文件全部中招）。
 * - v7：翻译行**必须与原文行同时间戳**。v6 曾把译文改成 +10ms，
 *   导致宿主把译文当成独立歌词行（主/译文交替、逐字失效）。
 *   宿主靠相同时间戳把下一行识别为上一行的 `pureSubText`。
 */
const val LRC_GENERATOR_VERSION = "v7"

/** 生成器标记，写进 `[by:]` 标签。 */
private const val GENERATOR_TAG = "KugouLite/$LRC_GENERATOR_VERSION"

/**
 * 已有 `.lrc` 是否需要重写：头部 `[by:]` 是否带当前版本的生成器戳。
 * 早期文件（`[by:]` 为空或没有戳）一律重写。
 */
fun needsLrcRewrite(existing: String): Boolean = !existing.contains(GENERATOR_TAG)

/** 给生成的歌词文本加上生成器标记（放在头部元信息里，并去掉旧的 `[by:]` 行）。 */
fun withGeneratorTag(text: String): String {
    val cleaned = text.lineSequence()
        .filterNot { it.trimStart().startsWith("[by:") }
        .joinToString("\n")
    return "[by:$GENERATOR_TAG]" + "\n" + cleaned
}

/**
 * 已知的音频容器扩展名。
 *
 * 查找缓存时逐个探测：`ensureLocal` 按上游返回的容器写文件（mp3 / flac / m4a…），
 * 而查找侧**不知道**当时拿到的是哪种，只能枚举。
 *
 * 曾经只探测 `mp3` —— 无损缓存写成了 `.flac` 却永远查不到，
 * 于是每次播放都重新下载（BUG-07）。真机上表现为「无损总是慢、磁盘里堆着同一首歌」。
 */
internal val CACHE_AUDIO_EXTS: List<String> = listOf("mp3", "flac", "m4a", "ogg", "aac", "wav")

/**
 * 缓存键净化：只保留字母数字与 `-` `_`，其余一律替换成 `_`。
 *
 * **这是安全边界，不是排版**：`key` 来自上游 hash / `albumAudioId`，
 * 直接拼进 `File(cacheDir, "$key.$ext")` 时，万一上游返回 `../../x`，
 * 就能把文件写出缓存目录（BUG-36）。
 */
internal fun sanitizeCacheKey(raw: String): String {
    val sb = StringBuilder(raw.length)
    for (ch in raw) {
        sb.append(if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_')
    }
    return sb.toString().trim('_').ifBlank { "unknown" }
}

/**
 * 缓存键：`hash` 优先，其次 `albumAudioId`；两者都空返回 null。
 *
 * 这是缓存的**身份**（进索引、进歌词登记），不再是文件名主干 —— 文件名是
 * 「曲名 - 歌手」，由 [CacheIndex] 对照（2026-12-05 起）。净化后的结果不含路径
 * 字符；它只在兜底时（曲名歌手都没有）才会成为文件名的一部分。
 */
internal fun cacheStemOf(hash: String, albumAudioId: String): String? {
    val raw = hash.ifBlank { albumAudioId }.trim()
    if (raw.isBlank()) return null
    return sanitizeCacheKey(raw)
}

/**
 * **旧命名**的文件名：`<键>-<音质>.<ext>`（2026-12-05 之前的写法）。
 *
 * 现在只用于两件事：按旧命名找到还没收编的旧缓存（见 CacheMigration），
 * 以及给还没收编的旧缓存算淘汰豁免。新文件一律叫「曲名 - 歌手」，不经过这里。
 *
 * ## 为什么音质是身份的一部分（BUG-08）
 *
 * 音质档位曾经不是缓存键的一部分：设置从「标准」切到「无损」后，仍然命中
 * 之前那份 128k 文件 —— 用户切了音质却听不出任何变化，还以为设置没生效。
 *
 * 音质参数用的是**用户请求的档位**（`Settings.requestQuality()`），不是服务端
 * 实际给的：`resolveQualityChain()` 会回退（请求 flac 拿到 320 是常态），
 * 若按实际档位登记，下次请求 flac 就查不到，又退化成重复下载。
 *
 * 音质为空时按标准档（128）兜底，避免出现 `ABC-.mp3` 这种无法复现的名字。
 */
internal fun cacheName(stem: String, quality: String, ext: String): String {
    val q = sanitizeCacheKey(quality.ifBlank { "128" })
    // **扩展名也必须净化**（N04）：它是安全边界，不是排版。
    //
    // BUG-36 当初只覆盖了 key 与音质，漏了扩展名；而 extName 来自上游
    // 响应，若返回 "../../../evil" 就能把文件写出缓存目录。
    // 这里只保留字母数字，并且**必须以已知音频容器为准**，
    // 否则回退 mp3 —— 避免 "mp3/../../x" 这类绕过。
    val rawExt = ext.ifBlank { "mp3" }.lowercase().trim()
    val e = rawExt.takeIf { it in CACHE_AUDIO_EXTS } ?: "mp3"
    return "$stem-$q.$e"
}

/**
 * 曲目 id，必须与 PlaybackBridge.buildTrackId 完全一致，
 * 否则宿主传给 PlaybackExtensionPoint 的 id 与注册表对不上。
 */
internal fun trackIdOf(song: Song): String =
    "kugou-${song.hash.ifBlank { song.albumAudioId }}"

/**
 * 下载流的**结束方式**：完整性判定的第三个输入（[AudioCache.downloadLooksComplete]）。
 *
 * ## 为什么需要它
 *
 * 响应带 Content-Length 时，「收到多少字节」足够判断完整与否；chunked 响应没有长度，取流接口
 * 也可能没声明文件大小 —— 这时唯一的信号是流**怎么结束的**：
 *
 * - [CLEAN_EOF]：`read` 返回 -1。对端正常收尾（chunked 的终止块、定长响应读满）；
 * - [ABORTED]：没读到流尾就结束了。读异常、超过大小上限都算。
 *
 * JDK 的 chunked 输入流在终止块之前断开会抛 `IOException: Premature EOF`（graalvm-25 实测，
 * 断在块边界也一样），不会静默返回 -1 —— 所以「长度未知 + 读到 -1」确实是正常收尾。
 */
internal enum class StreamEnd {
    /** `read` 返回 -1，对端正常收尾。 */
    CLEAN_EOF,

    /** 没读到流尾：读异常或超过大小上限。 */
    ABORTED,
}

object AudioCache {

    internal const val TAG = "cache"

    /** 单文件大小上限，防御异常响应把磁盘塞满。 */
    private const val MAX_BYTES = 200L * 1024 * 1024

    @Volatile
    private var dir: File? = null

    /** 「键 + 音质 → 文件名」的索引（[CacheIndex]）；未 configure 时 null。 */
    @Volatile
    private var index: CacheIndex? = null

    /** 收编旧缓存、给新下载起名共用的锁：两件事都是「查索引 → 改名 → 登记」，不能交错。 */
    private val migrateLock = Any()

    /** 缓存条目内存快照与单飞扫描锁：支持冷启动预热、设置页与缓存管理页 0ms 共享。 */
    private val entriesLock = Any()
    @Volatile
    private var cachedEntries: List<CacheEntry>? = null
    @Volatile
    private var cachedEntriesAtMs: Long = 0L
    private const val ENTRIES_TTL_MS = 30_000L

    /** 仅供测试/配额维护：当前音频缓存目录（未 configure 时 null）。 */
    fun audioDirForTest(): File? = dir

    fun configure(baseDir: File) {
        val cacheDir = File(baseDir, "audio-cache").apply { mkdirs() }
        dir = cacheDir
        index = CacheIndex.open(cacheDir)
        invalidateEntriesCache()
        sweepDownloadResidue(cacheDir)
    }

    /** 非阻塞读取当前内存快照（无盘 I/O，用于 UI 首帧零等待直出）。 */
    fun peekCachedEntries(): List<CacheEntry>? = cachedEntries

    /** 使条目内存快照失效（新文件落盘或外部目录变更时调用）。 */
    fun invalidateEntriesCache() {
        cachedEntries = null
        cachedEntriesAtMs = 0L
    }

    /**
     * R-2（审查）：清扫下载中断残留（`*.part` / `*.flactmp` / `*.id3tmp`）。
     *
     * listAudioFiles 已排除这些扩展名（不进缓存表、不参与 LRU），所以它们只是
     * **白白占盘**：进程被杀/断电时 ensureLocal 正在写的 part、FlacTagWriter
     * 正在写的 flactmp、Id3CoverWriter 正在写的 id3tmp 都会残留，且没有任何清理面回收。
     * 装机后首次启动 configure 时扫一次即可——那时绝无并发下载（播放器尚未开播），删除安全。
     */
    private fun sweepDownloadResidue(cacheDir: File) {
        val swept = cacheDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".part") || f.name.endsWith(".flactmp") ||
                f.name.endsWith(Id3CoverWriter.TMP_SUFFIX) ||
                f.name == CacheIndex.FILE_NAME + ".tmp")
        }?.onEach { runCatching { it.delete() } }?.count { !it.exists() } ?: 0
        if (swept > 0) Diag.info(TAG, "启动清扫下载残留：$swept 个文件")
    }

    /**
     * 取已缓存的本地音频文件（不触发下载）。
     *
     * 用于「队列预填」：建队列时如果某首歌之前播过，直接拿它的路径，
     * 宿主立刻就能读到封面与歌词，不必再走一次网络。
     *
     * 先按索引找「曲名 - 歌手」的文件；索引里没有再按旧命名
     * （`<key>-<音质>.<ext>`，逐个容器扩展名）探一次，找到就顺手收编改名。
     * 更早的旧命名（`<key>.mp3`，无音质后缀）**有意不再命中** —— 无法判断它是
     * 什么音质，继续命中就等于让 BUG-08 复活。旧文件由用户的「清除缓存」回收。
     */
    fun localFileOrNull(song: Song): File? {
        val cacheDir = dir ?: return null
        val key = cacheStemOf(song.hash, song.albumAudioId) ?: return null
        val hit = existingFile(cacheDir, key, Settings.requestQuality(), song) ?: return null
        // 命中即算「使用」（F36-R4）：队列预填也是一次真实播放意图，
        // 不续命的话预填过的歌仍按下载时间参与 LRU 淘汰。
        touchLastUsed(hit)
        return hit
    }

    /**
     * 「键 + 音质」当前可用的缓存文件；没有返回 null。
     *
     * - 索引里有登记、文件完好 → 就是它；
     * - 索引里有登记、文件没了或坏了 → 登记作废（坏文件清掉），交给调用方重新下载；
     *   但**正有人在下载**这个目标时不算作废（文件要等下载完才出现）；
     * - 索引里没有 → 按旧命名找，找到就收编改名（[adoptLegacyCache]）。
     *   改名失败（宿主正开着这个文件）时照常把旧文件交出去。
     */
    private fun existingFile(cacheDir: File, key: String, quality: String, song: Song): File? {
        val idx = index
        idx?.find(key, quality)?.let { e ->
            val f = File(cacheDir, e.fileName)
            if (isPlausibleAudio(f)) return f
            if (!f.exists() && e.fileName in inFlightKeys) return null
            if (f.isFile) {
                Diag.warn(TAG, "缓存损坏，重新下载：${f.name}（${f.length()} 字节）")
                runCatching { f.delete() }
            }
            idx.remove(key, quality)
        }
        if (idx == null) return null
        for (ext in CACHE_AUDIO_EXTS) {
            val legacy = File(cacheDir, cacheName(key, quality, ext))
            if (!isPlausibleAudio(legacy)) continue
            // 宿主队列还在引用这个文件时不能改名（2026-12-12）。原先这里假定「播到它的时候
            // 队列正在被重建，新路径会一起写进去」；接管宿主重启后恢复的队列之后这个假定
            // 不成立：队列里其余的项还指着旧文件名，改了名它们就指向不存在的文件。
            // 读不到宿主队列时同样不动（与后台扫描 runLegacySweep 同一口径）。
            // 来源未装配（单元测试）时保持原行为。
            val provider = hostQueuePaths
            val protectedPaths: Set<String>? = if (provider == null) {
                emptySet()
            } else {
                runCatching { provider() }.getOrNull()
            }
            if (protectedPaths == null) {
                Diag.info(TAG, "读不到宿主队列，旧缓存暂不改名：${legacy.name}")
                return legacy
            }
            val moved = runCatching {
                adoptLegacyCache(cacheDir, idx, migrateLock, key, quality, ext, song.title, song.singer, protectedPaths)
            }.onFailure {
                Diag.warn(TAG, "收编旧缓存失败（照常用旧文件）：${it.javaClass.simpleName}: ${it.message}")
            }.getOrNull()
            return moved ?: legacy
        }
        return null
    }

    /**
     * 这次的下载该写到哪：按曲名起一个不撞名的文件名，并登记进索引。
     *
     * 并发下载同一首时，后来者经 [existingFile] 看到的是「已登记但文件还没出现」，
     * 走到这里 [CacheIndex.allocate] 返回同一个条目 —— 双方拿到同一个目标文件，
     * 单飞（[acquireInFlightForTest]）才对得上。
     */
    private fun resolveTarget(cacheDir: File, key: String, quality: String, ext: String, song: Song): File =
        synchronized(migrateLock) {
            val idx = index ?: return@synchronized File(cacheDir, cacheName(key, quality, ext))
            // 同一「键 + 音质」正有人在下（哪怕容器不同）：跟着它，别另起一个名字
            idx.find(key, quality)?.let { cur ->
                if (cur.fileName in inFlightKeys) return@synchronized File(cacheDir, cur.fileName)
            }
            val entry = idx.allocate(
                key, quality, ext, displayBase(song.title, song.singer, key), takenOnDisk(cacheDir, idx),
            )
            File(cacheDir, entry.fileName)
        }

    /**
     * 命中缓存时把 mtime 续命到当前时间（F36-R4）。
     *
     * ## 为什么必须续命
     *
     * [CacheQuota] 按 `lastModified()` 从旧到新淘汰，语义是「越久**没用**越先淘汰」。
     * 命中路径如果只读不写，`lastModified` 实际上是**下载时间** —— 天天听的歌
     * 反而是「最旧」的，最先被淘汰，与淘汰语义正好相反。命中即续命之后，
     * mtime 才真正等于「最近一次使用时间」（缓存管理页的「X 天前」口径也随之
     * 从「下载于」变成「最近使用于」）。
     *
     * ## 失败降级
     *
     * `setLastModified` 返回 false（文件被占用，如宿主正在播放它）或抛异常时
     * 只影响本次续命：该文件继续按下载时间参与淘汰，**不影响命中本身**，
     * 也不影响播放。
     */
    private fun touchLastUsed(f: File) {
        try {
            if (!f.setLastModified(System.currentTimeMillis())) {
                Diag.warn(TAG, "缓存续命失败（仍按下载时间淘汰）：${f.name}")
            }
        } catch (t: Throwable) {
            Diag.warn(TAG, "缓存续命异常（仍按下载时间淘汰）：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * 文件是否「看起来是完整音频」（N05）。
     *
     * ## 为什么不能只看体积
     *
     * 下载中断 / 进程被杀会留下几字节的垃圾文件。早期只判 `length() > 0`，
     * 这类文件被当成有效缓存：宿主播放无声，且 `ensureLocal` 认为命中 →
     * **永久无声且永不重下**（用户只能手动清缓存）。
     *
     * ## 判据
     *
     * - 体积下限：一首歌不可能小于 [MIN_AUDIO_BYTES]
     * - 文件头魔数：mp3（ID3 / 帧同步）、flac、ogg、m4a、wav
     *
     * 任一不满足即视为损坏，交给调用方重新下载。
     */
    /** 测试可见别名：单飞测试直接校验文件完好性。 */
    internal fun isPlausibleAudioForTest(f: File): Boolean = isPlausibleAudio(f)

    internal fun isPlausibleAudio(f: File): Boolean {
        if (!f.isFile || f.length() < MIN_AUDIO_BYTES) return false
        // 无损容器（flac/wav）体积下限（真机缺陷 2026-12-11）：30KB 截断 FLAC
        // 头部魔数完好，能骗过「≥8KB + 魔数」判据成为永久坏缓存。一整轨无损
        // 红书音频（44.1kHz/16bit/双声道 ≈ 176KB/s）30 秒就有约 5MB，
        // 1MB 以下不可能是完整曲目 —— 缓存目录里的这类文件只有「截断」一种解释。
        if (f.extension.lowercase() in LOSSLESS_EXTS && f.length() < MIN_LOSSLESS_BYTES) return false
        return runCatching {
            val head = ByteArray(12)
            val read = f.inputStream().use { it.read(head) }
            if (read < 4) return@runCatching false
            hasAudioMagic(head, read, f.extension.lowercase())
        }.getOrDefault(false)
    }

    /** 一首歌的最小合理体积（字节）。8KB 以下不可能是有效音频。 */
    private const val MIN_AUDIO_BYTES = 8L * 1024L

    /** 无损容器（flac/wav）命中校验的最小体积：1MB 以下的「无损曲目」必是截断文件。 */
    internal const val MIN_LOSSLESS_BYTES = 1024L * 1024L

    /** 视为无损、适用 [MIN_LOSSLESS_BYTES] 下限的容器扩展名。 */
    private val LOSSLESS_EXTS = setOf("flac", "wav")

    /**
     * 下载是否完整（纯函数，可单测）。
     *
     * ## 为什么只看 `total > 0` 不够（真机缺陷：China-X 播一半就断）
     *
     * 网络中断时 HTTP 连接断在半路，`input.read` 返回 -1 让循环**正常** break，
     * total 是「已收到那部分」> 0 → 旧实现判成功 → 写进缓存。
     * 而 [isPlausibleAudio] 只查「≥8KB + 容器魔数」，截断的 mp3 完全满足
     * （前 12 字节是正常的 ID3/帧同步）→ **半截文件成为永久有效缓存**，
     * 播放到断点即停，且因为 isPlausibleAudio=true 永不重下。
     *
     * ## 判据
     *
     * - 收到 0 字节：无论如何都失败
     * - 服务端给了正的 Content-Length：必须**严格相等**（多出也判坏，链路异常）
     * - 服务端未给长度：退回取流接口声明的文件尺寸对照（真机缺陷 2026-12-11：
     *   《我撕裂我的身体 (0.8降速版)》走 sidecar 流式响应无 Content-Length，
     *   30KB 截断 FLAC 被旧实现判「完整」落盘 → 永久坏缓存、播放死循环）
     * - 两个长度都没有（chunked / -1 / 0）：无法按长度校验，只能看流的结束方式 ——
     *   正常读到流尾（[StreamEnd.CLEAN_EOF]）才算完整；被中止的一律不完整
     *   （2026-12-19：以前这里退回「至少有内容」，半截文件判完整靠的是「读异常没人吞」这条
     *   隐含约定，[download] 之外谁调用都踩坑，见 [StreamEnd]）
     *
     * @param received 实际收到并写盘的字节数
     * @param contentLength 服务端声明的 Content-Length（`conn.contentLengthLong`）
     * @param declaredStreamSize 取流接口声明的文件大小（`StreamInfo.fileSize`），
     *   0 或负数表示未声明
     * @param streamEnd 流的结束方式；有长度基准时不参与判定，两个基准都没有时它是唯一依据
     */
    internal fun downloadLooksComplete(
        received: Long,
        contentLength: Long,
        declaredStreamSize: Long = 0L,
        streamEnd: StreamEnd = StreamEnd.CLEAN_EOF,
    ): Boolean {
        if (received <= 0L) return false
        // 响应头长度优先：最直接的对照基准。
        if (contentLength > 0L) return received == contentLength
        // 响应头没给（chunked 传输常见 -1，部分 CDN 回 0）：用取流接口声明的
        // 文件尺寸做第二基准。响应头 == -1 且取流声明 > 0 时不能直接放行，
        // 否则流式链路上的截断响应（真机 30KB 坏缓存）会被判完整。
        if (declaredStreamSize > 0L) return received == declaredStreamSize
        // 两个基准都没有：按长度没法校验，只能看流的结束方式。对端正常收尾（读到 -1）
        // 的才算完整 —— 大部分 chunked 下载都是这样，不能因为「长度未知」把它们全判死；
        // 中途断开的（Premature EOF 被谁接住、没走到 catch）在这里被拦下。
        return streamEnd == StreamEnd.CLEAN_EOF
    }

    /** 测试可见别名：单测直接驱动判据。[streamEnd] 不传 = 正常读到流尾。 */
    internal fun downloadLooksCompleteForTest(
        received: Long,
        contentLength: Long,
        declaredStreamSize: Long,
        streamEnd: StreamEnd = StreamEnd.CLEAN_EOF,
    ): Boolean = downloadLooksComplete(received, contentLength, declaredStreamSize, streamEnd)

    /** 按容器类型校验文件头。 */
    private fun hasAudioMagic(head: ByteArray, read: Int, ext: String): Boolean {
        fun u(i: Int) = head[i].toInt() and 0xFF
        return when (ext) {
            "mp3" ->
                // "ID3" 标签头
                (read >= 3 && head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) ||
                    // MPEG 帧同步：11 个 1
                    (read >= 2 && u(0) == 0xFF && (u(1) and 0xE0) == 0xE0)
            "flac" -> read >= 4 && head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() &&
                head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()
            "ogg" -> read >= 4 && head[0] == 'O'.code.toByte() && head[1] == 'g'.code.toByte() &&
                head[2] == 'g'.code.toByte() && head[3] == 'S'.code.toByte()
            "m4a" -> read >= 8 && head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
                head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()
            "wav" -> read >= 4 && head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() &&
                head[2] == 'F'.code.toByte() && head[3] == 'F'.code.toByte()
            "aac" -> read >= 2 && u(0) == 0xFF && (u(1) and 0xF0) == 0xF0
            // 未知容器：只做体积校验，不误杀
            else -> true
        }
    }

    /**
     * 确保音频已在本地，并**保证封面与歌词也已写入**。
     *
     * ## 为什么要一起做
     *
     * 宿主播放栏的封面读 `TagParser.readImage(path)`，歌词读同名 `.lrc`。
     * 两者都依赖本地文件已就绪。如果只在「首次下载」后写一次，
     * 那么命中缓存时（`.meta` 已存在）就会跳过 —— 但那时封面/歌词
     * 可能因为各种原因缺失（例如上一版插件没写、文件被清），
     * 表现为「能播放但没有封面没有歌词」。
     *
     * 所以这里把「写封面 + 写歌词」统一成**幂等的补齐操作**：
     * - 封面：检查 ID3 里是否已有 APIC，没有才写
     * - 歌词：检查同名 `.lrc` 是否存在且非空，没有才写
     *
     * @param lyrics 歌词文本（可选；为空时只补封面）
     * @return 可播放的本地文件；失败返回 null（调用方回退到 HTTP 直链）。
     */
    fun ensureLocal(
        song: Song,
        stream: StreamInfo,
        lyrics: String? = null,
        onProgress: ((Float) -> Unit)? = null,
    ): File? {
        val cacheDir = dir ?: run {
            Diag.warn(TAG, "未配置缓存目录，跳过下载")
            return null
        }

        val key = cacheStemOf(song.hash, song.albumAudioId) ?: return null
        val quality = Settings.requestQuality()
        // 扩展名只认已知音频容器（N04）：它是安全边界，不是排版
        val ext = stream.extName.ifBlank { "mp3" }.lowercase().let { if (it in CACHE_AUDIO_EXTS) it else "mp3" }

        // 把歌词投喂给宿主扩展点（见 LyricsRegistry）—— 无论是否命中缓存都要登记。
        // 宿主只在 onLoaded 时读一次歌词，而我们的取歌词在切歌之后才发生；
        // 走 PlaybackExtensionPoint.updateLyrics 直接返回文本，绕开文件与时序。
        if (!lyrics.isNullOrBlank()) {
            cn.spw.kugou.lite.host.LyricsRegistry.put(trackIdOf(song), lyrics)
        }

        // 已有缓存 → 补齐元数据后直接返回。
        // 必须校验「看起来是完整音频」（N05）：否则下载中断留下的垃圾文件
        // 会被当成命中，导致永久无声且永不重下。
        existingFile(cacheDir, key, quality, song)?.let { hit ->
            // 命中即续命（F36-R4）：CacheQuota 按 mtime 当「最近使用时间」做 LRU
            // 淘汰，命中不改 mtime 的话「天天听的歌」反而最先被淘汰。
            // 详见 [touchLastUsed]。
            touchLastUsed(hit)
            ensureMetadata(song, hit, lyrics)
            return hit
        }

        val target = resolveTarget(cacheDir, key, quality, ext, song)

        // 下载（并发单飞，2026-11-28 真机缺陷）：
        //
        // 同一首歌被点两次（Compose 重复回调）会让两个线程并发走到这里，
        // part/target 路径完全相同。旧收尾「rename 失败 → target.delete()」
        // 会把先到者刚落盘的完好缓存删掉，双方全部失败 → 回退 HTTP 直链 →
        // 宿主播放失败静默跳歌（用户看到「整首播不出来」）。
        // 所以：后来者直接等先到者落盘复用；自己下载的收尾交给
        // [finalizeDownload]，它绝不删除对端的完好文件。
        // R-1（审查）：acquire 返回 owner 句柄，仅持锁者可释放——超时接手者
        // 未持锁，无条件 release 会误删先到者的锁，让第三者插进并发下载。
        val owner = acquireInFlightForTest(target.name)
        if (!owner) {
            awaitPeerDownload(target, timeoutMs = INFLIGHT_WAIT_MS, onProgress = onProgress)?.let { local ->
                ensureMetadata(song, local, lyrics)
                return local
            }
            // 等待超时说明对端死了（进程被杀/异常退出），接手自己下载。
        }

        // part 名带线程 id：并发双跑时各自的 part 互不覆盖（旧实现共用一个 part，
        // 两线程交替写同一文件必然产物损坏）。
        val part = File(cacheDir, "${target.name}." + Thread.currentThread().id + ".part")
        part.delete()

        // R-1：释放挪进 finally——ensureMetadata 抛异常时旧代码的 release
        // 不可达，锁泄漏会让后来者空等满 [INFLIGHT_WAIT_MS]。
        try {
            for (url in stream.allUrls) {
                if (download(url, part, onProgress, stream.fileSize, stream.fileSize)) {
                    val result = finalizeDownload(part, target)
                    if (result != null) {
                        Diag.info(TAG, "已缓存 ${target.name}（" + (result.length() / 1024) + " KB）")
                        ensureMetadata(song, result, lyrics)
                        return result
                    }
                    // finalize 返回 null = 本线程的 part 也不可用（下载内容损坏等）
                }
            }

            part.delete()
            Diag.warn(TAG, "全部地址下载失败")
            return null
        } finally {
            if (owner) releaseInFlightForTest(target.name)
        }
    }

    /**
     * 并发下载等待上限（毫秒）。同一首歌的并发 ensureLocal 后来者最多等这么久：
     * 先到者正常 24MB 下载在秒级完成；超时说明对端已死，接手自己下载。
     */
    private const val INFLIGHT_WAIT_MS = 60_000L

    /** 进度回报的节流间隔（毫秒）。界面不需要每 64KB 重组一回。 */
    private const val PROGRESS_REPORT_INTERVAL_MS = 120L

    /**
     * 正在进行的下载的「已下字节数 / 总字节数」，键是目标文件名。
     *
     * 谁在下载谁登记（[download]），等的一方在 [awaitPeerDownload] 里读。下载结束（不论成败）
     * 由登记方清掉；进程里最多只有几个并发下载，表不会长大。
     */
    private val downloadProgress = java.util.concurrent.ConcurrentHashMap<String, LongArray>()

    /** 仅供测试：直接登记 / 清除一个下载的进度。 */
    internal fun setProgressForTest(key: String, received: Long, declared: Long) {
        downloadProgress[key] = longArrayOf(received, declared)
    }

    internal fun clearProgressForTest(key: String) {
        downloadProgress.remove(key)
    }

    // ----------------------------------------------------------------
    // 并发单飞（真机缺陷 2026-11-28：同一首歌并发下载互相删文件）
    //
    // inFlightKeys 记录「正在下载的目标文件名」。后来者 [awaitPeerDownload]
    // 轮询等目标文件出现（文件系统即真相，避免监听器/回调的复杂度）；
    // 主动权交给文件 + 超时，任何一端崩溃都不会把另一端挂死。
    // ConcurrentHashMap.newKeySet：与 LyricsRegistry.noLyrics 同款并发集合
    private val inFlightKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 登记单飞。返回 false = 已有人在下载同一目标，后来者应等待而非重复下载。
     * internal + ForTest 后缀：测试需要直接驱动双端时序（AudioCacheSingleFlightTest）。
     */
    internal fun acquireInFlightForTest(key: String): Boolean = inFlightKeys.add(key)

    /**
     * 退出单飞（下载结束/失败都要调，否则后来者白等 [INFLIGHT_WAIT_MS]）。
     * R-1：调用方必须确认自己是 owner（acquire 返回 true）再释放——超时接手者
     * 没持锁，无条件释放会误删先到者的锁。此约束由调用方保证（release 不校验，
     * 保留 ForTest 直接驱动测试时序的能力）。
     */
    internal fun releaseInFlightForTest(key: String) {
        inFlightKeys.remove(key)
    }

    /**
     * 等待对端把 [target] 落盘，最多 [timeoutMs]。
     *
     * 文件出现且完好即复用；超时返回 null（调用方接手自己下载）。
     */
    internal fun awaitPeerDownload(
        target: File,
        timeoutMs: Long,
        onProgress: ((Float) -> Unit)? = null,
    ): File? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastReportAt = 0L
        while (System.currentTimeMillis() < deadline) {
            if (isPlausibleAudio(target)) return target
            // 对方（队列补齐 / 预载线程）登记的进度：切歌这边只是在等，进度要自己去读，
            // 否则缓冲条在这段时间只能来回滑动、没有百分比
            val progress = downloadProgress[target.name]
            if (onProgress != null && progress != null && progress[1] > 0L) {
                val now = System.currentTimeMillis()
                if (now - lastReportAt >= PROGRESS_REPORT_INTERVAL_MS) {
                    lastReportAt = now
                    runCatching { onProgress((progress[0].toFloat() / progress[1]).coerceIn(0f, 1f)) }
                }
            }
            Thread.sleep(50)
        }
        Diag.warn(TAG, "等待并发下载超时（" + timeoutMs + "ms），接手重新下载：" + target.name)
        return null
    }

    /**
     * 下载完成收尾：把 [part] 原子落到 [target]。
     *
     * ## 为什么不能走旧的「rename 失败就 target.delete()」
     *
     * rename 失败最常见的原因是**目标已存在**——即并发场景下对端刚落盘。
     * 此时目标极可能是完好的（对端刚校验过），删它等于销毁别人的成果。
     * 所以顺序必须是：目标完好 → 直接复用返回；目标坏/不存在 → 清掉后用
     * 本线程的 part 覆盖；覆盖后再校验，坏则删掉返回 null。
     */
    internal fun finalizeDownload(part: File, target: File): File? {
        // 目标已存在且完好：复用（并发场景对端刚落盘，或上一轮已缓存命中）
        if (isPlausibleAudio(target)) {
            runCatching { part.delete() }
            return target
        }
        // 目标不存在或损坏：清掉后用本线程的 part 覆盖
        runCatching { if (target.isFile) target.delete() }
        if (!part.renameTo(target)) {
            // part 也被并发方动过：再查一次目标，可能对端恰好落盘
            if (isPlausibleAudio(target)) return target
            Diag.warn(TAG, "改名失败：" + part.name + " → " + target.name)
            return null
        }
        if (!isPlausibleAudio(target)) {
            Diag.warn(TAG, "下载内容损坏，丢弃：" + target.name + "（" + target.length() + " 字节）")
            runCatching { target.delete() }
            return null
        }
        invalidateEntriesCache()
        return target
    }

    /**
     * 幂等补齐封面与歌词。
     *
     * 每一步都先检查是否已存在，已存在就跳过 —— 避免每次播放都重写
     * 整个音频文件（那是「播放到 1 秒卡一下」的根因）。
     */
    /**
     * 音频文件旁挂的 `.lrc` 是否已存在且版本新鲜。
     *
     * 供缓存命中路径判断「还需不需要去接口补歌词」——已有新鲜歌词就跳过，
     * 避免每次切歌都为同一首歌发一次歌词请求。
     *
     * 新鲜的判据**只有版本戳**（[needsLrcRewrite]），不看长度。
     * 早期这里写 `length() <= 100`：纯音乐/短句/日文短歌的正常歌词
     * 不足 100 字节，被判成「永远不新鲜」——每次缓存命中都重取一次
     * 歌词接口并重写文件（N06）。空文件/半截文件读出来没有版本戳，
     * 自然判需要重写，不需要长度这个启发式。
     */
    fun hasFreshLyrics(audioFile: File): Boolean {
        val lrc = File(audioFile.parentFile, audioFile.nameWithoutExtension + ".lrc")
        if (!lrc.isFile) return false
        return runCatching {
            !needsLrcRewrite(lrc.readText(Charsets.UTF_8))
        }.getOrDefault(false)
    }

    fun ensureMetadata(song: Song, audioFile: File, lyrics: String?) {
        // 每文件一把锁，把 FLAC 标签、MP3 封面、.lrc 三样写入整体罩住（锁在外，.lrc 自己的锁
        // 在内）：下载持有者、等待方、预载线程会在同一个瞬间到这里给同一个文件补元数据，
        // 不串行的话它们会互相改坏这个文件（2026-12-05「夏空不能播放」，见 MetadataFileLock）。
        MetadataFileLock.withLock(audioFile) { ensureMetadataLocked(song, audioFile, lyrics) }
    }

    /** 已持有 [audioFile] 的锁（见 [ensureMetadata]）。 */
    private fun ensureMetadataLocked(song: Song, audioFile: File, lyrics: String?) {
        // G6（A-5）：缓存命中/对端复用/下载完成三个出口都汇聚到这里——顺手把
        // 元信息登记刷新一遍（幂等覆盖）。没有这步，缓存命中歌在 AMLL 端的
        // coverUrl 停留在点歌时刻的旧值（G12 的 hash 补搜命中后不会回流）。
        runCatching {
            cn.spw.kugou.lite.host.LyricsRegistry.putMeta(
                trackId = trackIdOf(song),
                title = song.title,
                artist = song.singer,
                album = song.albumName.orEmpty(),
                durationMs = song.durationSec.toLong() * 1000L,
                coverUrl = song.coverUrl(500),
            )
        }
        val ext = audioFile.extension.lowercase()
        val (coverWritten, lyricsWritten) = if (ext == "flac") {
            // FLAC：封面走 PICTURE 块、歌词内嵌 Vorbis Comment ——
            // 宿主 `readFlacArtworkLazily` / `readFlacLyricsWithoutPictures`
            // 就是按这两个块读的，光靠 sidecar `.lrc` 拿不到封面。
            // 一次调用同时写两样，避免几十 MB 的文件重写两遍。
            val wroteTags = ensureFlacMetadata(song, audioFile, lyrics)
            // sidecar 仍然要写：宿主对 FLAC 也会尝试旁挂 .lrc，两条路都通更稳。
            val wroteLrc = if (!lyrics.isNullOrBlank()) writeLrcSidecar(audioFile, lyrics) else false
            wroteTags to wroteLrc
        } else {
            val cover = embedCover(song, audioFile)
            val lrc = if (!lyrics.isNullOrBlank()) writeLrcSidecar(audioFile, lyrics) else false
            cover to lrc
        }
        if (coverWritten || lyricsWritten) {
            // 记录「本次真的写了文件」，供切歌后触达宿主重读封面/歌词。
            // 宿主的封面链路只在切歌时读一次文件；若读取早于写入完成，
            // 就会停在 ♪ 占位（用户反馈「第一次播放没封面没歌词、第二次正常」）。
            lastMetadataWriteAt = System.currentTimeMillis()
            Diag.info(TAG, "元数据已更新（封面=$coverWritten 歌词=$lyricsWritten），需通知宿主重读")
        }
    }

    /**
     * FLAC 元数据补齐：封面写 PICTURE 块、歌词写 Vorbis Comment。
     *
     * 用户反馈「FLAC 没有封面」：宿主读 FLAC 封面走的是 PICTURE 块
     * （`readFlacArtworkLazily`），而旧实现只给 mp3 写 ID3 APIC、
     * FLAC 直接跳过 —— 于是无损曲目永远只有 ♪ 占位。
     *
     * [FlacTagWriter.writeTags] 幂等（已写入就跳过重写），失败不影响播放。
     *
     * @return 是否真的改写了文件（供调用方决定是否通知宿主重读）
     */
    private fun ensureFlacMetadata(song: Song, audioFile: File, lyrics: String?): Boolean {
        return try {
            val cover = coverBytesOf(song, audioFile)
            val mime = cover?.let { Id3CoverWriter.detectMime(it) }
            // **必须与 sidecar .lrc 同源**：raw 可能是 KRC，直接内嵌会把
            // `[kana:...]` / `[language:...]` 等私有标签写进 Vorbis Comment，
            // 宿主和其它播放器会把它当普通歌词行显示出来。
            val embedded = lyrics?.takeIf { it.isNotBlank() }?.let {
                if (KrcLyrics.isKrc(it)) KrcLyrics.toEnhancedLrc(it) else it
            }
            FlacTagWriter.writeTags(audioFile, cover, mime, embedded)
        } catch (e: Exception) {
            Diag.warn(TAG, "FLAC 元数据补齐失败（不影响播放）：${e.message}")
            false
        }
    }

    /**
     * 上次写入封面/歌词的时间戳。
     *
     * 供 [cn.spw.kugou.lite.host.PlaybackBridge] 判断「是否需要让宿主
     * 重新读取封面」：刚写完就必须刷新，否则播放条会一直是 ♪ 占位。
     */
    @Volatile
    var lastMetadataWriteAt: Long = 0L
        private set

    /**
     * 把封面写进音频文件的 ID3 APIC 帧。
     *
     * 失败不影响播放（只是没有封面），所以整体静默降级。
     * 已有 APIC 帧时跳过（[Id3CoverWriter.writeCover] 内部判断），
     * 避免每次播放都重写整个音频文件。
     */
    private fun embedCover(song: Song, audioFile: File): Boolean {
        return try {
            // 只处理支持 ID3 的容器；FLAC 走 ensureFlacMetadata（PICTURE 块）
            val ext = audioFile.extension.lowercase()
            if (ext != "mp3") return false

            // 已有封面就跳过（读写整个文件很贵）
            if (Id3CoverWriter.hasApicFrame(audioFile)) return false

            val bytes = coverBytesOf(song, audioFile) ?: return false

            Id3CoverWriter.writeCover(audioFile, bytes, Id3CoverWriter.detectMime(bytes))
        } catch (e: Exception) {
            Diag.warn(TAG, "内嵌封面失败（不影响播放）：${e.message}")
            false
        }
    }

    /**
     * 解析歌曲封面 URL（含缺图 hash 补搜）。
     *
     * G12（真机缺陷 2026-11-28「拜托丘比特」案）：收藏页 /new 接口对部分歌
     * 返回空 cover，批量补封面 backfillCovers 有 maxLookups=12 上限，超出上限
     * 的歌 imageUrl 恒空串。旧实现 coverBytesOf 直接 coverUrl(500) ?: return
     * null → 无封面帧 → AMLL Snapshot 封面空。现在单首场景走 hash 搜索补图
     * （searchCoverByHash 只接受 FileHash 完全匹配，防串图），搜到即回填
     * song.imageUrl 本体（同一首歌后续 putMeta/封面缓存直接复用，不再重复搜）。
     * 测试可见（internal）：CoverBackfillTest 锁定分支行为。
     */
    internal fun coverUrlOf(song: Song): String? {
        song.coverUrl(500)?.let { return it }
        if (song.hash.isBlank()) return null
        val url = runCatching { KugouApi.searchCoverByHash(song.hash, song.singer, song.title) }.getOrNull()
        if (url.isNullOrBlank()) {
            Diag.debug(TAG, "封面缺失且 hash 补搜无果：「${song.title}」hash=${song.hash.take(8)}")
            return null
        }
        Diag.info(TAG, "封面 hash 补搜命中：「${song.title}」")
        return url.replace("{size}", "500").takeIf { it.startsWith("http") }
    }

    /**
     * 封面字节：这首歌的封面文件（`<音频主干>.jpg` / `.png`，与音频同主干同生共死）
     * 缓存优先，未命中现下载并缓存。
     *
     * MP3（ID3 APIC）与 FLAC（PICTURE 块）共用同一份字节，避免各自实现
     * 一遍「先查缓存再下载」的逻辑。
     *
     * [audioFile] 的主干就是歌名，所以封面跟着音频走：`夏空 - 高桥优.flac` 的封面是
     * `夏空 - 高桥优.jpg`。旧命名的 `cover-<hash>.img` 还在时也认，并顺手归位
     * （这首歌的音频还没被收编、或上次改名时被占用，都会留下它）。
     */
    private fun coverBytesOf(song: Song, audioFile: File): ByteArray? {
        val cacheDir = dir
        if (cacheDir != null) {
            val stem = audioFile.nameWithoutExtension
            for (ext in CACHE_COVER_EXTS) {
                val f = File(cacheDir, "$stem.$ext")
                if (f.isFile && f.length() > 0L) return f.readBytes()
            }
        }
        val legacyCover = cacheDir?.let {
            File(it, "cover-${song.hash.ifBlank { song.albumAudioId }}.img")
        }
        if (legacyCover != null && legacyCover.isFile && legacyCover.length() > 0L) {
            val bytes = legacyCover.readBytes()
            // 归位到歌名下；已有同名的就算了
            if (cacheDir != null) {
                val moved = File(cacheDir, "${audioFile.nameWithoutExtension}.${imageExt(bytes)}")
                if (!moved.exists()) runCatching { legacyCover.renameTo(moved) }
            }
            return bytes
        }
        val coverUrl = coverUrlOf(song) ?: return null
        if (cacheDir == null) return downloadBytes(coverUrl)
        return downloadBytes(coverUrl)?.also { b ->
            runCatching { File(cacheDir, "${audioFile.nameWithoutExtension}.${imageExt(b)}").writeBytes(b) }
        }
    }

    /**
     * 把歌词写到音频文件**同目录同名的 `.lrc`** 文件。
     *
     * ## 为什么要旁挂一份
     *
     * 宿主 `TagParser.readLyrics` 支持的来源（反汇编确认）：
     *
     * | 来源 | 方法 |
     * |---|---|
     * | 内嵌 tag 的 LYRICS 字段 | `readEmbeddedLyrics` |
     * | FLAC 的 LYRICS/UNSYNCEDLYRICS | `readFlacLyricsWithoutPictures` |
     * | **同目录同名 `.lrc`** | `readLyricsByLrc` |
     * | 同目录同名 `.spl` | `readLyricsBySpl` |
     *
     * ## KRC（逐字）优先
     *
     * 酷狗 `fmt=krc` 返回**逐字**歌词，`fmt=lrc` 只有逐行。
     * 宿主内部的歌词模型是 `LyricsLine` + `LyricsCell`（逐字单元），
     * 所以喂逐字数据才能逐字高亮。
     *
     * 写入策略：
     * 1. 若是 KRC，先转成**增强 LRC**（`[00:03.75]<00:03.75>愛<00:04.33>舐`）——
     *    这是业界通用写法，兼容性最好；
     * 2. 同时把原始 KRC（剥掉 `[language:]` 翻译段）也保留一份 `.krc`，
     *    便于排查与将来切换。
     *
     * @param audioFile 本地音频文件
     * @param lyrics 歌词文本（KRC 或 LRC 均可）
     */
    fun writeLrcSidecar(audioFile: File, lyrics: String): Boolean {
        if (lyrics.isBlank()) return false
        // 2026-12-17（P4/L）：非歌词文本（无时间戳的纯音乐提示 / 报错体）不落 .lrc / .krc 边车。
        if (!KrcLyrics.isLyricText(lyrics)) {
            Diag.info(TAG, "跳过写入非歌词文本（无时间戳/提示文本）：${lyrics.take(24)}")
            return false
        }
        // 队列预取线程与切歌线程可能同时为同一首歌写歌词：串行化，

        // 避免「A 刚写完、B 读到旧版本又重写」的互相覆盖。
        val lock = lrcWriteLocks.computeIfAbsent(audioFile.absolutePath) { Any() }
        return synchronized(lock) {
            writeLrcSidecarLocked(audioFile, lyrics)
        }
    }

    /** 每条路径一把锁；条目很少（只在播放过的曲目上创建）。 */
    private val lrcWriteLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun writeLrcSidecarLocked(audioFile: File, lyrics: String): Boolean {
        return try {
            val isKrc = KrcLyrics.isKrc(lyrics)
            val lrc = File(audioFile.parentFile, audioFile.nameWithoutExtension + ".lrc")
            val krcFile = File(audioFile.parentFile, audioFile.nameWithoutExtension + ".krc")

            // 实验模式：直接给宿主 1.21.0+ 吃原始 KRC（保留 [language:] 译文），
            // 不再写同目录 .lrc（否则宿主默认优先级 LRC > other 会抢在 .krc 和 onAfterLoadLyrics 之前）。
            if (isKrc && Settings.directKrcLyrics) {
                val rawKrc = lyrics.trim()
                if (!krcFile.isFile || krcFile.readText(Charsets.UTF_8) != rawKrc) {
                    atomicWriteText(krcFile, rawKrc)
                }
                if (lrc.isFile) runCatching { lrc.delete() }
                Diag.info(TAG, "实验直传 KRC：已写入原始 ${krcFile.name}（${rawKrc.length} 字符）")
                return true
            }

            val text = withGeneratorTag(if (isKrc) KrcLyrics.toEnhancedLrc(lyrics) else lyrics)

            if (lrc.isFile && !needsLrcRewrite(lrc.readText(Charsets.UTF_8))) {
                return true
            }

            atomicWriteText(lrc, text)

            if (isKrc) {
                // .krc 也随版本失效，保证排查用的原文与 .lrc 同源
                if (!krcFile.isFile || needsLrcRewrite(krcFile.readText(Charsets.UTF_8))) {
                    runCatching { atomicWriteText(krcFile, withGeneratorTag(KrcLyrics.sanitize(lyrics))) }
                }
                Diag.info(TAG, "已写入逐字歌词 ${lrc.name}（${text.length} 字符，KRC 源 ${lyrics.length} 字符，译文=${KrcLyrics.extractTranslation(lyrics).size} 行）")
            } else {
                Diag.info(TAG, "已写入逐行歌词 ${lrc.name}（${lyrics.length} 字符）")
            }
            true
        } catch (e: Exception) {
            Diag.warn(TAG, "写入 .lrc 失败：${e.message}")
            false
        }
    }

    /**
     * 原子写文本文件：先写 `<name>.part`，成功后再改名覆盖目标。
     *
     * ## 为什么不用 writeText
     *
     * `File.writeText` 会先把文件截断为 0 再逐块写入。宿主的歌词加载在
     * 另一条协程上，短窗口内读到的是空文件或半截内容 → 判为「无歌词」。
     * 用户观察到的「有概率没歌词、重新读取缓存就好」正是这个竞态。
     *
     * 改名在同目录内是原子的（Windows 用 MoveFileEx 的 replace 语义），
     * 读者要么看到完整旧内容、要么看到完整新内容。
     *
     * 失败时清理临时文件，不留下垃圾。
     */
    private fun atomicWriteText(target: File, text: String) {
        val part = File(target.parentFile, target.name + ".part")
        try {
            part.writeText(text, Charsets.UTF_8)
            // 优先 Files.move（见 replaceByMove）：renameTo 覆盖不了已存在的目标，旧写法等于每次
            // 都先删旧 .lrc 再改名，中间有一小段「没有歌词文件」的空窗。失败才走下面的回退 ——
            // 歌词文件可再生，删掉重来的代价只是这一次可能被读到空。
            if (!replaceByMove(part, target) && !part.renameTo(target)) {
                // 某些环境 rename 不能覆盖已存在文件：先删再改名
                target.delete()
                if (!part.renameTo(target)) {
                    throw IllegalStateException("rename 失败：${part.name} -> ${target.name}")
                }
            }
        } catch (t: Throwable) {
            runCatching { part.delete() }
            throw t
        }
    }

    /** 仅供测试：走真实写入路径，验证原子性。 */
    internal fun writeLrcSidecarForTest(audioFile: File, lyrics: String): Boolean =
        writeLrcSidecar(audioFile, lyrics)

    /** 下载到内存（封面通常几十 KB）。 */
    private fun downloadBytes(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "KugouLite-SPW")
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * 下载地址进日志时的摘要：只留主机名。
     *
     * 排障要知道的只是「哪台 CDN 回了什么状态码」。地址的其余部分不能进日志：取流地址带签名，
     * 查询串里的 key / signature 是凭证，路径里也可能是一段带有效期的签名。
     * 解析不了的地址（没有协议头之类）记「未知主机」，不抛。
     */
    internal fun urlHostForLog(url: String): String =
        runCatching { URI(url).host?.takeIf { it.isNotBlank() } }.getOrNull() ?: "未知主机"

    /** [download] 的 part 名 `<目标名>.<线程 id>.part` 对应的目标名。 */
    private fun progressKeyOf(part: File): String = part.name.replace(Regex("""\.\d+\.part$"""), "")

    private fun download(
        url: String,
        target: File,
        onProgress: ((Float) -> Unit)? = null,
        expectedTotal: Long = 0L,
        declaredStreamSize: Long = 0L,
    ): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "KugouLite-SPW")
            }
            if (conn.responseCode !in 200..299) {
                // 只记主机名：取流地址带签名（查询串里的 key / signature，有的 CDN 把签名放在路径里），
                // 以前照抄前 60 个字符，地址短一点签名就整个进了日志（2026-12-13）。
                Diag.warn(TAG, "下载 HTTP ${conn.responseCode}：${urlHostForLog(url)}")
                return false
            }
            // 进度回调：总长度取响应头声明的；服务端没声明（chunked / 部分 CDN）时退回取流接口
            // 给的文件大小，两边都没有就算不出百分比、不报。每 120ms 报一次，别让界面每 64KB
            // 重组一回。
            val headerLength = conn.contentLengthLong
            val declaredLength = if (headerLength > 0L) headerLength else expectedTotal
            // 进度登记表的键是最终的目标文件名；本线程的 part 名是 <目标名>.<线程 id>.part
            val progressKey = progressKeyOf(target)
            downloadProgress[progressKey] = longArrayOf(0L, declaredLength)
            var lastReportAt = 0L
            var reportedOnce = false
            fun report(total: Long) {
                // 不论本次有没有人要进度，都登记：等这份文件的其他线程要靠它显示百分比
                downloadProgress[progressKey] = longArrayOf(total, declaredLength)
                if (onProgress == null) return
                if (declaredLength <= 0L) {
                    if (!reportedOnce) {
                        reportedOnce = true
                        Diag.info(TAG, "下载长度未知（响应头=$headerLength 取流=$expectedTotal），缓冲条无法显示百分比：${target.name}")
                    }
                    return
                }
                val now = System.currentTimeMillis()
                if (reportedOnce && now - lastReportAt < PROGRESS_REPORT_INTERVAL_MS) return
                if (!reportedOnce) {
                    reportedOnce = true
                    Diag.info(TAG, "下载进度可显示：总长 $declaredLength 字节（响应头=${headerLength > 0L}）：${target.name}")
                }
                lastReportAt = now
                runCatching { onProgress(total.toFloat() / declaredLength.toFloat()) }
            }
            var total = 0L
            // 流怎么结束的：读到 -1 才是正常收尾。循环因为别的原因退出（下面目前只有超限）都算中止。
            var streamEnd = StreamEnd.ABORTED
            conn.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) {
                            streamEnd = StreamEnd.CLEAN_EOF
                            break
                        }
                        // read 约定只在流尾返回 <0；返回 0 不是正常的结束方式，按中止处理，别把它当成 EOF
                        if (n == 0) break
                        total += n
                        report(total)
                        if (total > MAX_BYTES) {
                            Diag.warn(TAG, "超过大小上限，中止")
                            return false
                        }
                        output.write(buf, 0, n)
                    }
                }
            }
            // 下载完整性：必须与 Content-Length 对齐，否则是半截文件。
            // 旧实现只判 total > 0，网络中断的截断下载会被当成成功写进缓存
            // （isPlausibleAudio 也能通过：8KB + 魔数足够），于是永久坏缓存。
            val declared = conn.contentLengthLong
            val complete = downloadLooksComplete(total, declared, declaredStreamSize, streamEnd)
            if (!complete) {
                Diag.warn(
                    TAG,
                    "下载不完整，丢弃：" + target.name + "（收到 " + total + " / 声明 " + declared +
                        " 字节，流" + (if (streamEnd == StreamEnd.CLEAN_EOF) "正常收尾" else "中途断开") + "）",
                )
                runCatching { target.delete() }
            }
            complete
        } catch (e: Exception) {
            Diag.warn(TAG, "下载异常：${e.javaClass.simpleName}: ${e.message}")
            runCatching { target.delete() }
            false
        } finally {
            // 不论成败都撤掉登记，免得等的一方拿着一份不再变化的进度一直报
            runCatching { downloadProgress.remove(progressKeyOf(target)) }
            runCatching { conn?.disconnect() }
        }
    }

    /** 清空缓存（配置页「清除缓存」用）。索引与内存快照一起清。 */
    fun clear() {
        runCatching { dir?.listFiles()?.forEach { it.delete() } }
        runCatching { index?.clear() }
        synchronized(entriesLock) {
            cachedEntries = emptyList()
            cachedEntriesAtMs = System.currentTimeMillis()
        }
        Diag.info(TAG, "音频缓存已清空")
    }

    /** 当前缓存占用（字节）：使用 NIO walkFileTree 直接复用目录枚举属性，避免 Windows 逐文件 stat 系统调用。 */
    fun usage(): Long = usageStats().first

    /** 返回 (总占用字节, 音频主文件数)；扫描走 NIO 目录流，比 File.listFiles()+length() 快数倍。 */
    fun usageStats(): Pair<Long, Int> {
        val d = dir ?: return 0L to 0
        if (!d.isDirectory) return 0L to 0
        var totalBytes = 0L
        var audioCount = 0
        runCatching {
            val root = d.toPath()
            java.nio.file.Files.walkFileTree(
                root,
                emptySet(),
                1,
                object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    override fun visitFile(
                        file: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes,
                    ): java.nio.file.FileVisitResult {
                        if (attrs.isRegularFile) {
                            totalBytes += attrs.size()
                            val name = file.fileName?.toString().orEmpty()
                            val dot = name.lastIndexOf('.')
                            if (dot > 0 && name.substring(dot + 1).lowercase() in CACHE_AUDIO_EXTS) {
                                audioCount++
                            }
                        }
                        return java.nio.file.FileVisitResult.CONTINUE
                    }
                },
            )
        }
        return totalBytes to audioCount
    }

    /**
     * 列出音频缓存条目（单飞扫描 + 30s 内存快照）：
     * - 命中有效快照直接 0ms 返回；
     * - 未命中时与冷启动预热 / 设置页共享同一次 NIO 目录流扫描，避免重复扫盘。
     */
    fun entriesFast(forceRefresh: Boolean = false): List<CacheEntry> {
        val cacheDir = dir ?: return emptyList()
        val now = System.currentTimeMillis()
        val snap = cachedEntries
        if (!forceRefresh && snap != null && now - cachedEntriesAtMs <= ENTRIES_TTL_MS) {
            return snap
        }
        return synchronized(entriesLock) {
            val again = cachedEntries
            val t = System.currentTimeMillis()
            if (!forceRefresh && again != null && t - cachedEntriesAtMs <= ENTRIES_TTL_MS) {
                again
            } else {
                val t0 = System.nanoTime()
                val fresh = cacheEntries(cacheDir, index)
                val costMs = (System.nanoTime() - t0) / 1_000_000L
                Diag.info(TAG, "缓存目录冷扫描完成：${fresh.size} 首，耗时 ${costMs}ms")
                cachedEntries = fresh
                cachedEntriesAtMs = System.currentTimeMillis()
                fresh
            }
        }
    }

    /**
     * 列出音频缓存条目（缓存管理页用）。
     *
     * @return 按「越新越靠前」排序的条目；目录未配置返回空。
     */
    fun entries(): List<CacheEntry> = entriesFast(forceRefresh = true)

    /**
     * 删除一条缓存（音频 + 随附的歌词与封面），同步从内存快照移除。
     *
     * @return 音频文件是否删除成功（不存在视为失败）
     */
    fun deleteEntry(audio: File): Boolean {
        val cacheDir = dir ?: return false
        if (!cacheDir.equals(audio.parentFile)) return false
        val ok = deleteCacheEntry(cacheDir, audio, index)
        if (ok) {
            synchronized(entriesLock) {
                cachedEntries = cachedEntries?.filterNot { it.audio == audio }
            }
        }
        return ok
    }

    // ----------------------------------------------------------------
    // 索引的对外查询（淘汰豁免、登记清除用）
    // ----------------------------------------------------------------

    /**
     * 「键 + 音质」可能对应的缓存文件名：索引里登记的那个，加上旧命名的全部容器扩展名
     * （还没被收编的旧缓存）。CacheEvictionGuard.keepNamesFor 的邻位豁免按它算。
     */
    fun fileNamesFor(key: String, quality: String): Set<String> {
        val names = HashSet<String>()
        for (ext in CACHE_AUDIO_EXTS) names.add(cacheName(key, quality, ext))
        index?.find(key, quality)?.let { names.add(it.fileName) }
        return names
    }

    /** 缓存文件属于哪首歌：索引反查，再退回旧命名解析；都不是返回 null。 */
    fun keyOfCacheFile(file: File): String? =
        index?.findByFile(file.name)?.key ?: parseLegacyAudioName(file.name)?.key

    /** 一个缓存文件没了（淘汰 / 单曲删除），索引里的登记一并撤掉。 */
    fun forgetFile(file: File) {
        val idx = index ?: return
        idx.findByFile(file.name)?.let { idx.remove(it.key, it.tag) }
    }

    // ----------------------------------------------------------------
    // 旧缓存的后台扫描（见 CacheMigration）
    // ----------------------------------------------------------------

    /** 宿主当前队列里各项的本地路径；返回 null 表示读不到（这轮扫描不改名）。 */
    @Volatile
    var hostQueuePaths: (() -> Set<String>?)? = null

    /** 已经排着一轮扫描（同一个时刻一轮足够）。 */
    private val sweepPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 启动后那一轮扫描，见到「读得到队列状态、但队列是空的」时隔多久再看一次，
     * 以及最多再看几次（之后照常扫）。见 [startupSweepDecision]。
     *
     * 真机日志里宿主在启动后十几秒内就恢复了队列（01:37:12 插件启动 → 01:37:26 读到 30 首）；
     * 10 次 × 3 秒留出三倍以上的余量。没有队列的用户最多晚 30 秒改名，不会永远不改。
     */
    internal const val STARTUP_SWEEP_MAX_EMPTY_CHECKS = 10
    internal const val STARTUP_SWEEP_RECHECK_MS = 3_000L

    /**
     * 本进程一次队列都没登记过时最多空看几次，以及过了上面那 10 次之后隔多久再看一次。
     *
     * ## 为什么不再信一个猜出来的 30 秒（2026-12-13）
     *
     * 30 秒是照一次真机日志定的，宿主恢复得比它晚（启动慢、机器卡）就又回到老问题：
     * 旧文件先被改名，恢复出来的当前曲目「文件已不在」，重新下载。
     * 从插件这边分不出「用户没有队列」和「宿主还没恢复」，但分得出「本进程登记过队列没有」：
     * 登记过之后宿主队列就是插件自己建的，恢复不恢复都无所谓；一次都没登记过，宿主就
     * 随时可能把上次的队列恢复出来，这期间不该改名。所以没登记过就看久一点、看稀一点
     * （10 次 × 3 秒，之后 30 秒一次，合计约 10 分钟）：给一个宽得多的上限，而不是猜一个点。
     *
     * 上限还是要留：真没有队列的用户、只读模式（监听没起来）下登记永远不会发生，
     * 不能因此永远不改名。用户第一次建队列时 TrackWatcher 另外会排一轮不等队列的扫描。
     */
    internal const val STARTUP_SWEEP_MAX_IDLE_CHECKS = 30
    internal const val STARTUP_SWEEP_IDLE_RECHECK_MS = 30_000L

    /** 仅测试：截住「稍后再看一轮」的重排请求，参数是已经空等的次数。null = 走真实排程。 */
    @Volatile
    internal var sweepRescheduleForTest: ((Int) -> Unit)? = null

    /** 仅测试：最近一次「稍后再看一轮」要求的间隔（毫秒）。null = 还没要求过重排。 */
    @Volatile
    internal var sweepRescheduleDelayForTest: Long? = null

    /** 仅测试：替换「本进程有没有登记过队列」的来源。null = 用生产的那一个。 */
    @Volatile
    internal var hostQueueRegisteredForTest: (() -> Boolean?)? = null

    /**
     * 本进程有没有登记过队列：true / false；null = 读不到。
     *
     * 读的是 TrackWatcher 手里的登记队列：登记过至少有一首，插件停止时会清空、下次启动重新算。
     * 读的时候抛异常按「不知道」处理（退回原来的上限）。
     */
    internal fun hostQueueRegisteredHere(): Boolean? {
        hostQueueRegisteredForTest?.let { return runCatching(it).getOrNull() }
        return runCatching { cn.spw.kugou.lite.host.TrackWatcher.snapshot().isNotEmpty() }.getOrNull()
    }

    /**
     * 启动那一轮见到空队列最多空看几次（纯函数，供单测锁定）。
     *
     * @param registeredHere 本进程有没有登记过队列（[hostQueueRegisteredHere]）；null = 读不到
     * @return 没登记过时是宽上限 [STARTUP_SWEEP_MAX_IDLE_CHECKS]；登记过、或不知道时
     *   是原来的 [STARTUP_SWEEP_MAX_EMPTY_CHECKS]
     */
    internal fun startupSweepMaxEmptyChecks(registeredHere: Boolean?): Int =
        if (registeredHere == false) STARTUP_SWEEP_MAX_IDLE_CHECKS else STARTUP_SWEEP_MAX_EMPTY_CHECKS

    /**
     * 已经空看了 [emptyChecks] 次，隔多久再看一次（毫秒）。
     * 前面几次看得勤（宿主通常十几秒就恢复），过了原来的次数还没等到就放慢，
     * 免得没有队列的用户每 3 秒记一行日志。
     */
    internal fun startupSweepRecheckDelayMs(emptyChecks: Int): Long =
        if (emptyChecks < STARTUP_SWEEP_MAX_EMPTY_CHECKS) STARTUP_SWEEP_RECHECK_MS else STARTUP_SWEEP_IDLE_RECHECK_MS

    /** 启动后那一轮扫描此刻怎么办，见 [startupSweepDecision]。 */
    internal enum class StartupSweepDecision {
        /** 照常扫。 */
        SWEEP,

        /** 队列还是空的：这轮不动，隔一会儿再看。 */
        WAIT_FOR_QUEUE,

        /** 连队列状态都读不到：这轮不动（与以前一样），由下一次换队列再排。 */
        SKIP_UNREADABLE,
    }

    /**
     * 启动后那一轮旧缓存扫描此刻要不要跑（纯函数，供单测锁定）。
     *
     * ## 为什么「队列是空的」不能直接扫
     *
     * 扫描靠宿主队列里各项的本地路径做豁免：宿主重启后恢复的队列记着旧的哈希文件名，
     * 改了名那些队列项就指向不存在的文件。豁免名单读自宿主的队列状态，而
     * **读得到状态、队列却是空的**有两种可能：用户本来就没有队列，或者宿主还没把上次的队列
     * 恢复出来 —— 从插件这边分不出来。以前只对「读不到状态」才推迟，队列是空的就照常扫，
     * 宿主恢复得比扫描晚（启动慢、机器卡）的话，被引用的旧文件全被改了名
     * （交接文档 HANDOFF-bugfix §3.6 列的残余问题）。
     *
     * 所以启动那一轮见到空队列先不动，隔一会儿再看；看满 [maxEmptyChecks] 次还是空的
     * （用户本来就没有队列）才照常扫。换队列后排的扫描不等：那时宿主队列是已知的。
     *
     * @param queuePaths 此刻读到的宿主队列本地路径；null = 读不到队列状态
     * @param emptyChecks 已经因为「队列是空的」空等了几次
     * @param maxEmptyChecks 最多空等几次；0 = 不等
     */
    internal fun startupSweepDecision(
        queuePaths: Set<String>?,
        emptyChecks: Int,
        maxEmptyChecks: Int,
    ): StartupSweepDecision = when {
        queuePaths == null -> StartupSweepDecision.SKIP_UNREADABLE
        queuePaths.isEmpty() && emptyChecks < maxEmptyChecks -> StartupSweepDecision.WAIT_FOR_QUEUE
        else -> StartupSweepDecision.SWEEP
    }

    /** 扫描线程：首个任务排进来时才会真正起线程；停掉之后再排会重新建。 */
    @Volatile
    private var sweeper: java.util.concurrent.ScheduledExecutorService? = null

    private fun sweeper(): java.util.concurrent.ScheduledExecutorService =
        sweeper ?: synchronized(migrateLock) {
            sweeper ?: java.util.concurrent.ScheduledThreadPoolExecutor(1) { r ->
                Thread(r, "kugou-cache-migrate").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }.also { sweeper = it }
        }

    /**
     * 排一轮旧缓存扫描。已经有排着的就不再排。
     *
     * 没有宿主队列来源（[hostQueuePaths] 未装配）时不排：扫描的前提是知道宿主
     * 队列正在用哪些文件。插件启动时先装配再排，所以生产环境总能排上；
     * 单元测试直接调 [runLegacySweep]。
     *
     * @param delayMs 延后多久：启动后要等宿主把上次的队列恢复出来，才知道哪些文件不能动
     * @param waitForHostQueue 启动后那一轮传 true：见到空队列先不动、隔一会儿再看
     *   （见 [startupSweepDecision]）。换队列后排的扫描传 false
     * @param emptyChecks 已经空等了几次（重排时自己带上）
     */
    fun scheduleLegacySweep(delayMs: Long = 0L, waitForHostQueue: Boolean = false, emptyChecks: Int = 0) {
        if (dir == null || hostQueuePaths == null) return
        if (!sweepPending.compareAndSet(false, true)) return
        runCatching {
            sweeper().schedule(
                {
                    sweepPending.set(false)
                    runCatching { runLegacySweep(waitForHostQueue, emptyChecks) }.onFailure {
                        Diag.warn(TAG, "旧缓存扫描异常（下次再试）：${it.javaClass.simpleName}: ${it.message}")
                    }
                },
                delayMs,
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
        }.onFailure { sweepPending.set(false) }
    }

    /** 插件停止时关掉扫描线程。 */
    fun shutdownSweeper() {
        val s = sweeper
        sweeper = null
        runCatching { s?.shutdownNow() }
        sweepPending.set(false)
    }

    /**
     * 立刻跑一轮扫描；这一轮没有扫（读不到宿主队列，或者启动那一轮还在等队列出现）时返回 null。
     * 仅供测试与 [scheduleLegacySweep] 调用。
     *
     * @param waitForHostQueue 见 [scheduleLegacySweep]
     * @param emptyChecks 见 [scheduleLegacySweep]
     */
    internal fun runLegacySweep(waitForHostQueue: Boolean = false, emptyChecks: Int = 0): LegacySweepResult? {
        val cacheDir = dir ?: return null
        val idx = index ?: return null
        val provider = hostQueuePaths
        val protectedPaths: Set<String>? = if (provider == null) {
            emptySet()
        } else {
            runCatching { provider() }.getOrElse { null }
        }
        // 没登记过队列时上限放宽（见 STARTUP_SWEEP_MAX_IDLE_CHECKS）；换队列后排的扫描照旧不等。
        val maxEmptyChecks = if (waitForHostQueue) startupSweepMaxEmptyChecks(hostQueueRegisteredHere()) else 0
        when (startupSweepDecision(protectedPaths, emptyChecks, maxEmptyChecks)) {
            StartupSweepDecision.SKIP_UNREADABLE -> {
                Diag.info(TAG, "读不到宿主播放队列，旧缓存改名推迟到下次")
                return null
            }
            StartupSweepDecision.WAIT_FOR_QUEUE -> {
                val delayMs = startupSweepRecheckDelayMs(emptyChecks)
                Diag.info(TAG, "宿主队列还是空的（可能还没恢复），旧缓存改名 ${delayMs / 1000} 秒后再看（第 ${emptyChecks + 1} 次）")
                sweepRescheduleDelayForTest = delayMs
                sweepRescheduleForTest?.invoke(emptyChecks + 1)
                    ?: scheduleLegacySweep(delayMs, waitForHostQueue = true, emptyChecks + 1)
                return null
            }
            StartupSweepDecision.SWEEP -> Unit
        }
        val result = sweepLegacyCache(
            cacheDir, idx, migrateLock, protectedPaths.orEmpty(), AudioTags::readTitleArtist,
            protectedPathsProvider = provider,
        )
        if (result.touched) {
            Diag.info(
                TAG,
                "旧缓存扫描：改名 ${result.renamed}，宿主队列在用暂不动 ${result.protectedCount}，" +
                    "无标签待播放时改 ${result.noTags}，改名失败 ${result.failed}",
            )
        }
        return result
    }
}

/** 一条音频缓存条目：音频文件 + 随附的歌词与封面。 */
data class CacheEntry(
    /** 音频文件（`曲名 - 歌手.<ext>`，或还没收编的旧命名 `<hash>-<音质>.<ext>`）。 */
    val audio: File,
    /** 同主干的歌词 / 封面（`.lrc` `.krc` `.jpg` …），可能为空。 */
    val sidecars: List<File>,
    /** 音质档位（如 `128` / `320` / `flac`）；认不出时为空串。 */
    val quality: String,
    /** 音频扩展名（小写）。 */
    val ext: String,
    /** 音频 + 全部 sidecar 的总字节数。 */
    val totalBytes: Long,
    /** 给人看的名字：索引里的主干；旧命名是哈希；都没有就是文件名主干。 */
    val title: String = "",
    /** 音频文件最后修改时间（毫秒），由后台目录流一次读取，避免 UI 线程逐条 stat。 */
    val lastModifiedMs: Long = 0L,
)

/** 缓存目录里的音频文件：扩展名是已知容器，排除 `cover-*` 与下载半成品。 */
internal fun isAudioCacheFile(f: File): Boolean =
    f.isFile && f.extension.lowercase() in CACHE_AUDIO_EXTS && !f.name.startsWith("cover-") && !f.name.endsWith(".part")

/**
 * 一条缓存的音质：索引登记的标签 → 旧命名的 `-音质` 段 → 文件名里的 `[音质]`；都没有是空串。
 * （没有标签的光杆主干 `曲名 - 歌手` 索引里登记的标签就是空的。）
 */
internal fun qualityOfCacheFile(audio: File, index: CacheIndex?): String {
    index?.findByFile(audio.name)?.let { return it.tag }
    parseLegacyAudioName(audio.name)?.let { return it.quality }
    val stem = audio.nameWithoutExtension
    val bracket = stem.lastIndexOf(" [")
    if (bracket > 0 && stem.endsWith("]")) return stem.substring(bracket + 2, stem.length - 1)
    return ""
}

/** 给人看的名字：索引里的主干；旧命名是哈希；都没有就是文件名主干。 */
internal fun displayTitleOf(audio: File, index: CacheIndex?): String =
    index?.findByFile(audio.name)?.base
        ?: parseLegacyAudioName(audio.name)?.key
        ?: audio.nameWithoutExtension

/**
 * 扫描缓存目录，列出可播放的音频条目（[CacheEntry]）。
 *
 * 判定规则：
 * - 扩展名 ∈ [CACHE_AUDIO_EXTS] 的才是音频（排除 `cover-*`、`*.part`、
 *   孤立的 `.lrc`/`.krc`、杂项文件）；
 * - 同主干的 `.lrc`/`.krc`/封面归入同一条目，大小一起计入 totalBytes。
 *
 * 性能优化：单次 NIO `walkFileTree(depth = 1)` 读取全部文件元数据（size + mtime），
 * 用 HashMap 按文件名主干 $O(N)$ 归并 sidecar，彻底消除旧实现的 $O(N^2)$ 与数十万次 NTFS stat。
 */
internal fun cacheEntries(dir: File, index: CacheIndex? = null): List<CacheEntry> {
    if (!dir.isDirectory) return emptyList()
    class RawFile(
        val file: File,
        val name: String,
        val nameLower: String,
        val stem: String,
        val ext: String,
        val size: Long,
        val mtimeMs: Long,
    )
    val audios = ArrayList<RawFile>(128)
    val sidecarsByStem = HashMap<String, MutableList<RawFile>>(128)

    runCatching {
        java.nio.file.Files.walkFileTree(
            dir.toPath(),
            emptySet(),
            1,
            object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun visitFile(
                    path: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    if (!attrs.isRegularFile) return java.nio.file.FileVisitResult.CONTINUE
                    val name = path.fileName?.toString() ?: return java.nio.file.FileVisitResult.CONTINUE
                    val dot = name.lastIndexOf('.')
                    if (dot <= 0) return java.nio.file.FileVisitResult.CONTINUE
                    val ext = name.substring(dot + 1).lowercase()
                    val stem = name.substring(0, dot)
                    val size = attrs.size()
                    val mtime = attrs.lastModifiedTime().toMillis()
                    if (ext in CACHE_AUDIO_EXTS && !name.startsWith("cover-") && !name.endsWith(".part")) {
                        audios.add(RawFile(path.toFile(), name, name.lowercase(java.util.Locale.ROOT), stem, ext, size, mtime))
                    } else if (ext in CACHE_SIDECAR_EXTS) {
                        sidecarsByStem.getOrPut(stem) { ArrayList(2) }
                            .add(RawFile(path.toFile(), name, name.lowercase(java.util.Locale.ROOT), stem, ext, size, mtime))
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            },
        )
    }

    val idxByFile = index?.snapshotByFile().orEmpty()
    val result = ArrayList<CacheEntry>(audios.size)
    for (a in audios) {
        val sc = sidecarsByStem[a.stem]
        var bytes = a.size
        val sidecarFiles = if (sc == null) emptyList() else ArrayList<File>(sc.size).also { out ->
            for (s in sc) {
                bytes += s.size
                out.add(s.file)
            }
        }
        val idxEntry = idxByFile[a.nameLower]
        val quality: String
        val title: String
        if (idxEntry != null) {
            quality = idxEntry.tag
            title = idxEntry.base
        } else {
            val legacy = parseLegacyAudioName(a.name)
            if (legacy != null) {
                quality = legacy.quality
                title = legacy.key
            } else {
                val bracket = a.stem.lastIndexOf(" [")
                quality = if (bracket > 0 && a.stem.endsWith("]")) a.stem.substring(bracket + 2, a.stem.length - 1) else ""
                title = a.stem
            }
        }
        result.add(
            CacheEntry(
                audio = a.file,
                sidecars = sidecarFiles,
                quality = quality,
                ext = a.ext,
                totalBytes = bytes,
                title = title,
                lastModifiedMs = a.mtimeMs,
            ),
        )
    }
    result.sortByDescending { it.lastModifiedMs }
    return result
}

/**
 * 删除一条缓存条目：音频 + 同主干的歌词与封面。
 *
 * @return 音频文件是否删除成功
 */
internal fun deleteCacheEntry(dir: File, audio: File, index: CacheIndex? = null): Boolean {
    if (audio.parentFile != dir) return false
    val base = audio.nameWithoutExtension
    val sidecars = dir.listFiles()?.filter {
        it.extension.lowercase() in CACHE_SIDECAR_EXTS && it.nameWithoutExtension == base
    } ?: emptyList()
    val audioOk = audio.delete()
    sidecars.forEach { runCatching { it.delete() } }
    if (audioOk) {
        index?.findByFile(audio.name)?.let { index.remove(it.key, it.tag) }
        Diag.info(AudioCache.TAG, "已删除缓存 ${audio.name}（含歌词与封面 ${sidecars.size} 个）")
    }
    return audioOk
}
