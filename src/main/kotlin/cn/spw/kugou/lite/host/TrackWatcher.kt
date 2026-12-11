package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.Id3CoverWriter
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.StreamInfo
import cn.spw.kugou.lite.sidecar.normalizeCachePath
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 切歌监听：宿主切到队列里的下一首时，自动补上音频源。
 *
 * ## 为什么需要它
 *
 * 建队列时只能为**当前曲目**准备本地文件，队列里其余曲目的 `path` 是空占位。
 * 宿主切过去时没有音频源，表现为「切过去没声音」。
 *
 * ## 为什么用轮询而不是事件
 *
 * 官方的 `PlaybackExtensionPoint.onStateChanged(State)` 只给状态枚举
 * （Idle/Buffering/Ready/Ended），**拿不到当前曲目**。
 * 而 `PlaybackController.getPlaybackQueueState()` 返回的 StateFlow 需要
 * kotlinx-coroutines 收集 —— 插件没有 coroutines 编译期依赖（宿主自带但
 * 未声明 compileOnly），直接用会编译失败。
 *
 * 所以用**官方只读 API + 轮询**：
 * ```
 * WorkshopApi.playback().getCurrentMediaItem()   // 官方 API，返回当前曲目
 * ```
 * 每 700 ms 读一次，id 变化就认为切歌了。
 *
 * ## 为什么 id 前缀很重要
 *
 * 我们构造的曲目 id 是 `kugou-<hash>`。轮询时只处理这个前缀，
 * 避免干扰宿主自己播放本地曲库时的行为。
 */
object TrackWatcher {

    private const val TAG = "watch"

    /** 我们的曲目 id 前缀，见 [PlaybackBridge] 的 buildTrackId。 */
    private const val ID_PREFIX = "kugou-"

    private const val POLL_MS = 700L

    /**
     * 同一首歌的重绑冷却时间。
     *
     * 宿主可能在切歌瞬间多次上报同一个 id（内部状态抖动、快速连点等）。
     * 每次重绑都要取流 + 可能下载 + prepare/play，重复执行会卡顿，
     * 也可能打断刚开始的播放。30 秒足够覆盖这些抖动。
     */

    /** 记录每首歌最近一次绑定的时间戳（id → ms）。 */
    private val lastBoundAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kugou-lite-watch").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

    @Volatile
    private var running = false

    /** 上次处理过的曲目 id，用于判断是否真的切歌了。 */
    private val lastHandled = AtomicReference<String?>(null)
    /** 同曲早退日志去重：最近一次已记过「跳过绑定」的曲目 id（单线程轮询访问）。 */
    private var skipLoggedFor: String? = null

    /** 当前队列（id → Song），由 [updateQueue] 在建立队列时填充。 */
    @Volatile
    private var queueMap: Map<String, Song> = emptyMap()

    /** 队列的**有序**列表（续拉时要按顺序判断是否到末尾）。 */
    @Volatile
    private var queueList: List<Song> = emptyList()

    /**
     * 续拉回调：当播放位置接近队列末尾时调用，让调用方去拉下一批并追加。
     *
     * ## 为什么放在这里（用户反馈 #2 / #4）
     *
     * - 歌单详情只拉第一页（50 首），播完就停
     * - 私人 FM 一次只取 5 首，播完即止
     *
     * 两者都需要「快播完时自动续」。回调由 [updateQueue] 的调用方设置：
     * 详情页设成「拉下一页歌单」，FM 卡设成「拉下一批 FM」。
     *
     * 回调在**监听线程**上执行（非 UI 线程），实现方自己负责切线程。
     */
    @Volatile
    private var onNeedMore: (() -> Unit)? = null

    /** 上一次触发续拉的时间，防止同一次切歌反复触发。 */
    @Volatile
    private var lastExtendAt = 0L
    private const val EXTEND_COOLDOWN_MS = 3_000L

    /**
     * 补流失败的重试策略（BUG-05）：失败后延迟重试、限次数，
     * 修复「补流失败 → 永远静音」。
     */
    private val streamRetry = StreamRetryPolicy()

    /**
     * G15 日志纪律（G7-④）：上报重试日志状态门——进入重试态放行一条，
     * 上报成功（终态）复位。通道级单实例：退避本就按整条 CSCC 通道算（见
     * ListenReporter），不按曲目分。
     */
    private val listenLogGate = ListenLogGate()

    /** 历史列表上传通道的日志门（与 CSCC 的 [listenLogGate] 同款，通道独立计数）。 */
    private val uploadLogGate = ListenLogGate()

    /**
     * G15 遗留①（2026-12-06）：上报专用单线程执行器。真机 12:35 实锤：CSCC 每首
     * 首个请求必读超时（约 10s）+ 502 重试，在轮询线程上把切歌监听卡住 10~20s
     * （[buffer] 判定日志出现 12.7s 空档）。网络调用全部挪到这里串行执行（保序），
     * 轮询线程只算增量。守护线程、不随 stop 关闭（闲置无害，避免 start 复用已
     * shutdown 执行器的拒绝异常——主轮询执行器有同类隐患，此处不复制它）。
     */
    private val reportExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kugou-lite-report").apply { isDaemon = true }
    }

    /** 可注入分发器：生产 = [reportExecutor] 串行执行；测试可置为调用线程直跑（确定性）。 */
    @Volatile
    internal var reportDispatch: (Runnable) -> Unit = { r -> reportExecutor.execute(r) }



    /**
     * 登记当前播放队列，供切歌时查表。
     *
     * @param songs 队列里的全部歌曲（顺序与建队列时一致）
     * @param startIndex 本次建队列时**已经处理好**的起始曲目下标。
     * @param needMore 接近队列末尾时的续拉回调（null = 不需要续拉）
     *
     * 把起始曲目预先标记为「已处理」很重要：点歌流程里已经完成取流、
     * 下载、写 ID3、绑定音频源，监听启动后如果又对同一首重做一遍，
     * 就会在播放开始约 1 秒内触发一次整文件重写 —— 表现为「卡一下」。
     */
    fun updateQueue(songs: List<Song>, startIndex: Int = 0, needMore: (() -> Unit)? = null) {
        queueList = songs
        queueMap = songs.associateBy { trackIdOf(it) }
        onNeedMore = needMore
        lastExtendAt = 0L
        // 新队列 = 新上下文：旧队列的补流重试作废
        streamRetry.onResolved()
        songs.getOrNull(startIndex)?.let { lastHandled.set(trackIdOf(it)) }
        Diag.info(TAG, "已登记队列 ${queueMap.size} 首（起始曲目已标记为已处理，续拉=${needMore != null}）")
        // 新队列取代了宿主手里的旧队列：上次因「宿主队列在用」而没改名的旧缓存，
        // 这下可以改了。排一轮后台扫描（见 CacheMigration）；失败不影响建队。
        runCatching { AudioCache.scheduleLegacySweep(delayMs = 3_000L) }
            .onFailure { Diag.warn(TAG, "排旧缓存扫描失败（下次再试）：${it.message}") }
    }

    /**
     * 队列增长后调用：刷新映射，不清空「已处理」标记。
     *
     * 续拉拿到新歌并追加到播放队列后，用它把新歌登记进来，
     * 否则切到新歌时会被当成「未知曲目」跳过补流。
     */
    fun appendToQueue(added: List<Song>) {
        if (added.isEmpty()) return
        queueList = queueList + added
        queueMap = queueMap + added.associateBy { trackIdOf(it) }
        // 新追加的歌允许立刻补流，不受旧冷却影响
        lastExtendAt = 0L
        Diag.info(TAG, "队列已追加 ${added.size} 首（当前共 ${queueList.size} 首）")
    }

    /**
     * 把不可播的曲目从登记的队列里移除。
     *
     * 与 [PlaybackBridge.removeFromQueue] 配套：那边改宿主队列，这边改
     * 自己维护的 `queueList`/`queueMap`，否则下标会错位、`maybeRequestMore`
     * 也会按旧长度判断。
     *
     * @return 移除后的剩余列表（供调用方重建宿主队列）
     */
    fun dropFromQueue(dead: List<Song>): List<Song> {
        if (dead.isEmpty() || queueList.isEmpty()) return queueList
        val deadIds = dead.map { trackIdOf(it) }.toHashSet()
        val before = queueList.size
        val remaining = queueList.filter { trackIdOf(it) !in deadIds }
        if (remaining.size == before) return queueList
        queueList = remaining
        queueMap = queueMap - deadIds
        // N16：日志必须在赋值**前**用捕获的 before 拼出来，否则两侧打印
        // 同一个数（queueList 已是 remaining），看不出剔除了多少。
        Diag.info(TAG, dropRemovedMessage(before, remaining.size))
        return remaining
    }

    /** 当前登记的队列（只读副本）。 */
    fun snapshot(): List<Song> = queueList

    /**
     * G7-①：当前播放队列里「当前曲 ±4 首」已缓存音频的文件名集合（LRU 豁免清单）。
     *
     * 为什么在监听器里算：有序队列快照只有这里有（[snapshot]）；窗口与命名
     * 纯逻辑在 CacheEvictionGuard.keepNamesFor。未开播 / 当前曲不在队列 /
     * 邻位无缓存 → 空集，淘汰退化为原行为（无害，CacheQuotaTest 语义不破坏）。
     */
    fun keepNamesAroundCurrent(): Set<String> = runCatching {
        CacheEvictionGuard.keepNamesFor(snapshot(), currentTrackId())
    }.getOrDefault(emptySet())


    /**
     * 当前正在播放的曲目 id（以 `kugou-` 开头）。
     *
     * 供详情页在追加队列时定位「当前播到第几首」。读不到返回空串。
     */
    fun currentTrackId(): String = readCurrentTrackId().orEmpty()

    /**
     * 当前曲目的**完整身份**（MediaItem.id + MediaItem.path），供 AMLL 桥使用。
     *
     * 读不到任一项就返回 null —— **不兜底、不缓存旧值**（R5）。
     *
     * ## 为什么 path 必须原样来自宿主 MediaItem
     *
     * AMLL 的 TrackIdentity.matches 规则是「一端 path 空、另一端非空就拒收」，且
     * Windows 路径按不区分大小写比较。我们若把 audio-cache 里自己拼的路径传过去，
     * 哪怕指向同一个文件，只要字符串形态和宿主不一致，AMLL 端就判定为另一首歌而
     * **整条拒收**（TTML 与底栏一起没了）。所以这里只做「读出来原样交出去」，
     * 一个字符都不加工。
     *
     * ## 为什么不缓存「上一首的身份」
     *
     * 宿主切歌的瞬间（TrackWatcher 700ms 轮询有滞后），这里读到的可能仍是上一首。
     * 若把它缓存起来当兜底，AmllBridge 就会拿「上一个 trackId」去匹配新歌 ——
     * 正是「歌词错配到上一首」的成因。宁可返回 null 让桥这一轮什么都不做。
     *
     * 只读：不触碰 [lastHandled] 等监听状态，可在任意线程调用。
     */
    fun currentIdentity(): HostIdentity? {
        // 优先队列状态：它能**成对**给出 (id, path)，且那个 path 就是宿主
        // MediaItem 里存着的、我们入队时写入的同一个字符串。AMLL 端
        // currentIdentity 取的也是它（AmllRuntime.hostIdentityFor），两边逐字符一致，
        // matches 才能过 normalized 比较。
        //
        // 关键（amll-into-spw interop/TrackIdentity.kt:14-15）：任一端 path 为空时，
        // 必须**两端都为空**且 id 相等才匹配。所以「我们传空、对方有值」会被整条拒收 ——
        // 不能拿空串当万能降级，必须尽量交出与宿主一致的真实 path。
        readIdentityFromQueueState()?.let { (queueId, queuePath) ->
            if (queueId.isNotBlank() && queuePath.isNotBlank()) return HostIdentity(queueId, queuePath)
        }

        // 队列没给出 path（非当前曲目是空占位、或队列读取失败）时，退回老路：
        // 官方 API 那条在真机常拿不到；实在没有就交出空串，让 AMLL 走
        // 「两端都为空」分支按 id 比对（能否通过取决于 AMLL 侧是否也为空）。
        val id = readCurrentTrackId()?.takeIf { it.isNotBlank() } ?: return null
        // 补 path：先试官方 API，再退回空串。
        //
        // 退回空串而不是 return null，是因为「身份读不到就整轮跳过」曾让桥
        // 在真机上一次都没投喂成功（日志长期是「当前=无」）。交出空串至少还能走
        // TrackIdentity 的「两端都为空 ⇒ 按 id 比对」分支。
        //
        // 注意这条分支**不保证**能过：若 AMLL 侧拿到了非空 path，它会拒收
        // （见 interop/TrackIdentity.kt:14-15，要求两端同时为空）。所以真正的
        // 主力是上面那段队列状态 —— 那里才能拿到与宿主逐字符一致的 path。
        return HostIdentity(id, readCurrentAudioPath().orEmpty())
    }

    /**
     * 读当前曲目在宿主里的音频路径（MediaItem.path）。
     *
     * ## 复用点
     *
     * 反射套路与 [readFromWorkshopApi] **完全一致**（同一条
     * `WorkshopApi.playback()` → `getCurrentMediaItem()`），只是第二个访问器
     * 换成 `getPath()`（R18/R19：宿主混淆名靠 @Metadata 与固定访问器名定位，
     * 访问器名 id/path 来自 PiscesMediaItem 的 toString 模板，见 PlaybackBridge）。
     *
     * 失败一律返回 null：读不到路径时桥会跳过本轮提交（R5 宁可不对也不错），
     * 绝不自己拼 audio-cache 路径顶上（见 [currentIdentity] 的说明）。
     */
    private fun readCurrentAudioPath(): String? = try {
        val api = Class.forName("com.xuncorp.spw.workshop.api.WorkshopApi", true, javaClass.classLoader)
        val playback = api.getMethod("playback").apply { isAccessible = true }.invoke(null) ?: return null
        val item = playback.javaClass.getMethod("getCurrentMediaItem").apply { isAccessible = true }.invoke(playback) ?: return null
        item.javaClass.getMethod("getPath").apply { isAccessible = true }.invoke(item) as? String
    } catch (t: Throwable) {
        // 与 readFromWorkshopApi 同策略：只报一次原因防刷屏（700ms 轮询热路径）。
        val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        if (!reportedAudioPathFailure) {
            reportedAudioPathFailure = true
            Diag.warn(TAG, "读 MediaItem.path 失败：${cause.javaClass.simpleName}: ${cause.message}")
        }
        null
    }

    fun start() {
        if (running) return
        running = true
        executor.execute {
            Diag.info(TAG, "切歌监听已启动（轮询 ${POLL_MS}ms）")
            while (running) {
                try {
                    pollOnce()
                } catch (t: Throwable) {
                    // 监听线程绝不能抛出去，否则整个监听静默死掉
                    Diag.warn(TAG, "轮询异常：${t.javaClass.simpleName}: ${t.message}")
                }
                try {
                    Thread.sleep(POLL_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    fun stop() {
        running = false
        runCatching { executor.shutdownNow() }
        lastHandled.set(null)
        BufferIndicator.clear()
        queueMap = emptyMap()
        streamRetry.onResolved()
        listenLogGate.clear() // G15：会话重启，日志门复位（下一段失败重新放行一条）
        uploadLogGate.clear() // 历史列表上传通道的日志门同复位
        playHistoryUploaderForTest?.reset() // 会话重启：上传判定器的段/积压/退避全部清零
        Diag.info(TAG, "切歌监听已停止")
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 当前曲目是否已接近队列末尾，是则触发续拉回调。
     *
     * 只在「本首已处理过」之后调用一次；用 [EXTEND_COOLDOWN_MS] 防抖，
     * 避免每 700ms 轮询都触发一遍。
     */
    private fun maybeRequestMore(currentId: String) {
        val cb = onNeedMore ?: return
        val list = queueList
        if (list.isEmpty()) return

        val index = list.indexOfFirst { trackIdOf(it) == currentId }
        if (index < 0) return

        // 剩余可播曲目数（含当前）≤ 2 时补货
        val remaining = list.size - index
        if (remaining > 2) return

        val now = System.currentTimeMillis()
        if (now - lastExtendAt < EXTEND_COOLDOWN_MS) return
        lastExtendAt = now

        Diag.info(TAG, "队列剩余 $remaining 首，触发续拉")
        runCatching { cb() }.onFailure {
            Diag.warn(TAG, "续拉回调异常：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun pollOnce() {
        val currentId = readCurrentTrackId() ?: return
        if (!currentId.startsWith(ID_PREFIX)) {
            // ⑥本地文件残留修复：播非酷歌曲目（本地文件）时，没有任何路径会调
            // AmllExternalPlayback.clear()，而 getSnapshot 的 updatedAtNanos 此前每次
            // 读取现取 → 15s 过期判定永不触发 → AMLL 外部模式卡死在上一首酷狗歌。
            // 现在检测到非 kugou 曲目就清掉外部源（若 active），让 AMLL 退回原生。
            runCatching {
                if (AmllExternalPlayback.currentUri() != null) {
                    AmllExternalPlayback.clear()
                    Diag.info(TAG, "当前曲目非酷狗来源（$currentId），已清外部播放源")
                }
            }
            BufferIndicator.clear()
            return
        }
        // ④进度采样：每个轮询周期取一次真实进度喂给 AMLL 外部源。
        // 反射目标 PlaybackMonitor.getLyricsTime(): StateFlow<Long> 与
        // PlaybackController.getPlaybackSpeed(): float（javap 证实均未混淆）；
        // 定位缓存 + 失败降级占位（R18-R22），读不到就不更新样本（快照保持旧值）。
        runCatching { sampleProgress() }

        val nowMs = System.currentTimeMillis()

        // 缓冲条（见 BufferDetector）：每轮问一次「卡没卡住」。距切歌的时间以本曲上次绑定
        // 时刻为准；播放位置取本轮 sampleProgress 采到的值。
        BufferIndicator.poll(
            trackId = currentId,
            sinceSwitchMs = nowMs - (lastBoundAt[currentId] ?: nowMs),
            isPlaying = runCatching { com.xuncorp.spw.workshop.api.WorkshopApi.playback.isPlaying() }.getOrNull(),
            positionMs = sampledPositionMs,
        )

        // ------------------------------------------------------ BUG-05 重试判定
        // 补流失败后同一曲目仍是「当前曲目」，会被下面的 currentId == previous
        // 早退拦下 → 永远静音。次数用尽先放弃并清理；冷却已过且未到上限则
        // 放行本次轮询去重试（不受 30s 重复绑定冷却限制——那个冷却正是
        // 静音的成因之一）。
        if (streamRetry.exhausted(currentId, nowMs)) {
            Diag.warn(TAG, "补流重试用尽，放弃「${queueMap[currentId]?.title ?: currentId}」（可手动切歌）")
            streamRetry.onResolved()
        }
        val retrying = streamRetry.dueRetry(currentId, nowMs)
        if (retrying) {
            streamRetry.markAttempted()
            Diag.info(TAG, "补流失败重试（第 ${streamRetry.attemptCount(currentId)} 次）「${queueMap[currentId]?.title ?: currentId}」")
        }

        val previous = lastHandled.get()
        val song = queueMap[currentId] ?: run {
            // **不要**在这里标记 lastHandled（N10）：
            // 早期把 lastHandled.set(currentId) 放在本检查之前，未知曲目被记为
            // 「已处理」，之后 currentId == previous 永远早退 → 整首静音，
            // 只能等下一首才能恢复。现在不标记，下一次轮询还会再试。
            Diag.warn(TAG, "切到未知曲目 $currentId（不在已登记队列里，稍后重试）")
            return
        }
        // G6（A-1）：元信息补登提到「同一曲目」早退**之前**，且每轮幂等覆盖。
        // 点歌首播那首的时序是 playQueue.markCurrent → （700ms 内）本轮询：
        // 旧代码直接 return，putMeta 永远不跑 → feedBridge 推的是全空 Snapshot
        //（G6MetaGapTest 的根因）。幂等覆盖无副作用；已经切走（currentId!=当前）
        // 的旧数据会被下一次真正切歌覆盖。
        runCatching {
            LyricsRegistry.putMeta(
                trackId = currentId,
                title = song.title,
                artist = song.singer,
                album = song.albumName.orEmpty(),
                // B-1：引擎真实时长（Pisces 采样）优先于接口元数据；0 = 尚未采到，回退接口值
                durationMs = (engineDurationMs.takeIf { it > 0 } ?: song.durationSec.toLong() * 1000L),
                coverUrl = song.coverUrl(500),
            )
        }
        // G19 附带修复（2026-11-29 12:03「花曇り」案例，R15）：markCurrent 提到同曲
        // 早退之前。updateQueue 会把建队首曲预标记为「已处理」，同曲轮询在下面
        // 直接早退；markCurrent 原本只在完整绑定链里执行 → 首曲 LyricsRegistry.current
        // 恒为 null（AMLL 每 500ms 一条「当前=无」永不提交）。旧实现靠 30s 窗口
        // 过期假阳性重绑兜底，窗口废除后必须把这条幂等登记提前——markCurrent 仅
        // 更新「当前曲目」指针，无取流/写盘/重绑副作用。
        runCatching { LyricsRegistry.markCurrent(currentId) }
        // G19（真机 2026-11-29 02:29「小星球RE」案例，R15）：30s 重绑冷却原本只看
        // 「该曲目上次绑定时间」，把「切走又切回」误判成同曲抖振拦截——回跳
        // 曲目不执行 putMeta/markCurrent，AMLL 歌词选择滞留上一首（日志每
        // 500ms 一条「暂不提交：选择=旧 当前=新」），播放中但整首无歌词。
        // 语义收窄为 RebindPolicy：冷却只拦「同一首的持续播放重复检测」；
        // 曲目与上次处理的不同（快速连切、30s 内回跳）一律完整走绑定链；
        // 补流重试不受限。
        if (!retrying && RebindPolicy.shouldSkip(currentId, previous, lastBoundAt[currentId] ?: 0L, nowMs, retrying)) {
            // 「光年之外」案例：同曲早退本会每 700ms 打一条 INFO（每分钟 ~85 条刷屏）。
            // 每曲只记首次，后续静默；完整重绑后重置，保证再早退仍有一次性记录。
            if (skipLoggedFor != currentId) {
                skipLoggedFor = currentId
                Diag.info(TAG, "同曲重复检测，跳过绑定「${song.title}」（后续轮询静默早退）")
            }
            return
        }


        lastHandled.set(currentId)
        skipLoggedFor = null

        // ---------------------------------------------------------- 续拉判定
        // 接近队列末尾就通知调用方去拉下一批（歌单下一页 / FM 下一批）。
        // 放在「未知曲目」检查之后、「补流」之前：即便本首补流失败，
        // 续拉也该发生，否则队列永远停在末尾。
        maybeRequestMore(currentId)

        // （旧 30s 无差别冷却已由上方 RebindPolicy 取代——它会把回跳误拦，见 G19 注释）
        lastBoundAt[currentId] = nowMs

        // 记录当前曲目：markCurrent 已提前到同曲早退之前（本轮上方），此处不再重复。

        Diag.info(TAG, "检测到切歌：「${song.title}」")

        // 4d：切歌那一刻这一项在宿主队列里的地址，立刻读出来定格（见 SwitchPathSnapshot）。
        // 必须在补元数据 / 下载**之前**取：那之后的任何时刻，后台补齐线程都可能把这首的
        // 有效地址登记进去，再读就不再是「切歌时」的状态了。读不到（null）就退回旧做法。
        val switchSnapshot = runCatching { readIdentityFromQueueState() }
            .getOrNull()
            ?.let { (id, p) -> SwitchPathSnapshot(id, p) }

        // G15：切歌重置位置基准——上一首的位置对新歌无意义，留着会把
        // 「旧曲末尾→新曲开头」算成负增量（截 0，无害）或拖动跨曲灌时长。
        lastSeenPositionMs = -1L
        // 小修②（二轮审查）：B-1 的引擎时长同样属于上一首，不重置的话
        // 新歌前 1-2 个周期 AMLL 会短暂错标上一首的总时长。
        // 跨周期采样基准一并丢弃（上一首的样本对新歌无意义）。
        engineDurationMs = 0L
        piscesPrevSample = null

        // G10：切歌触发预载（非阻塞，单线程执行器串行；开关关时零动作）。
        // 放在歌词抢跑之后：歌词是宿主必问的（优先），预载是尽力而为。
        runCatching { PreloadScheduler.trigger(currentId) }.onFailure {
            Diag.warn(TAG, "预载触发异常：${it.javaClass.simpleName}: ${it.message}")
        }

        // 切歌瞬间就把歌词准备好：宿主随后来问 updateLyrics 时就能命中，
        // 不必等音频下载完（下载要几百毫秒到数秒，宿主早就问过了）。
        // 已经有就跳过，避免重复请求接口。
        ensureLyricsReady(song, currentId)

        // 快速路径：队列补齐时已经下载好本地文件，直接用它，不再取流。
        // 这能显著减少切歌延迟（尤其对需要收藏页解锁的受限曲目，
        // 每次取流要 2 个网络往返）。
        val cached = AudioCache.localFileOrNull(song)
        if (cached != null) {
            Diag.info(TAG, "命中本地缓存，跳过取流「${song.title}」")
            streamRetry.onResolved()
            // 补齐元数据：缓存命中只能说明**音频**在，封面/歌词可能仍然缺失。
            // 早期版本（修好 hash 回退之前）缓存的歌就没有 .lrc，而这里直接
            // return 会让它们永远补不上 —— 表现为「这些歌一直没歌词」。
            backfillMetadata(song, cached)
            PlaybackBridge.rebindCurrent(song, FAKE_STREAM_FOR_LOCAL, cached, switchSnapshot)
            return
        }

        // 慢路径：没有本地文件，取流 + 下载
        val stream = KugouApi.streamUrl(song) ?: run {
            val err = KugouApi.lastError ?: "未知原因"
            when (StreamRetryPolicy.classify(err)) {
                // G-4/G11（真机「5:20AM」案）：真版权/会员/缺标识是**确定性**失败——
                // 重试同样的搜索只会同样失败（真机日志：3 次重试 3 次同路）。登记后
                // 立刻置满次数：下一轮轮询 exhausted 成立，走统一「放弃」日志。
                StreamRetryPolicy.RetryClass.DETERMINISTIC -> {
                    Diag.warn(TAG, "切歌补流失败（无版权或无可播流，不再重试）：$err「${song.title}」")
                    streamRetry.onFailure(currentId, System.currentTimeMillis())
                    repeat(StreamRetryPolicy.MAX_RETRIES) { streamRetry.markAttempted() }
                }
                // 审查 ②：status=3 且 fail_process 为空高度疑似**频控**（KugouApi
                // probePlayability 注释自证连续取流全返 status=3）。频控是瞬态，
                // 重试冷却后可恢复——保持普通重试路径，绝不判死。
                StreamRetryPolicy.RetryClass.TRANSIENT -> {
                    Diag.warn(TAG, "切歌补流失败（可重试）：$err")
                    streamRetry.onFailure(currentId, System.currentTimeMillis())
                }
            }
            return
        }
        streamRetry.onResolved()
        // 先取歌词，再让 AudioCache 一并补齐（音频 + 封面 + 逐字歌词）
        val lrc = runCatching {
            KugouApi.lyricByHash(KugouApi.lyricKeyFor(song.hash, song.albumAudioId), song.title, song.singer)
        }.getOrNull()
        // 慢路径要等下载：这段时间监听线程被占着、没有轮询，所以由缓冲条自己计时、自己
        // 把「等待 / 下载百分比」推给界面，下完（不论成败）再交回给轮询
        BufferIndicator.begin(currentId)
        val local = AudioCache.ensureLocal(song, stream, lrc) { fraction ->
            BufferIndicator.download(currentId, fraction)
        }.also { BufferIndicator.end(currentId) }
        PlaybackBridge.rebindCurrent(song, stream, local, switchSnapshot)
    }

    /**
     * 切歌瞬间把歌词登记进 [LyricsRegistry]，供宿主扩展点即时命中。
     *
     * ## 为什么要在切歌时抢跑
     *
     * 宿主切歌后立刻调 `PlaybackExtensionPoint.updateLyrics` 问歌词。
     * 若我们等音频下载完（数百毫秒到数秒）才登记，宿主早就问过了，
     * 只能回退读 .lrc —— 而那一刻文件可能还没写，于是无歌词。
     *
     * 所以在这里**先只取歌词**（一次接口调用，不下载音频），登记完就返回。
     * 已有登记则跳过，避免重复请求。
     *
     * 失败不致命：返回 null 时宿主会回退到文件读取。
     */
    private fun ensureLyricsReady(song: Song, trackId: String) {
        if (LyricsRegistry.get(trackId) != null) return
        runCatching {
            val lrc = KugouApi.lyricByHash(
                KugouApi.lyricKeyFor(song.hash, song.albumAudioId),
                song.title,
                song.singer,
            )
            if (lrc.isNullOrBlank()) {
                Diag.info(TAG, "切歌预取歌词为空「${song.title}」")
                // 明确告知等待者：这首确实没有歌词，别再等
                LyricsRegistry.markNoLyrics(trackId)
                return@runCatching
            }
            LyricsRegistry.put(trackId, lrc)
            Diag.info(TAG, "切歌预取歌词完成「${song.title}」（${lrc.length} 字符）")
        }.onFailure {
            Diag.warn(TAG, "切歌预取歌词失败「${song.title}」：${it.javaClass.simpleName}")
        }
    }

    /**
     * 缓存命中时补齐封面 / 歌词。
     *
     * ## 为什么需要
     *
     * 「命中本地缓存」只保证**音频**在，不保证封面和歌词也在。早期版本
     * 取歌词用的是裸 `song.hash`，而榜单/专辑接口常常不给 hash —— 那批
     * 歌缓存下来时没有 .lrc，之后每次都走缓存命中路径直接 return，
     * 于是永远不会补上，表现为「这些歌一直没歌词」。
     *
     * [AudioCache.ensureMetadata] 本身是幂等的：已有 APIC / 新鲜 .lrc
     * 就跳过，所以这里可以无脑调用，代价只有一次文件头读取。
     *
     * 取歌词失败不致命（只是没歌词），异常一律吞掉。
     */
    private fun backfillMetadata(song: Song, audioFile: File) {
        try {
            // 已有 APIC 且 .lrc 新鲜 → 什么都不用做，直接跳过，避免无谓的接口请求。
            if (Id3CoverWriter.hasApicFrame(audioFile) &&
                AudioCache.hasFreshLyrics(audioFile)
            ) {
                return
            }
            val lrc = runCatching {
                KugouApi.lyricByHash(KugouApi.lyricKeyFor(song.hash, song.albumAudioId), song.title, song.singer)
            }.getOrNull()
            AudioCache.ensureMetadata(song, audioFile, lrc)
        } catch (t: Throwable) {
            Diag.warn(TAG, "补齐元数据失败（不影响播放）：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * 命中本地缓存时用的占位 [StreamInfo]。
     *
     * 此时不需要真实流地址（path 已指向本地文件），但
     * [PlaybackBridge.rebindCurrent] 的签名要求一个非空 StreamInfo。
     */
    private val FAKE_STREAM_FOR_LOCAL = StreamInfo(
        url = "",
        backupUrls = emptyList(),
        bitRate = 0,
        fileSize = 0,
        extName = "mp3",
        durationSec = 0,
    )

    /**
     * 读当前播放曲目的 id。
     *
     * ## 两条路径
     *
     * 1. **首选**：`PlaybackController.getPlaybackQueueState()` 返回的
     *    `StateFlow<PlaybackQueueState>`，从中取当前索引对应的曲目 id。
     *    这是宿主内部真正维护的队列状态。
     * 2. **兜底**：官方 `WorkshopApi.playback().getCurrentMediaItem()`。
     *    实测它在很多时刻返回 null（宿主内部有缓存/生命周期问题），
     *    所以只作为补充。
     *
     * ## 为什么直接反射读 StateFlow 而不 collect
     *
     * 插件没有 kotlinx-coroutines 编译期依赖。但 `StateFlow.getValue()`
     * 是一个普通 getter，反射直接读当前值即可，不需要 collect。
     */
    private fun readCurrentTrackId(): String? {
        readFromQueueState()?.let { return it }
        return readFromWorkshopApi()
    }

    // ------------------------------------------------- R21：轮询热路径反射缓存
    //
    // readFromQueueState 每 700ms 轮询一次，原来每轮都全量重跑
    // Class.forName + getDeclaredField("INSTANCE") + getMethod +
    // declaredFields 遍历。下面参照 PlaybackBridge.ensureController 的
    // @Volatile 字段模式缓存解析结果：
    // 只缓存「怎么拿」（类 / 字段 / 方法句柄），**不缓存拿到的值** ——
    // StateFlow 当前值与队列状态每轮仍然真实读取。

    /** PlaybackController 单例与 `getPlaybackQueueState` 的解析缓存（R21），实例判等失效。 */
    private val queueControllerCache = SingletonMethodCache(
        className = "com.xuncorp.voxzen.service.PlaybackController",
        instanceFieldName = "INSTANCE",
        methodName = "getPlaybackQueueState",
        loader = javaClass.classLoader,
    )

    /** StateFlow.getValue 句柄，按 StateFlow 实现类缓存（实例每轮都是新对象，类不变）。 */
    @Volatile
    private var flowValueClass: Class<*>? = null

    @Volatile
    private var flowValueMethod: java.lang.reflect.Method? = null

    /** 队列状态实例的非静态字段表，按状态类缓存（PlaybackQueueState 类进程内稳定）。 */
    @Volatile
    private var stateFieldsClass: Class<*>? = null

    @Volatile
    private var stateFields: List<java.lang.reflect.Field>? = null

    /**
     * StateFlow 的 `getValue()` 句柄（R21）：按 StateFlow 实现类缓存。
     *
     * 未命中（首次或实现类更换）才 getMethod；失败直接抛给调用方的
     * try-catch 降级，**不缓存失败**（R22）。句柄只是「怎么读」，
     * 当前值每轮实时 invoke。
     */
    internal fun stateFlowValueMethod(flow: Any): java.lang.reflect.Method {
        val cls = flow.javaClass
        val cached = flowValueMethod
        if (cached != null && flowValueClass === cls) return cached
        val found = cls.getMethod("getValue")
        found.isAccessible = true
        flowValueClass = cls
        flowValueMethod = found
        return found
    }

    /**
     * 队列状态实例的非静态字段表（R21）：按状态类缓存。
     *
     * 原来每轮轮询都 `declaredFields` 全量遍历；字段表挂在类上，实例换了
     * 也不变（字段值每轮实时读，见单测）。未命中才解析；失败抛给外层
     * try-catch 降级（R22，不缓存失败）。
     */
    internal fun queueStateFields(state: Any): List<java.lang.reflect.Field> {
        val cls = state.javaClass
        val cached = stateFields
        if (cached != null && stateFieldsClass === cls) return cached
        val found = cls.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
        stateFieldsClass = cls
        stateFields = found
        return found
    }

    /** 路径 1：从 PlaybackController 的队列状态里取当前曲目。 */
    private fun readFromQueueState(): String? = readIdentityFromQueueState()?.first

    /** 队列状态的一次读取：完整队列，以及读下标要用的状态对象与字段表。 */
    private class QueueStateRead(val list: List<*>?, val state: Any, val fields: List<java.lang.reflect.Field>) {
        /**
         * 当前下标：状态里落在队列范围内的那个 int；没有返回 -1。
         * PlaybackQueueState 有 6 个字段（两个 List、两个 int、一个 Mode、一个 boolean），
         * 字段名被混淆，只能按类型与取值认。
         */
        fun currentIndex(): Int {
            val l = list ?: return -1
            for (f in fields) {
                f.isAccessible = true
                val v = runCatching { f.get(state) }.getOrNull()
                if (v is Int && v >= 0 && v < l.size) return v
            }
            return -1
        }
    }

    /**
     * 读宿主的队列状态。状态流还没有值返回 null；反射失败抛给调用方。
     *
     * 「完整队列」取元素最多的那个非空 List：状态里有两个 List，字段名被混淆。
     */
    private fun readQueueState(): QueueStateRead? {
        // R21：控制器实例与 getter 走缓存（实例判等失效），不再每轮全量重跑反射。
        val (ctrl, stateFlowMethod) = queueControllerCache.resolve()
        // 与原实现一致：getPlaybackQueueState 返回 null 时在解引用处 NPE，
        // 由外层 catch 降级（R22，不静默吞掉）。
        val stateFlow = stateFlowMethod.invoke(ctrl)!!

        // StateFlow.getValue() —— 反射读当前值，无需 collect。
        // 注意：实现类是 kotlinx.coroutines.flow.ReadonlyStateFlow（包内可见），
        // 直接 invoke 会抛 IllegalAccessException，必须 setAccessible(true)。
        val valueMethod = stateFlowValueMethod(stateFlow)
        val state = valueMethod.invoke(stateFlow) ?: return null

        // 字段表按状态类缓存（R21）；字段值每轮实时读取。
        val fields = queueStateFields(state)
        var currentList: List<*>? = null
        for (f in fields) {
            f.isAccessible = true
            val v = runCatching { f.get(state) }.getOrNull()
            if (v is List<*> && v.isNotEmpty()) {
                // 取元素最多的那个 List 作为「完整队列」
                if (currentList == null || v.size > (currentList?.size ?: 0)) {
                    currentList = v
                }
            }
        }
        return QueueStateRead(currentList, state, fields)
    }

    /**
     * 路径 1 的完整形态：一次取回当前曲目的 (id, path)。
     *
     * [readFromQueueState] 只是它的 id 投影；AMLL 桥需要 path 时用本函数。
     * path 可能是空串（非当前曲目是空占位），照实返回。
     */
    internal fun readIdentityFromQueueState(): Pair<String, String>? = try {
        val read = readQueueState() ?: return null
        val list = read.list ?: return null
        val currentIndex = read.currentIndex()
        if (currentIndex < 0) return null

        val entry = list.getOrNull(currentIndex) ?: return null
        val identity = extractItemIdentity(entry)
        val id = identity?.first
        if (!reportedQueueShape) {
            reportedQueueShape = true
            Diag.info(
                TAG,
                "队列状态：listSize=${list.size} index=$currentIndex " +
                    "entry=${entry.javaClass.name.substringAfterLast('.')} id=$id",
            )
        }
        identity
    } catch (t: Throwable) {
        val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        if (!reportedQueueFailure) {
            reportedQueueFailure = true
            Diag.warn(TAG, "读队列状态失败：${cause.javaClass.simpleName}: ${cause.message}")
        }
        null
    }

    /**
     * 宿主当前播放队列里每一项的**本地**路径（绝对路径、小写、反斜杠，与
     * CacheMigration 比较保护名单的口径一致）。
     *
     * 旧缓存后台改名靠它知道哪些文件正被队列引用、不能动：宿主重启后恢复的
     * 上次队列里记着旧的哈希文件名，改了名那些队列项就指向不存在的文件。
     *
     * 没有队列返回空集；**读不到**（反射失败）返回 null —— 调用方按「不知道」
     * 处理，那一轮不改名。
     */
    internal fun hostQueueLocalPaths(): Set<String>? = try {
        val list = readQueueState()?.list ?: return emptySet()
        list.asSequence()
            .filterNotNull()
            .mapNotNull { entry -> extractItemIdentity(entry)?.second }
            .filter { it.isNotBlank() && !it.startsWith("http", ignoreCase = true) }
            .map { normalizeCachePath(File(it)) }
            .toSet()
    } catch (_: Throwable) {
        null
    }

    /**
     * 从队列条目里挖出 `PiscesMediaItem` 再取 id。
     *
     * 队列条目结构（实测 `com.xuncorp.spc.core.queue.Ϳ`）：
     * ```
     * class Ϳ<E>(val int, val E)   // E 就是 PiscesMediaItem
     * ```
     * 即「(位置索引, 曲目)」二元组。泛型擦除后 `E` 编译成 `Object`，
     * 所以按**字段类型**找对象，不能按名字（名字被混淆成 `?`）。
     *
     * `PiscesMediaItem` 的 getter 名字同样被混淆，但它的 `toString`
     * 模板是固定的 `PiscesMediaItem(id='...', title='...', ...)` ——
     * 这是最稳的取 id 方式（我们从常量池里确认过这个模板）。
     */
    private fun extractItemId(entry: Any, depth: Int = 0): String? =
        extractItemIdentity(entry, depth)?.first

    /**
     * 从队列条目里挖出 `PiscesMediaItem`，一次取回 (id, path)。
     *
     * 结构与 [extractItemId] 一致（后者现在只是本函数的薄封装），区别是
     * **顺带把 path 也抠出来** —— AMLL 桥要 TrackIdentity(id, path)，而 path
     * 必须与宿主 `MediaItem.path` 逐字符一致（见 [currentIdentity]）。
     *
     * 队列里非当前曲目的 path 是空占位（PlaybackBridge 的 QueueIndexPolicy），
     * 此时照实返回空串，由调用方决定怎么用。
     */
    private fun extractItemIdentity(entry: Any, depth: Int = 0): Pair<String, String>? {
        if (depth > 3) return null

        // 1) 本身是 PiscesMediaItem：从 toString 里抠 id 与 path
        runCatching {
            val s = entry.toString()
            if (s.startsWith("PiscesMediaItem(id='")) {
                val id = fieldOf(s, "id")
                if (!id.isNullOrBlank()) return id to (fieldOf(s, "path") ?: "")
            }
        }

        // 2) 否则遍历字段找内层对象（跳过基本类型与 String）
        for (f in entry.javaClass.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
            f.isAccessible = true
            val v = runCatching { f.get(entry) }.getOrNull() ?: continue
            if (v is String || v is Number || v is Boolean) continue
            extractItemIdentity(v, depth + 1)?.let { return it }
        }
        return null
    }

    /**
     * 从 `PiscesMediaItem(id='...', title='...', path='...')` 里抠某个字段值。
     *
     * 只按模板里固定出现的 `名字='` 前缀定位，取到下一个单引号为止；
     * 字段缺失或格式不符一律返回 null（不抛、不猜）。
     */
    private fun fieldOf(text: String, name: String): String? {
        val marker = name + "='"
        val start = text.indexOf(marker)
        if (start < 0) return null
        val from = start + marker.length
        val end = text.indexOf('\'', from)
        if (end < from) return null
        return text.substring(from, end)
    }

    /** 路径 2：官方 API（常返回 null，仅作兜底）。 */
    private fun readFromWorkshopApi(): String? = try {
        val api = Class.forName("com.xuncorp.spw.workshop.api.WorkshopApi", true, javaClass.classLoader)
        val playback = api.getMethod("playback").apply { isAccessible = true }.invoke(null) ?: return null
        val item = playback.javaClass.getMethod("getCurrentMediaItem").apply { isAccessible = true }.invoke(playback) ?: return null
        item.javaClass.getMethod("getId").apply { isAccessible = true }.invoke(item) as? String
    } catch (t: Throwable) {
        // 曾经失败静默返回 null：路径 1（队列状态）与路径 2 同时坏时，曲目监听
        // 整个失效却一条日志都没有，排查只能靠猜。记一次原因（只报一次防刷屏），
        // 与 readFromQueueState 的失败日志同一风格。
        val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        if (!reportedWorkshopApiFailure) {
            reportedWorkshopApiFailure = true
            Diag.warn(TAG, "读官方 API 兜底失败：${cause.javaClass.simpleName}: ${cause.message}")
        }
        null
    }

    // 只报一次，避免每 700ms 刷屏
    @Volatile private var reportedQueueFailure = false
    @Volatile private var reportedQueueShape = false
    @Volatile private var reportedWorkshopApiFailure = false
    @Volatile private var reportedAudioPathFailure = false

    private fun trackIdOf(song: Song): String =
        "$ID_PREFIX${song.hash.ifBlank { song.albumAudioId }}"

    // ----------------------------------------------------------------
    // ④进度采样：PlaybackMonitor.getLyricsTime() / PlaybackController.getPlaybackSpeed()
    //
    // 两个反射目标均经 javap 证实 public 未混淆：
    //   PlaybackMonitor.INSTANCE.getLyricsTime(): StateFlow<Long>
    //   PlaybackController.INSTANCE.getPlaybackSpeed(): float
    // 定位结果缓存（R21，复用 SingletonMethodCache 判等失效模式），失败记一次性
    // 中文日志并降级为「不采样」（快照保持占位值，R22），绝不让轮询线程崩溃。
    @Volatile
    private var lyricsTimeCache: SingletonMethodCache? = null

    @Volatile
    private var speedCache: SingletonMethodCache? = null

    @Volatile
    private var progressLookupFailed = false

    /** 采一次进度喂给 AMLL 外部源；任何失败静默降级（不采样=快照保持旧值）。 */
    private fun sampleProgress() {
        if (progressLookupFailed) {
            // S4（审查）：反射彻底失败后不再采样，lastProgressAtNanos 恒 0 →
            // updatedAtNanos 回落「读取现取」→ AMLL 15s 过期判定失效 → 外部模式
            // 永久挂着一条无进度的曲目。此时主动清外部源（与⑥本地残留同一兜底），
            // 让 AMLL 退回原生界面，而不是展示一条永远不动的假进度。
            runCatching {
                if (AmllExternalPlayback.currentUri() != null) {
                    AmllExternalPlayback.clear()
                    Diag.info(TAG, "进度采样不可用，已清外部播放源（AMLL 退回原生）")
                }
            }
            return
        }
        val speed = readPlaybackSpeed() ?: 1f
        // B-2（agent-23 配方）：优先 PiscesMediaMonitor.getProgress()——引擎层
        // 连续位置（非歌词行时间轴），且 position/duration 一体；duration 顺带
        // 回填 Snapshot（B-1：宿主真实时长优先于接口元数据）。
        val pisces = readPiscesProgress()
        if (pisces != null) {
            sampledPositionMs = pisces.positionMs
            AmllExternalPlayback.reportProgress(pisces.positionMs, speed)
            // duration 回填：记下引擎真实时长，markCurrent 的 putMeta（每轮幂等）
            // 会用它覆盖 LyricsRegistry metaById 的 durationMs → 下次 publishExternal
            // 推出正确时长（B-1：宿主真实时长优先于接口元数据）。
            if (pisces.durationMs > 0) engineDurationMs = pisces.durationMs
            feedListenReporter(pisces.positionMs)
        } else {
            // 降级：歌词行时间轴（现状，S5 迟滞兜底）
            val positionMs = readLyricsTime() ?: return
            sampledPositionMs = positionMs
            AmllExternalPlayback.reportProgress(positionMs, speed)
            feedListenReporter(positionMs)
        }
    }

    /** 本轮采样到的播放位置（毫秒）；给缓冲条判定用（BufferIndicator），采不到为 null。 */
    @Volatile
    private var sampledPositionMs: Long? = null

    /** 上次采样到的播放位置（毫秒），用于推导「本周期真实播放增量」。 */
    @Volatile
    private var lastSeenPositionMs: Long = -1L

    /**
     * G15 播放历史上报心跳：每个采样周期把「当前位置」交给两条独立通道。
     *
     * 播放判定不依赖宿主 isPlaying（agent-23 确认 PiscesMediaMonitor 有
     * StateFlow&lt;Boolean&gt;，但歌词轴降级路径没有等价物）——统一用位置推进：
     * 暂停时位置不动 → 增量 0 → 不累计，天然满足「播放时长按采样、暂停不累计」；
     * 拖动进度条向后跳为负增量截 0，向前跳按 2 个采样周期封顶（防拖动灌时长）。
     *
     * 两条通道（2026-12-06 根因更正后明确，见 PlayHistoryUploader 头注释）：
     * - CSCC end（/user/listen/report，ListenReporter）：真实播放时长记账，不进历史页；
     * - 历史列表上传（/playhistory/upload，PlayHistoryUploader）：**播放历史页的写入口**。
     *
     * 网络（R17：签名与请求全在 sidecar，Kotlin 只拼 query）连同判定一起放进
     * [reportDispatch] 的专用单线程——真机 12:35 实锤轮询线程被上报超时卡 10~20s
     * （G15 遗留①），轮询线程现在只做纯内存的增量计算。
     */
    private fun feedListenReporter(positionMs: Long) {
        val rep = listenReporter ?: return
        val uploader = playHistoryUploader ?: return
        val id = readCurrentTrackId() ?: return
        val last = lastSeenPositionMs
        lastSeenPositionMs = positionMs
        // 首个采样没有基准，只记位置不计时长
        if (last < 0) return
        val delta = (positionMs - last).coerceIn(0L, POLL_MS * 2)
        if (delta <= 0L) return // 暂停/原地，不喂（也省掉循环里的空转）
        val song = queueMap[id]
        // 必须②（二轮审查）：id 必须取 Song 层真字段——trackId 在 hash 缺失时回退
        // album_audio_id（buildTrackId 语义），后者纯数字但不是 mixsongid。
        // 两条通道的 id 偏好不同（2026-12-06 根因更正后明确）：
        // - CSCC：mixSongId 优先、缺失退 albumAudioId（装机现状，现有阈值逻辑不动）；
        // - 历史列表：albumAudioId 优先（MD3 实证——它传 albumAudioId 上传的歌就
        //   出现在我们历史页里），缺失退 mixSongId。
        val mix = song?.mixSongId.orEmpty().ifBlank { song?.albumAudioId.orEmpty() }
        val mx = song?.albumAudioId.orEmpty().ifBlank { song?.mixSongId.orEmpty() }
        reportDispatch {
            // ---- CSCC（真实播放时长记账）----
            runCatching {
                if (mix.isNotBlank() && mix.all { it.isDigit() }) {
                    if (rep.onSample(id, mix, playing = true, deltaMs = delta)) {
                        listenLogGate.onConfirmed()
                        Diag.info(TAG, "播放历史上报完成：$id（阈值 ${cn.spw.kugou.lite.sidecar.Settings.listenReportThresholdSec}s）")
                    } else if (rep.inBackoff() && listenLogGate.onUnconfirmed()) {
                        // 2026-12-06 误导日志修复：只有「真实尝试且失败」（inBackoff）才打。
                        // 旧条件 !reportedOnce(id) 在时长还没攒够时也为真 → 每曲必打一条。
                        Diag.info(TAG, "播放历史上报未确认成功（保留累计值，指数退避 2s/4s/8s/15s 后重试）：$id")
                    }
                } else if (rep.skip(id)) {
                    // 查不到 Song / 两个 id 都无效 → 永久跳过（skip 锁一次性，只 INFO 一条），
                    // 与瞬态网络失败（保留重试）严格区分。
                    listenLogGate.onConfirmed() // 永久跳过 = 终态，退出重试日志态
                    Diag.info(TAG, "播放历史上报跳过（无有效 mixsongid，本会话不再尝试）：$id")
                }
            }.onFailure {
                Diag.warn(TAG, "播放历史上报失败（下轮重试）：${it.javaClass.simpleName}: ${it.message}")
            }
            // ---- 历史列表（真正写播放历史页的通道）----
            runCatching {
                if (mx.isNotBlank() && mx.all { it.isDigit() }) {
                    // 注：本工程 Song.albumAudioId 的解析候选含 mixsongid（KugouApi.parseSong），
                    // 接口没有 album_audio_id 时它等于 mixsongid。真机 14:19 实测该值上传后
                    // 服务端返回 songs[].code=1 且历史页出现该歌 —— 用哪个 id 都可以，不必区分。
                    when (uploader.onSample(id, mx, playing = true, deltaMs = delta)) {
                        PlayHistoryUploader.Result.UPLOADED -> {
                            uploadLogGate.onConfirmed()
                            Diag.info(TAG, "播放历史上传完成：$id（阈值 15s）")
                        }
                        PlayHistoryUploader.Result.DROPPED ->
                            Diag.warn(TAG, "播放历史上传积压溢出，最旧一段已放弃：$id")
                        PlayHistoryUploader.Result.IDLE ->
                            if (uploader.inBackoff() && uploadLogGate.onUnconfirmed()) {
                                // 与 CSCC 同纪律：只在真实失败后放行一条，不刷屏
                                Diag.info(TAG, "播放历史上传未确认成功（保留累计值，退避重试）：$id")
                            }
                    }
                }
                // mx 无效：历史通道静默跳过——同一原因 CSCC 路径已打过一条 skip 日志
            }.onFailure {
                Diag.warn(TAG, "播放历史上传失败（下轮重试）：${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }


    /** G15：上报判定器（进程级一次性；测试可整体替换或置 null 关闭）。 */
    @Volatile
    var listenReporterForTest: ListenReporter? =
        ListenReporter(
            thresholdSec = cn.spw.kugou.lite.sidecar.Settings.listenReportThresholdSec,
            reportFn = { mixsongid, playedMs ->
                cn.spw.kugou.lite.sidecar.KugouApi.reportListenEnd(mixsongid, playedMs)
            },
            startFn = { mixsongid ->
                cn.spw.kugou.lite.sidecar.KugouApi.reportListenStart(mixsongid).also { ok ->
                    // 每曲一条：真机上据此区分「发了并成功」与「没发」
                    Diag.info(TAG, "播放历史上报 start：$mixsongid → ${if (ok) "成功" else "未确认"}")
                }
            },
        )

    /**
     * 历史列表上传判定器（2026-12-06 新增，/playhistory/upload——播放历史页的写入口）。
     * 与 CSCC 判定器共用同一个开关（[cn.spw.kugou.lite.sidecar.Settings.listenReportEnabled]，
     * 设置页的「播放历史上报」），阈值固定 15s（MD3 同款，不跟 listenReportThresholdSec）。
     */
    @Volatile
    var playHistoryUploaderForTest: PlayHistoryUploader? = buildPlayHistoryUploader()

    private val listenReporter: ListenReporter? get() = listenReporterForTest
    private val playHistoryUploader: PlayHistoryUploader? get() = playHistoryUploaderForTest

    private fun buildPlayHistoryUploader(): PlayHistoryUploader =
        PlayHistoryUploader(
            uploadFn = { mxid, otSec, _ ->
                // playedMs 不上传：rust extras.rs 的契约只有 mxid/time（pc 缺省 1，
                // 上游保持 max(服务器, pc) 不会回退），时长记账是 CSCC end 的事
                cn.spw.kugou.lite.sidecar.KugouApi.uploadPlayHistory(mxid, otSec)
            },
        )

    /** G15 设置变更后重建判定器（读最新 Settings；开关关 → null = 完全不采样上报）。 */
    fun resetListenReporterForTest() {
        val enabled = cn.spw.kugou.lite.sidecar.Settings.listenReportEnabled
        listenReporterForTest =
            if (!enabled) null
            else ListenReporter(
                thresholdSec = cn.spw.kugou.lite.sidecar.Settings.listenReportThresholdSec,
                reportFn = { mixsongid, playedMs ->
                    cn.spw.kugou.lite.sidecar.KugouApi.reportListenEnd(mixsongid, playedMs)
                },
                startFn = { mixsongid ->
                    cn.spw.kugou.lite.sidecar.KugouApi.reportListenStart(mixsongid).also { ok ->
                        Diag.info(TAG, "播放历史上报 start：$mixsongid → ${if (ok) "成功" else "未确认"}")
                    }
                },
            )
        playHistoryUploaderForTest = if (!enabled) null else buildPlayHistoryUploader()
    }

    /** PiscesMediaMonitor 缓存（R21）；Progress 的 value 取法复用 stateFlowValueMethod。 */
    private var piscesMonitorCache: PiscesHandle? = null

    /** 上一周期的 Progress long 字段样本（跨周期双采样，见 readPiscesProgress 注释）。 */
    @Volatile
    private var piscesPrevSample: List<LongFieldSnapshot>? = null

    /** B-2/B-1：Pisces 引擎采到的真实时长（毫秒）；>0 时 putMeta 优先采用。 */
    @Volatile
    private var engineDurationMs: Long = 0L
    @Volatile
    private var piscesLookupFailed = false

    /**
     * PiscesMediaMonitor.getProgress().value 双采样（间隔 700ms ≈ 轮询周期）：
     * 引擎 Progress 数据类含 position/duration 两个 long 字段（agent-23 扫描证实
     * toString 模板 "Progress(position=…, duration=…)"，且无独立 volume 成员）。
     * 双采样分拣出 position（变化）与 duration（恒定），交 [PiscesProgressSorter]。
     *
     * 定位特征（R18-R20）：类 FQN 前缀 com.xuncorp.pisces. + 简单名含
     * PiscesMediaMonitor；决定性判据 = 类内存在返回 StateFlow 形态且 value 是
     * 「toString 以 Progress( 开头」对象的方法。失败一次性告警（R22）并永久
     * 回退歌词轴采样。
     */
    private fun readPiscesProgress(): PiscesProgress? {
        if (piscesLookupFailed) return null
        return try {
            val handle: PiscesHandle = piscesMonitorCache ?: findPiscesMonitor().also {
                if (it == null) {
                    piscesLookupFailed = true
                    Diag.warn(TAG, "PiscesMediaMonitor 特征探测失败（降级歌词轴采样，不再重试）")
                }
            } ?: return null
            piscesMonitorCache = handle
            val monitor = handle.instance.get(null)
            val method = handle.method
            val flow = method.invoke(monitor) ?: return null
            val valueMethod = stateFlowValueMethod(flow)
            val now = valueMethod.invoke(flow) ?: return null
            val fields = longFieldsOf(now)
            // 小修①（二轮审查）：双采样改跨周期——本周期存样本、下周期比对。
            // 旧实现 Thread.sleep(700) 睡在轮询线程里，实际周期翻倍到 ~1.4s，
            // 连带切歌检测/预载/G15 增量封顶全部延迟。上一份样本属于上一周期，
            // 间隔天然是 POLL_MS，语义与原 700ms 等价且零额外等待。
            val prev = piscesPrevSample
            piscesPrevSample = fields
            if (prev == null) return null // 首个周期只有一份样本，下周期再分拣
            return PiscesProgressSorter.sort(prev, fields)
        } catch (t: Throwable) {
            if (!piscesLookupFailed) {
                piscesLookupFailed = true
                val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                Diag.warn(TAG, "Pisces 进度采样失败（降级歌词轴，不再重试）：${cause.javaClass.simpleName}: ${cause.message}")
            }
            null
        }
    }

    /**
     * 特征探测 PiscesMediaMonitor 单例与 getProgress 方法（一次性，结果缓存 R21）。
     * 判据：类名前缀 com.xuncorp.pisces. + 简单名含 PiscesMediaMonitor（双确认），
     * 且存在无参方法返回带 Progress(position= 模板 toString 的 StateFlow。
     */
    private fun findPiscesMonitor(): PiscesHandle? = runCatching {
        val loader = javaClass.classLoader
        val candidates = buildSet {
            // 常见包路径逐一尝试（R20：前缀匹配编译后不变的特征）
            listOf(
                "com.xuncorp.pisces.PiscesMediaMonitor",
                "com.xuncorp.pisces.core.PiscesMediaMonitor",
                "com.xuncorp.pisces.service.PiscesMediaMonitor",
            ).forEach { fqn -> runCatching { loader.loadClass(fqn) }.getOrNull()?.let { add(it) } }
        }
        val cls = candidates.firstOrNull { c ->
            c.name.startsWith("com.xuncorp.pisces.") && c.simpleName.contains("PiscesMediaMonitor")
        } ?: return null
        val method = cls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 0 && runCatching {
                m.isAccessible = true
                val inst = cls.declaredFields.firstOrNull { fld ->
                    java.lang.reflect.Modifier.isStatic(fld.modifiers) && fld.type == cls
                } ?: return@runCatching false
                inst.isAccessible = true
                val flow = m.invoke(inst.get(null)) ?: return@runCatching false
                val vm = stateFlowValueMethod(flow)
                val v = vm.invoke(flow) ?: return@runCatching false
                v.toString().startsWith("Progress(")
            }.getOrDefault(false)
        } ?: return null
        // 构造固定句柄（字段+方法均一次性解析缓存，R21）：
        // SingletonMethodCache 是 final 不可继承，这里用轻量 PiscesHandle 表达同语义。
        val instField = cls.declaredFields.firstOrNull { f ->
            java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == cls
        } ?: return null
        instField.isAccessible = true
        method.isAccessible = true
        PiscesHandle(cls.name, instField, method)
    }.getOrNull()

    /** Progress 实例上的非静态 long 字段（R20：形态特征，名字不参与分拣判据）。 */
    private fun longFieldsOf(progress: Any): List<LongFieldSnapshot> = runCatching {
        progress.javaClass.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == Long::class.javaPrimitiveType }
            .map { f ->
                f.isAccessible = true
                LongFieldSnapshot(f.name, (f.get(progress) as? Long) ?: 0L)
            }
    }.getOrDefault(emptyList())

    /** PlaybackMonitor.getLyricsTime().value（毫秒）；失败返回 null（一次性告警，R22）。 */
    private fun readLyricsTime(): Long? = try {
        val cache = lyricsTimeCache ?: SingletonMethodCache(
            className = "com.xuncorp.voxzen.service.PlaybackMonitor",
            instanceFieldName = "INSTANCE",
            methodName = "getLyricsTime",
            loader = javaClass.classLoader,
        ).also { lyricsTimeCache = it }
        val (monitor, method) = cache.resolve()
        val flow = method.invoke(monitor) ?: return null
        val valueMethod = stateFlowValueMethod(flow)
        (valueMethod.invoke(flow) as? Long)?.coerceAtLeast(0)
    } catch (t: Throwable) {
        if (!progressLookupFailed) {
            progressLookupFailed = true
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            Diag.warn(TAG, "采样进度失败（降级占位，不再重试）：${cause.javaClass.simpleName}: ${cause.message}")
        }
        null
    }

    /** PlaybackController.getPlaybackSpeed()（float）；失败返回 null（按 1.0 处理，非关键路径）。 */
    private fun readPlaybackSpeed(): Float? = try {
        val cache = speedCache ?: SingletonMethodCache(
            className = "com.xuncorp.voxzen.service.PlaybackController",
            instanceFieldName = "INSTANCE",
            methodName = "getPlaybackSpeed",
            loader = javaClass.classLoader,
        ).also { speedCache = it }
        val (ctrl, method) = cache.resolve()
        (method.invoke(ctrl) as? Float)?.takeIf { it.isFinite() && it > 0 }
    } catch (t: Throwable) {
        null
    }
}

/**
 * 队列剔除日志文案（N16，抽出便于单测）。
 *
 * 早期打印的是 `已剔除 ${queueList.size} / ${remaining.size}`，但打印前
 * 已经执行了 `queueList = remaining`，两个数永远相同——日志失去信息量。
 */
internal fun dropRemovedMessage(before: Int, after: Int): String =
    "队列登记剔除 ${before - after} 首（$before → $after）"

/**
 * 「宿主单例实例 + 方法句柄」的反射缓存（R21 审计三处之三：TrackWatcher 轮询热路径）。
 *
 * ## 解决什么问题
 *
 * [TrackWatcher] 每 700ms 轮询一次队列状态，原来每轮都重跑
 * `Class.forName` + `getDeclaredField("INSTANCE")` + `getMethod`。
 * 这三个解析结果都挂在类上、进程内稳定，可以缓存 —— 参照
 * `PlaybackBridge.ensureController` 的模式（@Volatile 字段 + 判等失效）。
 *
 * ## 失效规则
 *
 * - **实例判等失效**：每次 [resolve] 都用缓存好的字段句柄读一次最新实例，
 *   与上次解析到的实例判 `===`；实例换新（宿主重建单例，理论上极少发生）
 *   就全量重解析。快路径也读实例字段 —— 缓存的是「怎么拿」，不是「拿到什么」。
 * - **失败不缓存**（R22）：解析失败直接把异常抛给调用方的 try-catch，
 *   与原实现完全相同的降级语义（调用方只报一次日志），下次轮询仍会重试。
 *
 * 抽成独立类是为了单测「解析结果缓存后实例变更仍正确」：宿主类不在单测
 * classpath 上，只能用测试桩模拟一个可变单例（见 TrackWatcherReflectCacheTest）。
 */
internal class SingletonMethodCache(
    private val className: String,
    private val instanceFieldName: String,
    private val methodName: String,
    private val loader: ClassLoader,
) {

    @Volatile
    private var cachedType: Class<*>? = null

    /** 读单例实例用的字段句柄（快路径判等与慢路径解析共用）。 */
    @Volatile
    private var instanceField: java.lang.reflect.Field? = null

    /** 上次解析到的单例实例（实例判等失效的基准）。 */
    @Volatile
    private var cachedInstance: Any? = null

    @Volatile
    private var cachedMethod: java.lang.reflect.Method? = null

    /**
     * 返回「当前单例实例 + 方法句柄」。
     *
     * 快路径：缓存齐全且单例字段仍指向同一实例；否则全量重解析。
     * 解析失败按原语义抛出，由调用方的 try-catch 降级（R22）。
     */
    fun resolve(): Pair<Any, java.lang.reflect.Method> {
        val type = cachedType
        val field = instanceField
        val method = cachedMethod
        val previous = cachedInstance
        if (type != null && field != null && method != null && previous != null) {
            // 快路径也要读一次最新实例：仍 === 上次才走缓存；
            // 读失败（字段/实例没了）落到下面的全量重解析，行为与原来一致。
            val current = runCatching { field.get(null) }.getOrNull()
            if (current === previous) return current to method
        }
        val cls = Class.forName(className, true, loader)
        val f = cls.getDeclaredField(instanceFieldName).apply { isAccessible = true }
        val current = f.get(null)
            ?: throw IllegalStateException("$className.$instanceFieldName 为 null")
        val m = cls.getMethod(methodName).apply { isAccessible = true }
        cachedType = cls
        instanceField = f
        cachedInstance = current
        cachedMethod = m
        return current to m
    }
}

/** PiscesMediaMonitor 的固定反射句柄（字段 + 方法一次性解析，R21）。 */
private class PiscesHandle(
    val className: String,
    val instance: java.lang.reflect.Field,
    val method: java.lang.reflect.Method,
)