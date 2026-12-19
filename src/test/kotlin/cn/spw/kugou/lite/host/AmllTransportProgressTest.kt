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

// =====================================================================================
// 第 ③ 项（播放控制）+ 第 ④ 项（进度）契约测试。
//
// 播放控制：AMLL 端 supportsTransport（ExternalPlaybackClient.kt:70-77）要求
// MBean 有 control(String,long,String,String,long) 或 play/pause/previous/next
// 四个无参操作**齐备**；缺任何一个 AMLL 都把外部源当成不可控制，
// AmllRuntime.transport 回退宿主（:178-181），底栏播放键失效。
//
// 进度：Snapshot.positionMs/playing/playbackSpeed 此前硬编码 0/false……
// AMLL 端 currentPosition() 用 positionMs + (now - sampledAtNanos) * speed 外推，
// positionMs 恒 0 = 进度条每秒从零重放。必须经 PlaybackMonitor.getLyricsTime()
// （javap 证实 public StateFlow<Long> 未混淆）读真实进度；
// playing 用两次采样位置推进判定（位置在动=在播）。
// =====================================================================================
class AmllTransportProgressTest {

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

    private fun ops(): List<String> =
        server.getMBeanInfo(NAME).operations.map { it.name }

    // ------------------------------------------------------------ ③ 播放控制

    @Test
    fun `四个无参 transport 操作齐备暴露`() {
        AmllExternalPlayback.start()
        val names = ops()
        for (op in listOf("play", "pause", "previous", "next")) {
            val found = server.getMBeanInfo(NAME).operations.firstOrNull { it.name == op }
            assertNotNull(found, "AMLL supportsTransport 要求四个无参操作齐备，缺 $op 即判定不可控制")
            assertEquals(0, found!!.signature.size, "$op 必须无参（AMLL 端按空签名 invoke）")
        }
    }

    @Test
    fun `transport 操作在无宿主环境安全降级不抛异常`() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-T1", "t", "a", "al", 1000, 0, true)
        // 单测没有宿主 PlaybackController：invoke 必须安静返回（void），
        // 绝不能抛异常打断 AMLL 的轮询线程。
        for (op in listOf("play", "pause", "previous", "next")) {
            server.invoke(NAME, op, emptyArray<Any>(), emptyArray<String>())
        }
    }

    /** 宿主控制器：第一次转发前还没被任何播放动作解析过（真机启动后首次在 AMLL 页按播放）。 */
    class LazyTransportHost {
        val calls = mutableListOf<String>()
        fun prepare() { calls += "prepare" }
        fun play() { calls += "play" }
        fun pause() { calls += "pause" }
        fun previous() { calls += "previous" }
        fun next() { calls += "next" }
        @Suppress("unused") fun changeVolume(value: Float) { calls += "volume:$value" }
    }

    @Test
    fun `控制器尚未解析时 transport 必须懒解析后转发成功`() {
        // 真机缺陷（2026-12-18）：启动后还没播过歌，volumeForwarder() 只读缓存的 controller=null，
        // 从 AMLL 页按播放键全部落进「控制器未就绪或方法缺失」DEBUG；应在转发时 ensureController 一次。
        PlaybackBridge.resetHostSeamsForTest()
        val host = LazyTransportHost()
        try {
            AmllExternalPlayback.start()
            AmllExternalPlayback.publish("kugou-T2", "t", "a", "al", 1000, 0, true)
            // 未注入控制器：安全降级不抛，也不能算转发成功
            server.invoke(NAME, "play", emptyArray<Any>(), emptyArray<String>())
            assertTrue(host.calls.isEmpty())
            // 宿主控制器就绪：下一次调用必须自动解析并真正调用宿主方法
            PlaybackBridge.controllerForTest = host
            for (op in listOf("play", "pause", "previous", "next")) {
                server.invoke(NAME, op, emptyArray<Any>(), emptyArray<String>())
            }
            assertEquals(listOf("play", "pause", "previous", "next"), host.calls, "四个 transport 操作都必须懒解析并转发到宿主控制器")
        } finally {
            PlaybackBridge.resetHostSeamsForTest()
        }
    }

    @Test
    fun `控制器暂缺方法时安全降级 补全后下一次恢复`() {
        PlaybackBridge.resetHostSeamsForTest()
        class PartialHost {
            val calls = mutableListOf<String>()
            fun prepare() { calls += "prepare" }
            fun play() { calls += "play" }
        }
        val partial = PartialHost()
        val full = LazyTransportHost()
        try {
            PlaybackBridge.controllerForTest = partial
            AmllExternalPlayback.start()
            AmllExternalPlayback.publish("kugou-T3", "t", "a", "al", 1000, 0, true)
            server.invoke(NAME, "play", emptyArray<Any>(), emptyArray<String>())
            server.invoke(NAME, "pause", emptyArray<Any>(), emptyArray<String>()) // 缺 pause：忽略不抛
            assertEquals(listOf("play"), partial.calls)
            PlaybackBridge.controllerForTest = full
            server.invoke(NAME, "pause", emptyArray<Any>(), emptyArray<String>())
            assertEquals(listOf("pause"), full.calls, "控制器补齐方法后下一次转发恢复")
        } finally {
            PlaybackBridge.resetHostSeamsForTest()
        }
    }

    // ------------------------------------------------------------ ④ 进度

    @Test
    fun `快照含可解析的进度字段`() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-P1", "t", "a", "al", 200_000, 0, true)
        val snap = snapshot()!!
        // 无宿主环境读不到 PlaybackMonitor：字段必须仍是合法类型（Long/Boolean/Double），
        // 降级值可解析 —— AMLL 端 number()/playing 判定不抛异常。
        val pos = snap["positionMs"] as Long
        assertTrue(pos >= 0, "positionMs 必须 >= 0（降级 0）")
        assertEquals(false, snap["playing"], "读不到宿主进度时 playing 必须降级 false（不能谎报在播）")
        val speed = snap["playbackSpeed"] as Double
        assertTrue(speed in 0.1..8.0, "playbackSpeed 必须落在 AMLL 接受范围 0.1..8.0")
    }

    @Test
    fun `进度采样回调更新快照`() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-P2", "t", "a", "al", 200_000, 0, true)
        // 模拟 TrackWatcher 轮询采到的进度：位置推进且采样两次位置不同 → playing=true
        AmllExternalPlayback.reportProgress(5_000, 1.0f)
        AmllExternalPlayback.reportProgress(6_000, 1.0f)
        val snap = snapshot()!!
        assertEquals(6_000L, snap["positionMs"], "最新采样位置必须进 Snapshot")
        assertEquals(true, snap["playing"], "两次采样位置推进必须判定 playing=true")
        assertEquals(1.0, snap["playbackSpeed"], "采样传入的速度必须进 Snapshot")
    }

    @Test
    fun `位置停滞连续三次才判定为暂停（迟滞）`() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-P3", "t", "a", "al", 200_000, 0, true)
        // S5（审查）迟滞：getLyricsTime 按歌词行更新时行间隔可超轮询周期，
        // 两次停滞就判暂停会让播放中 playing 反复翻转。
        AmllExternalPlayback.reportProgress(10_000, 1.0f)
        AmllExternalPlayback.reportProgress(10_000, 1.0f)
        assertEquals(true, snapshot()!!["playing"], "停滞不足阈值必须仍判在播（迟滞防抖）")
        AmllExternalPlayback.reportProgress(10_000, 1.0f)
        AmllExternalPlayback.reportProgress(10_000, 1.0f)
        assertEquals(false, snapshot()!!["playing"], "连续停滞达阈值（≈2.1s）才判暂停")
        // 恢复推进立即回到在播
        AmllExternalPlayback.reportProgress(11_000, 1.0f)
        assertEquals(true, snapshot()!!["playing"], "位置恢复推进必须立即判回在播")
    }

    private companion object {
        val NAME: ObjectName =
            ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,provider=" + AmllExternalPlayback.PROVIDER)
    }
}
