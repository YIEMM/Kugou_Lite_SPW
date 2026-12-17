package cn.spw.kugou.lite.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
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
        ApiExec.run({ result ->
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

    private fun loadBlocking(url: String, label: String?): ImageBitmap? {
        try {
            // 先查磁盘缓存
            val dir = cacheDir
            if (dir != null) {
                // 用 SHA-1 前 16 位作缓存键（N14）：
                // String.hashCode() 只有 32 位，不同封面 URL 完全可能碰撞，
                // 命中别人的图（表现为封面串台）。
                val key = sha1Hex(url).take(16)
                val idx = index
                // 1) 索引里登记的文件
                idx?.find(key, "")?.let { e ->
                    val f = File(dir, e.fileName)
                    if (f.isFile && f.length() > 0) {
                        decode(f.readBytes())?.let { return it }
                    }
                }
                // 2) 旧命名 <网址哈希>.img：这次知道标签了，顺手改成歌名
                val legacy = File(dir, "$key.img")
                val known = if (legacy.isFile && legacy.length() > 0) legacy.readBytes() else null
                if (known != null && idx != null && label != null) {
                    runCatching { adoptLegacyThumb(dir, idx, legacy, key, known, label) }
                }
                val bytes = known ?: download(url) ?: return null
                if (known == null) store(dir, idx, key, bytes, label)
                return decode(bytes)
            }
            val bytes = download(url) ?: return null
            return decode(bytes)
        } catch (e: Throwable) {
            Diag.warn(TAG, "加载失败：${e.javaClass.simpleName}")
            return null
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
            File(dir, entry.fileName).writeBytes(bytes)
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

    private fun decode(bytes: ByteArray): ImageBitmap? = try {
        val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))
        img?.toComposeImageBitmap()
    } catch (e: Throwable) {
        null
    }

    fun clearMemory() {
        memoryCache.clear()
    }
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
            // 配额耗尽时先取延迟再挂起等待，窗口滑出后自动放行。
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
