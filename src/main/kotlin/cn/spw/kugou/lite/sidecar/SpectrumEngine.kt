package cn.spw.kugou.lite.sidecar

/** 上游 `spectrum.rs` 支持的 PCM 编码值（对齐 PcmEncoding.kt）。 */
internal const val SPECTRUM_PCM_INT8 = 3
internal const val SPECTRUM_PCM_INT16 = 2
internal const val SPECTRUM_PCM_FLOAT32 = 4
internal const val SPECTRUM_PCM_INT24 = 21
internal const val SPECTRUM_PCM_INT32 = 22

/**
 * 一帧频谱（来自上游 Rust `spectrum_poll_frame`）。
 *
 * [bands] 固定 40 个 f64（视觉频带 30Hz–16kHz，归一化 0..1）；
 * [features] 固定 20 个 f32（节拍/能量特征向量，上游 `SpectrumFeatures` 同形）。
 * 两个数组都是本帧专属副本，调用方可以安全地自行持有。
 */
class SpectrumFrame(val bands: DoubleArray, val features: FloatArray) {
    /** 便于测试断言的内容比较（data class 对数组是引用比较）。 */
    fun contentEquals(other: SpectrumFrame): Boolean =
        bands.contentEquals(other.bands) && features.contentEquals(other.features)
}

/** 频谱原生后端抽象：生产走 JNI，单测注入假实现。 */
internal interface SpectrumBackend {
    fun available(): Boolean
    fun init(): Long
    fun drop(state: Long)
    fun reset(state: Long)
    fun feed(state: Long, pcm: ByteArray, encoding: Int, sampleRate: Int, channels: Int)
    fun poll(state: Long, bands: DoubleArray, features: FloatArray): Boolean
}

/** 生产后端：全部转发到 `kugou_bridge.dll` → `kugou_server.dll` 的 spectrum_* 导出。 */
internal object JniSpectrumBackend : SpectrumBackend {
    override fun available(): Boolean = NativeBridge.spectrumAvailable()
    override fun init(): Long = NativeBridge.spectrumInit()
    override fun drop(state: Long) = NativeBridge.spectrumDrop(state)
    override fun reset(state: Long) = NativeBridge.spectrumReset(state)
    override fun feed(state: Long, pcm: ByteArray, encoding: Int, sampleRate: Int, channels: Int) =
        NativeBridge.spectrumFeed(state, pcm, encoding, sampleRate, channels)
    override fun poll(state: Long, bands: DoubleArray, features: FloatArray): Boolean =
        NativeBridge.spectrumPoll(state, bands, features)
}

/**
 * Kotlin 上层对上游 Rust 频谱分析器的调度封装（P2，2026-12-17）。
 *
 * 用法：`open()` → 播放期间反复 `feedPcm()` → 显示层定时 `poll()` → 结束时 `close()`。
 * Rust 内部是「单槽邮箱」：`feedPcm` 在节流（≥23ms）满足且缓冲够 1024 帧时算一帧并发布，
 * `poll()` 取走最新一帧即清空；没有新帧返回 null。两操作在 Rust 内由 Mutex 保护，
 * 这里用 `synchronized(this)` 再包一层，避免 close/drop 与 feed 并发时指针悬空。
 *
 * 该对象不懂音频采集：PCM 可以来自 WASAPI 环回、测试音或其它真实来源；
 * 原生库不可用时 `open()` 返回 false（不抛异常），调用方据此降级隐藏频谱即可。
 */
class SpectrumEngine internal constructor(private val backend: SpectrumBackend = JniSpectrumBackend) : AutoCloseable {

    private var state: Long = 0L

    /** 原生导出是否完整（旧版 kugou_server.dll 为 false）。 */
    fun available(): Boolean = backend.available()

    val isOpen: Boolean @Synchronized get() = state != 0L

    /** 创建 Rust 状态；已打开时幂等返回 true。 */
    @Synchronized
    fun open(): Boolean {
        if (state != 0L) return true
        if (!backend.available()) return false
        val created = backend.init()
        if (created == 0L) return false
        state = created
        return true
    }

    /** 清空内部缓冲与邮箱（切歌/重绑时调用）；未打开时无操作。 */
    @Synchronized
    fun reset() {
        if (state != 0L) backend.reset(state)
    }

    /**
     * 追加一块交错 PCM。返回 false = 未打开或参数非法（不调原生）。
     * 注意 Rust 侧只取左声道样本；位深编码见 [SPECTRUM_PCM_INT16] 等常量。
     */
    @Synchronized
    fun feedPcm(
        pcm: ByteArray,
        sampleRate: Int,
        channels: Int,
        encoding: Int = SPECTRUM_PCM_INT16,
    ): Boolean {
        if (state == 0L || pcm.isEmpty() || sampleRate <= 0 || channels <= 0) return false
        backend.feed(state, pcm, encoding, sampleRate, channels)
        return true
    }

    /** 拉取最新一帧；没有新帧或未打开返回 null。 */
    @Synchronized
    fun poll(): SpectrumFrame? {
        val s = state
        if (s == 0L) return null
        val bands = DoubleArray(SPECTRUM_BAND_COUNT)
        val features = FloatArray(SPECTRUM_FEATURE_COUNT)
        if (!backend.poll(s, bands, features)) return null
        return SpectrumFrame(bands, features)
    }

    @Synchronized
    override fun close() {
        val s = state
        state = 0L
        if (s != 0L) backend.drop(s)
    }
}
