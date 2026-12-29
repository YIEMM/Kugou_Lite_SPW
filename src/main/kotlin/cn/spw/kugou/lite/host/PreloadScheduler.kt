package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.Settings
import cn.spw.kugou.lite.sidecar.Song
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

// =====================================================================================
// G10 预载调度器：切歌时按 [PreloadPolicy] 窗口串行预载队列曲目音频。
//
// 需求（用户原话）：「跟随当前正在播放的歌曲，获取播放列表中当前播放的前 7 首
// + 后 7 首（如果前面的歌曲数量不足或已有缓存时，只获取后面的 15 首）」。
// 窗口算法在纯函数 [PreloadPolicy]（独立可测），本对象只管：开关判定、
// 代际（快速连切时旧任务整批丢弃）、single-flight（单线程执行器，
// 同一时刻至多 1 首在载——预载绝不与用户点歌抢带宽）。
// =====================================================================================
object PreloadScheduler {

    private val executor = ResettableExecutor("kugou-preload")

    /** 插件停用时由 [cn.spw.kugou.lite.KugouLitePlugin.stop] 调用；下次预载会懒重建。 */
    internal fun shutdownExecutorForUnload() { executor.shutdown() }

    /** 代际号：每次 trigger 递增。执行中的任务发现自己代际过期就整批放弃。 */
    private val generation = AtomicLong(0)

    // ---- 测试缝（internal）：真实链路下面四个默认实现走 TrackWatcher/AudioCache/KugouApi ----
    internal var queueForTest: (() -> List<Song>)? = null
    internal var cachedProbeForTest: ((Song) -> Boolean)? = null
    internal var downloadForTest: ((Song) -> Boolean)? = null
    internal var workerForTest: ((Runnable) -> Unit)? = null
    internal var backfillForTest: (() -> Unit)? = null
    /**
     * 批末配额维护的测试缝（2026-12-16）：替换掉真实的 [CacheQuota] 淘汰。
     * 真实维护要扫 GB 级缓存目录、受限于 Settings.cacheLimitGb 最小 1 GB，单测里没法便宜地观察到
     * 「监听在批末之前刚停，维护到底做没做」；用它把这件事变成可断言的调用次数。
     */
    internal var quotaMaintenanceForTest: (() -> Unit)? = null

    /**
     * 把「已有缓存但队列里还是空壳」的歌的地址回填进宿主队列（见 [QueueBackfillPolicy]）。
     *
     * 每下好一首调一次，而不是等一整批结束：一批十几首，限速时要几分钟；用户一切歌这批就
     * 作废，等到批末才回填等于大多数字时候不回填。每次只有刚下好的那一首满足条件，
     * 实际就是一次单项更新，与队列补齐线程下完一首的更新是同一量级。
     *
     * 默认走 [PlaybackBridge.backfillCachedPaths]；测试可替换。失败只记日志 —— 预载是尽力而为，
     * 回填失败无非退回原状（切歌时由 TrackWatcher 现补地址），不该连累预载本身。
     */
    private fun backfillQueuePaths() {
        runCatching { backfillForTest?.invoke() ?: PlaybackBridge.backfillCachedPaths() }
            .onFailure { Diag.warn(TAG, "预载后回填队列地址失败（切歌时会现补）：${it.javaClass.simpleName}: ${it.message}") }
    }

    internal fun resetForTest() {
        queueForTest = null
        cachedProbeForTest = null
        downloadForTest = null
        workerForTest = null
        backfillForTest = null
        quotaMaintenanceForTest = null
    }

    /**
     * 监听停了（插件停用）：排着、跑着的预载整批作废（2026-12-13）。
     *
     * 预载跑在自己的单线程上，一批十几首，限速时要几分钟。以前监听停了它照跑：继续为旧队列下载，
     * 下完还往宿主队列里回填地址，批末再按「队列为空」做一轮没有邻位豁免的配额淘汰 —— 全都发生在
     * 插件已经被停用之后。代际号往前走一步，[preloadBatch] 在每一首之前、下载之后都会看到自己过期。
     */
    internal fun cancel() {
        generation.incrementAndGet()
    }

    /**
     * 切歌触发。非阻塞：任务丢给单线程执行器，绝不拖慢 [TrackWatcher] 轮询。
     *
     * 开关关/数量 0/队列空/当前曲不在队列时零动作（零下载调用）。
     */
    fun trigger(currentTrackId: String) {
        if (!Settings.preloadAhead) return
        val count = Settings.preloadAheadCount
        if (count <= 0) return

        val rawList = queueForTest?.invoke() ?: TrackWatcher.snapshot()
        val list = if (queueForTest != null) {
            rawList
        } else {
            resolveEffectivePreloadOrder(rawList, currentTrackId)
        }
        val index = list.indexOfFirst { trackIdOf(it) == currentTrackId }
        if (index < 0) return

        val isCached: (Int) -> Boolean = { i ->
            val song = list[i]
            cachedProbeForTest?.invoke(song) ?: (AudioCache.localFileOrNull(song) != null)
        }
        val targets = PreloadPolicy.windowIndices(
            current = index,
            length = list.size,
            backward = count,
            forward = FORWARD_FIXED,
            fallbackBackward = FALLBACK_FIXED,
            isCached = isCached,
        )
        if (targets.isEmpty()) return

        val gen = generation.incrementAndGet()
        val songs = targets.map { list[it] }
        val runnable = Runnable { preloadBatch(gen, songs, list) }
        workerForTest?.invoke(runnable) ?: executor.execute(runnable)
    }

    /**
     * 在宿主处于随机播放模式时，按宿主内部洗牌顺序重排预载队列，
     * 让「前 7 首 + 后 N 首」真正命中下一首即将播到的随机曲目。
     */
    private fun resolveEffectivePreloadOrder(rawList: List<Song>, currentTrackId: String): List<Song> {
        if (rawList.size <= 1) return rawList
        val origIds = rawList.map { trackIdOf(it) }
        val order = runCatching { HostQueueReader.readEffectiveOrder(fallbackOriginalIds = origIds) }.getOrNull()
        if (order == null || !order.isShuffle || order.ids.isEmpty()) return rawList
        val byId = HashMap<String, Song>(rawList.size)
        for (s in rawList) byId.putIfAbsent(trackIdOf(s), s)
        val reordered = order.ids.mapNotNull { byId[it] }
        if (reordered.isEmpty() || reordered.none { trackIdOf(it) == currentTrackId }) return rawList
        Diag.info(TAG, "随机播放预判：已按宿主洗牌队列顺序预载（mode=${order.modeName}，共 ${reordered.size} 首）")
        return reordered
    }

    /** 串行预载一批（执行器单线程天然 single-flight）；代际过期整批放弃。 */
    private fun preloadBatch(gen: Long, songs: List<Song>, effectiveQueue: List<Song>) {
        val downloaded = mutableListOf<String>()
        for (song in songs) {
            if (generation.get() != gen) {
                Diag.info(TAG, "预载代际过期（已切歌），放弃剩余 ${songs.size - downloaded.size} 首")
                return
            }
            // 执行到该首时再探一次缓存：前面几首的下载可能已让它「过期」
            val probe = cachedProbeForTest
            if (probe != null) {
                if (probe(song)) continue
            } else {
                if (AudioCache.localFileOrNull(song) != null) continue
            }
            val ok = downloadForTest?.invoke(song) ?: run {
                // 真实链路：取流 + 下载到缓存（复用 AudioCache.ensureLocal 的单飞/校验）。
                // 取流失败不致命：预载是尽力而为，真到播放时 TrackWatcher 会正路重试。
                runCatching {
                    val stream = KugouApi.streamUrl(song) ?: return@run false
                    val lrc = runCatching {
                        KugouApi.lyricByHash(KugouApi.lyricKeyFor(song.hash, song.albumAudioId), song.title, song.singer)
                    }.getOrNull()
                    AudioCache.ensureLocal(song, stream, lrc) != null
                }.getOrDefault(false)
            }
            // 下载途中又切了歌、或者监听停了：这一首下完就收手，不再回填宿主队列
            // （回填是动宿主队列，插件停用之后不能做；切歌之后也不该把旧批次的地址写进新局面）
            if (generation.get() != gen) {
                Diag.info(TAG, "预载代际过期（已切歌或监听已停），本批到此为止")
                return
            }
            if (ok) {
                downloaded.add(song.title)
                backfillQueuePaths()
            } else {
                Diag.warn(TAG, "预载失败「${song.title}」（播放时会正路重试）")
            }
        }
        if (downloaded.isNotEmpty()) {
            Diag.info(TAG, "预载完成 $downloaded")
        }
        // 小修⑤（二轮审查）：一轮预载最多 ~15 首 × 20MB ≈ 300MB+，而 CacheQuota
        // 只在插件启动跑——运行期配额失守。批次结束后按当前设置触发一次
        // enforce（ApiExec 外的调度线程可接受：纯删除、有上限，且 batch 本就
        // 串行低频）。注意：正在播放的文件不在本目录豁免清单里也不会被删错——
        // 宿主播放走的是已打开的文件句柄，Windows/Linux 都允许删除已打开文件。
        // 期间监听停了（或又切了歌）就不做：那时的豁免名单是按空队列算的，等于没有邻位豁免（见 cancel）。
        if (generation.get() != gen) return
        runCatching {
            val hook = quotaMaintenanceForTest
            if (hook != null) {
                hook()
                return@runCatching
            }
            val dir = cn.spw.kugou.lite.sidecar.AudioCache.audioDirForTest() ?: return@runCatching
            val limit = cn.spw.kugou.lite.sidecar.Settings.cacheLimitGb * 1024L * 1024L * 1024L
            // G7-①：邻位（当前曲 ±4 首）缓存进 keepNames——把正要听/刚听完的
            // 邻位挤掉等于白下载一遍，预载收益归零。队列未登记/未开播 → 空集零豁免。
            val keep = runCatching {
                CacheEvictionGuard.keepNamesFor(effectiveQueue, TrackWatcher.currentTrackId())
            }.getOrDefault(emptySet())
            val dropped = cn.spw.kugou.lite.sidecar.CacheQuota.evictAudioWithSidecars(dir, limit, keep)
            // G7-③：被淘汰音频同步移除歌词登记（三件套第三件，防悬空登记/歌词错配）
            cn.spw.kugou.lite.host.CacheEvictionGuard.unregisterEvicted(dropped)
            if (dropped.isNotEmpty()) {
                Diag.info(TAG, "预载后配额维护：淘汰 ${dropped.size} 个文件（LRU，含随附歌词与登记清除）")
            }
        }.onFailure {
            Diag.warn(TAG, "预载后配额维护失败（下次预载再试）：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private const val FORWARD_FIXED = 7
    private const val FALLBACK_FIXED = 15
    private const val TAG = "PreloadScheduler"

    /** 与 TrackWatcher 同款 id 规则（kugou-<hash|albumAudioId>）。 */
    private fun trackIdOf(song: Song): String = song.hash.ifBlank { song.albumAudioId }.let { "kugou-$it" }
}
