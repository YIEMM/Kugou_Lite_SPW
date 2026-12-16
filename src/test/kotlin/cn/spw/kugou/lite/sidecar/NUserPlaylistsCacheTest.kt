package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.sidecar.NTestSupport.Rep
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/**
 * 「我的歌单」整份结果的短时缓存（2026-12-13，主控证据 N-G2）。
 *
 * ## 现象
 *
 * 真机 2026-12-12 03:18:54、03:23:57 两次出现：
 * ```
 * [WARN] [api] 我的歌单已达翻页上限 20 页，可能仍有未加载的歌单（已加载 600 个 / 声明 0）
 * ```
 * 每次调用 `userPlaylists()` 都从第 1 页循环拉满 20 页。两次调用之间**没有任何缓存**：
 * 歌单页每次打开、长按弹层每次打开都重来一遍；写操作（新建 / 删除歌单）之后 125 秒的
 * 「脏」窗口里每一页都带 `noCache` 直打上游 —— 一遍就是 20 个连续请求，而仓库注释自证
 * 「4 秒 20+ 次即触发酷狗频控」。
 *
 * ## 改法
 *
 * 拉全的结果在内存里短时（30 秒，与「我喜欢」缓存同口径）复用，失效条件逐条有用例：
 * - 写操作（新建 / 删除歌单、歌单内加减歌）之后作废；
 * - 换了账号、边车换了端口（重启）不沿用；
 * - 第 1 页失败、或后面某页失败只拿到一部分时不缓存；
 * - 调用方显式要最新数据（`fresh = true`）时不用缓存；
 * - 两个调用同时到达只拉一次。
 *
 * 「声明 0」时只按页数封顶本身没问题（账号真有 600+ 个歌单，上限是保护），这里不改。
 */
class NUserPlaylistsCacheTest {

    private lateinit var dir: File

    @BeforeEach
    fun setUp(@TempDir dir: File) {
        this.dir = dir
        KugouApi.resetDirtyMarksForTest()
        NTestSupport.login(dir)
    }

    @AfterEach
    fun tearDown() {
        KugouApi.userPlaylistsCacheTtlMs = KugouApi.DEFAULT_USER_PLAYLISTS_CACHE_MS
        KugouApi.resetDirtyMarksForTest()
        NTestSupport.cleanup()
    }

    private fun item(id: Int): String =
        """{"listid":$id,"name":"歌单$id","type":0,"count":1,"global_collection_id":"collection_3_UID_1_${id}_0"}"""

    private fun page(ids: List<Int>, total: Int? = null): String = buildString {
        append("""{"status":1,"data":{"info":""")
        append(ids.joinToString(",", "[", "]") { item(it) })
        if (total != null) append(""","total":$total""")
        append("}}")
    }

    /** 按页应答的假边车：每页 30 个，不给总数（真机那次就是「声明 0」）。 */
    private fun paged(pages: Int, onPage: (Int) -> Rep? = { null }): NTestSupport.FakeSidecar =
        NTestSupport.FakeSidecar({ req ->
            val p = req.param("page")?.toIntOrNull() ?: 1
            onPage(p) ?: if (p <= pages) Rep(200, page((((p - 1) * 30 + 1)..(p * 30)).toList())) else Rep(200, page(emptyList()))
        })

    @Test
    fun `短时间内的第二次调用不再重拉`() {
        NTestSupport.FakeSidecar({ Rep(200, page(listOf(1, 2, 3))) }).install().use { fake ->
            val first = KugouApi.userPlaylistsResult()
            val second = KugouApi.userPlaylistsResult()

            // 「我喜欢」（listid=2）置顶是既有设计（sortUserPlaylists），服务端顺序 1、2、3 排出来是 2、1、3。
            // 2026-12-13 接手时修正脚手架：此前这里写的是 1、2、3，第一条断言就红，根本没走到「不重拉」。
            assertEquals(listOf("2", "1", "3"), first.playlists.map { it.listId })
            assertEquals(first.playlists.map { it.listId }, second.playlists.map { it.listId })
            assertEquals(1, fake.count("/user/playlist"), "两次调用之间结果没有变化时不该再打一遍")
        }
    }

    @Test
    fun `600 个歌单的账号短时间内的第二次调用不再重拉 20 页`() {
        paged(20).install().use { fake ->
            assertEquals(600, KugouApi.userPlaylistsResult().playlists.size)
            assertEquals(600, KugouApi.userPlaylistsResult().playlists.size)
            assertEquals(20, fake.count("/user/playlist"), "一遍就是 20 个连续请求，短时间内的重复调用不该再来一遍")
        }
    }

    @Test
    fun `写操作之后的脏窗口里反复打开也只重拉一次`() {
        NTestSupport.FakeSidecar({ req ->
            when (req.path) {
                "/playlist/add" -> Rep(200, """{"status":1,"data":{"info":{"listid":"77"}}}""")
                else -> Rep(200, page(listOf(1, 2, 3)))
            }
        }).install().use { fake ->
            KugouApi.userPlaylistsResult()
            assertNotNull(KugouApi.createPlaylist("新歌单"))
            assertTrue(KugouApi.userPlaylistsDirty())
            KugouApi.userPlaylistsResult()
            assertTrue(KugouApi.userPlaylistsDirty(), "脏窗口还没过")
            // 歌单页与长按弹层在窗口里又各打开一次：写之后已经重拉过一次了，不该再各打一遍
            KugouApi.userPlaylistsResult()
            KugouApi.userPlaylistsResult()

            assertEquals(2, fake.count("/user/playlist"), "写之后重拉一次即可，窗口里的重复调用复用这次结果")
            assertTrue(fake.to("/user/playlist")[1].bypass, "写之后的重拉必须绕过边车缓存")
        }
    }

    @Test
    fun `新建歌单之后重新拉`() {
        NTestSupport.FakeSidecar({ req ->
            when (req.path) {
                "/playlist/add" -> Rep(200, """{"status":1,"data":{"info":{"listid":"77"}}}""")
                else -> Rep(200, page(listOf(1, 2, 3)))
            }
        }).install().use { fake ->
            assertEquals(3, KugouApi.userPlaylistsResult().playlists.size)
            assertNotNull(KugouApi.createPlaylist("新歌单"))
            KugouApi.userPlaylistsResult()
            assertEquals(2, fake.count("/user/playlist"), "刚建的歌单要能立刻看到，缓存必须作废")
            assertTrue(fake.to("/user/playlist").last().bypass)
        }
    }

    @Test
    fun `删除歌单之后重新拉`() {
        NTestSupport.FakeSidecar({ req ->
            when (req.path) {
                "/playlist/del" -> Rep(200, """{"status":1}""")
                else -> Rep(200, page(listOf(1, 2, 3)))
            }
        }).install().use { fake ->
            KugouApi.userPlaylistsResult()
            assertTrue(PlaylistManage.delete("3", type = 0))
            KugouApi.userPlaylistsResult()
            assertEquals(2, fake.count("/user/playlist"), "刚删的歌单不该从缓存里冒回来")
        }
    }

    @Test
    fun `歌单内加减歌之后列表里的曲目数要刷新`() {
        NTestSupport.FakeSidecar({ req ->
            when (req.path) {
                "/playlist/tracks/add" -> Rep(200, """{"status":1}""")
                else -> Rep(200, page(listOf(1, 2, 3)))
            }
        }).install().use { fake ->
            KugouApi.userPlaylistsResult()
            assertTrue(KugouApi.addToPlaylist("1", NTestSupport.song("H1")))
            KugouApi.userPlaylistsResult()
            assertEquals(2, fake.count("/user/playlist"), "加歌会改列表里的曲目数，缓存必须作废")
        }
    }

    @Test
    fun `显式要求最新数据时不用缓存`() {
        NTestSupport.FakeSidecar({ Rep(200, page(listOf(1, 2, 3))) }).install().use { fake ->
            KugouApi.userPlaylistsResult()
            KugouApi.userPlaylistsResult(fresh = true)
            val (cached, fresh) = fake.to("/user/playlist").also { assertEquals(2, it.size) }
            assertFalse(cached.bypass)
            assertTrue(fresh.bypass, "显式 fresh 必须真的去上游拿")
        }
    }

    @Test
    fun `缓存到期后重拉`() {
        KugouApi.userPlaylistsCacheTtlMs = 0L
        NTestSupport.FakeSidecar({ Rep(200, page(listOf(1, 2, 3))) }).install().use { fake ->
            KugouApi.userPlaylistsResult()
            KugouApi.userPlaylistsResult()
            assertEquals(2, fake.count("/user/playlist"), "过了缓存时长就必须重拉，别把旧列表一直端着")
        }
    }

    @Test
    fun `第 1 页失败不缓存`() {
        var failFirst = true
        // 失败的形状取边车的 transport_error（502 + `{"status":0,"msg":{}}`）：只有它才会被幂等读重发一次；
        // 上游给的业务错误（带 error_code 的 5xx）是确定结论，不重发（2026-12-13 接手时收窄）。
        NTestSupport.FakeSidecar({ if (failFirst) Rep(502, """{"status":0,"msg":{}}""") else Rep(200, page(listOf(1, 2, 3))) })
            .install().use { fake ->
                assertTrue(KugouApi.userPlaylistsResult().failed, "第一次是真失败")
                failFirst = false
                val second = KugouApi.userPlaylistsResult()
                assertFalse(second.failed, "失败不该被缓存：下一次要能恢复")
                assertEquals(3, second.playlists.size)
                // 第一次 2 个请求（502 transport_error + 幂等读的一次重发），恢复后的那一次 1 个
                assertEquals(3, fake.count("/user/playlist"))
            }
    }

    @Test
    fun `后续页失败只拿到一部分时不缓存`() {
        var failPage2 = true
        paged(2, { p -> if (p == 2 && failPage2) Rep(500, """{"status":0}""") else null }).install().use { fake ->
            val first = KugouApi.userPlaylistsResult()
            assertFalse(first.failed, "首页成功不算失败")
            assertEquals(30, first.playlists.size, "只拿到前 30 个")

            failPage2 = false
            val second = KugouApi.userPlaylistsResult()
            assertEquals(60, second.playlists.size, "缺了一半的结果不该被缓存，下一次要把剩下的补齐")
            assertEquals(2, fake.to("/user/playlist").count { (it.param("page") ?: "1") == "1" }, "第二次调用要重新从第 1 页拉")
        }
    }

    @Test
    fun `换了账号不沿用上一个账号的歌单`() {
        NTestSupport.FakeSidecar({ req ->
            Rep(200, page(if (req.param("userid") == "UID-B") listOf(7, 8) else listOf(1, 2, 3)))
        }).install().use { fake ->
            assertEquals(3, KugouApi.userPlaylistsResult().playlists.size)
            NTestSupport.login(dir, token = "TK-B", userId = "UID-B", nickname = "乙")
            val other = KugouApi.userPlaylistsResult()
            assertEquals(listOf("7", "8"), other.playlists.map { it.listId }, "另一个账号的歌单绝不能串")
            assertEquals(2, fake.count("/user/playlist"))
        }
    }

    @Test
    fun `边车换了端口不沿用旧结果`() {
        val first = NTestSupport.FakeSidecar({ Rep(200, page(listOf(1, 2, 3))) }).install()
        try {
            assertEquals(3, KugouApi.userPlaylistsResult().playlists.size)
        } finally {
            first.close()
        }
        // 边车重启 = 新端口：边车里的 apicache 也是空的，内存里那份没有理由留着
        NTestSupport.FakeSidecar({ Rep(200, page(listOf(9))) }).install().use { second ->
            assertEquals(listOf("9"), KugouApi.userPlaylistsResult().playlists.map { it.listId })
            assertEquals(1, second.count("/user/playlist"))
        }
    }

    @Test
    fun `歌单页和长按弹层同时打开只拉一次`() {
        paged(20).install().use { fake ->
            val pool = Executors.newFixedThreadPool(2)
            try {
                val calls = (1..2).map { Callable { KugouApi.userPlaylistsResult().playlists.size } }
                val sizes = pool.invokeAll(calls, 20, TimeUnit.SECONDS).map { it.get() }
                assertEquals(listOf(600, 600), sizes)
            } finally {
                pool.shutdownNow()
            }
            assertEquals(20, fake.count("/user/playlist"), "同时到达的两个调用只该拉一遍")
        }
    }
}
