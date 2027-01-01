package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.Id3CoverWriter
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.SidecarManager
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

    /** 接管没有成功（多半是宿主的队列还没恢复出来）时，同一首隔多久再认一次。 */
    private const val TAKEOVER_RETRY_MS = 5_000L

    /** 边车启动失败后的冷却（见 [ensureSidecar]）。 */
    private const val SIDECAR_RETRY_MS = 30_000L

    /**
     * 同一首歌的重绑冷却时间。
     *
     * 宿主可能在切歌瞬间多次上报同一个 id（内部状态抖动、快速连点等）。
     * 每次重绑都要取流 + 可能下载 + prepare/play，重复执行会卡顿，
     * 也可能打断刚开始的播放。30 秒足够覆盖这些抖动。
     */

    /** 记录每首歌最近一次绑定的时间戳（id → ms）。 */
    private val lastBoundAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 轮询执行器。**每次 [start] 新建一个**，不再是一个 `val`。
     *
     * 执行器一旦 shutdown 就不能再提交任务。以前它只建一次，[stop] 之后再 [start]
     * 直接抛 `RejectedExecutionException`（BugProbeTest probe13 锁了很久的缺陷）。
     * 以前监听只在点歌后启动、进程退出前只停一次，所以没暴露；现在插件一启动就起
     * 监听，停用再启用就是 stop 之后再 start，必须能重来。
     * 只在 [start] / [stop] 的同步块里读写。
     */
    private var executor: java.util.concurrent.ExecutorService? = null

    /**
     * 循环代际：每启动一次加一，停止时也加一。
     *
     * 只换执行器还不够。[start] 原先只看 [running]：旧一代循环正卡在一次很长的处理里
     * （下载、重建音源）时 stop 再 start，[running] 又变回 true，旧循环醒来后会接着
     * 轮询 —— 两个循环并存，每次切歌处理两遍。所以每个循环记住自己出生时的代际，
     * 醒来发现对不上就退出（判定见 [watchLoopAlive]）。
     */
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var running = false

    /** 上次处理过的曲目 id，用于判断是否真的切歌了。 */
    private val lastHandled = AtomicReference<String?>(null)
    /** 同曲早退日志去重：最近一次已记过「跳过绑定」的曲目 id（单线程轮询访问）。 */
    private var skipLoggedFor: String? = null
    /** 「切到未知曲目」日志去重：同一首只记一次（单线程轮询访问）。 */
    private var unknownLoggedFor: String? = null

    /** 点歌交接：登记新队列之后、宿主真正换过去之前，按住被取代的旧曲目（见 [PickHandover]）。 */
    private val pickHandover = PickHandover()

    /**
     * 点歌流程正把哪首歌交给宿主（建队 → 登记之间）；null = 没有。见 [duringPick]。
     *
     * 只是一个 volatile 的曲目 id：点歌流程在 ApiExec 线程上，监听在轮询线程上。
     */
    private val pickHold = AtomicReference<String?>(null)

    /**
     * 接管恢复的队列里，还缺可上报 id 的曲目（id 集合）。每首补一次，补过就移出；
     * 点歌换队列、停止监听时清空。见 [scheduleEnrich]。
     */
    private val enrichPending: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * 补全在途的曲目（id 集合）：补全任务已经排上去、还没跑完（2026-12-12，交接文档三轮 N2）。
     *
     * 真机 21:27:22：「已为恢复的曲目补全信息」和「播放历史上报跳过（无有效 mixsongid，本会话不再尝试）」
     * 出现在同一毫秒。成因：补全任务和上报任务排在同一条单线程上，补全在途时到来的采样看到
     * 「已不在待补名单里」，就按当时还是空的 id 排了一个上报任务在后面；它轮到时把这首标成跳过。
     * 所以在途期间采样什么都不排，见 [feedListenReporter]。
     */
    // 2026-12-17（P4，(a)）：在途标记带上所属代际。旧会话的补全任务在 finally 里只能摘掉自己那一代，
    // 否则「停用→立刻启用→重新接管同一首」时，旧任务结束会把新会话刚加上的在途标记误删 → 新会话漏报。
    private val enrichInFlight: MutableMap<String, Int> = java.util.concurrent.ConcurrentHashMap()

    /**
     * 本次会话里试着取过歌词的曲目（每首一次，交接文档三轮 N3）。
     * 接管恢复的队列之后每轮轮询都会看一眼当前曲目有没有歌词，没有这张名单就会反复打接口。
     */
    private val lyricsTried: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 仅测试：替换「按歌名歌手搜曲目」；null = 走 `KugouApi.search`。 */
    @Volatile
    internal var enrichSearchForTest: ((String) -> List<Song>)? = null

    // ------------------------------------------------------------ 仅测试用的观察点

    /** 每轮轮询开始前调用（在轮询线程上）；null = 不挂钩。 */
    @Volatile
    internal var loopIterationHookForTest: (() -> Unit)? = null

    /**
     * 接管那一步「确认监听还活着」之后、提交登记之前调用（在轮询线程上）；null = 不挂钩（2026-12-13）。
     * 用例靠它把那一轮停在这里，让 stop() 插进这两个动作之间。
     */
    @Volatile
    internal var takeoverCommitHookForTest: (() -> Unit)? = null

    /** 已经跑起来过的循环的代际。 */
    internal val startedLoopGenerationsForTest: MutableSet<Int> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 已经退出的循环的代际。 */
    internal val endedLoopGenerationsForTest: MutableSet<Int> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    private val pollCounterForTest = java.util.concurrent.atomic.AtomicInteger(0)

    /** 轮询间隔（毫秒），测试里算等待时间用。 */
    internal const val POLL_MS_FOR_TEST = POLL_MS

    internal fun pollCountForTest(): Int = pollCounterForTest.get()

    internal fun loopGenerationForTest(): Int = generation.get()

    internal fun lastUnknownForTest(): String? = unknownLoggedFor

    /** 「切到未知曲目」这条日志累计打了几次：只增不清，用例里取前后差（验证同一首只记一次）。 */
    private val unknownLogCount = java.util.concurrent.atomic.AtomicInteger()

    /** 仅测试：见 [unknownLogCount]。 */
    internal fun unknownLogCountForTest(): Int = unknownLogCount.get()

    /** 「播放历史上报未确认成功」这条日志累计打了几次（2026-12-13）：只增不清，用例里取前后差。 */
    private val unconfirmedLogCount = java.util.concurrent.atomic.AtomicInteger()

    /** 仅测试：见 [unconfirmedLogCount]。 */
    internal fun unconfirmedLogCountForTest(): Int = unconfirmedLogCount.get()

    internal fun currentHandledForTest(): String? = lastHandled.get()

    /**
     * 「重启接管」总开关（交接文档 九-11）。
     *
     * 开着（默认）时：插件一启动就起切歌监听；监听发现宿主当前曲目是我们的、而本进程
     * 还没登记过任何队列，就把宿主自己恢复出来的队列接管过来（见 [tryTakeover]）。
     *
     * 关着时回到旧行为：监听只在点歌后启动，恢复的队列不接管。接管只在单测里验证过
     * 没上真机，接手的人真机上要是发现问题，先把它置为 false 再查。
     */
    @Volatile
    internal var takeoverEnabled: Boolean = true

    /**
     * 本进程是否已经登记过队列（点歌建队、追加、接管任一发生后为 true）。
     *
     * 接管只发生在「还一次都没登记过」的时候：登记过就说明这支队列是插件自己建的，
     * 再出现不认识的曲目不是「重启后恢复的」，不该去读整条宿主队列。
     */
    @Volatile
    private var queueRegistered = false

    /**
     * 接管之后，当前曲目还是没有可用地址、等着补的那一首；null = 没有。
     *
     * 补上（或放弃、切走、停止）后清掉。它与 [streamRetry] 配合：补不上就登记重试，
     * 到点再补，而不是像普通切歌那样只试这一次。
     */
    @Volatile
    private var restoredPendingId: String? = null

    /** 「恢复的队列项还没补上地址」只记一次的那一首。 */
    private var restoredLoggedFor: String? = null

    /** 上一次尝试接管的是哪首、什么时候（同一首不反复读整条宿主队列）。 */
    private var takeoverTriedFor: String? = null
    private var takeoverTriedAtMs = 0L

    /** 「为什么不接管」只记一次的那一首。 */
    private var takeoverFailLoggedFor: String? = null

    /** 边车启动失败后，这个时刻之前不再重试（免得每次切歌都解压一遍原生库）。 */
    @Volatile
    private var sidecarRetryNotBeforeMs = 0L

    /** 仅测试：用桩替换宿主队列状态的读取；null = 走真实反射。 */
    @Volatile
    internal var queueStateOverrideForTest: (() -> Pair<List<*>?, Any>?)? = null

    /** 仅测试：接管恢复的队列时要补地址的话，用这个替换真实的取流与绑定。返回是否补上。 */
    @Volatile
    internal var restoredFillForTest: ((Song, String, Boolean) -> Boolean)? = null

    /** 仅测试：桩掉「宿主现在在不在播」；null = 真问宿主。 */
    @Volatile
    internal var hostPlayingOverrideForTest: (() -> Boolean?)? = null

    /** 仅测试：桩掉 [ensureSidecar]（边车能不能起来）；null = 真起。 */
    @Volatile
    internal var ensureSidecarForTest: (() -> Boolean)? = null

    /** 仅测试：桩掉 [sidecarAvailable]（边车此刻可不可用）；null = 真判。 */
    @Volatile
    internal var sidecarAvailableForTest: (() -> Boolean)? = null

    // ------------------------------------------------- 仅测试：切歌处理里的阻塞点（2026-12-12，三轮）
    //
    // 切歌处理会取流、取词、下载、绑宿主，单测里既不能连网也不能碰宿主。下面这些桩把每一步换掉，
    // 让「阻塞过之后监听停了就不再动宿主」这类时序可以用闸门卡住来测（见 TrackWatcherStopDuringBlockTest）。
    // 全部是 null = 走真实调用。

    /** 仅测试：桩掉「边车此刻在不在跑」；null = 真判。 */
    @Volatile
    internal var sidecarRunningForTest: (() -> Boolean)? = null

    /** 仅测试：桩掉取歌词（参数是曲目，按它的 hash / 标题 / 歌手去取）；null = 真取。 */
    @Volatile
    internal var lyricForTest: ((Song) -> String?)? = null

    /** 仅测试：写 LyricsRegistry 元信息/当前指针之前的闸门（验证停用后旧轮次不再写登记表）；null = 不拦。 */
    @Volatile
    internal var beforeLyricsRegistryWriteForTest: (() -> Unit)? = null

    /** 仅测试：桩掉切歌取流；null = 真取。 */
    @Volatile
    internal var streamUrlForTest: ((Song) -> StreamInfo?)? = null

    /** 仅测试：桩掉「下载并补齐封面歌词」（参数：曲目、流、歌词）；null = 真下载。 */
    @Volatile
    internal var ensureLocalForTest: ((Song, StreamInfo, String?) -> File?)? = null

    /** 仅测试：桩掉「本地有没有缓存文件」；null = 真查。 */
    @Volatile
    internal var cachedFileForTest: ((Song) -> File?)? = null

    /** 仅测试：桩掉「缓存命中后补齐封面歌词」（可能要取词、会阻塞）；null = 真补。 */
    @Volatile
    internal var backfillMetadataForTest: ((Song, File) -> Unit)? = null

    /** 仅测试：顶替「绑定宿主音源」（参数：曲目、曲目 id、要不要起播），返回是否绑定成功；null = 真绑。 */
    @Volatile
    internal var bindForTest: ((Song, String, Boolean) -> Boolean)? = null

    /** 仅测试：桩掉 [sampledPositionOf]（最近一次采信的播放位置）。 */
    @Volatile
    internal var sampledPositionForTest: (() -> Long?)? = null

    /** 仅测试：桩掉 [sampleProgress]（这一轮采到的进度，没采到给 null）；null = 真采。 */
    @Volatile
    internal var sampleProgressForTest: (() -> Long?)? = null

    /** 仅测试：桩掉 [hostQueueHasNext]。 */
    @Volatile
    internal var hostHasNextForTest: (() -> Boolean?)? = null

    internal fun restoredPendingForTest(): String? = restoredPendingId

    /** 仅测试：这首曲目的待重试失败是不是在等边车（见 [StreamRetryPolicy.onFailure]）。 */
    internal fun waitingForSidecarForTest(trackId: String): Boolean = streamRetry.isWaitingForSidecar(trackId)

    /**
     * 登记队列的读改写锁（2026-12-12，交接文档三轮 N1）。
     *
     * 登记队列有四个地方在改 —— 登记新队列（点歌线程）、追加（详情页的 ApiExec 线程 / 切歌监听线程的
     * 续拉）、剔除（补地址线程）、补全信息（上报线程）—— 以前谁都不加锁：两个线程同时追加，
     * 各自基于同一个旧列表算出新列表，后写的把先写的盖掉，歌无声无息地少了一批。
     *
     * `PlaybackBridge.onQueueReplaced`（换队列）和补地址线程的「核对 + 落地」也用它，
     * 这几件事互相之间没有空档。只有 [start] / [stop] 会先拿 `this` 再拿它，别处不要反过来。
     */
    internal val queueLock = Any()

    /** 登记队列：有序列表与 id 索引一起换，读方拿到的永远是配套的一对。 */
    private class RegisteredQueue(val list: List<Song>, val byId: Map<String, Song>)

    /** 当前登记的队列，由 [updateQueue] 在建立队列时填充；只在 [queueLock] 里写。 */
    @Volatile
    private var registered = RegisteredQueue(emptyList(), emptyMap())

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

    /** 历史列表上传通道的日志门（仅单测注入本地判定器时使用）。 */
    private val uploadLogGate = ListenLogGate()

    /**
     * 本地边车事件转发与恢复队列补信息（enrich）专用单线程执行器。
     * 真实的三链路通信、重试、队列持久化与独立三线程调度已全部下沉至 Rust 边车
     * （`sidecar/rust/src/modules/playback_report.rs`），本线程只做微秒级本地事件推送。
     */
    private val reportExecutor = ResettableExecutor("kugou-lite-report")

    /** 插件停用时由 [cn.spw.kugou.lite.KugouLitePlugin.stop] 调用；下次使用会懒重建。 */
    internal fun shutdownReportExecutorForUnload() { reportExecutor.shutdown() }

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
        val size = synchronized(queueLock) {
            // 先让桥接层知道「队列换了」（登记的追加作废、队列代际往前走），紧接着发布新队列：
            // 两步在同一把锁里，补地址线程不可能插在中间把自己的结果落到新队列上
            PlaybackBridge.onQueueReplaced()
            registered = RegisteredQueue(songs, songs.associateBy { trackIdOf(it) })
            songs.size
        }
        onNeedMore = needMore
        lastExtendAt = 0L
        // 新队列 = 新上下文：旧队列的补流重试作废
        streamRetry.onResolved()
        queueRegistered = true
        restoredPendingId = null
        restoredLoggedFor = null
        // 恢复的队列已被新队列取代：还没补完信息的也不用补了
        enrichPending.clear()
        songs.getOrNull(startIndex)?.let { picked ->
            val pickedId = trackIdOf(picked)
            lastHandled.set(pickedId)
            // 点歌交接：登记这一刻宿主还停在旧曲目的话，宿主换过去之前先按住它（见 PickHandover）。
            // 读不到当前曲目就不按，行为与以前相同。
            pickHandover.onPick(pickedId, runCatching { readCurrentTrackId() }.getOrNull())
        }
        Diag.info(TAG, "已登记队列 $size 首（起始曲目已标记为已处理，续拉=${needMore != null}）")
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
        val total = synchronized(queueLock) {
            // 读出来 → 算 → 写回去，整个过程在锁里：并发的追加一个都不会被另一个盖掉
            val q = registered
            registered = RegisteredQueue(q.list + added, q.byId + added.associateBy { trackIdOf(it) })
            q.list.size + added.size
        }
        queueRegistered = true
        // 新追加的歌允许立刻补流，不受旧冷却影响
        lastExtendAt = 0L
        Diag.info(TAG, "队列已追加 ${added.size} 首（当前共 $total 首）")
    }

    /**
     * 把不可播的曲目从登记的队列里移除。
     *
     * 与 [PlaybackBridge.removeFromQueue] 配套：那边改宿主队列，这边改
     * 自己维护的登记队列，否则下标会错位、`maybeRequestMore`
     * 也会按旧长度判断。
     *
     * @return 移除后的剩余列表（供调用方重建宿主队列）
     */
    fun dropFromQueue(dead: List<Song>): List<Song> = synchronized(queueLock) {
        val q = registered
        if (dead.isEmpty() || q.list.isEmpty()) return@synchronized q.list
        val deadIds = dead.map { trackIdOf(it) }.toHashSet()
        val before = q.list.size
        val remaining = q.list.filter { trackIdOf(it) !in deadIds }
        if (remaining.size == before) return@synchronized q.list
        registered = RegisteredQueue(remaining, q.byId - deadIds)
        // N16：日志必须用赋值**前**记下的 before 拼出来，否则两侧打印
        // 同一个数（列表已是 remaining），看不出剔除了多少。
        Diag.info(TAG, dropRemovedMessage(before, remaining.size))
        remaining
    }

    /** 当前登记的队列（只读副本）。 */
    fun snapshot(): List<Song> = registered.list

    /**
     * 点歌流程的「建宿主队列 → 登记队列」必须包在这里面（2026-12-12，交接文档 HANDOFF-bugfix §4）。
     *
     * ## 为什么需要
     *
     * 点歌流程是「取流 → 下载 → 建宿主队列 → 登记队列」。建队那一步宿主就换到了点选的歌，
     * 登记是下一步才做的。中间这几毫秒里轮询若恰好读到，点选的那首恰好又在**旧**登记的队列里
     * （同一个歌单里换歌，最常见），就会被当成「切到了另一首」走完整条绑定链：更新队列项
     * （打断刚开始的播放）、补 play、延迟补 play —— 用户听到的是「点歌后卡一下」。
     * [updateQueue] 把起始曲目预标成「已处理」，只管得住登记**之后**，管不住这段空档。
     *
     * 守卫只管点选的那一首，别的曲目照常处理（点歌失败了，监听得自己接管）。
     * 不论流程成败都会撤掉（finally），[stop] 也清。
     *
     * @param pickedTrackId 点选的曲目 id（`kugou-` 开头）
     * @param block 建宿主队列、登记队列那一段
     */
    fun <T> duringPick(pickedTrackId: String, block: () -> T): T {
        pickHold.set(pickedTrackId)
        try {
            return block()
        } finally {
            // 只撤自己那一个：期间若有别的点歌流程把它换成了另一首，留给那个流程自己撤。
            // 写成「恢复原值」的话，两个流程交错退出时会留下一个永远没人撤的旧值。
            pickHold.compareAndSet(pickedTrackId, null)
        }
    }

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

    /**
     * 启动轮询。重复调用无副作用；停止之后可以再次启动。
     *
     * 两处调用：点歌建队之后（[cn.spw.kugou.lite.ui] 的 `playSongsFromQueue`），
     * 以及插件启动时（接管宿主恢复的队列，见 [takeoverEnabled]）。
     */
    fun start() {
        synchronized(this) {
            if (running) return
            running = true
            val gen = generation.incrementAndGet()
            val exec = Executors.newSingleThreadExecutor { r ->
                Thread(r, "kugou-lite-watch").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY + 1
                }
            }
            executor = exec
            exec.execute { runLoop(gen) }
        }
    }

    private fun runLoop(gen: Int) {
        startedLoopGenerationsForTest.add(gen)
        Diag.info(TAG, "切歌监听已启动（轮询 ${POLL_MS}ms）")
        try {
            while (watchLoopAlive(running, gen, generation.get())) {
                try {
                    loopIterationHookForTest?.invoke()
                    pollCounterForTest.incrementAndGet()
                    pollOnce(gen)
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
        } finally {
            endedLoopGenerationsForTest.add(gen)
        }
    }

    fun stop() {
        synchronized(this) {
            running = false
            // 代际也往前走：还在路上的一代醒来后据此退出，不会因为紧跟着的 start 又继续轮询
            generation.incrementAndGet()
            runCatching { executor?.shutdownNow() }
            executor = null
            lastHandled.set(null)
            BufferIndicator.clear()
            synchronized(queueLock) {
                // 清登记队列与「告诉桥接层队列没了」在同一把锁里：停用之后，还在路上的补地址线程
                // 既不会再更新宿主队列项，也不会把结果登记到（将要重新接管的）队列上
                PlaybackBridge.onQueueReplaced()
                registered = RegisteredQueue(emptyList(), emptyMap())
            }
            onNeedMore = null
            queueRegistered = false
            restoredPendingId = null
            restoredLoggedFor = null
            takeoverTriedFor = null
            takeoverFailLoggedFor = null
            unknownLoggedFor = null
            skipLoggedFor = null
            pickHandover.clear()
            pickHold.set(null)
            // 排着、跑着的预载整批作废：它们是替这支（已经没了的）队列下载的，跑完还会往宿主队列回填地址
            // （见 PreloadScheduler.cancel，2026-12-13）
            PreloadScheduler.cancel()
            enrichPending.clear()
            enrichInFlight.clear()
            lyricsTried.clear()
            lastPolledId = null
            sampledForId = null
            trustedPositionMs = null
            sampledPositionMs = null
            streamRetry.onResolved()
            listenLogGate.clear()
            uploadLogGate.clear()
            lastSeenTrackId = null
            lastSeenPositionMs = -1L
            val repToFlush = listenReporterForTest
            val uploaderToFlush = playHistoryUploaderForTest
            if (repToFlush != null || uploaderToFlush != null) {
                // 测试注入模式：清理本地测试判定器
                runCatching { repToFlush?.flush() }
                runCatching { uploaderToFlush?.reset() }
            } else if (cn.spw.kugou.lite.sidecar.SidecarManager.isRunning()) {
                // 生产模式：通知 Rust 边车结账当前活跃播放段并落盘
                runCatching {
                    reportDispatch {
                        runCatching { cn.spw.kugou.lite.sidecar.KugouApi.flushPlaybackReport() }
                    }
                }
            }
            Diag.info(TAG, "切歌监听已停止")
        }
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
        val list = registered.list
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

    /**
     * 这一轮是否还有效：监听没有在它执行途中停掉或重启过。
     *
     * [stop] 只是让循环「下一轮不再开始」，在途的这一轮还会把手上的事做完 —— 取歌词、下载
     * 可能要好几秒，期间插件可能已经停用（宿主正在卸载它）。做完再去改宿主的音频源就晚了：
     * 所以凡是阻塞过之后、要动宿主之前都先问一句，失效就到此为止（2026-12-12，交接文档 HANDOFF-bugfix §8）。
     *
     * @param gen 这一轮所属的循环代际（见 [runLoop]）
     */
    private fun roundAlive(gen: Int): Boolean = generation.get() == gen

    /**
     * 轮询一次：读当前曲目，该补的补、该绑的绑。
     *
     * @param gen 这一轮所属的循环代际，阻塞之后用它确认监听还没停（见 [roundAlive]）
     */
    private fun pollOnce(gen: Int) {
        val currentId = readCurrentTrackId()
        if (currentId == null) {
            // 读不到当前曲目（宿主切换/尚未恢复）：采样归属作废，避免之后切回同一首时把旧进度当它的第一轮。
            clearSamplingOwner()
            return
        }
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
            // 旧曲是非酷狗本地文件时也要保留正在点的新歌 pending；无点歌时才按原逻辑整表 clear。
            BufferIndicator.onNonKugouCurrent()
            // 2026-12-17（P4，(f)）：切到本地文件/非酷狗曲目后，lastPolledId 不能还停在上一首酷狗歌上。
            // 否则再切回同一首时会被当成「上一轮就已经是当前曲目」，首轮可能残留上一项的进度被采信。
            clearSamplingOwner()
            return
        }
        // 点歌流程正把这首歌交给宿主（建队 → 登记之间）：这一轮不碰它，见 duringPick。

        // 放在最前面：这几毫秒里缓冲条、进度采样、上报都归点歌流程自己管。
        if (pickHold.get() == currentId) return
        // ④进度采样：每个轮询周期取一次真实进度喂给 AMLL 外部源。
        // 反射目标 PlaybackMonitor.getLyricsTime(): StateFlow<Long> 与
        // PlaybackController.getPlaybackSpeed(): float（javap 证实均未混淆）；
        // 定位缓存 + 失败降级占位（R18-R22），读不到就不更新样本（快照保持旧值）。
        //
        // 采样归属（交接文档三轮 X2）：切歌后的**第一轮**不认这次采样 —— 进度 / 歌词轴这时候
        // 可能还是上一首的读数（真机日志里切歌那一拍读到过上一首的 320163ms）。只有这一首
        // 上一轮就已经是当前曲目，采样才算它的；要动宿主队列的地方凭这个判断「播到哪了」。
        val firstSight = lastPolledId != currentId
        lastPolledId = currentId
        val sampled = runCatching { sampleProgressForTest?.invoke() ?: sampleProgress() }.getOrNull()
        if (sampled != null && !firstSight) {
            sampledForId = currentId
            trustedPositionMs = sampled
        }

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
            Diag.warn(TAG, "补流重试用尽，放弃「${registered.byId[currentId]?.title ?: currentId}」（可手动切歌）")
            streamRetry.onResolved()
            // 接管的恢复队列项也一样：放弃之后不再按住它，按普通曲目早退
            if (restoredPendingId == currentId) {
                restoredPendingId = null
                restoredLoggedFor = null
            }
        }
        // 「等边车」的重试要等边车可用（在跑，或启动冷却已过）才算到点，见 StreamRetryPolicy.dueRetry。
        // 只在真有等边车的失败时才去问边车（那一问是 JNI 调用，平常播放不必每轮都做）。
        val retrying = streamRetry.dueRetry(
            currentId,
            nowMs,
            sidecarAvailable = !streamRetry.isWaitingForSidecar(currentId) || sidecarAvailable(),
        )
        if (retrying) {
            streamRetry.markAttempted()
            val title = registered.byId[currentId]?.title ?: currentId
            if (streamRetry.isWaitingForSidecar(currentId)) {
                Diag.info(TAG, "边车可用了，接着补流「$title」")
            } else {
                Diag.info(TAG, "补流失败重试（第 ${streamRetry.attemptCount(currentId)} 次）「$title」")
            }
        }

        val previous = lastHandled.get()
        val song = registered.byId[currentId] ?: run {
            // **不要**在这里标记 lastHandled（N10）：
            // 早期把 lastHandled.set(currentId) 放在本检查之前，未知曲目被记为
            // 「已处理」，之后 currentId == previous 永远早退 → 整首静音，
            // 只能等下一首才能恢复。现在不标记，下一次轮询还会再试。
            // 先看是不是宿主重启后恢复的队列（本进程还没登记过任何队列）：是就接管，
            // 这一首本轮不再往下走（见 tryTakeover）。
            if (tryTakeover(currentId, nowMs, gen)) return
            // 同一首只记一次：以前每 700ms 一条 WARN，不认识的曲目会一直刷屏
            if (unknownLoggedFor != currentId) {
                unknownLoggedFor = currentId
                unknownLogCount.incrementAndGet()
                Diag.warn(TAG, "切到未知曲目 $currentId（不在已登记队列里，稍后重试）")
            }
            return
        }
        unknownLoggedFor = null
        // 点歌交接：宿主还没换到点选的那首之前，被取代的旧曲目不动（见 PickHandover）
        if (pickHandover.shouldHold(currentId)) return
        // 接管恢复的队列之后，当前曲目仍是空占位：没到重试时刻就先不动
        if (restoredPendingId == currentId && !retrying) {
            if (restoredLoggedFor != currentId) {
                restoredLoggedFor = currentId
                Diag.info(TAG, "恢复的队列项「${song.title}」还没补上地址，到点重试")
            }
            return
        }
        // 2026-12-17（P4，(b)）+ 2026-12-19（r11）：写歌词登记表（元信息 / 当前曲目指针）之前先确认这一轮
        // 仍属于当前会话，而且**判定与写入必须在同一把锁里**（stop 全程持有它）。
        // 上一版只有一句裸的 roundAlive：判定通过之后、putMeta 之前被抢占，stop() 整个跑完再回来，
        // 照样把元信息和「当前曲目」指针写回已经停用的会话 —— 与下方「判定存活 + 写已处理」那把
        // 原子门禁同一个空档（2026-12-13 修过一次），只是那时漏了这三行写入。
        // 持锁期间只做纯内存写入，没有任何阻塞调用：markCurrent 会经 feedBridge 同步走到
        // publishExternal，后者也不取 TrackWatcher 的对象锁，不会与 stop() 互相等。
        // 同曲早退的轮次每 700ms 都会进这里一次：未换曲时两步都是幂等的空操作。
        // 测试钩子放在锁**外**：用例靠它把这一轮停在「判定之前」，期间 stop() 才拿得到锁；
        // 放进锁里的话钩子一阻塞，stop() 就被挡在门外，用例自己也收不了场。
        beforeLyricsRegistryWriteForTest?.invoke()
        val wroteMeta = synchronized(this) {
            if (generation.get() == gen) {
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
                // 直接早退；markCurrent 原先只在完整绑定链里执行 → 首曲 LyricsRegistry.current
                // 恒为 null（AMLL 每 500ms 一条「当前=无」永不提交）。旧实现靠 30s 窗口
                // 过期假阳性重绑兜底，窗口废除后必须把这条幂等登记提前——markCurrent 仅
                // 更新「当前曲目」指针，无取流/写盘/重绑副作用。
                runCatching { LyricsRegistry.markCurrent(currentId) }
                true
            } else {
                false
            }
        }
        if (!wroteMeta) return
        // 接管恢复的队列之后，当前曲目的歌词可能一直没登记（接管那一刻边车没起来，见 ensureLyricsEventually）
        ensureLyricsEventually(song, currentId, gen)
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


        // 这一轮从读当前曲目到现在可能停顿过（反射、补歌词、等锁……）：期间监听停了（插件停用再启用）就到这里收手，
        // 不留「已处理」的残状态（2026-12-13）。再往下都是替当前会话做的事 —— 同步登记的追加要重建宿主队列、
        // 触发预载、取流取词；旧一轮替新会话做这些，轻则多余，重则在插件已经停用之后还去动宿主。
        // 判定与写入放在同一把锁里：stop 全程持有它，stop 返回之后不会再有旧一轮把「已处理」写回来。
        val alive = synchronized(this) {
            if (generation.get() == gen) {
                lastHandled.set(currentId)
                true
            } else {
                false
            }
        }
        if (!alive) {
            Diag.info(TAG, "监听已停止，不再处理这一轮的切歌「${song.title}」")
            return
        }
        skipLoggedFor = null

        // 上一首播放途中登记下来的追加（详情页翻页，见 QueueSyncPolicy）：宿主这一刻本来就换歌了，
        // 现在重建队列不额外损失什么。放在补地址、绑定之前 —— 后面那些都应该落在新队列上。
        // 没有登记的追加时它什么都不做；同一首歌的补流重试也会走到这里，那时歌还没播起来，重建不损失什么。
        PlaybackBridge.applyPendingQueueSync(currentId)
        // 同步追加要重建宿主队列、查本地文件，也会停顿：期间监听停了，后面的事（补地址、续拉、预载、取词取流）
        // 都不再做。这里不清「已处理」：stop 自己会清，而停用之后才登记的新队列会把它设成自己的起始曲目。
        if (!roundAlive(gen)) {
            Diag.info(TAG, "监听已停止，不再往下处理切歌「${song.title}」")
            return
        }

        // 接管恢复的队列后，当前曲目仍是空占位：到了重试时刻，再补一次地址。
        // 单独走这里而不是下面的通用链路：通用链路会「重建并播放」，而这首
        // 用户还没点播放，只能补地址（见 fillRestoredCurrent）。
        if (restoredPendingId == currentId) {
            restoredLoggedFor = null
            lastBoundAt[currentId] = nowMs
            fillRestoredCurrent(song, currentId, gen)
            return
        }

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
        hostCallbackAtNanos = 0L

        // G10：切歌触发预载（非阻塞，单线程执行器串行；开关关时零动作）。
        // 放在歌词抢跑之后：歌词是宿主必问的（优先），预载是尽力而为。
        runCatching { PreloadScheduler.trigger(currentId) }.onFailure {
            Diag.warn(TAG, "预载触发异常：${it.javaClass.simpleName}: ${it.message}")
        }

        // 切歌瞬间就把歌词准备好：宿主随后来问 updateLyrics 时就能命中，
        // 不必等音频下载完（下载要几百毫秒到数秒，宿主早就问过了）。
        // 已经有就跳过，避免重复请求接口。
        ensureLyricsReady(song, currentId, gen)

        // 快速路径：队列补齐时已经下载好本地文件，直接用它，不再取流。
        // 这能显著减少切歌延迟（尤其对需要收藏页解锁的受限曲目，
        // 每次取流要 2 个网络往返）。
        val cached = cachedFileForTest?.invoke(song) ?: AudioCache.localFileOrNull(song)
        if (cached != null) {
            Diag.info(TAG, "命中本地缓存，跳过取流「${song.title}」")
            streamRetry.onResolved()
            // 补齐元数据：缓存命中只能说明**音频**在，封面/歌词可能仍然缺失。
            // 早期版本（修好 hash 回退之前）缓存的歌就没有 .lrc，而这里直接
            // return 会让它们永远补不上 —— 表现为「这些歌一直没歌词」。
            val backfill = backfillMetadataForTest
            if (backfill != null) backfill(song, cached) else backfillMetadata(song, cached)
            // 上面取歌词可能阻塞过：监听要是已经停了，就不再去动宿主（见 roundAlive）
            if (!roundAlive(gen)) {
                Diag.info(TAG, "监听已停止，不再绑定「${song.title}」")
                return
            }
            bindHost(song, currentId, FAKE_STREAM_FOR_LOCAL, cached, switchSnapshot)
            return
        }

        // 慢路径：没有本地文件，取流 + 下载
        val stream = fetchStream(song) ?: run {
            registerStreamFailure(currentId, song.title, KugouApi.lastError ?: "未知原因")
            return
        }
        streamRetry.onResolved()
        // 先取歌词，再让 AudioCache 一并补齐（音频 + 封面 + 逐字歌词）
        val lrc = fetchLyric(song)
        // 慢路径要等下载：这段时间监听线程被占着、没有轮询，所以由缓冲条自己计时、自己
        // 把「等待 / 下载百分比」推给界面，下完（不论成败）再交回给轮询
        BufferIndicator.begin(currentId)
        val local = ensureLocal(song, stream, lrc) { fraction ->
            BufferIndicator.download(currentId, fraction)
        }.also { BufferIndicator.end(currentId) }
        // 下载可能要好几秒：期间监听停了就不再去动宿主（见 roundAlive）
        if (!roundAlive(gen)) {
            Diag.info(TAG, "监听已停止，不再绑定「${song.title}」")
            return
        }
        bindHost(song, currentId, stream, local, switchSnapshot)
    }

    /** 切歌取流（[streamUrlForTest] 在的时候走它，单测不连网）。 */
    private fun fetchStream(song: Song): StreamInfo? = streamUrlForTest?.invoke(song) ?: KugouApi.streamUrl(song)

    /** 取歌词；失败或没有都返回 null（[lyricForTest] 在的时候走它，单测不连网）。 */
    private fun fetchLyric(song: Song): String? = lyricForTest?.invoke(song) ?: runCatching {
        KugouApi.lyricByHash(KugouApi.lyricKeyFor(song.hash, song.albumAudioId), song.title, song.singer)
    }.getOrNull()

    /** 下载音频并补齐封面 / 歌词，进度回调给缓冲条（[ensureLocalForTest] 在的时候走它，单测不落盘）。 */
    private fun ensureLocal(song: Song, stream: StreamInfo, lyrics: String?, onProgress: (Float) -> Unit): File? =
        ensureLocalForTest?.let { it(song, stream, lyrics) } ?: AudioCache.ensureLocal(song, stream, lyrics, onProgress)

    /**
     * 把当前曲目绑到宿主的音源上。[bindForTest] 在的时候走它（单测不碰宿主）。
     *
     * @param startPlayback 绑好之后要不要起播
     */
    private fun bindHost(
        song: Song,
        trackId: String,
        stream: StreamInfo,
        local: File?,
        switchSnapshot: SwitchPathSnapshot?,
        startPlayback: Boolean = true,
    ): Boolean = bindForTest?.let { it(song, trackId, startPlayback) }
        ?: PlaybackBridge.rebindCurrent(song, stream, local, switchSnapshot, startPlayback = startPlayback)

    /**
     * 取流失败之后登记重试（切歌补流与恢复队列补地址共用）。
     *
     * 确定性失败（无版权、会员、缺取流标识）直接置满次数：下一轮轮询 `exhausted` 成立，
     * 走统一的「放弃」日志，不再白试。瞬态失败（网络、频控）按冷却重试。
     */
    private fun registerStreamFailure(currentId: String, title: String, err: String) {
        val now = System.currentTimeMillis()
        when (StreamRetryPolicy.classify(err)) {
            // G-4/G11（真机「5:20AM」案）：真版权/会员/缺标识是**确定性**失败——
            // 重试同样的搜索只会同样失败（真机日志：3 次重试 3 次同路）。登记后
            // 立刻置满次数：下一轮轮询 exhausted 成立，走统一「放弃」日志。
            StreamRetryPolicy.RetryClass.DETERMINISTIC -> {
                Diag.warn(TAG, "补流失败（无版权或无可播流，不再重试）：$err「$title」")
                streamRetry.onFailure(currentId, now)
                repeat(StreamRetryPolicy.MAX_RETRIES) { streamRetry.markAttempted() }
            }
            // 审查 ②：status=3 且 fail_process 为空高度疑似**频控**（KugouApi
            // probePlayability 注释自证连续取流全返 status=3）。频控是瞬态，
            // 重试冷却后可恢复——保持普通重试路径，绝不判死。
            StreamRetryPolicy.RetryClass.TRANSIENT -> {
                // 边车没起来造成的失败单独记：等边车可用再重试，不占用重试次数
                // （见 StreamRetryPolicy.onFailure 的 waitForSidecar）
                val waiting = StreamRetryPolicy.sidecarDown(err)
                Diag.warn(
                    TAG,
                    if (waiting) "补流暂停（边车没起来，边车可用后自动重试）：$err「$title」"
                    else "补流失败（可重试）：$err「$title」",
                )
                streamRetry.onFailure(currentId, now, waitForSidecar = waiting)
            }
        }
    }

    /**
     * 取流、下歌词之前先确认本地边车在跑。
     *
     * 以前监听只在点歌之后启动，而点歌必须先打开插件页，页面打开时边车已经起了
     * （`DiscoverPage` 的 `ensureStarted`）。现在监听从插件一启动就在跑：用户还没
     * 打开过插件页就按「下一首」，这时边车可能根本没起来，不先起的话取流只会得到
     * 「在线服务未启动」。
     *
     * 失败后有 [SIDECAR_RETRY_MS] 的冷却：启动失败多半是原生库解压或加载不了，
     * 每次切歌都重试一遍只是白白读写磁盘。
     */
    private fun ensureSidecar(): Boolean {
        ensureSidecarForTest?.let { return it() }
        if (SidecarManager.isRunning()) return true
        val now = System.currentTimeMillis()
        if (now < sidecarRetryNotBeforeMs) return false
        val ok = try {
            SidecarManager.ensureStarted() != null
        } catch (t: Throwable) {
            Diag.warn(TAG, "启动边车抛异常：${t.javaClass.simpleName}: ${t.message}")
            false
        }
        if (!ok) {
            sidecarRetryNotBeforeMs = now + SIDECAR_RETRY_MS
            Diag.warn(TAG, "边车未能启动（${SidecarManager.lastHint ?: "原因未知"}），${SIDECAR_RETRY_MS / 1000} 秒后再试")
        } else {
            Diag.info(TAG, "边车已由切歌监听启动")
        }
        return ok
    }

    /**
     * 边车此刻能不能用来取流：在跑，或者上次启动失败的冷却已经过了（可以再试着起）。
     *
     * 「等边车」的补流重试以它为准（见 [StreamRetryPolicy.dueRetry]）：冷却没过的时候重试，
     * [ensureSidecar] 只会立刻返回失败，白白消耗一次重试机会。
     */
    private fun sidecarAvailable(): Boolean {
        sidecarAvailableForTest?.let { return it() }
        return SidecarManager.isRunning() || System.currentTimeMillis() >= sidecarRetryNotBeforeMs
    }

    // ---------------------------------------------------------------- 重启接管

    /**
     * 宿主当前曲目是我们的、而本进程还没登记过任何队列：把它当成宿主重启后恢复的队列，
     * 接管过来。
     *
     * ## 接管后是什么样
     *
     * - 整条队列登记进 `registered`（[snapshot] 读的就是它），每一项原本的地址登记进
     *   `PlaybackBridge`（`registerRestoredPaths`）；
     * - 当前曲目**有可用地址**：只登记元信息。宿主正在用的那个文件一个字节都不碰，
     *   也不重建音源 —— 它本来就能播，重建只会让它从头再来一遍；
     * - 当前曲目**没有可用地址**（空占位、已过期的直链、文件已经不在）：取流、下载、
     *   补上地址，但**不起播**（宿主原本在播的除外）。用户没有要求出声，插件不能替他放歌；
     * - 其余曲目不动：切到哪首，就按普通的切歌流程处理那一首。
     *
     * ## 只接管一次
     *
     * 登记过队列之后不再尝试（见 [queueRegistered]）。同一首曲目 [TAKEOVER_RETRY_MS] 内
     * 也不再重读整条宿主队列：宿主的队列可能还没恢复出来，过一会儿再认一次。
     *
     * @param gen 这一轮所属的循环代际：读宿主队列、查文件都可能停顿，提交之前确认监听还没停
     * @return true = 已接管，这一轮不再往下走（下一轮按「同一曲目」正常早退）
     */
    private fun tryTakeover(currentId: String, nowMs: Long, gen: Int): Boolean {
        if (!takeoverEnabled || queueRegistered) return false
        if (takeoverTriedFor == currentId && nowMs - takeoverTriedAtMs < TAKEOVER_RETRY_MS) return false
        takeoverTriedFor = currentId
        takeoverTriedAtMs = nowMs

        var reason: String
        val entries: List<PiscesItemText.Fields>? = try {
            val list = readQueueState()?.list
            when {
                list == null -> {
                    reason = "读不到宿主队列"
                    null
                }
                list.isEmpty() -> {
                    reason = "宿主队列是空的"
                    null
                }
                else -> {
                    val parsed = list.map { entry -> entry?.let { extractItemFields(it) } }
                    if (parsed.any { it == null }) {
                        reason = "队列里有认不出的条目"
                        null
                    } else {
                        reason = ""
                        parsed.filterNotNull()
                    }
                }
            }
        } catch (t: Throwable) {
            reason = "读宿主队列抛异常：${t.javaClass.simpleName}"
            null
        }

        val plan = entries?.let { RestoredQueuePolicy.plan(it, currentId, enabled = true) }
        if (plan == null) {
            if (takeoverFailLoggedFor != currentId) {
                takeoverFailLoggedFor = currentId
                Diag.warn(
                    TAG,
                    "不接管宿主队列：${reason.ifEmpty { "当前曲目不在宿主队列里" }}（当前 $currentId）",
                )
            }
            return false
        }

        val current = plan.songs[plan.currentIndex]
        val action = RestoredQueuePolicy.actionFor(plan.paths[currentId]) { java.io.File(it).isFile }

        // 停顿期间监听可能已经停了（或停了又起）：停了就什么都不留，否则会在 stop 清空之后
        // 又留下半截登记
        if (!roundAlive(gen)) return true
        takeoverCommitHookForTest?.invoke()

        // 一次性提交。顺序有讲究：登记队列（registered）是别的线程判断「接管完了没有」的依据，放最后。
        // 以前队列排在最前面，别的线程会读到「队列已经有了、地址登记和补全名单却还没建好」
        // 的中间态 —— 测试里就撞上过（压测连跑时补全名单还没填，采样直接按「跳过」处理了）。
        //
        // 判定与提交放在同一把对象锁里（2026-12-13）：stop 全程持有它。以前「确认监听还活着」与提交之间
        // 有空档 —— 轮询线程在那里被抢占、stop() 整个跑完之后再回来提交，就会在 stop 清空之后又留下
        // 队列、queueRegistered 和「已处理」，正是上面那段注释想避免的半截登记。
        val committed = synchronized(this) {
            if (generation.get() != gen) return@synchronized false
            onNeedMore = null
            lastExtendAt = 0L
            streamRetry.onResolved()
            PlaybackBridge.registerRestoredPaths(plan.paths)
            // hash 型的还原曲目没有 mixsongid / album_audio_id：等到它真的在播了再补（见 scheduleEnrich）
            enrichPending.addAll(plan.songs.filter { RestoredQueuePolicy.needsEnrichment(it) }.map(::trackIdOf))
            // 当前曲目按「已处理」登记：下一轮起它走「同一曲目」早退，不会被当成切歌重做一遍
            lastHandled.set(currentId)
            unknownLoggedFor = null
            queueRegistered = true
            synchronized(queueLock) {
                // 接管也是「整条队列换掉了」，与点歌建队、停止监听走同一个入口：之前登记、还没同步的追加作废，
                // 旧队列补地址线程手里的令牌全部过期。以前这里只发布队列、不告诉桥接层，靠的是「能走到接管的
                // 两条路（进程刚起、stop）在别处已经作废过追加」这个隐含约定；约定一旦被将来的改动打破，
                // 留下的追加会在下次切歌时拿恢复出来的队列把宿主队列重建一遍（2026-12-13）。
                // 接管自己不派补地址线程（registerRestoredPaths 只登记地址），所以这次作废不会误伤刚接管的那一批。
                PlaybackBridge.onQueueReplaced()
                registered = RegisteredQueue(plan.songs, plan.songs.associateBy { trackIdOf(it) })
            }
            true
        }
        if (!committed) {
            Diag.info(TAG, "监听已停止，不再登记接管来的队列")
            return true
        }

        when (action) {
            RestoredQueuePolicy.CurrentAction.LEAVE_AS_IS -> {
                // 还没开播不算卡住：它是停在那儿等用户点播放（见 BufferIndicator.restoredIdle）
                BufferIndicator.restoredIdle(currentId)
                Diag.info(TAG, "接管宿主恢复的队列：${plan.songs.size} 首，当前「${current.title}」地址可用，不重建")
                if (sidecarRunning()) ensureLyricsReady(current, currentId, gen)
            }
            RestoredQueuePolicy.CurrentAction.FILL_PLACEHOLDER -> {
                Diag.info(TAG, "接管宿主恢复的队列：${plan.songs.size} 首，当前「${current.title}」没有可用地址，补上后不起播")
                lastBoundAt[currentId] = nowMs
                fillRestoredCurrent(current, currentId, gen)
            }
        }
        return true
    }

    /**
     * 为「恢复的队列里没有可用地址的当前曲目」补地址：取流 → 登记 → 下载 → 绑定。
     *
     * 与普通切歌的慢路径只有两处不同：
     *
     * 1. **不起播**。绑定走 `rebindCurrent(startPlayback = false)`，宿主只会把文件加载好、
     *    停在 0 秒。宿主此刻在播（比如设置了启动即续播）则照常接着播；
     * 2. **失败会重试**。补不上就登记进 [streamRetry]，到点再补 —— 刚开机时网络
     *    往往还没连上，只试这一次的话这首歌就一直播不了。
     *
     * 绑定用的快照是空占位（`pathAtSwitch = ""`）：这样启动判定与封面判定都走
     * 「地址从空补上」的那条路 —— 重建音源，并由插件重读封面。
     *
     * @param gen 这一轮所属的循环代际，下载之后用它确认监听还没停（见 [roundAlive]）
     */
    private fun fillRestoredCurrent(song: Song, currentId: String, gen: Int) {
        // 监听已经停了：这一轮不再补
        if (!roundAlive(gen)) return
        val hostPlaying = (hostPlayingOverrideForTest?.invoke() ?: PlaybackBridge.isHostPlaying()) == true
        restoredFillForTest?.let { fake ->
            restoredPendingId = if (fake(song, currentId, hostPlaying)) null else currentId
            return
        }
        // 成功才清；在那之前每一轮都知道「这首还没补上」
        restoredPendingId = currentId
        if (!ensureSidecar()) {
            // 边车没起来也算一次失败，登记进重试（等边车的那一种，见 StreamRetryPolicy.onFailure）。
            // 不登记的话就没有「下一次」：上面的日志写着「到点重试」，其实根本没有到点这一说，
            // 这一首会一直停在空占位，直到用户手动切歌。
            streamRetry.onFailure(currentId, System.currentTimeMillis(), waitForSidecar = true)
            return
        }

        Diag.info(TAG, "为恢复的队列项取流「${song.title}」")
        BufferIndicator.begin(currentId)
        try {
            val stream = fetchStream(song) ?: run {
                registerStreamFailure(currentId, song.title, KugouApi.lastError ?: "未知原因")
                return
            }
            streamRetry.onResolved()
            // 先取歌词，再让 AudioCache 一并补齐（音频 + 封面 + 逐字歌词）
            val lrc = fetchLyric(song)
            // 取词是网络调用，可能阻塞数秒：期间监听停了，这一轮就不许再往登记表写（见 writeLyricsIfAlive）
            writeLyricsIfAlive(gen) { if (!lrc.isNullOrBlank()) LyricsRegistry.put(currentId, lrc) }
            val local = ensureLocal(song, stream, lrc) { fraction ->
                BufferIndicator.download(currentId, fraction)
            }
            // 下载可能要好几秒：期间监听停了就不再去动宿主（见 roundAlive）
            if (!roundAlive(gen)) return
            val bound = bindHost(
                song = song,
                trackId = currentId,
                stream = stream,
                local = local,
                switchSnapshot = SwitchPathSnapshot(currentId, ""),
                startPlayback = hostPlaying,
            )
            if (bound) {
                restoredPendingId = null
                // 补好了但没起播：它接下来是停着等用户点播放，不算卡住
                if (!hostPlaying) BufferIndicator.restoredIdle(currentId)
                Diag.info(
                    TAG,
                    "恢复的队列项已补上地址「${song.title}」（${if (hostPlaying) "宿主原本在播，接着播" else "等用户点播放"}）",
                )
            } else {
                streamRetry.onFailure(currentId, System.currentTimeMillis())
                Diag.warn(TAG, "恢复的队列项绑定失败，稍后重试「${song.title}」")
            }
        } catch (t: Throwable) {
            streamRetry.onFailure(currentId, System.currentTimeMillis())
            Diag.warn(TAG, "为恢复的队列项补地址失败「${song.title}」：${t.javaClass.simpleName}: ${t.message}")
        } finally {
            BufferIndicator.end(currentId)
        }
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
    private fun ensureLyricsReady(song: Song, trackId: String, gen: Int) {
        if (LyricsRegistry.get(trackId) != null) return
        // 边车没起来就先起：监听现在从插件一启动就在跑，用户可能还没打开过插件页（见 ensureSidecar）
        // 起不来就不算「试过」：边车可用之后这一首还有机会（见 ensureLyricsEventually）
        if (!ensureSidecar()) return
        // 「试过」的登记同样受代际门禁保护（见 writeLyricsIfAlive）：
        // ensureSidecar 在真机上会同步解压/加载原生库，期间监听可能已经停了。stop() 会清 lyricsTried，
        // 但若旧一轮在 stop() 清完**之后**才把这一首加回去，重新启用后同一首就被当成「试过了」而永远不补词
        // —— 正是 N3 当初要修的「整首没歌词」。门禁没过就不登记、也不取词。
        val allowed = writeLyricsIfAlive(gen) { lyricsTried.add(trackId) }
        if (!allowed) return
        runCatching {
            val lrc = fetchLyric(song)
            // 取词是网络调用（真机上见过数秒）：期间插件停用了，取回来的东西就不能再落地 ——
            // 写进 LyricsRegistry 的歌词/「无歌词」判定会留给下一个会话（宿主按 id 精确查，
            // 下一次启用后同一首会被当成「已经有词 / 确实没词」）。
            // 判定与写入放在同一把锁里（stop 全程持有它），不留「判完存活、写入之前被 stop 插队」的空档。
            writeLyricsIfAlive(gen) {
                if (lrc.isNullOrBlank()) {
                    Diag.info(TAG, "切歌预取歌词为空「${song.title}」")
                    // 明确告知等待者：这首确实没有歌词，别再等
                    LyricsRegistry.markNoLyrics(trackId)
                } else {
                    LyricsRegistry.put(trackId, lrc)
                    Diag.info(TAG, "切歌预取歌词完成「${song.title}」（${lrc.length} 字符）")
                }
            }
        }.onFailure {
            Diag.warn(TAG, "切歌预取歌词失败「${song.title}」：${it.javaClass.simpleName}")
        }
    }

    /** 边车此刻在不在跑（[sidecarRunningForTest] 在的时候走它，单测不起真的边车）。 */
    private fun sidecarRunning(): Boolean = sidecarRunningForTest?.invoke() ?: SidecarManager.isRunning()

    /**
     * 这一轮试着给当前曲目补上歌词（2026-12-12，交接文档三轮 N3）。
     *
     * ## 缺陷本体
     *
     * 真机会话 #65 / #66：重启后接着听，接管那一刻边车还没起来，歌词没登记。宿主加载时来问过一次
     * 歌词（「宿主查询歌词未命中…等待 1500ms 后仍无」×2）就不再问了 —— 这一整首没有歌词，
     * 直到切下一首。
     *
     * ## 规则
     *
     * 当前曲目没登记歌词、也没试着取过：
     * - 边车已经在跑：顺手补一次（每轮轮询都会走到这里，所以要有「只试一次」的名单）；
     * - 边车没在跑：只有宿主确实在播这首歌才值得为它把边车起起来 —— 一开机就为它起边车太重。
     *
     * 「试过」只在实际取过之后才算（见 [ensureLyricsReady]）：边车起不来而没取成的，不算。
     */
    private fun ensureLyricsEventually(song: Song, trackId: String, gen: Int) {
        if (trackId in lyricsTried || LyricsRegistry.get(trackId) != null) return
        val playing = (hostPlayingOverrideForTest?.invoke() ?: PlaybackBridge.isHostPlaying()) == true
        if (!sidecarRunning() && !playing) return
        ensureLyricsReady(song, trackId, gen)
    }

    /**
     * 监听这一轮还活着才执行 [write]（歌词相关的内存写入用：往 LyricsRegistry 登记、记 lyricsTried，2026-12-19 r11）。
     *
     * 判定与写入在同一把对象锁里完成：[stop] 全程持有同一把锁，所以 stop 返回之后不会再有旧一轮
     * 把歌词写回来，也不存在「判完存活、还没写就被 stop 插队」的空档。与 [pollOnce] 里
     * 「判定存活 + 写已处理」那把门禁是同一个做法。
     *
     * 只许放纯内存写入：持锁期间不能有网络 / 宿主调用，否则 [stop] 会被拖住。
     *
     * @return true = 这一轮还活着、[write] 已执行
     */
    private inline fun writeLyricsIfAlive(gen: Int, write: () -> Unit): Boolean = synchronized(this) {
        if (generation.get() == gen) {
            write()
            true
        } else {
            false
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
        // 仅测试：桩直接给出（完整队列, 状态对象），字段表仍按真实方式解析
        queueStateOverrideForTest?.let { read ->
            val (list, state) = read() ?: return null
            return QueueStateRead(list, state, queueStateFields(state))
        }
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
                if (currentList == null || v.size > currentList.size) {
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
        val f = extractItemFields(entry, depth) ?: return null
        return if (f.id.isBlank()) null else f.id to f.path
    }

    /**
     * 从队列条目里挖出 `PiscesMediaItem` 的全部六个字段（解析见 [PiscesItemText]）。
     *
     * 队列条目结构（实测 `com.xuncorp.spc.core.queue.Ϳ`）：
     * ```
     * class Ϳ<E>(val int, val E)   // E 就是 PiscesMediaItem
     * ```
     * 即「(位置索引, 曲目)」二元组。泛型擦除后 `E` 编译成 `Object`，
     * 所以按**字段类型**找对象，不能按名字（名字被混淆成 `?`）。
     *
     * `PiscesMediaItem` 的 getter 名字同样被混淆，但它的 `toString`
     * 模板是固定的 —— 这是最稳的取值方式（我们从常量池里确认过这个模板）。
     * 接管恢复的队列要用标题、歌手、专辑，所以取的是全部字段而不只是 id 与 path。
     */
    private fun extractItemFields(entry: Any, depth: Int = 0): PiscesItemText.Fields? {
        if (depth > 3) return null

        // 1) 本身是 PiscesMediaItem：从 toString 里解析
        runCatching { PiscesItemText.find(entry.toString()) }.getOrNull()?.let { return it }

        // 2) 否则遍历字段找内层对象（跳过基本类型与 String）
        for (f in entry.javaClass.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
            f.isAccessible = true
            val v = runCatching { f.get(entry) }.getOrNull() ?: continue
            if (v is String || v is Number || v is Boolean) continue
            extractItemFields(v, depth + 1)?.let { return it }
        }
        return null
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

    /**
     * 采一次进度喂给 AMLL 外部源；任何失败静默降级（不采样=快照保持旧值）。
     *
     * @return 这一轮真正采到的位置（毫秒）；这一轮没采到返回 null（快照里留着的是以前某一轮的）
     */
    private fun sampleProgress(): Long? {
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
            return null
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
            return pisces.positionMs
        }
        // 次优：官方 PlaybackExtensionPoint.onPositionUpdated / onSeekTo 回调。
        // 不依赖反射且无歌词曲目同样有真实进度，避免 Pisces 探测失败时退回 getLyricsTime() 卡在 0:00。
        val callbackSample = readHostCallbackPosition()
        if (callbackSample != null) {
            val (callbackPos, callbackAt) = callbackSample
            sampledPositionMs = callbackPos
            AmllExternalPlayback.reportProgress(callbackPos, speed, callbackAt)
            feedListenReporter(callbackPos)
            return callbackPos
        }
        // 兜底：歌词行时间轴（现状，S5 迟滞兜底）
        val positionMs = readLyricsTime() ?: return null
        sampledPositionMs = positionMs
        AmllExternalPlayback.reportProgress(positionMs, speed)
        feedListenReporter(positionMs)
        return positionMs
    }

    /** 官方 PlaybackExtensionPoint 回调送来的最新播放进度（毫秒）。 */
    @Volatile
    private var hostCallbackPositionMs: Long = 0L

    /** [hostCallbackPositionMs] 的打点时间（System.nanoTime）；0 表示尚未收到或已重置。 */
    @Volatile
    private var hostCallbackAtNanos: Long = 0L

    /**
     * 由 [KugouLyricsExtension] 的 `onPositionUpdated` / `onSeekTo` 喂入宿主真实播放位置。
     */
    fun onHostPositionCallback(positionMs: Long, isSeek: Boolean = false) {
        val clamped = positionMs.coerceAtLeast(0L)
        hostCallbackPositionMs = clamped
        hostCallbackAtNanos = System.nanoTime()
        if (isSeek && AmllExternalPlayback.currentUri() != null) {
            val speed = readPlaybackSpeed() ?: 1f
            AmllExternalPlayback.notifySeek(clamped, speed)
        }
    }

    /** 读取 3 秒内有效的官方回调进度（位置毫秒 + 真实打点时间）；过期或无回调返回 null。 */
    private fun readHostCallbackPosition(): Pair<Long, Long>? {
        val at = hostCallbackAtNanos
        if (at <= 0L) return null
        val ageNanos = System.nanoTime() - at
        if (ageNanos < 0L || ageNanos > 3_000_000_000L) return null
        return hostCallbackPositionMs to at
    }

    /** 本轮采样到的播放位置（毫秒）；给缓冲条判定用（BufferIndicator），采不到为 null。 */
    @Volatile
    private var sampledPositionMs: Long? = null

    /** 清空采样归属（离开酷狗曲目 / 读不到当前曲目时）：下一首/回归的曲目重新按「第一眼不采信」处理。 */
    private fun clearSamplingOwner() {
        lastPolledId = null
        sampledForId = null
        trustedPositionMs = null
        sampledPositionMs = null
        hostCallbackAtNanos = 0L
    }


    /** 上一轮轮询读到的当前曲目：用来认出「切歌后的第一轮」（见 [sampledPositionOf]）。 */
    @Volatile
    private var lastPolledId: String? = null

    /**
     * 最近一次**采信**的采样属于哪一首。
     *
     * 只有这一首上一轮就已经是当前曲目时采的样才算它的：切歌后的第一轮，进度 / 歌词轴可能还是
     * 上一首的读数（真机日志里切歌那一拍读到过上一首的 320163ms）。
     */
    @Volatile
    private var sampledForId: String? = null

    /** 最近一次**采信**的采样值（毫秒），与 [sampledForId] 配套；没采信过为 null。 */
    @Volatile
    private var trustedPositionMs: Long? = null

    /**
     * [trackId] 最近一次采信的播放位置（毫秒）；它不是当前曲目、或者还没采到返回 null。
     *
     * 给要动宿主队列的地方判断「当前曲目播到哪了」用（见 [QueueSyncPolicy] 与
     * `PlaybackBridge` 重建队列后的进度恢复）。读不到位置时那些地方都按「别乱动」处理，
     * 所以宁可返回 null，也不交出一首别的歌的进度。
     */
    fun sampledPositionOf(trackId: String): Long? {
        sampledPositionForTest?.let { return it() }
        return if (sampledForId == trackId) trustedPositionMs else null
    }

    /**
     * 宿主的播放队列在当前曲目之后还有没有下一项；读不到返回 null。
     *
     * [QueueSyncPolicy] 用它判断「追加的歌能不能等到下次切歌再同步」—— 后面没歌的话这首播完就断档，
     * 等不得。
     */
    fun hostQueueHasNext(): Boolean? = hostHasNextForTest?.invoke() ?: runCatching {
        val read = readQueueState() ?: return@runCatching null
        val list = read.list ?: return@runCatching null
        val index = read.currentIndex()
        if (index < 0) null else index < list.size - 1
    }.getOrNull()

    /** 上次采样到的播放位置（毫秒），用于推导「本周期真实播放增量」与单曲循环回零检测。 */
    @Volatile
    private var lastSeenPositionMs: Long = -1L

    /** 上次采样到的曲目 ID，用于区分切歌与同曲单曲循环回零。 */
    @Volatile
    private var lastSeenTrackId: String? = null

    /** 恢复默认的上报分发（生产：专用单线程转发本地事件给 Rust 边车）。仅测试还原用。 */
    internal fun useDefaultReportDispatchForTest() {
        reportDispatch = { r -> reportExecutor.execute(r) }
    }

    /**
     * 给「恢复的队列里缺上报 id 的那一首」补信息（2026-12-12，交接文档 HANDOFF-bugfix §3.6）。
     *
     * ## 为什么要补
     *
     * 宿主队列项里只有 id、标题、歌手、专辑、地址，没有 mixsongid / album_audio_id / 封面 / 时长。
     * 还原出来的 hash 型曲目于是上报不了播放历史（两条通道都要这两个 id 之一），AMLL 的
     * 封面直供也是空的。重启后接着听的第一首恰恰就是这种曲目 —— 不补的话它永远不进播放历史。
     *
     * ## 怎么补
     *
     * 按队列项里记着的歌名 + 歌手搜一次，只认 hash 完全相同的那一条（[RestoredQueuePolicy.enrich]），
     * 补上 id、封面、时长、专辑。每首每会话只搜一次；搜不到就作罢，之后按「跳过」处理（与以前一样）。
     *
     * 跑在 [reportDispatch]（专用单线程）上，不占轮询线程；结果只替换登记队列里**仍然缺信息**的那一首
     * —— 期间用户点了歌、换了队列的话，新队列登记的是接口给的完整曲目，不能被顶掉。
     */
    private fun scheduleEnrich(trackId: String) {
        val gen = generation.get()
        // 先记「在途」再派任务：派下去的任务可能立刻就开始跑
        enrichInFlight[trackId] = gen
        val dispatched = runCatching {
            reportDispatch(Runnable {
                try {
                    val restored = registered.byId[trackId]
                    // 它已经不在登记队列里，或者已经不缺了（换了队列）：什么都不做
                    if (restored == null || !RestoredQueuePolicy.needsEnrichment(restored)) return@Runnable
                    val keyword = listOf(restored.title, restored.singer)
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                    val hits = enrichSearchForTest?.invoke(keyword)
                        ?: run {
                            // 搜不了就没有补全这一说：边车没起就先起，与切歌取流、取歌词同一条路
                            // （失败有 30 秒冷却，见 ensureSidecar）。起不来的话这首按「跳过」处理，与以前一样。
                            if (!ensureSidecar()) return@Runnable
                            runCatching { KugouApi.search(keyword) }.getOrNull()?.songs.orEmpty()
                        }
                    val merged = hits.firstNotNullOfOrNull { RestoredQueuePolicy.enrich(restored, it) }
                    if (merged == null) {
                        Diag.info(TAG, "恢复的曲目没能补全信息「${restored.title}」：没有搜到同一首（播放历史上报按跳过处理）")
                        return@Runnable
                    }
                    // 提交：重读、核对、替换在同一把锁里 —— 期间换队列、追加、剔除都插不进来，
                    // 列表与索引也不会出现一半新一半旧
                    val committed = synchronized(queueLock) {
                        val q = registered
                        val current = q.byId[trackId]
                        val index = q.list.indexOfFirst { trackIdOf(it) == trackId }
                        if (current == null || index < 0 || !RestoredQueuePolicy.needsEnrichment(current)) {
                            false
                        } else {
                            registered = RegisteredQueue(
                                q.list.toMutableList().also { it[index] = merged },
                                q.byId + (trackId to merged),
                            )
                            true
                        }
                    }
                    if (committed) {
                        Diag.info(TAG, "已为恢复的曲目补全信息「${merged.title}」（album_audio_id=${merged.albumAudioId}）")
                    }
                } finally {
                    // 只摘自己这一代的在途标记；新会话（代际不同）的同名标记不能被旧任务抹掉
                    enrichInFlight.remove(trackId, gen)
                }
            })
        }.isSuccess
        if (!dispatched) enrichInFlight.remove(trackId, gen)
    }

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
    internal fun feedListenReporter(positionMs: Long) {
        val rep = listenReporter
        val uploader = playHistoryUploader
        val usingTestMocks = rep != null || uploader != null

        val id = readCurrentTrackId() ?: return
        val prevId = lastSeenTrackId
        val last = lastSeenPositionMs
        lastSeenTrackId = id
        lastSeenPositionMs = positionMs

        val trackSwitched = prevId != null && prevId != id
        // 同曲单曲循环回零检测：上一次已播 >= 15s 且本次位置落回 0..3s，视为新开一段播放
        val restartSegment = !trackSwitched && prevId == id && last >= 15_000L && positionMs in 0L..3_000L

        if (last < 0 && !trackSwitched && !restartSegment) return
        val delta = if (last >= 0L && !trackSwitched && !restartSegment) {
            (positionMs - last).coerceIn(0L, POLL_MS * 2)
        } else {
            0L
        }
        val isPlayingTick = delta > 0L
        if (!isPlayingTick && !trackSwitched && !restartSegment) return

        if (id in enrichPending) {
            if (enrichPending.remove(id)) scheduleEnrich(id)
            return
        }
        if (id in enrichInFlight) return

        val song = registered.byId[id]
        val mix = song?.mixSongId.orEmpty().ifBlank { song?.albumAudioId.orEmpty() }
        val mx = song?.albumAudioId.orEmpty().ifBlank { song?.mixSongId.orEmpty() }

        if (!usingTestMocks) {
            // 生产模式：默认始终开启，所有通信、三链路状态机（历史 3s / CSCC 切歌 15s / 等级 30s 心跳）、
            // 本地历史合并、持久化队列与后台三线程全在 Rust 边车内完成
            reportDispatch {
                runCatching {
                    cn.spw.kugou.lite.sidecar.KugouApi.sendPlaybackEvent(
                        trackId = id,
                        mixsongid = mix,
                        mxid = mx,
                        playing = isPlayingTick,
                        deltaMs = delta,
                        restartSegment = restartSegment,
                        thresholdSec = 15,
                        hash = song?.hash.orEmpty(),
                        title = song?.title.orEmpty(),
                        singer = song?.singer.orEmpty(),
                        albumName = song?.albumName.orEmpty(),
                        albumId = song?.albumId.orEmpty(),
                        cover = song?.imageUrl.orEmpty(),
                        durationSec = song?.durationSec ?: 0,
                    )
                }.onFailure {
                    Diag.warn(TAG, "转发播放事件给 Rust 边车失败：${it.javaClass.simpleName}: ${it.message}")
                }
            }
            return
        }

        // 单测注入模式：保留对既有 Kotlin 单测判定器的兼容驱动
        reportDispatch {
            if (rep != null) {
                runCatching {
                    if (mix.isNotBlank() && mix.all { it.isDigit() }) {
                        if (rep.onSample(id, mix, playing = isPlayingTick, deltaMs = delta, restartSegment = restartSegment)) {
                            listenLogGate.onConfirmed()
                        } else if (rep.lastSampleFailed() && listenLogGate.onUnconfirmed()) {
                            unconfirmedLogCount.incrementAndGet()
                        }
                    } else if (rep.skip(id)) {
                        listenLogGate.onConfirmed()
                    }
                }
            }
            if (uploader != null) {
                runCatching {
                    if (mx.isNotBlank() && mx.all { it.isDigit() }) {
                        when (uploader.onSample(id, mx, playing = isPlayingTick, deltaMs = delta, restartSegment = restartSegment)) {
                            PlayHistoryUploader.Result.UPLOADED -> uploadLogGate.onConfirmed()
                            PlayHistoryUploader.Result.DROPPED -> {}
                            PlayHistoryUploader.Result.IDLE ->
                                if (uploader.lastSampleAttemptFailed()) uploadLogGate.onUnconfirmed()
                        }
                    } else if (trackSwitched) {
                        uploader.flush()
                    }
                }
            }
        }
    }

    /** 仅单测注入用（生产为 null，生产全部下沉至 Rust 边车 playback_report.rs）。 */
    @Volatile
    var listenReporterForTest: ListenReporter? = null

    /** 仅单测注入用（生产为 null，生产全部下沉至 Rust 边车 playback_report.rs）。 */
    @Volatile
    var playHistoryUploaderForTest: PlayHistoryUploader? = null

    private val listenReporter: ListenReporter? get() = listenReporterForTest
    private val playHistoryUploader: PlayHistoryUploader? get() = playHistoryUploaderForTest

    /** 设置页开关/阈值变更后通知 Rust 边车结账当前活跃段。 */
    fun resetListenReporterForTest() {
        if (cn.spw.kugou.lite.sidecar.SidecarManager.isRunning()) {
            runCatching {
                reportDispatch {
                    runCatching { cn.spw.kugou.lite.sidecar.KugouApi.flushPlaybackReport() }
                }
            }
        }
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
 * 一代轮询循环这一轮之后还要不要再跑。
 *
 * 既要监听还开着（[running]），也得自己这一代还是最新的一代（[ownGeneration] 等于
 * [currentGeneration]）：停止之后再启动时 `running` 又变回 true，只看它的话，
 * 旧一代循环醒来会接着轮询，与新一代并存。
 */
internal fun watchLoopAlive(running: Boolean, ownGeneration: Int, currentGeneration: Int): Boolean =
    running && ownGeneration == currentGeneration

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