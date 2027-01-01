package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag

/**
 * MV 加载结果 —— 界面据此决定显示画面还是错误文案。
 */
sealed class MvLoad {
    /** 找到可播放的 MV，且已拿到至少一个播放地址。 */
    data class Ready(
        val info: MvInfo,
        val detail: MvDetail,
        val urls: List<String>,
    ) : MvLoad()

    /** 这首歌没有可播放的 MV（曲库没有关联、或只有 UGC/短视频）。 */
    data object NoMv : MvLoad()

    /** 有 MV 但取地址失败（接口异常 / CDN 无地址）。 */
    data class Failed(val reason: String) : MvLoad()
}

/**
 * MV 查询链路：/kmr/audio/mv → /video/detail → /video/url。
 *
 * ## 为什么分三步而不是一步
 *
 * 酷狗没有「给我这首歌的 MV 播放地址」这种一步接口：
 *
 * 1. `/kmr/audio/mv` 按 album_audio_id 查这首曲子在曲库里**关联的 MV 记录**
 *    （同一首歌可能有多支：官方 MV、饭拍、短视频切片）；
 * 2. `/video/detail` 用视频 id 取标题、时长等展示信息；
 * 3. `/video/url` 用**片源 hash**（每个清晰度一个）换真正的 MP4 地址。
 *
 * 三步都在 sidecar/rust 里，Kotlin 只做编排与解析（R17：不直连酷狗域名冒签名）。
 *
 * ## 缓存
 *
 * 前三步结果按 album_audio_id 缓存 10 分钟：右键菜单每次弹出都要判「这首歌
 * 有没有 MV」，不缓存就会每右键一次打三次请求，很快踩到风控。
 */
object MvApi {

    private const val TAG = "MvApi"

    /** MV 查询结果缓存，TTL 10 分钟。key = album_audio_id。 */
    private val cache = object : LinkedHashMap<String, Pair<Long, MvInfo?>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, MvInfo?>>): Boolean =
            size > 200
    }

    private const val CACHE_TTL_MS = 10 * 60 * 1000L

    /** 进行中的异步预取等待队列：同一首歌并发预取只发一次请求，但所有监听者都会收到回调。 */
    private val inflight = HashMap<String, MutableList<(MvInfo?) -> Unit>>()

    /** 上次失败原因（供界面与日志用）。 */
    @Volatile
    var lastError: String? = null
        private set

    /** 统一缓存键。 */
    private fun cacheKey(song: Song): String = song.albumAudioId.ifBlank { song.mvHash.ifBlank { song.hash } }

    /**
     * 非阻塞读取缓存状态：
     * - `true`：已确认有 MV（缓存命中，或列表项自带非空 `mvHash`）
     * - `false`：已确认无 MV
     * - `null`：尚未查询或缓存已过期
     */
    fun hasCachedMv(song: Song): Boolean? {
        val key = cacheKey(song)
        if (key.isBlank()) return false
        synchronized(cache) {
            val hit = cache[key]
            if (hit != null && System.currentTimeMillis() - hit.first < CACHE_TTL_MS) {
                return hit.second != null
            }
        }
        return if (song.mvHash.isNotBlank()) true else null
    }

    /** 非阻塞读取已缓存的 [MvInfo]；未命中或过期返回 null。 */
    fun cachedInfo(song: Song): MvInfo? {
        val key = cacheKey(song)
        if (key.isBlank()) return null
        synchronized(cache) {
            val hit = cache[key] ?: return null
            if (System.currentTimeMillis() - hit.first >= CACHE_TTL_MS) return null
            return hit.second
        }
    }

    /**
     * 后台异步预取 MV 信息（带去重）；供右键菜单和 Hero 卡片决定是否显示「播放 MV」。
     *
     * 如果缓存已命中，会直接同步回调 [onResult]，不新起线程；
     * 若同一首歌已有在途请求，则把 [onResult] 挂入等待队列，避免丢失回调。
     */
    fun prefetchInfo(song: Song, onResult: ((MvInfo?) -> Unit)? = null) {
        val key = cacheKey(song)
        if (key.isBlank()) {
            onResult?.invoke(null)
            return
        }
        synchronized(cache) {
            val hit = cache[key]
            if (hit != null && System.currentTimeMillis() - hit.first < CACHE_TTL_MS) {
                onResult?.invoke(hit.second)
                return
            }
        }
        val shouldStart = synchronized(inflight) {
            val waiters = inflight[key]
            if (waiters != null) {
                if (onResult != null) waiters.add(onResult)
                false
            } else {
                val list = mutableListOf<(MvInfo?) -> Unit>()
                if (onResult != null) list.add(onResult)
                inflight[key] = list
                true
            }
        }
        if (!shouldStart) return
        Thread({
            var fetched: MvInfo? = null
            try {
                fetched = info(song)
            } finally {
                val waiters = synchronized(inflight) { inflight.remove(key).orEmpty() }
                waiters.forEach { cb -> runCatching { cb(fetched) } }
            }
        }, "mv-prefetch-$key").apply { isDaemon = true }.start()
    }

    /**
     * 这首歌有没有 MV —— 供右键菜单显隐用。
     *
     * 命中缓存立即返回；未命中会真的请求接口。
     */
    fun hasMv(song: Song): Boolean = info(song) != null

    /** 查（并缓存）该曲关联的曲库 MV；没有则 null。 */
    fun info(song: Song): MvInfo? {
        val key = cacheKey(song)
        if (key.isBlank()) return null

        synchronized(cache) {
            val hit = cache[key]
            if (hit != null && System.currentTimeMillis() - hit.first < CACHE_TTL_MS) {
                return hit.second
            }
        }

        // 请求失败不进缓存（2026-12-13）：`null` 既可能是「确实没有 MV」，也可能是「请求失败」。
        // 只有请求成功（哪怕结果是「没有」）才缓存。
        val (succeeded, fetched) = runCatching { fetchInfo(song) }.getOrElse { e ->
            lastError = "查询 MV 失败：${e.javaClass.simpleName}"
            Diag.warn(TAG, "查询 MV 失败：${e.message}")
            false to null
        }
        if (succeeded) {
            synchronized(cache) { cache[key] = System.currentTimeMillis() to fetched }
        }
        return fetched
    }

    /**
     * 完整加载一支 MV：查信息 → 取详情 → 取播放地址。
     *
     * @param qualityIndex 用 [MvInfo.sources] 的哪一档；越界时回退到第 0 档
     */
    fun load(song: Song, qualityIndex: Int = 0): MvLoad {
        val mv = info(song) ?: return MvLoad.NoMv
        val idx = qualityIndex.coerceIn(0, mv.sources.lastIndex.coerceAtLeast(0))
        val source = mv.sources.getOrNull(idx) ?: return MvLoad.NoMv

        val detail = if (mv.videoId.isNotBlank()) {
            runCatching { fetchDetail(mv.videoId) }.getOrElse {
                MvDetail(mv.videoId, mv.title, mv.durationSec)
            }
        } else {
            MvDetail("", mv.title, mv.durationSec)
        }

        val urls = runCatching { fetchUrls(source.hash) }.getOrElse { e ->
            lastError = "取播放地址失败：${e.javaClass.simpleName}"
            Diag.warn(TAG, "取播放地址失败：${e.message}")
            emptyList()
        }
        if (urls.isEmpty()) {
            val reason = lastError ?: "MV 地址获取失败"
            Diag.warn(TAG, "「${song.title}」MV 无可用播放地址（清晰度=${source.label}）")
            return MvLoad.Failed(reason)
        }
        return MvLoad.Ready(mv, detail, urls)
    }

    // ------------------------------------------------------------ 网络（经 sidecar）

    private fun fallbackMvFromHash(song: Song): MvInfo? {
        val hash = song.mvHash.trim()
        if (hash.isBlank()) return null
        return MvInfo(
            videoId = "",
            durationSec = song.durationSec,
            sources = listOf(MvSource(hash = hash, label = "默认", codec = "H.264")),
            isOfficial = true,
            title = song.title,
            author = song.singer,
        )
    }

    /**
     * @return 「请求是否成功」与查到的 MV 信息。请求失败时第一项为 false（第二项为 null），
     *   由 [info] 决定不缓存；没有 album_audio_id 但有 mvHash 时回退到直连片源。
     */
    private fun fetchInfo(song: Song): Pair<Boolean, MvInfo?> {
        val albumAudioId = song.albumAudioId.ifBlank {
            return true to fallbackMvFromHash(song)
        }
        val body = KugouApi.getJsonForMv(
            path = "/kmr/audio/mv",
            params = mapOf(
                "album_audio_id" to albumAudioId,
                // fields 必须带 h264/h265，否则响应里没有片源 hash，等于查不到 MV
                "fields" to "mkv,tags,h264,h265,authors",
            ),
        )
        if (body == null) {
            val fallback = fallbackMvFromHash(song)
            return if (fallback != null) false to fallback else false to null
        }
        val picked = MvCatalog.pick(body) ?: fallbackMvFromHash(song)
        Diag.info(TAG, "「${song.title}」MV 查询：albumAudioId=$albumAudioId → ${if (picked == null) "无" else "${picked.sources.size} 档片源"}")
        return true to picked
    }

    internal fun fetchDetail(videoId: String): MvDetail {
        val body = KugouApi.getJsonForMv("/video/detail", mapOf("id" to videoId))
        return MvUrls.detail(body, videoId)
    }

    private fun fetchUrls(hash: String): List<String> {
        // noCache：MV 地址是带时效的签名链接，吃 120s apicache 会拿到过期地址
        val body = KugouApi.getJsonForMv("/video/url", mapOf("hash" to hash), noCache = true)
        return MvUrls.all(body, hash)
    }

    /**
     * 纯逻辑：这首歌是否值得显示/响应「播放 MV」。
     *
     * 抽出来是为了可单测 —— 真机上「右键没反应」和「菜单不存在」看起来一样，
     * 只能靠这条判据回归保护，不能靠肉眼。
     */
    fun hasMvFor(song: Song): Boolean {
        // 没有 album_audio_id、mvHash 也没有 hash 时，接口根本无从查起 → 视为没有 MV
        if (song.albumAudioId.isBlank() && song.mvHash.isBlank() && song.hash.isBlank()) return false
        return hasMv(song)
    }

    /** 测试/排障用：清空缓存。 */
    internal fun clearCache() {
        synchronized(cache) { cache.clear() }
    }
}
