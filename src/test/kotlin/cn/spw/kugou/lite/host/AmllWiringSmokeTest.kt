package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.InstanceAlreadyExistsException
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Task 3 接线冒烟：**LyricsRegistry.put → AmllBridge.offer → AMLL 接收器**。
 *
 * ## 这个测试锁什么
 *
 * 1. put 登记歌词后，桥确实收到了 offer（接线没漏、没接错参数）；
 * 2. 桥拿到的必须是**原始 KRC**，不是注册表里存下来的增强 LRC
 *    —— [LyricsRegistry.put] 里 `AmllBridge.offer(trackId, raw)` 的那个 raw。
 *    验证方式见 [原始KRC透传给桥保持毫秒逐字]；
 * 3. put 自己的宿主直投链路不受影响（fail-safe，R5/R6 的前提）；
 * 4. 接收器不在时 put 不抛异常（fail-safe）。
 *
 * ## 假接收器复用
 *
 * 直接用 [AmllBridgeTest] 里那套替身（[Recorder] / [LegacyReceiver] /
 * [LegacyTtmlReceiver] / [FooterReceiverImpl]）——同包顶层公开类，与真 AMLL
 * 同构（自定义接口 + StandardMBean + 平台 MBeanServer）。**不为测试改生产代码**。
 *
 * ## 为什么不写长 sleep
 *
 * worker 是 500ms 一轮的守护线程；这里同 [AmllBridgeTest] 用 20ms 轮询 + 2s 上限，
 * 只对「不该发生」的断言才等两个周期（[settle]）。不用固定长 sleep 赌调度。
 */
class AmllWiringSmokeTest {

    private lateinit var server: MBeanServer

    /** 宿主当前曲目身份。worker 线程读，所以必须 volatile。 */
    @Volatile
    private var identity: HostIdentity? = null

    /** 两行 KRC（毫秒词元），TtmlCodec 可转成合法 TTML。 */
    private val krc =
        "[1000,2000]<0,500,0>你<500,500,0>好\n" +
            "[3500,1000]<0,500,0>世<500,500,0>界"

    @BeforeTest
    fun setUp() {
        server = ManagementFactory.getPlatformMBeanServer()
        dropRegistered()
        AmllBridge.close()
        // AmllExternalPlayback 是进程级单例：别的测试类若推送过曲目，
        // 这里若不重置，提交身份会被换成 external:* 而断言全错。
        AmllExternalPlayback.reset()
        identity = null
        // 显式 object 而非 lambda：configure 形参是可空类型（HostIdentityProvider?），
        // 可空期望类型上的 SAM 转换跨 Kotlin 版本规则不一致（同 AmllBridgeTest 备注）。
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
        AmllExternalPlayback.reset()
        identity = null
    }

    private fun dropRegistered() {
        runCatching { if (server.isRegistered(TTML_NAME)) server.unregisterMBean(TTML_NAME) }
        runCatching { if (server.isRegistered(FOOTER_NAME)) server.unregisterMBean(FOOTER_NAME) }
    }

    private fun install(name: ObjectName, bean: StandardMBean) {
        if (server.isRegistered(name)) runCatching { server.unregisterMBean(name) }
        try {
            server.registerMBean(bean, name)
        } catch (_: InstanceAlreadyExistsException) {
            runCatching { server.unregisterMBean(name) }
            server.registerMBean(bean, name)
        }
    }

    private fun installTtml(record: Recorder) {
        install(
            TTML_NAME,
            StandardMBean<LegacyTtmlReceiver>(LegacyReceiver(record), LegacyTtmlReceiver::class.java, false),
        )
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

    // ---------------------------------------------------------------- 用例 1

    /**
     * 接线主路径：put 之后 AMLL 收到 TTML，且 trackId / audioPath / offsetMs 正确。
     */
    @Test
    fun `put 后 AMLL 收到 TTML`() {
        val record = Recorder()
        installTtml(record)
        identity = HostIdentity("kugou-SMOKE1", "C:\\cache\\smoke.flac")
        // 门禁前提：put 只对「当前曲目」投喂（预取污染修复，见 AmllCurrentGatingTest）。
        // 这里显式把它标成当前曲目，本用例要验的是接线本身，不是门禁。
        // G6 起 publishExternal 对 meta 缺失的曲目暂缓推送（不再推全空 Snapshot），
        // 所以补登元信息后 markCurrent 才会建立外部身份 → 提交身份才是 external: 前缀。
        LyricsRegistry.putMeta(
            trackId = "kugou-SMOKE1", title = "冒烟曲", artist = "测试",
            album = "冒烟专辑", durationMs = 60_000, coverUrl = null)
        LyricsRegistry.markCurrent("kugou-SMOKE1")

        LyricsRegistry.put("kugou-SMOKE1", krc)

        awaitTrue("LyricsRegistry.put 必须触发 AmllBridge.offer → submitTtml") {
            record.submits.isNotEmpty()
        }
        val call = record.submits.first()
        // 本用例走到这里时，LyricsRegistry 已经把该曲目推成了 AMLL 外部播放源，
        // 所以提交身份必须是 external 形态 + 空 path（见 TrackIdentity.matches 的首条规则）。
        assertTrue(
            call.trackId.startsWith("external:"),
            "已有外部播放源时提交身份必须是 external: 前缀，实际=${call.trackId}",
        )
        assertEquals(
            "",
            call.audioPath,
            "external 模式下 path 必须为空：TrackIdentity.matches 要求两端 path 都空才比 id",
        )
        assertEquals(0L, call.offsetMs, "offsetMs 恒为 0（R6：不改写 TTML 时间戳）")
        assertTrue(call.ttml.trimStart().startsWith("<?xml"), "TTML 必须带 XML 声明")
        assertTrue(call.ttml.contains("<tt "), "TTML 根必须是 tt")
    }

    // ---------------------------------------------------------------- 用例 2

    /**
     * **本任务的核心里程碑**：桥拿到的是原始 KRC（毫秒词元），不是注册表里的增强 LRC。
     *
     * ## 怎么区分（不依赖时序，纯内容断言）
     *
     * - 原始 KRC 走 [TtmlCodec] 的 fromKrc 分支 → 每个字一个**带 begin/end 的 span**
     *   （`<span begin="00:00:01.000" end="00:00:01.500">你</span>`）。
     * - 增强 LRC 走 fromLrc 分支（它没有 `<ms,ms,0>` 词元，isKrc=false）→
     *   逐字标记被剥掉，整行**只有一个无时间的 span**（`<span>你好</span>`）。
     *
     * 所以「带 begin 的 span ≥ 2」只在 raw 路径成立。断言的是内容而不是耗时，
     * 不存在调度抖动带来的 flaky。
     */
    @Test
    fun `原始KRC透传给桥保持毫秒逐字`() {
        val record = Recorder()
        installTtml(record)
        identity = HostIdentity("kugou-SMOKE2", "/m/smoke.flac")
        // 同上：显式声明当前曲目，绕开门禁，专注验证 raw KRC 透传。
        LyricsRegistry.markCurrent("kugou-SMOKE2")

        LyricsRegistry.put("kugou-SMOKE2", krc)
        awaitTrue("应提交 TTML") { record.submits.isNotEmpty() }

        val ttml = record.submits.first().ttml
        val timedSpans = Regex("""<span begin="\d{2}:\d{2}:\d{2}\.\d{3}""").findAll(ttml).count()
        assertTrue(
            timedSpans >= 2,
            "每个字必须各有一个带毫秒时间轴的 span（raw KRC 路径）；" +
                "若为 0 说明桥拿到的是增强 LRC（厘秒、无词元），实际 TTML=$ttml",
        )
        // 行首 1000ms、第二字 1500ms —— KRC 毫秒词元直出的证据
        assertTrue(ttml.contains("00:00:01.000"), "行起点 1000ms 应渲染为 00:00:01.000")
        assertTrue(ttml.contains("00:00:01.500"), "第二字 1000+500ms 应渲染为 00:00:01.500")
    }

    // ---------------------------------------------------------------- 用例 3

    /**
     * fail-safe：put 的宿主直投链路不受桥影响 —— 歌词必须照常进注册表。
     *
     * 断言「put 之后 get 立刻拿得到」而不是等桥：注册表写入发生在 offer 之前，
     * 这条顺序正是 [LyricsRegistry.put] 里注释说明的设计（R5/R6 的前提）。
     */
    @Test
    fun `put 的宿主直投链路不受桥影响`() {
        val record = Recorder()
        installTtml(record)
        identity = HostIdentity("kugou-SMOKE3", "/m/smoke.flac")

        LyricsRegistry.put("kugou-SMOKE3", krc)

        val stored = assertNotNull(
            LyricsRegistry.get("kugou-SMOKE3"),
            "宿主直投链路必须照常拿到歌词（与桥无关）",
        )
        assertTrue(stored.isNotBlank())
        // 注册表里存的是**增强 LRC**（厘秒），与桥拿到的 raw KRC（毫秒词元）不是同一份：
        // 这条断言把「put 存 text、桥收 raw」的分工钉死，防止后人把两者合并。
        assertTrue(
            stored.contains("[00:01.00]"),
            "注册表应存增强 LRC（1000ms → [00:01.00]），实际：$stored",
        )
        // raw 的毫秒词元形式不会出现在增强 LRC 里
        assertFalse(
            stored.contains("<0,500,0>"),
            "注册表里不得出现原始 KRC 词元（那是桥的输入，不是宿主直投的格式）",
        )
    }

    // ---------------------------------------------------------------- 用例 4

    /**
     * fail-safe：AMLL 不在（接收器没注册）时 put 不得抛异常。
     *
     * 这一行跑在宿主切歌回调线程上，任何异常都会打断歌词直投 —— 所以必须吞掉。
     */
    @Test
    fun `接收器不在时 put 不抛异常`() {
        // 故意不 install：MBeanServer 上没有 TTML 接收器
        identity = HostIdentity("kugou-SMOKE4", "/m/smoke.flac")

        LyricsRegistry.put("kugou-SMOKE4", krc)

        assertNull(LyricsRegistry.get("kugou-NOBODY"), "前提：未登记的 id 仍返回 null")
        assertNotNull(LyricsRegistry.get("kugou-SMOKE4"), "put 本身必须成功落表")
        settle() // 让 worker 跑两轮，确认它也没抛到测试线程
    }

    private companion object {
        const val WAIT_MS = 2_000L
        const val POLL_MS = 20L

        /** 契约 ObjectName（逐字，来自 docs/TTML互通.md 与 docs/底部信息栏接口.md）。 */
        val TTML_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=TtmlReceiver,version=1")
        val FOOTER_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=FooterReceiver,version=1")
    }
}
