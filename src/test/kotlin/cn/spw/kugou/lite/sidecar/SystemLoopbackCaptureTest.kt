package cn.spw.kugou.lite.sidecar

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

class SystemLoopbackCaptureTest {

    @Test
    fun convertsFloat32StereoToPcm16Mono() {
        val floats = floatArrayOf(0.5f, -0.5f, 1.0f, 1.0f, -1.0f, -1.0f)
        val inBuf = ByteBuffer.allocate(floats.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        floats.forEach { inBuf.putFloat(it) }

        val out = SystemLoopbackCapture.interleavedToPcm16Mono(
            bytes = inBuf.array(),
            encoding = SPECTRUM_PCM_FLOAT32,
            channels = 2,
        )
        assertEquals(6, out.size)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, outBuf.short.toInt())
        assertEquals(32767, outBuf.short.toInt())
        assertEquals(-32767, outBuf.short.toInt())
    }

    @Test
    fun convertsInt16StereoToPcm16Mono() {
        val shorts = shortArrayOf(1000, 3000, -2000, -2000)
        val inBuf = ByteBuffer.allocate(shorts.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        shorts.forEach { inBuf.putShort(it) }

        val out = SystemLoopbackCapture.interleavedToPcm16Mono(
            bytes = inBuf.array(),
            encoding = SPECTRUM_PCM_INT16,
            channels = 2,
        )
        assertEquals(4, out.size)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2000, outBuf.short.toInt())
        assertEquals(-2000, outBuf.short.toInt())
    }

    @Test
    fun unsupportedEncodingReturnsEmpty() {
        assertEquals(
            0,
            SystemLoopbackCapture.interleavedToPcm16Mono(ByteArray(16), encoding = 99, channels = 2).size,
        )
    }
}
