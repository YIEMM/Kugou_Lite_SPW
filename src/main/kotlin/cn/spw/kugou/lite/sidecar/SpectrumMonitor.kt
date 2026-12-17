package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * P2 上层频谱拉取服务（2026-12-17）：
 * 周期 T 从 WASAPI 环回采集取原始 PCM → 喂给 Rust `SpectrumEngine.feedPcm` → 轮询最新一帧。
 *
 * 线程模型：单个守护调度线程（默认 50ms 一次，频谱引擎自身节流到 ≥23ms 才发帧）；
 * 最新帧用 @Volatile 发布，UI 线程随时读 [latest] 即可，不阻塞音频/界面线程。
 * 采集失败（无声卡/无默认输出端点/系统拒绝）时 `start()` 返回 false，不会抛出。
 */
class SpectrumMonitor internal constructor(
    private val engine: SpectrumEngine = SpectrumEngine(),
    private val capture: () -> Boolean = { NativeBridge.spectrumCaptureStart() > 0 },
    private val stopCapture: () -> Unit = { NativeBridge.spectrumCaptureStop() },
    private val takePcm: () -> ByteArray = { NativeBridge.spectrumCaptureTake() },
    private val sampleRate: () -> Int = { NativeBridge.spectrumCaptureSampleRate() },
    private val channels: () -> Int = { NativeBridge.spectrumCaptureChannels() },
    private val encoding: () -> Int = { NativeBridge.spectrumCaptureEncoding() },
    private val tickMs: Long = DEFAULT_TICK_MS,
) : AutoCloseable {

    @Volatile
    private var _latest: SpectrumFrame? = null

    /** 最新一帧；暂停/静音时保持上一帧（上游行为），由使用方决定何时清空。 */
    val latest: SpectrumFrame? get() = _latest

    @Volatile
    private var running = false
    private var executor: java.util.concurrent.ScheduledExecutorService? = null
    private var task: ScheduledFuture<*>? = null
    private var tickCount = AtomicInteger(0)
    private var frameCount = AtomicInteger(0)
    private var feedErrors = AtomicInteger(0)

    /** 启动采集 + 开始后台拉取；若引擎/采集任一步失败则回滚并返回 false。 */
    @Synchronized
    fun start(): Boolean {
        if (running) return true
        if (!engine.open()) {
            Diag.warn(TAG, "频谱引擎不可用（kugou_server.dll 缺少 spectrum_* 导出或初始化失败）")
            return false
        }
        if (!capture()) {
            Diag.warn(TAG, "频谱采集不可用（没有可用的默认输出设备或 WASAPI 环回初始化失败）")
            engine.close()
            return false
        }
        running = true
        tickCount.set(0); frameCount.set(0); feedErrors.set(0)
        val ex = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "kugou-spectrum").apply { isDaemon = true }
        }
        executor = ex
        task = ex.scheduleWithFixedDelay(::tick, 0, tickMs, TimeUnit.MILLISECONDS)
        Diag.info(TAG, "频谱拉取已启动：采样率=${sampleRate()} 声道=${channels()} 编码=${encoding()} 周期=${tickMs}ms")
        return true
    }

    private fun tick() {
        if (!running) return
        try {
            val pcm = takePcm()
            if (pcm.isNotEmpty()) {
                val sr = sampleRate(); val ch = channels(); val enc = encoding()
                if (!engine.feedPcm(pcm, sr, ch, enc)) feedErrors.incrementAndGet()
                var got: SpectrumFrame? = null
                var n = 0
                while (n < 8) {
                    val f = engine.poll() ?: break
                    got = f; n++
                }
                if (got != null) { _latest = got; frameCount.incrementAndGet() }
            }
            val ticks = tickCount.incrementAndGet()
            if (ticks % 200 == 0) {
                val f = _latest
                val energy = f?.let { fr -> fr.bands.sum() / fr.bands.size } ?: 0.0
                Diag.info(TAG, "频谱运行中：tick=$ticks frames=${frameCount.get()} bytes/拍=${pcm.size} 平均频带能量=${String.format(java.util.Locale.ROOT, "%.4f", energy)}")
            }
        } catch (t: Throwable) {
            Diag.warn(TAG, "频谱拉取异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** 只清空最新缓存（切歌/暂停时可调用），不重置原生引擎。 */
    fun clearLatest() { _latest = null }

    @Synchronized
    override fun close() {
        if (!running) return
        running = false
        task?.cancel(false)
        executor?.shutdownNow()
        task = null; executor = null
        try { stopCapture() } catch (_: Throwable) {}
        try { engine.close() } catch (_: Throwable) {}
        _latest = null
        Diag.info(TAG, "频谱拉取已停止：累计 tick=${tickCount.get()} frames=${frameCount.get()} feed错误=${feedErrors.get()}")
    }

    companion object {
        const val DEFAULT_TICK_MS = 50L
        private const val TAG = "spectrum"
    }
}
