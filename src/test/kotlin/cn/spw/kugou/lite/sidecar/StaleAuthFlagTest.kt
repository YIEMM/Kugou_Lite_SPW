package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.sidecar.NTestSupport.FakeSidecar
import cn.spw.kugou.lite.sidecar.NTestSupport.LOGIN_EXPIRED
import cn.spw.kugou.lite.sidecar.NTestSupport.RISK_CONTROL
import cn.spw.kugou.lite.sidecar.NTestSupport.Rep
import cn.spw.kugou.lite.sidecar.NTestSupport.SONG_URL_OK
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/**
 * 2026-12-17：`lastNeedsLogin / lastRiskControl` 的“最近一次调用”语义修正。
 *
 * 旧实现只在登录/风控响应里更新标记：标记为 true 后，下一次调用如果是**非登录类失败**
 * （IOException 读超时 / 连接失败 / 边车未就绪等绕过 checkAuth 的路径）不会清零。随后 `streamUrl` 第一轮失败时读到
 * 上一轮遗留的 true，就误判成“这次登录失效/风控”，直接跳过收藏页解锁轮。
 */
class StaleAuthFlagTest {

    @BeforeEach
    fun setUp(@TempDir dir: File) {
        NTestSupport.login(dir)
        KugouApi.resetRefreshStateForTest()
        KugouApi.readTimeoutMs = 250L // 让第一轮慢回包触发 IOException，模拟真机读超时
    }

    @AfterEach
    fun tearDown() {
        KugouApi.readTimeoutMs = KugouApi.DEFAULT_READ_TIMEOUT_MS
        KugouApi.resetRefreshStateForTest()
        NTestSupport.cleanup()
    }

    @Test
    fun `上一轮遗留的登录失效标记不阻止本次取流走收藏页解锁`() {
        FakeSidecar({ req ->
            when (req.path) {
                "/need-login" -> Rep(502, LOGIN_EXPIRED)
                "/login/token" -> Rep(502, """{"status":0}""") // 刷新失败，本次真实地置 lastNeedsLogin=true
                "/song/url" ->
                    // 第一轮无 ppage_id：慢回包超过客户端 250ms 读超时（IOException，绕过 checkAuth）；收藏页第二轮立即成功。
                    if (req.param("ppage_id") == null) Rep(200, SONG_URL_OK, delayMs = 600) else Rep(200, SONG_URL_OK)
                else -> null
            }
        }).install().use { fake ->
            assertNull(KugouApi.getRaw("/need-login"), "先制造一次真实的登录失效调用")
            assertTrue(KugouApi.lastNeedsLogin, "前一轮确实把登录失效标记置真")

            val info = KugouApi.streamUrl(NTestSupport.song(), quality = "128")
            assertNotNull(info, "第一轮读超时不是登录失效；不能凭上一轮遗留标记跳过收藏页解锁")
            assertEquals(2, fake.count("/song/url"), "应先打常规轮，再打收藏页解锁轮")
            assertTrue(fake.to("/song/url").any { it.param("ppage_id") == "356753938" }, "第二次应带收藏页 ppage_id")
            assertFalse(KugouApi.lastNeedsLogin, "本轮不是登录失效，结束后标记应为假")
        }
    }

    @Test
    fun `上一轮遗留的风控标记不阻止本次取流走收藏页解锁`() {
        FakeSidecar({ req ->
            when (req.path) {
                "/need-verify" -> Rep(200, RISK_CONTROL)
                "/song/url" ->
                    if (req.param("ppage_id") == null) Rep(200, SONG_URL_OK, delayMs = 600) else Rep(200, SONG_URL_OK)
                else -> null
            }
        }).install().use { fake ->
            assertNull(KugouApi.getRaw("/need-verify"), "先制造一次真实的风控调用")
            assertTrue(KugouApi.lastRiskControl, "前一轮确实把风控标记置真")

            val info = KugouApi.streamUrl(NTestSupport.song(), quality = "128")
            assertNotNull(info, "第一轮读超时不是风控；不能凭上一轮遗留标记跳过收藏页解锁")
            assertEquals(2, fake.count("/song/url"))
            assertFalse(KugouApi.lastRiskControl, "本轮不是风控，结束后标记应为假")
        }
    }
}
