package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.ObjectName
import javax.management.openmbean.CompositeData
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// External Playback 提供方：把本插件的播放状态推给 AMLL，替代它那个不可靠的宿主 API。
// 真机实测（5 次点歌）：AMLL 拒绝真实 path 与空 path（两条都拒）
// => AMLL 侧 currentIdentity() 恒 null，它调 getCurrentMediaItem() 拿不到曲目。
// AMLL 留有正规通道：扫描 dev.gaboron.spw:type=ExternalPlayback,version=1,*
// 读 ProtocolVersion 与 Snapshot。注册该 MBean 并推状态即可绕开 null 路径。
// 身份对齐：外部模式下 AMLL 返回 TrackIdentity(trackId, "")，path 恒空；
// matches 规则「两端 path 都空 -> 只比 id」，故提交 TTML 的 trackId 必须等于 computeTrackId。
class AmllExternalPlaybackTest {

    private val server = ManagementFactory.getPlatformMBeanServer()

    @BeforeTest
    fun setUp() {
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

    @Test
    fun startsAndRegistersProtocolVersion1() {
        AmllExternalPlayback.start()
        assertTrue(server.isRegistered(NAME), "应注册 MBean")
        assertEquals(1, server.getAttribute(NAME, "ProtocolVersion"), "协议版本必须是 1")
    }

    @Test
    fun inactiveWhenNothingPublished() {
        AmllExternalPlayback.start()
        val snap = snapshot()
        assertNotNull(snap, "Snapshot 必须存在（null 会被 AMLL 跳过）")
        assertEquals(false, snap["active"], "没在播时 active 必须 false")
    }

    @Test
    fun snapshotFieldsAfterPublish() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-ABC", "标题", "歌手", "专辑", 200_000, 1_500, true)
        val snap = snapshot()!!
        assertEquals(true, snap["active"])
        assertEquals("kugou-ABC", snap["uri"], "uri 必须原样带上，AMLL 用它当 media.id")
        assertEquals("标题", snap["title"])
        assertEquals("歌手", snap["artist"])
        assertEquals("专辑", snap["album"])
        assertEquals(200_000L, snap["durationMs"])
        // 契约变更（第④项进度）：playing 不再取 publish 的参数，改由两次采样位置
        // 推进判定（单次采样无法区分「暂停」与「seek 回原位」，推进判定是可得的
        // 最稳信号；见 AmllTransportProgressTest 的判定用例）。这里补两笔采样
        // 模拟「在播且位置前进」，锁定 playing=true 的完整链路。
        AmllExternalPlayback.reportProgress(1_500, 1.0f)
        AmllExternalPlayback.reportProgress(2_500, 1.0f)
        assertEquals(true, snapshot()!!["playing"], "两次采样位置推进必须判定 playing=true")
        assertTrue((snap["provider"] as String).isNotBlank(), "provider 不能空，空了 AMLL 丢弃")
        assertTrue((snap["sessionId"] as String).isNotBlank(), "sessionId 不能空")
    }

    @Test
    fun trackRevisionIncrementsOnTrackChange() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-A", "A", "", "", 1000, 0, false)
        val first = snapshot()!!["trackRevision"] as Long
        AmllExternalPlayback.publish("kugou-B", "B", "", "", 1000, 0, false)
        val second = snapshot()!!["trackRevision"] as Long
        assertTrue(second > first, "换曲必须抬 trackRevision")
    }

    @Test
    fun trackRevisionStableForSameTrack() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-A", "A", "", "", 1000, 0, false)
        val first = snapshot()!!["trackRevision"] as Long
        AmllExternalPlayback.publish("kugou-A", "A", "", "", 1000, 900, true)
        val second = snapshot()!!["trackRevision"] as Long
        assertEquals(first, second, "同一首歌进度变化不应抬 trackRevision")
    }

    @Test
    fun clearReturnsToInactive() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-A", "A", "", "", 1000, 0, true)
        assertEquals(true, snapshot()!!["active"])
        AmllExternalPlayback.clear()
        assertEquals(false, snapshot()!!["active"])
    }

    @Test
    fun computedTrackIdMatchesCurrent() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-XYZ", "t", "a", "al", 1000, 0, true)
        val snap = snapshot()!!
        val expected = AmllExternalPlayback.computeTrackId(
            NAME.canonicalName,
            snap["provider"] as String,
            snap["sessionId"] as String,
            snap["trackRevision"] as Long,
            "kugou-XYZ",
        )
        assertTrue(expected.startsWith("external:"), "必须带 external: 前缀")
        assertEquals(expected, AmllExternalPlayback.currentExternalTrackId(),
            "currentExternalTrackId 必须与按当前快照算出的值一致，否则提交时对不上身份")
    }

    @Test
    fun seekToIsExposedAsMBeanOperation() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-SEEK", "t", "a", "al", 1000, 0, true)
        // AMLL 的 ExternalPlaybackClient.seek 会先查 MBeanInfo.operations 里有没有
        // seekTo(String,long)；没有就返回 false，然后 AmllRuntime.seekCurrent 抛
        // 「外部音源未接受跳转」。真机截图确认过这条路径，必须保住这个操作。
        val ops = server.getMBeanInfo(NAME).operations
        val seek = ops.firstOrNull { it.name == "seekTo" }
        assertNotNull(seek, "必须暴露 seekTo 操作，否则 AMLL 跳转会报「外部音源未接受跳转」")
        assertEquals(
            listOf("java.lang.String", "long"),
            seek!!.signature.map { it.type },
            "签名必须是 AMLL 认识的 [String, long]（SEEK_SIGNATURE）",
        )
    }

    @Test
    fun seekToRejectsNonCurrentTrack() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-NOW", "t", "a", "al", 1000, 0, true)
        // 非当前曲目的跳转必须拒绝：AMLL 时序错位时会把上一首的位置发过来，
        // 盲目执行会打断用户正在听的歌。宿主调用会失败但被 runCatching 吞掉，
        // 这里只断言「返回 false」这一可观察结果。
        assertEquals(
            false,
            server.invoke(NAME, "seekTo", arrayOf<Any>("kugou-OTHER", 5000L),
                arrayOf("java.lang.String", "long")),
            "非当前曲目的跳转必须拒绝",
        )
    }

    private companion object {
        val NAME: ObjectName =
            ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,provider=" + AmllExternalPlayback.PROVIDER)
    }
}
