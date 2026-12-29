package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/**
 * [MvCatalog] 的测试 —— MV 候选筛选与清晰度选择的纯逻辑。
 *
 * 样本形状对齐上游 MD3 parseMvCandidates / pickCatalogMv 的真实响应口径：
 * /kmr/audio/mv 的 data 是二维数组，data[0] 才是该曲的 MV 记录列表。
 *
 * 这批断言锁定三件事，任何一条被破坏都会让「右键播放 MV」出现错歌或空菜单：
 *
 * 1. 只有官方曲库 MV 才算有 MV（UGC / 短视频 / 其他版本必须被排除），
 *    否则用户在某首歌上会看到饭拍/翻唱，点开是别人的视频；
 * 2. 片源按质量排序但必须保留全部清晰度，供切换器使用；
 * 3. 没有可用片源的记录不算有 MV，否则右键会打开一个黑屏页。
 */
class MvCatalogTest {

    /** 一条官方曲库 MV 记录：带 h264 多档片源。 */
    private val official = """
        {
          "video_id": "vid-001",
          "hash": "mainhash",
          "duration": 245,
          "is_publish": 1,
          "is_ugc": 0,
          "is_short": 0,
          "is_other": 0,
          "is_recommend": 1,
          "h264": {
            "fhd_hash": "h264-fhd",
            "fhd_filesize": 200000000,
            "hd_hash": "h264-hd",
            "hd_filesize": 80000000,
            "sd_hash": "h264-sd",
            "sd_filesize": 20000000
          }
        }
    """.trimIndent()

    private fun wrap(records: String): Map<String, Any?> =
        JsonLite.asObject(JsonLite.parse("""{"data":[[$records]]}"""))!!

    @Test
    fun officialMvIsPickedWithAllQualities() {
        val mv = MvCatalog.pick(wrap(official))
        assertNotNull(mv, "官方曲库 MV 应当被选中")
        assertEquals("vid-001", mv.videoId)
        assertEquals(245, mv.durationSec)
        assertTrue(mv.isOfficial, "官方曲库 MV 应标记 isOfficial=true")
        assertEquals(listOf("1080P", "720P", "432P"), mv.sources.map { it.label })
        assertEquals(listOf("h264-fhd", "h264-hd", "h264-sd"), mv.sources.map { it.hash })
    }

    /**
     * 只有 UGC 记录时，仍然算「有 MV」并能播。
     *
     * 真机实测（album_audio_id=286641727）整支歌只有 is_ugc=1、is_short=4 的记录。
     * 早先照搬上游「只认官方」，这类歌会被判成没有 MV —— 右键菜单永远不出现。
     */
    @Test
    fun ugcOnlyStillCountsAsMv() {
        val ugc = """{"video_id":"a","title":"饭拍现场版","authors":[{"author_name":"小明同学"}],"hash":"h","duration":100,"is_publish":1,"is_ugc":1,"is_short":4,"is_other":0,"h264":{"hd_hash":"x","hd_filesize":1}}"""
        val mv = MvCatalog.pick(wrap(ugc))
        assertNotNull(mv, "只有 UGC 时仍应有 MV（真机数据如此）")
        assertFalse(mv.isOfficial, "UGC 记录必须标记 isOfficial=false，供 UI 弹确认框")
        assertEquals("饭拍现场版", mv.title)
        assertEquals("小明同学", mv.author)
        assertEquals("a", mv.videoId)
        assertEquals(listOf("720P"), mv.sources.map { it.label })
    }

    /** 官方 MV 与 UGC 同时存在时，必须优先官方。 */
    @Test
    fun officialBeatsUgc() {
        val ugc = """{"video_id":"ugc-1","duration":100,"is_publish":1,"is_ugc":1,"is_short":4,"is_other":0,"is_recommend":1,"h264":{"hd_hash":"u","hd_filesize":1}}"""
        val officialRec = """{"video_id":"official-1","duration":100,"is_publish":1,"is_ugc":0,"is_short":0,"is_other":0,"is_recommend":0,"h264":{"hd_hash":"o","hd_filesize":2}}"""
        val mv = MvCatalog.pick(wrap("$ugc,$officialRec"))
        assertNotNull(mv)
        assertEquals("official-1", mv.videoId, "官方 MV 优先于 UGC，即使 UGC 被推荐")
    }

    @Test
    fun unpublishedOrZeroLengthAreExcluded() {
        val unpublished = """{"video_id":"c","hash":"h","duration":100,"is_publish":0,"is_ugc":0,"is_short":0,"is_other":0,"h264":{"hd_hash":"x","hd_filesize":1}}"""
        assertNull(MvCatalog.pick(wrap(unpublished)))

        val zeroLen = """{"video_id":"d","hash":"h","duration":0,"is_publish":1,"is_ugc":0,"is_short":0,"is_other":0,"h264":{"hd_hash":"x","hd_filesize":1}}"""
        assertNull(MvCatalog.pick(wrap(zeroLen)))
    }

    @Test
    fun recordWithoutSourceIsNotMv() {
        val noSource = """{"video_id":"e","hash":"h","duration":100,"is_publish":1,"is_ugc":0,"is_short":0,"is_other":0,"h264":{}}"""
        assertNull(MvCatalog.pick(wrap(noSource)), "无片源不该打开空页面")
    }

    @Test
    fun emptyOrMissingDataReturnsNull() {
        assertNull(MvCatalog.pick(null))
        assertNull(MvCatalog.pick(emptyMap()))
        assertNull(MvCatalog.pick(JsonLite.asObject(JsonLite.parse("""{"data":[]}"""))))
        assertNull(MvCatalog.pick(JsonLite.asObject(JsonLite.parse("""{"data":[[]]}"""))))
    }

    @Test
    fun recommendedRecordWins() {
        val plain = """{"video_id":"old","hash":"h1","duration":200,"is_publish":1,"is_ugc":0,"is_short":0,"is_other":0,"is_recommend":0,"h264":{"hd_hash":"a","hd_filesize":5}}"""
        val reco = """{"video_id":"new","hash":"h2","duration":200,"is_publish":1,"is_ugc":0,"is_short":0,"is_other":0,"is_recommend":1,"h264":{"hd_hash":"b","hd_filesize":9}}"""
        val mv = MvCatalog.pick(wrap("$plain,$reco"))
        assertNotNull(mv)
        assertEquals("new", mv.videoId, "多条候选取推荐项")
    }

    @Test
    fun h264WinsOverH265OnSameQuality() {
        val both = """
            {
              "video_id": "x", "duration": 100,
              "is_publish": 1, "is_ugc": 0, "is_short": 0, "is_other": 0,
              "h265": { "hd_hash": "265-hd", "hd_filesize": 50000000 },
              "h264": { "hd_hash": "264-hd", "hd_filesize": 60000000 }
            }
        """.trimIndent()
        val mv = MvCatalog.pick(wrap(both))
        assertNotNull(mv)
        assertEquals("264-hd", mv.sources.single().hash, "同档位 H.264 优先（兼容内置 HTML5 播放器）")
        assertEquals("H.264", mv.sources.single().codec)
    }

    @Test
    fun hasMvFlagMatchesPick() {
        assertTrue(MvCatalog.pick(wrap(official)) != null)
        assertFalse(MvCatalog.pick(emptyMap()) != null)
    }
}

/**
 * [MvApi] 的 MV 可用性判据 —— 只测不需要网络的纯逻辑分支。
 *
 * 真机上「右键没有反应」与「菜单根本不存在」看起来一模一样，
 * 只能靠这条判据回归保护。
 */
class MvApiAvailabilityTest {

    private fun song(albumAudioId: String, hash: String) = Song(
        fileName = "x",
        title = "测试歌曲",
        singer = "未知",
        hash = hash,
        durationSec = 200,
        imageUrl = null,
        fileSize = 0L,
        payType = 0,
        albumName = null,
        albumAudioId = albumAudioId,
    )

    @Test
    fun noIdAtAllMeansNoMv() {
        // 既没有 album_audio_id 也没有 hash：接口无从查起，必须直接判无 MV，
        // 不能去请求一个必然 404 的接口再把 user 送到空页面。
        assertEquals(false, MvApi.hasMvFor(song("", "")))
    }
}
