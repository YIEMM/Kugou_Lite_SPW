package cn.spw.kugou.lite.sidecar

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/**
 * 网络层三条缺陷的回归（2026-12-12）。
 *
 * ## 1. 写请求被边车缓存
 *
 * rust 边车的 apicache 只认 `host + url`，**不分 GET / POST**，200 的响应一律缓存
 * 120 秒（server.rs `if status == 200 && !bypass { put }`）。于是「加歌 → 删歌 → 再加
 * 同一首」「关注 → 取关 → 再关注」在 2 分钟内的第二次写请求根本没发出去，拿到的是
 * 上一次的回包。所有写请求必须带 `x-apicache-bypass`。
 *
 * ## 2. 风控被说成「登录已失效」（交接文档第九节第 14 项）
 *
 * `/song/url` 回「本次请求需要验证」（errcode 20028）是酷狗风控：账号已经登录，
 * 要去官方客户端过一次验证码。旧实现把它和 token 过期（20017 / 20018）混在一起，
 * 一律提示「登录已失效，请重新扫码登录」，还会把每个音质档位都打一遍。
 *
 * ## 3. 「我的歌单」第 1 页失败被当成「暂无歌单」
 *
 * [KugouApi.userPlaylists] 首页失败返回空列表，调用方分不清「没有歌单」和「没拿到」。
 */
class KugouApiWriteCacheBypassTest {

    /** 假边车：记录每个请求，并按路径回预设的响应序列（用完最后一个就一直回它）。 */
    private class FakeSidecar(routes: Map<String, List<Pair<Int, String>>>) : AutoCloseable {

        class Seen(val method: String, val path: String, val query: String, val bypass: Boolean)

        val seen = CopyOnWriteArrayList<Seen>()
        private val scripts = routes.mapValues { ArrayDeque(it.value) }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

        init {
            server.createContext("/") { exchange ->
                val path = exchange.requestURI.path
                val bypass = exchange.requestHeaders.getFirst("x-apicache-bypass") != null
                seen += Seen(exchange.requestMethod, path, exchange.requestURI.rawQuery.orEmpty(), bypass)
                val script = scripts[path]
                val reply = when {
                    script == null || script.isEmpty() -> 404 to """{"status":0,"error":"no route"}"""
                    script.size > 1 -> script.removeFirst()
                    else -> script.first()
                }
                val bytes = reply.second.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(reply.first, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        fun to(path: String): List<Seen> = seen.filter { it.path == path }

        override fun close() = server.stop(0)
    }

    private val baseUrlField = SidecarManager::class.java.getDeclaredField("baseUrl").apply { isAccessible = true }

    private lateinit var fake: FakeSidecar
    private var oldBase: Any? = null

    @BeforeEach
    fun setUp(@TempDir dir: File) {
        oldBase = baseUrlField.get(SidecarManager)
        AuthStore.clear()
        AuthStore.configure(dir)
        // 默认已登录：大部分用例关心的是「登录了还出问题」的情形
        AuthStore.save("TK-OLD", "UID-1", null)
        // 「刚写过」的标记是进程级状态，用例之间必须隔离
        KugouApi.resetDirtyMarksForTest()
    }

    @AfterEach
    fun tearDown() {
        if (::fake.isInitialized) fake.close()
        KugouApi.resetDirtyMarksForTest()
        baseUrlField.set(SidecarManager, oldBase)
        AuthStore.clear()
        // 用一次成功请求把登录 / 风控标记清掉，不影响别的测试类
        FakeSidecar(mapOf("/ping" to listOf(200 to """{"status":1}"""))).use { pinger ->
            baseUrlField.set(SidecarManager, pinger.baseUrl)
            KugouApi.getRaw("/ping")
        }
        baseUrlField.set(SidecarManager, oldBase)
    }

    private fun start(routes: Map<String, List<Pair<Int, String>>>): FakeSidecar =
        FakeSidecar(routes).also {
            fake = it
            baseUrlField.set(SidecarManager, it.baseUrl)
        }

    private fun song(hash: String) = Song(
        fileName = "歌手 - 歌名",
        title = "歌名",
        singer = "歌手",
        hash = hash,
        durationSec = 200,
        imageUrl = null,
        fileSize = 0,
        payType = 0,
        albumName = null,
        albumAudioId = "",
    )

    private fun playlist(listId: String): String =
        """{"listid":"$listId","specialname":"歌单$listId","type":0,"count":3,""" +
            """"global_collection_id":"collection_3_UID_${listId}_0"}"""

    private val riskControlBody = """{"status":0,"errcode":20028,"error":"本次请求需要验证"}"""
    private val loginExpiredBody = """{"status":0,"error_code":20017}"""

    // ============================================================ 1. 写请求绕过缓存

    @Test
    fun `POST 写请求带绕缓存头`() {
        start(mapOf("/playlist/tracks/add" to listOf(200 to """{"status":1}""")))
        assertNotNull(KugouApi.postRaw("/playlist/tracks/add", mapOf("listid" to "1", "data" to "x")))
        val req = fake.to("/playlist/tracks/add").single()
        assertEquals("POST", req.method)
        assertTrue(req.bypass, "POST 写请求必须带 x-apicache-bypass，否则 2 分钟内同样的请求会被边车直接回放")
    }

    @Test
    fun `歌单管理的四个写操作都绕过缓存`() {
        start(
            mapOf(
                "/playlist/add" to listOf(200 to """{"status":1,"data":{"info":{"listid":"9"}}}"""),
                "/playlist/del" to listOf(200 to """{"status":1}"""),
                "/playlist/tracks/add" to listOf(200 to """{"status":1}"""),
                "/playlist/tracks/del" to listOf(200 to """{"status":1}"""),
            ),
        )
        assertNotNull(PlaylistManage.create("新歌单"))
        assertTrue(PlaylistManage.delete("9", type = 0))
        assertTrue(PlaylistManage.addTrack("9", song("H1")))
        assertTrue(PlaylistManage.delTrack("9", song("H1")))

        assertEquals(4, fake.seen.size)
        fake.seen.forEach { assertTrue(it.bypass, "写操作 ${it.path} 没有绕过边车缓存") }
    }

    @Test
    fun `删除后的回读也绕过缓存`() {
        // 页面刚加载过 /user/playlist（已进缓存）：回读不绕缓存的话，永远「还在」。
        // 这里歌单 9 确实还在，所以两次回读都该真的发出去。
        start(mapOf("/user/playlist" to listOf(200 to """{"status":1,"data":{"info":[${playlist("9")}]}}""")))
        val gone = PlaylistManage.verifyGone("9", attempts = 2, delayMs = 1)
        assertFalse(gone, "歌单 9 仍在列表里，不该判成已消失")
        val reads = fake.to("/user/playlist")
        assertEquals(2, reads.size)
        reads.forEach { assertTrue(it.bypass, "删除回读必须绕过缓存") }
    }

    @Test
    fun `回读发现歌单已经不在了：立刻判成已删除，不再把剩下的次数用完`() {
        // 第一次回读还在（服务端读缓存有 3–8 秒延迟），第二次没了
        start(
            mapOf(
                "/user/playlist" to listOf(
                    200 to """{"status":1,"data":{"info":[${playlist("9")}]}}""",
                    200 to """{"status":1,"data":{"info":[]}}""",
                ),
            ),
        )

        val gone = PlaylistManage.verifyGone("9", attempts = 5, delayMs = 1)

        assertTrue(gone, "第二次回读已经没有它了，不该还判成「服务端尚未确认」")
        assertEquals(2, fake.to("/user/playlist").size, "一消失就停")
    }

    @Test
    fun `关注与取关绕过缓存`() {
        start(
            mapOf(
                "/artist/follow" to listOf(200 to """{"status":1}"""),
                "/artist/unfollow" to listOf(200 to """{"status":1}"""),
            ),
        )
        assertTrue(ExploreApi.follow("123"))
        assertTrue(ExploreApi.unfollow("123"))
        fake.seen.forEach { assertTrue(it.bypass, "写操作 ${it.path} 没有绕过边车缓存") }
    }

    @Test
    fun `新建歌单入口也绕过缓存`() {
        start(mapOf("/playlist/add" to listOf(200 to """{"status":1,"data":{"info":{"listid":"77"}}}""")))
        assertEquals("77", KugouApi.createPlaylist("同名歌单"))
        assertTrue(fake.to("/playlist/add").single().bypass)
    }

    @Test
    fun `播放历史首页绕过缓存，翻页照常走缓存`() {
        start(mapOf("/user/history" to listOf(200 to """{"status":1,"data":{"songs":[]}}""")))
        ExploreApi.historyPage()
        ExploreApi.historyPage("bp-1")
        val (first, second) = fake.to("/user/history").also { assertEquals(2, it.size) }
        assertTrue(first.bypass, "刚播完的歌要能立刻出现在历史首页")
        assertFalse(second.bypass, "游标页每次 URL 都不同，不需要绕缓存")
    }

    @Test
    fun `普通读请求不带绕缓存头`() {
        start(mapOf("/playlist/tags" to listOf(200 to """{"status":1,"data":[]}""")))
        KugouApi.getRaw("/playlist/tags")
        assertFalse(fake.to("/playlist/tags").single().bypass, "读请求应继续享受 2 分钟缓存，别把上游打爆")
    }

    // ============================================================ 2. 风控 ≠ 登录失效

    @Test
    fun `已登录撞上需要验证是风控，不是登录失效`() {
        start(mapOf("/song/url" to listOf(502 to riskControlBody)))
        assertNull(KugouApi.streamUrl(song("H1")))
        assertEquals(1, fake.to("/song/url").size, "风控时再换音质档位、换收藏页入口都是白打")
        assertTrue(KugouApi.lastRiskControl, "应标记为风控")
        assertFalse(KugouApi.lastNeedsLogin, "账号是登录着的，不该让用户重新登录")
        val msg = KugouApi.lastError.orEmpty()
        assertTrue(msg.contains("安全验证"), "文案要点明要过安全验证，实际：$msg")
        assertFalse(msg.contains("登录已失效"), "文案不能再说登录失效，实际：$msg")
    }

    @Test
    fun `风控时不走 token 刷新`() {
        start(
            mapOf(
                "/song/url" to listOf(502 to riskControlBody),
                "/login/token" to listOf(200 to """{"status":1,"data":{"token":"TK-NEW","userid":"UID-1"}}"""),
            ),
        )
        assertNull(KugouApi.streamUrl(song("H1")))
        assertEquals(0, fake.to("/login/token").size, "刷新请求同样会被风控拦下，不该白发")
        assertEquals("TK-OLD", AuthStore.token, "登录态不应被改动")
    }

    @Test
    fun `未登录的 20028 仍是需要登录`() {
        AuthStore.clear()
        start(mapOf("/song/url" to listOf(502 to riskControlBody)))
        assertNull(KugouApi.streamUrl(song("H1")))
        assertTrue(KugouApi.lastNeedsLogin)
        assertFalse(KugouApi.lastRiskControl)
        assertFalse(KugouApi.lastError.orEmpty().contains("已失效"), "没登录过的人谈不上「失效」")
    }

    @Test
    fun `token 过期且刷新失败才是需要重新登录`() {
        start(
            mapOf(
                "/song/url" to listOf(502 to loginExpiredBody),
                "/login/token" to listOf(502 to """{"status":0}"""),
            ),
        )
        assertNull(KugouApi.streamUrl(song("H1")))
        assertEquals(1, fake.to("/song/url").size)
        assertEquals(1, fake.to("/login/token").size, "失效时先试一次自动刷新")
        assertTrue(KugouApi.lastNeedsLogin)
        assertFalse(KugouApi.lastRiskControl)
        assertEquals("登录已失效，请重新扫码登录", KugouApi.lastError)
    }

    @Test
    fun `token 过期后自动刷新成功则原请求重试`() {
        start(
            mapOf(
                "/song/url" to listOf(
                    502 to loginExpiredBody,
                    200 to """{"status":1,"url":["http://cdn.example/a.mp3"],"extName":"mp3"}""",
                ),
                "/login/token" to listOf(200 to """{"status":1,"data":{"token":"TK-NEW","userid":"UID-1"}}"""),
            ),
        )
        assertNotNull(KugouApi.streamUrl(song("H1"), quality = "128"), "刷新成功后原请求必须重试")
        assertEquals("TK-NEW", AuthStore.token)
        assertEquals(2, fake.to("/song/url").size)
        assertFalse(KugouApi.lastNeedsLogin)
    }

    @Test
    fun `风控之后请求成功会清掉风控标记`() {
        start(
            mapOf(
                "/song/url" to listOf(502 to riskControlBody),
                "/ping" to listOf(200 to """{"status":1}"""),
            ),
        )
        KugouApi.streamUrl(song("H1"))
        assertTrue(KugouApi.lastRiskControl)
        KugouApi.getRaw("/ping")
        assertFalse(KugouApi.lastRiskControl, "风控标记只描述最近一次调用")
    }

    @Test
    fun `普通业务失败既不是风控也不是登录失效`() {
        start(mapOf("/song/url" to listOf(502 to """{"status":0,"error_code":30203}""")))
        assertNull(KugouApi.streamUrl(song("H1"), quality = "128"))
        assertFalse(KugouApi.lastRiskControl)
        assertFalse(KugouApi.lastNeedsLogin)
    }

    @Test
    fun `登录判定容忍冒号后的空白`() {
        assertEquals(KugouApi.AuthFailure.RiskControl, KugouApi.classifyAuthBody("""{"errcode": 20028}"""))
        assertEquals(KugouApi.AuthFailure.LoginExpired, KugouApi.classifyAuthBody("""{"error_code" : 20018}"""))
        assertEquals(KugouApi.AuthFailure.None, KugouApi.classifyAuthBody("""{"error_code":20021}"""))
        assertEquals(KugouApi.AuthFailure.None, KugouApi.classifyAuthBody("""{"errcode":200280}"""))
    }

    @Test
    fun `风控日志里的上游回复不含凭证`() {
        val raw = """{"status":0,"errcode":20028,"token":"SECRET-TOKEN","userid":1072630322,""" +
            """"nested":{"vip_token":"VT-SECRET"},"edt":"E1"}"""
        val redacted = KugouApi.redactForLog(raw)
        assertFalse(redacted.contains("SECRET-TOKEN"), "token 不得进日志：$redacted")
        assertFalse(redacted.contains("VT-SECRET"))
        assertFalse(redacted.contains("1072630322"), "userid 同样是凭证的一部分")
        assertTrue(redacted.contains("20028"), "错误码要留下，否则没法排障")
        assertTrue(redacted.contains("E1"), "无关字段应原样保留")
    }

    // ============================================================ 3. 我的歌单：失败 ≠ 空

    @Test
    fun `我的歌单第 1 页失败标记为失败而不是空`() {
        start(mapOf("/user/playlist" to listOf(500 to """{"status":0,"error_code":500}""")))
        val result = KugouApi.userPlaylistsResult()
        assertTrue(result.failed, "HTTP 500 必须标记 failed，界面才能提示加载失败")
        assertTrue(result.playlists.isEmpty())
    }

    @Test
    fun `失败的结果转成列表时抛异常而不是给空`() {
        // 「加入歌单」弹层靠这个异常进入失败态，才不会把失败显示成「还没有自建歌单」
        start(mapOf("/user/playlist" to listOf(500 to """{"status":0,"error_code":500}""")))
        val result = KugouApi.userPlaylistsResult()
        val e = assertFailsWith<IllegalStateException> { result.playlistsOrFailure() }
        assertTrue(e.message.orEmpty().isNotBlank(), "异常要带原因，弹层原样展示给用户")
    }

    @Test
    fun `成功的结果原样转成列表`() {
        start(mapOf("/user/playlist" to listOf(200 to """{"status":1,"data":{"info":[${playlist("5")}]}}""")))
        assertEquals(listOf("5"), KugouApi.userPlaylistsResult().playlistsOrFailure().map { it.listId })
    }

    @Test
    fun `我的歌单成功时带出列表`() {
        start(mapOf("/user/playlist" to listOf(200 to """{"status":1,"data":{"info":[${playlist("5")}]}}""")))
        val result = KugouApi.userPlaylistsResult()
        assertFalse(result.failed)
        assertEquals(listOf("5"), result.playlists.map { it.listId })
    }

    @Test
    fun `账号确实没有歌单不算失败`() {
        start(mapOf("/user/playlist" to listOf(200 to """{"status":1,"data":{"info":[]}}""")))
        val result = KugouApi.userPlaylistsResult()
        assertFalse(result.failed)
        assertTrue(result.playlists.isEmpty())
    }

    @Test
    fun `需要最新数据时首页绕过缓存`() {
        // 新建 / 删除歌单之后立刻重拉：吃 2 分钟缓存的话，新建的看不到、删除的又冒回来
        start(mapOf("/user/playlist" to listOf(200 to """{"status":1,"data":{"info":[${playlist("5")}]}}""")))
        KugouApi.userPlaylists()
        KugouApi.userPlaylists(fresh = true)
        val (cached, fresh) = fake.to("/user/playlist").also { assertEquals(2, it.size) }
        assertFalse(cached.bypass, "平时进页面照常走缓存")
        assertTrue(fresh.bypass, "写操作之后的重拉必须绕过缓存")
    }

    @Test
    fun `旧的空列表入口保持不变`() {
        start(mapOf("/user/playlist" to listOf(500 to """{"status":0}""")))
        assertEquals(emptyList(), KugouApi.userPlaylists())
    }

    // ============================================================ 4. 写之后的读不拿旧缓存

    /**
     * 写请求绕过缓存只解决了一半：写完之后对同一份数据的**读**仍会命中写之前的旧缓存
     * （边车不知道上游变了）。「加入歌单」弹层加完再打开，勾选是旧的，再勾一次就重复加。
     */
    private val ownListEmpty = """{"status":1,"data":{"info":[],"count":0}}"""
    private val gidListEmpty = """{"status":1,"data":{"songs":[],"list_info":{"count":0}}}"""

    @Test
    fun `加歌之后读这个歌单的曲目绕过缓存，别的歌单照常`() {
        start(
            mapOf(
                "/playlist/tracks/add" to listOf(200 to """{"status":1}"""),
                "/playlist/track/all/new" to listOf(200 to ownListEmpty),
            ),
        )
        KugouApi.playlistSongPage("collection_x_100", listId = "100")
        assertTrue(KugouApi.addToPlaylist("100", song("H1")))
        KugouApi.playlistSongPage("collection_x_100", listId = "100")
        KugouApi.playlistSongPage("collection_x_200", listId = "200")

        val reads = fake.to("/playlist/track/all/new")
        assertEquals(3, reads.size)
        assertFalse(reads[0].bypass, "没写过之前照常吃缓存")
        assertTrue(reads[1].bypass, "刚加过歌的歌单，边车里缓存的是加之前的曲目")
        assertFalse(reads[2].bypass, "没动过的歌单继续吃缓存")
    }

    @Test
    fun `加歌没成功不算写过，读歌单照常走缓存`() {
        start(
            mapOf(
                "/playlist/tracks/add" to listOf(200 to """{"status":0,"error":"x"}"""),
                "/playlist/track/all/new" to listOf(200 to ownListEmpty),
            ),
        )
        assertFalse(KugouApi.addToPlaylist("100", song("H1")))
        KugouApi.playlistSongPage("collection_x_100", listId = "100")
        assertFalse(fake.to("/playlist/track/all/new").single().bypass)
    }

    @Test
    fun `判定是否已在歌单里在加歌之后绕过缓存`() {
        start(
            mapOf(
                "/playlist/tracks/add" to listOf(200 to """{"status":1}"""),
                "/playlist/track/all" to listOf(200 to gidListEmpty),
            ),
        )
        KugouApi.songInPlaylist("100", song("H1"))
        assertTrue(KugouApi.addToPlaylist("100", song("H2")))
        KugouApi.songInPlaylist("100", song("H1"))
        KugouApi.songInPlaylist("300", song("H1"))

        val reads = fake.to("/playlist/track/all")
        assertEquals(3, reads.size)
        assertFalse(reads[0].bypass)
        assertTrue(reads[1].bypass, "刚加过歌的歌单，按旧缓存会判成「未含」")
        assertFalse(reads[2].bypass)
    }

    @Test
    fun `删除歌单之后读我的歌单绕过缓存`() {
        start(
            mapOf(
                "/playlist/del" to listOf(200 to """{"status":1}"""),
                "/user/playlist" to listOf(200 to """{"status":1,"data":{"info":[${playlist("5")}]}}"""),
            ),
        )
        KugouApi.userPlaylistsResult()
        assertTrue(PlaylistManage.delete("9", type = 0))
        KugouApi.userPlaylistsResult()

        val reads = fake.to("/user/playlist")
        assertEquals(2, reads.size)
        assertFalse(reads[0].bypass)
        assertTrue(reads[1].bypass, "刚删的歌单会从旧缓存里原样冒回来")
        assertTrue(KugouApi.userPlaylistsDirty())
    }

    @Test
    fun `新建歌单之后读我的歌单绕过缓存`() {
        start(
            mapOf(
                "/playlist/add" to listOf(200 to """{"status":1,"data":{"info":{"listid":"77"}}}"""),
                "/user/playlist" to listOf(200 to """{"status":1,"data":{"info":[${playlist("5")}]}}"""),
            ),
        )
        KugouApi.userPlaylistsResult()
        assertFalse(KugouApi.userPlaylistsDirty())
        assertNotNull(KugouApi.createPlaylist("新歌单"))
        assertTrue(KugouApi.userPlaylistsDirty())
        KugouApi.userPlaylistsResult()

        val reads = fake.to("/user/playlist")
        assertEquals(2, reads.size)
        assertFalse(reads[0].bypass)
        assertTrue(reads[1].bypass, "刚建的歌单在旧缓存里看不到")
    }
}
