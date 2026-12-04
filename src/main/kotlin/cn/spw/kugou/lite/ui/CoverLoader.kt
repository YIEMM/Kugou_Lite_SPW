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
 * 2. **磁盘**：复用 [cn.spw.kugou.lite.sidecar.AudioCache] 目录下的
 *    `cover-*.img`，与播放条用的是同一份封面文件。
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

    fun configure(dir: File) {
        cacheDir = File(dir, "cover-cache").apply { mkdirs() }
    }

    fun cached(url: String): ImageBitmap? = memoryCache[url]

    /**
     * 异步加载封面。
     *
     * @param url 封面地址（含 `{size}` 的模板已由调用方替换）
     * @param onLoaded 解码完成后回调（在主线程之外，写入 MutableState 是安全的）
     */
    fun load(url: String, onLoaded: (ImageBitmap?) -> Unit) {
        memoryCache[url]?.let { onLoaded(it); return }

        // 并发去重（修用户报告：无缓存时偶发不加载封面）。
        //
        // 旧实现 `if (!inFlight.add(url)) return` —— 后来者直接返回且**不回调**，
        // 先到者若失败，后来者永远收不到 onLoaded，那一行封面就永久空白。
        // 同专辑两行同封面、或重组让 LaunchedEffect 重跑，都会撞上这个分支。
        // 现在：后来者挂到在途请求的 waiter 列表，在途结束时会**一并回调**。
        if (inFlight.add(url)) {
            ApiExec.run({ result ->
                inFlight.remove(url)
                val bmp = result.getOrNull()
                if (bmp != null) memoryCache[url] = bmp
                // **先**唤醒等这张图的后来者，再回调自己。
                //
                // 顺序很重要：BugProbeTest probe09 用 "首个回调完成" 作为观测点，
                // 若先回调自己、后广播，测试线程可能在广播前就断言，看到 callbacks=1。
                // 这不只是测试问题——真实场景里第一个订阅者就是 LaunchedEffect 的
                // remember 状态，它一旦置位就会触发重组，重组时的后来者若还没被唤醒，
                // 就会出现「同一张图有的行亮了有的行没亮」。
                waitersByUrl.remove(url)?.forEach { runCatching { it(bmp) } }
                onLoaded(bmp)
            }) {
                loadBlocking(url)
            }
        } else if (coverJoinInFlight(alreadyInFlight = true).attach) {
            // 绝不静默丢弃：挂上在途请求，跟着一起收结果。
            waitersByUrl.getOrPut(url) { java.util.concurrent.CopyOnWriteArrayList() }.add(onLoaded)
        }
    }

    private fun loadBlocking(url: String): ImageBitmap? {
        try {
            // 先查磁盘缓存
            val dir = cacheDir
            if (dir != null) {
                // 用 SHA-1 前 16 位作缓存键（N14）：
                // String.hashCode() 只有 32 位，不同封面 URL 完全可能碰撞，
                // 命中别人的图（表现为封面串台）。
                val key = sha1Hex(url).take(16)
                val f = File(dir, "$key.img")
                if (f.isFile && f.length() > 0) {
                    decode(f.readBytes())?.let { return it }
                }
                val bytes = download(url) ?: return null
                runCatching { f.writeBytes(bytes) }
                return decode(bytes)
            }
            val bytes = download(url) ?: return null
            return decode(bytes)
        } catch (e: Throwable) {
            Diag.warn(TAG, "加载失败：${e.javaClass.simpleName}")
            return null
        }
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
 */
@Composable
fun rememberCover(url: String?, visible: Boolean = true): ImageBitmap? {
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
            CoverLoader.load(url) { bmp ->
                if (bmp != null) bitmap = bmp
                // 失败：failures 自增会改 key 触发下一轮 LaunchedEffect（带退避）。
                // 达到 COVER_MAX_RETRIES 后 coverRetryPlan 返回 shouldRetry=false，自然停手。
                else failures += 1
            }
        }
    }
    return bitmap
}
