package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [LongaudioApi] 的纯解析测试（有声书 / 长音频，第二阶段 T-H）。
 *
 * 夹具按 MD3 真实响应形状构造，依据：
 * - kugou_models.dart L3172-3303（KugouLongAudioAlbum / KugouLongAudioAudio /
 *   _isLongAudioCanPlay 的字段与多级兜底顺序）；
 * - kugou_provider.dart L3092-3350（各端点在响应里的位置：daily 取
 *   data.list|info|albums，rank 的 data 是数组且每项含 albums[]，vip/week 取
 *   data.list|info，detail 的 data 是数组取首项，audios 的 data 是数组或
 *   data.audios|list|audio_list，album/list 取 data.data_list + data.is_end，
 *   tag/list 取 data[0].son[]，search 取 data.lists[] 且字段是 PascalCase）；
 * - 边车 sidecar/rust/src/modules/longaudio.rs 与 search_mixed.rs
 *   （纯透传，无字段加工；参数名见各 xxxParams 用例）。
 *
 * 解析必须全防御：任一字段缺失 / 类型漂移 / 条目为非对象 / data 不是预期形状，
 * 都不得抛异常，统一归一为 null / 空列表（R17 与 SongRankingApi 同口径）。
 */
class LongaudioApiTest {

    @Test
    fun `解析专辑_标准字段`() {
        val a = LongaudioApi.parseAlbum(
            JsonLite.parse("""{"album_id":"202415911","album_name":"白眉大侠","sizable_cover":"http://a/{size}.jpg","author_name":"单田芳","audio_count":320,"intro":"长篇评书","category":"评书","authors":[{"author_name":"单田芳"}]}""")
        )!!
        assertEquals("202415911", a.id)
        assertEquals("白眉大侠", a.name)
        assertEquals("http://a/{size}.jpg", a.coverTemplate)
        assertEquals("单田芳", a.author)
        assertEquals(320, a.audioCount)
        assertEquals("长篇评书", a.intro)
        assertEquals("评书", a.category)
        assertEquals(listOf("单田芳"), a.authors)
    }

    @Test
    fun `解析专辑_id与名称多级兜底`() {
        // MD3：id 取 id|album_id|albumid；name 取 name|album_name|albumname|title
        val a1 = LongaudioApi.parseAlbum(JsonLite.parse("""{"id":7,"name":"甲"}"""))!!
        assertEquals("7", a1.id)
        assertEquals("甲", a1.name)
        val a2 = LongaudioApi.parseAlbum(JsonLite.parse("""{"albumid":"88","albumname":"乙"}"""))!!
        assertEquals("88", a2.id)
        assertEquals("乙", a2.name)
        // 没有 id 的条目进不了详情页（点击无处可去），按无效条目丢弃
        assertNull(LongaudioApi.parseAlbum(JsonLite.parse("""{"title":"丙"}""")))
    }

    @Test
    fun `解析专辑_字段缺失与类型漂移不崩`() {
        val a = LongaudioApi.parseAlbum(JsonLite.parse("""{"album_id":"1","audio_count":"12","author_name":123}"""))!!
        assertEquals(12, a.audioCount)
        assertEquals("123", a.author)
        assertNull(a.coverTemplate)
        assertEquals("", a.name)
        assertNull(a.intro)
        assertNull(LongaudioApi.parseAlbum(JsonLite.parse(""""str"""")))
        assertNull(LongaudioApi.parseAlbum(JsonLite.parse("""[1,2]""")))
        assertNull(LongaudioApi.parseAlbum(null))
    }

    @Test
    fun `解析专辑_空串字段归一为null`() {
        val a = LongaudioApi.parseAlbum(JsonLite.parse("""{"album_id":"1","sizable_cover":"","intro":""}"""))!!
        assertNull(a.coverTemplate)
        assertNull(a.intro)
        assertNull(a.author)
    }

    @Test
    fun `解析专辑_封面兜底img`() {
        val a = LongaudioApi.parseAlbum(JsonLite.parse("""{"album_id":"1","img":"http://i/{size}.png"}"""))!!
        assertEquals("http://i/{size}.png", a.coverTemplate)
    }

    @Test
    fun `解析章节_标准字段`() {
        val x = LongaudioApi.parseAudio(
            JsonLite.parse("""{"hash":"H1","audio_name":"第1集","author_name":"单田芳","timelength":1865,"album_audio_id":30111,"album_id":"202415911","fail_process_128":0,"trans_param":{"union_cover":"http://c/{size}.jpg"}}""")
        )!!
        assertEquals("H1", x.hash)
        assertEquals("第1集", x.name)
        assertEquals("单田芳", x.author)
        assertEquals(1865, x.durationSec)
        assertEquals("30111", x.albumAudioId)
        assertEquals("202415911", x.albumId)
        assertTrue(x.canPlay)
        assertEquals("http://c/{size}.jpg", x.coverTemplate)
    }

    @Test
    fun `解析章节_时长多级兜底与归一化`() {
        // MD3：timelength | timelength_128 | timelength_320 | timelength_high | duration
        assertEquals(60, LongaudioApi.parseAudio(JsonLite.parse("""{"hash":"H","timelength_128":60}"""))!!.durationSec)
        assertEquals(90, LongaudioApi.parseAudio(JsonLite.parse("""{"hash":"H","duration":90}"""))!!.durationSec)
        // 毫秒归一成秒：阈值与 MD3 _normalizeDuration 一致（大于 10000 秒视为毫秒）
        assertEquals(60, LongaudioApi.parseAudio(JsonLite.parse("""{"hash":"H","timelength":60000}"""))!!.durationSec)
        // 阈值以内原样保留：有声书单章 40 分钟 = 2400 秒，不能被当成毫秒除掉
        assertEquals(2400, LongaudioApi.parseAudio(JsonLite.parse("""{"hash":"H","timelength":2400}"""))!!.durationSec)
    }

    @Test
    fun `解析章节_付费章节fail_process非0不可播`() {
        // MD3 _isLongAudioCanPlay：fail_process_128 非 0 则不可播；它缺失时才看 fail_process
        assertFalse(LongaudioApi.parseAudio(JsonLite.parse("""{"hash":"H","fail_process_128":4}"""))!!.canPlay)
        assertFalse(LongaudioApi.parseAudio(JsonLite.parse("""{"hash":"H","fail_process":32}"""))!!.canPlay)
        assertFalse(LongaudioApi.parseAudio(JsonLite.parse("""{"hash":"H","fail_process_128":"8"}"""))!!.canPlay)
        // 128 字段存在且为 0：以它为准，即使 fail_process 非 0 也可播
        assertTrue(LongaudioApi.parseAudio(JsonLite.parse("""{"hash":"H","fail_process_128":0,"fail_process":32}"""))!!.canPlay)
        assertTrue(LongaudioApi.parseAudio(JsonLite.parse("""{"hash":"H"}"""))!!.canPlay)
    }

    @Test
    fun `解析章节_没有hash时保留album_audio_id`() {
        val x = LongaudioApi.parseAudio(JsonLite.parse("""{"audio_name":"第2集","album_audio_id":42}"""))!!
        assertEquals("", x.hash)
        assertEquals("42", x.albumAudioId)
        assertEquals("第3集", LongaudioApi.parseAudio(JsonLite.parse("""{"filename":"第3集","hash":"H"}"""))!!.name)
        assertNull(LongaudioApi.parseAudio(JsonLite.parse(""""x"""")))
        assertNull(LongaudioApi.parseAudio(null))
    }

    @Test
    fun `解析章节_类型漂移不崩`() {
        val x = LongaudioApi.parseAudio(JsonLite.parse("""{"hash":123,"timelength":"70","album_audio_id":"9","author_name":5}"""))!!
        assertEquals("123", x.hash)
        assertEquals(70, x.durationSec)
        assertEquals("5", x.author)
    }

    @Test
    fun `toSong_关键字段不丢`() {
        val x = LongaudioApi.parseAudio(
            JsonLite.parse("""{"hash":"H1","audio_name":"第1集","author_name":"单田芳","timelength":1865,"album_audio_id":30111,"album_id":"202415911","fail_process_128":0}""")
        )!!
        val s = x.toSong(albumName = "白眉大侠", albumCover = "http://a/{size}.jpg")
        assertEquals("H1", s.hash)
        assertEquals("30111", s.albumAudioId)
        assertEquals("第1集", s.title)
        assertEquals("单田芳", s.singer)
        assertEquals(1865, s.durationSec)
        assertEquals("202415911", s.albumId)
        assertEquals("白眉大侠", s.albumName)
        assertEquals("http://a/{size}.jpg", s.imageUrl)
        assertTrue(s.canStream)
        assertEquals("hash=H1", s.streamQuery)
    }

    @Test
    fun `toSong_无专辑封面时用章节自己的封面`() {
        val x = LongaudioApi.parseAudio(JsonLite.parse("""{"hash":"H1","audio_name":"第1集","trans_param":{"union_cover":"http://c/{size}.jpg"}}"""))!!
        assertEquals("http://c/{size}.jpg", x.toSong().imageUrl)
        assertEquals("http://a/{size}.jpg", x.toSong(albumCover = "http://a/{size}.jpg").imageUrl)
    }

    @Test
    fun `toSong_没有取流键时canStream为false`() {
        val x = LongaudioApi.LongaudioAudio(hash = "", name = "x", author = "", durationSec = 0, coverTemplate = null, albumAudioId = "", albumId = "", canPlay = true)
        assertFalse(x.toSong().canStream)
        assertEquals("", x.toSong().streamQuery)
    }

    @Test
    fun `每日推荐_data是对象取list`() {
        val r = LongaudioApi.parseDaily(
            JsonLite.parse("""{"status":1,"data":{"list":[{"album_id":"1","album_name":"甲"},{"album_id":"2","album_name":"乙"}]}}""")
        )
        assertEquals(listOf("1", "2"), r.items.map { it.id })
        assertFalse(r.failed)
    }

    @Test
    fun `每日推荐_兜底info与albums_及根对象直接给列表`() {
        assertEquals(1, LongaudioApi.parseDaily(JsonLite.parse("""{"data":{"info":[{"album_id":"1"}]}}""")).items.size)
        assertEquals(1, LongaudioApi.parseDaily(JsonLite.parse("""{"data":{"albums":[{"album_id":"1"}]}}""")).items.size)
        assertEquals(1, LongaudioApi.parseDaily(JsonLite.parse("""{"list":[{"album_id":"1"}]}""")).items.size)
    }

    @Test
    fun `每日推荐_空列表不标失败_根为null标失败`() {
        val empty = LongaudioApi.parseDaily(JsonLite.parse("""{"status":1,"data":{"list":[]}}"""))
        assertTrue(empty.items.isEmpty())
        assertFalse(empty.failed)
        assertTrue(LongaudioApi.parseDaily(null).failed)
    }

    @Test
    fun `排行榜推荐_data是数组每项含albums`() {
        val r = LongaudioApi.parseRank(
            JsonLite.parse("""{"data":[{"rank_name":"热销榜","albums":[{"album_id":"1"},{"album_id":"2"}]},{"albums":[{"album_id":"3"}]},{"no":1}]}""")
        )
        assertEquals(listOf("1", "2", "3"), r.items.map { it.id })
    }

    @Test
    fun `排行榜推荐_data是对象时兜底list或info`() {
        assertEquals(2, LongaudioApi.parseRank(JsonLite.parse("""{"data":{"list":[{"album_id":"1"},{"album_id":"2"}]}}""")).items.size)
        assertEquals(1, LongaudioApi.parseRank(JsonLite.parse("""{"data":{"info":[{"album_id":"1"}]}}""")).items.size)
        assertTrue(LongaudioApi.parseRank(JsonLite.parse("""{"data":{"other":[]}}""")).items.isEmpty())
    }

    @Test
    fun `VIP与每周推荐_data是对象取list或info_根无data时用根本身`() {
        assertEquals(2, LongaudioApi.parseVip(JsonLite.parse("""{"data":{"list":[{"album_id":"1"},{"album_id":"2"}]}}""")).items.size)
        assertEquals(1, LongaudioApi.parseVip(JsonLite.parse("""{"data":{"info":[{"album_id":"1"}]}}""")).items.size)
        assertEquals(1, LongaudioApi.parseVip(JsonLite.parse("""{"list":[{"album_id":"1"}]}""")).items.size)
        assertEquals(1, LongaudioApi.parseWeek(JsonLite.parse("""{"data":{"list":[{"album_id":"1"}]}}""")).items.size)
        assertEquals(1, LongaudioApi.parseWeek(JsonLite.parse("""{"data":{"info":[{"album_id":"1"}]}}""")).items.size)
        assertEquals(1, LongaudioApi.parseWeek(JsonLite.parse("""{"list":[{"album_id":"1"}]}""")).items.size)
    }

    @Test
    fun `推荐区块_条目脏数据被跳过_根为null标失败`() {
        assertEquals(listOf("9"), LongaudioApi.parseRank(JsonLite.parse("""{"data":[{"albums":["x",null,{"album_id":"9"},"",3]}]}""")).items.map { it.id })
        assertTrue(LongaudioApi.parseVip(null).failed)
        assertTrue(LongaudioApi.parseWeek(null).failed)
        assertTrue(LongaudioApi.parseRank(null).failed)
    }

    @Test
    fun `标签列表_取data0的son_保持上游顺序`() {
        val tags = LongaudioApi.parseTagList(
            JsonLite.parse("""{"status":1,"data":[{"tag_id":906,"tag_name":"有声小说","channel":2,"son":[{"tag_id":1097,"tag_name":"玄幻异界","sort":1},{"tag_id":1098,"tag_name":"都市","sort":2}]}]}""")
        )
        assertEquals(2, tags.size)
        assertEquals(1097, tags[0].tagId)
        assertEquals("玄幻异界", tags[0].name)
        assertEquals(1098, tags[1].tagId)
        assertEquals("都市", tags[1].name)
    }

    @Test
    fun `标签列表_缺son或data非数组回空_条目脏数据跳过`() {
        assertTrue(LongaudioApi.parseTagList(JsonLite.parse("""{"data":[{"tag_id":906}]}""")).isEmpty())
        assertTrue(LongaudioApi.parseTagList(JsonLite.parse("""{"data":{"son":[]}}""")).isEmpty())
        assertEquals(5, LongaudioApi.parseTagList(JsonLite.parse("""{"data":[{"son":["x",{"tag_id":"abc"},{"tag_name":"无名"},{"tag_id":"5","tag_name":"名"}]}]}""")).single().tagId)
        assertTrue(LongaudioApi.parseTagList(null).isEmpty())
    }

    @Test
    fun `标签列表_data是对象时兜底取其son`() {
        // 防御：上游把 data 从数组改成对象（历史常态），仍能取出标签
        val tags = LongaudioApi.parseTagList(JsonLite.parse("""{"data":{"son":[{"tag_id":7,"tag_name":" x "}]}}"""))
        assertEquals(listOf(7), tags.map { it.tagId })
        assertEquals("x", tags[0].name)
    }

    @Test
    fun `专辑列表_data_list加is_end`() {
        val p = LongaudioApi.parseAlbumList(
            JsonLite.parse("""{"status":1,"data":{"data_list":[{"album_id":"1"},{"album_id":"2"}],"is_end":1}}""")
        )
        assertEquals(listOf("1", "2"), p.items.map { it.id })
        assertTrue(p.isEnd)
    }

    @Test
    fun `专辑列表_is_end缺失或非1表示还有下一页`() {
        assertFalse(LongaudioApi.parseAlbumList(JsonLite.parse("""{"data":{"data_list":[{"album_id":"1"}]}}""")).isEnd)
        assertFalse(LongaudioApi.parseAlbumList(JsonLite.parse("""{"data":{"data_list":[{"album_id":"1"}],"is_end":0}}""")).isEnd)
        assertFalse(LongaudioApi.parseAlbumList(JsonLite.parse("""{"data":{"data_list":[{"album_id":"1"}],"is_end":"0"}}""")).isEnd)
        assertFalse(LongaudioApi.parseAlbumList(JsonLite.parse("""{"data":{"data_list":[{"album_id":"1"}],"is_end":null}}""")).isEnd)
        // 空页即使 is_end 不是 1 也判到底：否则上游漏发 is_end 时会对空列表无限翻页
        assertTrue(LongaudioApi.parseAlbumList(JsonLite.parse("""{"data":{"data_list":[],"is_end":0}}""")).isEnd)
    }

    @Test
    fun `专辑列表_空页标到底`() {
        assertTrue(LongaudioApi.parseAlbumList(JsonLite.parse("""{"data":{"data_list":[]}}""")).isEnd)
    }

    @Test
    fun `专辑列表_无data或data_list缺失标失败`() {
        assertTrue(LongaudioApi.parseAlbumList(null).failed)
        assertTrue(LongaudioApi.parseAlbumList(JsonLite.parse("""{"status":0}""")).failed)
        assertTrue(LongaudioApi.parseAlbumList(JsonLite.parse("""{"data":{"other":[]}}""")).failed)
        assertTrue(LongaudioApi.parseAlbumList(JsonLite.parse("""{"data":[1,2]}""")).failed)
    }

    @Test
    fun `专辑详情_data是数组取首项`() {
        val a = LongaudioApi.parseAlbumDetail(
            JsonLite.parse("""{"status":1,"data":[{"album_id":"202415911","album_name":"白眉大侠","intro":"简介","author_name":"单田芳","audio_count":320}]}""")
        )!!
        assertEquals("202415911", a.id)
        assertEquals("白眉大侠", a.name)
        assertEquals("简介", a.intro)
        assertEquals(320, a.audioCount)
    }

    @Test
    fun `专辑详情_空数组_非数组_根为null回null`() {
        assertNull(LongaudioApi.parseAlbumDetail(JsonLite.parse("""{"data":[]}""")))
        assertNull(LongaudioApi.parseAlbumDetail(JsonLite.parse("""{"data":{"x":1}}""")))
        assertNull(LongaudioApi.parseAlbumDetail(null))
    }

    @Test
    fun `章节列表_data是数组`() {
        val p = LongaudioApi.parseAudios(
            JsonLite.parse("""{"status":1,"data":[{"hash":"H1"},{"hash":"H2"},{"audio_name":"无键"}]}"""),
            pageSize = 30,
        )
        assertEquals(listOf("H1", "H2"), p.audios.map { it.hash })
        assertEquals(3, p.rawCount)
        assertFalse(p.hasMore)
    }

    @Test
    fun `章节列表_满页则有下一页_分页边界`() {
        val items = (1..30).joinToString(",") { """{"hash":"H$it"}""" }
        val full = LongaudioApi.parseAudios(JsonLite.parse("""{"data":[$items]}"""), pageSize = 30)
        assertTrue(full.hasMore)
        assertEquals(30, full.rawCount)
        val over = LongaudioApi.parseAudios(JsonLite.parse("""{"data":[$items,{"hash":"H31"}]}"""), pageSize = 30)
        assertTrue(over.hasMore)
        assertEquals(31, over.rawCount)
        assertFalse(LongaudioApi.parseAudios(JsonLite.parse("""{"data":[$items]}"""), pageSize = 50).hasMore)
    }

    @Test
    fun `章节列表_data是对象时兜底audios_list_audio_list`() {
        assertEquals(1, LongaudioApi.parseAudios(JsonLite.parse("""{"data":{"audios":[{"hash":"H1"}]}}"""), 30).audios.size)
        assertEquals(1, LongaudioApi.parseAudios(JsonLite.parse("""{"data":{"list":[{"hash":"H1"}]}}"""), 30).audios.size)
        assertEquals(1, LongaudioApi.parseAudios(JsonLite.parse("""{"data":{"audio_list":[{"hash":"H1"}]}}"""), 30).audios.size)
    }

    @Test
    fun `章节列表_满页但全是付费或脏条目_仍按原始条数判下一页`() {
        // 分页判据用原始条数（含被过滤的付费 / 无效条目），否则本页全是付费章节会被误判成到底
        val p = LongaudioApi.parseAudios(
            JsonLite.parse("""{"data":[{"hash":"P1","fail_process_128":4},{"hash":"P2","fail_process":32},{"audio_name":"无键"}]}"""),
            pageSize = 3,
        )
        // 付费章节保留在 audios 里（canPlay=false，由页面层过滤并统计隐藏数），无键条目才丢
        assertEquals(2, p.audios.size)
        assertTrue(p.audios.all { !it.canPlay })
        assertEquals(3, p.rawCount)
        assertTrue(p.hasMore)
    }

    @Test
    fun `章节列表_无data标失败`() {
        assertTrue(LongaudioApi.parseAudios(null, 30).failed)
        assertTrue(LongaudioApi.parseAudios(JsonLite.parse("""{"status":0}"""), 30).failed)
        assertTrue(LongaudioApi.parseAudios(JsonLite.parse("""{"data":{"other":[]}}"""), 30).failed)
    }

    @Test
    fun `章节列表_空页标到底`() {
        val p = LongaudioApi.parseAudios(JsonLite.parse("""{"data":[]}"""), 30)
        assertFalse(p.hasMore)
        assertTrue(p.audios.isEmpty())
        assertFalse(p.failed)
    }

    @Test
    fun `搜索_data的lists按AlbumID去重成专辑`() {
        val r = LongaudioApi.parseSearch(
            JsonLite.parse("""{"status":1,"data":{"lists":[{"AlbumID":"202415911","AlbumName":"白眉<em>大侠</em>","SingerName":"单田芳","Image":"http://i/{size}.jpg","FileHash":"H1"},{"AlbumID":"202415911","AlbumName":"白眉<em>大侠</em>","FileHash":"H2"},{"AlbumID":"300","AlbumName":"隋唐演义","SingerName":"田连元","trans_param":{"union_cover":"http://u/{size}.jpg"}}]}}""")
        )
        assertEquals(listOf("202415911", "300"), r.items.map { it.id })
        assertEquals("白眉大侠", r.items[0].name)
        assertEquals("单田芳", r.items[0].author)
        assertEquals("http://i/{size}.jpg", r.items[0].coverTemplate)
        assertEquals("隋唐演义", r.items[1].name)
        assertEquals("http://u/{size}.jpg", r.items[1].coverTemplate)
    }

    @Test
    fun `搜索_条目没有AlbumID或AlbumName时跳过`() {
        val r = LongaudioApi.parseSearch(JsonLite.parse("""{"data":{"lists":[{"AlbumName":"无id"},{"AlbumID":"5"},"x",null,{"AlbumID":"6","AlbumName":""}]}}"""))
        assertTrue(r.items.isEmpty())
    }

    @Test
    fun `搜索_无lists不标失败_根为null标失败`() {
        val r = LongaudioApi.parseSearch(JsonLite.parse("""{"status":1,"data":{}}"""))
        assertTrue(r.items.isEmpty())
        assertFalse(r.failed)
        assertTrue(LongaudioApi.parseSearch(null).failed)
    }

    @Test
    fun `专辑列表参数_与边车q_num口径一致`() {
        val p = LongaudioApi.albumListParams(tagId = 1097, page = 2, pageSize = 30, sort = 1, gender = 2, status = 1)
        assertEquals("1097", p["tag_id"])
        assertEquals("2", p["page"])
        assertEquals("30", p["page_size"])
        assertEquals("1", p["sort"])
        assertEquals("2", p["gender"])
        assertEquals("1", p["status"])
    }

    @Test
    fun `章节列表参数`() {
        val p = LongaudioApi.audiosParams(albumId = "202415911", page = 3, pageSize = 30)
        assertEquals("202415911", p["album_id"])
        assertEquals("3", p["page"])
        assertEquals("30", p["pagesize"])
    }

    @Test
    fun `详情参数`() {
        assertEquals(mapOf("album_id" to "202415911"), LongaudioApi.detailParams("202415911"))
    }

    @Test
    fun `搜索参数`() {
        val p = LongaudioApi.searchParams(keyword = "白眉大侠", page = 2, pageSize = 10)
        assertEquals("白眉大侠", p["keyword"])
        assertEquals("2", p["page"])
        assertEquals("10", p["pagesize"])
    }

    @Test
    fun `入参为空时直接回失败不触网`() {
        // 空专辑 id / 空关键词：不向边车发请求（发也是废请求），直接回失败
        assertTrue(LongaudioApi.fetchAlbumDetail("").failed)
        assertTrue(LongaudioApi.fetchAlbumAudios("   ").failed)
        assertTrue(LongaudioApi.search("").failed)
    }

}
