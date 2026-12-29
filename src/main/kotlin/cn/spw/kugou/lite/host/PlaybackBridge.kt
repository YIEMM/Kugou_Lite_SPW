package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.EmbeddedCover
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.StreamInfo
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * 把酷狗歌曲推进 Salt Player 的播放队列。
 *
 * ## 逆向依据（1.19.3 实测）
 *
 * 宿主播放链路用 `com.xuncorp.pisces.PiscesMediaItem` 表示一首歌，构造器是
 * 六参数全 `String`：
 *
 * ```
 * PiscesMediaItem(String, String, String, String, String, String)
 * ```
 *
 * 六个字段名被 R8 擦掉了（javap 只看到 `?`、LDC 是空串），所以语义是
 * 从**唯一调用方** `androidx/compose/ui/U+04F2` 的字节码反推的：
 *
 * ```
 * new PiscesMediaItem(
 *     Track.getId(),          // 1 id
 *     Track.getTitle(),       // 2 标题
 *     Track.getArtist(),      // 3 歌手
 *     Track.getAlbum(),       // 4 专辑
 *     Track.getAlbumArtist(), // 5 专辑艺术家
 *     <Track → Vri → String>  // 6 音频 URI  ← 这是播放地址
 * )
 * ```
 *
 * 六个参数的顺序就是这样，不要凭直觉改 —— 第 6 位才是 URI，
 * 把 URL 放到别的槽位会导致宿主拿到 `null` 解码器，表现为「点了没反应」。
 *
 * ## 入队方式
 *
 * `PlaybackController` 有两个重载：
 * - `setPlaybackQueue(PiscesMediaItem)`              单曲（我们用这个）
 * - `setPlaybackQueue(List<PiscesMediaItem>, int)`   整列表 + 起始索引
 *
 * 目前只做单曲试听（P4 范围），整列表入队留给后续。
 *
 * ## 线程
 *
 * 反射调用 + 取流都是阻塞操作，必须在 [cn.spw.kugou.lite.sidecar.ApiExec]
 * 的后台线程执行，绝不能在组合期调用。
 */
object PlaybackBridge {

    private const val TAG = "play"

/**
 * 建队列后，后台最多给「当前曲目之后」几首预取流地址。
 *
 * 不能对整条队列逐首发请求：ApiExec 只有 3 个线程，122 首会把线程池
 * 占满，用户新的点击只能排队（表现为「点了不播放」）；连发还会触发
 * 酷狗频控。更靠后的曲目由 TrackWatcher 切歌时按需补齐。
 */
private const val QUEUE_FILL_AHEAD = 3

    private const val CONTROLLER_CLASS = "com.xuncorp.voxzen.service.PlaybackController"
    private const val MEDIA_ITEM_CLASS = "com.xuncorp.pisces.PiscesMediaItem"

    @Volatile
    private var controller: Any? = null

    @Volatile
    private var mediaItemCtor: java.lang.reflect.Constructor<*>? = null

    /** `updateMediaItems(PiscesMediaItem...)` —— 把曲目信息同步进队列。 */
    @Volatile
    private var updateMediaItemsMethod: java.lang.reflect.Method? = null

    /**
     * `setPlaybackAudioSource(String trackId, String path, long position, boolean playWhenReady)`
     * —— **切换音频源的正式入口**。
     */
    @Volatile
    private var setAudioSourceMethod: java.lang.reflect.Method? = null

    /** 兜底用：`setPlaybackQueue(List, int)`。 */
    @Volatile
    private var setQueueList: java.lang.reflect.Method? = null

    /** `pause()` —— 停旧音频，**不要**用 releaseAudioEngine()（会让下次静音）。 */
    @Volatile
    private var pauseMethod: java.lang.reflect.Method? = null

    /** `prepare()` —— 必须在 play() 之前调用。 */
    @Volatile
    private var prepareMethod: java.lang.reflect.Method? = null

    /** `play()`。 */
    @Volatile
    private var playMethod: java.lang.reflect.Method? = null

    /**
     * 每首曲目**上一次入队时**的 path（trackId → path）。
     *
     * 切歌时用它判断「宿主之前有没有机会加载这一项」：
     * 空串 = 当时是空占位，宿主加载必然失败 → 需要重建音频源。
     * 见 [TrackStartPolicy]。
     */
    private val lastQueuedPath = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 主动启动播放的冷却，避免宿主状态抖动时反复打断刚起的播放。 */
    private val startCooldown = TrackStartPolicy.Cooldown()

    /** 延迟补 play 的调度器（守护线程，不阻止 JVM 退出）。 */
    private val delayedPlayExecutor = ResettableScheduledExecutor("kugou-delayed-play")

    /** 插件停用时由 [cn.spw.kugou.lite.KugouLitePlugin.stop] 调用；下次调度会懒重建。 */
    internal fun shutdownDelayedPlayExecutorForUnload() { delayedPlayExecutor.shutdown() }

    /**
     * `refreshCurrentCover()` —— 让宿主重新从本地文件读封面。
     *
     * 只在两种情形调用（见 [requestCoverRefresh]）：重建音源之后 —— 那是托管加载，
     * 宿主不读封面；或探针发现宿主确实没有封面（[scheduleCoverEnsure]）。宿主每收到
     * 一次重读，都会向 UI 发一条新的封面内容并播一次过渡动画，所以不能每次切歌都调。
     */
    @Volatile
    private var refreshCoverMethod: java.lang.reflect.Method? = null

    /** 封面刷新的冷却，避免连续切歌时反复重解码。 */
    private val coverCooldown = CoverRefreshPolicy.Cooldown()

    /** 控制器上取宿主 `PlaybackService` 的方法（解析成功才缓存，R21）。 */
    @Volatile
    private var hostServiceGetter: java.lang.reflect.Method? = null

    /** 取不到上面的方法时，退回控制器里类型为 `PlaybackService` 的字段（解析成功才缓存）。 */
    @Volatile
    private var hostServiceField: java.lang.reflect.Field? = null

    /** `PlaybackService` 里的 `imageBitmapOwner` 字段，连同它所属的类一起缓存。 */
    @Volatile
    private var coverOwnerField: java.lang.reflect.Field? = null

    @Volatile
    private var coverOwnerFieldClass: Class<*>? = null

    /** 「读不到宿主封面状态」只警告一次，免得每轮探测刷屏。 */
    @Volatile
    private var coverStateFailureReported = false

    /**
     * 播放一首歌。
     *
     * ## 关键：宿主对「曲库外的 HTTP 曲目」经常**根本不去打开**
     *
     * 这来自 SPW_connect_Moe 网易云插件的实证注释：
     *
     * > Detects a selected HTTP item that the host never opens.
     * > **Position/Ready are not audio evidence.**
     *
     * 也就是说：
     * - 播放栏显示歌名 ✅
     * - 播控按钮出现 ✅
     * - SMTC 有曲目信息 ✅
     * - 但 `STATUS=Stopped`，宿主从未发起取流 ❌
     *
     * 这三项「看起来在播」的信号**都不能证明真的在播**。唯一可信的证据是
     * 「宿主有没有向音频地址发 HTTP 请求」。
     *
     * ## 所以走本地文件
     *
     * 网易云插件的做法是：HTTP 直链入队 → 等一段时间 → 若宿主没来拉流，
     * 就把音频**完整下载成临时文件**，用本地绝对路径重新入队。本地文件路径
     * 是宿主最成熟的播放通路，不依赖任何外部音源机制。
     *
     * 本实现直接采用后者（少一次失败的等待）：
     *
     * ```
     * 1. 下载音频到 <插件数据目录>/audio-cache/<id>.mp3
     * 2. 用本地绝对路径构造 PiscesMediaItem
     * 3. updateMediaItems → setPlaybackAudioSource → prepare → play
     * ```
     *
     * @param stream 已取到的播放信息（含 CDN 直链）
     * @param localFile 已下载到本地的音频文件；取流成功后由调用方准备
     * @return 成功返回 true；失败返回 false 并写诊断日志。
     */
    /**
     * 暂停主播放器（MV 播放期间用）。
     *
     * ## 为什么走反射方法而不是宿主公开 API
     *
     * 宿主 Workshop API 只在 1.20.0 起有 `playback().isPlaying()`，**没有** pause/play；
     * 播放控制的唯一通路是 `PlaybackController` 的混淆方法，本项目已经在
     * [ensureController] 里解析并缓存了 pause/prepare/play（R19/R21）。
     *
     * ## 语义
     *
     * - 返回 true 表示「本次确实发出了暂停」；
     * - 返回 false 表示控制器还没解析出来或调用失败 —— 调用方据此不要再假装暂停过，
     *   否则退出 MV 时会去「恢复播放」一首根本没被暂停的歌。
     *
     * 静默失败不能吞（R22）：失败写诊断日志。
     */
    fun pauseForMv(): Boolean = runCatching {
        val ctrl = ensureController() ?: run {
            Diag.warn(TAG, "MV 前暂停失败：播放控制器未就绪")
            return false
        }
        val pause = pauseMethod ?: run {
            Diag.warn(TAG, "MV 前暂停失败：找不到 pause()")
            return false
        }
        pause.invoke(ctrl)
        Diag.info(TAG, "已暂停主播放器（进入 MV）")
        true
    }.getOrElse { t ->
        val cause = (t as? InvocationTargetException)?.targetException ?: t
        Diag.warn(TAG, "MV 前暂停失败：${cause.javaClass.simpleName}: ${cause.message}")
        false
    }

    /**
     * 恢复主播放器（离开 MV 时用）。
     *
     * 只 [play]，不 prepare：MV 期间曲目没有被换掉，prepare 会从头加载，
     * 表现为「退出 MV 后歌从头开始」。
     */
    fun resumeAfterMv(): Boolean = runCatching {
        val ctrl = ensureController() ?: return false
        val play = playMethod ?: run {
            Diag.warn(TAG, "MV 后恢复失败：找不到 play()")
            return false
        }
        play.invoke(ctrl)
        Diag.info(TAG, "已恢复主播放器（离开 MV）")
        true
    }.getOrElse { t ->
        val cause = (t as? InvocationTargetException)?.targetException ?: t
        Diag.warn(TAG, "MV 后恢复失败：${cause.javaClass.simpleName}: ${cause.message}")
        false
    }

    /** 主播放器当前是否在播放；查不到时 null（宿主 < 1.20.0 或调用失败）。 */
    fun isHostPlaying(): Boolean? = hostPlayingForTest?.invoke() ?: queryIsPlaying()

    fun play(song: Song, stream: StreamInfo, localFile: File?): Boolean {
        return try {
            val ctrl = ensureController() ?: return false
            val trackId = buildTrackId(song)

            // 优先用本地文件：宿主对本地路径的播放通路最可靠。
            val path = localFile?.absolutePath ?: stream.url
            val usingLocal = localFile != null && localFile.isFile && localFile.length() > 0

            val item = newMediaItem(song, trackId, path) ?: return false

            // 1) 先停旧音频（不要用 releaseAudioEngine，会让下次静音）
            runCatching { pauseMethod?.invoke(ctrl) }

            // 2) **先建队列**，再更新项。
            //
            // 网易云插件的 LocalPlaybackBridge 注释写着
            // 「Uses the host's queued UpdateMediaItems command:
            //   **no queue replacement** or database writes」——
            // 意思是 `updateMediaItems` 只**更新已有队列项**，它自己不会建队列。
            //
            // 早期实现跳过建队列直接 updateMediaItems，结果队列里没有这一项，
            // 更新静默无效：播放栏和 SMTC 一直显示上一次的曲目（实测
            // ARTIST 停在旧的 trackId、ALBUM 停在旧 URL），状态 Stopped。
            setQueueList?.invoke(ctrl, listOf(item), 0)

            // 3) 曲目信息同步进队列（变长参数，反射要传该参数类型的数组）
            updateMediaItemsMethod?.let { m ->
                val paramType = m.parameterTypes[0]
                val arr = java.lang.reflect.Array.newInstance(paramType.componentType, 1)
                java.lang.reflect.Array.set(arr, 0, item)
                m.invoke(ctrl, arr)
            }

            // 4) 切换音频源
            val ok = if (setAudioSourceMethod != null) {
                setAudioSourceMethod!!.invoke(ctrl, trackId, path, 0L, true)
                true
            } else {
                false
            }

            // 5) 准备并播放
            prepareMethod?.invoke(ctrl)
            playMethod?.invoke(ctrl)

            Diag.info(
                TAG,
                "已播放「${song.title}」${if (usingLocal) "本地文件" else "HTTP 直链"}" +
                    " ${stream.qualityText}（${stream.bitRate / 1000}kbps）" +
                    if (ok) "" else "［降级：无 setPlaybackAudioSource］",
            )
            true
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            Diag.warn(TAG, "播放失败：${cause.javaClass.simpleName}: ${cause.message}")
            false
        }
    }

    /**
     * 播放整个列表（歌单 / 榜单 / 每日推荐）。
     *
     * ## 关键：队列里**每一项**都要有可用的 path
     *
     * 宿主在以下时机都会按「队列项的 path」去加载音频与元数据
     * （封面走 `TagParser.readImage(path)`，歌词走同名 `.lrc`）：
     *
     * - 切歌
     * - 拖动进度条
     * - 切回上一首
     * - 播放结束时自动进下一首
     *
     * 早期实现只有当前曲目有真实 path，其余是空占位，于是：
     * - 切过去 → 找不到文件 → 弹「未载入歌曲」
     * - 封面/歌词读不到 → 播放栏一直是 ♪ 占位、没有逐字歌词
     *
     * 现在的做法：**为整个队列预先取流并缓存**（后台串行做，
     * 命中缓存时几乎零开销）。这样每一项的 path 都是真实本地文件，
     * 宿主在任何时机都能正常加载。
     *
     * ## 为什么不在主线程全量下载
     *
     * 一个 50 首的榜单会下载几百 MB。所以：
     * - 当前曲目**同步**保证可用（调用方已准备好）再建队列
     * - 其余曲目**异步**在后台逐个补齐，并更新队列项
     *
     * @param songs 整个列表
     * @param startIndex 从第几首开始播
     * @param resolveStream 取流函数
     * @param localFile 已下载好的当前曲目（可为 null）
     * @return 成功返回 true
     */
    fun playQueue(
        songs: List<Song>,
        startIndex: Int,
        resolveStream: (Song) -> StreamInfo?,
        localFile: File?,
    ): Boolean {
        if (songs.isEmpty()) return false
        val idx = startIndex.coerceIn(0, songs.lastIndex)
        val ctrl = ensureController() ?: return false
        return try {
            // 当前曲目：优先用调用方准备好的本地文件，否则现取
            val currentSong = songs[idx]
            val currentPath = localFile?.absolutePath
                ?: resolveStream(currentSong)?.url
                ?: return false

            // 其余曲目：先用已知的本地缓存路径（若是之前播过的），
            // 没有就让后台补 path。
            //
            // ⚠️ 这里**不做**预探测：逐首发取流会触发酷狗频控，
            // 把本来能播的歌误判为不可播。真正取不到地址的曲目，
            // 由 fillQueuePathsAsync 在后台补齐失败时从队列剔除
            // （见 removeFromQueue）—— 只在真实失败后处理，不预先猜测。
            // 记录每条是否成功构造，用于过滤后重算当前下标（N13）。
            // 早期直接 `setQueueList(ctrl, items, idx)`：items 被 filterNotNull
            // 缩短后 idx 仍按原列表算，一旦中间有条目被过滤，下标就指向另一首歌
            // —— 表现为「切歌后播的不是点的那首」或无声。
            val kept = BooleanArray(songs.size)
            // G20（用户反馈「还是弹未载入歌曲」）：建队时**同步**预解析下一首
            // （idx+1，自动连播目标）的取流+ensureLocal——宿主自动切过去时 path
            // 已就绪，不再弹「未载入歌曲」。只多 1 次请求（该首本来就是预载/补齐
            // 的第一顺位）；失败不阻塞建队，照旧走后台补齐。
            val nextIdx = idx + 1
            var preResolvedNext: String? = null
            if (nextIdx < songs.size && cachedLocalPath(songs[nextIdx]) == null) {
                runCatching {
                    val ns = songs[nextIdx]
                    val stream = resolveStream(ns)
                    if (stream != null) {
                        val lrc = runCatching {
                            cn.spw.kugou.lite.sidecar.KugouApi.lyricByHash(
                                cn.spw.kugou.lite.sidecar.KugouApi.lyricKeyFor(ns.hash, ns.albumAudioId), ns.title, ns.singer,
                            )
                        }.getOrNull()
                        preResolvedNext = AudioCache.ensureLocal(ns, stream, lrc)?.absolutePath ?: stream.url
                    }
                }.onFailure {
                    Diag.info(TAG, "下一首预解析失败（后台将正路补齐）：${it.javaClass.simpleName}")
                }
            }
            val items = songs.mapIndexed { i, s ->
                val trackId = buildTrackId(s)
                val path = when {
                    i == idx -> currentPath
                    i == nextIdx && preResolvedNext != null -> preResolvedNext
                    else -> cachedLocalPath(s) ?: ""
                }
                newMediaItem(s, trackId, path).also { kept[i] = it != null }
            }.filterNotNull()

            if (items.isEmpty()) return false
            val startAt = QueueIndexPolicy.remap(kept.toList(), idx)

            // 告诉扩展点当前曲目，宿主给的 MediaItem.id 偶尔为空时可兜底命中。
            LyricsRegistry.markCurrent(buildTrackId(currentSong))

            // 兜底：当前曲目若已有本地 .lrc 而注册表还没有，就从文件补登记。
            // 宿主在建队列后**立刻**会问歌词，这里必须同步准备好。
            val curId = buildTrackId(currentSong)
            if (LyricsRegistry.get(curId) == null) {
                runCatching {
                    val lrcFile = localFile?.let {
                        File(it.parentFile, it.nameWithoutExtension + ".lrc")
                    }
                    if (lrcFile != null && lrcFile.isFile && lrcFile.length() > 0) {
                        LyricsRegistry.put(curId, lrcFile.readText(Charsets.UTF_8))
                    }
                }
            }

            runCatching { pauseMethod?.invoke(ctrl) }

            // **一次性建整条队列，当前项的 path 已经是正确的**，
            // 不再额外 updateMediaItems / setPlaybackAudioSource。
            //
            // 早期实现在 setQueueList 之后又调了一次
            // updateItem + setAudioSource + prepare + play，
            // 导致同一首歌被加载两次：宿主开始播 0.3 秒后，
            // 第二次加载把它重置回 0 秒重新开始 —— 就是用户说的「抖动」。
            setQueueList?.invoke(ctrl, items, startAt)
            // 宿主手里的队列从这一刻起是一条新的：之前登记、还没同步的追加，以及还在路上的
            // 补地址线程，都作废（见 onQueueReplaced 与队列代际）。登记队列（TrackWatcher.updateQueue）
            // 是下一步才做的，这里先换掉，中间就没有空档。
            onQueueReplaced()

            // 记录每项入队时的 path：切歌时用它判断宿主此前能否加载成功
            // （空占位 = 加载必然失败 → 需要重建音频源）。见 TrackStartPolicy。
            songs.forEachIndexed { i, s ->
                lastQueuedPath[buildTrackId(s)] =
                    if (i == idx) currentPath else (cachedLocalPath(s) ?: "")
            }
            // 新队列 = 新上下文，冷却作废
            startCooldown.reset()

            prepareMethod?.invoke(ctrl)
            playMethod?.invoke(ctrl)

            Diag.info(TAG, "已建立播放队列：${items.size} 首，从第 ${idx + 1} 首「${currentSong.title}」开始")

            // 后台补齐整个队列的 path（命中缓存时几乎零开销）
            fillQueuePathsAsync(ctrl, songs, idx, resolveStream)
            true
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            Diag.warn(TAG, "建立播放队列失败：${cause.javaClass.simpleName}: ${cause.message}")
            false
        }
    }

    /** 有追加登记了、但还没同步给宿主队列（见 [QueueSyncPolicy]）：等到下次切歌再同步。 */
    @Volatile
    private var pendingQueueSync = false

    /**
     * 追加歌曲时首选宿主自己的「加到队尾」（`addToPlayNext(AtQueueEnd, …)`），不整条重建（2026-12-13，四轮）。
     *
     * ## 取舍
     *
     * - **开着（默认）**：追加不再让正在播的歌从头再来，也不用等到下次切歌才同步。详情页翻页、
     *   FM 每 5 首一批的续流都受益（以前就算延后到切歌那一刻重建，新歌也已经出声约 1 秒，会在开头重来一下）。
     *   代价：宿主每处理一次都会在自己界面弹一条「已添加到队尾」的提示 —— 它没有不弹的公开入口。
     * - **关着**：回到上一轮的行为。播开了就登记到下次切歌再重建；刚起播、或后面没歌了就现在重建
     *   并把进度补回去。不再弹提示，代价是开头说的那两处重来。
     *
     * ## 回退办法
     *
     * 真机上要是不对（比如嫌提示烦），把它置为 false 就回到老行为，不用改别的。
     * 就算开着，下面几种情况也会自动走回老路径，并留一条可诊断的日志：宿主没有这个入口（旧版本）、
     * 模式枚举里没有 `AtQueueEnd`、调用抛异常、读不到宿主队列（挑不出该加哪几首）、
     * 以及事后核对发现宿主没把歌收进去（见 [QueueNativeAppend]）。
     */
    @Volatile
    internal var nativeAppendEnabled: Boolean = true

    /**
     * 队列代际（交接文档三轮 F3）：整条队列每换一次就往前走一步。
     * 补地址的线程出发时领一个令牌，动宿主之前核对，见 [fillQueuePathsAsync]。
     */
    private val queueEpoch = QueueEpoch()

    /** 仅测试：顶替「切歌时同步登记的追加」那一下，参数是新的当前曲目 id；null = 真同步。 */
    @Volatile
    internal var pendingSyncApplierForTest: ((String) -> Boolean)? = null

    /** 仅测试：此刻有没有登记着、还没同步的追加。 */
    internal fun hasPendingQueueSyncForTest(): Boolean = pendingQueueSync

    /** 仅测试：清掉登记的追加与桩。 */
    internal fun resetQueueSyncForTest() {
        pendingQueueSync = false
        pendingSyncApplierForTest = null
    }

    /**
     * 整条队列被换掉了（新点歌、监听停止）。由 [playQueue]、`TrackWatcher.updateQueue` / `stop` 调用：
     *
     * - 还没同步的追加作废：新队列自己就是完整的，旧队列的追加没有意义了；
     * - 队列代际往前走一步：之前派出去的补地址线程手里的令牌全部过期。
     *
     * 和登记队列的发布、补地址线程的「核对 + 落地」共用 `TrackWatcher` 的队列锁，
     * 三者互相之间没有空档（空档里落下来的旧结果，正好会落到新队列的当前曲目上）。
     */
    internal fun onQueueReplaced() {
        synchronized(TrackWatcher.queueLock) {
            if (pendingQueueSync) Diag.info(TAG, "队列已换，之前登记、还没同步的追加作废")
            pendingQueueSync = false
            queueEpoch.renew()
        }
    }

    /** 重建之后的延后复查：走补 play 的调度器（守护线程）。排不上只记日志，不影响已经做完的重建。 */
    private fun scheduleRecheck(delayMs: Long, task: Runnable) {
        scheduleForTest?.let { return it(delayMs, task) }
        try {
            delayedPlayExecutor.schedule(task, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Diag.warn(TAG, "安排队列复查失败：${e.message}")
        }
    }

    /** 复查时读一次现场：宿主还停在这一首上吗、播到哪了、在不在播。 */
    private fun observeQueue(trackId: String) = QueueObservation(
        sameTrack = TrackWatcher.currentTrackId() == trackId,
        positionMs = TrackWatcher.sampledPositionOf(trackId),
        hostPlaying = isHostPlaying(),
    )

    // ------------------------------------------ 仅测试：把宿主、磁盘、网络换成桩（2026-12-12，三轮）
    //
    // 换队列的几条路（追加、切歌时同步、剔除）最后都要落到宿主的 `PlaybackController` 上，
    // 「发了什么命令、有没有调 prepare」只有在控制器上才看得到。真宿主的类不在单测 classpath 上，
    // 所以留这几个口子；全部是 null = 走真实调用（见 PlaybackBridgeHostQueueTest）。

    /** 仅测试：顶替宿主的播放控制器（方法形状照宿主抄，见测试里的 `FakeHostController`）。 */
    @Volatile
    internal var controllerForTest: Any? = null

    /** 仅测试：顶替「建队列项」（参数：曲目、曲目 id、地址）。 */
    @Volatile
    internal var mediaItemFactoryForTest: ((Song, String, String) -> Any?)? = null

    /** 仅测试：顶替「这首有没有本地缓存文件」（见 [cachedLocalPath]）；null = 真查磁盘。 */
    @Volatile
    internal var cachedPathForTest: ((Song) -> String?)? = null

    /** 仅测试：顶替「宿主现在在不在播」；null = 真问宿主。 */
    @Volatile
    internal var hostPlayingForTest: (() -> Boolean?)? = null

    /** 仅测试：顶替重建之后的延后复查（参数：延迟毫秒、要做的事）；null = 用补 play 的调度器。 */
    @Volatile
    internal var scheduleForTest: ((Long, Runnable) -> Unit)? = null

    /** 仅测试：顶替整个「后台补齐队列地址」（参数：队列、当前下标）；null = 真起线程。 */
    @Volatile
    internal var queueFillForTest: ((List<Song>, Int) -> Unit)? = null

    /** 仅测试：顶替补齐线程里「补单独一首」；null = 真取流下载（见 [QueueFillEntry.fill]）。 */
    @Volatile
    internal var fillEntryForTest: ((Song) -> QueueFillEntry.Result)? = null

    /** 仅测试：补齐线程跑完时调用一次（参数：无）。 */
    @Volatile
    internal var fillFinishedForTest: (() -> Unit)? = null

    /** 仅测试：补齐线程「要剔除之前」调用一次 —— 用来把剔除前的最后一次核对与换队列排成先后。 */
    @Volatile
    internal var beforeEvictForTest: (() -> Unit)? = null

    /** 仅测试：顶替「读宿主队列里每一项的 id」（见 [readHostQueueIds]）；null = 真读宿主。 */
    @Volatile
    internal var hostQueueIdsForTest: (() -> List<String>?)? = null

    /** 仅测试：「核对代际 + 重建宿主队列」之前调用一次 —— 用来把监听停止（或换队列）与重建排成先后。 */
    @Volatile
    internal var beforeRebuildForTest: (() -> Unit)? = null

    /** 仅测试：把上面这些桩和登记的追加全部还原。 */
    internal fun resetHostSeamsForTest() {
        resetQueueSyncForTest()
        controllerForTest = null
        mediaItemFactoryForTest = null
        cachedPathForTest = null
        hostPlayingForTest = null
        scheduleForTest = null
        queueFillForTest = null
        fillEntryForTest = null
        fillFinishedForTest = null
        beforeEvictForTest = null
        hostQueueIdsForTest = null
        beforeRebuildForTest = null
        // 从假控制器上解析出来的方法句柄也清掉，别留给后面的用例
        updateMediaItemsMethod = null
        setAudioSourceMethod = null
        setQueueList = null
        pauseMethod = null
        prepareMethod = null
        playMethod = null
        refreshCoverMethod = null
    }

    /**
     * 仅测试：像真机那样把宿主控制器的方法解析出来（[ensureController]）。
     *
     * `removeFromQueue` 的控制器是补齐线程传进来的，这条路上不解析方法；而「回退重建不调 prepare」
     * 只有在 [prepareMethod] 真的指向控制器的 `prepare()` 时才拦得住。2026-12-13 变异验证：
     * 把 prepare 加回回退重建，用例一颗都没红 —— 句柄是空的，加回去也调不到假控制器上。
     */
    internal fun resolveControllerForTest(): Boolean = ensureController() != null

    /**
     * 把歌曲**追加**到当前播放队列末尾，不打断正在播放的曲目。
     *
     * ## 首选：交给宿主自己加到队尾（2026-12-13，四轮）
     *
     * 宿主有 `addToPlayNext(AtQueueEnd, 曲目…)`：不动当前下标、不重载播放器。开关 [nativeAppendEnabled]
     * 打开且宿主有这个能力时，只把「宿主队列里还没有」的那几首交给它（[QueueNativeAppend.pick]），
     * 不重建。宿主的命令是异步生效的，所以发出之后有界地读回核对（[QueueNativeAppend.landed]）：
     * 确认了，之前登记、还没同步的追加一并算数；核对不到才走下面的老路径，不会重复追加。
     *
     * ## 老路径：什么时候真的动宿主（交接文档三轮 X2）
     *
     * 宿主的 `setPlaybackQueue` 是**整体替换**语义，没有单独的 append；而且它一执行，正在播的
     * 那首就从 0 重来（宿主 1.20.0 字节码，见 [QueueSyncPolicy]）。所以不是每次追加都立刻重建：
     *
     * - 当前曲目已经播开、宿主后面还有歌：只登记，等下次切歌再同步（[applyPendingQueueSync]）；
     * - 其余情况（刚起播、后面没歌了）：现在重建，重建完把进度补回去（[QueueRebuildResume]）。
     *
     * 以前这里的注释写着「实测 `setPlaybackQueue` 只重建队列、不改变播放状态，所以只调它（+ prepare）
     * 即可」。线上日志证明不是这样：详情页翻页时播到 298 秒的歌从 0 重来，之后 `isPlaying` 一直是 false。
     *
     * @param allSongs 追加后的完整列表（顺序 = 期望的播放顺序）
     * @param currentTrackId 当前正在播放的曲目 id（用它定位下标）
     * @return true = 追加成功（包括「已登记，等切歌再同步」）
     */
    fun appendToQueue(
        allSongs: List<Song>,
        currentTrackId: String,
        resolveStream: (Song) -> StreamInfo?,
        silent: Boolean = false,
    ): Boolean {
        if (allSongs.isEmpty()) return false
        // 以监听此刻读到的当前曲目为准：调用方给的那个是它调过来之前读的，中间可能刚好切了歌
        // （按旧的那首重建，宿主会跳回上一首）。读不到才用调用方给的。
        val current = TrackWatcher.currentTrackId().ifBlank { currentTrackId }
        // 静默模式跳过宿主原生 addToPlayNext(AtQueueEnd)，避免 Salt Player 连续弹出「队列末尾」提示；
        // 只要宿主后面还有歌，直接登记为 pendingQueueSync，等下次切歌再静默同步。
        if (!silent && nativeAppendEnabled) {
            tryNativeAppend(allSongs, current, resolveStream)?.let { return it }
        }
        if (silent && TrackWatcher.hostQueueHasNext() == true) {
            pendingQueueSync = true
            Diag.info(TAG, "静默追加先登记（共 ${allSongs.size} 首）：跳过原生队尾弹窗，等下次切歌同步")
            return true
        }
        // 先判时机、再碰宿主：该等的那次追加不需要控制器
        val timing = QueueSyncPolicy.decide(
            positionMs = TrackWatcher.sampledPositionOf(current),
            hostHasNext = TrackWatcher.hostQueueHasNext(),
        )
        if (timing == QueueSyncPolicy.When.AT_NEXT_SWITCH) {
            pendingQueueSync = true
            Diag.info(TAG, "追加先登记（共 ${allSongs.size} 首）：当前曲目已播开，等下次切歌再同步宿主队列")
            return true
        }
        return rebuildQueueNow(allSongs, current, resolveStream, resumePosition = true)
    }

    /**
     * 将单曲插入宿主播放队列的「下一首」位置（不中断当前正在播放的曲目）。
     *
     * @return true = 已成功提交给宿主；false = 控制器不可用或取流失败
     */
    fun enqueuePlayNext(
        song: Song,
        resolveStream: (Song) -> StreamInfo?,
    ): Boolean = enqueueSong(song, atNext = true, switchImmediately = false, resolveStream = resolveStream)

    /**
     * 将单曲插入宿主播放队列的「下一首」位置并立刻切换到该曲播放（不覆盖原队列）。
     *
     * @return true = 已成功插入并触发切换；false = 控制器不可用或取流失败
     */
    fun enqueuePlayNextAndPlay(
        song: Song,
        resolveStream: (Song) -> StreamInfo?,
    ): Boolean = enqueueSong(song, atNext = true, switchImmediately = true, resolveStream = resolveStream)

    /**
     * 将单曲追加到宿主播放队列末尾（不中断当前播放）。
     *
     * @return true = 已成功提交给宿主；false = 控制器不可用或取流失败
     */
    fun enqueueToQueueEnd(
        song: Song,
        resolveStream: (Song) -> StreamInfo?,
    ): Boolean = enqueueSong(song, atNext = false, switchImmediately = false, resolveStream = resolveStream)

    private fun enqueueSong(
        song: Song,
        atNext: Boolean,
        switchImmediately: Boolean,
        resolveStream: (Song) -> StreamInfo?,
    ): Boolean {
        val ctrl = ensureController() ?: return false
        val ops = HostQueueOps(ctrl)
        if (!ops.canAppendToQueue) return false
        val currentId = TrackWatcher.currentTrackId()
        val hadCurrent = currentId.isNotBlank() || TrackWatcher.currentIdentity() != null
        val trackId = buildTrackId(song)
        // 当前正在播的就是同一首歌：宿主 addToPlayNext 会按 id 去重不插副本，
        // 若再调 ops.next() 反而会直接蹦到下一首！改为从头重播 / 恢复播放即可。
        if (currentId.isNotBlank() && currentId.equals(trackId, ignoreCase = true)) {
            if (switchImmediately) {
                ops.seekTo(0L)
                ops.play()
                Diag.info(TAG, "目标曲目正是当前播放曲，从头重播：「${song.title}」- ${song.singer}")
            } else {
                Diag.info(TAG, "目标曲目正是当前播放曲，无需重复插队：「${song.title}」")
            }
            return true
        }
        val cached = cachedLocalPath(song)
        val path = if (cached != null) {
            cached
        } else {
            val stream = resolveStream(song) ?: return false
            val lrc = runCatching {
                cn.spw.kugou.lite.sidecar.KugouApi.lyricByHash(
                    cn.spw.kugou.lite.sidecar.KugouApi.lyricKeyFor(song.hash, song.albumAudioId),
                    song.title,
                    song.singer,
                )
            }.getOrNull()
            if (!lrc.isNullOrBlank()) {
                LyricsRegistry.put(trackId, lrc)
            }
            AudioCache.ensureLocal(song, stream, lrc)?.absolutePath ?: stream.url
        }
        val item = newMediaItem(song, trackId, path) ?: return false
        val ok = if (atNext) ops.insertPlayNext(listOf(item)) else ops.appendToQueueEnd(listOf(item))
        if (ok) {
            TrackWatcher.appendToQueue(listOf(song))
            if (switchImmediately) {
                // addToPlayNext 在宿主侧异步生效，稍等片刻再切到刚插入的下一首并起播
                runCatching { Thread.sleep(140L) }
                if (hadCurrent) ops.next()
                ops.play()
                Diag.info(TAG, "已插队到下一首并切换播放：「${song.title}」- ${song.singer}")
            } else if (atNext) {
                Diag.info(TAG, "已插队到下一首播放：「${song.title}」- ${song.singer}")
            } else {
                Diag.info(TAG, "已添加到队列末尾：「${song.title}」- ${song.singer}")
            }
        }
        return ok
    }

    /**
     * 现在就重建宿主队列，并把当前曲目恢复原样。
     *
     * @param resumePosition 要不要恢复进度。歌中途非重建不可时传 true；
     *   切歌那一刻的同步（[applyPendingQueueSync]）传 false —— 新歌刚开始，这时候采样到的
     *   多半还是上一首的位置（真机日志里切歌那一拍读到过上一首的 320163ms），拿它去 seek 就错了
     * @param epochToken 这次重建是为哪一代队列做的（默认此刻那一代）。建项、读现场都可能停顿，
     *   期间队列也许已经换掉（用户点歌、监听停止）：动宿主之前在队列锁里核对它，过期就不重建
     *   （2026-12-13，四轮；见方法里那段注释）
     */
    private fun rebuildQueueNow(
        allSongs: List<Song>,
        currentTrackId: String,
        resolveStream: (Song) -> StreamInfo?,
        resumePosition: Boolean,
        epochToken: Int = queueEpoch.current(),
    ): Boolean {
        if (allSongs.isEmpty()) return false
        val ctrl = ensureController() ?: return false
        return try {
            val idx = allSongs.indexOfFirst { buildTrackId(it) == currentTrackId }
                .takeIf { it >= 0 } ?: 0

            // 建项时 path 的选择见 QueueIndexPolicy.pathFor（N13）：
            //
            // 早期这里写的是 `if (i == idx) cachedLocalPath(s) ?: "" else cachedLocalPath(s) ?: ""`
            // —— 两个分支**完全相同**，等于没区分当前曲目。而流式播放的曲目没有
            // 本地缓存，重建队列后当前项 path 变成空串，宿主拿不到音频地址，
            // 正在播的歌静音或从头重来。
            //
            // 现在：当前曲目优先用上次入队时宿主在用的地址（lastQueuedPath），
            // 缓存路径作兜底；其余曲目只用缓存路径，没缓存留空由后台补。
            val kept = BooleanArray(allSongs.size)
            val items = allSongs.mapIndexed { i, s ->
                val live = lastQueuedPath[buildTrackId(s)]
                val path = QueueIndexPolicy.pathFor(
                    isCurrent = i == idx,
                    lastQueuedPath = live,
                    cachedPath = cachedLocalPath(s),
                    // G7-③：登记的本地 path 在交给宿主前先做存在性校验——文件已被
                    // LRU 淘汰就回退缓存/留空，宿主加载失败后由 TrackWatcher 正路
                    // 重取流，而不是拿着失效路径无声。http 直链天然放行。
                    liveUsable = QueueIndexPolicy.isUsablePath(live) { p -> java.io.File(p).isFile },
                )
                newMediaItem(s, buildTrackId(s), path).also { kept[i] = it != null }
            }.filterNotNull()

            if (items.isEmpty()) return false

            val startAt = QueueIndexPolicy.remap(kept.toList(), idx)
            val scene = QueueResumePolicy.scene(
                trackId = currentTrackId,
                positionMs = if (resumePosition) TrackWatcher.sampledPositionOf(currentTrackId) else null,
                hostPlaying = isHostPlaying(),
            )
            beforeRebuildForTest?.invoke()
            // 「核对代际 + 动宿主」放在队列锁里，和换队列（[onQueueReplaced]：点歌、监听停止）互斥。
            //
            // 为什么要核对（2026-12-13，四轮；P1 复查 6.1）：从领令牌到现在，取流、读宿主状态、等锁都可能
            // 停顿。期间监听停了，这一轮回来照样重建，等于插件停用之后还去动宿主；随后起的补地址线程
            // 领的是新一代的令牌、不算过期，会接着在停用之后更新队列项。期间用户点了别的歌，这里就会
            // 拿过时的完整列表把刚点的歌顶掉。过了核对才重建，两种情况都只会发生在「换队列之前」。
            synchronized(TrackWatcher.queueLock) {
                if (queueEpoch.isStale(epochToken)) {
                    Diag.info(TAG, "队列已经换过，这次不再重建宿主队列")
                    return false
                }
                if (!QueueRebuildResume.rebuild(
                        ops = HostQueueOps(ctrl),
                        items = items,
                        startIndex = startAt,
                        scene = scene,
                        schedule = ::scheduleRecheck,
                        observe = { observeQueue(currentTrackId) },
                    )
                ) {
                    return false
                }
            }
            val resumed = when {
                scene == null -> "，读不到当前曲目，未恢复播放"
                scene.positionMs >= QueueResumePolicy.MIN_SEEK_MS -> "，已 seek 回 ${scene.positionMs}ms"
                else -> ""
            }
            Diag.info(
                TAG,
                "已重建播放队列：共 ${items.size} 首，当前仍为第 ${startAt + 1} 首「${allSongs[idx].title}」" +
                    "${if (scene?.wasPlaying == true) "，已起播" else ""}$resumed",
            )

            // 只补新歌的 path，跳过正在播的那首（updateMediaItems 会打断播放）。
            // 带上这次重建的令牌：重建完到线程起跑之间队列要是又换了，补地址线程一睁眼就该发现自己过期。
            fillQueuePathsAsync(ctrl, allSongs, idx, resolveStream, epochToken)
            true
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            Diag.warn(TAG, "重建播放队列失败：${cause.javaClass.simpleName}: ${cause.message}")
            false
        }
    }

    /** 读宿主队列里每一项的 id（按队列顺序）；读不到返回 null。 */
    private fun readHostQueueIds(): List<String>? =
        hostQueueIdsForTest?.invoke() ?: HostQueueReader.readIds()

    /** 仅测试：此刻的队列代际（原生追加不换队列，代际不该变）。 */
    internal fun queueEpochForTest(): Int = queueEpoch.current()

    /**
     * 把宿主队列里还没有的那几首交给宿主自己加到队尾。
     *
     * @param current 此刻的当前曲目 id（不交给宿主：宿主会丢掉它）
     * @return null = 这次走不了原生追加，调用方走老路径；
     *   非 null = 已受理 —— 生不生效由 [verifyNativeAppend] 事后核对，核对不到它会自己退回老路径
     */
    private fun tryNativeAppend(
        allSongs: List<Song>,
        current: String,
        resolveStream: (Song) -> StreamInfo?,
    ): Boolean? {
        val ctrl = ensureController() ?: return null
        val ops = HostQueueOps(ctrl)
        if (!ops.canAppendToQueue) {
            Diag.info(TAG, "宿主没有可用的 addToPlayNext(${QueueNativeAppend.AT_QUEUE_END})：追加照旧走重建")
            return null
        }
        // 不读宿主队列就不知道哪些已经有了：交多了宿主不报错，只是把用户排好的歌挪到队尾
        val before = readHostQueueIds()
        if (before == null) {
            Diag.warn(TAG, "读不到宿主队列，挑不出要追加的歌：追加照旧走重建")
            return null
        }
        val ids = allSongs.map { buildTrackId(it) }
        val picked = QueueNativeAppend.pick(all = ids, hostIds = before, currentId = current)
        if (picked.isEmpty()) {
            Diag.info(TAG, "要追加的歌宿主队列里都已经有（共 ${allSongs.size} 首）：不用动宿主")
            return true
        }
        val items = picked.map { id ->
            val song = allSongs[ids.indexOf(id)]
            // 新歌不是当前曲目：有缓存用缓存路径，没有就留空，照旧由后台补（见 fillQueuePathsAsync）
            val path = QueueIndexPolicy.pathFor(
                isCurrent = false,
                lastQueuedPath = lastQueuedPath[id],
                cachedPath = cachedLocalPath(song),
            )
            song to newMediaItem(song, id, path)?.also { lastQueuedPath[id] = path }
        }
        val ready = items.filter { it.second != null }
        if (ready.size != items.size) {
            Diag.warn(TAG, "有队列项建不出来（${items.size - ready.size}/${items.size}）：不拆开追加，照旧走重建")
            return null
        }
        if (!ops.appendToQueueEnd(ready.map { it.second!! })) return null
        val token = queueEpoch.current()
        Diag.info(
            TAG,
            "原生追加：已交给宿主加到队尾 ${ready.size} 首（第一首「${ready.first().first.title}」）；" +
                "不重建队列，正在播的不受影响",
        )
        verifyNativeAppend(token, before, picked, allSongs, current, resolveStream, attempt = 0)
        return true
    }

    /**
     * 读回核对宿主到底把歌收进去没有（时间表见 [QueueNativeAppend.VERIFY_DELAYS_MS]）。
     *
     * 核对期间队列换了（用户点歌、监听停止）就到此为止：新队列自己是完整的，没有要补的。
     */
    private fun verifyNativeAppend(
        token: Int,
        before: List<String>,
        expected: List<String>,
        allSongs: List<Song>,
        current: String,
        resolveStream: (Song) -> StreamInfo?,
        attempt: Int,
    ) {
        val delays = QueueNativeAppend.VERIFY_DELAYS_MS
        val seen = readHostQueueIds()
        if (seen != null && QueueNativeAppend.landed(before, expected, seen)) {
            if (queueEpoch.isStale(token)) {
                Diag.info(TAG, "原生追加已生效，但队列这期间换过：不再登记、不补地址")
                return
            }
            val settled = synchronized(TrackWatcher.queueLock) {
                val had = pendingQueueSync
                pendingQueueSync = false
                had
            }
            if (settled) Diag.info(TAG, "之前登记、还没同步的追加，已随这次原生追加一并生效")
            Diag.info(TAG, "原生追加已生效：宿主队列现共 ${seen.size} 首（第 ${attempt + 1} 次读回确认）")
            // 新歌的地址照旧由后台补齐（只补当前曲目附近几首，见 fillQueuePathsAsync）
            ensureController()?.let { ctrl ->
                val live = TrackWatcher.currentTrackId().ifBlank { current }
                val idx = allSongs.indexOfFirst { buildTrackId(it) == live }.takeIf { it >= 0 } ?: 0
                fillQueuePathsAsync(ctrl, allSongs, idx, resolveStream)
            }
            return
        }
        if (attempt + 1 < delays.size) {
            val scheduled = scheduleVerification(delays[attempt + 1] - delays[attempt]) {
                verifyNativeAppend(token, before, expected, allSongs, current, resolveStream, attempt + 1)
            }
            // 连下一次核对都排不上：别让这次追加悬着，当场退回老路径
            if (!scheduled) fallBackFromNativeAppend(token, allSongs, current, resolveStream, seen)
            return
        }
        fallBackFromNativeAppend(token, allSongs, current, resolveStream, seen)
    }

    /** 排一次核对；排不上（调度器已关）返回 false，不影响已经做完的事。 */
    private fun scheduleVerification(delayMs: Long, task: Runnable): Boolean = try {
        val seam = scheduleForTest
        if (seam != null) seam(delayMs, task)
        else delayedPlayExecutor.schedule(task, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        true
    } catch (e: Exception) {
        Diag.warn(TAG, "安排原生追加的核对失败：${e.message}")
        false
    }

    /**
     * 读回几次，队尾都不是刚追加的那几首：宿主没把歌收进去。退回老路径 —— 该现在重建的现在重建，
     * 该等切歌的登记到下次切歌（[QueueSyncPolicy]）。
     *
     * 不再交一次给宿主：它要只是慢，回头收进去就成了两份。老路径两条都是整条重建，天然不会重复。
     * 「核对代际 + 落地」放在队列锁里，和换队列（[onQueueReplaced]）互斥：核对完还没落地的那一下，
     * 不能撞上用户刚点的新队列。
     */
    private fun fallBackFromNativeAppend(
        token: Int,
        allSongs: List<Song>,
        current: String,
        resolveStream: (Song) -> StreamInfo?,
        seen: List<String>?,
    ) {
        synchronized(TrackWatcher.queueLock) {
            if (queueEpoch.isStale(token)) {
                Diag.info(TAG, "原生追加没核对到，但这期间队列已经换过：不再补同步")
                return
            }
            val how = if (seen == null) "读不到宿主队列" else "宿主队列仍共 ${seen.size} 首"
            val timing = QueueSyncPolicy.decide(
                positionMs = TrackWatcher.sampledPositionOf(current),
                hostHasNext = TrackWatcher.hostQueueHasNext(),
            )
            if (timing == QueueSyncPolicy.When.AT_NEXT_SWITCH) {
                pendingQueueSync = true
                Diag.warn(TAG, "原生追加没生效（$how）：退回登记，等下次切歌再同步宿主队列")
            } else {
                Diag.warn(TAG, "原生追加没生效（$how）：退回现在重建")
                rebuildQueueNow(allSongs, current, resolveStream, resumePosition = true)
            }
        }
    }

    /**
     * 切歌时把登记的追加同步给宿主队列（由切歌监听在检测到切歌时调用，见 [QueueSyncPolicy]）。
     *
     * 按监听登记的队列（`TrackWatcher.snapshot()`）重建 —— 调用方追加时已经先登记进去了。
     * 重建失败就把登记留着，下次切歌再试；这期间队列又换了的话不再留（那是新队列的事）。
     *
     * @param currentTrackId 切过去的曲目 id（重建后的起始项）
     * @return true = 这次确实同步了
     */
    fun applyPendingQueueSync(currentTrackId: String): Boolean {
        // 清登记、读快照、领令牌放在同一把队列锁里，和换队列（[onQueueReplaced]）互斥：
        // 读到的快照与令牌一定是同一条队列的（2026-12-13，四轮；之前令牌是读完快照才另领的，
        // 中间正好停用的话，领到的是新一代的令牌，后面那张「过期就不重建」的核对就形同虚设）。
        val taken = synchronized(TrackWatcher.queueLock) {
            if (!pendingQueueSync) return false
            pendingQueueSync = false
            TrackWatcher.snapshot() to queueEpoch.current()
        }
        pendingSyncApplierForTest?.let { return it(currentTrackId) }
        val (songs, token) = taken
        if (songs.isEmpty()) return false
        val ok = rebuildQueueNow(
            allSongs = songs,
            currentTrackId = currentTrackId,
            resolveStream = { KugouApi.streamUrl(it) },
            resumePosition = false,
            epochToken = token,
        )
        if (!ok && !queueEpoch.isStale(token)) pendingQueueSync = true
        return ok
    }

    /**
     * 后台补齐队列里每一首的 path。
     *
     * 串行执行，避免同时下载多首把带宽和磁盘打满。
     * 每补好一首就 `updateMediaItems` 更新队列项，宿主马上就能加载
     * 它的封面与歌词。
     *
     * ## 为什么跳过两首
     *
     * - `skipIndex`（当前正在播的）：**绝不能更新**，`updateMediaItems`
     *   会打断正在播放的音频（表现为播放几百毫秒后被重置回 0 秒）。
     * - 已经命中缓存的：path 本来就正确，不需要更新。
     *
     * ## 队列换了就停手（交接文档三轮 F3）
     *
     * 这个线程要取流、下载，一跑好几秒。期间用户点了别的歌、整条队列换了的话，它跑完回来
     * 还会 `updateMediaItems` —— 更新的恰好是**新队列的当前曲目**时（同一个歌单重新点过），
     * 宿主会刷新它、打断刚开始的播放；它判出来的「不可播」也会被从新队列里剔除。
     * 所以出发时领一个队列代际令牌（[queueEpoch]），每次要动宿主之前先核对。
     * 调用方已经为这次换队列领过令牌的（[rebuildQueueNow]）把它传进来，别在这里另领一个新一代的。
     *
     * 「核对 + 落地」放在 `TrackWatcher` 的队列锁里，和换队列（[onQueueReplaced]）互斥：
     * 不然核对完、还没落地的那一下，正好撞上换队列。
     */
    private fun fillQueuePathsAsync(
        ctrl: Any,
        songs: List<Song>,
        skipIndex: Int,
        resolveStream: (Song) -> StreamInfo?,
        token: Int = queueEpoch.current(),
    ) {
        queueFillForTest?.let { return it(songs, skipIndex) }
        Thread({
            try {
                // ⚠️ 只补「当前曲目之后最近几首」，不要对整条队列逐首发请求。
                //
                // 用户反馈「点击之后不会直接播放」：早期版本后台对 122 首里
                // 每一首未缓存的都发取流请求，而 ApiExec 只有 3 个线程，
                // 很快被占满，用户新的点击只能排队 → 看起来点了没反应。
                // 另外连发还会触发酷狗频控。
                //
                // 真正取不到地址的曲目由 removeFromQueue 在失败时剔除，
                // 但只对这几首做，避免打爆线程池。
                // G20：补齐顺序按「距当前下标的环距」升序（邻位优先，含前向回跳
                // 方向），替代原先只向后看的线性窗口——用户跳出前向窗口再跳回时，
                // 回跳目标的 path 早已排上补齐。总量不变（QUEUE_FILL_AHEAD 上限），
                // 不增加频控风险。
                val candidates = QueueFillOrder.byRingDistance(
                    current = skipIndex,
                    length = songs.size,
                    candidates = (0 until songs.size).filter { it != skipIndex },
                ).take(QUEUE_FILL_AHEAD)
                val dead = ArrayList<Song>()
                for (i in candidates) {
                    val s = songs[i]
                    // 已命中本地缓存的曲目 path 本来就正确，不再重复取流下载。
                    // 队列项本来就有可用的本地地址时也一样（上次补齐登记的、接管恢复的队列带进来的）：
                    // 续拉每次都会对邻位重新走一遍这里，只看缓存的话它们每回都要白发两次请求。
                    // 判定与理由见 QueueIndexPolicy.needsFill。
                    if (!QueueIndexPolicy.needsFill(
                            registeredPath = lastQueuedPath[buildTrackId(s)],
                            cachedPath = cachedLocalPath(s),
                            fileExists = { p -> java.io.File(p).isFile },
                        )
                    ) continue
                    try {
                        // 取流 → 取词 → 落盘；失败了要不要剔除见 QueueFillEntry
                        val outcome = fillEntryForTest?.invoke(s) ?: QueueFillEntry.fill(
                            streamUrl = { KugouApi.streamUrl(s, allowFallback = false) },
                            lastError = { KugouApi.lastError },
                            lyric = { KugouApi.lyricByHash(KugouApi.lyricKeyFor(s.hash, s.albumAudioId), s.title, s.singer) },
                            ensureLocal = { stream, lrc -> AudioCache.ensureLocal(s, stream, lrc) },
                        )
                        // 取流、下载可能停了好几秒：动宿主之前先确认队列还是出发时那条。
                        // 补好的结果在这里就地落地（更新队列项 + 登记），和换队列互斥。
                        val queueReplaced = synchronized(TrackWatcher.queueLock) {
                            if (queueEpoch.isStale(token)) {
                                true
                            } else {
                                if (outcome is QueueFillEntry.Result.Filled) {
                                    newMediaItem(s, buildTrackId(s), outcome.path)?.let { updateItem(ctrl, it) }
                                    lastQueuedPath[buildTrackId(s)] = outcome.path
                                }
                                false
                            }
                        }
                        if (queueReplaced) {
                            Diag.info(TAG, "队列已换，丢弃旧队列的补齐结果「${s.title}」")
                            return@Thread
                        }
                        when (outcome) {
                            is QueueFillEntry.Result.Filled ->
                                Diag.info(TAG, "队列补齐 ${i + 1}/${songs.size}「${s.title}」")
                            is QueueFillEntry.Result.Dead -> {
                                dead.add(s)
                                Diag.info(TAG, "队列剔除「${s.title}」：${outcome.reason}")
                            }
                            is QueueFillEntry.Result.Kept -> {
                                // 临时失败（频控、边车没起来、落盘出错）：队列项先留空占位，
                                // 切到它时由切歌监听重取流（见 TrackWatcher.pollOnce）
                                Diag.info(TAG, "队列暂不剔除「${s.title}」：${outcome.reason}（切到它时再试）")
                            }
                        }
                    } catch (t: Throwable) {
                        // 只可能是建队列项、更新宿主这几步出的事：这一首留着不动
                        Diag.warn(TAG, "队列补齐后更新失败「${s.title}」：${t.javaClass.simpleName}")
                    }
                }
                if (dead.isNotEmpty()) {
                    // 剔除之前还要再核对一次代际（见 removeFromQueue）：上一首补完时的核对到这里
                    // 之间有个空档，队列可能刚好换了。仅测试：把这个空档撑开，见 PlaybackBridgeHostQueueTest。
                    beforeEvictForTest?.invoke()
                    removeFromQueue(ctrl, dead, epochToken = token)
                }
                Diag.info(TAG, "队列 path 补齐完成（本次 ${candidates.size} 首，剔除 ${dead.size} 首不可播）")
            } finally {
                fillFinishedForTest?.invoke()
            }
        }, "kugou-lite-queue-fill").apply {
            isDaemon = true
            // 2026-12-17（P4）：Windows 上 MIN_PRIORITY 映射到 Idle，机器一忙补齐线程会饿死好几秒
            // （第四轮几次假红的根因）；用普通优先级，它只做取流/下载/回填，不占轮询线程。
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    /**
     * 重建队列的方案：每一项该用什么地址，以及当前曲目在新列表里的下标。
     *
     * 纯函数，不碰宿主也不读写 [lastQueuedPath]；取数方式全部由调用方传入，
     * 这样不需要宿主类就能单测（见 `PlaybackBridgeQueueRebuildTest`）。
     */
    internal class QueueRebuildPlan(val paths: List<String>, val startIndex: Int)

    /**
     * 剔除不可播曲目、整体重建宿主队列之前，先算好「每一项用什么地址」。
     *
     * ## 为什么当前曲目要单独对待
     *
     * 这里原先写的是 `cachedLocalPath(s) ?: ""` —— 每一首都只用本地缓存路径，
     * 不看是不是正在播的那首。而流式播放的曲目没有本地缓存（取流成功但下载失败、
     * 或缓存文件已被淘汰），重建之后当前项的 path 变成空串，宿主拿不到音频地址，
     * 正在播的歌当场断掉。
     *
     * 与 [QueueIndexPolicy.pathFor] 里记过的「追加时当前曲目 path 恒为空」是同一个
     * 病根，只是出在「剔除不可播曲目」这条路上。触发条件：后台补齐时邻位有取不到
     * 地址的歌，同时当前曲目没有本地缓存。
     *
     * 当前曲目优先用宿主正在用的地址（上次入队时登记的），登记的本地文件已被
     * 淘汰则回退缓存路径；其余曲目只用缓存路径，没缓存留空由后台补 ——
     * 与 `appendToQueue` 同一套规则。
     *
     * @param remaining 剔除之后剩下的曲目，顺序 = 期望的播放顺序
     * @param currentTrackId 宿主此刻的当前曲目 id；null 或空串表示读不到
     * @param idOf 曲目 → 队列项 id
     * @param livePathOf 队列项 id → 上次入队时宿主在用的地址（可能为空）
     * @param cachedPathOf 曲目 → 本地缓存路径（可能为 null）
     * @param fileExists 本地文件存在性探针
     */
    internal fun planQueueRebuild(
        remaining: List<Song>,
        currentTrackId: String?,
        idOf: (Song) -> String,
        livePathOf: (String) -> String?,
        cachedPathOf: (Song) -> String?,
        fileExists: (String) -> Boolean = { true },
        // 2026-12-17（A4）：当前曲目被剔除/不在剩余列表时用这个下标，而不是一律落到队首。
        // removeFromQueue 的回退重建会传入「原队列里下一首仍存活的曲目」在剩余列表中的下标。
        fallbackStartIndex: Int = 0,
    ): QueueRebuildPlan {

        val current = currentTrackId.orEmpty()
        val paths = remaining.map { s ->
            val id = idOf(s)
            val live = livePathOf(id)
            QueueIndexPolicy.pathFor(
                isCurrent = current.isNotBlank() && id == current,
                lastQueuedPath = live,
                cachedPath = cachedPathOf(s),
                liveUsable = QueueIndexPolicy.isUsablePath(live, fileExists),
            )
        }
        val fallback = fallbackStartIndex.coerceIn(0, (remaining.size - 1).coerceAtLeast(0))
        val start = remaining.indexOfFirst { idOf(it) == current }.takeIf { it >= 0 } ?: fallback
        return QueueRebuildPlan(paths, if (remaining.isEmpty()) 0 else start)
    }

    /**
     * 把不可播的曲目从宿主队列里移除（用户反馈的「卡住」问题）。
     *
     * ## 首选增量删除（交接文档三轮 F1）
     *
     * 宿主 1.20.0 有 `removeMediaItems(PiscesMediaItem...)`：按 id 只摘掉这几项，正在播的不受影响。
     * 以前这里是「整体重建 + `prepare()`」—— 重建会重载当前曲目，`prepare()` 又等于 `seek(0)`，
     * 于是刚点的歌被按停在开头（真机日志 `14:48:06`：`isPlaying=false position=0ms` 一停 6 秒，
     * 直到用户点别的歌；`17:29:26`：`position=8ms` 一停 3 秒以上）。
     *
     * 旧宿主没有增量删除、或者宿主拒了（比如队列被远程会话接管）才回退到整体重建，
     * 那时把现场补回去（见 [QueueRebuildResume]），每一项用什么地址见 [planQueueRebuild]。
     *
     * @param epochToken 补齐线程调进来时带着它出发时的队列代际令牌；队列已经换了，就不是这条队列的事
     */
    internal fun removeFromQueue(ctrl: Any, dead: List<Song>, epochToken: Int? = null) {
        synchronized(TrackWatcher.queueLock) {
            if (epochToken != null && queueEpoch.isStale(epochToken)) return
            val deadIds = dead.map { buildTrackId(it) }.toHashSet()
            val before = TrackWatcher.snapshot()
            if (before.isEmpty()) return
            val deadSongs = before.filter { buildTrackId(it) in deadIds }
            if (deadSongs.isEmpty()) return
            val remaining = before.filter { buildTrackId(it) !in deadIds }
            if (remaining.isEmpty()) return
            val current = TrackWatcher.currentTrackId()
            // 2026-12-17（A4）：旧实现先 dropFromQueue 再动宿主；增量删除与回退重建都失败时
            // 登记队列已经把曲目扣掉、宿主队列却还在 → 两边不一致、下标错位。
            // 现在先算出新队列并操作宿主，只有宿主确认换掉后才扣本地登记。
            val ops = HostQueueOps(ctrl)
            val deadItems = deadSongs.map { newMediaItem(it, buildTrackId(it), "") }
            if (deadItems.all { it != null } && ops.remove(deadItems.filterNotNull())) {
                TrackWatcher.dropFromQueue(deadSongs)
                Diag.info(TAG, "已从队列移除 ${deadSongs.size} 首不可播曲目，剩 ${remaining.size} 首（增量删除，正在播的不受影响）")
                return
            }

            // 回退：整体重建。重建会重载当前曲目，所以要把现场补回去；**不调 prepare**
            // 被剔除的包含当前曲目时，选原队列中下一首仍存活的曲目；只有没有下一首才回落队首。
            val beforeIds = before.map(::buildTrackId)
            val currentPos = beforeIds.indexOf(current)
            val nextAliveId = if (currentPos >= 0) beforeIds.drop(currentPos + 1).firstOrNull { it !in deadIds } else null
            val fallbackIndex = nextAliveId?.let { id -> remaining.indexOfFirst { buildTrackId(it) == id } }?.takeIf { it >= 0 } ?: 0
            val plan = planQueueRebuild(
                remaining = remaining,
                currentTrackId = current,
                idOf = ::buildTrackId,
                livePathOf = { lastQueuedPath[it] },
                cachedPathOf = ::cachedLocalPath,
                fileExists = { java.io.File(it).isFile },
                fallbackStartIndex = fallbackIndex,
            )
            var replaced = false
            runCatching {
                val items = remaining.mapIndexedNotNull { i, s ->
                    newMediaItem(s, buildTrackId(s), plan.paths[i])
                }
                if (items.isEmpty()) return@runCatching
                val scene = QueueResumePolicy.scene(
                    trackId = current,
                    positionMs = TrackWatcher.sampledPositionOf(current),
                    hostPlaying = isHostPlaying(),
                )
                replaced = QueueRebuildResume.rebuild(
                    ops,
                    items,
                    plan.startIndex,
                    scene,
                    schedule = ::scheduleRecheck,
                    observe = { observeQueue(current) },
                )
                Diag.info(
                    TAG,
                    "已从队列移除 ${deadSongs.size} 首不可播曲目，剩 ${items.size} 首" +
                        if (replaced) "（宿主不支持增量删除，整体重建）" else "（宿主既不能增量删除也不能重建）",
                )
            }.onFailure { Diag.warn(TAG, "移除不可播曲目失败：${it.message}") }
            if (replaced) {
                TrackWatcher.dropFromQueue(deadSongs)
            } else {
                Diag.warn(TAG, "宿主未确认移除，保留本地登记队列（${before.size} 首）")
            }
        }
    }

    /** 已缓存音频的本地路径；没有返回 null。 */
    private fun cachedLocalPath(song: Song): String? {
        cachedPathForTest?.let { return it(song) }
        val f = AudioCache.localFileOrNull(song) ?: return null
        return f.absolutePath
    }

    /** 更新队列里的某一项。 */
    private fun updateItem(ctrl: Any, item: Any) = updateItems(ctrl, listOf(item))

    /** 一次更新队列里的多项（宿主接口本来就收数组，合并成一次命令）。 */
    private fun updateItems(ctrl: Any, items: List<Any>) {
        if (items.isEmpty()) return
        updateMediaItemsMethod?.let { m ->
            val paramType = m.parameterTypes[0]
            val arr = java.lang.reflect.Array.newInstance(paramType.componentType, items.size)
            items.forEachIndexed { i, item -> java.lang.reflect.Array.set(arr, i, item) }
            m.invoke(ctrl, arr)
        }
    }

    /**
     * 把「缓存里已经有文件、但宿主队列里还是空壳」的队列项补上地址（见 [QueueBackfillPolicy]）。
     *
     * 预载一批结束后调用。合并成**一次** `updateMediaItems`，不做逐首更新。
     * 逐首判定见 [QueueBackfillPolicy]；这里只负责取数、下发、登记。
     *
     * @return 回填的项数；没有可回填的、或宿主接口不可用时返回 0，绝不抛异常
     */
    internal fun backfillCachedPaths(): Int {
        val songs = runCatching { TrackWatcher.snapshot() }.getOrDefault(emptyList())
        val picked = QueueBackfillPolicy.select(
            songs = songs,
            currentTrackId = TrackWatcher.currentTrackId(),
            registeredPath = { lastQueuedPath[buildTrackId(it)] },
            cachedPath = { cachedLocalPath(it) },
        )
        if (picked.isEmpty()) return 0
        return try {
            val items = picked.mapNotNull { (s, path) -> newMediaItem(s, buildTrackId(s), path) }
            val ctrl = ensureController() ?: return 0
            updateItems(ctrl, items)
            // 下发之后再登记：登记即「宿主正在用的地址」，没发出去就不算
            picked.forEach { (s, path) -> lastQueuedPath[buildTrackId(s)] = path }
            Diag.info(TAG, "队列地址回填 ${items.size} 首（预载后，已缓存但队列里还是空壳）")
            items.size
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            Diag.warn(TAG, "队列地址回填失败（切歌时会现补）：${cause.javaClass.simpleName}: ${cause.message}")
            0
        }
    }

    /**
     * 把宿主队列里**本来就有**的地址登记进来（接管恢复的队列时用，见
     * [cn.spw.kugou.lite.host.TrackWatcher] 的接管逻辑）。
     *
     * ## 为什么要登记
     *
     * [lastQueuedPath] 只记「本进程下发过的地址」。新进程里它是空的，于是恢复的队列
     * 里那些地址完好的项会被当成「插件不知道它有没有地址」：
     *
     * - `appendToQueue` 重建队列时当前曲目的地址会被换成缓存路径或空串；
     * - `removeFromQueue` 剔除不可播曲目后重建，当前曲目的地址同样可能丢；
     * - 回填逻辑会把它们当成「空壳」再发一次 `updateMediaItems`。
     *
     * 以宿主队列里的真实地址为准登记一遍，这些判定才拿得到正确的输入。
     * 已有登记的不覆盖：下发过的地址比恢复出来的更新。
     *
     * @param paths 队列项 id → 地址；空地址不登记
     */
    internal fun registerRestoredPaths(paths: Map<String, String>) {
        for ((id, path) in paths) {
            if (path.isNotBlank()) lastQueuedPath.putIfAbsent(id, path)
        }
    }

    /** 仅测试：读某个队列项登记在案的地址。 */
    internal fun registeredPathForTest(trackId: String): String? = lastQueuedPath[trackId]

    /**
     * 仅测试：清空登记表。它是进程级的，用例之间不清的话，先跑的用例留下的登记
     * 会被后面的用例读到（`registerRestoredPaths` 是「已有登记就不覆盖」）。
     */
    internal fun clearRegisteredPathsForTest() {
        lastQueuedPath.clear()
    }

    /**
     * 切歌后确保新曲目的音频源可用。
     *
     * ## 只更新队列项，不强推播放
     *
     * 宿主自己的切歌流程已经会加载队列里下一项的 path。我们只需要
     * 保证那一项的 path 是有效的本地文件即可。
     *
     * 早期实现在这里又调了 `setPlaybackAudioSource + prepare + play`，
     * 与宿主自己的加载叠加，导致：
     * - 播放几百毫秒后被重置回 0 秒（用户反馈的「抖动」）
     * - 或直接打断播放
     *
     * 所以现在：
     * - path 已正确（命中缓存）→ 什么都不做
     * - path 需要更新 → 只 `updateMediaItems`，让宿主按新 path 加载
     *
     * @param switchSnapshot 检测到切歌那一刻，这一项在宿主队列里的地址（见 [SwitchPathSnapshot]）
     * @param startPlayback 补上地址后要不要起播。接管宿主恢复的队列时传 false：那一项是
     *   空占位，补上地址后要等用户自己点播放，见 [TrackStartPolicy.plan]。默认 true。
     */
    internal fun rebindCurrent(
        song: Song,
        stream: StreamInfo,
        localFile: File?,
        switchSnapshot: SwitchPathSnapshot? = null,
        startPlayback: Boolean = true,
    ): Boolean {
        val ctrl = controller ?: ensureController() ?: return false
        val trackId = buildTrackId(song)
        val path = localFile?.absolutePath
            ?: stream.url.takeIf { it.isNotBlank() }
            ?: run {
                Diag.warn(TAG, "重新绑定失败：既无本地文件也无流地址「${song.title}」")
                return false
            }

        // 切歌发生时，这一项在宿主队列里原本的地址。有没有可用地址决定了下面的启动方式
        //（见 TrackStartPolicy 的注释表格）；是不是空占位、有没有变，还决定封面要管到哪一步。
        //
        // 只认检测到切歌那一刻的快照，不在这里现读 lastQueuedPath：从检测到切歌到走到这里，
        // 后台补齐线程可能刚好把这首下完并登记了有效地址（见 SwitchPathSnapshot 的说明）。
        // 两个判定（启动、封面）同源于这一个值。
        val registeredPath = lastQueuedPath[trackId]
        val previousPath = pathBeforeRebind(switchSnapshot, trackId, registeredPath)
        if (previousPath.isBlank() && !registeredPath.isNullOrBlank()) {
            Diag.info(TAG, "切歌时「${song.title}」还是空占位（事后才登记了地址），按重建处理")
        }
        // 字符串非空不等于地址有效：登记的本地文件可能已经被改名或淘汰（恢复的队列尤其如此），
        // 那时只补 play 只会静音。判定见 switchPathIsUsable。
        val hadValidPath = switchPathIsUsable(previousPath) { java.io.File(it).isFile }

        // 从未写过元数据（writeAt <= 0）按「无记录」交给判定处理
        val writeAt = AudioCache.lastMetadataWriteAt
        val msSinceWrite = if (writeAt <= 0L) null else System.currentTimeMillis() - writeAt
        val action = CoverRefreshPolicy.coverAction(
            pathWasBlank = previousPath.isBlank(),
            pathChanged = previousPath != path,
            msSinceMetadataWrite = msSinceWrite,
        )

        // 文件里有没有封面帧：后面「等不等宿主应用」「重读还是探测」都只看它，只解析一次。
        // 没有本地文件（纯 HTTP 流）无从判断，按没有处理。
        // 按格式判断（ID3 的 APIC / FLAC 的 PICTURE 块）：只认 ID3 的话无损恒为「没有封面」，
        // 而用户曲库几乎全是无损，见 EmbeddedCover。
        val coverRefreshable = localFile != null && EmbeddedCover.hasEmbeddedCover(localFile)
        val startedAt = System.currentTimeMillis()

        return try {
            val item = newMediaItem(song, trackId, path)
            if (item != null) {
                updateItem(ctrl, item)
                lastQueuedPath[trackId] = path
                Diag.info(TAG, "已更新队列项「${song.title}」path=${if (localFile != null) "本地" else "HTTP"}")
            }

            // ---------------------------------------------------------------
            // 地址是从空占位补上的：先等宿主把这条队列项用上，再重建音源。
            //
            // 插件重建音源是「托管加载」：宿主在 onLoaded 回调里跳过封面读取
            // （managed == true 时直接 return），三个子路径都是如此。所以这次的封面
            // 只能由插件自己在重建之后重读，指望不上宿主自读。
            //
            // 等，是为了插件那次重读读得到：refreshCurrentCover() 读的是
            // player.currentMediaItem，宿主处理 updateMediaItems 这条异步命令时才把
            // 新地址换进播放器的当前对象。抢在前面重读，读到的是空占位：重读落空，
            // 还要吃 5 秒冷却。
            //
            // 重建本身不依赖这次等待，所以没有封面可重读就不等（白等只是让起播晚
            // 100–200ms）；没有队列项可等（item == null）时也不等。等待期间切歌则
            // 放弃重建。判定见 CoverRefreshPolicy.shouldWaitForHostApply 与 CoverRefreshGate，
            // 阻塞等待见 CoverRefreshWaiter。
            // ---------------------------------------------------------------
            if (
                CoverRefreshPolicy.shouldWaitForHostApply(
                    itemSent = item != null,
                    action = action,
                    coverRefreshable = coverRefreshable,
                )
            ) {
                val waitStartedAt = System.currentTimeMillis()
                val outcome = CoverRefreshWaiter().await(
                    trackId = trackId,
                    expectedPath = path,
                    now = { System.currentTimeMillis() },
                    sleep = { Thread.sleep(it) },
                    read = { TrackWatcher.readIdentityFromQueueState() },
                )
                if (outcome == CoverRefreshWaiter.Outcome.SWITCHED_AWAY) {
                    Diag.info(TAG, "重建前已切歌，放弃重建「${song.title}」")
                    return false
                }
                // gate 要连续两次匹配才放行，所以无论哪种结果都至少等过一个轮询周期
                val waitedMs = System.currentTimeMillis() - waitStartedAt
                val timedOut = if (outcome == CoverRefreshWaiter.Outcome.TIMED_OUT) "（超时，照常重建）" else ""
                Diag.info(TAG, "等待宿主应用队列项 ${waitedMs}ms「${song.title}」$timedOut")
            }

            // 重建之前确认宿主还停在这一首上（走没走过上面的等待都查，见 switchedAway）：
            // 从「检测到切歌」走到这里过了预取歌词、取流、下载，慢的时候好几秒，
            // 用户可能已经点了别的歌 —— 这时再重建音源，等于把用户刚点的那首顶掉。
            // 读不到当前曲目不算切走，照常重建。
            if (switchedAway(TrackWatcher.currentTrackId(), trackId)) {
                Diag.info(TAG, "重建前已切歌，放弃重建「${song.title}」")
                return false
            }

            // ---------------------------------------------------------------
            // 关键修复：updateMediaItems 只改元数据，**不会启动播放**。
            //
            // 真机证据（2026-11-14 21:09）：点「下一首」后这里只更新了队列项，
            // 播放栏停在 ♪ 占位、▶ 未播放、进度 0 秒。宿主的 next() 只移动索引，
            // 不会因为队列项的 path 变成有效文件就自动加载音频。
            //
            // 参考实现 Salt-Extend-Online 的 SaltPlaybackStartBindings 同样在
            // 加载完成后补一次 play()，印证这是宿主侧共性行为。
            // ---------------------------------------------------------------
            ensurePlaying(ctrl, song, trackId, path, hadValidPath, startPlayback)

            // 重建/补 play 之后的封面动作（判定见 CoverRefreshPolicy.followUp）：
            // - 重建了音源 → 托管加载，宿主不读封面：立刻由插件重读；
            // - 只换了地址 / 刚写过元数据 → 宿主可能自己读到：走探针，确实没有才兜底重读；
            // - 文件没有封面帧 → 什么都不做，重读也读不出图，只会多一次过渡动画。
            when (CoverRefreshPolicy.followUp(action, coverRefreshable)) {
                CoverRefreshPolicy.FollowUp.REFRESH_NOW ->
                    requestCoverRefresh(
                        ctrl, song, trackId,
                        what = "重建音源后重读封面",
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    )
                CoverRefreshPolicy.FollowUp.PROBE -> scheduleCoverEnsure(ctrl, song, trackId)
                CoverRefreshPolicy.FollowUp.NOTHING -> Unit
            }
            true
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            Diag.warn(TAG, "更新队列项失败：${cause.javaClass.simpleName}: ${cause.message}")
            false
        }
    }

    /**
     * 探针：只在宿主确实没有封面时，才请它重读一次。
     *
     * ## 为什么不能每次切歌都重读
     *
     * 宿主 1.20.0 反汇编查实（2026-12-05）：`refreshCurrentCover()` →
     * `updateImageBitmap` → `PlaybackMonitorKt.updateImageBitmap(monitor, owner, key)`
     * → `mutableImageBitmap.tryEmit(PlaybackCoverContent(key, owner))`。
     * **每重读一次，就向 UI 发一条新的封面内容，UI 因此播一次「切歌」过渡动画。**
     * 宿主已经有封面时再重读，只会多一次动画。
     *
     * ## 探针只管「宿主可能自己读到」的情形
     *
     * 宿主只在**非托管加载**时自己读封面：`PlaybackService$onPlayerSet$1.onLoaded` →
     * `lyricsLoader.onLoaded(item, managed)` → 协程里
     * `applyReplayGain(item); if (managed) return; updateImageBitmap(item); updateJMTC(item)`。
     * 普通切歌（宿主自己选的队列项）是非托管加载，它会自读；只换地址时
     * （`updateCurrentPlayerMediaItem` 只换对象不重载）则不会。所以地址变了、或近期
     * 写过元数据这两类不立刻重读，先探测。
     *
     * 插件重建音源是**托管加载**（`MusicVideoAudioSwitcher` 的三个子路径键都匹配），
     * 宿主不读封面 —— 那条路不走探针，重建之后由 [rebindCurrent] 直接重读
     * （见 [CoverRefreshPolicy.followUp]）。
     *
     * ## 探测什么、什么时候重读
     *
     * `updateImageBitmap` 读不到图时把 `PlaybackService.imageBitmapOwner` 置为 null，
     * 读到时非空 —— 这就是「宿主当前有没有封面」，见 [hostHasNoCover]。
     * 补 play 之后不立刻下结论，按 [CoverEnsurePlan] 的时间表探测
     * （[ENSURE_FIRST_CHECK_MS] 探第一次，[ENSURE_DEADLINE_MS] 探第二次，只探两次）：
     * 宿主已有封面 → 结束；连续两次都没有 → 重读一次；期间切歌 → 静默结束。
     *
     * 探测跑在 [delayedPlayExecutor] 上。
     */
    private fun scheduleCoverEnsure(ctrl: Any, song: Song, trackId: String) {
        val startedAt = System.currentTimeMillis()

        fun check(plannedElapsedMs: Long) {
            val elapsedMs = System.currentTimeMillis() - startedAt
            // 用计划时刻作下限：最后一次探测的计划时刻就是截止点。系统时钟的读数可能
            // 比执行器的计时差一两毫秒，不给下限的话这次会判成「继续等」，而后面已经
            // 没有探测了，「到截止重读」就落空了。
            val decision = CoverEnsurePlan.decide(
                elapsedMs = maxOf(elapsedMs, plannedElapsedMs),
                hostHasNoCover = hostHasNoCover(ctrl),
                sameTrack = TrackWatcher.currentTrackId() == trackId,
            )
            when (decision) {
                CoverEnsurePlan.Decision.SATISFIED ->
                    Diag.info(TAG, "宿主已有封面，无需重读「${song.title}」（${elapsedMs} ms）")
                CoverEnsurePlan.Decision.REFRESH ->
                    requestCoverRefresh(ctrl, song, trackId, what = "封面兜底重读", elapsedMs = elapsedMs)
                // 已切歌：这一轮是给旧曲目排的，什么都不做
                CoverEnsurePlan.Decision.CANCEL -> Unit
                CoverEnsurePlan.Decision.WAIT -> try {
                    delayedPlayExecutor.schedule(
                        { check(plannedElapsedMs + ENSURE_POLL_MS) },
                        ENSURE_POLL_MS,
                        java.util.concurrent.TimeUnit.MILLISECONDS,
                    )
                } catch (e: Exception) {
                    Diag.warn(TAG, "调度封面探测失败「${song.title}」：${e.message}")
                }
            }
        }

        try {
            delayedPlayExecutor.schedule(
                { check(ENSURE_FIRST_CHECK_MS) },
                ENSURE_FIRST_CHECK_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
        } catch (e: Exception) {
            Diag.warn(TAG, "调度封面探测失败「${song.title}」：${e.message}")
        }
    }

    /**
     * 请宿主重读封面：冷却放行后，照旧经 EDT 调宿主的 `refreshCurrentCover()`。
     *
     * 两种来由共用这一条路：重建音源之后（托管加载，宿主不读封面，必须由插件读）
     * 与探针发现宿主确实没有封面。冷却沿用 [CoverRefreshPolicy.Cooldown]：同一首
     * 5 秒内只重读一次，避免宿主状态抖动时反复重解码、反复播过渡动画。
     *
     * @param what 日志里说明这次重读的来由，便于真机分类
     * @param elapsedMs 日志用的耗时
     */
    private fun requestCoverRefresh(ctrl: Any, song: Song, trackId: String, what: String, elapsedMs: Long) {
        val refresh = refreshCoverMethod ?: return
        if (!coverCooldown.shouldRefresh(trackId, System.currentTimeMillis())) {
            Diag.info(TAG, "${what}跳过（同一首冷却中）「${song.title}」")
            return
        }
        runCatching {
            javax.swing.SwingUtilities.invokeLater {
                runCatching {
                    refresh.invoke(ctrl)
                    Diag.info(TAG, "${what}「${song.title}」（${elapsedMs} ms）")
                }.onFailure {
                    Diag.warn(TAG, "刷新封面失败（不影响播放）：${it.message}")
                }
            }
        }.onFailure {
            Diag.warn(TAG, "投递封面刷新失败：${it.message}")
        }
    }

    /**
     * 宿主当前**有没有封面**：`true` = 没有，`false` = 有，`null` = 读不到状态。
     *
     * 宿主 1.20.0 反汇编查实：`updateImageBitmap` 读不到图时把
     * `PlaybackService.imageBitmapOwner`（private volatile，`RefCountedImageBitmap`）
     * 置为 null，读到时非空。所以这个字段是不是 null，就是「宿主当前有没有封面」。
     *
     * 服务对象的取法：插件手里的控制器是 `PlaybackController.INSTANCE`，它的
     * `getService$…()` 返回 `PlaybackService`。方法名后缀会随版本变，所以按
     * 「前缀 getService + 无参 + 返回 PlaybackService」解析；取不到再退回控制器里
     * 类型为 `PlaybackService` 的字段。
     *
     * 句柄解析成功才缓存（R21）；**失败不缓存**（R22），返回 null 并只警告一次 ——
     * 调用方把 null 按「无封面」处理，到截止会兜底重读，不会因为读不到状态就不重读。
     */
    private fun hostHasNoCover(ctrl: Any): Boolean? {
        try {
            val service = hostService(ctrl)
            if (service == null) {
                // 方法/字段都没找到，或找到了但此刻返回的是空
                reportCoverStateFailure("取不到宿主的 PlaybackService")
                return null
            }
            val ownerField = coverOwnerFieldOf(service)
            if (ownerField == null) {
                reportCoverStateFailure("PlaybackService 上找不到 imageBitmapOwner 字段")
                return null
            }
            return ownerField.get(service) == null
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            reportCoverStateFailure("${cause.javaClass.simpleName}: ${cause.message}")
            return null
        }
    }

    /** 取宿主的 `PlaybackService`；两条路都取不到返回 null（异常上抛给调用方统一报告）。 */
    private fun hostService(ctrl: Any): Any? {
        hostServiceGetter?.let { return it.invoke(ctrl) }
        hostServiceField?.let { return it.get(ctrl) }
        ctrl.javaClass.methods.firstOrNull {
            it.name.startsWith("getService") && it.parameterCount == 0 &&
                it.returnType.name.endsWith(".PlaybackService")
        }?.let { m ->
            m.isAccessible = true
            hostServiceGetter = m
            return m.invoke(ctrl)
        }
        ctrl.javaClass.declaredFields.firstOrNull {
            it.type.name == "com.xuncorp.voxzen.service.PlaybackService"
        }?.let { f ->
            f.isAccessible = true
            hostServiceField = f
            return f.get(ctrl)
        }
        return null
    }

    /** 取 `PlaybackService` 里的 `imageBitmapOwner`；找不到返回 null。 */
    private fun coverOwnerFieldOf(service: Any): java.lang.reflect.Field? {
        val cls = service.javaClass
        if (coverOwnerField != null && coverOwnerFieldClass === cls) return coverOwnerField
        val found = cls.declaredFields.firstOrNull { it.name == "imageBitmapOwner" }
            // 字段名被混淆时退回按类型找
            ?: cls.declaredFields.firstOrNull { it.type.name.endsWith("RefCountedImageBitmap") }
            ?: return null
        found.isAccessible = true
        coverOwnerField = found
        coverOwnerFieldClass = cls
        return found
    }

    /** 「读不到宿主封面状态」只警告一次，免得每轮探测刷屏。 */
    private fun reportCoverStateFailure(reason: String) {
        if (coverStateFailureReported) return
        coverStateFailureReported = true
        Diag.warn(TAG, "读不到宿主封面状态，按无封面兜底：$reason")
    }

    /**
     * 切歌后确保音频真的开始播放。
     *
     * 分两种动作（判定见 [TrackStartPolicy]）：
     * - [TrackStartPolicy.Action.RebindAndPlay]：path 之前是空占位，
     *   宿主加载必然失败 → 重建音频源 + prepare + play；
     * - [TrackStartPolicy.Action.PlayOnly]：path 一直有效，宿主已加载 →
     *   只补 play()，避免重复加载导致「播 0.3 秒跳回 0 秒」的抖动。
     *
     * 同一曲目有冷却（3 秒）防止宿主状态抖动时反复打断刚起的播放。
     *
     * @param startPlayback 补上地址后要不要起播；false = 只换源并 prepare，等用户点播放
     *   （接管恢复的队列）。步骤见 [TrackStartPolicy.plan]。
     */
    private fun ensurePlaying(
        ctrl: Any,
        song: Song,
        trackId: String,
        path: String,
        hadValidPath: Boolean,
        startPlayback: Boolean = true,
    ) {
        val action = TrackStartPolicy.decide(hadValidPath, hasPlayablePath = path.isNotBlank())
        if (action == TrackStartPolicy.Action.None) return
        if (!startCooldown.shouldStart(trackId, System.currentTimeMillis())) {
            Diag.info(TAG, "跳过重复启动「${song.title}」（同一首冷却中）")
            return
        }
        // 步骤由 TrackStartPolicy.plan 显式给出，调用方不再自己拍板 ——
        // 用户反馈「有缓存的歌会加载 2 次」就是这里多做了一次 prepare()：
        // 宿主切到该曲目时已经加载过（path 一直有效），再 prepare 等于重载。
        val plan = TrackStartPolicy.plan(action, startPlayback)
        runCatching {
            if (plan.rebuildSource) {
                pauseMethod?.invoke(ctrl)
                // 最后一个实参是宿主的 playWhenReady：传 false 时宿主只会在播则暂停，绝不会起播
                setAudioSourceMethod?.invoke(ctrl, trackId, path, 0L, plan.play)
            }
            if (plan.prepare) prepareMethod?.invoke(ctrl)
            if (plan.play) playMethod?.invoke(ctrl)
        }.onFailure {
            Diag.warn(TAG, "启动播放失败「${song.title}」：${it.message}")
        }

        if (plan.rebuildSource) {
            if (plan.play) {
                Diag.info(TAG, "已重建音频源并播放「${song.title}」")
            } else {
                Diag.info(TAG, "已为队列项重建音频源，等用户点播放「${song.title}」")
            }
        } else if (plan.play) {
            Diag.info(TAG, "已补启动播放「${song.title}」（宿主已加载，只补 play 不 prepare）")
        }
        // 两条路径都要补 play（2026-12-05 修正）：
        // 起初只给 RebindAndPlay 补，但用户随后报「肯定」也卡住 —— 日志显示它走的是
        // PlayOnly（「已补启动播放…只补 play 不 prepare」）且没有补 play 记录。
        // 说明单次 play() 在宿主正在切索引/刚从暂停恢复时同样会被吞。
        // 差别只在延迟起点：PlayOnly 无换源，200ms 起；RebindAndPlay 要等异步加载，400ms 起。
        // 不起播的（接管恢复的队列）什么都不补：补 play 就是在用户没点播放时把歌放出来。
        if (plan.play) {
            scheduleDelayedPlay(ctrl, song, trackId, action, path)
        }
    }

    /**
     * 问宿主「现在在不在播放」。
     *
     * 宿主 1.20.0 起有 `WorkshopApi.playback.isPlaying()`（@SinceApi 1.20.0 / dev24）。
     * 老宿主没有这个方法 —— 但那不是问题：插件编译期已依赖 dev25，方法一定存在；
     * 真正的风险是宿主运行时版本更老、抛 AbstractMethodError/NoSuchMethodError，
     * 所以这里 runCatching 兜住，返回 null 表示「状态未知」，由 [shouldDelayedPlay]
     * 按「未知则补」处理，不会因为查不到就放弃补 play。
     */
    private fun queryIsPlaying(): Boolean? = runCatching {
        com.xuncorp.spw.workshop.api.WorkshopApi.playback.isPlaying()
    }.getOrNull()

    /**
     * 重建音频源之后补 play（延迟、有次数上限）。
     *
     * ## 为什么需要
     *
     * setAudioSource 更换音频源后，宿主需要**异步**加载新文件；同一个同步块里
     * 紧接着的 play() 可能落在「源切换中」的空档被丢弃。表现：曲目已加载、
     * 播放栏显示该曲，但进度条不动。用户手动切到别的歌再切回来能恢复，
     * 因为那次走的是 PlayOnly（只补 play）。
     *
     * ## 为什么是「延迟补」而不是等回调
     *
     * PlaybackBridge 只反射到 7 个动作方法（setAudioSource/prepare/play/pause/
     * updateMediaItems/setQueueList/refreshCover），**没有 onLoaded 之类的监听器
     * 注册口**可挂。所以只能用定时补 play 近似「加载完成后再播」。
     *
     * ## 次数与间隔
     *
     * 最多 [TRACK_START_MAX_DELAYED_PLAYS] 次，间隔递增（400ms → 800ms）。
     * 补完仍不播说明宿主真出问题，继续打扰只会制造更多杂音。
     */
    private fun scheduleDelayedPlay(
        ctrl: Any,
        song: Song,
        trackId: String,
        action: TrackStartPolicy.Action,
        path: String,
    ) {
        if (!trackStartNeedsDelayedPlay(action)) return
        val play = playMethod ?: return
        repeat(TRACK_START_MAX_DELAYED_PLAYS) { i ->
            val delayMs = trackStartDelayedPlayDelay(i + 1, action)
            val scheduledFor = trackId
            try {
                delayedPlayExecutor.schedule({
                    // 补之前先确认「要不要补」：已切歌不补、宿主已在播不补、
                    // 未播或状态未知才补。详见 [shouldDelayedPlay] / [decideDelayedPlay]。
                    val sameTrack = TrackWatcher.currentTrackId() == scheduledFor
                    val isPlaying = queryIsPlaying()
                    when (decideDelayedPlay(isPlaying, sameTrack, i + 1 == TRACK_START_MAX_DELAYED_PLAYS, action)) {
                        DelayedPlayDecision.SKIP -> {
                            if (!sameTrack) {
                                Diag.info(TAG, "延迟补 play 取消（已切歌）「${song.title}」")
                            } else {
                                Diag.info(TAG, "延迟补 play 跳过（宿主已在播放）「${song.title}」")
                            }
                        }

                        DelayedPlayDecision.PLAY ->
                            runCatching { play.invoke(ctrl) }
                                .onSuccess { Diag.info(TAG, "延迟补 play（第 ${i + 1} 次，${delayMs}ms）「${song.title}」") }
                                .onFailure { Diag.warn(TAG, "延迟补 play 失败「${song.title}」：${it.message}") }

                        // 兜底升级（判定见 [decideDelayedPlay]）：只补 play 到最后一次，宿主手里
                        // 仍没有加载好的音频。这里直接重建，不走 [ensurePlaying] —— 它的 3 秒
                        // 冷却已经被这次切歌占住，会被「跳过重复启动」拦下；也不给它再排延迟补 play，
                        // 免得兜底自己又递归出一轮。
                        DelayedPlayDecision.REBUILD ->
                            runCatching {
                                pauseMethod?.invoke(ctrl)
                                setAudioSourceMethod?.invoke(ctrl, trackId, path, 0L, true)
                                prepareMethod?.invoke(ctrl)
                                play.invoke(ctrl)
                            }.onSuccess {
                                Diag.warn(TAG, "补 play 无效，改为重建音源「${song.title}」")
                            }.onFailure {
                                Diag.warn(TAG, "兜底重建音源失败「${song.title}」：${it.message}")
                            }
                    }
                }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                Diag.warn(TAG, "调度延迟补 play 失败「${song.title}」：${e.message}")
            }
        }
    }

    /**
     * 生成稳定的曲目 id。
     *
     * 网易云插件用 `netease-<数字 id>` 这种带前缀的形式，宿主内部似乎会按 id
     * 判断曲目归属。这里用 `kugou-<hash 或 albumAudioId>` 保持同样风格。
     * 前缀还能避免与宿主本地曲库的 id 撞车。
     */
    private fun buildTrackId(song: Song): String {
        val raw = song.hash.ifBlank { song.albumAudioId }
        return "kugou-$raw"
    }

    /**
     * 当前播放的曲目是否属于 [songs] 这批。
     *
     * 供详情页判断「用户是否正在播这个歌单」—— 只有是的时候才该在
     * 翻页加载后同步宿主播放队列，否则浏览歌单会打断正在播的别的歌。
     */
    fun isPlayingFrom(songs: List<Song>): Boolean {
        val cur = TrackWatcher.currentTrackId()
        if (cur.isBlank()) return false
        return songs.any { buildTrackId(it) == cur }
    }

    /**
     * ②音量：把已缓存的 PlaybackController 实例借给 AMLL 外部播放源做 setVolume 转发。
     *
     * 为什么不直接把 controller 设为 public：桥的控制器句柄有自己的生命周期
     * （ensureController 失败返回 null、切歌时可能重建），外部只读借用即可；
     * 为测试与降级留 null 出口（宿主未就绪时 AMLL 侧记日志降级，R22）。
     *
     * 2026-12-18 修复：原实现只返回缓存的 `controller`，从不触发 `ensureController()`。
     * 启动后还没播过歌时缓存必为 null，用户第一次在 AMLL 页按播放键全部落进
     * 「转发 play 失败：控制器未就绪或方法缺失」DEBUG（真机 2026-12-18）。现在借用时
     * 懒解析一次；解析失败（宿主未就绪/方法暂缺）仍返回 null，下次调用再试即可恢复。
     */
    fun volumeForwarder(): Any? = runCatching { controller ?: ensureController() }.getOrNull()

    // ---------------------------------------------------------------- 反射

    private fun ensureController(): Any? {
        // 仅测试：假控制器也走下面同一套方法解析 —— 用例里断言的「没有调 prepare」才是对真的
        // prepare() 句柄说的，不然有人把它加回来，假控制器上也看不见
        controllerForTest?.let { return resolveControllerMethods(it, cache = false) }
        controller?.let { return it }

        val ctrl = try {
            val type = Class.forName(CONTROLLER_CLASS, true, javaClass.classLoader)
            // Kotlin object：INSTANCE 静态字段
            val instanceField = type.getDeclaredField("INSTANCE").apply { isAccessible = true }
            instanceField.get(null)
        } catch (e: Throwable) {
            Diag.warn(TAG, "找不到 PlaybackController：${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        return resolveControllerMethods(ctrl, cache = true)
    }

    /**
     * 在控制器上按名字解析要用到的方法并记下来；找不到 `prepare()` / `play()` 返回 null。
     *
     * @param cache true = 把控制器缓存成进程级的那一个（真宿主）；假控制器不缓存，只解析它的方法
     */
    private fun resolveControllerMethods(ctrl: Any, cache: Boolean): Any? {
        val queueList = ctrl.javaClass.methods.firstOrNull {
            it.name == "setPlaybackQueue" && it.parameterCount == 2
        }
        queueList?.isAccessible = true

        val updateItems = ctrl.javaClass.methods.firstOrNull {
            it.name == "updateMediaItems" && it.parameterCount == 1 &&
                it.parameterTypes[0].isArray
        }
        updateItems?.isAccessible = true

        val setSource = ctrl.javaClass.methods.firstOrNull {
            it.name == "setPlaybackAudioSource" && it.parameterCount == 4
        }
        setSource?.isAccessible = true

        // 封面重读：宿主只在非托管加载时自己读封面；插件重建音源是托管加载，
        // 宿主不读，所以要自己补一次（见 requestCoverRefresh）；其余情形先探测、
        // 宿主确实没有封面才补（见 scheduleCoverEnsure）。宿主每收到一次重读都会
        // 播一次过渡动画，所以不能每次切歌都调。
        val refreshCover = ctrl.javaClass.methods.firstOrNull {
            it.name == "refreshCurrentCover" && it.parameterCount == 0
        }
        refreshCover?.isAccessible = true
        refreshCoverMethod = refreshCover

        val pause = ctrl.javaClass.methods.firstOrNull {
            it.name == "pause" && it.parameterCount == 0
        }
        val prepare = ctrl.javaClass.methods.firstOrNull {
            it.name == "prepare" && it.parameterCount == 0
        }
        val play = ctrl.javaClass.methods.firstOrNull {
            it.name == "play" && it.parameterCount == 0
        }
        if (prepare == null || play == null) {
            Diag.warn(TAG, "PlaybackController 上找不到 prepare()/play()")
            return null
        }
        pause?.isAccessible = true
        prepare.isAccessible = true
        play.isAccessible = true

        updateMediaItemsMethod = updateItems
        setAudioSourceMethod = setSource
        setQueueList = queueList
        pauseMethod = pause
        prepareMethod = prepare
        playMethod = play
        if (cache) controller = ctrl

        // 换队列要用的两个动作单独报出来：真机上排查「剔除后歌被按停」「重建后没 seek 回去」先看这两项
        val queueOps = HostQueueOps(ctrl)
        Diag.info(
            TAG,
            "已解析播放控制器：setPlaybackAudioSource=${setSource != null} " +
                "updateMediaItems=${updateItems != null} pause=${pause != null} " +
                "refreshCurrentCover=${refreshCover != null} " +
                "removeMediaItems=${queueOps.canRemoveIncrementally} seekTo=${queueOps.canSeek} " +
                "addToPlayNext=${queueOps.canAppendToQueue}",
        )
        return ctrl
    }

    /**
     * 构造 `PiscesMediaItem`。
     *
     * ## 六个参数的语义（从常量池里的 toString 模板确认）
     *
     * ```
     * PiscesMediaItem(id='.', title='.', artist='.', album='.', albumArtist='.', path='.')
     * ```
     *
     * 六个字段依次是：**id / title / artist / album / albumArtist / path**。
     * 第 6 位 `path` 放音频地址。
     *
     * ## 为什么 artist 槽位传歌手而不是 trackId
     *
     * 早期为了迎合 `MusicVideoAudioSourceRegistry.matches` 的比对位置，
     * 曾把 trackId 塞进 artist 槽，结果播放栏副标题直接显示出 `967249675`
     * 这种内部 id —— UI 读的就是 artist 位。
     *
     * 现在的正确路径是 `setPlaybackAudioSource(trackId, path, ...)`，
     * trackId 通过**参数**单独传给宿主，不需要污染 artist 字段。
     */
    private fun newMediaItem(song: Song, trackId: String, path: String): Any? {
        mediaItemFactoryForTest?.let { return it(song, trackId, path) }
        val ctor = mediaItemCtor ?: run {
            val c = try {
                Class.forName(MEDIA_ITEM_CLASS, true, javaClass.classLoader)
                    .getDeclaredConstructor(
                        String::class.java, String::class.java, String::class.java,
                        String::class.java, String::class.java, String::class.java,
                    )
            } catch (e: Throwable) {
                Diag.warn(TAG, "找不到 PiscesMediaItem 六参构造器：${e.message}")
                return null
            }
            c.isAccessible = true
            mediaItemCtor = c
            c
        }

        return ctor.newInstance(
            trackId,                    // 1 id
            song.title,                 // 2 标题
            song.singer,                // 3 歌手（UI 显示副标题用这里）
            song.albumName ?: "",       // 4 专辑
            song.singer,                // 5 专辑艺术家
            path,                       // 6 path ← 音频地址（队列里可为空，切歌时补）
        )
    }
}
