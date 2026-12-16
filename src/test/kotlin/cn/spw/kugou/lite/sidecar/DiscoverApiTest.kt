package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DiscoverApi] 五个接口的解析测试。
 *
 * 输入全部是**真实响应片段**（`JsonLite.parse` 构造），不发网络请求 ——
 * 解析逻辑必须能在离线状态下被完整断言。
 *
 * 覆盖计划里点名的三个审查重点：
 * 1. 刷歌推荐的歌曲藏在 `data.items[].song_info` 里；
 * 2. 新歌速递的 `data` 直接是数组（不是 `data.songs`）；
 * 3. 新碟上架按地区分组（`chn/eur/jpn/kor`）。
 */
class DiscoverApiTest {

    @Test
    fun `每日推荐解析 song_list`() {
        val j = JsonLite.parse(
            """{"status":1,"data":{"song_list":[
                {"songname":"夜に駆ける","hash":"AAA","author_name":"YOASOBI","timelen":261000}]}}""",
        )
        val songs = DiscoverApi.parseSongList(j, "song_list")
        assertEquals(1, songs.size)
        assertEquals("夜に駆ける", songs[0].title)
        assertEquals("AAA", songs[0].hash)
    }

    @Test
    fun `刷歌推荐解析 items 里的 song_info`() {
        val j = JsonLite.parse(
            """{"status":1,"data":{"items":[
                {"item_type":"song","song_info":{"songname":"臙脂","hash":"BBB","author_name":"重音テト"}}]}}""",
        )
        val songs = DiscoverApi.parseHomeDiscover(j)
        assertEquals(1, songs.size)
        assertEquals("臙脂", songs[0].title)
    }

    @Test
    fun `新歌速递 data 是数组时也能解析`() {
        val j = JsonLite.parse(
            """{"status":1,"data":[
                {"audio_name":"NEON HEARTBEAT","hash":"CCC","author_name":"初音ミク"}]}""",
        )
        val songs = DiscoverApi.parseTopSong(j)
        assertEquals(1, songs.size)
        assertEquals("NEON HEARTBEAT", songs[0].title)
    }

    @Test
    fun `新碟上架合并四个地区`() {
        val j = JsonLite.parse(
            """{"status":1,"data":{
                "chn":[{"albumid":1,"albumname":"华语碟","singername":"A","imgurl":"http://x/{size}/a.jpg"}],
                "jpn":[{"albumid":2,"albumname":"日语碟","singername":"B","imgurl":"http://x/{size}/b.jpg"}]}}""",
        )
        val albums = DiscoverApi.parseTopAlbum(j)
        assertEquals(2, albums.size)
        assertEquals("华语碟", albums[0].name)
        assertTrue(albums[0].coverUrl!!.contains("{size}"))
    }

    @Test
    fun `私人 FM 解析出 cur_mark`() {
        val j = JsonLite.parse(
            """{"status":1,"data":{"cur_mark":"MK1","song_list":[
                {"songname":"随机歌","hash":"DDD"}]}}""",
        )
        val batch = DiscoverApi.parseFm(j)
        assertEquals("MK1", batch.curMark)
        assertEquals("DDD", batch.songs[0].hash)
    }

    @Test
    fun `异常响应返回空列表`() {
        assertTrue(DiscoverApi.parseSongList(null, "song_list").isEmpty())
        assertTrue(DiscoverApi.parseHomeDiscover(JsonLite.parse("""{"data":{}}""")).isEmpty())
    }

    // ------------------------------------------------------------ 区块请求：失败 ≠ 空列表（2026-12-13）

    @Test
    fun `区块请求_无响应是失败并带出原因`() {
        // 以前每日推荐 / 新歌速递 / 新碟上架请求失败回空列表，发现页整块折叠、无提示无重试。
        val result = DiscoverApi.sectionResult(null, error = "网络异常", needsLogin = false) { emptyList<Song>() }
        assertTrue(result.failed)
        assertTrue(result.items.isEmpty())
        assertEquals("网络异常", result.error)
        assertFalse(result.needsLogin)
    }

    @Test
    fun `区块请求_无响应且未登录：带出登录态`() {
        val result = DiscoverApi.sectionResult(null, error = "需要登录酷狗账号", needsLogin = true) { emptyList<Song>() }
        assertTrue(result.failed)
        assertTrue(result.needsLogin)
        assertEquals("需要登录酷狗账号", result.error)
    }

    @Test
    fun `区块请求_成功但为空不是失败`() {
        val result = DiscoverApi.sectionResult(
            JsonLite.parse("""{"status":1,"data":{"song_list":[]}}"""),
            error = null,
            needsLogin = false,
        ) { DiscoverApi.parseSongList(it, "song_list") }
        assertFalse(result.failed)
        assertTrue(result.items.isEmpty())
        assertNull(result.error)
        assertFalse(result.needsLogin)
    }

    @Test
    fun `区块请求_成功时带出内容`() {
        val result = DiscoverApi.sectionResult(
            JsonLite.parse(
                """{"status":1,"data":{"song_list":[
                    {"songname":"夜に駆ける","hash":"AAA","author_name":"YOASOBI","timelen":261000}]}}""",
            ),
            error = null,
            needsLogin = false,
        ) { DiscoverApi.parseSongList(it, "song_list") }
        assertFalse(result.failed)
        assertEquals(1, result.items.size)
        assertEquals("AAA", result.items[0].hash)
    }

    @Test
    fun `区块请求_新歌速递与新碟上架走同一条规则`() {
        val topSong = DiscoverApi.sectionResult(JsonLite.parse("""{"status":1,"data":[]}"""), null, false) { DiscoverApi.parseTopSong(it) }
        assertFalse(topSong.failed)
        assertTrue(topSong.items.isEmpty())
        val topAlbum = DiscoverApi.sectionResult(JsonLite.parse("""{"status":1,"data":[]}"""), null, false) { DiscoverApi.parseTopAlbum(it) }
        assertFalse(topAlbum.failed)
        assertTrue(topAlbum.items.isEmpty())
        assertTrue(DiscoverApi.sectionResult(null, null, false) { DiscoverApi.parseTopSong(it) }.failed)
        assertTrue(DiscoverApi.sectionResult(null, null, false) { DiscoverApi.parseTopAlbum(it) }.failed)
    }

    // ------------------------------------------------------------ 刷歌推荐换一批（F39 缺陷修复 2026-11-28）

    /**
     * 换一批拿到的内容与原先相同（用户报告）的根因之一：
     * 上游 `/homediscoverrec` 没有 page/offset，唯一翻页依据是 today_play_num
     * （服务端拿它排除已推过的歌，见 rust home.rs 与 MD3 getHomeDiscover 注释）。
     * 请求参数必须带上这个游标，且随消费批次推进。
     */
    @Test
    fun `homeDiscover参数带today_play_num游标`() {
        val p = DiscoverApi.homeDiscoverParams(8)
        assertEquals("8", p["today_play_num"], "today_play_num 必须进请求参数（上游唯一翻页依据）")
        assertEquals("song", p["recall_type"])
        assertTrue(p.containsKey("pagesize"))

        val zero = DiscoverApi.homeDiscoverParams(0)
        assertEquals("0", zero["today_play_num"], "首屏从 0 开始")
    }

    /**
     * 换一批的消费计数推进（2026-11-29 口径修正）：
     * 旧口径 = current + batch.size（按上游批条数）。部分重复批会让游标跑超前
     * （MD3 kugou_provider.dart:522-524 警告），改为调用方传「新增数」。
     * 空批/整批重复新增数为 0，不推进。
     */
    @Test
    fun `换一批消费计数按新增数推进`() {
        assertEquals(3, DiscoverApi.discoverPlayNumAfter(0, 3), "游标 = 已消费 + 新增数")
        assertEquals(6, DiscoverApi.discoverPlayNumAfter(4, 2), "二刷部分重复：只推新增的 2 条")
        assertEquals(4, DiscoverApi.discoverPlayNumAfter(4, 0), "空批（失败/空态/整批重复）不推进")
    }

    /**
     * G17 持续加载补批用大页（30）：旧实现沿用首屏 pagesize=4，
     * 4 条装不满一屏，footer 常驻视口 → 进详情页立即触发、立即干涸。
     * 首屏区块展示仍用 4 条（HOME_DISCOVER_PAGE_SIZE）不变。
     */
    @Test
    fun `autoload补批参数用大页而首屏保持小页`() {
        val big = DiscoverApi.homeDiscoverParams(8, DiscoverApi.AUTOLOAD_PAGE_SIZE)
        assertEquals("30", big["pagesize"], "autoload 补批一次要 30 条")
        assertEquals("8", big["today_play_num"])

        val small = DiscoverApi.homeDiscoverParams(0)
        assertEquals("4", small["pagesize"], "首屏区块仍 4 条")
    }
}
