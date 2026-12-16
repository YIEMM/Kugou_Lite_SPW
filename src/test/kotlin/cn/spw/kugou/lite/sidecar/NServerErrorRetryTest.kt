package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.sidecar.NTestSupport.LOGIN_EXPIRED
import cn.spw.kugou.lite.sidecar.NTestSupport.RISK_CONTROL
import cn.spw.kugou.lite.sidecar.NTestSupport.Rep
import cn.spw.kugou.lite.sidecar.NTestSupport.SONG_URL_OK
import cn.spw.kugou.lite.sidecar.NTestSupport.Scripts
import java.io.File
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
 * 「边车空闲后第一个上游请求立刻失败」的 Kotlin 侧兜底（2026-12-13，主控证据 N-G1）。
 *
 * ## 现象
 *
 * 真机 2026-12-12 22:52:31，边车空闲约 27 分钟后的**第一个** API 请求：
 * ```
 * [watch] 命中本地缓存，跳过取流
 * [api]   /search/lyric 返回 502
 * ```
 * 立刻 502，不是卡 12 秒。边车连接池里那条上游连接空闲期间已被对端悄悄关掉，第一个用它的
 * 请求当场失败（request.rs `do_send` 出错 → `transport_error` → 502），下一个请求换新连接就好。
 * 与 `/user/listen/report` 的「首个请求必失败」是同一家族，只是那里卡在超时上。
 *
 * ## 改法与边界
 *
 * 根因在边车，Kotlin 侧只做一件确定无害的事：**幂等读**遇到 5xx 立刻原样再发一次，且只发一次。
 *
 * - 写请求即使走的是 GET（`/playlist/add`、`/artist/follow`、FM 反馈…）**绝不重试**：
 *   重试一次可能建两个歌单、关注两次。只有白名单里的读端点才重试，新端点默认不重试。
 * - 只对「快速失败」重试：慢失败（上游超时那种，边车 20 秒才回 502）再等一轮没有意义，
 *   还会让切歌取词这种同步路径多卡十几秒。
 * - 登录失效 / 风控的 502 走各自的处置（刷新 token、提示验证），不算服务器错误。
 * - 超时（IOException）不重试：那时边车多半还在替上一个请求空转。
 */
class NServerErrorRetryTest {

    private companion object {
        /** 边车 transport_error 的响应体形状（request.rs `transport_error`）。 */
        const val TRANSPORT_ERROR = """{"status":0,"msg":{}}"""
        const val CANDIDATES = """{"status":200,"candidates":[{"id":"7","accesskey":"KEY","song":"歌名","singer":"歌手","duration":1000}]}"""
        const val LYRIC = """{"status":200,"content":"x","decodeContent":"[00:01.00]hello"}"""
    }

    private lateinit var dir: File

    @BeforeEach
    fun setUp(@TempDir dir: File) {
        this.dir = dir
        NTestSupport.login(dir)
    }

    @AfterEach
    fun tearDown() {
        KugouApi.fastFailRetryWindowMs = KugouApi.DEFAULT_FAST_FAIL_RETRY_MS
        KugouApi.resetRefreshStateForTest()
        NTestSupport.cleanup()
    }

    private inline fun serve(scripts: Scripts, block: (NTestSupport.FakeSidecar) -> Unit) {
        NTestSupport.FakeSidecar(scripts.build()).install().use(block)
    }

    // ============================================================ 空闲后的第一个请求

    @Test
    fun `空闲后第一个歌词请求立刻 502 时自动重试一次`() {
        val s = Scripts().apply { route("/search/lyric", 502 to TRANSPORT_ERROR, 200 to CANDIDATES) }
        serve(s) { fake ->
            val candidates = KugouApi.searchLyric("H1")
            assertEquals(listOf("7"), candidates.map { it.id }, "第二次请求换到新连接就能拿到，用户这一首不该没歌词")
            assertEquals(2, fake.count("/search/lyric"))
        }
    }

    @Test
    fun `歌词两步各自重试一次后整条链路取到歌词`() {
        val s = Scripts().apply {
            route("/search/lyric", 502 to TRANSPORT_ERROR, 200 to CANDIDATES)
            route("/lyric", 502 to TRANSPORT_ERROR, 200 to LYRIC)
        }
        serve(s) { fake ->
            assertEquals("[00:01.00]hello", KugouApi.lyricByHash("H1"))
            assertEquals(2, fake.count("/search/lyric"))
            assertEquals(2, fake.count("/lyric"))
        }
    }

    @Test
    fun `搜索与取流同理`() {
        val s = Scripts().apply {
            route("/search", 502 to TRANSPORT_ERROR, 200 to """{"status":1,"data":{"lists":[{"OriSongName":"歌名","FileHash":"H1","SingerName":"歌手"}],"total":1}}""")
            route("/song/url", 502 to TRANSPORT_ERROR, 200 to SONG_URL_OK)
        }
        serve(s) { fake ->
            assertEquals(1, KugouApi.search("歌名")?.songs?.size)
            assertEquals(2, fake.count("/search"))
            assertNotNull(KugouApi.streamUrl(NTestSupport.song(), quality = "128"))
            assertEquals(2, fake.count("/song/url"), "第一轮失败后重试成功，不该再走收藏页那一轮")
        }
    }

    // ============================================================ 边界

    @Test
    fun `重试还是失败就返回失败且不再重试`() {
        val s = Scripts().apply { route("/search/lyric", 502 to TRANSPORT_ERROR) }
        serve(s) { fake ->
            assertEquals(emptyList(), KugouApi.searchLyric("H1"))
            assertEquals(2, fake.count("/search/lyric"), "只重试一次")
            assertEquals("服务返回 502", KugouApi.lastError)
        }
    }

    @Test
    fun `非 5xx 不重试`() {
        val s = Scripts().apply { route("/search/lyric", 404 to TRANSPORT_ERROR) }
        serve(s) { fake ->
            assertEquals(emptyList(), KugouApi.searchLyric("H1"))
            assertEquals(1, fake.count("/search/lyric"), "4xx 是确定性错误，重试没有意义")
        }
        val s2 = Scripts().apply { route("/search/lyric", 403 to TRANSPORT_ERROR) }
        serve(s2) { fake ->
            assertEquals(emptyList(), KugouApi.searchLyric("H1"))
            assertEquals(1, fake.count("/search/lyric"))
        }
    }

    @Test
    fun `慢失败不重试`() {
        // 把「快速失败」的窗口调成 0：任何失败都算慢失败。慢失败（上游超时，边车 20 秒才回）
        // 再等一轮只会让同步路径多卡十几秒，交给调用方自己的退避重试。
        KugouApi.fastFailRetryWindowMs = 0L
        val s = Scripts().apply { route("/search/lyric", 502 to TRANSPORT_ERROR, 200 to CANDIDATES) }
        serve(s) { fake ->
            assertEquals(emptyList(), KugouApi.searchLyric("H1"))
            assertEquals(1, fake.count("/search/lyric"))
        }
    }

    @Test
    fun `登录失效与风控的 502 不算服务器错误`() {
        val s = Scripts().apply { route("/search/lyric", 502 to RISK_CONTROL) }
        serve(s) { fake ->
            assertEquals(emptyList(), KugouApi.searchLyric("H1"))
            assertEquals(1, fake.count("/search/lyric"), "风控有自己的处置，再打一次是白挨")
            assertTrue(KugouApi.lastRiskControl)
        }
        val s2 = Scripts().apply {
            route("/search/lyric", 502 to LOGIN_EXPIRED)
            route("/login/token", 502 to """{"status":0}""")
        }
        serve(s2) { fake ->
            assertEquals(emptyList(), KugouApi.searchLyric("H1"))
            assertEquals(1, fake.count("/search/lyric"), "登录失效走刷新 token，不走 5xx 重试")
            assertTrue(KugouApi.lastNeedsLogin)
        }
    }

    // ============================================================ 写请求绝不重试

    @Test
    fun `走 GET 的写请求 5xx 也不重试`() {
        val s = Scripts().apply {
            for (p in listOf("/playlist/add", "/playlist/del", "/artist/follow", "/artist/unfollow", "/user/listen/report", "/playhistory/upload")) {
                route(p, 502 to TRANSPORT_ERROR)
            }
            route("/login/qr/key", 502 to TRANSPORT_ERROR)
            route("/login/qr/check", 502 to TRANSPORT_ERROR)
        }
        serve(s) { fake ->
            KugouApi.createPlaylist("新歌单")
            PlaylistManage.create("新歌单")
            PlaylistManage.delete("9", type = 0)
            ExploreApi.follow("123")
            ExploreApi.unfollow("123")
            KugouApi.reportListenStart("123")
            KugouApi.uploadPlayHistory("123", 1L)
            KugouApi.qrKey()
            KugouApi.qrCheck("KEY")
            // createPlaylist 与 PlaylistManage.create 是两个入口、各打一次 /playlist/add：各一次即「没有重发」
            assertEquals(2, fake.count("/playlist/add"), "/playlist/add 不是幂等读，5xx 也不许原样重发（两个入口各一次）")
            for (p in listOf("/playlist/del", "/artist/follow", "/artist/unfollow", "/user/listen/report", "/playhistory/upload", "/login/qr/key", "/login/qr/check")) {
                assertEquals(1, fake.count(p), "$p 不是幂等读，5xx 也不许原样重发")
            }
        }
    }

    @Test
    fun `POST 写请求与福利写请求 5xx 也不重试`() {
        val s = Scripts().apply {
            for (p in listOf("/playlist/tracks/add", "/playlist/tracks/del", "/youth/vip", "/youth/day/vip", "/verify/user/info")) {
                route(p, 502 to TRANSPORT_ERROR)
            }
        }
        serve(s) { fake ->
            val song = NTestSupport.song("H1")
            assertFalse(KugouApi.addToPlaylist("100", song))
            assertFalse(KugouApi.removeFromPlaylist("100", song.copy(fileId = 5)))
            WelfareApi.claimAdVip()
            WelfareApi.claimDayVipFull("2026-12-13")
            assertFalse(WelfareApi.submitVerifyCode("gz_tx_event_1", 23, "ticket"))
            for (p in listOf("/playlist/tracks/add", "/playlist/tracks/del", "/youth/vip", "/youth/day/vip", "/verify/user/info")) {
                assertEquals(1, fake.count(p), "$p 是写请求，5xx 也不许原样重发")
            }
        }
    }

    @Test
    fun `私人 FM 反馈不重试而取批重试`() {
        // 三个应答依次给：反馈（写，只发一次、吃掉第一个 502）→ 取批（读）的第一发 502 → 重发那一次 200
        val s = Scripts().apply { route("/personal/fm", 502 to TRANSPORT_ERROR, 502 to TRANSPORT_ERROR, 200 to """{"status":1}""") }
        serve(s) { fake ->
            val song = NTestSupport.song("H1")
            PersonalFm.feedback("garbage", song, 0)
            assertEquals(1, fake.count("/personal/fm"), "反馈带 action，是写")
            KugouApi.getRaw("/personal/fm", mapOf("mode" to "normal"))
            assertEquals(3, fake.count("/personal/fm"), "不带 action 的取批是幂等读，重试一次")
        }
    }

    // ============================================================ 白名单

    @Test
    fun `只有白名单里的读端点会重试`() {
        val reads = listOf(
            "/search", "/song/url", "/search/lyric", "/lyric", "/album/detail", "/album/songs",
            "/artist/audios", "/artist/detail", "/artist/albums", "/user/playlist",
            "/playlist/track/all", "/playlist/track/all/new", "/playlist/tags", "/top/playlist",
            "/rank/list", "/rank/audio", "/everyday/recommend", "/recommend/songs", "/home/discover",
            "/top/song", "/top/album", "/user/history", "/everyday/history", "/everyday/style/recommend",
            "/search/hot", "/search/suggest", "/search/special", "/search/album", "/search/artist",
            "/song/ranking", "/server/now", "/user/vip/detail", "/kmr/audio/mv", "/video/detail", "/video/url",
            "/personal/fm",
        )
        reads.forEach { assertTrue(KugouApi.retriesOnServerError(it, emptyMap()), "$it 是幂等读，应当重试") }

        val notReads = listOf(
            "/playlist/add", "/playlist/del", "/playlist/tracks/add", "/playlist/tracks/del",
            "/playlist/tracks/sort", "/playlist/sort", "/playlist/update", "/playlist/pic/upload",
            "/artist/follow", "/artist/unfollow", "/user/listen/report", "/playhistory/upload",
            "/login/qr/key", "/login/qr/check", "/login/token", "/get/verify/info", "/verify/user/info",
            "/youth/day/vip", "/youth/day/vip/upgrade", "/youth/vip", "/youth/listen/song",
            "/comment/send", "/cloud/del", "/unknown/new/endpoint",
        )
        notReads.forEach { assertFalse(KugouApi.retriesOnServerError(it, emptyMap()), "$it 不在白名单里，新端点默认不重试") }

        // 同一个端点：带 action 是写，不带是读
        assertFalse(KugouApi.retriesOnServerError("/personal/fm", mapOf("action" to "garbage")))
        assertTrue(KugouApi.retriesOnServerError("/personal/fm", mapOf("mode" to "normal")))
    }

    @Test
    fun `快速失败的默认窗口足以覆盖本地立刻回包`() {
        assertTrue(KugouApi.DEFAULT_FAST_FAIL_RETRY_MS in 1_000..10_000, "窗口太大会把慢失败也当成快速失败")
    }
}
