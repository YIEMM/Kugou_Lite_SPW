package cn.spw.kugou.lite.sidecar

import java.io.File
import java.nio.file.Files
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.SourceDataLine
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * P2 真实输入源验证（2026-12-17）：播放一段 440Hz 测试音 → Windows 默认输出设备 →
 * kugou_bridge 的 WASAPI 环回采集 → Kotlin SpectrumMonitor → Rust realfft → latest 帧。
 * 若测试机没有音频输出设备则用 JUnit Assume 跳过（不把环境缺失当失败）。
 */
class SpectrumCaptureIntegrationTest {

    private fun extract(resource: String, dir: File) {
        val stream = NativeBridge::class.java.classLoader.getResourceAsStream("native/$resource")
            ?: error("测试类路径缺少 native/$resource")
        stream.use { input -> File(dir, resource).outputStream().use { out -> input.copyTo(out) } }
    }

    private fun tonePcm(freq: Float, sampleRate: Int, ms: Int): ByteArray {
        val frames = sampleRate * ms / 1000
        val out = ByteArray(frames * 4) // 16bit 立体声
        var p = 0
        for (i in 0 until frames) {
            val v = sin(2.0 * PI * freq * i / sampleRate).toFloat() * 0.25f
            val s = (v * 32767f).toInt().toShort()
            val lo = (s.toInt() and 0xFF).toByte()
            val hi = ((s.toInt() shr 8) and 0xFF).toByte()
            out[p++] = lo; out[p++] = hi; out[p++] = lo; out[p++] = hi
        }
        return out
    }

    @Test
    fun `WASAPI 环回采集真实播放的测试音并产出频谱帧`() {
        val work = Files.createTempDirectory("kugou-spectrum-capture").toFile()
        var line: SourceDataLine? = null
        var monitor: SpectrumMonitor? = null
        try {
            extract("kugou_bridge.dll", work)
            extract("kugou_server.dll", work)
            NativeBridge.prepare(work)
            assumeTrue(NativeBridge.spectrumAvailable(), "当前测试机没有新版 kugou_server.dll")

            val format = AudioFormat(44100f, 16, 2, true, false)
            val info = DataLine.Info(SourceDataLine::class.java, format)
            line = try {
                if (!AudioSystem.isLineSupported(info)) null else AudioSystem.getLine(info) as SourceDataLine
            } catch (_: LineUnavailableException) { null } catch (_: IllegalArgumentException) { null }
            assumeTrue(line != null, "测试机没有可用的默认音频输出设备，跳过真实采集测试")

            val m = SpectrumMonitor()
            monitor = m
            val started = m.start()
            assertTrue(started, "WASAPI 环回采集应能启动")

            val pcm = tonePcm(440f, 44100, 1200)
            val output = line!!
            output.open(format, pcm.size * 2)
            val player = Thread({
                try {
                    output.write(pcm, 0, pcm.size)
                    output.drain()
                } catch (_: Throwable) {} finally { try { output.stop(); output.close() } catch (_: Throwable) {} }
            }, "spectrum-test-tone")
            player.isDaemon = true
            player.start()

            var frame: SpectrumFrame? = null
            val deadline = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < deadline) {
                val f = m.latest
                if (f != null && f.bands.any { it > 0.0 }) { frame = f; break }
                Thread.sleep(30)
            }
            player.join(3000)
            assertNotNull(frame, "播放 1.2s 440Hz 测试音后应收到非零频谱帧；latest=${m.latest}")
            assertTrue(frame.bands.all { it.isFinite() } && frame.features.all { it.isFinite() }, "频谱帧不得含 NaN/Inf")
            assertTrue(frame.bands.sum() > 0.0, "真实采集到的频谱应有能量，实际=${frame.bands.toList()}")
        } finally {
            monitor?.close()
            try { line?.close() } catch (_: Throwable) {}
            work.deleteRecursively()
        }
    }
}
