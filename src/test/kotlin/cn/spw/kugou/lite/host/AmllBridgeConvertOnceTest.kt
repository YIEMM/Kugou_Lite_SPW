package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 同一份歌词只转一次 TTML（2026-12-13，线上日志实证）。
 *
 * ## 缺陷本体
 *
 * 桥的 worker 是 500ms 一轮的循环。提交成功时会记下 `submitted`，之后不再重转；
 * 但**转不出**的那一轮什么都不记，于是每一轮都重新解析一遍原文、再记一条日志 ——
 * 整首歌下来就是 355 行（线上 `歌词转不出 TTML，跳过提交`：一首 3 分钟 355 行，
 * 另一首 287 行，间隔稳定 514ms）。
 *
 * ## 修法（本类锁定）
 *
 * 转换结果跟着「选择版本」走：同一首、同一份原文只转一次（转得出转不出都一样），
 * 换了版本（同一首拿到新歌词）才重转。
 */
class AmllBridgeConvertOnceTest {

    private lateinit var server: MBeanServer

    /** 宿主当前曲目身份；worker 线程读，所以 volatile。 */
    @Volatile
    private var identity: HostIdentity? = null

    @BeforeTest
    fun setUp() {
        server = ManagementFactory.getPlatformMBeanServer()
        dropRegistered()
        AmllBridge.close()
        AmllExternalPlayback.reset()
        LyricsRegistry.markCurrent("")
        identity = null
        AmllBridge.convertForTest = null
        AmllBridge.configure(
            object : HostIdentityProvider {
                override fun current(): HostIdentity? = identity
            },
        )
    }

    @AfterTest
    fun tearDown() {
        AmllBridge.convertForTest = null
        AmllBridge.close()
        dropRegistered()
        identity = null
        LyricsRegistry.markCurrent("")
    }

    private fun dropRegistered() {
        runCatching { if (server.isRegistered(TTML_NAME)) server.unregisterMBean(TTML_NAME) }
        runCatching { if (server.isRegistered(FOOTER_NAME)) server.unregisterMBean(FOOTER_NAME) }
    }

    /** 装一个总是一口应承的 TTML 接收器（没有接收器时对账在可用性检测就返回，走不到转换）。 */
    private fun installTtml() {
        server.registerMBean(
            StandardMBean<LegacyTtmlReceiver>(LegacyReceiver(Recorder()), LegacyTtmlReceiver::class.java, false),
            TTML_NAME,
        )
    }

    /**
     * 装一个只会转换 [raws] 这几份原文的计数转换器，其余原文原样返回空、不计数。
     *
     * 为什么要把原文过一遍：上一个用例的 worker 轮次可能还没收尾（close 不等在途的那一轮），
     * 它手里的选择属于上一个用例 —— 不能让它替本用例计数。
     */
    private fun counting(result: String?, vararg raws: String): AtomicInteger {
        val calls = AtomicInteger()
        val mine = raws.toSet()
        AmllBridge.convertForTest = { raw ->
            if (raw in mine) calls.incrementAndGet()
            result
        }
        return calls
    }

    /** 在测试线程上多跑几轮对账（worker 自己的轮次同时也在跑，两条路都必须走同一个缓存）。 */
    private fun rounds(times: Int = 4) {
        repeat(times) {
            AmllBridge.reconcileOnceForTest()
            Thread.sleep(30)
        }
    }

    @Test
    fun `转不出的那一份只转一次，不再每轮重试`() {
        installTtml()
        val raw = "纯音乐"
        val calls = counting(null, raw)
        identity = HostIdentity("kugou-CONVERT1", "/m/x.flac")

        AmllBridge.offer("kugou-CONVERT1", raw)
        rounds()
        assertEquals(1, calls.get(), "同一份原文不该每轮都重转")
    }

    @Test
    fun `转得出的那一份也只转一次`() {
        installTtml()
        val raw = "[00:01.00]hello"
        val calls = counting("<tt/>", raw)
        identity = HostIdentity("kugou-CONVERT2", "/m/y.flac")

        AmllBridge.offer("kugou-CONVERT2", raw)
        rounds()
        assertEquals(1, calls.get())
    }

    @Test
    fun `同一首拿到新歌词（版本变了）才重转`() {
        installTtml()
        val first = "第一版"
        val second = "第二版"
        val calls = counting(null, first, second)
        val track = "kugou-CONVERT3"
        identity = HostIdentity(track, "/m/z.flac")

        AmllBridge.offer(track, first)
        rounds()
        assertEquals(1, calls.get())

        AmllBridge.offer(track, second)
        rounds()
        assertEquals(2, calls.get(), "新歌词来了必须重转一次")
    }

    @Test
    fun `原文一字没变的重复登记不重转`() {
        installTtml()
        val raw = "同一份"
        val calls = counting(null, raw)
        val track = "kugou-CONVERT4"
        identity = HostIdentity(track, "/m/w.flac")

        AmllBridge.offer(track, raw)
        rounds()
        AmllBridge.offer(track, raw)
        rounds()
        assertEquals(1, calls.get())
    }

    private companion object {
        val TTML_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=TtmlReceiver,version=1")
        val FOOTER_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=FooterReceiver,version=1")
    }
}
