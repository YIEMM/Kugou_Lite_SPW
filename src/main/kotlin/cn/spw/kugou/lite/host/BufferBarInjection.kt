package cn.spw.kugou.lite.host

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import cn.spw.kugou.lite.ui.BufferCapsule
import cn.spw.kugou.lite.ui.CAPSULE_ENTER_MS
import cn.spw.kugou.lite.ui.CAPSULE_EXIT_MS
import cn.spw.kugou.lite.ui.MiniPlayerNoticeCapsule
import cn.spw.kugou.lite.ui.capsulePresenceAlpha
import cn.spw.kugou.lite.ui.capsulePresenceOffsetRatio
import cn.spw.kugou.lite.ui.capsulePresenceScale
import cn.spw.kugou.lite.ui.CAPSULE_HEIGHT
import cn.spw.kugou.lite.ui.CAPSULE_WIDTH
import cn.spw.kugou.lite.diag.Diag
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import kotlinx.coroutines.delay
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 播放栏上方提示胶囊的语义色调。 */
internal enum class MiniNoticeTone {
    Neutral,
    Warning,
    Accent,
}

/** 挂在底部播放栏上方的悬浮提示条数据。 */
internal data class MiniPlayerNotice(
    val id: Long,
    val text: String,
    val tone: MiniNoticeTone = MiniNoticeTone.Neutral,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val autoDismissMs: Long = 4500L,
)

/**
 * 底部播放栏上方提示条的全局状态（挂在 [BufferBarInjection] 同一宿主钩子上）：
 * 任意页面触发风控、登录失效、频控或无版权时直接浮现在播放栏上方，不挤占页面正文，
 * 且与缓冲胶囊共用宿主毛玻璃。
 */
internal object PlaybackNoticeBar {
    internal val current = mutableStateOf<MiniPlayerNotice?>(null)
    private val seq = AtomicLong(0L)

    fun show(
        text: String,
        tone: MiniNoticeTone = MiniNoticeTone.Neutral,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
        autoDismissMs: Long = if (actionLabel != null) 8500L else 4500L,
    ) {
        if (text.isBlank()) return
        current.value = MiniPlayerNotice(
            id = seq.incrementAndGet(),
            text = text,
            tone = tone,
            actionLabel = actionLabel,
            onAction = onAction,
            autoDismissMs = autoDismissMs,
        )
    }

    fun clear() {
        if (current.value != null) current.value = null
    }
}

/**
 * 缓冲条的状态：切歌监听线程 / 下载线程写，宿主界面线程读。
 *
 * [show] 是 Compose 快照状态，界面一侧直接订阅；写入一侧只在值**变了**的时候才赋值，
 * 每轮轮询（700ms）不至于让播放栏白白重组。
 */
internal object BufferIndicator {

    private const val TAG = "buffer"

    /**
     * 【调试开关】true = 缓冲条常驻显示（来回滑动），并把每轮判定的输入与真实结论写进日志。
     * 用户 2026-12-05 17:05：「我看不到啊，先常驻显示进度条」—— 用来在真机上看清位置和样式，
     * 并对照日志把判定调准。调完改回 false。
     *
     * 2026-12-12 按交接文档（HANDOFF-2026-12-migration.md「接手先看」）改回 false：
     * 常驻模式会每 700ms 写一条判定日志，并且播放栏上永远挂着缓冲条。
     * 样式是否已经调到位仍要用户确认；还要再看样式时临时改回 true 即可，
     * 但不要带着 true 提交。
     */
    internal const val ALWAYS_ON = false

    private val detector = BufferDetector()

    /** 当前该显示什么。 */
    internal val show = mutableStateOf<BufferShow>(BufferShow.None)

    /** 宽限期（毫秒），与 [BufferDetector] 的默认值一致。 */
    private const val SHOW_AFTER_MS = 800L

    /** 宽限期到点时看一眼「还在准备吗」用的定时器；守护线程，不拖住进程退出。 */
    private val timer = ResettableScheduledExecutor("kugou-lite-buffer")

    /** 插件停用时由 [cn.spw.kugou.lite.KugouLitePlugin.stop] 调用；下次 begin/end 会懒重建。 */
    internal fun shutdownTimerForUnload() { timer.shutdown() }

    /**
     * 正在为哪首歌做准备（取流 / 下载 / 建队），以及从什么时候开始。
     *
     * 这一段**不能靠轮询**：点歌流程在点歌的线程里先把整首歌下完才启动切歌监听，
     * 切歌后的补下载又把监听线程本身占住 —— 两种情况下轮询都不会发生。
     * 所以由 [begin] / [download] / [end] 自己把状态推给界面。
     */
    @Volatile
    private var pendingTrackId: String? = null

    /** [pendingTrackId] 是不是用户在界面点歌、但宿主还没切到的那一首（见 [beginPicked]）。 */
    @Volatile
    private var pendingIsPick = false

    @Volatile
    private var pendingSinceMs = 0L


    /** [end] 之后到这个时刻为止，轮询得出「不显示」也先不改（见 [poll]）。 */
    @Volatile
    private var holdUntilMs = 0L

    /** 只在「开始显示 / 换了显示内容」时各记一条日志，免得每轮轮询刷屏。 */
    @Volatile
    private var logged: BufferShow = BufferShow.None

    private fun publish(next: BufferShow) {
        if (show.value == next) return
        show.value = next
        if (next != logged) {
            logged = next
            when (next) {
                BufferShow.None -> Diag.info("[$TAG] 缓冲条消失")
                BufferShow.Waiting -> Diag.info("[$TAG] 缓冲条：等待宿主起播")
                is BufferShow.Downloading -> Unit // 下载进度不逐条记
            }
        }
    }

    /**
     * 开始为一首歌做准备（用户点了它 / 切到了一首没缓存的）。
     *
     * 过了宽限期还在准备，就显示「等待」—— 取流慢、还没开始下载时也要看得到。
     */
    fun begin(trackId: String) = beginInternal(trackId, picked = false)

    /**
     * 2026-12-17：界面点歌开始时调用（[cn.spw.kugou.lite.ui.BrowsePages]）。
     *
     * 与 [begin] 的区别：点歌时旧曲的切歌监听线程还在跑，它的下一次 poll(旧曲) 不应该把
     * 新点歌的 pending 当成「上一首遗留」结束掉；旧曲若是本地文件，非酷狗早退分支的整表 clear
     * 也不能清掉这里已经显示的下载进度。此标记一直保持到这次点歌流程 finally 里 end(pickedId)。
     */
    fun beginPicked(trackId: String) = beginInternal(trackId, picked = true)

    private fun beginInternal(trackId: String, picked: Boolean) {
        pendingTrackId = trackId
        pendingIsPick = picked
        pendingSinceMs = System.currentTimeMillis()
        holdUntilMs = 0L
        runCatching {
            timer.schedule({
                // 仍处于这次「等待」才推 Waiting；已有下载百分比时别退回等待态
                if (pendingTrackId == trackId && show.value == BufferShow.None) publish(BufferShow.Waiting)
            }, SHOW_AFTER_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }.onFailure { Diag.warn("[$TAG] 定时器调度失败：" + (it.message ?: it.javaClass.simpleName)) }
    }

    /** 旧曲监听读到非酷狗曲目时调用：用户正在点的新歌不能因旧曲本地文件被清掉。 */
    fun onNonKugouCurrent() {
        if (pendingIsPick && pendingTrackId != null) return
        clear()
    }

    /**
     * 终帧显示窗口（毫秒）：[end] 时若该曲正在显示 Downloading，先补推一帧 100%，
     * 让用户看到「加载完成」，窗口过后再撤下交给轮询。
     *
     * 真机缺陷 2026-12-11（用户报「有时候加载完之后，进度条不会自动到100%」）：
     * 进度节流每 1s 报一次，最后一帧是 86%/91%，end 直接清字段——胶囊从 86%
     * 直接消失/跳变，从不显示 100%；且 show 滞留旧百分比直到轮询接管。
     */
    private const val COMPLETION_FRAME_MS = 400L

    /** 终帧窗到点撤下用的定时任务，按曲目区分，防旧任务撤掉新歌的显示。 */
    @Volatile
    private var completionFrameTrackId: String? = null

    /** 准备结束（不论成败）。之后交给轮询接管。 */
    fun end(trackId: String) {
        detector.onDownloadEnd(trackId)
        // 补推 100% 终帧（真机缺陷 2026-12-11）：该曲正在显示 Downloading 时，
        // 先让界面看到「加载完成」，COMPLETION_FRAME_MS 后自动撤下。
        // 期间被新歌 download() 覆盖、或 clear() 全清，都是正确行为——
        // 撤下任务按曲目核对，旧任务撤不掉新歌的显示。
        // 终帧只属于「自己的下载显示」：换曲后新歌已在显示自己的 0%，
        // 旧曲迟到的 end 不得把 1f 终帧顶到新歌画面上。
        val showing = show.value
        if (showing is BufferShow.Downloading && downloadShownTrackId == trackId) {
            Diag.info("[$TAG] 下载完成，补推 100% 终帧「$trackId」（${COMPLETION_FRAME_MS}ms 后撤下）")
            publish(BufferShow.Downloading(1f))
            completionFrameTrackId = trackId
            runCatching {
                timer.schedule({
                    if (completionFrameTrackId == trackId) {
                        completionFrameTrackId = null
                        // 只有仍显示「本曲终帧」时才撤：期间若新内容已接管（换曲/新下载），
                        // show 已不是 1f 终帧，不能误撤
                        val cur = show.value
                        if (cur is BufferShow.Downloading && cur.fraction == 1f) {
                            publish(BufferShow.None)
                        }
                    }
                }, COMPLETION_FRAME_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            }.onFailure { Diag.warn("[$TAG] 终帧撤下调度失败：" + (it.message ?: it.javaClass.simpleName)) }
        }
        if (pendingTrackId == trackId) {
            pendingTrackId = null
            pendingIsPick = false
            // 建队刚完成时宿主还在加载，轮询会因「距切歌不足宽限期」得出不显示；
            // 再保留一个宽限期，等轮询自己判定出「还没播 → 等待」，中间就不会闪断
            holdUntilMs = System.currentTimeMillis() + SHOW_AFTER_MS
        }
    }

    /** 接管来的、还没开播过的曲目；null = 没有。见 [restoredIdle]。 */
    @Volatile
    private var restoredIdleTrackId: String? = null

    /**
     * 切歌监听线程：这首是接管宿主恢复的队列得来的，停在那儿是**等用户点播放**。
     *
     * 接管之后监听从插件一启动就在跑，恢复的队列还没播过 —— 这在判定里与
     * 「想播却播不起来」长得一模一样（都没开播、都没在播）。不区分的话，
     * 每次启动 SPW 播放栏都会挂一条「等待」的缓冲条，直到用户点播放。
     *
     * 标记之后：这一首在**第一次开播之前**一律不显示（下载中的百分比照常显示）；
     * 开播过一次就撤掉标记，之后按正常判定 —— 那时再卡住就是真的卡住了。
     */
    fun restoredIdle(trackId: String) {
        restoredIdleTrackId = trackId
    }

    /** 切歌监听线程：每轮轮询。 */
    fun poll(trackId: String, sinceSwitchMs: Long, isPlaying: Boolean?, positionMs: Long?) {
        // 2026-12-17：用户点歌后宿主还没切过去时，旧曲监听线程的 poll(旧曲) 仍会按周期进来。
        // 此时 pending 指向的是「未来要播的新曲」，既不能 end（会清掉宽限期起点导致下载进度永远 -1ms），
        // 也不能继续用旧曲的检测结果 publish(None) 把新曲刚显示出来的百分比覆盖掉。
        if (pendingIsPick && pendingTrackId != null && pendingTrackId != trackId) return
        if (pendingTrackId != null && pendingTrackId != trackId) end(pendingTrackId!!)
        val real = runCatching { detector.onPoll(trackId, sinceSwitchMs, isPlaying, positionMs) }

            .getOrDefault(BufferShow.None)
        if (real == BufferShow.None && show.value != BufferShow.None &&
            System.currentTimeMillis() < holdUntilMs
        ) {
            return // 见 end()：准备刚结束，先别撤
        }
        if (ALWAYS_ON) {
            Diag.info(
                "[$TAG] 判定 sinceSwitch=${sinceSwitchMs}ms isPlaying=$isPlaying position=${positionMs}ms " +
                    "download=${real is BufferShow.Downloading} → 真实结论=$real（常驻模式，界面一律显示滑动线）",
            )
            if (show.value !is BufferShow.Downloading) publish(BufferShow.Waiting)
            return
        }
        if (restoredIdleTrackId != null && restoredIdleTrackId != trackId) {
            restoredIdleTrackId = null // 已经不是那首了，标记作废
        }
        if (restoredIdleTrackId == trackId) {
            if (isPlaying != true) {
                // 还没开播：不算卡住。只有正在为它下载时才显示百分比
                publish(if (real is BufferShow.Downloading) real else BufferShow.None)
                return
            }
            restoredIdleTrackId = null // 开播了，往后按正常判定
        }
        publish(real)
    }

    /** 下载进度日志的节流：每秒最多一条。 */
    @Volatile
    private var downloadLoggedAt = 0L

    /** 最近一次 download() 的曲目（换曲撤旧判据）。 */
    @Volatile
    private var downloadShownTrackId: String? = null

    /** 下载线程：当前曲目的下载进度。过了宽限期（或者已经在显示）就直接推给界面。 */
    fun download(trackId: String, fraction: Float) {
        detector.onDownload(trackId, fraction)
        // 换曲即撤旧（真机缺陷 2026-12-11）：show 里滞留的旧歌 Downloading（如 98%）
        // 会在新歌 0% 到来前一直占着画面。检测到下载曲目变化时，若当前显示的还是
        // 旧歌的百分比，立即撤下——新歌自己的进度随后推上来。
        val cur = show.value
        // 换曲撤旧后必须直接推新歌进度：显示已经发生过（宽限期是防「下载开始前闪一下」），
        // 若此处再被宽限期压制，用户会看到胶囊先消失再等 800ms 才重新出现（更差）。
        var switched = false
        if (cur is BufferShow.Downloading && downloadShownTrackId != null && downloadShownTrackId != trackId) {
            publish(BufferShow.None)
            switched = true
        }
        downloadShownTrackId = trackId
        val sinceBegin = if (pendingTrackId == trackId) System.currentTimeMillis() - pendingSinceMs else -1L
        val visible = switched || sinceBegin >= SHOW_AFTER_MS || show.value != BufferShow.None
        val now = System.currentTimeMillis()
        if (now - downloadLoggedAt >= 1_000L) {
            downloadLoggedAt = now
            Diag.info(
                "[$TAG] 收到下载进度 ${(fraction * 100).toInt()}%「$trackId」" +
                    "（已开始 ${sinceBegin}ms，当前显示=${show.value} → ${if (visible) "推给界面" else "宽限期内，先不推"}）",
            )
        }
        if (visible) publish(BufferShow.Downloading(fraction.coerceIn(0f, 1f)))
    }

    /** 监听停止 / 当前不是酷狗的歌。 */
    fun clear() {
        pendingTrackId = null
        pendingIsPick = false
        pendingSinceMs = 0L
        holdUntilMs = 0L
        completionFrameTrackId = null
        downloadShownTrackId = null
        restoredIdleTrackId = null
        detector.reset()
        publish(BufferShow.None)
    }
}

/**
 * 宿主底部播放栏进度线上的缓冲条。
 *
 * ## 挂在哪里
 *
 * 宿主的播放栏（`ui.player.mini`）最上面那一条细线就是它的进度条组件 `MiniTimeSeekbar`，
 * 横贯整个播放栏。用 `replaceComposable` 把这个组件换成我们自己的一段：里面先照原样
 * 画出宿主的进度条，再在它上面叠缓冲胶囊（样式见 [BufferCapsule]）。不卡的时候什么都不叠，
 * 与原样完全一致。
 *
 * 2026-12-05 试挂实证：目标解析唯一、替换生效、进度条拖动与播放栏布局都不受影响。
 *
 * ## 失败策略
 *
 * 目标按原始名经 [HostTargets.resolveByUniqueCaller] 反查（R18/R19），宿主更新改了名字就
 * 解析失败 → 只记日志、不注册，播放栏保持原样。组合期绝不抛异常（宿主会终止进程），
 * 所有反射在安装期解析好。
 *
 * 胶囊的底同理：宿主播放栏的玻璃在安装期从播放栏类的字节码里反查（见 [MiniPlayerGlass]），
 * 反查不上只是胶囊退回半透明底色，进度条的接管不受影响。
 */
internal object BufferBarInjection {

    private const val TAG = "buffer-bar"

    /** 进度条组件的原始类名 / 函数名：测试（MiniPlayerGlassTest）要用同一条解析结果做锚点。 */
    internal const val SEEK_CLASS = "com.xuncorp.voxzen.ui.player.mini.MiniTimeSeekbar"
    internal const val SEEK_FUN = "MiniTimeSeekbar"

    /**
     * 胶囊的位置：浮在播放栏上沿、靠右。
     *
     * 钩住的是播放栏最顶上那条进度线组件，它的顶边就是播放栏的上沿（2026-12-05 试挂实证）。
     * 胶囊 44dp 高，往上偏 40dp：下沿压住上沿 4dp，看起来是「搭在播放栏边上」，不挡封面、
     * 歌名和右侧的播放按钮。右边留 16dp。
     *
     * 用 `requiredSize` 而不是 `size`：进度线组件在没开始播放时高度是 0，普通尺寸会被它压没。
     */
    private val CAPSULE_OFFSET_X = (-16).dp
    private val CAPSULE_OFFSET_Y = -(CAPSULE_HEIGHT - 4.dp)

    private var handle: HookHandle? = null

    fun install(): Boolean = runCatching {
        if (handle != null) return true
        val idx = HostTargets.index(WorkshopApi::class.java)
        val target = HostTargets.resolveByUniqueCaller(idx, SEEK_CLASS, SEEK_FUN) ?: run {
            Diag.warn("[$TAG] 进度条解析失败，缓冲条不显示：" + HostTargets.explain(idx, SEEK_CLASS, SEEK_FUN))
            return false
        }
        val cls = Class.forName(target.className, false, HostTargets::class.java.classLoader)
        val original = cls.getDeclaredMethod(
            target.methodName,
            Modifier::class.java,
            androidx.compose.runtime.Composer::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        Diag.info(
            "[$TAG] 进度条 target=${target.className}.${target.methodName} inClass=${target.inClass} " +
                "params=${target.parameterTypes}"
        )
        // 胶囊的底：与宿主播放栏共用玻璃。要在注册替换之前解析好——界面线程第一次组合胶囊时它就得在。
        // 解析失败只影响胶囊的底色（退回半透明），不影响进度条的接管。
        MiniPlayerGlass.install(idx.archive, target.inClass, HostTargets::class.java.classLoader)
        handle = WorkshopApi.hookRegistrar.replaceComposable(
            className = target.className,
            methodName = target.methodName,
            inClass = target.inClass,
            parameterTypes = target.parameterTypes,
            priority = 100,
            content = Hook(original),
        )
        Diag.info("[$TAG] replaceComposable 注册成功")
        true
    }.onFailure { Diag.error("[$TAG] 安装异常", it) }.getOrDefault(false)

    fun uninstall() {
        runCatching { handle?.unhook() }.onFailure { Diag.error("[$TAG] 卸载异常", it) }
        handle = null
        MiniPlayerGlass.reset()
    }

    /** 出现时从下方上浮的像素高度（dp 的数值；实际绘制在 graphicsLayer 里换算为 px）。 */
    private const val CAPSULE_RISE_DP = 8f

    private class Hook(private val original: Method) : ComposableHook() {
        private val drewOnce = AtomicBoolean(false)

        @Composable
        override fun Content(call: UiHookCall) {
            // 宿主没显式传 Modifier 时这里是 null；组件的默认值就是 Modifier 本身
            val modifier = call.arguments.getOrNull(0) as? Modifier ?: Modifier
            val composer = currentComposer
            val incoming = BufferIndicator.show.value
            // 2026-12-18：出现/消失动画。show 变成 None 后不能立刻移除子树——保留最后一次内容，
            // 等退场动画（180ms）放完再移除；等待与下载百分比之间切换时 incoming 仍非 None，
            // visible 不变所以 LaunchedEffect 不重启，不会重播进场动画。
            var retained by remember { mutableStateOf<BufferShow>(BufferShow.None) }
            val visible = incoming != BufferShow.None
            // 不进组合期写状态：进场首帧直接显示 incoming，同时记下最后一份非空内容供退场继续画。
            SideEffect { if (incoming != BufferShow.None) retained = incoming }
            val presence = remember { Animatable(0f) }
            LaunchedEffect(visible) {
                if (visible) {
                    presence.animateTo(1f, tween(CAPSULE_ENTER_MS.toInt(), easing = FastOutSlowInEasing))
                } else {
                    presence.animateTo(0f, tween(CAPSULE_EXIT_MS.toInt(), easing = LinearOutSlowInEasing))
                }
            }
            val incomingNotice = PlaybackNoticeBar.current.value
            var retainedNotice by remember { mutableStateOf<MiniPlayerNotice?>(null) }
            val noticeVisible = incomingNotice != null
            SideEffect { if (incomingNotice != null) retainedNotice = incomingNotice }
            val noticePresence = remember { Animatable(0f) }
            LaunchedEffect(noticeVisible) {
                if (noticeVisible) {
                    noticePresence.animateTo(1f, tween(CAPSULE_ENTER_MS.toInt(), easing = FastOutSlowInEasing))
                } else {
                    noticePresence.animateTo(0f, tween(CAPSULE_EXIT_MS.toInt(), easing = LinearOutSlowInEasing))
                }
            }
            LaunchedEffect(incomingNotice?.id) {
                val item = incomingNotice ?: return@LaunchedEffect
                if (item.autoDismissMs > 0L) {
                    delay(item.autoDismissMs)
                    if (PlaybackNoticeBar.current.value?.id == item.id) {
                        PlaybackNoticeBar.clear()
                    }
                }
            }
            val risePx = with(LocalDensity.current) { CAPSULE_RISE_DP.dp.toPx() }
            Box(modifier.fillMaxWidth()) {
                // 掩码传 0：实参已经给全了，宿主不需要再读任何默认值
                original.invoke(null, Modifier, composer, 0, 0)
                val np = noticePresence.value
                val displayNotice = if (noticeVisible) incomingNotice else retainedNotice
                if (displayNotice != null && (noticeVisible || np > 0f)) {
                    MiniPlayerNoticeCapsule(
                        notice = displayNotice,
                        onDismiss = { PlaybackNoticeBar.clear() },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .wrapContentSize(align = Alignment.BottomCenter, unbounded = true)
                            .offset(y = (-46).dp)
                            .graphicsLayer {
                                alpha = capsulePresenceAlpha(np)
                                scaleX = capsulePresenceScale(np)
                                scaleY = capsulePresenceScale(np)
                                translationY = capsulePresenceOffsetRatio(np) * risePx
                            },
                    )
                }
                val p = presence.value
                val display = if (visible) incoming else retained
                if (display != BufferShow.None && (visible || p > 0f)) {
                    BufferCapsule(
                        show = display,
                        modifier = Modifier
                            .requiredSize(CAPSULE_WIDTH, CAPSULE_HEIGHT)
                            .align(Alignment.TopEnd)
                            .offset(x = CAPSULE_OFFSET_X, y = CAPSULE_OFFSET_Y)
                            .graphicsLayer {
                                alpha = capsulePresenceAlpha(p)
                                scaleX = capsulePresenceScale(p)
                                scaleY = capsulePresenceScale(p)
                                translationY = capsulePresenceOffsetRatio(p) * risePx
                            },
                    )
                }
            }
            if (drewOnce.compareAndSet(false, true)) Diag.info("[$TAG] 进度条组件已接管")
        }
    }
}
