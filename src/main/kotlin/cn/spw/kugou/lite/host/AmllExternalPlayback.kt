package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import javax.management.openmbean.CompositeData
import javax.management.openmbean.CompositeDataSupport
import javax.management.openmbean.CompositeType
import javax.management.openmbean.OpenType
import javax.management.openmbean.SimpleType

/**
 * 把本插件的播放状态以 AMLL「External Playback」协议推送出去。
 *
 * ## 为什么需要这个东西
 *
 * 真机实测（5 次点歌，kugou-lite.log 实证）：AMLL 对每一次 selectLyrics 都返回 false，
 * 且改投空 path 也一样拒：
 *
 *     AMLL 拒绝真实 path 与空 path（selectLyrics）：id=kugou-347B...（两条都拒）
 *
 * 根因不在 TTML、不在 path 比较，而在 AMLL 取不到「当前曲目」：它调
 * WorkshopApi.playback.getCurrentMediaItem()，而该 API 在 PF4J 插件环境里返回 null，
 * 于是 TtmlInbox.accept 里 current()?.matches(track) != true 恒成立 —— 直接拒收。
 *
 * AMLL 作者留了正规后门：ExternalPlaybackClient 每轮扫描
 *
 *     dev.gaboron.spw:type=ExternalPlayback,version=1,*
 *
 * 读 ProtocolVersion 与 Snapshot。只要有人注册这个 MBean 并推状态，
 * AmllRuntime 里 externalTrack 就非空，它会**优先用我们推的曲目**，
 * 完全绕开那条返回 null 的宿主 API。
 *
 * ## 身份对齐的关键
 *
 * AMLL 在外部模式下算出的身份是 TrackIdentity(trackId, "") —— path 恒为空。
 * 而 TrackIdentity.matches 的规则是「两端 path 都为空 → 只比 id」。
 * 因此只要我们提交 TTML 时用的 trackId 与 computeTrackId 算出的值一致，就能精确匹配。
 *
 * ## 协议要点（读 AMLL 源码反推，官方文档未随包分发）
 *
 * - ProtocolVersion 必须是 1，否则整条来源被忽略；
 * - Snapshot 是 CompositeData，缺字段会被当成空值处理；
 * - provider / sessionId / uri 任一为空 → AMLL 直接丢弃整个快照；
 * - updatedAtNanos 与当前时间差超过 15 秒 → 视为过期丢弃（所以要持续推）。
 */
internal object AmllExternalPlayback {

    private const val TAG = "amll-ext"

    /** provider 名；同时用于 ObjectName 的 key，必须唯一且稳定。 */
    const val PROVIDER = "cn.spw.kugou.lite"

    private val server: MBeanServer get() = ManagementFactory.getPlatformMBeanServer()

    private val name: ObjectName by lazy {
        ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,provider=$PROVIDER")
    }

    private val trackRevision = AtomicLong(0)
    private val revision = AtomicLong(0)

    @Volatile
    private var registered = false

    /**
     * 总开关（对应设置项「AMLL适配」）。
     *
     * ## 为什么门闩必须落在本对象内部
     *
     * 本对象的注册入口不止「插件启动」一处：publish() 内部会 start()，而
     * [LyricsRegistry] 每次切歌都会调 publish。也就是说「不再注册」不能只靠
     * 调用方自觉 —— 用户关掉「AMLL适配」后，若外部只调 close()，下一次切歌
     * publish 又会把 MBean 挂回来，AMLL 立刻退回外部播放模式（用户反馈过：
     * 歌词能显示，但封面 / 进度 / 播放控制 / 播放列表全异常）。
     *
     * 所以关闸放在这里，start() 与 publish() 两个入口都要检查。
     *
     * ## 为什么 close() 不改它
     *
     * close() 只负责注销（插件卸载也会调它），「用户是否允许接线」是另一件事；
     * 混在一起会让 close() 意外把开关永久关死，下次 publish 再也救不回来。
     */
    @Volatile
    private var enabled = true

    /** 当前曲目快照；null 表示没在播，此时 active=false。 */
    @Volatile
    private var current: Track? = null

    private data class Track(
        val uri: String,
        val title: String,
        val artist: String,
        val album: String,
        val coverUrl: String,
        val durationMs: Long,
        val positionMs: Long,
        val playing: Boolean,
        val activatedAtNanos: Long,
    )

    // ----------------------------------------------------------------
    // ④进度：真实播放进度采样
    //
    // 为什么不由 publish 直传：publish 只在切歌/元信息变化时被调，而进度每秒都在走。
    // TrackWatcher 轮询（700ms）采到 PlaybackMonitor.getLyricsTime()（javap 证实
    // public StateFlow<Long> 未混淆）后调 [reportProgress]，这里只存「最新采样」。
    // AMLL 端 currentPosition() = positionMs + (now - sampledAtNanos) * speed 外推，
    // 所以样本越新进度越准；无样本时降级 0/false/1.0（可解析占位，不崩溃）。
    @Volatile
    private var lastProgressMs: Long = 0L

    @Volatile
    private var lastProgressAtNanos: Long = 0L

    @Volatile
    private var lastProgressSpeed: Double = 1.0

    /** 上一次采样的位置：用于「位置推进判定 playing」。 */
    @Volatile
    private var previousProgressMs: Long = -1L

    /** 连续停滞计数（S5 迟滞）：getLyricsTime 按歌词行更新时粒度可超 700ms， */
    private var stallCount: Int = 0

    /** 最近一次显式 seek 目标（毫秒）与护栏截止时间：防止音频引擎尚未完成缓冲时旧位置把 AMLL 进度条拉回弹。 */
    @Volatile
    private var pendingSeekTargetMs: Long = -1L

    @Volatile
    private var pendingSeekUntilNanos: Long = 0L

    /**
     * 显式跳转通知（来自 AMLL 拖动进度条或宿主 `onSeekTo`）：
     * 立即锁定目标进度并在 [holdMs] 窗口内忽略引擎尚未跟上的旧位置采样，杜绝进度条回弹。
     */
    fun notifySeek(positionMs: Long, speed: Float = lastProgressSpeed.toFloat(), holdMs: Long = 1_500L) {
        val clamped = positionMs.coerceAtLeast(0L)
        val now = System.nanoTime()
        synchronized(this) {
            previousProgressMs = clamped
            lastProgressMs = clamped
            lastProgressAtNanos = now
            lastProgressSpeed = if (speed.isFinite() && speed in 0.1f..8.0f) speed.toDouble() else 1.0
            stallCount = 0
            pendingSeekTargetMs = clamped
            pendingSeekUntilNanos = now + holdMs.coerceAtLeast(0L) * 1_000_000L
        }
        revision.incrementAndGet()
    }

    /**
     * TrackWatcher 轮询采样回调：位置 + 速度 + 真实采样时刻。
     *
     * playing 判定用两次采样位置推进（任务书要求）：位置在动=在播。
     * 单次采样无法区分「暂停」与「刚 seek 回原位」，推进判定是可得的
     * 最稳信号；宿主 AMLL 端还有 sampledAtNanos 外推兜底，误差可控。
     */
    fun reportProgress(positionMs: Long, speed: Float, sampledAtNanos: Long = System.nanoTime()) {
        val clamped = positionMs.coerceAtLeast(0L)
        val safeAt = if (sampledAtNanos > 0L) sampledAtNanos else System.nanoTime()
        synchronized(this) {
            if (pendingSeekTargetMs >= 0L) {
                if (safeAt < pendingSeekUntilNanos) {
                    if (kotlin.math.abs(clamped - pendingSeekTargetMs) <= 2_500L) {
                        // 音频引擎已追上 seek 目标，解除护栏
                        pendingSeekTargetMs = -1L
                        pendingSeekUntilNanos = 0L
                    } else {
                        // 引擎仍在吐出 seek 前的旧位置：直接丢弃，防止 AMLL 进度条回弹
                        return
                    }
                } else {
                    pendingSeekTargetMs = -1L
                    pendingSeekUntilNanos = 0L
                }
            }
            // 乱序到达的过时样本（例如旧的回调打点）不得覆盖更新的样本
            if (lastProgressAtNanos > 0L && safeAt < lastProgressAtNanos) return
            // 连续播放期间的微小回退抖动（<=1.5s，多因不同进度源切换或缓冲抖动）不回拉进度条
            if (lastProgressAtNanos > 0L && clamped < lastProgressMs && (lastProgressMs - clamped) <= 1_500L && effectivePlaying()) {
                return
            }
            previousProgressMs = lastProgressMs
            lastProgressMs = clamped
            lastProgressAtNanos = safeAt
            lastProgressSpeed = if (speed.isFinite() && speed in 0.1f..8.0f) speed.toDouble() else 1.0
            // S5（审查）迟滞：位置推进立即判在播；位置相等只累计停滞，连续
            // STALL_THRESHOLD_FOR_PAUSE 次（≈2.1s @700ms 轮询）才判暂停。
            // 背景：getLyricsTime 可能按歌词行更新（行间隔可超一个轮询周期），
            // 无迟滞时播放中会反复翻转 playing。
            stallCount = if (clamped > previousProgressMs && previousProgressMs >= 0) 0 else stallCount + 1
        }
    }

    /**
     * playing 实时判定：优先直读宿主真实播放态（`PlaybackBridge.isHostPlaying()`），
     * 避免旧版「位置停滞 3 轮（≈2.1s）才判暂停」导致的暂停延迟、歌词继续外推与回拖误判。
     * 仅在宿主播放态不可得（返回 null，如单测或启动极早期）时回退至位置推进迟滞判定。
     */
    private fun effectivePlaying(): Boolean {
        val hostPlaying = runCatching { PlaybackBridge.isHostPlaying() }.getOrNull()
        if (hostPlaying != null) return hostPlaying
        return playingByProgress()
    }

    /** 兜底 playing 判定：位置推进 → 在播；连续 [STALL_THRESHOLD_FOR_PAUSE] 次停滞 → 暂停。 */
    private fun playingByProgress(): Boolean {
        // 读到的两个值可能跨一次采样更新，但误差方向只会更保守（不会谎报在播）。
        val prev = previousProgressMs
        val cur = lastProgressMs
        if (prev < 0) return false
        if (cur > prev) return true
        // 停滞：只有累计满阈值才判暂停（采样尚无历史时 stallCount 已含首次采样计数）
        return stallCount < STALL_THRESHOLD_FOR_PAUSE
    }

    // ----------------------------------------------------------------
    // Lyrics 属性（P0）：外部模式下 AMLL 的唯一歌词来源
    //
    // 为什么必须有：_amllsrc AmllRuntime.externalDocument —— externalTrack 非空时
    // 歌词文档只来自本 MBean 的 Lyrics 属性（ExternalPlaybackClient.lyrics 读
    // CompositeData），selectLyrics/TTML 投喂通道被整体绕过：提交再成功也不渲染。
    // 属性缺失 => externalDocument(null) => 歌词整页空白。

    /** 待取歌词缓存；换曲/clear 时清空，避免换歌窗口里 AMLL 拿到上一首的歌词。 */
    @Volatile
    private var pendingLyrics: PendingLyrics? = null

    /** 歌词内容版本：AMLL 靠 revision 判断是否需要重载文档，换内容必须抬。 */
    private val lyricsRevision = AtomicLong(0)

    /** 一份待取歌词；trackId 是 Snapshot 的 uri（raw kugou-xxx，非 external 形态）。 */
    private data class PendingLyrics(val trackId: String, val ttml: String, val revision: Long)

    /** S5 迟滞阈值：连续停滞这么多次采样（@700ms 轮询 ≈2.1s）才判暂停。 */
    private const val STALL_THRESHOLD_FOR_PAUSE = 3

    /**
     * AMLL 端限额：content/spl 各 <= 2_000_000 字符（ExternalPlaybackClient.lyrics），
     * 超限整条丢弃；与其递一份注定被丢的文档，不如在我们端就拒掉。
     */
    private val MAX_LYRICS_CHARS = 2_000_000

    /**
     * 缓存当前曲目的歌词（TTML 形态，由 AmllBridge 的 worker 在转换成功后调用）。
     *
     * 校验失败（超长 / 非 XML）不写入并记中文日志（R22 可诊断）：AMLL 对 null
     * Lyrics 的处理是「歌词页空白但不崩溃」，属可接受降级，绝不能让它收到
     * 解析必然失败的伪 TTML。
     */
    fun offerLyrics(trackId: String, ttml: String) {
        if (trackId.isBlank() || ttml.isBlank()) return
        val trimmed = ttml.trim()
        // format="ttml" 要求 content 是 XML（AMLL 端 TtmlReader 直接 read(content)），
        // 非 XML 文本谎报成 ttml 只会让 AMLL 解析抛异常，这里提前拦截。
        if (!trimmed.startsWith("<")) {
            Diag.debug(TAG, "歌词缓存被拒：非 TTML 内容（不以 < 开头）trackId=$trackId")
            return
        }
        if (trimmed.length > MAX_LYRICS_CHARS) {
            Diag.debug(TAG, "歌词缓存被拒：超长 content=${trimmed.length}（限额 $MAX_LYRICS_CHARS）")
            return
        }
        synchronized(this) {
            val existing = pendingLyrics
            // 相同内容重复 offer（预取重复登记）不抬 revision：否则 AMLL 每轮都重载歌词。
            if (existing?.trackId == trackId && existing.ttml == trimmed) return
            pendingLyrics = PendingLyrics(trackId, trimmed, lyricsRevision.incrementAndGet())
        }
    }

    /**
     * 构造 AMLL 的 Lyrics 属性值；未在播 / 缓存为空 / 身份不匹配都返回 null。
     *
     * 身份门禁为什么必须：AMLL 端用 sessionId/trackRevision/uri 与 Snapshot 当前值
     * 做数据类全等比较，不一致直接判 null。我们端先做同样校验，保证给出的
     * CompositeData 不会被 AMLL 丢掉，也杜绝「换歌瞬间拿到上一首歌词」的错配
     * （与 R5「歌词绝不错配到上一首」同一精神）。
     */
    private fun lyricsData(): CompositeData? {
        val track = current ?: return null
        val pending = pendingLyrics ?: return null
        if (pending.trackId != track.uri) return null
        return CompositeDataSupport(
            lyricsType, LYRICS_KEYS,
            arrayOf<Any?>(
                "ttml",               // format
                pending.ttml,         // content（XML，AMLL 端 TtmlReader 直读）
                "",                   // spl（走 TTML 路线，恒空）
                0L,                   // offsetMs（R6：时间轴一个都不改）
                pending.revision,     // revision
                sessionId,            // sessionId（与 Snapshot 同源，必然全等）
                trackRevision.get(),  // trackRevision（同上）
                track.uri,            // uri（同上）
            ),
        )
    }

    /** sessionId：进程内稳定即可（AMLL 只要求非空且一致）。 */
    private val sessionId: String by lazy { "kugou-lite-${ProcessHandle.current().pid()}" }

    /** 注册 MBean。重复调用安全；失败只记日志，绝不影响宿主。 */
    fun start() {
        // 总开关关着就绝不注册：publish() 也会走到这里，所以这道检查是
        // 「关闭后一次都不再注册」的最后一道闸。
        if (!enabled) return
        // 不能只信 registered 标志：MBean 可能被外部（或测试 tearDown）注销，
        // 此时标志仍为 true，会导致后续永远注册不上且不自知。
        if (registered && runCatching { server.isRegistered(name) }.getOrDefault(false)) return
        try {
            // 为什么不用 StandardMBean 裸构造（踩坑记录，R15）：
            // JMX 规范把「setXxx 单参数且无对应 getter」的接口方法登记为**可写属性**，
            // 不进 MBeanInfo.operations。而 AMLL 端 ExternalPlaybackClient.volume 只在
            // operations 里找 setVolume(int)（找不到返回 false → 音量调节直接失效）。
            // 真机表现会是「AMLL 音量滑块一动就报未接受」。所以这里用 customizeMBeanInfo
            // 把 setVolume 从 attributes 挪进 operations —— invoke 的路由走 StandardMBean
            // 的接口方法表，不受 MBeanInfo 呈现影响，行为不变、可被发现。
            // G13：setVolume 返回 Boolean 后，StandardMBean 自省自动把它归为
            // operation（非 void 返回 = 方法而非可写属性），无需手造 MBeanInfo。
            // 旧的手造覆写（S2 按属性名 "Volume" 过滤 + 补 "void" operation）
            // 从根上删除——改返回类型是唯一正确解，任何 MBeanInfo 改写都有
            // 与 StandardMBean 缓存行为不一致的风险。
            val bean = StandardMBean(Receiver(), ExternalPlaybackMBean::class.java, false)
            if (server.isRegistered(name)) server.unregisterMBean(name)
            server.registerMBean(bean, name)
            registered = true
            Diag.debug(TAG, "外部播放源已注册：${name.canonicalName}")
            // 注册后复核一次：setEnabled(false) 若恰好在这期间插进来，它的
            // close() 跑在 registerMBean 之前（那时我们还没挂上），注销不到我们。
            // 不补这一刀，漏网的 MBean 会让 AMLL 一直停在外部播放模式。
            if (!enabled) close()
        } catch (e: Exception) {
            // 注册失败绝不影响宿主：只是 AMLL 那边继续走它原来的（会失败）路径。
            Diag.debug(TAG, "注册外部播放源失败（忽略）：${e.message}")
        }
    }

    /** 推送当前曲目。同一首歌只更新进度；换歌才抬 trackRevision。 */
    fun publish(
        trackId: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        positionMs: Long,
        playing: Boolean,
        // ①封面直供：AMLL 端 artworkKey = trackId + coverUrl，空串=不加载封面（可接受）。
        // TrackWatcher 传 song.coverUrl(500)（http 直链），经 TrackMeta 随切歌登记。
        coverUrl: String? = null,
    ) {
        if (trackId.isBlank()) return
        // 总开关关着，连快照都不更新：留着 current 会让 currentExternalTrackId()
        // 依旧返回外部身份，AmllBridge 提交 TTML 时就会用 external 形态 ——
        // 而 AMLL 那边并没有这条外部曲目，提交必然被拒（等于把歌词也一起废掉）。
        if (!enabled) return
        start()
        val previous = current
        // 换歌才抬 trackRevision：AMLL 靠它判断「是否同一首」，
        // 每次进度更新都抬会让它把同一首歌当成新歌反复重载歌词。
        if (previous?.uri != trackId) {
            trackRevision.incrementAndGet()
            // 换歌时立刻清空上一首的 TTML 缓存，避免切到无歌词曲目时残留旧词。
            pendingLyrics = null
            // S6（审查，顺手）：换曲清进度采样——旧歌的 positionMs 会随新歌 Snapshot
            // 泄漏一个轮询周期（≤700ms），清掉更干净。
            synchronized(this) {
                lastProgressMs = 0L
                previousProgressMs = -1L
                lastProgressAtNanos = 0L
                lastProgressSpeed = 1.0
                stallCount = 0
                pendingSeekTargetMs = -1L
                pendingSeekUntilNanos = 0L
            }
            current = Track(
                uri = trackId, title = title, artist = artist, album = album,
                coverUrl = coverUrl.orEmpty(),
                durationMs = durationMs.coerceAtLeast(0), positionMs = positionMs.coerceAtLeast(0),
                playing = playing, activatedAtNanos = System.nanoTime(),
            )
        } else {
            // G6（C2，真机 2026-11-28「点歌首播那首元数据全空」案）：同曲补推发生在
            // meta 补登之前时（playQueue markCurrent 先于 TrackWatcher putMeta），
            // 本次参数是空串/0。空值不得覆盖已有非空值——否则先填好的元数据被
            // 打回空白；durationMs=0 还会让 AMLL 端位置钳制失效、进度条跑飞。
            current = previous.copy(
                title = title.ifBlank { previous.title },
                artist = artist.ifBlank { previous.artist },
                album = album.ifBlank { previous.album },
                coverUrl = coverUrl?.takeIf { it.isNotBlank() } ?: previous.coverUrl,
                durationMs = if (durationMs > 0) durationMs else previous.durationMs,
                positionMs = positionMs.coerceAtLeast(0),
                playing = playing,
            )
        }
        revision.incrementAndGet()
    }

    /** 停止推送（没在播 / 插件卸载）。AMLL 会退回宿主原生曲目。 */
    fun clear() {
        current = null
        // 歌词缓存一并清：clear 之后的窗口里 AMLL 若仍活跃会反复读 Lyrics，
        // 旧词必须立即消失（lyricsData 的身份门禁也会兜底，这里双保险）。
        pendingLyrics = null
        // 进度采样一并清（⑥）：否则 playingByProgress() 还会拿旧样本判「在播」，
        // 快照 active=false 但 playing=true，AMLL 端时钟状态与事实脱节。
        synchronized(this) {
            lastProgressMs = 0L
            previousProgressMs = -1L
            lastProgressAtNanos = 0L
            lastProgressSpeed = 1.0
            pendingSeekTargetMs = -1L
            pendingSeekUntilNanos = 0L
        }
        revision.incrementAndGet()
    }

    /**
     * 清空当前曲目与计数器（不注销 MBean）。
     *
     * 给测试做隔离用：这是个进程级单例，若不显式清理，一个测试类推送的曲目
     * 会污染另一个测试类对「提交身份」的断言。
     *
     * 同时把总开关复位为 true：同样是进程级单例，某个用例关掉开关后若不还原，
     * 后面所有测试类的 publish/start 都会静默失效，排查起来极费劲。
     */
    internal fun reset() {
        enabled = true
        current = null
        pendingLyrics = null
        trackRevision.set(0)
        revision.set(0)
        lyricsRevision.set(0)
        synchronized(this) {
            lastProgressMs = 0L
            previousProgressMs = -1L
            lastProgressAtNanos = 0L
            lastProgressSpeed = 1.0
            pendingSeekTargetMs = -1L
            pendingSeekUntilNanos = 0L
        }
    }

    /**
     * 设置总开关（对应设置页「AMLL适配」）。
     *
     * - false：立即关闸，并把已注册的 MBean 注销掉，让 AMLL 退回原生界面；
     *   用户反馈过只关桥不注销时的副作用 —— 歌词能显示了，但封面 / 进度 /
     *   播放控制 / 播放列表全都被外部播放源接管而异常。
     * - true：只放开闸门，**不**在这里注册 —— 注册留给下一次 publish
     *   （有曲目要推时才该占住 AMLL 的外部播放位置），避免插件刚启动、
     *   还没播任何歌就抢走 AMLL 的界面控制权。
     *
     * close() 内部不改 enabled，所以「关 → 开」不会被粘死。
     */
    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) close()
        Diag.info(TAG, "AMLL 外部播放源已${if (value) "启用（等下次推送时注册）" else "停用并注销"}")
    }

    /** 注销 MBean。插件卸载 / 关闭「AMLL适配」时调用，避免留下悬空来源。 */
    fun close() {
        current = null
        runCatching { if (server.isRegistered(name)) server.unregisterMBean(name) }
        registered = false
    }

    /**
     * 按 AMLL 的算法算出 external trackId：
     *
     *     "external:" + [endpoint, provider, sessionId, trackRevision, uri]
     *                  .joinToString("") { "${it.length}:$it" }
     *
     * 必须逐字符一致 —— 这是我们提交 TTML 时该用的 trackId。
     */
    fun computeTrackId(
        endpoint: String,
        provider: String,
        sessionId: String,
        trackRevision: Long,
        uri: String,
    ): String {
        val parts = listOf(endpoint, provider, sessionId, trackRevision.toString(), uri)
        return "external:" + parts.joinToString("") { "${it.length}:$it" }
    }

    /** 当前推送的原始 trackId（如 kugou-xxx）；未推送时为 null。 */
    fun currentUri(): String? = current?.uri

    /** 测试缝：不经 MBean 直接读 Snapshot（AmllLyricsIdentitySyncTest 校验字段同源）。 */
    internal fun getSnapshotPublicForTest(): javax.management.openmbean.CompositeData = snapshotData()

    /** 测试缝（A-4）：读 R23 开关态（feedBridge 停用早退判据）。不捆绑 registered——
     *  桥投喂只该由用户开关（setEnabled）决定；注册失败是另一个可诊断问题，
     *  不该让歌词被静默吞掉。 */
    internal val isEnabledForTest: Boolean get() = enabled

    /**
     * 测试缝（G13）：把同一份 Receiver 注册到测试指定的 server/name，
     * 让 AmllVolumeContractTest 按真机注册路径（StandardMBean + 接口反射自省）
     * 走 AMLL 的两步契约（operations 发现 → invoke 验返回值）。
     */
    internal fun registerMBeanForTest(server: javax.management.MBeanServer, name: javax.management.ObjectName) {
        server.registerMBean(StandardMBean(Receiver(), ExternalPlaybackMBean::class.java, false), name)
    }

    /** external 身份五元组（endpoint/playbackProvider/sessionId/trackRevision/uri）；未推送时 null。 */
    data class ExternalIdentity(
        val endpoint: String,
        val playbackProvider: String,
        val sessionId: String,
        val trackRevision: Long,
        val uri: String,
    )

    /**
     * ⑤底栏：给 AmllBridge 用的只读身份快照。
     *
     * 底栏 submitExternalFooter 需要与 PlaybackIdentity.External 数据类全等的五元组，
     * 必须与 computeTrackId 用的同源取值（同一 sessionId/trackRevision/uri），
     * 否则 AMLL 端 matches 恒 false，底栏照样被拒。
     */
    fun externalIdentitySnapshot(): ExternalIdentity? {
        val track = current ?: return null
        return ExternalIdentity(
            endpoint = name.canonicalName,
            playbackProvider = PROVIDER,
            sessionId = sessionId,
            trackRevision = trackRevision.get(),
            uri = track.uri,
        )
    }

    /** 当前该用的 external trackId；未推送曲目时为 null。 */
    fun currentExternalTrackId(): String? {
        val track = current ?: return null
        return computeTrackId(
            endpoint = name.canonicalName,
            provider = PROVIDER,
            sessionId = sessionId,
            trackRevision = trackRevision.get(),
            uri = track.uri,
        )
    }

    private val SNAPSHOT_KEYS = arrayOf(
        "active", "provider", "sessionId", "revision", "trackRevision",
        "uri", "title", "artist", "album", "coverUrl",
        "durationMs", "positionMs", "sampledAtNanos", "playing",
        "activatedAtNanos", "updatedAtNanos", "volumePercent", "playbackSpeed",
        "playbackMode", "queueAvailable", "spectrumAvailable",
    )

    private val SNAPSHOT_TYPES: Array<OpenType<*>> = arrayOf(
        SimpleType.BOOLEAN, SimpleType.STRING, SimpleType.STRING, SimpleType.LONG, SimpleType.LONG,
        SimpleType.STRING, SimpleType.STRING, SimpleType.STRING, SimpleType.STRING, SimpleType.STRING,
        SimpleType.LONG, SimpleType.LONG, SimpleType.LONG, SimpleType.BOOLEAN,
        SimpleType.LONG, SimpleType.LONG, SimpleType.INTEGER, SimpleType.DOUBLE,
        SimpleType.STRING, SimpleType.BOOLEAN, SimpleType.BOOLEAN,
    )

    private val snapshotType: CompositeType by lazy {
        try {
            CompositeType("ExternalPlaybackSnapshot", "Kugou Lite 外部播放快照", SNAPSHOT_KEYS, SNAPSHOT_KEYS, SNAPSHOT_TYPES)
        } catch (_: Exception) {
            // 平台 MBeanServer 上同结构类型可能已被注册（重复 start / 并发）——
            // 复用它，否则每轮都会抛。
            server.getMBeanInfo(name).attributes // 触发一次读取，失败则抛给上层
            CompositeType("ExternalPlaybackSnapshot", "Kugou Lite 外部播放快照", SNAPSHOT_KEYS, SNAPSHOT_KEYS, SNAPSHOT_TYPES)
        }
    }

    /** Lyrics 属性键集：ExternalPlaybackClient.lyrics 逐项读取，缺键按空值处理。 */
    private val LYRICS_KEYS = arrayOf(
        "format", "content", "spl", "offsetMs", "revision", "sessionId", "trackRevision", "uri",
    )

    private val LYRICS_TYPES: Array<OpenType<*>> = arrayOf(
        SimpleType.STRING, SimpleType.STRING, SimpleType.STRING, SimpleType.LONG,
        SimpleType.LONG, SimpleType.STRING, SimpleType.LONG, SimpleType.STRING,
    )

    private val lyricsType: CompositeType by lazy {
        CompositeType("ExternalPlaybackLyrics", "Kugou Lite 外部歌词文档", LYRICS_KEYS, LYRICS_KEYS, LYRICS_TYPES)
    }

    /** 构造 AMLL 能解析的 Snapshot。字段名必须与 ExternalPlaybackClient 读的一致。 */
    private fun snapshotData(): CompositeData {
        val track = current
        val values = arrayOf<Any?>(
            track != null,                  // active
            PROVIDER,                       // provider
            sessionId,                      // sessionId
            revision.get(),                 // revision
            trackRevision.get(),            // trackRevision
            track?.uri ?: "",               // uri
            track?.title ?: "",             // title
            track?.artist ?: "",            // artist
            track?.album ?: "",             // album
            track?.coverUrl ?: "",          // coverUrl（①封面直供）
            track?.durationMs ?: 0L,        // durationMs
            // ④进度：经 reportProgress 采样的真实值；无宿主样本时降级占位（可解析不崩溃）。
            lastProgressMs,                 // positionMs
            lastProgressAtNanos.takeIf { it > 0 } ?: System.nanoTime(),  // sampledAtNanos
            effectivePlaying(),             // playing（优先直读宿主真实播放态，不可得时回退位置推进判定）
            track?.activatedAtNanos ?: 0L,  // activatedAtNanos
            // updatedAtNanos 改为「采样时打点」：读快照现取会让 15s 过期判定永不触发，
            // 停止采样后（播本地文件等）外部源会卡死在上一首（真机缺陷，第 ⑥ 项同步修）。
            lastProgressAtNanos.takeIf { it > 0 } ?: System.nanoTime(),  // updatedAtNanos（>15s 丢弃）
            // ②音量：读宿主 AppConfig.getVolume()（javap 证实未混淆，float 0..1），
            // 失败降级 100（R22：中文日志一次性诊断，绝不抛出拖垮 Snapshot）。
            hostVolumePercent(),            // volumePercent
            lastProgressSpeed,              // playbackSpeed（④：PlaybackController.getPlaybackSpeed 采样）
            runCatching { HostQueueReader.readPlaybackMode() }.getOrNull().orEmpty(), // playbackMode
            runCatching { TrackWatcher.snapshot().isNotEmpty() }.getOrDefault(false), // queueAvailable
            runCatching { AmllPlayerExtensions.isSpectrumAvailable() }.getOrDefault(false), // spectrumAvailable
        )
        return CompositeDataSupport(snapshotType, SNAPSHOT_KEYS, values)
    }

    // ----------------------------------------------------------------
    // ②音量：宿主音量反射读取（R18-R21）
    //
    // AppConfig.getVolume(): float（javap 证实 public 未混淆，范围 0..1）。
    // 定位结果必须缓存（R21）：Snapshot 每秒被 AMLL 轮询一次，不能每轮重跑
    // Class.forName。失败记一次中文日志并降级 100（R22），不缓存失败——
    // 宿主类加载好后下一轮自然恢复。
    @Volatile
    private var appConfigMethod: java.lang.reflect.Method? = null

    @Volatile
    private var appConfigInstance: Any? = null

    @Volatile
    private var volumeLookupFailed = false

    /** 读宿主音量百分比（0..100）；读不到降级 100（等于「不知道就显示满格」的旧行为）。 */
    internal fun hostVolumePercent(): Int {
        val method = appConfigMethod
        val inst = appConfigInstance
        if (method != null && inst != null) {
            return runCatching { ((method.invoke(inst) as Float) * 100).toInt().coerceIn(0, 100) }
                .getOrDefault(100)
        }
        if (volumeLookupFailed) return 100
        return try {
            val cls = Class.forName("com.xuncorp.voxzen.util.AppConfig", true, AmllExternalPlayback::class.java.classLoader)
            val m = cls.getMethod("getVolume").apply { isAccessible = true }
            val i = cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
                ?: return 100
            appConfigMethod = m
            appConfigInstance = i
            ((m.invoke(i) as Float) * 100).toInt().coerceIn(0, 100)
        } catch (t: Throwable) {
            // R22：定位失败必须可诊断。用只记一次的告警，避免 AMLL 每秒轮询刷屏。
            // S3（审查）：宿主类还没加载（ClassNotFoundException）是时序问题而非缺陷，
            // 不能置永久降级标志——否则注释里说的「下一轮自然恢复」永不发生；
            // 其他异常（如方法签名变更）才是真失败，保持永久降级防刷屏。
            if (t !is ClassNotFoundException) {
                volumeLookupFailed = true
            }
            Diag.debug(TAG, "读宿主音量失败（降级 100）：${t.javaClass.simpleName}: ${t.message}")
            100
        }
    }

    /**
     * MBean 接口。
     *
     * 除了两个只读属性，还必须提供 seekTo —— 否则 AMLL 会把播放跳转当成
     * 「外部音源未接受跳转」直接报错（真机截图确认）。原因见 AmllRuntime.seekCurrent：
     *
     *     val track = externalTrack
     *     if (track == null) WorkshopApi.playback.seekTo(target)   // 宿主自己跳
     *     else check(external.seek(track, target))                // 转给外部源
     *
     * 一旦我们注册了这个 MBean，externalTrack 就非空，AMLL 不再自己跳，
     * 而是调我们的 seekTo；不实现就必然抛异常。所以我们把它转回宿主。
     */
    interface ExternalPlaybackMBean {
        fun getProtocolVersion(): Int
        fun getSnapshot(): CompositeData

        /** AMLL 优先用这个签名（SEEK_SIGNATURE = [String, long]）。 */
        fun seekTo(uri: String, positionMs: Long): Boolean

        /**
         * 外部模式歌词文档（P0）：externalTrack 非空时 AMLL 只从这里拿歌词
         * （AmllRuntime.externalDocument → ExternalPlaybackClient.lyrics），
         * selectLyrics/TTML 通道被绕过。null = 暂无可用文档，AMLL 按空歌词处理。
         */
        fun getLyrics(): CompositeData?

        /**
         * ②音量：百分比语义（0..100），转发 PlaybackController.changeVolume(pct/100f)。
         * 成功转发返回 true，失败返回 false。
         *
         * ## 为什么必须返回 Boolean（G13 根因，真机 2026-11-28 音量条拖动无效）
         *
         * AMLL 端 ExternalPlaybackClient.kt:86 要求 MBean invoke("setVolume") 的
         * **返回值 == true** 才算接受；旧签名 void → JMX invoke 返回 null →
         * null == true 恒 false → AMLL 抛「外部音源未接受音量操作」并被它自己
         * 吞进 stderr（不进 kugou-lite.log）。Boolean 化后 JMX 自省自动把它归为
         * operation（不再当可写属性），手造 MBeanInfo 覆写一并删除。
         */
        fun setVolume(percent: Int): Boolean

        /**
         * ③播放控制：AMLL 端 supportsTransport（ExternalPlaybackClient :70-77）要求
         * control(String,long,String,String,long) 或 play/pause/previous/next
         * 四个**无参**操作齐备，否则把外部源判为不可控制，AmllRuntime.transport
         * 回退宿主（:178-181）——底栏播放键全部失效。我们选四操作形态：
         * 转发宿主 PlaybackController 同名方法（javap 证实 public 未混淆），
         * 与 seekTo 一样只在本 MBean 注册（amllBridge 开关之下）时存在。
         */
        fun play()
        fun pause()
        fun previous()
        fun next()

        /** 统一外部控制命令（ExternalPlayback v1 最新规范）：校验身份后按 command 分发。 */
        fun control(sessionId: String, trackRevision: Long, uri: String, command: String, value: Long): Boolean

        /** 可选队列扩展：每行 `[正整数令牌, 曲名, 歌手]`，最多 500 首。 */
        fun queue(sessionId: String, trackRevision: Long, uri: String): Array<Array<String>>

        /** 可选频谱扩展：返回 `[Integer 采样率, float[] 线性 FFT 幅值, float[] 短窗幅值]`。 */
        fun spectrum(sessionId: String, trackRevision: Long, uri: String): Array<Any?>?
    }

    private class Receiver : ExternalPlaybackMBean {
        override fun getProtocolVersion(): Int = 1
        override fun getSnapshot(): CompositeData = snapshotData()
        override fun getLyrics(): CompositeData? = runCatching { lyricsData() }.getOrNull()

        private fun matchesIdentity(reqSessionId: String, reqTrackRevision: Long, reqUri: String): Boolean {
            val track = current ?: return false
            return reqSessionId == sessionId &&
                reqTrackRevision == trackRevision.get() &&
                reqUri == track.uri
        }

        // ③播放控制：统一走「宿主控制器按名反射调用」。转发失败只记中文日志降级
        //（R22）：单测/宿主未就绪时安静返回 void，绝不能打断 AMLL 的轮询线程。
        private fun forwardTransport(name: String): Boolean {
            // S1（审查）：原实现「?: return」在方法缺失时直接退出，失败日志一行不打（R22）。
            // 改为「?: false」把缺失折算成失败，统一走下方日志。
            val ok = runCatching {
                PlaybackBridge.volumeForwarder()?.let { ctrl ->
                    val m = ctrl.javaClass.methods.firstOrNull {
                        it.name == name && it.parameterCount == 0
                    } ?: false
                    if (m is java.lang.reflect.Method) {
                        m.isAccessible = true
                        m.invoke(ctrl)
                        true
                    } else false
                } ?: false
            }.getOrDefault(false)
            if (!ok) Diag.debug(TAG, "转发 $name 失败（忽略）：控制器未就绪或方法缺失")
            return ok
        }

        private fun syncTransportState(playing: Boolean) {
            synchronized(this@AmllExternalPlayback) {
                current = current?.copy(playing = playing)
                lastProgressAtNanos = System.nanoTime()
                stallCount = if (playing) 0 else STALL_THRESHOLD_FOR_PAUSE
            }
            revision.incrementAndGet()
        }

        override fun play() {
            if (forwardTransport("play")) syncTransportState(true)
        }

        override fun pause() {
            if (forwardTransport("pause")) syncTransportState(false)
        }

        override fun previous() {
            forwardTransport("previous")
        }

        override fun next() {
            forwardTransport("next")
        }

        override fun control(
            sessionId: String,
            trackRevision: Long,
            uri: String,
            command: String,
            value: Long,
        ): Boolean {
            if (!matchesIdentity(sessionId, trackRevision, uri)) return false
            return when (command) {
                "play" -> forwardTransport("play").also { if (it) syncTransportState(true) }
                "pause" -> forwardTransport("pause").also { if (it) syncTransportState(false) }
                "previous" -> forwardTransport("previous")
                "next" -> forwardTransport("next")
                "seek" -> seekTo(uri, value)
                "volume" -> setVolume(value.toInt())
                "mode" -> HostQueueReader.setPlaybackMode(value.toInt()).also { ok ->
                    if (ok) revision.incrementAndGet()
                }
                "queue" -> runCatching {
                    val idx = (value - 1L).toInt()
                    val snap = TrackWatcher.snapshot()
                    if (idx !in snap.indices) return false
                    cn.spw.kugou.lite.ui.playSongsFromQueue(
                        snap,
                        idx,
                        queueSource = cn.spw.kugou.lite.ui.DiscoverSession.activeQueueSource,
                        sourceLabel = cn.spw.kugou.lite.ui.DiscoverSession.activeQueueSourceLabel,
                        sourceAction = cn.spw.kugou.lite.ui.DiscoverSession.activeQueueSourceAction,
                    )
                    true
                }.getOrDefault(false)
                else -> false
            }
        }

        override fun queue(sessionId: String, trackRevision: Long, uri: String): Array<Array<String>> {
            if (!matchesIdentity(sessionId, trackRevision, uri)) return emptyArray()
            return runCatching {
                val snap = TrackWatcher.snapshot()
                if (snap.isEmpty()) return emptyArray()
                // AMLL ExternalPlaybackClient.queue() 会自动把 Snapshot 中的当前曲目置顶为第 1 条
                // （PlayerQueueEntry("current", track.title, track.artist) + rows）。
                // 若此处仍返回含当前曲目的完整列表，AMLL 列表会多出 1 首且当前曲目重复出现。
                // 因此排除当前曲目，并从当前曲目的下一首起环形排列（紧跟「接下来播放」语义），
                // 同时保留每首在 snap 中的真实 1-based 下标作为令牌，点击切歌仍精准对应原队列。
                val rawId = uri.removePrefix("kugou-")
                val curTrack = current
                val curIdx = snap.indexOfFirst { s ->
                    cn.spw.kugou.lite.sidecar.trackIdOf(s).equals(uri, ignoreCase = true)
                }.takeIf { it >= 0 }
                    ?: snap.indexOfFirst { s ->
                        (s.hash.isNotBlank() && s.hash.equals(rawId, ignoreCase = true)) ||
                            (s.albumAudioId.isNotBlank() && s.albumAudioId.equals(rawId, ignoreCase = true))
                    }.takeIf { it >= 0 }
                    ?: snap.indexOfFirst { s ->
                        curTrack != null && curTrack.title.isNotBlank() &&
                            s.title == curTrack.title && s.singer == curTrack.artist
                    }
                if (curIdx < 0) {
                    val sample = snap.take(3).joinToString(",") { cn.spw.kugou.lite.sidecar.trackIdOf(it) }
                    Diag.info(TAG, "AMLL queue 未定位到当前曲目：uri=$uri title=${curTrack?.title} size=${snap.size} sample=[$sample]")
                }
                val orderedIndices = if (curIdx >= 0) {
                    val after = (curIdx + 1 until snap.size)
                    val before = (0 until curIdx)
                    (after + before).take(500)
                } else {
                    snap.indices.take(500)
                }
                Array(orderedIndices.size) { pos ->
                    val origIdx = orderedIndices[pos]
                    val s = snap[origIdx]
                    arrayOf((origIdx + 1).toString(), s.title, s.singer)
                }
            }.getOrDefault(emptyArray())
        }

        override fun spectrum(sessionId: String, trackRevision: Long, uri: String): Array<Any?>? {
            if (!matchesIdentity(sessionId, trackRevision, uri)) return null
            return AmllPlayerExtensions.readSpectrumFrame()
        }

        override fun setVolume(percent: Int): Boolean {
            // ②音量：转发宿主 PlaybackController.changeVolume(float 0..1)。
            // 优先复用 PlaybackBridge 已缓存的控制器句柄（它切歌时已解析好，R21）；
            // 桥还没就绪时按名反射定位（javap 证实 changeVolume(float) 未混淆），
            // 失败记中文日志降级（R22）：音量调不动只影响 AMLL 滑块，绝不能抛异常。
            // G13：返回值是 AMLL 的验收依据（invoke 结果 == true），失败必须 false。
            val clamped = percent.coerceIn(0, 100)
            val value = clamped / 100f
            val ok = runCatching {
                PlaybackBridge.volumeForwarder()?.let { ctrl ->
                    val m = ctrl.javaClass.methods.firstOrNull {
                        it.name == "changeVolume" && it.parameterCount == 1 && it.parameterTypes[0] == Float::class.javaPrimitiveType
                    } ?: false
                    if (m is java.lang.reflect.Method) {
                        m.isAccessible = true
                        m.invoke(ctrl, value)
                        true
                    } else false
                } ?: false
            }.getOrDefault(false)
            if (ok) {
                Diag.debug(TAG, "已转发音量：$clamped%")
            } else {
                Diag.debug(TAG, "转发音量失败：控制器未就绪或 changeVolume(float) 缺失")
            }
            return ok
        }

        override fun seekTo(uri: String, positionMs: Long): Boolean = runCatching {
            // 只接受「当前正在推的那首」：AMLL 可能因为时序错位把上一首的跳转发过来，
            // 盲目跳到别的曲目位置会打断用户正在听的歌。
            if (uri != current?.uri) return false
            val target = positionMs.coerceAtLeast(0L)
            notifySeek(target)
            WorkshopApi.playback.seekTo(target)
            true
        }.getOrElse {
            Diag.debug(TAG, "转发跳转失败（忽略）：${it.message}")
            false
        }
    }
}

