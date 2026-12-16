package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ExploreApi] 纯解析测试 —— 样例 JSON 逐字来自 2026-11-07 实测
 * （规格附录字段矩阵）。分组用相对时间戳，任何时区跑都成立。
 */
class ExploreApiTest {

    // ------------------------------------------------------------ 播放历史

    @Test
    fun `播放历史解析_按ot降序分日期组`() {
        // 以「今天正午」为锚点：任何时刻跑都稳定落在同一天，不会因凌晨跨天 flake
        val zone = java.time.ZoneId.systemDefault()
        val anchor = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toEpochSecond()
        val today = anchor
        val todayEarlier = anchor - 3600          // 今天 11:00
        val yesterday = anchor - 86_400           // 昨天 12:00
        val root = JsonLite.parse(
            """{"status":1,"data":{"has_more":1,"songs":[
                {"ot":$todayEarlier,"info":{"name":"分かっちゃいないね","singername":"花譜","hash":"H3","cover":"http://x/{size}/3.jpg","timelen":208000,"mixsongid":3,"album_id":300}},
                {"ot":$yesterday,"info":{"name":"夜に駆ける","singername":"YOASOBI","hash":"H2","cover":"http://x/{size}/2.jpg","timelen":251000,"mixsongid":2,"album_id":200}},
                {"ot":$today,"info":{"name":"魔法使いと振り子時計","singername":"しゃろう","hash":"H1","cover":"http://x/{size}/1.jpg","timelen":281000,"mixsongid":63968379,"album_id":100}}]}}""",
        )
        val days = ExploreApi.parseHistory(root)
        assertEquals(2, days.size)                       // 今天 + 昨天
        assertEquals(2, days[0].songs.size)              // 今天两条
        assertEquals("魔法使いと振り子時計", days[0].songs[0].title)   // 组内 ot 降序（输入是乱序）
        assertEquals("分かっちゃいないね", days[0].songs[1].title)
        assertEquals("夜に駆ける", days[1].songs[0].title)            // 昨天一组
        assertEquals("H1", days[0].songs[0].hash)
        assertEquals(281, days[0].songs[0].durationSec)  // timelen ms → 秒
        assertEquals("63968379", days[0].songs[0].mixSongId)
        assertEquals("今天", days[0].label)
        assertEquals("昨天", days[1].label)
    }

    @Test
    fun `播放历史解析_hasmore与null回空`() {
        val root = JsonLite.parse("""{"status":1,"data":{"has_more":0,"songs":[]}}""")
        assertTrue(ExploreApi.parseHistory(root).isEmpty())
        assertTrue(ExploreApi.parseHistory(null).isEmpty())
    }

    // ------------------------------------------------------------ 播放历史：游标翻页（bp）

    /** 最小可用的 [Song]（只关心 hash / album_audio_id 身份）。 */
    private fun songOf(hash: String, albumAudioId: String = "") = Song(
        fileName = hash,
        title = hash,
        singer = "",
        hash = hash,
        durationSec = 0,
        imageUrl = null,
        fileSize = 0,
        payType = 0,
        albumName = null,
        albumAudioId = albumAudioId,
    )

    @Test
    fun `游标提取_data内优先且四键按序`() {
        // 四个键同时存在：只认最靠前的 bp
        assertEquals("D_BP", ExploreApi.historyNextBp(JsonLite.parse(
            """{"bp":"TOP_BP","data":{"bp":"D_BP","next_bp":"D_NEXT","nextBp":"D_CAMEL","cursor":"D_CUR","songs":[]}}""",
        )))
        // 前面的键为空 / "0" / 缺失时顺延到下一个键
        assertEquals("D_NEXT", ExploreApi.historyNextBp(JsonLite.parse("""{"data":{"bp":"","next_bp":"D_NEXT"}}""")))
        assertEquals("D_CAMEL", ExploreApi.historyNextBp(JsonLite.parse("""{"data":{"bp":"0","next_bp":null,"nextBp":"D_CAMEL"}}""")))
        assertEquals("D_CUR", ExploreApi.historyNextBp(JsonLite.parse("""{"data":{"nextBp":"0","cursor":"D_CUR"}}""")))
    }

    @Test
    fun `游标提取_data内没有才看顶层`() {
        assertEquals("TOP_BP", ExploreApi.historyNextBp(JsonLite.parse("""{"bp":"TOP_BP","data":{"bp":"","next_bp":"0","songs":[]}}""")))
        assertEquals("TOP_CURSOR", ExploreApi.historyNextBp(JsonLite.parse("""{"cursor":"TOP_CURSOR","data":null}""")))
        assertEquals("TOP_NEXT", ExploreApi.historyNextBp(JsonLite.parse("""{"next_bp":"TOP_NEXT","data":"oops"}""")))
        // data 内有值时顶层不抢
        assertEquals("D_CUR", ExploreApi.historyNextBp(JsonLite.parse("""{"bp":"TOP_BP","data":{"cursor":"D_CUR"}}""")))
    }

    @Test
    fun `游标提取_空串与0等于没有下一页`() {
        assertNull(ExploreApi.historyNextBp(JsonLite.parse(
            """{"bp":"0","data":{"bp":"","next_bp":"0","nextBp":0,"cursor":"  "}}""",
        )))
        assertNull(ExploreApi.historyNextBp(JsonLite.parse("""{"bp":0}""")))
    }

    @Test
    fun `游标提取_全缺失或结构异常回null`() {
        // has_more=1 但没有游标键：没有游标就无从翻，不能凭 has_more 判「还有」
        assertNull(ExploreApi.historyNextBp(JsonLite.parse("""{"status":1,"data":{"has_more":1,"songs":[]}}""")))
        assertNull(ExploreApi.historyNextBp(JsonLite.parse("""{"data":[]}""")))
        assertNull(ExploreApi.historyNextBp(JsonLite.parse("""[1,2]""")))
        assertNull(ExploreApi.historyNextBp(null))
    }

    @Test
    fun `游标提取_数字游标不带小数点`() {
        // JsonLite 把整数解析成 Double：211417224 直接 toString 会成 2.11417224E8，回传就废了
        assertEquals("211417224", ExploreApi.historyNextBp(JsonLite.parse("""{"data":{"bp":211417224}}""")))
    }

    @Test
    fun `单页解析_条目按ot降序并带下一页游标`() {
        val page = ExploreApi.parseHistoryPage(JsonLite.parse(
            """{"status":1,"data":{"has_more":1,"bp":"NEXT","songs":[
                {"ot":200,"info":{"name":"B","singername":"乙","hash":"HB","timelen":1000}},
                {"ot":300,"info":{"name":"C","singername":"丙","hash":"HC"}},
                {"ot":100,"info":{"name":"A","singername":"甲","hash":"HA"}},
                {"ot":0,"info":{"name":"脏：ot非法","hash":"HX"}},
                {"ot":50}]}}""",
        ))
        assertFalse(page.failed)
        assertEquals("NEXT", page.nextBp)
        assertEquals(listOf(300L, 200L, 100L), page.entries.map { it.ot })
        assertEquals(listOf("C", "B", "A"), page.entries.map { it.song.title })
        assertEquals("HA", page.entries[2].song.hash)
        assertEquals(1, page.entries[1].song.durationSec)   // timelen 毫秒 → 秒
    }

    @Test
    fun `单页解析_无响应是失败页不是空页`() {
        // getRaw 回 null（网络 / 边车 / 登录态）≠ 服务端明确回了空列表：
        // 前者要保留旧数据等重试，后者才判到底 —— 两者不能混
        val failed = ExploreApi.parseHistoryPage(null)
        assertTrue(failed.failed)
        assertTrue(failed.entries.isEmpty())
        assertNull(failed.nextBp)

        val empty = ExploreApi.parseHistoryPage(JsonLite.parse("""{"status":1,"data":{"has_more":0,"songs":[]}}"""))
        assertFalse(empty.failed)
        assertTrue(empty.entries.isEmpty())
        assertNull(empty.nextBp)
    }

    @Test
    fun `单页解析_空页即使带游标也判到底`() {
        // 服务端可能回「空列表 + 非零游标」：空页是到底的唯一无条件信号（与 ArtistPaging /
        // FavoritePaging 的「空批即停」同口径，上游 MD3 也有这条守卫）。照搬游标的话，
        // 触底自动翻页会无人值守地连打到页数上限
        val empty = ExploreApi.parseHistoryPage(JsonLite.parse("""{"data":{"songs":[],"bp":"X"}}"""))
        assertFalse(empty.failed)
        assertTrue(empty.entries.isEmpty())
        assertNull(empty.nextBp)

        // 「空」按解析后的条目算：整页都是脏条目（ot 非法 / 没有 info）同样判到底
        val dirty = ExploreApi.parseHistoryPage(JsonLite.parse(
            """{"data":{"songs":[{"ot":0,"info":{"name":"脏：ot非法","hash":"HX"}},"没有info"],"bp":"Y"}}""",
        ))
        assertFalse(dirty.failed)
        assertTrue(dirty.entries.isEmpty())
        assertNull(dirty.nextBp)
    }

    @Test
    fun `分组_条目乱序时整体按ot降序再按本地日期分组`() {
        // 以「今天正午」为锚点，任何时刻 / 时区跑都稳定
        val zone = java.time.ZoneId.systemDefault()
        val noon = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toEpochSecond()
        fun e(ot: Long, hash: String) = ExploreApi.HistoryEntry(ot, songOf(hash))

        val days = ExploreApi.groupHistoryDays(listOf(
            e(noon - 86_400, "Y"),    // 昨天 12:00
            e(noon, "T2"),            // 今天 12:00
            e(noon - 3600, "T1"),     // 今天 11:00
        ))
        assertEquals(listOf("今天", "昨天"), days.map { it.label })
        assertEquals(listOf("T2", "T1"), days[0].songs.map { it.hash })   // 组内 ot 降序
        assertEquals(listOf("Y"), days[1].songs.map { it.hash })
        assertTrue(ExploreApi.groupHistoryDays(emptyList()).isEmpty())
    }

    // ------------------------------------------------------------ 歌手详情/专辑/关注

    @Test
    fun `歌手详情解析_含数字概览与user_status`() {
        val root = JsonLite.parse(
            """{"status":1,"data":{"author_name":"初音ミク","author_id":"83837",
                "sizable_avatar":"http://singerimg.kugou.com/uploadpic/softhead/{size}/x.jpg",
                "album_count":10186,"song_count":300,"mv_count":1844,"fansnums":2809093,
                "user_status":0,"intro":"虚拟歌手"}}""",
        )
        val d = ExploreApi.parseArtistDetail(root)!!
        assertEquals("初音ミク", d.name)
        assertEquals("83837", d.id)
        assertTrue(d.avatarUrl!!.contains("{size}"))
        assertEquals(10186, d.albumCount)
        assertEquals(2809093L, d.fansNums)
        assertEquals(0, d.userStatus)
    }

    @Test
    fun `歌手详情解析_null回null`() {
        assertEquals(null, ExploreApi.parseArtistDetail(null))
    }

    @Test
    fun `歌手专辑解析_复用AlbumBrief`() {
        val root = JsonLite.parse(
            """{"total":10186,"error_code":0,"data":[
                {"album_name":"Blue","author_name":"Hana、初音ミク",
                 "sizable_cover":"http://imge.kugou.com/stdmusic/{size}/x.jpg"}]}""",
        )
        val page = ExploreApi.parseArtistAlbums(root)
        assertEquals(10186, page.total)
        assertEquals("Blue", page.items[0].name)
        assertEquals("Hana、初音ミク", page.items[0].artist)
    }

    // ------------------------------------------------------------ 歌手专辑：失败 ≠ 空页（2026-12-13）

    @Test
    fun `歌手专辑解析_无响应是失败页不是空页`() {
        // 以前无响应回 failed=false 的空页，歌手页「专辑」首屏接口失败被显示成「该歌手暂无专辑」。
        val failed = ExploreApi.parseArtistAlbums(null)
        assertTrue(failed.failed)
        assertTrue(failed.items.isEmpty())
    }

    @Test
    fun `歌手专辑解析_成功但为空不是失败`() {
        val empty = ExploreApi.parseArtistAlbums(JsonLite.parse("""{"total":0,"error_code":0,"data":[]}"""))
        assertFalse(empty.failed)
        assertTrue(empty.items.isEmpty())
    }

    @Test
    fun `歌手专辑解析_成功带内容时不是失败`() {
        val root = JsonLite.parse(
            """{"total":1,"error_code":0,"data":[
                {"album_name":"Blue","author_name":"Hana","sizable_cover":"http://imge.kugou.com/stdmusic/{size}/x.jpg"}]}""",
        )
        val page = ExploreApi.parseArtistAlbums(root)
        assertFalse(page.failed)
        assertEquals(1, page.items.size)
    }

    // ------------------------------------------------------------ 每日推荐历史 / 风格推荐

    @Test
    fun `每日推荐历史解析_日期与歌单`() {
        val root = JsonLite.parse(
            """{"data":{"lists":[
                {"date":"20261106","history_title":"2026.11.06 推荐歌单",
                 "song_list":[{"songname":"情一动心就痛","hash":"H4","author_name":"海生",
                               "album_name":"情一动心就痛","sizable_cover":"http://x/{size}/a.jpg",
                               "time_length":232,"album_audio_id":61682972,"mixsongid":61682972}]},
                {"date":"20261105","history_title":"2026.11.05 推荐歌单","song_list":[]}]}}""",
        )
        val days = ExploreApi.parseEverydayHistory(root)
        assertEquals(2, days.size)
        assertEquals("20261106", days[0].dateKey)
        assertEquals("2026.11.06 推荐歌单", days[0].title)
        assertEquals(1, days[0].songs.size)
        assertEquals("情一动心就痛", days[0].songs[0].title)
        assertEquals(232, days[0].songs[0].durationSec)   // time_length 秒，不除 1000
    }

    @Test
    fun `风格推荐解析_复用Song且time_length为秒`() {
        val root = JsonLite.parse(
            """{"data":{"title":"华语流行","tagids":"S14","song_list":[
                {"songname":"你听得到","hash":"D7F42691CB6134BA8AA247F0A1DBD060","author_name":"周杰伦",
                 "album_name":"叶惠美","sizable_cover":"http://x/{size}/b.jpg","time_length":254,
                 "album_audio_id":966846,"mixsongid":123}]}}""",
        )
        val songs = ExploreApi.parseStyleRecommend(root)
        assertEquals(1, songs.size)
        assertEquals("你听得到", songs[0].title)
        assertEquals("D7F42691CB6134BA8AA247F0A1DBD060", songs[0].hash)
        assertEquals(254, songs[0].durationSec)
        assertEquals("966846", songs[0].albumAudioId)
    }
}
