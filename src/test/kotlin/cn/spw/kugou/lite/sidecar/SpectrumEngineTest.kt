package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Kotlin 上层频谱引擎的纯 JVM 单测（2026-12-17）：用假后端验证生命周期与数据形状。 */
class SpectrumEngineTest {

    private class FakeBackend(var avail: Boolean = true) : SpectrumBackend {
        val calls = mutableListOf<String>()
        var nextState = 7L
        var hasFrame = true
        override fun available(): Boolean { calls += "available"; return avail }
        override fun init(): Long { calls += "init"; return nextState }
        override fun drop(state: Long) { calls += "drop:$state" }
        override fun reset(state: Long) { calls += "reset:$state" }
        override fun feed(state: Long, pcm: ByteArray, encoding: Int, sampleRate: Int, channels: Int) {
            calls += "feed:$state:${pcm.size}:$encoding:$sampleRate:$channels"
        }
        override fun poll(state: Long, bands: DoubleArray, features: FloatArray): Boolean {
            calls += "poll:$state"
            if (!hasFrame) return false
            for (i in bands.indices) bands[i] = i / 100.0
            for (i in features.indices) features[i] = i / 10f
            return true
        }
    }

    @Test
    fun `open 后在每次 poll 返回 40 bands 与 20 features 的独立副本`() {
        val fake = FakeBackend()
        val engine = SpectrumEngine(fake)
        assertTrue(engine.open())
        assertTrue(engine.isOpen)
        assertEquals(1, fake.calls.count { it == "init" }, "open 只创建一次状态")
        assertTrue(engine.open(), "重复 open 幂等")
        assertEquals(1, fake.calls.count { it == "init" })

        assertTrue(engine.feedPcm(byteArrayOf(1, 2, 3, 4), sampleRate = 44100, channels = 2))
        assertTrue("feed:7:4:2:44100:2" in fake.calls)
        val frame = engine.poll()
        assertNotNull(frame)
        assertEquals(SPECTRUM_BAND_COUNT, frame.bands.size)
        assertEquals(SPECTRUM_FEATURE_COUNT, frame.features.size)
        assertEquals(0.39, frame.bands[39], 1e-9)
        assertEquals(1.9f, frame.features[19], 1e-6f)
        // 两次 poll 必须给出不同对象，调用方持有的旧帧不能被下一次覆盖
        val frame2 = engine.poll()
        assertNotNull(frame2)
        assertTrue(frame !== frame2)
        assertTrue(frame.contentEquals(frame2))
        assertFalse(frame.bands === frame2.bands)
    }

    @Test
    fun `没有新帧时 poll 返回 null`() {
        val fake = FakeBackend().apply { hasFrame = false }
        val engine = SpectrumEngine(fake)
        assertTrue(engine.open())
        assertNull(engine.poll())
        assertTrue("poll:7" in fake.calls)
    }

    @Test
    fun `旧库没有频谱导出时 open 返回 false 且不调用 init`() {
        val fake = FakeBackend(avail = false)
        val engine = SpectrumEngine(fake)
        assertFalse(engine.open())
        assertFalse(engine.isOpen)
        assertFalse(engine.feedPcm(byteArrayOf(1), 44100, 2))
        assertNull(engine.poll())
        assertEquals(listOf("available"), fake.calls)
    }

    @Test
    fun `非法参数在调用原生前被拒`() {
        val fake = FakeBackend()
        val engine = SpectrumEngine(fake)
        assertTrue(engine.open())
        assertFalse(engine.feedPcm(ByteArray(0), 44100, 2), "空 PCM")
        assertFalse(engine.feedPcm(byteArrayOf(1), 0, 2), "采样率非法")
        assertFalse(engine.feedPcm(byteArrayOf(1), 44100, 0), "声道数非法")
        assertTrue(fake.calls.none { it.startsWith("feed:") }, "非法输入不能进原生")
    }

    @Test
    fun `close 只 drop 一次 之后 feed poll reset 均安全空操作`() {
        val fake = FakeBackend()
        val engine = SpectrumEngine(fake)
        assertTrue(engine.open())
        engine.reset()
        assertTrue("reset:7" in fake.calls)
        engine.close()
        engine.close()
        assertFalse(engine.isOpen)
        assertEquals(1, fake.calls.count { it == "drop:7" })
        assertFalse(engine.feedPcm(byteArrayOf(1, 2), 44100, 2))
        assertNull(engine.poll())
        engine.reset()
        assertEquals(1, fake.calls.count { it == "reset:7" }, "关闭后 reset 不触达原生")
    }
}
