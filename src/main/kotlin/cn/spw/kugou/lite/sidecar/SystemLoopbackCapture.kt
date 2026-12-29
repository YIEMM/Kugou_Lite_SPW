package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 本地播放音频采集（Windows WASAPI 默认输出设备环回，复用 `kugou_bridge.dll` 既有导出）。
 *
 * 无需 SPW Media Runtime，也不需要重新编译原生库；直接读取当前电脑正在播放的声音，
 * 并统一转为 16-bit signed little-endian mono PCM，交给 [RecognizeApi.processPcm] 降采样到
 * 8000 Hz 后提交 `/audio/match`。
 */
object SystemLoopbackCapture {

    private const val TAG = "loopback-capture"

    /** 一段环回采集结果。 */
    data class CaptureSegment(
        val pcm16LeMono: ByteArray,
        val sampleRate: Int,
        val error: String? = null,
    )

    /**
     * 把交错原始 PCM（来自 WASAPI `GetMixFormat`）转为 16-bit 小端单声道 PCM。
     *
     * @param encoding `4` = float32 LE, `2` = int16 LE, `3` = int8 unsigned
     * @param channels 声道数（多声道按帧取平均，避免丢失任一声道）
     */
    internal fun interleavedToPcm16Mono(bytes: ByteArray, encoding: Int, channels: Int): ByteArray {
        val ch = channels.coerceAtLeast(1)
        val bytesPerSample = when (encoding) {
            SPECTRUM_PCM_FLOAT32 -> 4
            SPECTRUM_PCM_INT16 -> 2
            SPECTRUM_PCM_INT8 -> 1
            else -> return ByteArray(0)
        }
        val frameSize = bytesPerSample * ch
        val frames = bytes.size / frameSize
        if (frames <= 0) return ByteArray(0)

        val inBuf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteArray(frames * 2)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until frames) {
            var sum = 0.0
            for (c in 0 until ch) {
                val off = i * frameSize + c * bytesPerSample
                val sample = when (encoding) {
                    SPECTRUM_PCM_FLOAT32 -> inBuf.getFloat(off).toDouble().coerceIn(-1.0, 1.0)
                    SPECTRUM_PCM_INT16 -> inBuf.getShort(off).toDouble() / 32768.0
                    SPECTRUM_PCM_INT8 -> ((bytes[off].toInt() and 0xFF) - 128).toDouble() / 128.0
                    else -> 0.0
                }
                sum += sample
            }
            val mono = (sum / ch).coerceIn(-1.0, 1.0)
            val s = (mono * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
            outBuf.putShort(s)
        }
        return out
    }

    /**
     * 采集一段本地正在播放的系统音频（阻塞，必须在后台线程调用）。
     */
    fun recordSegment(
        durationMs: Long = 5_000L,
        shouldCancel: () -> Boolean = { false },
        onLevel: (Float) -> Unit = {},
    ): CaptureSegment {
        // 确保边车与桥接库已加载
        if (SidecarManager.ensureStarted() == null) {
            return CaptureSegment(
                pcm16LeMono = ByteArray(0),
                sampleRate = RecognizeApi.TARGET_SAMPLE_RATE,
                error = "边车未就绪，无法启动系统音频环回采集",
            )
        }

        val wasActive = NativeBridge.spectrumCaptureActive()
        val rate = if (wasActive) {
            NativeBridge.spectrumCaptureSampleRate()
        } else {
            NativeBridge.spectrumCaptureStart()
        }
        if (rate <= 0) {
            return CaptureSegment(
                pcm16LeMono = ByteArray(0),
                sampleRate = RecognizeApi.TARGET_SAMPLE_RATE,
                error = "无法启动系统音频环回采集，请确认存在可用的音频输出设备",
            )
        }

        val channels = NativeBridge.spectrumCaptureChannels().coerceAtLeast(1)
        val encoding = NativeBridge.spectrumCaptureEncoding()
        if (encoding != SPECTRUM_PCM_FLOAT32 && encoding != SPECTRUM_PCM_INT16 && encoding != SPECTRUM_PCM_INT8) {
            if (!wasActive) runCatching { NativeBridge.spectrumCaptureStop() }
            return CaptureSegment(
                pcm16LeMono = ByteArray(0),
                sampleRate = rate,
                error = "不支持的系统混音格式（encoding=$encoding）",
            )
        }

        // 丢弃启动前缓冲里可能残留的旧数据
        runCatching { NativeBridge.spectrumCaptureTake() }

        val acc = ByteArrayOutputStream()
        return try {
            val deadline = System.currentTimeMillis() + durationMs
            while (System.currentTimeMillis() < deadline && !shouldCancel()) {
                val raw = NativeBridge.spectrumCaptureTake()
                if (raw.isNotEmpty()) {
                    val mono16 = interleavedToPcm16Mono(raw, encoding, channels)
                    if (mono16.isNotEmpty()) {
                        acc.write(mono16)
                        onLevel(computeNormalizedLevel(mono16))
                    }
                }
                Thread.sleep(40L)
            }
            val collected = acc.toByteArray()
            Diag.info(
                TAG,
                "WASAPI 环回采集完成：rate=${rate}Hz, ch=$channels, enc=$encoding, bytes=${collected.size}",
            )
            CaptureSegment(
                pcm16LeMono = collected,
                sampleRate = rate,
                error = if (collected.isEmpty() && !shouldCancel()) "未采集到系统播放音频，请确认正在播放声音" else null,
            )
        } catch (e: Throwable) {
            Diag.warn(TAG, "WASAPI 环回采集异常：${e.message}")
            CaptureSegment(
                pcm16LeMono = ByteArray(0),
                sampleRate = rate,
                error = "系统音频采集失败：${e.message ?: e.javaClass.simpleName}",
            )
        } finally {
            if (!wasActive) {
                runCatching { NativeBridge.spectrumCaptureStop() }
            }
        }
    }

    internal fun computeNormalizedLevel(pcm16Le: ByteArray, length: Int = pcm16Le.size): Float {
        var max = 0
        var i = 0
        while (i + 1 < length) {
            val s = ((pcm16Le[i].toInt() and 0xFF) or (pcm16Le[i + 1].toInt() shl 8)).toShort().toInt()
            val a = abs(s)
            if (a > max) max = a
            i += 2
        }
        return (max / 16000f).coerceIn(0f, 1f)
    }
}
