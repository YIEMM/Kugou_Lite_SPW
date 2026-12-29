package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.NativeBridge
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * AMLL into SPW 重构播放页扩展适配（`RebuiltPlayer v2` 宿主检测 + `SpectrumSource v1` 频谱提供）。
 *
 * 对齐上游 `docs/播放页扩展接口.md`：
 * - 宿主检测：`io.github.gaboron.amllspw:type=RebuiltPlayer,version=2`
 * - 频谱扩展：`io.github.gaboron.amllspw:type=SpectrumSource,version=1,provider=cn.spw.kugou.lite`
 * - 返回 `[Integer sampleRate, float[] lowFreq, float[] detail]`（直流到奈奎斯特频率的等距线性 FFT 幅度）
 */
internal object AmllPlayerExtensions {

    private const val TAG = "amll-ext-ui"
    private const val PROVIDER_ID = "cn.spw.kugou.lite"
    private const val FFT_LOW_SIZE = 1024
    private const val FFT_DETAIL_SIZE = 256

    private val REBUILT_PLAYER_NAME: ObjectName? = runCatching {
        ObjectName("io.github.gaboron.amllspw:type=RebuiltPlayer,version=2")
    }.getOrNull()

    private val SPECTRUM_NAME: ObjectName? = runCatching {
        ObjectName("io.github.gaboron.amllspw:type=SpectrumSource,version=1,provider=$PROVIDER_ID")
    }.getOrNull()

    private val server: MBeanServer get() = ManagementFactory.getPlatformMBeanServer()

    @Volatile
    private var enabled = false

    @Volatile
    private var registered = false

    // 滚动单声道 PCM 环形缓冲（仅由频谱读线程同步访问，足够覆盖 1024 点长窗 + 256 点短窗）
    private val pcmRing = FloatArray(FFT_LOW_SIZE * 2)
    private var pcmWrite = 0
    private var pcmFilled = 0
    private val pcmLock = Any()

    // 预计算汉宁窗与 FFT 复用缓冲，降低高频轮询分配
    private val hannLow = FloatArray(FFT_LOW_SIZE) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / (FFT_LOW_SIZE - 1))).toFloat()
    }
    private val hannDetail = FloatArray(FFT_DETAIL_SIZE) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / (FFT_DETAIL_SIZE - 1))).toFloat()
    }

    /** 探测 AMLL 重构播放页是否处于激活态（`RebuiltPlayer v2`）。 */
    fun isRebuiltPlayerActive(): Boolean {
        val target = REBUILT_PLAYER_NAME ?: return false
        return runCatching {
            server.isRegistered(target) && (server.getAttribute(target, "Active") as? Boolean) == true
        }.getOrDefault(false)
    }

    /** 读取 AMLL 重构播放页暴露的面板协议版本；不可用返回 0。 */
    fun panelApiVersion(): Int {
        val target = REBUILT_PLAYER_NAME ?: return 0
        return runCatching {
            if (!server.isRegistered(target)) 0
            else (server.getAttribute(target, "PanelApiVersion") as? Number)?.toInt() ?: 0
        }.getOrDefault(0)
    }

    /** 读取 AMLL 重构播放页暴露的频谱协议版本；不可用返回 0。 */
    fun spectrumApiVersion(): Int {
        val target = REBUILT_PLAYER_NAME ?: return 0
        return runCatching {
            if (!server.isRegistered(target)) 0
            else (server.getAttribute(target, "SpectrumApiVersion") as? Number)?.toInt() ?: 0
        }.getOrDefault(0)
    }

    /** 控制扩展生命周期：启用时注册 `SpectrumSource v1`，停用时立即注销并释放环回采样。 */
    fun setEnabled(value: Boolean) {
        enabled = value
        if (value) start() else close()
    }

    fun start() {
        if (!enabled) return
        val target = SPECTRUM_NAME ?: return
        if (registered && runCatching { server.isRegistered(target) }.getOrDefault(false)) return
        runCatching {
            val bean = StandardMBean(SpectrumReceiver(), SpectrumSourceMBean::class.java, false)
            if (server.isRegistered(target)) server.unregisterMBean(target)
            server.registerMBean(bean, target)
            registered = true
            Diag.info(TAG, "已注册 AMLL SpectrumSource v1：${target.canonicalName}")
        }.onFailure {
            Diag.debug(TAG, "注册 AMLL SpectrumSource v1 失败（忽略）：${it.message}")
        }
    }

    fun close() {
        val target = SPECTRUM_NAME
        if (target != null) {
            runCatching { if (server.isRegistered(target)) server.unregisterMBean(target) }
        }
        registered = false
        synchronized(pcmLock) {
            pcmRing.fill(0f)
            pcmWrite = 0
            pcmFilled = 0
        }
    }

    /** 是否具备向 AMLL 提供进程级实时频谱的基础条件。 */
    fun isSpectrumAvailable(): Boolean = enabled && NativeBridge.isPrepared()

    /**
     * 读取一帧 `[Integer sampleRate, float[] lowFreq, float[] detail]` 频谱数据，
     * 供 `SpectrumSource v1` 与 `ExternalPlayback v1.spectrum(...)` 共同复用。
     * 无音频或不可用时安全返回 `null`。
     */
    fun readSpectrumFrame(): Array<Any?>? {
        if (!enabled) return null
        return runCatching {
            if (!NativeBridge.processSpectrumCaptureActive()) {
                val started = NativeBridge.processSpectrumCaptureStart(0)
                if (started <= 0) return null
            }
            val sr = NativeBridge.processSpectrumCaptureSampleRate()
            if (sr !in 8000..384000) return null
            val ch = NativeBridge.processSpectrumCaptureChannels().coerceAtLeast(1)
            val enc = NativeBridge.processSpectrumCaptureEncoding()
            val raw = NativeBridge.processSpectrumCaptureTake()
            if (raw.isNotEmpty()) appendMonoPcm(raw, ch, enc)

            val lowIn = FloatArray(FFT_LOW_SIZE)
            val detailIn = FloatArray(FFT_DETAIL_SIZE)
            val hasEnough = synchronized(pcmLock) {
                if (pcmFilled < FFT_DETAIL_SIZE) return@synchronized false
                copyLatestWindow(lowIn, FFT_LOW_SIZE, hannLow)
                copyLatestWindow(detailIn, FFT_DETAIL_SIZE, hannDetail)
                true
            }
            if (!hasEnough) return null

            val lowMag = fftMagnitude(lowIn)
            val detailMag = fftMagnitude(detailIn)
            arrayOf<Any?>(Integer.valueOf(sr), lowMag, detailMag)
        }.getOrNull()
    }

    private fun appendMonoPcm(bytes: ByteArray, channels: Int, encoding: Int) {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val isFloat = (encoding == 2 || encoding == 3)
        val bytesPerSample = if (isFloat) 4 else 2
        val frameSize = bytesPerSample * channels
        if (frameSize <= 0) return
        val frames = bytes.size / frameSize
        if (frames <= 0) return
        synchronized(pcmLock) {
            for (f in 0 until frames) {
                val base = f * frameSize
                var sum = 0f
                for (c in 0 until channels) {
                    val off = base + c * bytesPerSample
                    val sample = if (isFloat) {
                        bb.getFloat(off).coerceIn(-1f, 1f)
                    } else {
                        (bb.getShort(off).toFloat() / 32768f).coerceIn(-1f, 1f)
                    }
                    sum += sample
                }
                pcmRing[pcmWrite] = sum / channels
                pcmWrite = (pcmWrite + 1) % pcmRing.size
                if (pcmFilled < pcmRing.size) pcmFilled++
            }
        }
    }

    private fun copyLatestWindow(dst: FloatArray, size: Int, window: FloatArray) {
        val available = pcmFilled.coerceAtMost(size)
        val pad = size - available
        for (i in 0 until pad) dst[i] = 0f
        var readIdx = (pcmWrite - available + pcmRing.size) % pcmRing.size
        for (i in 0 until available) {
            dst[pad + i] = pcmRing[readIdx] * window[pad + i]
            readIdx = (readIdx + 1) % pcmRing.size
        }
    }

    /** 原地 Cooley-Tukey 基 2 FFT，返回直流至奈奎斯特的 `n/2 + 1` 线性幅值数组。 */
    private fun fftMagnitude(input: FloatArray): FloatArray {
        val n = input.size
        val re = input.copyOf()
        val im = FloatArray(n)

        var j = 0
        for (i in 1 until n) {
            var bit = n ushr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit ushr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
            }
        }

        var len = 2
        while (len <= n) {
            val half = len ushr 1
            val ang = -2.0 * PI / len
            val wStepRe = cos(ang).toFloat()
            val wStepIm = sin(ang).toFloat()
            var start = 0
            while (start < n) {
                var wRe = 1f
                var wIm = 0f
                for (k in 0 until half) {
                    val u = start + k
                    val v = u + half
                    val vr = re[v] * wRe - im[v] * wIm
                    val vi = re[v] * wIm + im[v] * wRe
                    re[v] = re[u] - vr
                    im[v] = im[u] - vi
                    re[u] = re[u] + vr
                    im[u] = im[u] + vi
                    val nextWRe = wRe * wStepRe - wIm * wStepIm
                    wIm = wRe * wStepIm + wIm * wStepRe
                    wRe = nextWRe
                }
                start += len
            }
            len = len shl 1
        }

        val outCount = (n ushr 1) + 1
        val scale = 2f / n
        return FloatArray(outCount) { k ->
            hypot(re[k], im[k]) * scale
        }
    }

    interface SpectrumSourceMBean {
        fun spectrum(path: String, positionMs: Long): Array<Any?>?
    }

    private class SpectrumReceiver : SpectrumSourceMBean {
        override fun spectrum(path: String, positionMs: Long): Array<Any?>? = readSpectrumFrame()
    }
}
