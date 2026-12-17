package cn.spw.kugou.lite.sidecar

import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 真实 JNI 集成测试（2026-12-17）：加载资源目录里的 kugou_bridge.dll + kugou_server.dll，
 * 用 440Hz 16bit 立体声 PCM 走完整链路：Kotlin SpectrumEngine → JNI → Rust realfft →
 * 40 bands / 20 features 帧回传。只在 Windows 测试机跑（项目本来就是 Windows 宿主插件）。
 */
class SpectrumNativeIntegrationTest {

    private fun extract(resource: String, dir: File) {
        val stream = NativeBridge::class.java.classLoader.getResourceAsStream("native/$resource")
            ?: error("测试类路径缺少 native/$resource（先跑 processResources）")
        stream.use { input -> File(dir, resource).outputStream().use { out -> input.copyTo(out) } }
    }

    /** 与上游 spectrum.rs 的 sine_pcm_16bit 相同：440Hz、0.8 幅度、双声道重复写。 */
    private fun sinePcm16(freq: Float, sampleRate: Int, frames: Int): ByteArray {
        val out = ByteArray(frames * 4)
        var pos = 0
        for (i in 0 until frames) {
            val t = i.toFloat() / sampleRate.toFloat()
            val v = sin(2.0 * PI * freq * t).toFloat() * 0.8f
            val s = (v * 32767.0f).coerceIn(-32768f, 32767f).toInt().toShort()
            val lo = (s.toInt() and 0xFF).toByte()
            val hi = ((s.toInt() shr 8) and 0xFF).toByte()
            out[pos++] = lo; out[pos++] = hi; out[pos++] = lo; out[pos++] = hi
        }
        return out
    }

    @Test
    fun `JNI 全链路 440Hz 正弦 PCM 产出合理频谱帧且 reset 清空`() {
        val work = Files.createTempDirectory("kugou-spectrum-native").toFile()
        try {
            extract("kugou_bridge.dll", work)
            extract("kugou_server.dll", work)
            NativeBridge.prepare(work)
            assertTrue(NativeBridge.spectrumAvailable(), "新 kugou_server.dll 应导出完整 spectrum_* 符号")

            val engine = SpectrumEngine()
            assertTrue(engine.open(), "spectrum_init 应成功")
            try {
                assertNull(engine.poll(), "还没喂 PCM 时没有新帧")

                val pcm = sinePcm16(440f, 44100, 1024 * 2 + 256)
                assertTrue(engine.feedPcm(pcm, sampleRate = 44100, channels = 2))
                val frame = engine.poll()
                assertNotNull(frame, "首次喂满 1024 帧后应能拉取一帧")
                assertEquals(40, frame.bands.size)
                assertEquals(20, frame.features.size)
                assertTrue(frame.bands.all { it.isFinite() }, "频带不得为 NaN/Inf")
                assertTrue(frame.features.all { it.isFinite() }, "特征不得为 NaN/Inf")
                val peak = frame.bands.indices.maxByOrNull { kotlin.math.abs(frame.bands[it]) } ?: -1
                assertTrue(peak in 7..13, "440Hz 能量峰值应落在中间频带，实际 peak=$peak")
                assertTrue(frame.features[16] > 0.3f && frame.features[16] < 0.7f, "RMS 特征应在 0.3–0.7，实际 ${frame.features[16]}")
                assertNull(engine.poll(), "单槽邮箱取走即清空")

                engine.reset()
                assertFalse(engine.feedPcm(ByteArray(0), 44100, 2))
                assertNull(engine.poll(), "reset 后没有残留帧")
            } finally {
                engine.close()
            }
        } finally {
            work.deleteRecursively()
        }
    }
}
