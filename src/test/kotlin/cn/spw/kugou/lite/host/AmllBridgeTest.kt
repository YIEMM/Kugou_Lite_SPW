package cn.spw.kugou.lite.host

import java.io.StringReader
import java.lang.management.ManagementFactory
import java.util.concurrent.CopyOnWriteArrayList
import javax.management.InstanceAlreadyExistsException
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.xml.sax.InputSource

// =====================================================================================
// 假接收器：与 AMLL 真实实现同构（自定义接口 + StandardMBean + 平台 MBeanServer）
//
// 为什么必须这样做：AMLL 端（build-research/amll-ref/TtmlBridge.kt、FooterBridge.kt）
// 就是用 StandardMBean 把「只含 JDK 类型的接口」注册到平台 MBeanServer。用同一套机制
// 造替身，[AmllBridge] 走的 isRegistered / getAttribute / getMBeanInfo / invoke 四条
// 路径与真机完全一致。手写 DynamicMBean 反而容易把签名串写错，测出来的绿是假的。
// =====================================================================================

// 注意：下面这些替身类型**必须是 public**（不能写成 Kotlin 顶层 private）。
// StandardMBean 在构造时校验 mbeanInterface 是 public 接口——真 AMLL 的两个 MBean 接口
// 也是 public；写成 private 会得到包私有接口并直接抛 NotCompliantMBeanException，
// 表现是所有用例一起红，且错误信息指向 StandardMBean 而不是这里，很难查。

/** 与 AMLL `TtmlReceiverMBean` 同形的最小接口（老版本 AMLL：没有 selectLyrics）。 */
interface LegacyTtmlReceiver {
    fun getProtocolVersion(): Int
    fun isActive(): Boolean
    fun submitTtml(trackId: String, audioPath: String, ttml: String, offsetMs: Long): Boolean
    fun clearTtml(trackId: String, audioPath: String): Boolean
}

/** 新版 AMLL：多了可选扩展 selectLyrics。 */
interface SelectableTtmlReceiver : LegacyTtmlReceiver {
    fun selectLyrics(trackId: String, audioPath: String, ttml: String, offsetMs: Long): Boolean
}

/** 与 AMLL `FooterReceiverMBean` 同形的底栏接口（协议 1）。 */
interface FooterReceiverLike {
    fun getProtocolVersion(): Int
    fun isActive(): Boolean
    fun submitFooter(
        providerId: String,
        providerName: String,
        trackId: String,
        audioPath: String,
        keys: Array<out String>,
        values: Array<out String>,
    ): Boolean

    fun clearFooter(providerId: String, trackId: String, audioPath: String): Boolean
}

data class TtmlCall(
    val trackId: String,
    val audioPath: String,
    val ttml: String,
    val offsetMs: Long,
)

data class ClearCall(val trackId: String, val audioPath: String)

data class FooterCall(
    val providerId: String,
    val providerName: String,
    val trackId: String,
    val audioPath: String,
    val keys: List<String>,
    val values: List<String>,
)

data class FooterClearCall(val providerId: String, val trackId: String, val audioPath: String)

/**
 * 调用记录。worker 线程写、测试线程读，所以用 CopyOnWriteArrayList（并发安全、读零锁）。
 */
class Recorder {
    val submits = CopyOnWriteArrayList<TtmlCall>()
    val selects = CopyOnWriteArrayList<TtmlCall>()
    val clears = CopyOnWriteArrayList<ClearCall>()
    val footers = CopyOnWriteArrayList<FooterCall>()
    val footerClears = CopyOnWriteArrayList<FooterClearCall>()
}

class LegacyReceiver(private val record: Recorder) : LegacyTtmlReceiver {
    override fun getProtocolVersion() = 1
    override fun isActive() = true
    override fun submitTtml(trackId: String, audioPath: String, ttml: String, offsetMs: Long): Boolean {
        record.submits += TtmlCall(trackId, audioPath, ttml, offsetMs)
        return true
    }

    override fun clearTtml(trackId: String, audioPath: String): Boolean {
        record.clears += ClearCall(trackId, audioPath)
        return true
    }
}

class SelectReceiver(private val record: Recorder) : SelectableTtmlReceiver {
    override fun getProtocolVersion() = 1
    override fun isActive() = true
    override fun submitTtml(trackId: String, audioPath: String, ttml: String, offsetMs: Long): Boolean {
        record.submits += TtmlCall(trackId, audioPath, ttml, offsetMs)
        return true
    }

    override fun selectLyrics(trackId: String, audioPath: String, ttml: String, offsetMs: Long): Boolean {
        record.selects += TtmlCall(trackId, audioPath, ttml, offsetMs)
        return true
    }

    override fun clearTtml(trackId: String, audioPath: String): Boolean {
        record.clears += ClearCall(trackId, audioPath)
        return true
    }
}

class FooterReceiverImpl(private val record: Recorder) : FooterReceiverLike {
    override fun getProtocolVersion() = 1
    override fun isActive() = true
    override fun submitFooter(
        providerId: String,
        providerName: String,
        trackId: String,
        audioPath: String,
        keys: Array<out String>,
        values: Array<out String>,
    ): Boolean {
        record.footers += FooterCall(providerId, providerName, trackId, audioPath, keys.toList(), values.toList())
        return true
    }

    override fun clearFooter(providerId: String, trackId: String, audioPath: String): Boolean {
        record.footerClears += FooterClearCall(providerId, trackId, audioPath)
        return true
    }
}

/**
 * [AmllBridge] 的契约测试（简报 Task 2 的 6 个用例 + 切歌撤回底栏）。
 *
 * ## 命名空间纪律
 *
 * 平台 MBeanServer 是**进程级共享**的，ObjectName 又是契约里写死的常量。测试之间
 * （或上一次失败留下的残留）可能撞名，所以 [install] 先注销再注册，并捕获
 * [InstanceAlreadyExistsException] 重试；[tearDown] 必须注销 + [AmllBridge.close]，
 * 否则会污染同 JVM 的后续测试。
 *
 * ## 等待策略
 *
 * worker 是 500ms 一轮的守护线程，测试用 20ms 轮询 + 2s 上限等待，**不用**固定长
 * sleep 赌调度；只有断言「不该发生」时才等两个周期（[settle]）。
 */
class AmllBridgeTest {

    private lateinit var server: MBeanServer

    /** 宿主当前曲目身份；测试直接改它来模拟切歌。worker 线程读，所以必须 volatile。 */
    @Volatile
    private var identity: HostIdentity? = null

    /** 两行 KRC（毫秒词元），TtmlCodec 能转成合法 TTML。 */
    private val krc =
        "[1000,2000]<0,500,0>你<500,500,0>好\n" +
            "[3500,1000]<0,500,0>世<500,500,0>界"

    @BeforeTest
    fun setUp() {
        server = ManagementFactory.getPlatformMBeanServer()
        dropRegistered()
        // 单例在测试之间必须复位：close 会停 worker、清选择与去重标记
        AmllBridge.close()
        identity = null
        // 用显式 object 而不是 lambda 字面量：configure 的形参是可空类型
        // （HostIdentityProvider?），而「可空期望类型上的 SAM 转换」在各 Kotlin 版本上
        // 规则并不一致，显式对象实现在任何版本都成立，避免测试因语法糖而红。
        AmllBridge.configure(
            object : HostIdentityProvider {
                override fun current(): HostIdentity? = identity
            },
        )
    }

    @AfterTest
    fun tearDown() {
        AmllBridge.close()
        dropRegistered()
    }

    private fun dropRegistered() {
        runCatching { if (server.isRegistered(TTML_NAME)) server.unregisterMBean(TTML_NAME) }
        runCatching { if (server.isRegistered(FOOTER_NAME)) server.unregisterMBean(FOOTER_NAME) }
    }

    /** 注册假接收器；撞名（并发/残留）时先注销再注册，保证测试隔离。 */
    private fun install(name: ObjectName, bean: StandardMBean) {
        if (server.isRegistered(name)) runCatching { server.unregisterMBean(name) }
        try {
            server.registerMBean(bean, name)
        } catch (_: InstanceAlreadyExistsException) {
            runCatching { server.unregisterMBean(name) }
            server.registerMBean(bean, name)
        }
    }

    private fun installTtml(record: Recorder, selectable: Boolean) {
        val bean: StandardMBean = if (selectable) {
            StandardMBean<SelectableTtmlReceiver>(SelectReceiver(record), SelectableTtmlReceiver::class.java, false)
        } else {
            StandardMBean<LegacyTtmlReceiver>(LegacyReceiver(record), LegacyTtmlReceiver::class.java, false)
        }
        install(TTML_NAME, bean)
    }

    private fun installFooter(record: Recorder) {
        install(
            FOOTER_NAME,
            StandardMBean<FooterReceiverLike>(FooterReceiverImpl(record), FooterReceiverLike::class.java, false),
        )
    }

    /** MBeanInfo 里的操作签名串：锁定「客户端 invoke 用的签名」与「接收器暴露的签名」一致。 */
    private fun operationSignatures(name: ObjectName): Map<String, List<String>> =
        server.getMBeanInfo(name).operations.associate { op ->
            // MBeanOperationInfo.signature 是 MBeanParameterInfo[]，签名串取 .type
            op.name to op.signature.map { it.type }
        }

    /** 每 20ms 轮询，最多 2s（> 4 个 reconcile 周期）。 */
    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(POLL_MS)
        }
        assertTrue(condition(), "等待超时（${WAIT_MS}ms）：$what")
    }

    /** 等两个以上 reconcile 周期，用于「不该发生」的断言。 */
    private fun settle() = Thread.sleep(1_200L)

    /** TTML 必须能被标准 XML 解析器（namespace-aware）无错解析——AMLL 端即此读法。 */
    private fun assertWellFormedXml(ttml: String) {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        factory.newDocumentBuilder().parse(InputSource(StringReader(ttml)))
    }

    // ---------------------------------------------------------------- 用例 1

    @Test
    fun `身份匹配时提交 TTML 且 offsetMs 恒为 0`() {
        val record = Recorder()
        installTtml(record, selectable = false)
        identity = HostIdentity("kugou-HASH1", "C:\\cache\\a.flac")

        AmllBridge.offer("kugou-HASH1", krc)

        awaitTrue("submitTtml 应被调用") { record.submits.isNotEmpty() }
        val call = record.submits.first()
        assertEquals("kugou-HASH1", call.trackId)
        assertEquals("C:\\cache\\a.flac", call.audioPath, "audioPath 必须是宿主 MediaItem.path 原值")
        assertEquals(0L, call.offsetMs, "offsetMs 恒为 0（R6：不改写 XML 时间戳）")
        assertTrue(
            call.ttml.trimStart().startsWith("<?xml"),
            "TTML 必须是带 XML 声明的文档，实际：${call.ttml.take(80)}",
        )
        assertTrue(call.ttml.contains("<tt "), "TTML 根必须是 tt")
        assertWellFormedXml(call.ttml)

        // 签名串逐字锁定契约
        val signatures = operationSignatures(TTML_NAME)
        assertEquals(
            listOf("java.lang.String", "java.lang.String", "java.lang.String", "long"),
            signatures["submitTtml"],
            "submitTtml 签名串必须与契约一致",
        )
        assertEquals(
            listOf("java.lang.String", "java.lang.String"),
            signatures["clearTtml"],
            "clearTtml 签名串必须与契约一致",
        )

        // 同一 revision 不得重复提交（否则 500ms 一轮就是重试轰炸）
        settle()
        assertEquals(1, record.submits.size, "同一选择只提交一次")
    }

    // ---------------------------------------------------------------- 用例 2

    @Test
    fun `selectLyrics 存在时走 select 且参数与提交路径一致`() {
        val record = Recorder()
        installTtml(record, selectable = true)
        identity = HostIdentity("kugou-A", "/m/a.flac")

        AmllBridge.offer("kugou-A", krc)

        awaitTrue("selectLyrics 应被调用") { record.selects.isNotEmpty() }
        val call = record.selects.first()
        assertEquals("kugou-A", call.trackId)
        assertEquals("/m/a.flac", call.audioPath)
        assertEquals(0L, call.offsetMs)
        assertTrue(call.ttml.contains("<tt "), "select 与 submit 必须拿到同一份 TTML")
        assertWellFormedXml(call.ttml)

        settle()
        assertTrue(record.submits.isEmpty(), "selectLyrics 存在时不得再走 submitTtml")
    }

    @Test
    fun `selectLyrics 不存在时回退 submitTtml`() {
        val record = Recorder()
        installTtml(record, selectable = false)
        identity = HostIdentity("kugou-A", "/m/a.flac")

        AmllBridge.offer("kugou-A", krc)

        awaitTrue("回退 submitTtml") { record.submits.isNotEmpty() }
        // 前提校验：这个替身确实没有 selectLyrics，否则上面的回退断言毫无意义
        assertTrue(
            operationSignatures(TTML_NAME)["selectLyrics"] == null,
            "老版本接收器不应暴露 selectLyrics",
        )
        settle()
        assertEquals(1, record.submits.size)
        assertTrue(record.selects.isEmpty())
    }

    // ---------------------------------------------------------------- 用例 3

    @Test
    fun `身份不匹配时不提交且切歌后 clearTtml`() {
        val record = Recorder()
        installTtml(record, selectable = false)
        // 宿主当前是别的歌：绝不能用 identity 兜底 offer 的 trackId（R5 红线）
        identity = HostIdentity("kugou-B", "/m/b.flac")

        AmllBridge.offer("kugou-A", krc)
        settle()
        assertTrue(record.submits.isEmpty(), "identity 与 offer 不一致时不得提交")

        // identity 追上来（TrackWatcher 700ms 轮询有滞后，这是真机常态）
        identity = HostIdentity("kugou-A", "/m/a.flac")
        awaitTrue("身份匹配后应提交") { record.submits.isNotEmpty() }

        // 切歌：已提交的曲目必须撤回
        identity = HostIdentity("kugou-B", "/m/b.flac")
        awaitTrue("切歌后应 clearTtml") { record.clears.isNotEmpty() }
        assertEquals("kugou-A", record.clears.first().trackId)
        assertEquals("/m/a.flac", record.clears.first().audioPath)

        settle()
        assertEquals(1, record.clears.size, "撤回只做一次，不得每轮刷")
    }

    // ---------------------------------------------------------------- 用例 4

    @Test
    fun `接收器注销不抛异常且重新注册后自动重新提交`() {
        val record = Recorder()
        installTtml(record, selectable = false)
        identity = HostIdentity("kugou-A", "/m/a.flac")
        AmllBridge.offer("kugou-A", krc)
        awaitTrue("首次提交") { record.submits.isNotEmpty() }

        // AMLL 停用：注销 MBean。worker 必须静默降级，不抛异常、不再提交
        server.unregisterMBean(TTML_NAME)
        settle()
        assertEquals(1, record.submits.size, "接收器不在时不得再提交")

        // AMLL 重新启用：同名重新注册 → 对当前选择自动重新提交
        installTtml(record, selectable = false)
        awaitTrue("重新注册后应自动重新提交") { record.submits.size >= 2 }
    }

    // ---------------------------------------------------------------- 用例 5

    @Test
    fun `解析不出行的歌词不提交任何 TTML`() {
        val record = Recorder()
        installTtml(record, selectable = true)
        identity = HostIdentity("kugou-A", "/m/a.flac")

        AmllBridge.offer("kugou-A", "not xml")

        settle()
        assertTrue(record.submits.isEmpty(), "转不出 TTML 时不得提交")
        assertTrue(record.selects.isEmpty(), "转不出 TTML 时也不得走 selectLyrics")
    }

    // ---------------------------------------------------------------- 用例 6

    @Test
    fun `提交成功后同步底栏信息且切歌时撤回`() {
        val record = Recorder()
        installTtml(record, selectable = false)
        installFooter(record)
        identity = HostIdentity("kugou-HASHX", "/m/x.flac")

        AmllBridge.offer("kugou-HASHX", krc)

        awaitTrue("应提交底栏信息") { record.footers.isNotEmpty() }
        val call = record.footers.first()
        assertEquals("cn.spw.kugou.lite", call.providerId, "providerId 必须是插件 ID")
        assertEquals("Kugou Lite", call.providerName)
        assertEquals("kugou-HASHX", call.trackId)
        assertEquals("/m/x.flac", call.audioPath, "底栏 audioPath 必须与 TTML 提交同一路径")
        assertEquals(listOf("匹配来源", "歌曲 ID"), call.keys)
        assertEquals(listOf("酷狗音乐", "HASHX"), call.values, "歌曲 ID 用去掉 kugou- 前缀的酷狗 hash")

        // 底栏签名串：4 个 String + 2 个 String[]
        assertEquals(
            listOf(
                "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String",
                "[Ljava.lang.String;", "[Ljava.lang.String;",
            ),
            operationSignatures(FOOTER_NAME)["submitFooter"],
            "submitFooter 签名串必须与契约一致",
        )

        identity = HostIdentity("kugou-OTHER", "/m/o.flac")
        awaitTrue("切歌后应撤回底栏") { record.footerClears.isNotEmpty() }
        val clear = record.footerClears.first()
        assertEquals("cn.spw.kugou.lite", clear.providerId)
        assertEquals("kugou-HASHX", clear.trackId)
    }

    private companion object {
        const val WAIT_MS = 2_000L
        const val POLL_MS = 20L

        /** 契约 ObjectName（逐字，来自 docs/TTML互通.md 与 docs/底部信息栏接口.md）。 */
        val TTML_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=TtmlReceiver,version=1")
        val FOOTER_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=FooterReceiver,version=1")
    }
}
