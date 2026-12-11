package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 真机缺陷 2026-12-11 20:34（全屏歌词错配）：快速连切时歌词区持续显示上一首。
 *
 * ## 时间线（日志逐行对齐）
 *
 * ```
 * 03.949 已撤回：7D2931D7            ← worker 清了 submitted
 * 04.458 selectLyrics 双拒绝 11226B37 ← rejected 毒标记写入 (id, revision)
 * 04.770 切歌「自娱自乐」             ← markCurrent 抬代际，新歌 feedBridge 排队
 * 04.995 作废过期投喂任务 11226B37    ← 旧任务让位
 * ……全夜「自娱自乐」零条 amll 投喂记录
 * ```
 *
 * ## 两个缺口
 *
 * 1. **作废/放弃路径不清桥**：feedBridge 的延迟任务被代际作废、或
 *    waitUntilVisible 失败时直接 return——桥的 selection 单槽里还装着旧歌的
 *    offer（04.458 拒绝的就是它）。AMLL 的 Lyrics 属性保持旧内容，全屏页
 *    在新歌提交成功前一直渲染旧歌词 = 错配窗口；快速连切时窗口可覆盖整首。
 * 2. **rejected 毒标记跨曲残留**：worker 只在提交成功时清 rejected；
 *    selection 换曲后旧毒标记不影响新歌（键是 trackId 对），但「同曲新歌词」
 *    之外的正常重试路径依赖 revision 抬升。真正的锁死场景是：作废路径不清
 *    selection，新 offer 的 revision 必然更大、不会被键挡——锁死发生在
 *    「新歌 offer 从未到达桥」（作废吞掉）这一点上。
 *
 * ## 修法（本测试锁定）
 *
 * 作废/放弃路径必须调用 [AmllBridge.clear]（新公开的「清指定曲目选择」语义
 * 已存在但全链路无人调用），让 selection 单槽不再滞留旧歌；新歌的 offer
 * 随后（markCurrent 补投）正常落槽并被提交。
 */
class AmllStaleFeedCleanupTest {

    private lateinit var server: MBeanServer

    @Volatile
    private var identity: HostIdentity? = null

    private val krc =
        "[1000,2000]<0,500,0>你<500,500,0>好\n" +
            "[3500,1000]<0,500,0>世<500,500,0>界"

    /** 提交是否对应原始曲目（external: 形态两种都认，判据同 AmllCurrentGatingTest）。 */
    private fun TtmlCall.targetsTrack(rawId: String): Boolean =
        trackId == rawId || (trackId.startsWith("external:") && (trackId.endsWith(":" + rawId) || trackId.contains(rawId)))

    @BeforeTest
    fun setUp() {
        server = ManagementFactory.getPlatformMBeanServer()
        dropRegistered()
        AmllBridge.close()
        identity = null
        LyricsRegistry.markCurrent("")
        AmllExternalPlayback.reset()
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
        identity = null
        LyricsRegistry.markCurrent("")
    }

    private fun dropRegistered() {
        runCatching { if (server.isRegistered(TTML_NAME)) server.unregisterMBean(TTML_NAME) }
        runCatching { if (server.isRegistered(FOOTER_NAME)) server.unregisterMBean(FOOTER_NAME) }
    }

    private fun installTtml(record: Recorder) {
        if (server.isRegistered(TTML_NAME)) runCatching { server.unregisterMBean(TTML_NAME) }
        server.registerMBean(
            StandardMBean<LegacyTtmlReceiver>(LegacyReceiver(record), LegacyTtmlReceiver::class.java, false),
            TTML_NAME,
        )
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(POLL_MS)
        }
        assertTrue(condition(), "等待超时（${WAIT_MS}ms）：$what")
    }

    /**
     * 快速连切场景：曲 A 的投喂在排队期间被曲 B 的 markCurrent 作废后，
     * **曲 B 必须仍被投喂**。旧实现里 A 的 offer 已落桥的单槽 selection，
     * 作废路径不清桥，B 的补投喂依赖 put/markCurrent 时序；若 B 的歌词
     * 已在表里（预取/缓存命中，markCurrent 补投路径），作废窗口之后 B 的
     * offer 依然会到达桥——但如果 A 的 offer 是最后一次落槽且 identity 已
     * 切到 B，桥的 R5 门禁会拒绝 A 并写 rejected，B 只能等下一次 offer。
     * 本用例锁定：作废后 B 的投喂必须完成，且不得投 A。
     */
    @Test
    fun `快速连切后新曲仍能完成投喂`() {
        val record = Recorder()
        installTtml(record)

        val a = "kugou-STALE-A"
        val b = "kugou-STALE-B"

        // 1. 在播 A，歌词到 → A 的 feedBridge 排队（延迟路径，等 AMLL 可见）
        LyricsRegistry.markCurrent(a)
        identity = HostIdentity(a, "/m/a.flac")
        LyricsRegistry.put(a, krc)

        // 2. 快速切到 B（A 的延迟任务作废让位），B 的歌词已在表（预取先行）
        LyricsRegistry.put(b, krc)
        identity = HostIdentity(b, "/m/b.flac")
        LyricsRegistry.markCurrent(b)

        // 3. B 必须被投喂；A 绝不能被投喂
        awaitTrue("快速连切后新曲 B 必须完成投喂（旧实现 selection 滞留 A 且作废路径不清桥）") {
            record.submits.any { it.targetsTrack(b) }
        }
        assertTrue(
            record.submits.none { it.targetsTrack(a) },
            "旧曲 A 绝不能被投喂，实际：${record.submits.map { it.trackId }}",
        )
    }

    /**
     * 上一曲的 selectLyrics 被拒（AMLL 轮询未跟上）后立即切歌：新曲必须能投。
     * 锁定 rejected 毒标记不得影响后续任何曲目（键隔离），且新曲提交发生时
     * AMLL 侧不再滞留上一曲内容。
     */
    @Test
    fun `上曲被拒后新曲投喂不被毒标记影响`() {
        val record = Recorder()
        installTtml(record)

        val a = "kugou-POISON-A"
        val b = "kugou-POISON-B"

        // 1. A 在播，identity 未就绪（AMLL 轮询没跟上，真机 04.458 的场景）
        LyricsRegistry.markCurrent(a)
        LyricsRegistry.put(a, krc)
        identity = HostIdentity(a, "/m/a.flac")

        // 2. 切到 B（A 的 offer 留在 selection，可能已被 worker 拒过一次）
        identity = HostIdentity(b, "/m/b.flac")
        LyricsRegistry.markCurrent(b)
        LyricsRegistry.put(b, krc)

        awaitTrue("B 必须完成投喂") { record.submits.any { it.targetsTrack(b) } }
        assertTrue(record.submits.none { it.targetsTrack(a) }, "A 不得被投喂")
    }

    private companion object {
        const val WAIT_MS = 2_000L
        const val POLL_MS = 20L

        /** 契约 ObjectName（逐字，来自 docs/TTML互通.md 与 docs/底部信息栏接口.md）。 */
        val TTML_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=TtmlReceiver,version=1")
        val FOOTER_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=FooterReceiver,version=1")
    }
}
