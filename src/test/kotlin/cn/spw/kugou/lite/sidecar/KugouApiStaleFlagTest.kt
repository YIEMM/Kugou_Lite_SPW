package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.NTestSupport.FakeSidecar
import cn.spw.kugou.lite.sidecar.NTestSupport.LOGIN_EXPIRED
import cn.spw.kugou.lite.sidecar.NTestSupport.OK
import cn.spw.kugou.lite.sidecar.NTestSupport.RISK_CONTROL
import cn.spw.kugou.lite.sidecar.NTestSupport.Rep
import cn.spw.kugou.lite.sidecar.NTestSupport.SONG_URL_OK
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/**
 * `lastNeedsLogin` / `lastRiskControl` 的陈旧标记（2026-12-19，交接文档 §14 N）。
 *
 * ## 缺陷
 *
 * 两个标记是进程级全局态。`get()` / `post()` 入口先清零（2026-12-17），所以**单线程顺序调用**不会再被
 * 上一轮的标记误跳（`StaleAuthFlagTest` 锁的就是那条）。剩下的是跨线程：`streamUrl` 靠「读全局标记」
 * 决定要不要打收藏页解锁轮，而 ApiExec 有 3 个线程、TrackWatcher / 预载也在调 KugouApi。
 * 另一线程的任何一次 `get()` / `post()` 恰好落在本轮「第一轮返回」与「读标记」之间时：
 *
 * - 另一线程刚把标记清零：本轮第一轮明明判了登录失效 / 风控，却照样再打收藏页轮
 *   （2026-12-13 明令省下的那一刀，风控期间多挨一次）；
 * - 另一线程刚失败：本轮第一轮与登录态无关（没地址），却被它的标记拦下，跳过收藏页解锁。
 *
 * 两个方向同一个根因：拿「最近一次任意调用」的全局态当「本次调用」的结论。
 *
 * ## 怎么把窗口钉住
 *
 * 缺陷窗口只有几条指令，靠线程调度撞不出来。标记写好之后、被读之前，本轮线程必写一条日志
 * （「取流无地址」或「登录态已失效」/「触发酷狗风控」）。这里借日志出口的测试钩子
 * （`Diag.redactForTest`）在那条日志上把本轮线程拦住，换一个**真线程**把「另一次调用」
 * 整个跑完再放行 —— 交错顺序是确定的，不靠 sleep。
 */
class KugouApiStaleFlagTest {

    private companion object {
        /** HTTP 200 但没有地址：与登录态无关的失败（会员 / 版权）。 */
        const val NO_URL = """{"status":1,"url":null,"fail_process":["buy"]}"""

        /** `/login/token` 的业务失败：刷新没成功，本轮如实记成登录失效。 */
        const val REFRESH_FAILS = """{"status":0}"""

        /** 刷新成功，但服务端下发的还是同一个 token。 */
        const val SAME_TOKEN = """{"status":1,"data":{"token":"TK-OLD","userid":"UID-1"}}"""
    }

    @BeforeEach
    fun setUp(@TempDir dir: File) {
        NTestSupport.login(dir)
        KugouApi.resetRefreshStateForTest()
        Settings.resetForTest() // 音质链回到 AUTO（320 → 128）
    }

    @AfterEach
    fun tearDown() {
        Diag.redactForTest = null
        Settings.resetForTest()
        KugouApi.resetRefreshStateForTest()
        NTestSupport.cleanup()
    }

    /**
     * 本轮线程第 [occurrence] 次写出含 [logFragment] 的日志时，先在另一个线程上把 [other] 整个跑完再放行。
     * 钩子顶替了日志出口的脱敏，所以照常脱一遍再返回。
     */
    private fun interleaveOn(logFragment: String, occurrence: Int = 1, other: () -> Unit) {
        val seen = java.util.concurrent.atomic.AtomicInteger(0)
        val fired = AtomicBoolean(false)
        Diag.redactForTest = { msg ->
            if (msg.contains(logFragment) && seen.incrementAndGet() == occurrence && fired.compareAndSet(false, true)) {
                val otherThread = Executors.newSingleThreadExecutor()
                try {
                    otherThread.submit<Any?> { other() }.get(10, TimeUnit.SECONDS)
                } finally {
                    otherThread.shutdownNow()
                }
            }
            Diag.redact(msg)
        }
    }

    /** 假边车：常规轮没地址、收藏页解锁轮有地址；另一线程的请求按路径回登录失效 / 风控 / 成功。 */
    private fun sidecar(otherExpired: String = "/other-expired", otherRisk: String = "/other-verify"): FakeSidecar =
        FakeSidecar({ req ->
            when (req.path) {
                "/song/url" -> if (req.param("ppage_id") == null) Rep(200, NO_URL) else Rep(200, SONG_URL_OK)
                otherExpired -> Rep(502, LOGIN_EXPIRED)
                otherRisk -> Rep(200, RISK_CONTROL)
                "/other" -> Rep(200, OK)
                "/login/token" -> Rep(502, REFRESH_FAILS)
                else -> null
            }
        })

    private fun FakeSidecar.unlockRounds(): List<NTestSupport.Req> = to("/song/url").filter { it.param("ppage_id") != null }

    // ============================================================ 旧标记拦下本轮（跳过收藏页解锁）

    @Test
    fun `另一线程在本轮两轮之间登录失效 不跳过本轮按歌曲取流的收藏页解锁`() {
        sidecar().install().use { fake ->
            val flagAfterOther = AtomicBoolean(false)
            interleaveOn("取流无地址") {
                assertNull(KugouApi.getRaw("/other-expired"))
                flagAfterOther.set(KugouApi.lastNeedsLogin)
            }

            val info = KugouApi.streamUrl(NTestSupport.song(), quality = "128")

            assertTrue(flagAfterOther.get(), "前提：另一线程插进来时确实把全局登录失效标记置了真")
            assertNotNull(info, "本轮第一轮是没地址，不是登录失效：另一线程的标记不该让本轮跳过收藏页解锁")
            assertEquals(1, fake.unlockRounds().size, "收藏页解锁轮要打，且只打一次")
        }
    }

    @Test
    fun `另一线程在本轮两轮之间登录失效 不跳过本轮按 hash 取流的收藏页解锁`() {
        sidecar().install().use { fake ->
            val flagAfterOther = AtomicBoolean(false)
            interleaveOn("取流无地址") {
                assertNull(KugouApi.getRaw("/other-expired"))
                flagAfterOther.set(KugouApi.lastNeedsLogin)
            }

            val info = KugouApi.streamUrl("H1", quality = "128")

            assertTrue(flagAfterOther.get())
            assertNotNull(info, "按 hash 取流同样不该被另一线程的标记拦下")
            assertEquals(1, fake.unlockRounds().size)
        }
    }

    @Test
    fun `另一线程在本轮两轮之间撞上风控 不跳过本轮的收藏页解锁`() {
        sidecar().install().use { fake ->
            val flagAfterOther = AtomicBoolean(false)
            interleaveOn("取流无地址") {
                assertNull(KugouApi.getRaw("/other-verify"))
                flagAfterOther.set(KugouApi.lastRiskControl)
            }

            val info = KugouApi.streamUrl(NTestSupport.song(), quality = "128")

            assertTrue(flagAfterOther.get(), "前提：另一线程插进来时确实把全局风控标记置了真")
            assertNotNull(info, "本轮第一轮是没地址，不是风控：另一线程的风控不该让本轮跳过收藏页解锁")
            assertEquals(1, fake.unlockRounds().size)
        }
    }

    @Test
    fun `音质链上收藏页解锁轮之后另一线程登录失效 不提前结束后续档位`() {
        // 只在 128 档的收藏页解锁轮才有地址：320 档两轮都会落空，正是「换档继续试」的路径。
        val fake = FakeSidecar({ req ->
            when (req.path) {
                "/song/url" -> if (req.param("quality") == "128" && req.param("ppage_id") != null) Rep(200, SONG_URL_OK) else Rep(200, NO_URL)
                "/other-expired" -> Rep(502, LOGIN_EXPIRED)
                "/login/token" -> Rep(502, REFRESH_FAILS)
                else -> null
            }
        }).install()
        fake.use {
            // 第 2 条「取流无地址」= 320 档收藏页解锁轮落空：此刻另一线程的标记会被当成「本轮登录失效」。
            interleaveOn("取流无地址", occurrence = 2) { assertNull(KugouApi.getRaw("/other-expired")) }

            val info = KugouApi.streamUrl(NTestSupport.song())

            assertNotNull(info, "320 档两轮落空后要换到 128 档继续，不能被另一线程的标记提前结束")
            assertEquals(listOf("320", "320", "128", "128"), fake.to("/song/url").map { it.param("quality") })
            assertEquals(2, fake.unlockRounds().size)
        }
    }

    // ============================================================ 本轮的结论被另一线程抹掉（多打收藏页解锁轮）

    @Test
    fun `本轮第一轮已判登录失效 另一线程的调用不抹掉这个结论`() {
        FakeSidecar({ req ->
            when (req.path) {
                "/song/url" -> if (req.param("ppage_id") == null) Rep(502, LOGIN_EXPIRED) else Rep(200, SONG_URL_OK)
                "/login/token" -> Rep(502, REFRESH_FAILS)
                "/other" -> Rep(200, OK)
                else -> null
            }
        }).install().use { fake ->
            val flagWhenOtherStarted = AtomicBoolean(false)
            interleaveOn("登录态已失效") {
                flagWhenOtherStarted.set(KugouApi.lastNeedsLogin)
                assertNotNull(KugouApi.getRaw("/other"))
            }

            val info = KugouApi.streamUrl(NTestSupport.song(), quality = "128")

            assertTrue(flagWhenOtherStarted.get(), "前提：另一线程插进来时，本轮的登录失效标记已经写好")
            assertNull(info, "本轮第一轮已判登录失效：另一线程把全局标记清零，不等于本轮的结论变了")
            assertEquals(0, fake.unlockRounds().size, "登录失效后不再打收藏页解锁轮（2026-12-13 的纪律）")
        }
    }

    @Test
    fun `本轮第一轮已判风控 另一线程的调用不抹掉这个结论`() {
        FakeSidecar({ req ->
            when (req.path) {
                "/song/url" -> if (req.param("ppage_id") == null) Rep(502, RISK_CONTROL) else Rep(200, SONG_URL_OK)
                "/other" -> Rep(200, OK)
                else -> null
            }
        }).install().use { fake ->
            val flagWhenOtherStarted = AtomicBoolean(false)
            interleaveOn("触发酷狗风控") {
                flagWhenOtherStarted.set(KugouApi.lastRiskControl)
                assertNotNull(KugouApi.getRaw("/other"))
            }

            val info = KugouApi.streamUrl(NTestSupport.song(), quality = "128")

            assertTrue(flagWhenOtherStarted.get(), "前提：另一线程插进来时，本轮的风控标记已经写好")
            assertNull(info, "本轮第一轮已判风控：风控期间不再多打收藏页解锁轮")
            assertEquals(0, fake.unlockRounds().size)
        }
    }

    // ============================================================ 顺序调用：没发请求就置真的入口

    @Test
    fun `未登录短路留下的标记 不跳过登录后第一次取流的收藏页解锁`() {
        AuthStore.clear()
        assertNull(KugouApi.createPlaylist("歌单"), "没登录、连请求都没发就该失败")
        assertTrue(KugouApi.lastNeedsLogin, "前提：这条路径没发请求，直接把标记置真")

        sidecar().install().use { fake ->
            AuthStore.save("TK-NEW", "UID-1", null)

            val info = KugouApi.streamUrl(NTestSupport.song(), quality = "128")

            assertNotNull(info, "登录后的第一次取流是新的一次调用，不吃上一条调用的标记")
            assertEquals(1, fake.unlockRounds().size)
        }
    }

    // ============================================================ 刷新退避：成功后计数清零

    @Test
    fun `刷新成功后退避计数清零 同一 token 再失效时从 2 秒重新数起`() {
        // `/need-login` 始终回登录失效；变的是 `/login/token`：先连续失败，之后成功，且下发的仍是同一个 token。
        // token 没变 ⇒ 退避键（边车地址|token）没变 ⇒「换了 token 就不受旧退避影响」那条旁路帮不上忙，
        // 只能靠成功时真的把计数清零。
        var refreshOk = false
        FakeSidecar({ req ->
            when (req.path) {
                "/login/token" -> if (refreshOk) Rep(200, SAME_TOKEN) else Rep(502, REFRESH_FAILS)
                "/need-login" -> Rep(502, LOGIN_EXPIRED)
                else -> null
            }
        }).install().use { fake ->
            var now = 1_000_000L
            KugouApi.refreshClockForTest = { now }

            // 连续失败 3 次：退避涨到 8 秒
            repeat(3) { i ->
                assertNull(KugouApi.getRaw("/need-login"))
                now += KugouApi.refreshBackoffMs(i + 1) + 1
            }
            assertEquals(3, fake.count("/login/token"))

            // 退避到期后刷新成功：/need-login 回的是 20017，checkAuth 判 LoginExpired → tryRefreshLogin → 成功 →
            // 用新凭证重发原请求。服务端下发的还是 TK-OLD，重发仍拿到 20017（allowRefresh=false，不再二次刷新）。
            refreshOk = true
            assertNull(KugouApi.getRaw("/need-login"), "重发的请求仍带旧 token、仍被拒：这次调用如实以失败收场")
            assertEquals(4, fake.count("/login/token"), "刷新确实发生过，且成功")
            assertEquals("TK-OLD", AuthStore.token)

            // 同一个 token 紧接着又失效、刷新又失败：这是新的一败，退避该是 2 秒，不是接着 8 秒往上翻
            refreshOk = false
            assertNull(KugouApi.getRaw("/need-login"))
            assertEquals(5, fake.count("/login/token"), "刷新成功后计数已清零：下一次失败不受 8 秒旧退避约束，立即刷新")
            now += 1_999
            assertNull(KugouApi.getRaw("/need-login"))
            assertEquals(5, fake.count("/login/token"), "新的一败退避 2 秒：2 秒内不重发")
            now += 1
            assertNull(KugouApi.getRaw("/need-login"))
            assertEquals(6, fake.count("/login/token"), "2 秒到期就该再试；计数没清零的话这里要等 16 秒")
        }
    }
}
