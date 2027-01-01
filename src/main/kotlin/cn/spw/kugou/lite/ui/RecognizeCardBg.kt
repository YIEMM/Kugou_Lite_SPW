package cn.spw.kugou.lite.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.NativeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.LinkedHashMap
import javax.imageio.ImageIO

/**
 * 重启恢复队列的缺失封面回补缓存。
 *
 * 宿主重启后接管的队列曲目常只保留标题/歌手/hash 而缺少 `imageUrl`，
 * 这里在 IO 线程做一次轻量的按 hash / 标题搜索补全，命中与未命中均缓存，避免重复请求。
 */
internal object RestoredCoverCache {
    private const val MAX_ENTRIES = 128
    private val cache: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(MAX_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
                size > MAX_ENTRIES
        },
    )

    /** 同步读取已缓存的回补封面 URL（未命中或曾确认无封面时返回 null）。 */
    fun getCached(song: cn.spw.kugou.lite.sidecar.Song): String? {
        val key = song.hash.ifBlank { "${song.title}|${song.singer}" }
        return cache[key]?.takeIf { it.isNotBlank() }
    }

    suspend fun resolve(song: cn.spw.kugou.lite.sidecar.Song): String? {
        val key = song.hash.ifBlank { "${song.title}|${song.singer}" }
        cache[key]?.let { return it.ifBlank { null } }
        val query = listOf(song.title, song.singer).filter { it.isNotBlank() }.joinToString(" ").trim()
        if (query.isBlank()) return null
        val url = withContext(Dispatchers.IO) {
            runCatching {
                val res = cn.spw.kugou.lite.sidecar.KugouApi.search(query, page = 1)?.songs.orEmpty()
                val match = res.firstOrNull { song.hash.isNotBlank() && it.hash.equals(song.hash, ignoreCase = true) }
                    ?: res.firstOrNull()
                match?.coverUrl(300)?.takeIf { it.isNotBlank() }.orEmpty()
            }.getOrDefault("")
        }
        cache[key] = url
        return url.ifBlank { null }
    }
}

/** 单张识曲卡片共用的一组资源：原图封面 + 离屏模糊背景 + 主色（一次下载、同时就绪）。 */
internal data class RecognizeCardImages(
    val sharp: ImageBitmap,
    val blurred: ImageBitmap,
    val dominantColor: Color,
)

/**
 * 识曲层叠卡片的封面、离屏模糊背景与主色共享缓存。
 */
internal object RecognizeCardBgCache {

    private const val MAX_ENTRIES = 64
    private const val SMALL_W = 128
    private const val SMALL_H = 172

    init {
        runCatching { ImageIO.setUseCache(false) }
    }

    private val cache: MutableMap<String, RecognizeCardImages> = Collections.synchronizedMap(
        object : LinkedHashMap<String, RecognizeCardImages>(MAX_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RecognizeCardImages>?): Boolean =
                size > MAX_ENTRIES
        },
    )

    fun get(url: String): RecognizeCardImages? = cache[url]

    fun clear() {
        cache.clear()
    }

    suspend fun loadPair(url: String): RecognizeCardImages? {
        if (url.isBlank()) return null
        cache[url]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val bytes = CoverLoader.loadBytesBlocking(url) ?: return@runCatching null
                val src = ImageIO.read(ByteArrayInputStream(bytes)) ?: return@runCatching null
                val small = downscaleCoverCrop(src, SMALL_W, SMALL_H)
                val dominant = extractAverageAccentColor(small)
                val t0 = System.nanoTime()
                val blurred = blurPreferNative(small, radius = 6, passes = 2)
                val ms = (System.nanoTime() - t0) / 1_000_000.0
                Diag.info("card-bg", "离屏模糊完成 ${SMALL_W}x$SMALL_H (${blurred.second}) 耗时=${"%.2f".format(ms)}ms")
                val pair = RecognizeCardImages(
                    sharp = src.toComposeImageBitmap(),
                    blurred = blurred.first.toComposeImageBitmap(),
                    dominantColor = dominant,
                )
                cache[url] = pair
                pair
            }.getOrNull()
        }
    }

    /**
     * 基于 HSV 色相分桶的高饱和主色提取（替代简单的 RGB 全图均值，避免互补色混成灰褐色）。
     *
     * 过滤过暗、过亮与低饱和像素，按 `saturation² * brightness` 加权选出最鲜明的主色调，
     * 并适度钳制输出饱和度与亮度，确保环境光与频谱条在深色界面下通透耐看。
     */
    private fun extractAverageAccentColor(img: BufferedImage): Color {
        val bins = 24
        val weightSum = FloatArray(bins)
        val rSum = FloatArray(bins)
        val gSum = FloatArray(bins)
        val bSum = FloatArray(bins)
        val hsv = FloatArray(3)

        val step = 3
        var y = 0
        while (y < img.height) {
            var x = 0
            while (x < img.width) {
                val p = img.getRGB(x, y)
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                java.awt.Color.RGBtoHSB(r, g, b, hsv)
                val s = hsv[1]
                val v = hsv[2]
                if (v in 0.14f..0.95f && s >= 0.18f) {
                    val bin = ((hsv[0] * bins).toInt()).coerceIn(0, bins - 1)
                    val w = s * s * (0.4f + 0.6f * v)
                    weightSum[bin] += w
                    rSum[bin] += r * w
                    gSum[bin] += g * w
                    bSum[bin] += b * w
                }
                x += step
            }
            y += step
        }

        var bestBin = -1
        var bestWeight = 0f
        for (i in 0 until bins) {
            if (weightSum[i] > bestWeight) {
                bestWeight = weightSum[i]
                bestBin = i
            }
        }
        if (bestBin < 0 || bestWeight <= 0.001f) {
            return Color(0xFF4F8BFF)
        }
        val avgR = (rSum[bestBin] / bestWeight).coerceIn(0f, 255f).toInt()
        val avgG = (gSum[bestBin] / bestWeight).coerceIn(0f, 255f).toInt()
        val avgB = (bSum[bestBin] / bestWeight).coerceIn(0f, 255f).toInt()
        java.awt.Color.RGBtoHSB(avgR, avgG, avgB, hsv)
        val tunedS = hsv[1].coerceIn(0.46f, 0.84f)
        val tunedV = hsv[2].coerceIn(0.62f, 0.92f)
        val rgb = java.awt.Color.HSBtoRGB(hsv[0], tunedS, tunedV)
        return Color(
            red = ((rgb ushr 16) and 0xFF) / 255f,
            green = ((rgb ushr 8) and 0xFF) / 255f,
            blue = (rgb and 0xFF) / 255f,
            alpha = 1f,
        )
    }

    private fun downscaleCoverCrop(src: BufferedImage, targetW: Int, targetH: Int): BufferedImage {
        val out = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        val scale = maxOf(targetW.toDouble() / src.width, targetH.toDouble() / src.height)
        val dw = (src.width * scale).toInt()
        val dh = (src.height * scale).toInt()
        val dx = (targetW - dw) / 2
        val dy = (targetH - dh) / 2
        g.drawImage(src, dx, dy, dw, dh, null)
        g.dispose()
        return out
    }

    /** 优先调用 C++（kugou_bridge.dll）滑动窗口高速盒式模糊，失败时自动回退 Kotlin 实现。 */
    private fun blurPreferNative(src: BufferedImage, radius: Int, passes: Int): Pair<BufferedImage, String> {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getRGB(0, 0, w, h, pixels, 0, w)
        val nativeOut = NativeBridge.boxBlurArgb(pixels, w, h, radius, passes)
        if (nativeOut != null) {
            return BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB).apply {
                setRGB(0, 0, w, h, nativeOut, 0, w)
            } to "C++ JNI"
        }
        var cur = src
        repeat(passes) { cur = boxBlur(cur, radius) }
        return cur to "Kotlin 回退"
    }

    /** 轻量可分离盒式模糊（Kotlin 回退实现）。 */
    private fun boxBlur(src: BufferedImage, radius: Int): BufferedImage {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getRGB(0, 0, w, h, pixels, 0, w)
        val tmp = IntArray(w * h)
        val dst = IntArray(w * h)
        val window = radius * 2 + 1

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var a = 0; var r = 0; var g = 0; var b = 0
                for (k in -radius..radius) {
                    val sx = (x + k).coerceIn(0, w - 1)
                    val p = pixels[row + sx]
                    a += (p ushr 24) and 0xFF
                    r += (p ushr 16) and 0xFF
                    g += (p ushr 8) and 0xFF
                    b += p and 0xFF
                }
                tmp[row + x] = ((a / window) shl 24) or ((r / window) shl 16) or ((g / window) shl 8) or (b / window)
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) {
                var a = 0; var r = 0; var g = 0; var b = 0
                for (k in -radius..radius) {
                    val sy = (y + k).coerceIn(0, h - 1)
                    val p = tmp[sy * w + x]
                    a += (p ushr 24) and 0xFF
                    r += (p ushr 16) and 0xFF
                    g += (p ushr 8) and 0xFF
                    b += p and 0xFF
                }
                dst[y * w + x] = ((a / window) shl 24) or ((r / window) shl 16) or ((g / window) shl 8) or (b / window)
            }
        }
        return BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB).apply {
            setRGB(0, 0, w, h, dst, 0, w)
        }
    }
}

@Composable
internal fun rememberRecognizeCardImages(url: String?): RecognizeCardImages? {
    val cachedNow = url?.takeIf { it.isNotBlank() }?.let { RecognizeCardBgCache.get(it) }
    var pair by remember { mutableStateOf(cachedNow) }
    LaunchedEffect(url) {
        if (url.isNullOrBlank()) {
            pair = null
        } else {
            val cached = RecognizeCardBgCache.get(url)
            if (cached != null) {
                pair = cached
            } else {
                pair = RecognizeCardBgCache.loadPair(url)
            }
        }
    }
    return cachedNow ?: pair
}
