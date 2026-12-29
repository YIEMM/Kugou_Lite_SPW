package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.net.HttpURLConnection
import java.net.URI

/**
 * JNI 桥接层（`kugou_bridge.dll`）的 Kotlin 声明。
 *
 * ## 为什么需要桥接层
 *
 * 上游 `kugou_server.dll`（AGPL-3.0）只导出**纯 C 函数**：
 *
 * ```c
 * int  start_server(int port, const char* data_dir);
 * void stop_server(void);
 * int  is_server_running(void);
 * int  get_server_port(void);
 * ```
 *
 * 它**没有 JNI 符号**（`Java_*_*`），所以我们不能直接对上游 dll 声明
 * `external fun`。上游也确实没有为 Windows 桌面导出 JNI 符号 ——
 * 它的 JNI 导出只编译进 Android 目标（见 `lib.rs` 的 `#[cfg(target_os = "android")]`）。
 *
 * 因此我们额外编译一个**桥接 dll**（`sidecar/bridge/bridge.c`，MIT 许可），
 * 它：
 * 1. `LoadLibrary` 上游 `kugou_server.dll`，`GetProcAddress` 拿到四个函数指针；
 * 2. 导出与之对应的 JNI 符号，把调用转发过去。
 *
 * 这样**上游源码零修改**（AGPL 合规、便于同步上游），桥接层是我们自己的代码。
 *
 * ## Windows 依赖查找说明
 *
 * 桥接 dll 用 `LoadLibrary` 显式加载上游 dll（不能靠隐式链接），
 * 因为两个 dll 都在临时解压目录里，而宿主 exe 所在目录我们无权写入。
 * 显式加载可以传绝对路径，避免依赖 `PATH` 搜索顺序。
 *
 * ## 稳定性
 *
 * 所有 native 方法都是**同步阻塞**的，必须在后台线程调用
 * （见 [ApiExec]）。`start_server` 内部会初始化设备指纹并绑定端口，
 * 通常 < 1 秒。
 */
internal object NativeBridge {

    private const val TAG = "native"

    @Volatile
    private var prepared = false

    /** 桥接层与上游 dll 是否已完成初始化。 */
    fun isPrepared(): Boolean = prepared

    /**
     * 加载桥接 dll，并把上游 dll 的绝对路径传给它。
     *
     * 分两步：
     * 1. `System.load(bridgeDllPath)` —— JVM 加载桥接库本身；
     * 2. `nInit(coreDllPath)` —— 桥接层内部 `LoadLibrary` 上游库并
     *    `GetProcAddress` 拿函数指针，之后所有调用走函数指针。
     *
     * 这样上游 dll 的位置是**显式传入**的，不依赖 `PATH` 搜索顺序。
     */
    fun prepare(workDir: java.io.File) {
        if (prepared) return

        val bridgeDll = java.io.File(workDir, BRIDGE_DLL)
        val coreDll = java.io.File(workDir, CORE_DLL)

        check(bridgeDll.isFile) { "桥接 dll 缺失：${bridgeDll.absolutePath}" }
        check(coreDll.isFile) { "上游 dll 缺失：${coreDll.absolutePath}" }

        System.load(bridgeDll.absolutePath)
        Diag.info(TAG, "已加载桥接库 ${bridgeDll.absolutePath}")

        nInit(coreDll.absolutePath)
        prepared = true
        Diag.info(TAG, "桥接初始化完成，上游 dll=${coreDll.absolutePath}")
    }

    private const val BRIDGE_DLL = "kugou_bridge.dll"
    private const val CORE_DLL = "kugou_server.dll"

    fun startServer(port: Int, dataDir: String): Int = nStartServer(port, dataDir)

    fun stopServer() {
        if (prepared) nStopServer()
    }

    fun isServerRunning(): Boolean = prepared && nIsServerRunning() != 0

    fun getServerPort(): Int = if (prepared) nGetServerPort() else 0

    // ---------------------------------------------------------- 频谱 FFI（上游 c3ceb66）

    /** 上游 kugou_server.dll 是否带完整的 spectrum_* 导出（旧 DLL 时为 false，不抛异常）。 */
    fun spectrumAvailable(): Boolean = prepared && nSpectrumAvailable()

    /** 创建 Rust 频谱分析器；返回 0 表示失败（调用方必须最终 drop）。 */
    fun spectrumInit(): Long = if (prepared) nSpectrumInit() else 0L

    fun spectrumDrop(state: Long) {
        if (prepared && state != 0L) nSpectrumDrop(state)
    }

    fun spectrumReset(state: Long) {
        if (prepared && state != 0L) nSpectrumReset(state)
    }

    /** 追加一块交错 PCM；encoding 用上游 PcmEncoding 数值（2=int16、3=int8、4=float32、21=int24、22=int32）。 */
    fun spectrumFeed(state: Long, pcm: ByteArray, encoding: Int, sampleRate: Int, channels: Int) {
        if (prepared && state != 0L && pcm.isNotEmpty()) nSpectrumFeed(state, pcm, encoding, sampleRate, channels)
    }

    /** 拉取最新一帧：有新帧时写满 bands(40)/features(20) 并返回 true，否则 false。 */
    fun spectrumPoll(state: Long, bands: DoubleArray, features: FloatArray): Boolean {
        if (!prepared || state == 0L) return false
        if (bands.size < SPECTRUM_BAND_COUNT || features.size < SPECTRUM_FEATURE_COUNT) return false
        return nSpectrumPoll(state, bands, features)
    }

    // ------------------------------------------- WASAPI 环回采集（kugou_bridge 自有导出）

    /** 启动默认输出设备的 WASAPI 环回采集；成功返回采样率（Hz），失败返回 0。 */
    fun spectrumCaptureStart(): Int = if (prepared) nSpectrumCaptureStart() else 0

    fun spectrumCaptureStop() {
        if (prepared) nSpectrumCaptureStop()
    }

    fun spectrumCaptureActive(): Boolean = prepared && nSpectrumCaptureActive()

    fun spectrumCaptureSampleRate(): Int = if (prepared) nSpectrumCaptureSampleRate() else 0

    fun spectrumCaptureChannels(): Int = if (prepared) nSpectrumCaptureChannels() else 0

    /** 采集编码：2=int16、4=float32、3=int8（对应上游频谱 PCM 编码常量）。 */
    fun spectrumCaptureEncoding(): Int = if (prepared) nSpectrumCaptureEncoding() else 0

    /** 取走并清空当前已采集的原始交错 PCM；无数据返回空数组。 */
    fun spectrumCaptureTake(): ByteArray = if (prepared) nSpectrumCaptureTake() else ByteArray(0)

    /** 进程级 WASAPI 环回（仅采集 Salt Player 自身进程树音频，不混入其它应用）。 */
    fun processSpectrumCaptureStart(pid: Int = 0): Int =
        if (prepared) runCatching { nProcessSpectrumCaptureStart(pid) }.getOrDefault(0) else 0

    fun processSpectrumCaptureStop() {
        if (prepared) runCatching { nProcessSpectrumCaptureStop() }
    }

    fun processSpectrumCaptureActive(): Boolean =
        prepared && runCatching { nProcessSpectrumCaptureActive() }.getOrDefault(false)

    fun processSpectrumCaptureSampleRate(): Int =
        if (prepared) runCatching { nProcessSpectrumCaptureSampleRate() }.getOrDefault(0) else 0

    fun processSpectrumCaptureChannels(): Int =
        if (prepared) runCatching { nProcessSpectrumCaptureChannels() }.getOrDefault(0) else 0

    fun processSpectrumCaptureEncoding(): Int =
        if (prepared) runCatching { nProcessSpectrumCaptureEncoding() }.getOrDefault(0) else 0

    fun processSpectrumCaptureTake(): ByteArray =
        if (prepared) runCatching { nProcessSpectrumCaptureTake() }.getOrDefault(ByteArray(0)) else ByteArray(0)

    /**
     * C++ 离屏高速盒式模糊（O(W·H) 滑动窗口）。
     * 旧版 DLL 无此符号或未准备就绪时返回 null，调用方自动回退 Kotlin 实现。
     */
    fun boxBlurArgb(pixels: IntArray, width: Int, height: Int, radius: Int, passes: Int = 2): IntArray? {
        if (!prepared || width <= 0 || height <= 0 || pixels.size < width * height) return null
        return runCatching { nBoxBlurArgb(pixels, width, height, radius, passes) }.getOrNull()
    }

    // ----------------------------------------- 原生内嵌 MV 播放器（Windows Media Foundation）

    fun mvOpen(url: String): Long =
        if (prepared) runCatching { nMvOpen(url) }.getOrDefault(0L) else 0L

    fun mvPlay(handle: Long) {
        if (prepared && handle != 0L) runCatching { nMvPlay(handle) }
    }

    fun mvPause(handle: Long) {
        if (prepared && handle != 0L) runCatching { nMvPause(handle) }
    }

    fun mvSeek(handle: Long, seconds: Double) {
        if (prepared && handle != 0L) runCatching { nMvSeek(handle, seconds) }
    }

    fun mvSetVolume(handle: Long, volume01: Double) {
        if (prepared && handle != 0L) runCatching { nMvSetVolume(handle, volume01) }
    }

    fun mvGetState(handle: Long, outState4: DoubleArray): Boolean =
        prepared && handle != 0L && outState4.size >= 4 &&
            runCatching { nMvGetState(handle, outState4) }.getOrDefault(false)

    fun mvPollFrame(handle: Long, outDims2: IntArray): IntArray? =
        if (prepared && handle != 0L && outDims2.size >= 2) {
            runCatching { nMvPollFrame(handle, outDims2) }.getOrNull()
        } else {
            null
        }

    /** 零分配 BGRA 帧拉取：返回 1=成功写入，0=无新帧，-1=缓冲偏小（outDims2 已更新），-2=桥接未提供该接口。 */
    fun mvPollFrameInto(handle: Long, dstBgra: ByteArray, outDims2: IntArray): Int =
        if (prepared && handle != 0L && outDims2.size >= 2) {
            runCatching { nMvPollFrameInto(handle, dstBgra, outDims2) }.getOrDefault(-2)
        } else {
            0
        }

    fun mvClose(handle: Long) {
        if (prepared && handle != 0L) runCatching { nMvClose(handle) }
    }

    fun mvLastError(): String =
        if (prepared) runCatching { nMvLastError() }.getOrDefault("") else "NativeBridge 未初始化"

    /** 轻量 HTTP 探活，确认 tiny_http 已在监听。 */

    fun probe(): Boolean = try {
        val port = getServerPort()
        if (port <= 0) {
            false
        } else {
            val conn = (URI("http://127.0.0.1:$port/").toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 400
                readTimeout = 600
                requestMethod = "GET"
            }
            val code = conn.responseCode
            conn.disconnect()
            // 根路径返回 404（`Cannot GET /`）说明服务活着，这是正常结果。
            code in 200..499
        }
    } catch (e: Exception) {
        false
    }

    // ------------------------------------------------------------ native

    /** 告知桥接层上游 dll 的绝对路径并完成符号解析。 */
    private external fun nInit(coreDllPath: String)

    private external fun nStartServer(port: Int, dataDir: String): Int

    private external fun nStopServer()

    private external fun nIsServerRunning(): Int

    private external fun nGetServerPort(): Int

    private external fun nSpectrumAvailable(): Boolean

    private external fun nSpectrumInit(): Long

    private external fun nSpectrumDrop(state: Long)

    private external fun nSpectrumReset(state: Long)

    private external fun nSpectrumFeed(state: Long, pcm: ByteArray, encoding: Int, sampleRate: Int, channels: Int)

    private external fun nSpectrumPoll(state: Long, bands: DoubleArray, features: FloatArray): Boolean

    private external fun nSpectrumCaptureStart(): Int

    private external fun nSpectrumCaptureStop()

    private external fun nSpectrumCaptureActive(): Boolean

    private external fun nSpectrumCaptureSampleRate(): Int

    private external fun nSpectrumCaptureChannels(): Int

    private external fun nSpectrumCaptureEncoding(): Int

    private external fun nSpectrumCaptureTake(): ByteArray

    private external fun nProcessSpectrumCaptureStart(pid: Int): Int

    private external fun nProcessSpectrumCaptureStop()

    private external fun nProcessSpectrumCaptureActive(): Boolean

    private external fun nProcessSpectrumCaptureSampleRate(): Int

    private external fun nProcessSpectrumCaptureChannels(): Int

    private external fun nProcessSpectrumCaptureEncoding(): Int

    private external fun nProcessSpectrumCaptureTake(): ByteArray

    private external fun nBoxBlurArgb(pixels: IntArray, width: Int, height: Int, radius: Int, passes: Int): IntArray?

    private external fun nMvOpen(url: String): Long

    private external fun nMvPlay(handle: Long)

    private external fun nMvPause(handle: Long)

    private external fun nMvSeek(handle: Long, seconds: Double)

    private external fun nMvSetVolume(handle: Long, volume01: Double)

    private external fun nMvGetState(handle: Long, outState4: DoubleArray): Boolean

    private external fun nMvPollFrame(handle: Long, outDims2: IntArray): IntArray?

    private external fun nMvPollFrameInto(handle: Long, dstBgra: ByteArray, outDims2: IntArray): Int

    private external fun nMvClose(handle: Long)

    private external fun nMvLastError(): String
}


/** 上游 `spectrum.rs` 的 BAND_COUNT（f64）。 */
internal const val SPECTRUM_BAND_COUNT = 40
/** 上游 `spectrum.rs` 的 FEATURE_COUNT（f32）。 */
internal const val SPECTRUM_FEATURE_COUNT = 20
