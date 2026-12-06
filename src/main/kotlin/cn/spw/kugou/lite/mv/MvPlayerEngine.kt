package cn.spw.kugou.lite.mv

import cn.spw.kugou.lite.diag.Diag
import dev.gaboron.spwmedia.protocol.PlayerOptions
import dev.gaboron.spwmedia.sdk.MediaRuntime
import dev.gaboron.spwmedia.sdk.MediaRuntimeException
import dev.gaboron.spwmedia.sdk.Player
import dev.gaboron.spwmedia.protocol.PlayerState
import dev.gaboron.spwmedia.sdk.SharedBuffer
import java.util.concurrent.CompletionStage

/**
 * MV 播放引擎：把 SPW Media Runtime 的 libmpv 播放器包成插件能用的形态。
 *
 * ## 为什么要有这一层
 *
 * 1. **依赖是外部的**：解码器在用户从创意工坊安装的「SPW Media Runtime」插件里。
 *    Runtime 没装/没启用时 [MediaRuntime.connect] 会抛 RUNTIME_UNAVAILABLE，
 *    必须变成一句「去看日志里的降级原因」而不是让整个页面崩掉（R22）。
 * 2. **线程归属**：SDK 的完成回调都在它自己的后台线程，Compose 状态必须在主线程改，
 *    这一层统一做切换，避免每个调用点各自 remember 一个 Handler。
 * 3. **资源所有权**：SharedBuffer 必须先于 Player 关闭，Player 必须先于 MediaRuntime 关闭。
 *    顺序写错会留下泄漏的 mmap，或让下次打开报 session 已失效。
 *
 * ## 为什么请求帧而不是用 libmpv 自己的窗口
 *
 * 需求是「插件内新开一页、大画面 + 控制条」，画面必须和插件的 Compose 界面同子树
 * 才能共享主题、跟随窗口缩放、被全屏按钮接管。用独立窗口（parentWindow/HWND）
 * 会变成一个漂浮的子系统，无法嵌进宿主页面。代价是帧要走 CPU 上传，
 * 所以按官方建议从 960x540 起步，而不是 1080P。
 */
class MvPlayerEngine {

    private companion object {
        const val TAG = "MvPlayer"

        /**
         * 请求帧的尺寸。
         *
         * 上游文档明确：软件帧 + CPU 上传会限制帧率，普通显示建议从 960x540 开始。
         * 这里 16:9 取 960x540：MV 基本都是 16:9，够看清画面，帧率也不至于掉。
         * 播放器内部仍是原始分辨率解码，缩放只发生在交付给我的这一帧。
         */
        const val FRAME_WIDTH = 960
        const val FRAME_HEIGHT = 540

        /**
         * 连接与打开播放器的等待上限（秒）。
         *
         * SDK 自身的请求超时是 120s，但「点开 MV 转圈两分钟」对用户等于卡死。
         * 这里给 20s：libmpv 初始化 + 建立解码链在正常机器上是秒级，
         * 超过 20s 基本就是 Runtime 自身没起来，早报错早让用户看到原因。
         */
        const val CONNECT_TIMEOUT_SEC = 20L

        /** 与 spmod 配置里的 PluginId 一致；Runtime 按插件维度分配 token。 */
        const val PLUGIN_ID = "cn.spw.kugou.lite"
    }

    /** Runtime 连接状态，供界面显示不同的降级文案。 */
    enum class Status {
        /** 还没连。 */
        Idle,
        /** 正在连。 */
        Connecting,
        /** 已连上，可用。 */
        Ready,
        /** 本机没有装/没启用 SPW Media Runtime。 */
        RuntimeMissing,
        /** 连上了但 playback 能力不可用（平台不支持或初始化失败）。 */
        PlaybackUnavailable,
        /** 其他错误。 */
        Failed,
    }

    @Volatile
    var status: Status = Status.Idle
        private set

    /** 最近一次失败的可诊断原因（进日志、也显示在页面上）。 */
    @Volatile
    var lastError: String? = null
        private set

    private var runtime: MediaRuntime? = null
    private var player: Player? = null
    private var buffer: SharedBuffer? = null

    /** 已请求的帧缓冲；页面用 [frames] 拿。 */
    val frames: SharedBuffer? get() = buffer

    /**
     * 连接 Runtime 并打开一个播放器。阻塞调用，必须在后台线程跑。
     *
     * 幂等：已就绪时直接返回 true。
     */
    fun connect(): Boolean {
        if (status == Status.Ready && player != null) return true
        status = Status.Connecting
        lastError = null

        // 先做一次轻量存在性判断，省掉一次异常路径。
        // isInstalled() 只查 JMX 里有没有注册 MBean，不初始化任何原生库。
        val installed = runCatching { MediaRuntime.isInstalled() }.getOrDefault(false)
        if (!installed) {
            status = Status.RuntimeMissing
            lastError = "未检测到 SPW Media Runtime（DEPENDENCY_MISSING）"
            Diag.warn(TAG, "MV 播放不可用：$lastError")
            return false
        }

        val connected = try {
            MediaRuntime.connect(PLUGIN_ID)
        } catch (e: MediaRuntimeException) {
            val detail = e.detail
            status = if (detail?.code == "RUNTIME_UNAVAILABLE") Status.RuntimeMissing else Status.Failed
            lastError = "${detail?.code ?: "CONNECT_FAILED"}：${e.message ?: "连接媒体运行时失败"}"
            Diag.warn(TAG, "MV 播放不可用：$lastError")
            return false
        } catch (e: Throwable) {
            status = Status.Failed
            lastError = "连接媒体运行时失败：${e.javaClass.simpleName}: ${e.message}"
            Diag.warn(TAG, lastError.orEmpty())
            return false
        }

        // 能力协商：playback 不可用时不要在页面上画一个永远黑着的播放器。
        val playbackOk = runCatching {
            connected.capabilities().firstOrNull { it.id == "playback" }?.available == true
        }.getOrDefault(false)
        if (!playbackOk) {
            runCatching { connected.close() }
            status = Status.PlaybackUnavailable
            lastError = "媒体运行时未提供 playback 能力（平台不支持或初始化失败）"
            Diag.warn(TAG, lastError.orEmpty())
            return false
        }

        runtime = connected
        status = Status.Ready
        Diag.info(TAG, "媒体运行时已连接，playback 可用")
        return true
    }

    /**
     * 打开播放器并加载 [url]。阻塞，后台线程。
     *
     * @return 成功返回 true；失败时 [lastError] 有原因
     */
    fun open(url: String): Boolean {
        if (!connect()) return false
        closePlayer()

        val rt = runtime ?: return false
        return try {
            val options = PlayerOptions(
                // MV 基本都是 H.264/H.265 + 硬件可解；auto-safe 在驱动不支持时自动回落软解。
                hardwareDecoding = "auto-safe",
                frameWidth = FRAME_WIDTH,
                frameHeight = FRAME_HEIGHT,
            )
            val p = await(rt.playback.open(options).result) { it }
            player = p
            // load 的完成只代表命令被接受，真正的加载结果看 state()/events。
            runCatching { p.load(url) }
            runCatching { p.setVolume(100.0) }
            p.setOption("pause", "no")
            buffer = runCatching { p.frames() }.getOrNull()
            status = Status.Ready
            Diag.info(TAG, "MV 播放器已打开：${url.take(64)}…（帧=${FRAME_WIDTH}x$FRAME_HEIGHT）")
            true
        } catch (e: Throwable) {
            status = Status.Failed
            lastError = "打开 MV 播放器失败：${unwrapMessage(e)}"
            Diag.warn(TAG, lastError.orEmpty())
            closePlayer()
            false
        }
    }

    /** 播放。 */
    fun play() = bracket { it.play() }

    /** 暂停。 */
    fun pause() = bracket { it.pause() }

    /** 跳转到指定秒。 */
    fun seek(seconds: Double) = bracket { it.seek(seconds.coerceAtLeast(0.0)) }

    /** 音量 0..100。 */
    fun setVolume(percent: Double) = bracket { it.setVolume(percent.coerceIn(0.0, 100.0)) }

    /** 当前状态快照；播放器未就绪时返回 null。 */
    fun state(): PlayerState? = runCatching { player?.state() }.getOrNull()

    private inline fun bracket(block: (Player) -> CompletionStage<*>?) {
        val p = player ?: return
        runCatching { block(p) }.onFailure { e ->
            Diag.warn(TAG, "MV 播放控制失败：${unwrapMessage(e)}")
        }
    }

    /** 关播放器但保留 Runtime 连接（切清晰度时用）。 */
    fun closePlayer() {
        // 顺序有讲究：帧视图必须先于产出它的会话关闭，否则 mmap 会悬空。
        runCatching { buffer?.close() }
        buffer = null
        runCatching { player?.close() }
        player = null
    }

    /** 彻底释放：页面销毁时调用。 */
    fun shutdown() {
        closePlayer()
        runCatching { runtime?.close() }
        runtime = null
        status = Status.Idle
    }

    /** 把 SDK 的异步结果同步等回来（本类所有方法都在后台线程被调用）。 */
    private fun <T, R> await(stage: CompletionStage<T>, map: (T) -> R): R =
        map(stage.toCompletableFuture().get(CONNECT_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS))

    private fun unwrapMessage(e: Throwable): String {
        val detail = MediaRuntimeException.unwrap(e)?.detail
        if (detail != null) return "${detail.code}：${e.message ?: ""}"
        return "${e.javaClass.simpleName}: ${e.message ?: ""}"
    }
}
