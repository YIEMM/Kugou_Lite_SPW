package cn.spw.kugou.lite.sidecar

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 「我的音乐」歌单翻页（P2）。
 *
 * ## 问题
 *
 * [KugouApi.userPlaylists] 只拉一页（边车默认 30 条），歌单超过 30 个的用户看不到
 * 第 31 个之后的。解析逻辑内联在 API 函数里，没法脱离网络单测。
 *
 * ## 契约
 *
 * - [parseUserPlaylists]：解析 + 排序原样抽出（字段探测优先级、「我喜欢 → 自建 → 收藏」）。
 * - [userPlaylistsShouldFetchNext]：还要不要拉下一页，只认原始条数（含解析失败的条目）。
 * - [mergeUserPlaylists]：跨页按稳定身份去重，只向尾部增长。
 * - [KugouApi.userPlaylists]：首页失败 → 空列表且登录态/错误语义不变；
 *   后续页失败 → 返回已拉到的部分（失败不是空页）。
 */
class UserPlaylistPagingTest {

    // ================================================================ 解析

    @Test
    fun `解析保留字段探测优先级`() {
        val root = JsonLite.parse(
            """{"status":1,"data":{"info":[
                {"listid":7,"global_collection_id":"gid_a","type":0,"name":"自建A","count":12,"m_count":99,
                 "pic":"http://p/a{size}","intro":"简介A","playcount":"345"},
                {"listid":8,"specialid":"gid_b","specialname":"旧命名B","songcount":3,
                 "img":"http://p/b","description":"简介B","play_count":5}
            ]}}"""
        )

        val list = parseUserPlaylists(root)

        assertEquals(2, list.size)
        val a = list[0]
        assertEquals("gid_a", a.id)
        assertEquals("自建A", a.name)
        assertEquals(12, a.songCount, "count 优先于 m_count")
        assertEquals("http://p/a{size}", a.coverUrl)
        assertEquals("简介A", a.description)
        assertEquals("7", a.listId)
        assertEquals(0, a.type)
        assertEquals(345L, a.playCount)
        assertEquals("", a.listCreateGid)
        assertFalse(a.isFavorites)
        assertTrue(a.isOwn)
        val b = list[1]
        assertEquals("gid_b", b.id, "旧命名 specialid 仍兼容")
        assertEquals("旧命名B", b.name, "specialname 优先于 name")
        assertEquals(3, b.songCount, "旧命名 songcount 兜底")
        assertEquals("http://p/b", b.coverUrl, "旧命名 img 兜底")
        assertEquals("简介B", b.description)
        assertEquals(5L, b.playCount)
    }

    @Test
    fun `我喜欢置顶 其后自建 最后收藏 同组保持原顺序`() {
        val root = JsonLite.parse(
            """{"data":{"info":[
                {"listid":11,"global_collection_id":"c11","type":1,"name":"收藏1"},
                {"listid":5,"global_collection_id":"g5","type":0,"name":"自建2"},
                {"listid":2,"global_collection_id":"g2","type":0,"name":"随便改的名字"},
                {"listid":12,"global_collection_id":"c12","type":1,"name":"收藏2"},
                {"listid":1,"global_collection_id":"g1","type":0,"name":"默认收藏"}
            ]}}"""
        )

        val list = parseUserPlaylists(root)

        assertEquals(
            listOf("随便改的名字", "自建2", "默认收藏", "收藏1", "收藏2"),
            list.map { it.name },
        )
        assertTrue(list[0].isFavorites, "listid=2 的自建歌单置顶")
        assertFalse(list[2].isFavorites, "默认收藏 listid=1 不是我喜欢")
    }

    @Test
    fun `我喜欢按 listid=2 且自建判定 改名不影响 收藏的不算`() {
        val root = JsonLite.parse(
            """{"data":{"info":[
                {"listid":2,"global_collection_id":"x2","type":1,"name":"收藏来的"},
                {"listid":3,"global_collection_id":"x3","type":0,"name":"我喜欢"},
                {"listid":"2","global_collection_id":"x4","type":0,"name":"我的最爱"}
            ]}}"""
        )

        val list = parseUserPlaylists(root)

        assertEquals(listOf("我的最爱", "我喜欢", "收藏来的"), list.map { it.name })
        assertEquals(1, list.count { it.isFavorites }, "按 id 判断不按名字；type=1 的 listid=2 不算")
        assertTrue(list[0].isFavorites, "listid 以字符串形式出现也要认")
    }

    @Test
    fun `收藏歌单优先 list_create_gid 缺字段才退回副本 gid`() {
        val root = JsonLite.parse(
            """{"data":{"info":[
                {"listid":21,"global_collection_id":"copy_21","list_create_gid":"origin_21","type":1,"name":"有原作者"},
                {"listid":22,"global_collection_id":"copy_22","type":1,"name":"无原作者"},
                {"listid":23,"global_collection_id":"own_23","list_create_gid":"ignored_23","type":0,"name":"自建带多余字段"}
            ]}}"""
        )

        val list = parseUserPlaylists(root).associateBy { it.name }

        assertEquals("origin_21", list.getValue("有原作者").id, "收藏歌单用原作者 gid（曲目完整）")
        assertEquals("origin_21", list.getValue("有原作者").listCreateGid)
        assertEquals("copy_22", list.getValue("无原作者").id, "缺 list_create_gid 才退回副本 gid")
        assertEquals("own_23", list.getValue("自建带多余字段").id, "自建歌单不看 list_create_gid")
    }

    @Test
    fun `缺 gid 的条目跳过 缺名字叫未命名歌单 系统歌单无封面退回创建者头像`() {
        val root = JsonLite.parse(
            """{"data":{"info":[
                {"type":0,"name":"没有id"},
                "不是对象",
                {"listid":2,"global_collection_id":"g2","type":0,"create_user_pic":"http://face/2"},
                {"listid":9,"listId":9,"type":0,"pic":"","img":"http://p/9"}
            ]}}"""
        )

        val list = parseUserPlaylists(root)

        assertEquals(2, list.size, "没有 gid 的条目与不是对象的元素都跳过")
        val fav = list[0]
        assertTrue(fav.isFavorites)
        assertEquals("未命名歌单", fav.name)
        assertEquals("http://face/2", fav.coverUrl, "没有 pic 退回创建者头像")
        assertEquals("http://p/9", list[1].coverUrl, "pic 为空串要跳过去取 img")
        assertEquals("9", list[1].id)
    }

    @Test
    fun `空响应或结构不符返回空列表`() {
        assertTrue(parseUserPlaylists(null).isEmpty())
        assertTrue(parseUserPlaylists(JsonLite.parse("""{"status":0}""")).isEmpty())
        assertTrue(parseUserPlaylists(JsonLite.parse("""{"data":null}""")).isEmpty())
        assertTrue(parseUserPlaylists(JsonLite.parse("""{"data":{"info":null}}""")).isEmpty())
        assertTrue(parseUserPlaylists(JsonLite.parse("""{"data":{"info":"不是数组"}}""")).isEmpty())
        assertTrue(parseUserPlaylists(JsonLite.parse("""{"status":1,"data":{"info":[]}}""")).isEmpty())
    }

    // ================================================================ 声明总数

    @Test
    fun `声明总数只认 total 系列键 且只在大于 0 时可信`() {
        fun total(json: String) = userPlaylistTotal(JsonLite.parse(json))

        assertEquals(75, total("""{"data":{"info":[],"total":75}}"""))
        assertEquals(75, total("""{"data":{"info":[],"total_num":75}}"""))
        assertEquals(75, total("""{"total":75,"data":{"info":[]}}"""), "data 里没有才看根级")
        assertEquals(75, total("""{"data":{"info":[],"total":"75"}}"""), "字符串形式的数字也认")
        assertEquals(45, total("""{"data":{"total":45,"total_num":99}}"""), "data.total 优先于 total_num")
        assertEquals(0, total("""{"data":{"info":[],"total":0}}"""), "0 = 未知")
        assertEquals(0, total("""{"data":{"info":[],"total":-3}}"""), "负数 = 未知")
        assertEquals(0, total("""{"data":{"info":[],"total":"abc"}}"""), "非数字 = 未知")
        assertEquals(0, total("""{"data":{"info":[],"count":75}}"""), "没核实过的键名不读")
        assertEquals(0, total("""{"data":{"info":[]}}"""))
        assertEquals(0, userPlaylistTotal(null))
    }

    // ================================================================ 续拉判定

    @Test
    fun `空批即停`() {
        assertFalse(userPlaylistsShouldFetchNext(loadedCount = 60, pageSize = 30, declaredTotal = 0, lastBatchCount = 0, pagesFetched = 3))
        assertFalse(userPlaylistsShouldFetchNext(loadedCount = 60, pageSize = 30, declaredTotal = 75, lastBatchCount = 0, pagesFetched = 3))
    }

    @Test
    fun `声明总数到位即停 未到位续拉`() {
        assertFalse(userPlaylistsShouldFetchNext(loadedCount = 45, pageSize = 30, declaredTotal = 45, lastBatchCount = 15, pagesFetched = 2))
        assertFalse(userPlaylistsShouldFetchNext(loadedCount = 46, pageSize = 30, declaredTotal = 45, lastBatchCount = 16, pagesFetched = 2), "超过声明总数也停")
        assertTrue(userPlaylistsShouldFetchNext(loadedCount = 30, pageSize = 30, declaredTotal = 45, lastBatchCount = 30, pagesFetched = 1))
    }

    @Test
    fun `总数未知时按页判定 满页续拉 空批停`() {
        assertTrue(userPlaylistsShouldFetchNext(loadedCount = 30, pageSize = 30, declaredTotal = 0, lastBatchCount = 30, pagesFetched = 1))
        assertTrue(userPlaylistsShouldFetchNext(loadedCount = 60, pageSize = 30, declaredTotal = 0, lastBatchCount = 30, pagesFetched = 2))
        // 沿用 FavoritePaging 口径：总数未知时，非首页的短页不直接判底，靠下一页空批停。
        assertTrue(userPlaylistsShouldFetchNext(loadedCount = 42, pageSize = 30, declaredTotal = 0, lastBatchCount = 12, pagesFetched = 2))
        assertFalse(userPlaylistsShouldFetchNext(loadedCount = 42, pageSize = 30, declaredTotal = 0, lastBatchCount = 0, pagesFetched = 3))
    }

    @Test
    fun `首批不满一页即停`() {
        assertFalse(userPlaylistsShouldFetchNext(loadedCount = 25, pageSize = 30, declaredTotal = 0, lastBatchCount = 25, pagesFetched = 1), "总数未知")
        assertFalse(userPlaylistsShouldFetchNext(loadedCount = 25, pageSize = 30, declaredTotal = 25, lastBatchCount = 25, pagesFetched = 1), "总数吻合")
        assertFalse(userPlaylistsShouldFetchNext(loadedCount = 25, pageSize = 30, declaredTotal = 30, lastBatchCount = 25, pagesFetched = 1), "总数不超过一页")
        // 总量明确偏大时不套用这条启发式（与 favoriteShouldFetchNext 一致）
        assertTrue(userPlaylistsShouldFetchNext(loadedCount = 25, pageSize = 30, declaredTotal = 75, lastBatchCount = 25, pagesFetched = 1))
    }

    @Test
    fun `页数上限触发`() {
        val fullPage = 30 * 19
        assertTrue(userPlaylistsShouldFetchNext(loadedCount = fullPage, pageSize = 30, declaredTotal = 0, lastBatchCount = 30, pagesFetched = 19))
        assertFalse(
            userPlaylistsShouldFetchNext(loadedCount = fullPage + 30, pageSize = 30, declaredTotal = 0, lastBatchCount = 30, pagesFetched = 20),
            "拉满 20 页（600 个）后即使还是满页也停",
        )
        assertFalse(
            userPlaylistsShouldFetchNext(loadedCount = 20 * 30, pageSize = 30, declaredTotal = 1000, lastBatchCount = 30, pagesFetched = 20),
            "声明总数再大也不能突破上限",
        )
    }

    @Test
    fun `非法入参停`() {
        assertTrue(userPlaylistsShouldFetchNext(30, 30, 0, 30, 1), "基准用例应当续拉")

        assertFalse(userPlaylistsShouldFetchNext(30, 0, 0, 30, 1), "pageSize <= 0")
        assertFalse(userPlaylistsShouldFetchNext(30, -1, 0, 30, 1), "pageSize < 0")
        assertFalse(userPlaylistsShouldFetchNext(-1, 30, 0, 30, 1), "loadedCount < 0")
        assertFalse(userPlaylistsShouldFetchNext(30, 30, 0, -1, 1), "lastBatchCount < 0")
        assertFalse(userPlaylistsShouldFetchNext(30, 30, 0, 30, -1), "pagesFetched < 0")
    }

    @Test
    fun `与 FavoritePaging 的三闸口径逐点一致`() {
        val loadedCounts = intArrayOf(0, 1, 25, 29, 30, 31, 42, 59, 60, 75, 570, 600, 601, 10_000)
        val pageSizes = intArrayOf(0, 30)
        val totals = intArrayOf(-1, 0, 25, 45, 75, 1000)
        val batches = intArrayOf(0, 1, 15, 30)
        val pages = intArrayOf(0, 1, 2, 19, 20, 21)
        var compared = 0
        for (loaded in loadedCounts) for (size in pageSizes) for (total in totals) for (batch in batches) for (n in pages) {
            val expected = FavoritePaging.favoritePageIndexes(loaded, size, total, batch, n)
            assertEquals(
                expected,
                userPlaylistsShouldFetchNext(loaded, size, total, batch, n),
                "loaded=$loaded size=$size total=$total batch=$batch pages=$n",
            )
            compared++
        }
        assertTrue(compared > 1000)
    }

    // ================================================================ 合并 / 排序

    @Test
    fun `跨页去重 保持顺序 只向尾部增长`() {
        val a = playlist("a", "A")
        val b = playlist("b", "B")
        val c = playlist("c", "C")

        val merged = mergeUserPlaylists(listOf(a, b), listOf(b, c))

        assertEquals(listOf(a, b, c), merged, "b 以第一次出现的位置为准，c 追加到尾部")
        assertEquals(listOf(a, b), mergeUserPlaylists(listOf(a, b), emptyList()), "没有新条目原样返回")
        assertEquals(listOf(a, b), mergeUserPlaylists(emptyList(), listOf(a, b)), "首页从空集起合并")
        assertEquals(listOf(a, b), mergeUserPlaylists(emptyList(), listOf(a, a, b)), "同一批内的重复也去重")
        assertEquals(listOf(a, b), mergeUserPlaylists(listOf(a, a, b), emptyList()))
    }

    // 2026-12-05 规格变更（lead 裁决，交叉复查 B-3）：身份原为「id（gid）优先」，而收藏歌单的 id 是
    // 原作者的 gid —— 账号里「自建歌单 P」与「收藏来的 P 副本」会共用同一个 id，被并成一条；
    // 若留下的是副本，长按弹层（只列自建）就会少一个歌单。现改为 type + listid（listid 为空时
    // 退回 id）：listid 是条目在用户列表里的唯一 id，上游 MD3 的身份也带 type。
    @Test
    fun `去重身份是 type 加 listId listId 为空时退回 id 都为空则跳过`() {
        val entry = playlist("gid_1", "x", listId = "1")
        val sameListId = playlist("gid_1", "y", listId = "1")
        assertEquals(listOf(entry), mergeUserPlaylists(listOf(entry), listOf(sameListId)), "同 type 同 listid 是同一条")

        val otherListId = playlist("gid_1", "y", listId = "9")
        assertEquals(listOf(entry, otherListId), mergeUserPlaylists(listOf(entry), listOf(otherListId)), "gid 相同但 listid 不同是两条")

        val byGid = playlist("gid_5", "x")
        val byGidAgain = playlist("gid_5", "y")
        assertEquals(listOf(byGid), mergeUserPlaylists(listOf(byGid), listOf(byGidAgain)), "listid 为空时退回 id")

        val orphan1 = playlist("", "无身份1")
        val orphan2 = playlist("", "无身份2")
        val merged = mergeUserPlaylists(listOf(playlist("k", "K")), listOf(orphan1, orphan2))
        assertEquals(1, merged.size, "没有稳定身份的条目不并入，避免重复堆积")
    }

    @Test
    fun `自建与收藏副本 gid 相同不合并`() {
        val own = playlist("P", "我的歌单", listId = "77", type = 0)
        val collectedCopy = playlist("P", "我的歌单", listId = "78", type = 1)

        assertEquals(listOf(own, collectedCopy), mergeUserPlaylists(listOf(own), listOf(collectedCopy)))
    }

    @Test
    fun `跨页合并后按全局分组排序 同组保持服务端顺序`() {
        val page1 = parseUserPlaylists(
            JsonLite.parse("""{"data":{"info":[{"listid":1,"global_collection_id":"o1","type":0,"name":"自建1"},{"listid":9,"global_collection_id":"c9","type":1,"name":"收藏9"}]}}""")
        )
        val page2 = parseUserPlaylists(
            // listid 不能用 2：listid=2 且自建就是「我喜欢」，会被置顶
            JsonLite.parse("""{"data":{"info":[{"listid":3,"global_collection_id":"o3","type":0,"name":"自建2"},{"listid":8,"global_collection_id":"c8","type":1,"name":"收藏8"}]}}""")
        )

        val merged = mergeUserPlaylists(page1, page2)

        assertEquals(listOf("自建1", "收藏9", "自建2", "收藏8"), merged.map { it.name }, "合并本身只追加")
        assertEquals(listOf("自建1", "自建2", "收藏9", "收藏8"), sortUserPlaylists(merged).map { it.name })
    }

    // ================================================================ API（本地假边车）

    private class Reply(val status: Int, val body: String)

    private var server: HttpServer? = null
    private val queries = ArrayList<String?>()

    // lastError / lastNeedsLogin 的 setter 是 private，测试不能直接复位：
    // 需要登录的标志在对应用例末尾用一次成功请求归位，避免串到后面的测试类。
    @BeforeTest
    fun setUp() {
        queries.clear()
    }

    @AfterTest
    fun tearDown() {
        setBaseUrl(null)
        server?.stop(0)
        server = null
    }

    /** 起一个按 page 参数应答的本地假边车；沿用 SongPageFailureTest 的做法，反射改 baseUrl。 */
    private fun serve(replies: (page: Int) -> Reply) {
        server?.stop(0)
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/user/playlist") { exchange ->
            val query = exchange.requestURI.rawQuery
            val page = query
                ?.split('&')
                ?.firstOrNull { it.startsWith("page=") }
                ?.removePrefix("page=")
                ?.toIntOrNull()
                ?: 1
            synchronized(queries) { queries += query }
            val reply = replies(page)
            val bytes = reply.body.toByteArray()
            exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        s.start()
        server = s
        setBaseUrl("http://127.0.0.1:${s.address.port}")
    }

    /** `SidecarManager.baseUrl` 是 private，测试用反射改；传 null 复原。 */
    private fun setBaseUrl(value: String?) {
        val field = SidecarManager::class.java.getDeclaredField("baseUrl").apply { isAccessible = true }
        field.set(SidecarManager, value)
    }

    private fun params(query: String?): Map<String, String> =
        query.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
            val i = it.indexOf('=')
            if (i < 0) it to "" else it.substring(0, i) to it.substring(i + 1)
        }

    private fun playlist(id: String, name: String, listId: String = "", type: Int = 0) =
        Playlist(id = id, name = name, coverUrl = null, songCount = 0, playCount = 0, description = null, listId = listId, type = type)

    /** 假歌单条目：5 的倍数做成收藏歌单（type=1，带 list_create_gid），其余自建。 */
    private fun itemJson(id: Int): String = buildString {
        append("""{"listid":$id,"global_collection_id":"gid_$id",""")
        append(""""type":${if (id % 5 == 0) 1 else 0},"name":"歌单$id","count":1""")
        if (id % 5 == 0) append(""","list_create_gid":"origin_$id"""")
        append("}")
    }

    private fun pageJson(ids: List<Int>, total: Int? = null): String = buildString {
        append("""{"status":1,"data":{"info":""")
        append(ids.joinToString(",", "[", "]") { id -> itemJson(id) })
        if (total != null) append(""","total":$total""")
        append("}}")
    }

    /** 期望顺序：我喜欢（listid=2）→ 自建 → 收藏，同组保持给定顺序。 */
    private fun expectedOrder(ids: List<Int>): List<Int> =
        listOf(2).filter { it in ids } + ids.filter { it % 5 != 0 && it != 2 } + ids.filter { it % 5 == 0 }

    @Test
    fun `首页不带任何翻页参数 后续页只多传 page`() {
        serve { page ->
            if (page == 1) Reply(200, pageJson((1..30).toList(), 45)) else Reply(200, pageJson((31..45).toList(), 45))
        }

        assertEquals(45, KugouApi.userPlaylists().size)
        assertEquals(2, queries.size)
        val first = params(queries[0])
        val second = params(queries[1])
        assertNull(first["page"], "首页 URL 必须与旧实现一致，否则丢掉边车 2 分钟缓存")
        assertNull(first["pagesize"])
        assertNull(first["type"])
        assertEquals("2", second["page"])
        assertNull(second["pagesize"], "页大小交给服务端默认，与首页同口径")
        assertNull(second["type"])
    }

    @Test
    fun `超过 30 个时逐页拉全并按全局分组排序`() {
        serve { page ->
            when (page) {
                1 -> Reply(200, pageJson((1..30).toList(), 75))
                2 -> Reply(200, pageJson((31..60).toList(), 75))
                else -> Reply(200, pageJson((61..75).toList(), 75))
            }
        }

        val list = KugouApi.userPlaylists()

        assertEquals(75, list.size)
        assertEquals(3, queries.size, "声明总数到位即停，不多拉第 4 页")
        assertEquals(expectedOrder((1..75).toList()), list.map { it.listId.toInt() })
    }

    @Test
    fun `首页不满一页只请求一次`() {
        serve { Reply(200, pageJson((1..12).toList())) }

        assertEquals(12, KugouApi.userPlaylists().size)
        assertEquals(1, queries.size, "总数未知时首批不满一页即停")
    }

    @Test
    fun `总数未知时靠空批停`() {
        serve { page ->
            when (page) {
                1 -> Reply(200, pageJson((1..30).toList()))
                2 -> Reply(200, pageJson((31..60).toList()))
                else -> Reply(200, pageJson(emptyList()))
            }
        }

        assertEquals(60, KugouApi.userPlaylists().size)
        assertEquals(3, queries.size)
    }

    @Test
    fun `跨页重复条目去重`() {
        serve { page ->
            when (page) {
                1 -> Reply(200, pageJson((1..30).toList()))
                2 -> Reply(200, pageJson(listOf(30) + (31..59).toList()))
                else -> Reply(200, pageJson(emptyList()))
            }
        }

        val list = KugouApi.userPlaylists()

        assertEquals(expectedOrder((1..59).toList()), list.map { it.listId.toInt() })
    }

    @Test
    fun `判定用原始条数 解析失败的条目不会让首页被当成不满一页`() {
        serve { page ->
            when (page) {
                1 -> Reply(200, """{"status":1,"data":{"info":[${(1..28).joinToString(",") { itemJson(it) }},{"name":"坏条目1"},{"name":"坏条目2"}]}}""")
                2 -> Reply(200, pageJson((29..40).toList()))
                else -> Reply(200, pageJson(emptyList()))
            }
        }

        assertEquals(40, KugouApi.userPlaylists().size)
        assertEquals(3, queries.size)
    }

    // 2026-12-05 规格变更（lead 裁决，交叉复查 B-1）：上游忽略 page 参数时每页都回同一批，
    // 旧实现要打满 20 页上限才停（本用例原本把 20 次请求锁成了期望）。连发 20+ 次实测会触发
    // 酷狗频控（ArtistPaging.kt:49-52，全部返回 status=3），而首屏与长按弹层都在同步等这里
    // 返回；上游 MD3 的 loadFavoritePages 对同一接口也有这条守卫。现在「有原始条目但没带来
    // 任何新歌单」的页即停。部分重复的页仍续拉，见「跨页重复条目去重」。
    @Test
    fun `上游忽略 page 参数时第 2 页无新增即停`() {
        serve { Reply(200, pageJson((1..30).toList())) }

        val list = KugouApi.userPlaylists()

        assertEquals(30, list.size, "重复回包去重后不膨胀")
        assertEquals(2, queries.size, "第 2 页没有新歌单就停，不再打满 20 页上限")
    }

    @Test
    fun `中途某页全是重复也即停`() {
        serve { page ->
            when (page) {
                1 -> Reply(200, pageJson((1..30).toList()))
                2 -> Reply(200, pageJson((31..60).toList()))
                else -> Reply(200, pageJson((31..60).toList()))
            }
        }

        val list = KugouApi.userPlaylists()

        assertEquals(60, list.size)
        assertEquals(3, queries.size, "第 3 页全是第 2 页的重复，不再拉第 4 页")
    }

    // 2026-12-05（lead 裁决，交叉复查 B-2）：旧的触顶条件是「拉满 20 页且最后一页 rawCount > 0」，
    // 正好 20 页拉完、甚至第 20 页失败也会报「很可能还有没拉到的」。现在只有「上限确实是停下的
    // 原因」才告警。
    @Test
    fun `触顶告警只在 上限确实是停下的原因 时触发`() {
        fun hit(pages: Int, lastRaw: Int, loaded: Int, total: Int, stalled: Boolean = false) =
            userPlaylistStoppedByCap(pages, lastRaw, loaded, total, stalled)

        assertTrue(hit(20, 30, 600, 0), "拉满 20 页、最后一页仍是满页、总数未知：可能还有")
        assertTrue(hit(20, 30, 600, 1000), "拉满 20 页、仍是满页、声明总数没到位")
        assertFalse(hit(20, 30, 600, 600), "正好 20 页拉完、总数到位：不告警")
        assertFalse(hit(20, 30, 620, 600), "累计已超过声明总数：不告警")
        assertFalse(hit(20, 12, 582, 0), "最后一页不满：服务端已经给完，不告警")
        assertFalse(hit(5, 30, 150, 0), "没到上限就停（空批 / 失败 / 无新增）：不是上限的原因")
        assertFalse(hit(19, 30, 570, 0), "第 20 页失败时只算成功的 19 页：不与失败告警重复")
        assertFalse(hit(20, 30, 570, 0, stalled = true), "第 20 页无新增即停：不与无新增告警重复")
    }

    @Test
    fun `正好拉满 20 页时停在上限`() {
        serve { page -> Reply(200, pageJson((((page - 1) * 30 + 1)..(page * 30)).toList())) }

        val list = KugouApi.userPlaylists()

        assertEquals(600, list.size, "20 页 × 30 条")
        assertEquals(20, queries.size, "页数上限仍然兜底")
    }

    @Test
    fun `第 20 页失败时返回前 19 页`() {
        serve { page ->
            if (page < 20) Reply(200, pageJson((((page - 1) * 30 + 1)..(page * 30)).toList())) else Reply(500, """{"status":0}""")
        }

        val list = KugouApi.userPlaylists()

        assertEquals(570, list.size, "失败页的数据不算，前 19 页原样返回")
        assertEquals(20, queries.size)
    }

    @Test
    fun `自建歌单与收藏副本跨页不合并`() {
        val own = """{"listid":77,"global_collection_id":"P","type":0,"name":"我的歌单"}"""
        val copy = """{"listid":78,"global_collection_id":"copy_P","list_create_gid":"P","type":1,"name":"我的歌单"}"""
        serve { page ->
            when (page) {
                1 -> Reply(200, """{"status":1,"data":{"info":[${(1..29).joinToString(",") { itemJson(it) }},$own],"total":31}}""")
                2 -> Reply(200, """{"status":1,"data":{"info":[$copy],"total":31}}""")
                else -> Reply(200, pageJson(emptyList()))
            }
        }

        val list = KugouApi.userPlaylists()

        assertEquals(31, list.size, "自建的那条不能被收藏副本吞掉")
        assertEquals(2, list.count { it.name == "我的歌单" })
        assertTrue(list.any { it.name == "我的歌单" && it.isOwn })
        assertTrue(list.any { it.name == "我的歌单" && !it.isOwn })
    }

    @Test
    fun `首页失败返回空列表且需要登录语义不变`() {
        serve { Reply(502, """{"status":0,"error_code":20017}""") }

        val list = KugouApi.userPlaylists()

        assertTrue(list.isEmpty(), "首页失败维持现状：空列表")
        assertTrue(KugouApi.lastNeedsLogin, "登录态失效要继续标成需要登录")
        assertEquals(1, queries.size, "首页失败不再往后翻")

        // setter 是 private，只能用一次成功请求把 lastNeedsLogin 归位，免得串到别的测试类。
        serve { Reply(200, pageJson(emptyList())) }
        assertTrue(KugouApi.userPlaylists().isEmpty())
        assertFalse(KugouApi.lastNeedsLogin, "登录恢复后要能清掉需要登录标志")
    }

    @Test
    fun `首页服务错误返回空列表且错误原因保留`() {
        serve { Reply(500, """{"status":0,"error_code":500}""") }

        val list = KugouApi.userPlaylists()

        assertTrue(list.isEmpty())
        assertFalse(KugouApi.lastNeedsLogin)
        assertNotNull(KugouApi.lastError, "lastError 由 get 写好，这里不动")
        assertEquals(1, queries.size)
    }

    @Test
    fun `后续页失败返回已拉到的部分`() {
        serve { page ->
            if (page == 1) Reply(200, pageJson((1..30).toList(), 75)) else Reply(500, """{"status":0,"error_code":500}""")
        }

        val list = KugouApi.userPlaylists()

        assertEquals(expectedOrder((1..30).toList()), list.map { it.listId.toInt() }, "失败不是空列表：首页数据不能丢")
        assertEquals(2, queries.size, "后续页失败立即停，不再拉第 3 页")
    }

    @Test
    fun `失败页与空页可区分`() {
        serve { page -> if (page == 2) Reply(500, """{"status":0}""") else Reply(200, pageJson(emptyList(), 5)) }

        val failed = KugouApi.userPlaylistPage(2)
        assertTrue(failed.failed, "get 返回 null 必须标记失败，不能当空页")
        assertTrue(failed.items.isEmpty())
        assertEquals(0, failed.rawCount)
        assertEquals(0, failed.declaredTotal)

        val empty = KugouApi.userPlaylistPage(1)
        assertFalse(empty.failed, "服务端明确返回空列表是真空页")
        assertEquals(5, empty.declaredTotal)
    }

    @Test
    fun `单页结果携带本页原始条数与声明总数`() {
        serve {
            Reply(200, """{"status":1,"data":{"info":[${itemJson(1)},{"name":"坏条目"}],"total":5}}""")
        }

        val page = KugouApi.userPlaylistPage(1)

        assertFalse(page.failed)
        assertEquals(1, page.items.size, "解析失败的条目不进列表")
        assertEquals(2, page.rawCount, "原始条数含解析失败的条目")
        assertEquals(5, page.declaredTotal)
    }
}
