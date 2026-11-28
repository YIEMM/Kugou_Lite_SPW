package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.ObjectName
import javax.management.StandardMBean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// =====================================================================================
// 第 ⑤ 项：底栏 external 形态提交/撤回（P0）。
//
// 根因（lead 转述的分析报告实证）：AmllBridge 只把 TTML 提交换成了 external 形态身份，
// 底栏 submitFooter 仍以 Host 形态（kugou-id + 真实 path）提交——AMLL 端
// PlaybackIdentity.matches 对 External↔Host 恒 false（interop/PlaybackIdentity.kt:17-20），
// 真机 19:45:25.749「底栏信息被拒」。AMLL 端点 FooterReceiverMBean 已有
// submitExternalFooter(providerId, providerName, endpoint, playbackProvider, sessionId,
// trackRevision, uri, keys, values) 与 clearExternalFooter(...)。
//
// 签名（interface FooterReceiverMBean 编译产物）：6 String + 1 long + 2 String[]。
// =====================================================================================

/** 与 AMLL FooterReceiverMBean 同形的底栏接口（含 external 扩展）。 */
interface FooterReceiverExtLike {
    fun getProtocolVersion(): Int
    fun isActive(): Boolean
    fun submitFooter(
        providerId: String, providerName: String, trackId: String, audioPath: String,
        keys: Array<out String>, values: Array<out String>,
    ): Boolean

    fun clearFooter(providerId: String, trackId: String, audioPath: String): Boolean

    fun submitExternalFooter(
        providerId: String, providerName: String, endpoint: String, playbackProvider: String,
        sessionId: String, trackRevision: Long, uri: String,
        keys: Array<out String>, values: Array<out String>,
    ): Boolean

    fun clearExternalFooter(
        providerId: String, endpoint: String, playbackProvider: String,
        sessionId: String, trackRevision: Long, uri: String,
    ): Boolean
}

data class ExtFooterCall(
    val providerId: String,
    val endpoint: String,
    val playbackProvider: String,
    val sessionId: String,
    val trackRevision: Long,
    val uri: String,
)

data class ExtFooterClearCall(val providerId: String, val endpoint: String)

class FooterReceiverExtImpl : FooterReceiverExtLike {
    val externalSubmits = java.util.concurrent.CopyOnWriteArrayList<ExtFooterCall>()
    val hostSubmits = java.util.concurrent.CopyOnWriteArrayList<String>()
    val externalClears = java.util.concurrent.CopyOnWriteArrayList<ExtFooterClearCall>()
    val hostClears = java.util.concurrent.CopyOnWriteArrayList<String>()

    override fun getProtocolVersion() = 1
    override fun isActive() = true
    override fun submitFooter(
        providerId: String, providerName: String, trackId: String, audioPath: String,
        keys: Array<out String>, values: Array<out String>,
    ): Boolean {
        hostSubmits += trackId
        return true
    }

    override fun clearFooter(providerId: String, trackId: String, audioPath: String): Boolean {
        hostClears += trackId
        return true
    }

    override fun submitExternalFooter(
        providerId: String, providerName: String, endpoint: String, playbackProvider: String,
        sessionId: String, trackRevision: Long, uri: String,
        keys: Array<out String>, values: Array<out String>,
    ): Boolean {
        externalSubmits += ExtFooterCall(providerId, endpoint, playbackProvider, sessionId, trackRevision, uri)
        return true
    }

    override fun clearExternalFooter(
        providerId: String, endpoint: String, playbackProvider: String,
        sessionId: String, trackRevision: Long, uri: String,
    ): Boolean {
        externalClears += ExtFooterClearCall(providerId, endpoint)
        return true
    }
}

class FooterExternalSubmitTest {

    private val server = ManagementFactory.getPlatformMBeanServer()
    private lateinit var impl: FooterReceiverExtImpl
    private val name = ObjectName("test:type=FooterExt")

    @BeforeTest
    fun setUp() {
        impl = FooterReceiverExtImpl()
        runCatching { if (server.isRegistered(name)) server.unregisterMBean(name) }
    }

    @AfterTest
    fun tearDown() {
        runCatching { AmllExternalPlayback.reset() }
        runCatching { AmllExternalPlayback.close() }
        runCatching { if (server.isRegistered(name)) server.unregisterMBean(name) }
    }

    private fun register() {
        server.registerMBean(StandardMBean(impl, FooterReceiverExtLike::class.java, false), name)
    }

    @Test
    fun `external 活跃时底栏走 submitExternalFooter 分支`() {
        register()
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-F1", "t", "a", "al", 1000, 0, true)
        val snapshot = AmllExternalPlayback.externalIdentitySnapshot()
        assertTrue(snapshot != null, "前置：外部源必须已推送")

        AmllBridge.submitFooterForTrack(
            server = server,
            receiver = name,
            trackId = "kugou-F1",
            audioPath = "C:\\fake\\path.flac",
            keys = arrayOf("匹配来源"),
            values = arrayOf("酷狗音乐"),
        )

        assertEquals(1, impl.externalSubmits.size, "external 活跃必须走 external 分支")
        assertEquals(0, impl.hostSubmits.size, "external 活跃时绝不能再走 Host 分支（会被 PlaybackIdentity.matches 拒）")
        val call = impl.externalSubmits[0]
        assertEquals(AmllExternalPlayback.PROVIDER, call.playbackProvider)
        assertEquals("kugou-F1", call.uri)
        assertEquals(
            NAME.canonicalName,
            call.endpoint,
            "endpoint 必须是我方 ExternalPlayback MBean 的 canonicalName（AMLL 用它构造 PlaybackIdentity.External）",
        )
        assertEquals(snapshot!!.sessionId, call.sessionId)
        assertEquals(snapshot.trackRevision, call.trackRevision)
    }

    @Test
    fun `非 external 时底栏走原 submitFooter 分支`() {
        register()
        // 不推送外部源（enabled 但无 current）
        AmllBridge.submitFooterForTrack(
            server = server,
            receiver = name,
            trackId = "kugou-F2",
            audioPath = "C:\\fake\\path2.flac",
            keys = arrayOf("匹配来源"),
            values = arrayOf("酷狗音乐"),
        )
        assertEquals(1, impl.hostSubmits.size, "无外部源时保持 Host 形态（兼容未启用 AMLL 外部播放的用户）")
        assertEquals("kugou-F2", impl.hostSubmits[0])
        assertEquals(0, impl.externalSubmits.size)
    }

    @Test
    fun `撤回与提交同形态`() {
        register()
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-F3", "t", "a", "al", 1000, 0, true)

        // external 形态提交后，撤回也必须走 clearExternalFooter
        AmllBridge.submitFooterForTrack(
            server = server,
            receiver = name,
            trackId = "kugou-F3",
            audioPath = "C:\\fake\\path3.flac",
            keys = arrayOf("匹配来源"),
            values = arrayOf("酷狗音乐"),
        )
        AmllBridge.clearFooterForTrack(
            server = server,
            receiver = name,
            trackId = "kugou-F3",
            audioPath = "C:\\fake\\path3.flac",
            external = true,
        )
        assertEquals(1, impl.externalClears.size, "external 模式撤回必须走 clearExternalFooter")
        assertEquals(0, impl.hostClears.size, "不能混用形态（Host clear 永远匹配不到 External 身份）")

        // Host 形态撤回
        AmllBridge.clearFooterForTrack(
            server = server,
            receiver = name,
            trackId = "kugou-F4",
            audioPath = "C:\\fake\\path4.flac",
            external = false,
        )
        assertEquals(1, impl.hostClears.size, "Host 模式撤回走原 clearFooter")
    }

    @Test
    fun `external 活跃时 withdraw 走 clearExternalFooter 而非 clearFooter`() {
        register()
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish("kugou-W1", "t", "a", "al", 1000, 0, true)

        // 复现 F1（审查发现）：withdraw 的分流判据原为 pushed.trackId 前缀，
        // 但 Pushed 一律以 kugou-xxx 构造，external 分支永不命中 → external 模式
        // 撤回全走 Host 形态，AMLL 端 External↔Host matches 恒 false → 撤不干净。
        AmllBridge.withdraw(server, name, AmllBridge.Pushed("kugou-W1", "C:\\fake\\w.flac", 1))

        assertEquals(1, impl.externalClears.size, "external 活跃时撤回必须走 clearExternalFooter")
        assertEquals(0, impl.hostClears.size, "绝不能混形态撤回（Host clear 匹配不到 External 身份）")
    }

    private companion object {
        // 占位：NAME 常量放这里供以后扩展（与其它 Amll 测试一致）
        val NAME: ObjectName =
            ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,provider=" + AmllExternalPlayback.PROVIDER)
    }
}
