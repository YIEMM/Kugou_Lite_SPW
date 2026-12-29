package cn.spw.kugou.lite.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.CacheIndex
import cn.spw.kugou.lite.sidecar.displayBase
import cn.spw.kugou.lite.sidecar.imageExt
import cn.spw.kugou.lite.sidecar.takenOnDisk
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * 列表行封面加载。
 *
 * ## 为什么自己实现而不用图片库
 *
 * 插件不能引入第三方图片库（会与宿主类路径冲突）。宿主是桌面 JVM，
 * `java.desktop` 模块一定存在（宿主自己就是 AWT 应用），
 * 所以用 `ImageIO` + `toComposeImageBitmap()` 就够了。
 *
 * ## 缓存策略（两级）
 *
 * 1. **内存**：[memoryCache] 按 URL 缓存已解码的 `ImageBitmap`，
 *    列表滚动时不会重复解码。
 * 2. **磁盘**：缓存根下的 `cover-cache/`，一个 URL 一份图片字节。
 *
 * ## 磁盘文件名（2026-12-05 起）
 *
 * 用户要求缓存里的图片也按歌名命名。缩略图是按**封面网址**缓存的：同一张专辑图
 * 被一张专辑里所有的歌共用，所以文件名用的是**第一次请求它的那一行**给出的
 * 标签（歌是「曲名 - 歌手」，歌单 / 专辑是标题），对应关系记在 `cover-cache/index.tsv`
 * （[CacheIndex]）。之后别的歌再用同一个网址，直接按索引命中，不会另存一份。
 *
 * 旧命名 `<网址哈希>.img` 的文件：下次用到那个网址时顺手改名（那时才知道标签）。
 * 标签为空时仍按网址哈希命名。
 *
 * ## 线程
 *
 * 下载与解码都在 [ApiExec] 的后台线程，结果写回 `MutableState` 触发重组。
 * **绝不能**在组合期同步下载 —— 会卡住渲染线程。
 */
object CoverLoader {

    private const val TAG = "cover"

    /** 已解码的位图缓存（URL → Bitmap）。 */
    private val memoryCache = ConcurrentHashMap<String, ImageBitmap>()

    /** 正在下载的 URL，避免同一封面被重复请求。 */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /**
     * 在途下载的等待者：同一 URL 的后来者挂在这里，在途结束时会一并回调。
     * 这是「无缓存时偶发不加载封面」的关键修复点——旧实现让后来者静默丢弃。
     */
    private val waitersByUrl = ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<(ImageBitmap?) -> Unit>>()

    /** 正在从本地磁盘读取并解码的 URL，避免同专辑多行同时重复解码同一张缓存图。 */
    private val diskInFlight = ConcurrentHashMap<String, CompletableFuture<ImageBitmap?>>()

    init {
        // 禁用 ImageIO 磁盘临时文件缓存（仅兜底解码用），避免冷启动与每次解码写系统临时目录
        runCatching { javax.imageio.ImageIO.setUseCache(false) }
    }

    /** 磁盘缓存目录（由插件启动时注入）。 */
    @Volatile
    private var cacheDir: File? = null

    /** 「网址哈希 → 文件名」的索引（[CacheIndex]）；未 configure 时 null。 */
    @Volatile
    private var index: CacheIndex? = null

    fun configure(dir: File) {
        val coverDir = File(dir, "cover-cache").apply { mkdirs() }
        cacheDir = coverDir
        index = CacheIndex.open(coverDir)
    }

    fun cached(url: String): ImageBitmap? = memoryCache[url]

    /**
     * 检查该封面是否已命中内存或磁盘缓存（纯元数据探测，不解码、不发网）。
     * 供 [rememberCover] 判断是否跳过网络限流，避免重启后已缓存封面仍被 6/秒 节流。
     */
    fun hasDiskCache(url: String): Boolean {
        if (memoryCache.containsKey(url)) return true
        val dir = cacheDir ?: return false
        return findCachedFile(dir, index, url) != null
    }

    /**
     * 异步加载封面。
     *
     * @param url 封面地址（含 `{size}` 的模板已由调用方替换）
     * @param label 这张图给谁用的（「曲名 - 歌手」或歌单 / 专辑标题），用作磁盘文件名；
     *   为空时按网址哈希命名
     * @param onLoaded 解码完成后回调（在主线程之外，写入 MutableState 是安全的）
     */
    /** 保护 inFlight ↔ waitersByUrl 的交接：后来者挂 waiter 与首个请求收尾必须在同一把锁下排序。 */
    private val waitersLock = Any()

    fun load(url: String, label: String? = null, onLoaded: (ImageBitmap?) -> Unit) {
        memoryCache[url]?.let { onLoaded(it); return }

        // 并发去重（修用户报告：无缓存时偶发不加载封面）。
        //
        // 旧实现 `if (!inFlight.add(url)) return` —— 后来者直接返回且**不回调**，
        // 先到者若失败，后来者永远收不到 onLoaded，那一行封面就永久空白。
        // 后来者改成挂到 waiter 列表后仍有一个微秒级窗口：先判 inFlight 为真 → 首个请求
        // 刚好收尾（移除 waiters 与 inFlight）→ 后来者才把回调加进一个不会再被取走的列表。
        // 2026-12-17（P4/C）：把「判 inFlight / 加 waiter」和「取 waiters / 清 inFlight」
        // 都放进同一把 waitersLock：要么收尾方取到我们的 waiter，要么我们加完后因 inFlight
        // 已被清掉而成为新的 owner（重新请求一次），绝不再丢失回调。
        var owner = false
        var cached: ImageBitmap? = null
        synchronized(waitersLock) {
            val now = memoryCache[url]
            if (now != null) {
                cached = now
            } else if (inFlight.add(url)) {
                owner = true
            } else if (coverJoinInFlight(alreadyInFlight = true).attach) {
                waitersByUrl.getOrPut(url) { java.util.concurrent.CopyOnWriteArrayList() }.add(onLoaded)
            }
        }
        cached?.let { onLoaded(it); return }
        if (!owner) return
        ApiExec.runScoped(
            scope = "covers",
            lane = cn.spw.kugou.lite.sidecar.ApiLane.BACKGROUND,
            onResult = { result ->
            val bmp = result.getOrNull()
            var waiters: List<(ImageBitmap?) -> Unit> = emptyList()
            synchronized(waitersLock) {
                if (bmp != null) memoryCache[url] = bmp
                waiters = waitersByUrl.remove(url).orEmpty()
                inFlight.remove(url)
            }
            // **先**唤醒等这张图的后来者，再回调自己（顺序原因见旧注释 / BugProbeTest probe09）。
            waiters.forEach { runCatching { it(bmp) } }
            onLoaded(bmp)
        }) {
            loadBlocking(url, label)
        }
    }

    /**
     * 仅从内存或本地磁盘缓存同步读取并解码封面（绝不发网络请求、不进 ApiExec 低优队列）。
     *
     * 重启后内存缓存清空但磁盘已有缓存时，由 [rememberCover] 在 `Dispatchers.IO` 直接调用，
     * 彻底绕开与页面 API / 慢速网络下载共享的低优先级 `ApiLane.BACKGROUND` 线程池，
     * 并对同 URL 并发解码做去重。
     */
    fun loadDiskCacheBlocking(url: String, label: String? = null): ImageBitmap? {
        memoryCache[url]?.let { return it }
        val dir = cacheDir ?: return null
        val fresh = CompletableFuture<ImageBitmap?>()
        val existing = diskInFlight.putIfAbsent(url, fresh)
        if (existing != null) {
            return runCatching { existing.get() }.getOrNull()
        }
        return try {
            val bytes = readDiskBytesBlocking(dir, index, url, label)
            val bmp = if (bytes != null) decode(bytes) else null
            if (bmp != null) memoryCache[url] = bmp
            fresh.complete(bmp)
            bmp
        } catch (e: Throwable) {
            fresh.complete(null)
            null
        } finally {
            diskInFlight.remove(url, fresh)
        }
    }

    /** 仅查本地磁盘缓存字节（依次查索引精确/别名键与旧版 `.img` 文件）。 */
    private fun readDiskBytesBlocking(dir: File, idx: CacheIndex?, url: String, label: String?): ByteArray? {
        val keys = diskLookupKeys(url)
        // 1) 索引里登记的文件（依次查精确键与协议/CDN 别名键）
        for (k in keys) {
            idx?.find(k, "")?.let { e ->
                val f = File(dir, e.fileName)
                if (f.isFile && f.length() > 0) {
                    touchMtimeIfStale(f)
                    return f.readBytes()
                }
            }
        }
        // 2) 旧命名 <网址哈希>.img：这次知道标签了，顺手改成歌名
        for (k in keys) {
            val legacy = File(dir, "$k.img")
            if (legacy.isFile && legacy.length() > 0) {
                touchMtimeIfStale(legacy)
                val known = legacy.readBytes()
                if (idx != null && label != null) {
                    runCatching { adoptLegacyThumb(dir, idx, legacy, k, known, label) }
                }
                return known
            }
        }
        return null
    }

    /**
     * 同步获取封面原始字节（磁盘缓存优先，未命中再下载并落盘）。
     *
     * 供 [loadBlocking] 与 [RecognizeCardBgCache] 共用，避免识曲卡片/队列主图绕过 `cover-cache/`
     * 重启后每次都重新发网络请求。
     */
    fun loadBytesBlocking(url: String, label: String? = null): ByteArray? {
        return try {
            val dir = cacheDir
            if (dir != null) {
                val idx = index
                readDiskBytesBlocking(dir, idx, url, label)?.let { return it }
                val bytes = download(url) ?: return null
                store(dir, idx, diskLookupKeys(url).first(), bytes, label)
                return bytes
            }
            download(url)
        } catch (e: Throwable) {
            Diag.warn(TAG, "加载失败：${e.javaClass.simpleName}")
            null
        }
    }

    private fun loadBlocking(url: String, label: String?): ImageBitmap? {
        val bytes = loadBytesBlocking(url, label) ?: return null
        return decode(bytes)
    }

    private fun findCachedFile(dir: File, idx: CacheIndex?, url: String): File? {
        for (k in diskLookupKeys(url)) {
            idx?.find(k, "")?.let { e ->
                val f = File(dir, e.fileName)
                if (f.isFile && f.length() > 0) return f
            }
            val legacy = File(dir, "$k.img")
            if (legacy.isFile && legacy.length() > 0) return legacy
        }
        return null
    }

    /**
     * 命中磁盘缓存时刷新 mtime（每小时最多写一次），让 [CacheQuota.enforce] 的 LRU 淘汰
     * 真正按「最近使用时间」工作，而不是退化成「最早下载的最先被删」。
     */
    private fun touchMtimeIfStale(file: File) {
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > 3_600_000L) {
            runCatching { file.setLastModified(now) }
        }
    }

    /** 把刚下载的封面写到磁盘：有索引就按标签起名并登记，没有就退回旧命名。 */
    private fun store(dir: File, idx: CacheIndex?, key: String, bytes: ByteArray, label: String?) {
        if (idx == null) {
            runCatching { File(dir, "$key.img").writeBytes(bytes) }
            return
        }
        runCatching {
            val entry = idx.allocate(
                key, "", imageExt(bytes), label?.let { displayBase(it, "", key) } ?: key, takenOnDisk(dir, idx),
            )
            try {
                File(dir, entry.fileName).writeBytes(bytes)
            } catch (t: Throwable) {
                runCatching { idx.remove(key, "") }
                throw t
            }
        }
    }

    /**
     * 旧命名的缩略图 `<网址哈希>.img` 改到标签名下并登记。
     *
     * 已登记在别的名字下、或改名失败（被占用）就什么都不动：缩略图只是省一次下载，
     * 为它冒险不值得。
     */
    internal fun adoptLegacyThumb(
        dir: File,
        idx: CacheIndex,
        legacy: File,
        key: String,
        bytes: ByteArray,
        label: String,
    ) {
        if (idx.find(key, "") != null) return
        val entry = idx.allocate(key, "", imageExt(bytes), displayBase(label, "", key), takenOnDisk(dir, idx))
        if (!legacy.renameTo(File(dir, entry.fileName))) idx.remove(key, "")
    }

    private fun download(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 12_000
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
     * 优先走 Skia 原生解码（直接出 `ImageBitmap`，跳过 AWT ImageIO 冷启动 SPI 扫描与 BufferedImage 像素拷贝），
     * 无 Skia 原生环境的单测或异常格式再自动回退 ImageIO。
     */
    private fun decode(bytes: ByteArray): ImageBitmap? {
        val skiaBmp = try {
            org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
        } catch (_: Throwable) {
            null
        }
        if (skiaBmp != null) return skiaBmp
        return try {
            val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))
            img?.toComposeImageBitmap()
        } catch (_: Throwable) {
            null
        }
    }

    fun clearMemory() {
        memoryCache.clear()
    }

    /** 统计封面磁盘缓存 (总字节数, 封面图片数)，使用 NIO walkFileTree 避免逐文件 stat。 */
    fun usageStats(): Pair<Long, Int> {
        val d = cacheDir ?: return 0L to 0
        if (!d.isDirectory) return 0L to 0
        var totalBytes = 0L
        var count = 0
        runCatching {
            java.nio.file.Files.walkFileTree(
                d.toPath(),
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
                            if (!name.equals("index.tsv", ignoreCase = true)) {
                                count++
                            }
                        }
                        return java.nio.file.FileVisitResult.CONTINUE
                    }
                },
            )
        }
        return totalBytes to count
    }

    /** 清空全部封面内存与磁盘缓存（含识曲/拼接墙离屏背景缓存与索引）。 */
    fun clearDiskAndMemory() {
        memoryCache.clear()
        RecognizeCardBgCache.clear()
        runCatching {
            val d = cacheDir ?: return@runCatching
            if (d.isDirectory) {
                java.nio.file.Files.newDirectoryStream(d.toPath()).use { stream ->
                    for (p in stream) {
                        runCatching { java.nio.file.Files.deleteIfExists(p) }
                    }
                }
            }
        }
        runCatching { index?.clear() }
        Diag.info(TAG, "封面缓存已清空")
    }

    /** 同步查本地缓存音频的封面内存快照（0ms，供缓存管理页 LazyColumn 首帧直出）。 */
    fun peekLocalAudioCover(audio: File): ImageBitmap? = memoryCache["local:${audio.absolutePath}"]

    /**
     * 读取本地已缓存音频对应的封面（供缓存管理页展示，走 Dispatchers.IO，零网络请求）：
     * 1. 内存缓存命中直接返回；
     * 2. 同目录 sidecar 图片（.jpg/.jpeg/.png/.webp）；
     * 3. cover-cache 目录按曲目标签匹配；
     * 4. MP3 文件头部 ID3v2 APIC 内嵌封面（仅读标签头字节，不扫整首音频）。
     */
    fun loadLocalAudioCover(audio: File, sidecars: List<File>, label: String): ImageBitmap? {
        val memKey = "local:${audio.absolutePath}"
        memoryCache[memKey]?.let { return it }

        val bytes: ByteArray? =
            // 1) 同目录 sidecar 图片
            sidecars.firstOrNull { f ->
                val e = f.extension.lowercase()
                e == "jpg" || e == "jpeg" || e == "png" || e == "webp"
            }?.let { runCatching { it.readBytes() }.getOrNull() }
                // 2) cover-cache 目录按标签主干命中
                ?: findCoverInDiskCache(label)?.let { runCatching { it.readBytes() }.getOrNull() }
                // 3) MP3 内嵌 ID3v2 APIC 封面
                ?: if (audio.extension.equals("mp3", ignoreCase = true)) {
                    extractId3v2ApicBytes(audio)
                } else null

        if (bytes == null || bytes.isEmpty()) return null
        val bmp = decode(bytes) ?: return null
        memoryCache[memKey] = bmp
        return bmp
    }

    private fun findCoverInDiskCache(label: String): File? {
        val dir = cacheDir ?: return null
        if (label.isBlank() || !dir.isDirectory) return null
        val base = displayBase(label, "", "")
        if (base.isBlank()) return null
        for (ext in listOf("jpg", "jpeg", "png", "webp", "img")) {
            val f = File(dir, "$base.$ext")
            if (f.isFile && f.length() > 0L) return f
        }
        return null
    }

    /** 读取 MP3 头部 ID3v2 APIC 内嵌封面字节（只读文件头标签区，单首 < 1ms）。 */
    private fun extractId3v2ApicBytes(mp3: File): ByteArray? = runCatching {
        java.io.RandomAccessFile(mp3, "r").use { raf ->
            if (raf.length() < 10L) return@use null
            val hdr = ByteArray(10)
            raf.readFully(hdr)
            if (hdr[0] != 'I'.code.toByte() || hdr[1] != 'D'.code.toByte() || hdr[2] != '3'.code.toByte()) {
                return@use null
            }
            val verMajor = hdr[3].toInt() and 0xFF
            if (verMajor != 3 && verMajor != 4) return@use null
            val tagSize = ((hdr[6].toInt() and 0x7F) shl 21) or
                ((hdr[7].toInt() and 0x7F) shl 14) or
                ((hdr[8].toInt() and 0x7F) shl 7) or
                (hdr[9].toInt() and 0x7F)
            if (tagSize <= 0 || tagSize > 8 * 1024 * 1024) return@use null
            val tag = ByteArray(tagSize)
            raf.readFully(tag)
            var pos = 0
            while (pos + 10 <= tag.size) {
                val id0 = tag[pos].toInt() and 0xFF
                if (id0 == 0) break
                val frameId = String(tag, pos, 4, Charsets.ISO_8859_1)
                val frameSize = if (verMajor == 4) {
                    ((tag[pos + 4].toInt() and 0x7F) shl 21) or
                        ((tag[pos + 5].toInt() and 0x7F) shl 14) or
                        ((tag[pos + 6].toInt() and 0x7F) shl 7) or
                        (tag[pos + 7].toInt() and 0x7F)
                } else {
                    ((tag[pos + 4].toInt() and 0xFF) shl 24) or
                        ((tag[pos + 5].toInt() and 0xFF) shl 16) or
                        ((tag[pos + 6].toInt() and 0xFF) shl 8) or
                        (tag[pos + 7].toInt() and 0xFF)
                }
                val bodyStart = pos + 10
                if (frameSize <= 0 || bodyStart + frameSize > tag.size) break
                if (frameId == "APIC") {
                    val encoding = tag[bodyStart].toInt() and 0xFF
                    var p = bodyStart + 1
                    val end = bodyStart + frameSize
                    // 跳过 MIME type (null-terminated)
                    while (p < end && tag[p] != 0.toByte()) p++
                    p++ // null
                    if (p >= end) return@use null
                    p++ // picture type byte
                    // 跳过 description (UTF-16 双字节 00 00，其余单字节 00)
                    if (encoding == 1 || encoding == 2) {
                        while (p + 1 < end && !(tag[p] == 0.toByte() && tag[p + 1] == 0.toByte())) p += 2
                        p += 2
                    } else {
                        while (p < end && tag[p] != 0.toByte()) p++
                        p++
                    }
                    if (p < end) return@use tag.copyOfRange(p, end)
                    return@use null
                }
                pos = bodyStart + frameSize
            }
            null
        }
    }.getOrNull()
}

/**
 * URL 的 SHA-1 十六进制串（N14）。
 *
 * 用作封面磁盘缓存的键：`String.hashCode()` 只有 32 位，不同 URL 碰撞后
 * 会命中别人的图，表现为「封面串台」。SHA-1 前 16 位（64 bit）足够。
 */
private fun sha1Hex(text: String): String =
    runCatching {
        java.security.MessageDigest.getInstance("SHA-1")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }.getOrElse { text.hashCode().toUInt().toString(16) }

/**
 * 封面磁盘查找键列表：首位始终是精确 URL 的 SHA-1 前 16 位（完全兼容既有 index.tsv 与单测），
 * 随后附带协议（http/https）及酷狗封面 CDN 别名（imge.kugou.com ↔ imgessl.kugou.com）的等价键，
 * 避免不同接口或重启后返回等价镜像地址时白白重新下载同一张封面。
 */
internal fun diskLookupKeys(url: String): List<String> {
    val urls = LinkedHashSet<String>(4)
    urls.add(url)
    val schemeAlt = when {
        url.startsWith("https:", ignoreCase = true) -> "http:" + url.substring(6)
        url.startsWith("http:", ignoreCase = true) -> "https:" + url.substring(5)
        else -> null
    }
    if (schemeAlt != null) urls.add(schemeAlt)
    val snapshot = urls.toList()
    for (u in snapshot) {
        when {
            u.contains("imge.kugou.com", ignoreCase = true) ->
                urls.add(u.replace("imge.kugou.com", "imgessl.kugou.com", ignoreCase = true))
            u.contains("imgessl.kugou.com", ignoreCase = true) ->
                urls.add(u.replace("imgessl.kugou.com", "imge.kugou.com", ignoreCase = true))
        }
    }
    return urls.map { sha1Hex(it).take(16) }.distinct()
}

/** 封面加载失败后最多重试几次。3 次足够扛过普通网络抖动，又不会打爆限流配额。 */
internal const val COVER_MAX_RETRIES = 3

/** 封面重试退避的上限（毫秒）。再长用户已经滚过去了，不如等下次重组。 */
internal const val COVER_RETRY_MAX_DELAY_MS = 4_000L

/** 重试决策：要不要再试一次、隔多久再试。 */
internal data class CoverRetryPlan(val shouldRetry: Boolean, val delayMs: Long)

/**
 * 计算封面重试计划（纯函数，可单测）。
 *
 * 为什么不无限重试：封面下载走 CoverRateLimiter 全局限流，失败后立刻重试会
 * 把配额吃掉，反而让其它行的封面排不上队（表现为「满屏灰块」）。
 * 用指数退避 + 次数上限把「偶发抖动」和「这个 URL 就是坏的」区分开。
 */
internal fun coverRetryPlan(failuresSoFar: Int): CoverRetryPlan {
    val n = if (failuresSoFar < 0) 0 else failuresSoFar
    if (n <= 0) return CoverRetryPlan(shouldRetry = false, delayMs = 0L)
    if (n >= COVER_MAX_RETRIES) return CoverRetryPlan(shouldRetry = false, delayMs = COVER_RETRY_MAX_DELAY_MS)
    // 200ms / 400ms / 800ms ...，封顶到上限
    val raw = 200L shl (n - 1)
    return CoverRetryPlan(shouldRetry = true, delayMs = raw.coerceAtMost(COVER_RETRY_MAX_DELAY_MS))
}

/** 并发去重决策：同一 URL 已在下载时，后来者该不该挂到在途请求上。 */
internal data class CoverJoinDecision(val attach: Boolean)

/**
 * 并发去重的正确姿势（纯函数，可单测）。
 *
 * 旧实现 `if (!inFlight.add(url)) return` 直接返回、**不调用 onLoaded** ——
 * 先到者若失败，后来者永远收不到回调，那一行封面就永久空白。
 * 这是「无缓存时偶发不加载」最隐蔽的一条：同专辑列表里两行同封面、
 * 或重组让 LaunchedEffect 重跑，都会撞上这个分支。
 */
internal fun coverJoinInFlight(alreadyInFlight: Boolean): CoverJoinDecision =
    CoverJoinDecision(attach = alreadyInFlight)


/**
 * 记住一张封面并在加载完成后自动重组。
 *
 * ## 限流（用户需求 2026-11-21）
 *
 * 列表封面下载受 [CoverRateLimiter] 全局限流：视图范围内 6 次/秒、
 * 视图范围外 2 次/秒。配额耗尽时协程 delay 到窗口滑出再重试——
 * 协程挂起不占线程，也不丢请求（滚动到远处再滚回来，封面最终都会加载）。
 *
 * @param url 封面地址；为空时直接返回 null
 * @param visible 该行当前是否在视图范围内（列表项按可见性传入）
 * @param label 这张图给谁用的，用作磁盘缓存文件名（见 [CoverLoader]）
 */
@Composable
fun rememberCover(url: String?, visible: Boolean = true, label: String? = null): ImageBitmap? {
    if (url.isNullOrBlank()) return null
    var bitmap by remember(url) { mutableStateOf(CoverLoader.cached(url)) }
    // 失败计数驱动重试（修用户报告：无缓存时偶发不加载封面）。
    // 旧实现失败后 bitmap 仍为 null，而 LaunchedEffect(url, visible) 的 key 没变，
    // 于是**永远不会再试**——首次被限流/网络抖动打中就永久空白，滚走再滚回也不补。
    var failures by remember(url) { mutableStateOf(0) }
    LaunchedEffect(url, visible, failures) {
        if (bitmap == null) {
            // 重试前先退避：失败后立刻重试会把 CoverRateLimiter 的配额吃光，
            // 反而让其它行排不上队（用户看到「满屏灰块」）。
            val plan = coverRetryPlan(failures)
            if (failures > 0 && !plan.shouldRetry) return@LaunchedEffect
            if (plan.delayMs > 0L) delay(plan.delayMs)
            // 快车道：磁盘已有缓存时直接在 Dispatchers.IO 一次读盘 + Skia 原生解码出图，
            // 不再二次查盘、不再进低优先级 ApiExec 队列，也不被页面接口与网络下载堵住。
            val diskBmp = withContext(Dispatchers.IO) { CoverLoader.loadDiskCacheBlocking(url, label) }
            if (diskBmp != null) {
                bitmap = diskBmp
                return@LaunchedEffect
            }
            while (!CoverRateLimiter.DEFAULT.tryAcquire(visible)) {
                delay(CoverRateLimiter.DEFAULT.retryDelayMs(visible).coerceAtLeast(50L))
            }
            CoverLoader.load(url, label) { bmp ->
                if (bmp != null) bitmap = bmp
                // 失败：failures 自增会改 key 触发下一轮 LaunchedEffect（带退避）。
                // 达到 COVER_MAX_RETRIES 后 coverRetryPlan 返回 shouldRetry=false，自然停手。
                else failures += 1
            }
        }
    }
    return bitmap
}
