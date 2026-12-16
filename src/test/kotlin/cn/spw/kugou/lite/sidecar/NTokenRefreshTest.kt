package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.sidecar.NTestSupport.FakeSidecar
import cn.spw.kugou.lite.sidecar.NTestSupport.LOGIN_EXPIRED
import cn.spw.kugou.lite.sidecar.NTestSupport.Rep
import cn.spw.kugou.lite.sidecar.NTestSupport.SONG_URL_OK
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/**
 * token 自动刷新的并发与失败处置（2026-12-13，含主控证据 N-G3「登录失效风暴」）。
 *
 * ## 缺陷
 *
 * 1. `tryRefreshLogin` 里的「双检查」是死代码：`oldToken` 是在同一把锁**里面**刚从
 *    `AuthStore.token` 读出来的，下一行再比一次永远相等。于是三个请求同时撞上
 *    `error_code 20017` 时，第一个线程刷新完，后两个各拿「刚刷新出来的 token」再刷新一次
 *    —— 刷新次数等于并发数，前一个线程还在用旧结果重试，token 已经被换了两轮。
 * 2. 刷新请求在途时用户退出登录 / 换了账号：刷新回来照样 `AuthStore.save`，
 *    把刚退出的账号又救活，或把新登录的账号覆盖成旧的。
 * 3. 刷新失败没有任何退避（N-G3：`/login/token` 回了一小时 HTML，68 次刷新失败）：
 *    每个撞上失效的请求都原样再打一次 `/login/token`，并发时逐线程各打一次。
 */
class NTokenRefreshTest {

    private companion object {
        const val OLD = "TK-OLD"
        const val WORKERS = 3
    }

    private lateinit var dir: File

    /**
     * 假边车：带旧 token 的请求一律回「登录失效」，带新 token 的回成功；
     * `/login/token` 每次回一个不同的新 token（`TK-NEW-序号`），或者按用例回失败。
     */
    private class RefreshSidecar : AutoCloseable {
        val refreshes = AtomicInteger(0)
        val refreshTokens = CopyOnWriteArrayListStr()

        /** 置真：`/login/token` 要等到 [expiredArrived] 凑满才回 —— 保证并发各请求都是带旧 token 发出去的。 */
        @Volatile var waitAllExpired = false
        val expiredArrived = CountDownLatch(WORKERS)

        /** 置真：`/login/token` 收到后先扣 [arrived]，等 [released] 才回 —— 让用例在刷新在途时改登录态。 */
        @Volatile var holdRefresh = false
        val arrived = CountDownLatch(1)
        val released = CountDownLatch(1)

        /** `/login/token` 回业务失败而不是新 token。 */
        @Volatile var refreshFails = false

        /**
         * 除 [OLD] 之外也算「已失效」的 token（用例按需设置）。缺省只有 OLD 会失效 ——
         * 用例换了登录态（TK-MID / TK-OTHER）之后要它**再失效一次**，必须登记在这里，
         * 否则新 token 一发就成功，根本走不到刷新那一步。
         */
        @Volatile var expiredTokens: Set<String> = emptySet()

        /** `/login/token` 直接回这段（N-G3：边车回 HTML），优先级高于 [refreshFails]。 */
        @Volatile var refreshOverride: Rep? = null

        val inner = FakeSidecar({ req ->
            val token = req.param("token")
            when (req.path) {
                "/login/token" -> {
                    val n = refreshes.incrementAndGet()
                    refreshTokens += (token ?: "<无>")
                    if (waitAllExpired) expiredArrived.await(5, TimeUnit.SECONDS)
                    if (holdRefresh) {
                        arrived.countDown()
                        released.await(5, TimeUnit.SECONDS)
                    }
                    refreshOverride ?: if (refreshFails) Rep(502, """{"status":0}""")
                    else Rep(200, """{"status":1,"data":{"token":"TK-NEW-$n","userid":"UID-1"}}""")
                }
                "/song/url", "/need-login" ->
                    if (token == OLD || (token != null && token in expiredTokens)) Rep(502, LOGIN_EXPIRED) else Rep(200, SONG_URL_OK)
                else -> null
            }
        }).install()

        override fun close() = inner.close()
    }

    private class CopyOnWriteArrayListStr : java.util.concurrent.CopyOnWriteArrayList<String>()

    private var sidecar: RefreshSidecar? = null

    @BeforeEach
    fun setUp(@TempDir dir: File) {
        this.dir = dir
        KugouApi.resetRefreshStateForTest()
        NTestSupport.login(dir, token = OLD)
    }

    @AfterEach
    fun tearDown() {
        sidecar?.close()
        sidecar = null
        KugouApi.resetRefreshStateForTest()
        NTestSupport.cleanup()
    }

    private fun start(): RefreshSidecar = RefreshSidecar().also { sidecar = it }

    private fun concurrently(block: () -> StreamInfo?): List<StreamInfo?> {
        val pool = Executors.newFixedThreadPool(WORKERS)
        try {
            val calls = (1..WORKERS).map { Callable { block() } }
            return pool.invokeAll(calls, 15, TimeUnit.SECONDS).map { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    // ============================================================ 1. 并发只刷新一次

    @Test
    fun `三个请求同时失效只发一次刷新`() {
        start().waitAllExpired = true

        val results = concurrently { KugouApi.streamUrl(NTestSupport.song(), quality = "128") }

        results.forEach { assertNotNull(it, "刷新成功后每个并发请求都要用新 token 重试成功") }
        val s = sidecar!!
        assertEquals(1, s.refreshes.get(), "并发失效只能发一次 /login/token，实际发出的旧 token：${s.refreshTokens}")
        assertEquals(listOf(OLD), s.refreshTokens.toList(), "刷新只能用失效的那个旧 token")
        assertEquals("TK-NEW-1", AuthStore.token)
    }

    @Test
    fun `刷新成功后重试带的是新 token`() {
        start()
        assertNotNull(KugouApi.streamUrl(NTestSupport.song(), quality = "128"))
        val tokens = sidecar!!.inner.to("/song/url").mapNotNull { it.param("token") }
        assertEquals(listOf(OLD, "TK-NEW-1"), tokens)
        assertFalse(KugouApi.lastNeedsLogin)
    }

    // ============================================================ 2. 刷新在途时登录态被改

    @Test
    fun `刷新在途时退出登录不会被刷新结果救活`() {
        start().holdRefresh = true
        val pool = Executors.newSingleThreadExecutor()
        try {
            val pending = pool.submit<StreamInfo?> { KugouApi.streamUrl(NTestSupport.song(), quality = "128") }
            assertTrue(sidecar!!.arrived.await(5, TimeUnit.SECONDS), "刷新请求应当已经发出")
            AuthStore.clear()
            sidecar!!.released.countDown()
            assertNull(pending.get(10, TimeUnit.SECONDS), "用户已经退出，这次请求不该再成功")
        } finally {
            pool.shutdownNow()
        }

        assertNull(AuthStore.token, "退出登录之后旧账号的刷新结果不许存回来")
        assertFalse(AuthStore.isLoggedIn)
        assertFalse(File(dir, "auth.properties").exists(), "登录态文件不该被重新写出来")
        assertTrue(KugouApi.lastNeedsLogin)
    }

    @Test
    fun `刷新在途时退出登录后按 hash 取流也不会被救活`() {
        // 与上一条同口径，走的是只有 hash 的那个重载（host 侧探测 / 补队列用它）：
        // 它的第一轮失败后同样不许再打「收藏页解锁」那一轮。
        start().holdRefresh = true
        val pool = Executors.newSingleThreadExecutor()
        try {
            val pending = pool.submit<StreamInfo?> { KugouApi.streamUrl("H1", quality = "128") }
            assertTrue(sidecar!!.arrived.await(5, TimeUnit.SECONDS), "刷新请求应当已经发出")
            AuthStore.clear()
            sidecar!!.released.countDown()
            assertNull(pending.get(10, TimeUnit.SECONDS), "用户已经退出，按 hash 取流的这一次也不该再成功")
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `刷新在途时换了账号不被旧账号的刷新结果覆盖`() {
        start().holdRefresh = true
        val pool = Executors.newSingleThreadExecutor()
        try {
            val pending = pool.submit<StreamInfo?> { KugouApi.streamUrl(NTestSupport.song(), quality = "128") }
            assertTrue(sidecar!!.arrived.await(5, TimeUnit.SECONDS), "刷新请求应当已经发出")
            AuthStore.save("TK-OTHER", "UID-OTHER", "另一个账号")
            sidecar!!.released.countDown()
            assertNull(pending.get(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertEquals("TK-OTHER", AuthStore.token)
        assertEquals("UID-OTHER", AuthStore.userId)
        assertEquals("另一个账号", AuthStore.nickname)
    }

    // ============================================================ 3. 刷新失败：并发共用结论 + 退避

    @Test
    fun `刷新失败的并发请求不逐个重发刷新`() {
        start().apply {
            refreshFails = true
            waitAllExpired = true
        }

        val results = concurrently { KugouApi.getRaw("/need-login"); null }

        assertEquals(WORKERS, results.size)
        assertEquals(1, sidecar!!.refreshes.get(), "同一个旧 token 刚刷新失败，排队的其余请求不该再各打一次")
        assertTrue(KugouApi.lastNeedsLogin)
        assertFalse(KugouApi.lastRiskControl)
        assertEquals("登录已失效，请重新扫码登录", KugouApi.lastError)
        assertEquals(OLD, AuthStore.token, "刷新失败时登录态保持原样")
    }

    @Test
    fun `刷新失败后同一旧 token 按退避重试而不是每个请求都刷新`() {
        start().refreshFails = true
        var now = 1_000_000L
        KugouApi.refreshClockForTest = { now }
        val s = sidecar!!

        assertNull(KugouApi.getRaw("/need-login"))
        assertEquals(1, s.refreshes.get(), "第一次失效：刷新一次")

        now += 1_999
        assertNull(KugouApi.getRaw("/need-login"))
        assertEquals(1, s.refreshes.get(), "第一次失败后 2 秒内不再刷新")

        now += 1
        assertNull(KugouApi.getRaw("/need-login"))
        assertEquals(2, s.refreshes.get(), "2 秒退避到期，再试一次")

        now += 3_999
        assertNull(KugouApi.getRaw("/need-login"))
        assertEquals(2, s.refreshes.get(), "第二次失败后退避翻倍到 4 秒")

        now += 1
        assertNull(KugouApi.getRaw("/need-login"))
        assertEquals(3, s.refreshes.get(), "4 秒到期，再试一次")

        now += 7_999
        assertNull(KugouApi.getRaw("/need-login"))
        assertEquals(3, s.refreshes.get(), "第三次失败后退避 8 秒")

        now += 1
        assertNull(KugouApi.getRaw("/need-login"))
        assertEquals(4, s.refreshes.get(), "8 秒到期，再试一次")
    }

    @Test
    fun `退避时长按 2 4 8 16 32 60 秒封顶`() {
        assertEquals(2_000L, KugouApi.refreshBackoffMs(1))
        assertEquals(4_000L, KugouApi.refreshBackoffMs(2))
        assertEquals(8_000L, KugouApi.refreshBackoffMs(3))
        assertEquals(16_000L, KugouApi.refreshBackoffMs(4))
        assertEquals(32_000L, KugouApi.refreshBackoffMs(5))
        assertEquals(60_000L, KugouApi.refreshBackoffMs(6))
        assertEquals(60_000L, KugouApi.refreshBackoffMs(50))
    }

    @Test
    fun `退避在连续失败 6 次后仍按 60 秒放行`() {
        start().refreshFails = true
        var now = 5_000_000L
        KugouApi.refreshClockForTest = { now }
        var attempts = 0
        // 每次把时钟拨到「下一次该放行」的时刻再发请求；共 8 轮
        for (i in 1..8) {
            assertNull(KugouApi.getRaw("/need-login"))
            attempts++
            now += KugouApi.refreshBackoffMs(i)
        }
        assertEquals(8, sidecar!!.refreshes.get(), "每轮都应放行一次刷新")
        assertEquals(60_000L, KugouApi.refreshBackoffMs(8))
    }

    @Test
    fun `刷新成功后退避计数清零`() {
        val s = start()
        var now = 9_000_000L
        KugouApi.refreshClockForTest = { now }
        s.refreshFails = true
        assertNull(KugouApi.getRaw("/need-login"))
        for (i in 1..4) {
            now += KugouApi.refreshBackoffMs(i)
            assertNull(KugouApi.getRaw("/need-login"))
        }
        assertEquals(5, s.refreshes.get())

        // 换一个能刷新成功的 token：成功之后，这个新 token 再失效时退避从 2 秒重新开始
        AuthStore.save("TK-MID", "UID-1", "昵称")
        s.expiredTokens = setOf("TK-MID")
        s.refreshFails = false
        assertNotNull(KugouApi.streamUrl(NTestSupport.song(), quality = "128"))
        assertEquals("TK-NEW-6", AuthStore.token)

        // 新 token 此后才失效：从现在起它才算过期（前面那一步它必须还能用，否则取流成功不了）
        s.expiredTokens = setOf("TK-NEW-6")
        s.refreshFails = true
        assertNull(KugouApi.getRaw("/need-login"))
        assertEquals(7, s.refreshes.get(), "新 token 第一次失效：立即刷新一次")
        now += 1_999
        assertNull(KugouApi.getRaw("/need-login"))
        assertEquals(7, s.refreshes.get(), "新 token 的退避从 2 秒重新数起")
    }

    @Test
    fun `换了新登录态后不受旧 token 的退避影响`() {
        val s = start()
        var now = 2_000_000L
        KugouApi.refreshClockForTest = { now }
        s.refreshFails = true
        assertNull(KugouApi.getRaw("/need-login"))
        assertEquals(1, s.refreshes.get())

        // 用户重新扫码登录了另一个账号，它的 token 马上失效：不该等旧 token 的退避
        now += 100
        AuthStore.save("TK-OTHER", "UID-OTHER", null)
        s.expiredTokens = setOf("TK-OTHER")
        s.refreshFails = false
        assertNotNull(KugouApi.streamUrl(NTestSupport.song(), quality = "128"))
        assertEquals(listOf(OLD, "TK-OTHER"), s.refreshTokens.toList())
    }

    // ============================================================ 4. N-G3：/login/token 回的不是 JSON

    @Test
    fun `刷新接口回 HTML 时按登录失效处理且不逐请求重发`() {
        start().refreshOverride = Rep(502, "<html><body>upstream error</body></html>")

        assertNull(KugouApi.getRaw("/need-login"))
        assertTrue(KugouApi.lastNeedsLogin, "原始请求回的是 20017，界面该引导重新登录")
        assertFalse(KugouApi.lastRiskControl, "这不是风控，不该提示去验证")
        assertEquals("登录已失效，请重新扫码登录", KugouApi.lastError)

        // 边车还在回 HTML：接下来几个请求不该每个都再去打一次 /login/token
        repeat(5) { assertNull(KugouApi.getRaw("/need-login")) }
        assertEquals(1, sidecar!!.refreshes.get(), "同一个旧 token 的刷新失败后要退避，不能逐请求重发")
    }

    @Test
    fun `刷新成功后重试仍失效不再二次刷新`() {
        start()
        // /song/url 换成永远失效：刷新成功、重试还是 20017 → 标记需要登录，不再刷新
        val always = FakeSidecar({ req ->
            when (req.path) {
                "/login/token" -> Rep(200, """{"status":1,"data":{"token":"TK-NEW-1","userid":"UID-1"}}""")
                "/song/url" -> Rep(502, LOGIN_EXPIRED)
                else -> null
            }
        }).install()
        try {
            assertNull(KugouApi.streamUrl(NTestSupport.song(), quality = "128"))
            assertEquals(1, always.count("/login/token"), "重试请求不再触发第二次刷新")
            assertTrue(KugouApi.lastNeedsLogin)
        } finally {
            always.close()
        }
    }
}

/**
 * 手动导入 token（P1）：导入**另一个账号**时不许沿用上一个账号的昵称。
 *
 * `importManualToken` 存盘时昵称一栏直接抄 `AuthStore.nickname`。手动导入走的是
 * `login_by_token`，回包不带昵称，于是新账号顶着旧账号的名字显示，日志里的
 * 「用户 X」也跟着错。
 */
class NManualImportNicknameTest {

    @BeforeEach
    fun setUp(@TempDir dir: File) {
        NTestSupport.login(dir, token = "OLD", userId = "UID-1", nickname = "旧昵称")
    }

    @AfterEach
    fun tearDown() = NTestSupport.cleanup()

    @Test
    fun `导入另一个账号时不沿用旧账号的昵称`() {
        assertEquals("UID-2", KugouApi.importManualToken("NEW", "UID-2") { _, _ ->
            KugouApi.RefreshedLogin("REFRESHED", "UID-2", null, null)
        })
        assertEquals("UID-2", AuthStore.userId)
        assertFalse(AuthStore.nickname == "旧昵称", "换了账号还顶着旧昵称，实际：${AuthStore.nickname}")
    }

    @Test
    fun `导入同一个账号时保留昵称`() {
        assertEquals("UID-1", KugouApi.importManualToken("NEW", "UID-1") { _, _ ->
            KugouApi.RefreshedLogin("REFRESHED", "UID-1", null, null)
        })
        assertEquals("旧昵称", AuthStore.nickname)
    }
}
