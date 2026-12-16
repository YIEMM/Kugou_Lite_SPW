package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
 * ## 本类锁定的三条（修法落在 LyricsRegistry.feedBridge 的代际与 AmllBridge 的门禁里）
 *
 * 1. **旧曲的选择不许被投出去**：桥的 selection 是单槽，旧曲的 offer 可能还占着它；
 *    这时宿主身份已经切到新曲，R5 门禁必须拦下旧曲（身份不等于选择 → 这一轮什么都不做）。
 * 2. **新曲必须被投喂**：新曲的 offer 覆盖单槽之后，worker 必须把它提交出去。
 * 3. **毒标记按 (曲目, 版本) 隔离**：上一曲被接收器拒过（提交早于 AMLL 的 Snapshot 轮询），
 *    不得影响下一曲的投喂；换成新曲之后也不许再回头尝试旧曲。
 *
 * ## 2026-12-13 重写两条用例（断言没有翻转，改的是前提）
 *
 * 原写法靠线程调度的巧合成立，负载下必抖：
 * - 用例一注释写「延迟路径」，实际没有登记元信息，[LyricsRegistry.publishExternal] 暂缓推送，
 *   A 的 offer **立即**落槽；而那一刻身份就是 A —— worker 完全可能在测试线程切到 B 之前
 *   把 A 投出去。「A 绝不能被投喂」于是变成概率事件。
 * - 用例二要的是「A 被拒过」，但接收器来者不拒，A 到底有没有被拒取决于 worker 轮次落在哪一行之间。
 * 现在改为确定的步骤：身份从不等于「占着单槽的旧曲」，需要被拒的场景用会拒收的接收器，
 * 关键的那一轮用 [AmllBridge.reconcileOnceForTest] 同步跑。等待上限没有放宽。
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

    /** 只拒收 [rejectId] 的接收器；其余与 [LegacyReceiver] 一样照单全收。 */
    class RejectingReceiver(
        private val record: Recorder,
        private val rejectId: String,
    ) : LegacyTtmlReceiver {
        override fun getProtocolVersion() = 1
        override fun isActive() = true

        override fun submitTtml(trackId: String, audioPath: String, ttml: String, offsetMs: Long): Boolean {
            record.submits += TtmlCall(trackId, audioPath, ttml, offsetMs)
            return trackId != rejectId
        }

        override fun clearTtml(trackId: String, audioPath: String): Boolean {
            record.clears += ClearCall(trackId, audioPath)
            return true
        }
    }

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

    private fun installTtml(record: Recorder, rejecting: String? = null) {
        if (server.isRegistered(TTML_NAME)) runCatching { server.unregisterMBean(TTML_NAME) }
        val receiver: LegacyTtmlReceiver =
            if (rejecting == null) LegacyReceiver(record) else RejectingReceiver(record, rejecting)
        server.registerMBean(
            StandardMBean<LegacyTtmlReceiver>(receiver, LegacyTtmlReceiver::class.java, false),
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
     * 快速连切场景：曲 A 的 offer 占着桥的单槽 selection 时宿主已经切到曲 B。
     * 旧曲 A 绝不能被投出去（R5），新曲 B 的 offer 覆盖单槽后必须完成投喂。
     */
    @Test
    fun `快速连切后新曲仍能完成投喂`() {
        val record = Recorder()
        installTtml(record)

        val a = "kugou-STALE-A"
        val b = "kugou-STALE-B"

        // 1. 在播 A，歌词到 → A 的 offer 立即落槽。这一刻 AMLL 侧的身份还没跟上（identity 为空）。
        LyricsRegistry.markCurrent(a)
        LyricsRegistry.put(a, krc)
        assertEquals(a, AmllBridge.currentSelectionForTest()?.first, "前提：A 的选择占着单槽")

        // 2. 身份先一步切到 B（真机 04.770 切歌、身份 700ms 轮询追上）：这一轮不许投 A。
        //    同步跑一轮，结果不取决于 worker 的轮次落在哪里。
        identity = HostIdentity(b, "/m/b.flac")
        AmllBridge.reconcileOnceForTest()
        assertTrue(
            record.submits.isEmpty(),
            "身份已经不是 A：不得投 A，实际：${record.submits.map { it.trackId }}",
        )

        // 3. 切到 B：B 的歌词已在表（预取先行），markCurrent 补投覆盖单槽 → B 必须被投喂
        LyricsRegistry.put(b, krc)
        LyricsRegistry.markCurrent(b)
        awaitFed(b, record, "快速连切后新曲 B 必须完成投喂（旧曲的 offer 滞留单槽时新曲被挡）")
        assertTrue(
            record.submits.none { it.targetsTrack(a) },
            "旧曲 A 绝不能被投喂，实际：${record.submits.map { it.trackId }}",
        )
    }

    /** 等 B 被投喂（[record] 里每次尝试都有记录，被拒的也算）。 */
    private fun awaitFed(b: String, record: Recorder, what: String) {
        awaitTrue(what) {
            // 每次轮询先同步跑一轮：投喂的进度不取决于 worker 的 500ms 节拍（负载下它会被饿死）
            AmllBridge.reconcileOnceForTest()
            record.submits.any { it.targetsTrack(b) }
        }
    }

    /**
     * 上一曲的 selectLyrics 被拒（提交早于 AMLL 的 Snapshot 轮询，真机 04.458）后立即切歌：
     * 毒标记不得影响下一曲的投喂；换成新曲之后不许再回头尝试旧曲。
     */
    @Test
    fun `上曲被拒后新曲投喂不被毒标记影响`() {
        val record = Recorder()
        val a = "kugou-POISON-A"
        val b = "kugou-POISON-B"
        installTtml(record, rejecting = a)

        // 1. A 在播、身份也是 A，但 AMLL 侧还没认出这首 → 拒收。同步跑一轮：真实 path 与空 path
        //    各被拒一次，毒标记 (A, 版本) 写下。
        LyricsRegistry.markCurrent(a)
        identity = HostIdentity(a, "/m/a.flac")
        LyricsRegistry.put(a, krc)
        AmllBridge.reconcileOnceForTest()
        assertTrue(record.submits.any { it.targetsTrack(a) }, "前提：A 的提交确实被拒过（毒标记已写下）")

        // 2. 立即切到 B：B 的 offer 落槽（换了曲目 = 新的拒绝预算）
        identity = HostIdentity(b, "/m/b.flac")
        LyricsRegistry.markCurrent(b)
        LyricsRegistry.put(b, krc)

        // 3. B 必须被投喂：毒标记按 (曲目, 版本) 隔离，不许拦住下一首
        awaitFed(b, record, "B 必须完成投喂")

        // 4. 换成 B 之后不再回头尝试 A（选择已经是 B）；A 在切走之前的尝试次数有上限，不重试轰炸
        val attemptsA = record.submits.count { it.targetsTrack(a) }
        repeat(3) { AmllBridge.reconcileOnceForTest() }
        assertEquals(attemptsA, record.submits.count { it.targetsTrack(a) }, "换成 B 之后不许再尝试 A")
        // 每轮最多 2 次（真实 path + 空 path），预算之外再留一轮：worker 的轮次可能与上面同步跑的那一轮叠在一起
        assertTrue(
            attemptsA <= 2 * (AmllBridge.MAX_REJECT_RETRIES + 2),
            "A 的尝试次数超出预算：$attemptsA",
        )
    }

    private companion object {
        const val WAIT_MS = 2_000L
        const val POLL_MS = 20L

        /** 契约 ObjectName（逐字，来自 docs/TTML互通.md 与 docs/底部信息栏接口.md）。 */
        val TTML_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=TtmlReceiver,version=1")
        val FOOTER_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=FooterReceiver,version=1")
    }
}
