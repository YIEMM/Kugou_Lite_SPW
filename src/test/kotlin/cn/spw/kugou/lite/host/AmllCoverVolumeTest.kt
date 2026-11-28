package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.ObjectName
import javax.management.openmbean.CompositeData
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// =====================================================================================
// 第 ① 项（封面直供）+ 第 ② 项（音量）契约测试。
//
// 封面：AMLL 端 artworkKey = trackId + coverUrl（ExternalPlaybackClient.kt:122），
// coverUrl 为空则不加载封面（可接受降级）。此前 Snapshot.coverUrl 硬编码 ""，
// coverUrl 应经 TrackMeta 随 publish 传入。
//
// 音量：AMLL 端 changeVolume 会调 setVolume(int)（ExternalPlaybackClient.volume :85-87），
// 缺失时返回 false → AmllRuntime.changeVolume 抛「外部音源未接受音量调节」；
// 且 Snapshot.volumePercent 硬编码 100，滑块显示恒满格。必须补齐两端。
// =====================================================================================
class AmllCoverVolumeTest {

    private val server = ManagementFactory.getPlatformMBeanServer()

    @BeforeTest
    fun setUp() {
        runCatching { AmllExternalPlayback.reset() }
        runCatching { AmllExternalPlayback.close() }
        runCatching { if (server.isRegistered(NAME)) server.unregisterMBean(NAME) }
    }

    @AfterTest
    fun tearDown() {
        runCatching { AmllExternalPlayback.reset() }
        runCatching { AmllExternalPlayback.close() }
        runCatching { if (server.isRegistered(NAME)) server.unregisterMBean(NAME) }
    }

    private fun snapshot(): CompositeData? =
        runCatching { server.getAttribute(NAME, "Snapshot") as? CompositeData }.getOrNull()

    // ------------------------------------------------------------ ① 封面

    @Test
    fun `publish 带 coverUrl 并进 Snapshot`() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish(
            "kugou-C1", "t", "a", "al", 1000, 0, true,
            coverUrl = "http://imgcache.kugou.com/1.jpg",
        )
        assertEquals(
            "http://imgcache.kugou.com/1.jpg",
            snapshot()!!["coverUrl"],
            "coverUrl 必须原样进 Snapshot（AMLL 端 artworkKey 用它算封面键）",
        )
    }

    @Test
    fun `coverUrl 为空时保持空串`() {
        AmllExternalPlayback.start()
        // 不传 coverUrl（默认 null）：无封面是可接受状态，必须落空串而非 null
        //（CompositeType.STRING 不接受 null 值，塞 null 会让 CompositeDataSupport 直接抛）。
        AmllExternalPlayback.publish("kugou-C2", "t", "a", "al", 1000, 0, true)
        assertEquals("", snapshot()!!["coverUrl"], "null coverUrl 必须落空串")
    }

    @Test
    fun `coverUrl 换曲后更新`() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-C3", "t", "a", "al", 1000, 0, true, coverUrl = "http://x/1.jpg")
        AmllExternalPlayback.publish("kugou-C4", "t", "a", "al", 1000, 0, true, coverUrl = "http://x/2.jpg")
        assertEquals("http://x/2.jpg", snapshot()!!["coverUrl"], "换曲必须换成新封面")
        // 同曲二次 publish 不带 coverUrl：G6 起空值不覆盖非空——null 语义是
        // 「本次没有新的封面信息」，保持旧值（http://x/2.jpg）。真机时序里
        // 补登记（putMeta 晚到）先推过带封面的值，后续 meta 缺失的重推不得清掉它。
        AmllExternalPlayback.publish("kugou-C4", "t", "a", "al", 1000, 0, true)
        assertEquals("http://x/2.jpg", snapshot()!!["coverUrl"], "同曲空值补推保持旧封面（G6）")
    }

    // ------------------------------------------------------------ ② 音量

    @Test
    fun `setVolume 暴露为 MBean 操作`() {
        AmllExternalPlayback.start()
        val op = server.getMBeanInfo(NAME).operations.firstOrNull { it.name == "setVolume" }
        assertTrue(op != null, "AMLL 端按 MBeanInfo.operations 查 setVolume(int)，缺失即音量控制失效")
        assertEquals(listOf("int"), op!!.signature.map { it.type }, "签名必须是 (int)（AMLL 端写死）")
    }

    @Test
    fun `volumePercent 反映宿主音量`() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-V1", "t", "a", "al", 1000, 0, true)
        // 无宿主环境（单测）读不到 AppConfig：降级必须保持可解析的 Int 而非抛异常。
        // 宿主真机值在 0..100；这里锁定「能取到合法 Int 且 coerce 在 0..100」。
        val v = snapshot()!!["volumePercent"] as Int
        assertTrue(v in 0..100, "volumePercent 必须是 0..100 的合法值（反射失败降级 100）")
    }

    private companion object {
        val NAME: ObjectName =
            ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,provider=" + AmllExternalPlayback.PROVIDER)
    }
}
