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
import cn.spw.kugou.lite.ui.BufferCapsule
import cn.spw.kugou.lite.ui.CAPSULE_HEIGHT
import cn.spw.kugou.lite.ui.CAPSULE_WIDTH
import cn.spw.kugou.lite.diag.Diag
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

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
     */
    internal const val ALWAYS_ON = true

    private val detector = BufferDetector()

    /** 当前该显示什么。 */
    internal val show = mutableStateOf<BufferShow>(BufferShow.None)

    /** 宽限期（毫秒），与 [BufferDetector] 的默认值一致。 */
    private const val SHOW_AFTER_MS = 800L

    /** 宽限期到点时看一眼「还在准备吗」用的定时器；守护线程，不拖住进程退出。 */
    private val timer = java.util.concurrent.ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "kugou-lite-buffer").apply { isDaemon = true }
    }

    /**
     * 正在为哪首歌做准备（取流 / 下载 / 建队），以及从什么时候开始。
     *
     * 这一段**不能靠轮询**：点歌流程在点歌的线程里先把整首歌下完才启动切歌监听，
     * 切歌后的补下载又把监听线程本身占住 —— 两种情况下轮询都不会发生。
     * 所以由 [begin] / [download] / [end] 自己把状态推给界面。
     */
    @Volatile
    private var pendingTrackId: String? = null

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
    fun begin(trackId: String) {
        pendingTrackId = trackId
        pendingSinceMs = System.currentTimeMillis()
        holdUntilMs = 0L
        runCatching {
            timer.schedule({
                if (pendingTrackId == trackId) publish(BufferShow.Waiting)
            }, SHOW_AFTER_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }.onFailure { Diag.warn("[$TAG] 定时器调度失败：" + (it.message ?: it.javaClass.simpleName)) }
    }

    /** 准备结束（不论成败）。之后交给轮询接管。 */
    fun end(trackId: String) {
        detector.onDownloadEnd(trackId)
        if (pendingTrackId == trackId) {
            pendingTrackId = null
            // 建队刚完成时宿主还在加载，轮询会因「距切歌不足宽限期」得出不显示；
            // 再保留一个宽限期，等轮询自己判定出「还没播 → 等待」，中间就不会闪断
            holdUntilMs = System.currentTimeMillis() + SHOW_AFTER_MS
        }
    }

    /** 切歌监听线程：每轮轮询。 */
    fun poll(trackId: String, sinceSwitchMs: Long, isPlaying: Boolean?, positionMs: Long?) {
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
        publish(real)
    }

    /** 下载进度日志的节流：每秒最多一条。 */
    @Volatile
    private var downloadLoggedAt = 0L

    /** 下载线程：当前曲目的下载进度。过了宽限期（或者已经在显示）就直接推给界面。 */
    fun download(trackId: String, fraction: Float) {
        detector.onDownload(trackId, fraction)
        val sinceBegin = if (pendingTrackId == trackId) System.currentTimeMillis() - pendingSinceMs else -1L
        val visible = sinceBegin >= SHOW_AFTER_MS || show.value != BufferShow.None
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
        holdUntilMs = 0L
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

    private class Hook(private val original: Method) : ComposableHook() {
        private val drewOnce = AtomicBoolean(false)

        @Composable
        override fun Content(call: UiHookCall) {
            // 宿主没显式传 Modifier 时这里是 null；组件的默认值就是 Modifier 本身
            val modifier = call.arguments.getOrNull(0) as? Modifier ?: Modifier
            val composer = currentComposer
            Box(modifier.fillMaxWidth()) {
                // 掩码传 0：实参已经给全了，宿主不需要再读任何默认值
                original.invoke(null, Modifier, composer, 0, 0)
                val show = BufferIndicator.show.value
                if (show != BufferShow.None) {
                    BufferCapsule(
                        show = show,
                        modifier = Modifier
                            .requiredSize(CAPSULE_WIDTH, CAPSULE_HEIGHT)
                            .align(Alignment.TopEnd)
                            .offset(x = CAPSULE_OFFSET_X, y = CAPSULE_OFFSET_Y),
                    )
                }
            }
            if (drewOnce.compareAndSet(false, true)) Diag.info("[$TAG] 进度条组件已接管")
        }
    }
}
