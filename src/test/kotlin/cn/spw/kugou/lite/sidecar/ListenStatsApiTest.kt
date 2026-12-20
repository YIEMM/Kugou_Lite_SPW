package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ListenStatsApi] 的纯解析测试（第二阶段 T-G：听歌等级 / 排行 / 偏好 / 月度 VIP 记录 /
 * 已购 / 听歌动态）。
 *
 * 夹具形状来源：
 * - 等级：MD3 "kugou_models.dart" L2501-2555（KugouGradeInfo.fromJson，v2/lite 协议）；
 * - 偏好：L2333-2421（KugouUserPreference，lang/style/song_lang 为 JSON 字符串）与
 *   "music_preference_page.dart" 的标签词表 / 提交口径；
 * - 排行：L3760-3889（"lists" 为 2026-10-11 实机确认的真值键，"listen_count" 为实机确认的次数字段）；
 * - 月度记录："sign_in_calendar_page.dart" L660 注释的实测结构
 *   "{"day":"2026-06-07","receive_vip":1,"vip_type":"tvip",...}"；
 * - 已购："purchased_parser.dart"（"data.goods" 为真实形状，hash 家族在 "audio_info" 里）；
 * - 动态：上游结构未文档化（MD3 只有客户端方法、无 UI 消费方），夹具按酷狗动态类接口
 *   的通用形状构造，解析只锁「数组位置多候选 + 字段别名」。
 *
 * 共同纪律：**失败 ≠ 空**——无响应 / 业务错误必须解析成 "failed = true"（或 null），
 * 成功但为空才是空列表；任一字段缺失或类型漂移都不得抛异常。
 */
class ListenStatsApiTest {

    /** 测试夹具辅助：把三引号原文解析成 JSON 树（省掉每个用例各自的 trimIndent）。 */
    private fun json(text: String): Any? = JsonLite.parse(text.trimIndent())

    // ============================================================ 听歌等级

    @Test
    fun `等级_标准响应`() {
        val g = ListenStatsApi.parseGrade(json("""{"status":1,"error_code":0,"data":{"d_sec":123456,"duration":123456,"p_grade":3,"p_current_point":120,"p_grade_point":100,"p_next_grade":4,"p_next_grade_point":300,"servertime":"2026-12-20 10:00:00"}}"""))
        assertNotNull(g)
        assertEquals(123456L, g!!.dSec)
        assertEquals(123456L, g.duration)
        assertEquals(3, g.pGrade)
        assertEquals(120, g.pCurrentPoint)
        assertEquals(100, g.pGradePoint)
        assertEquals(4, g.pNextGrade)
        assertEquals(300, g.pNextGradePoint)
        assertEquals("2026-12-20 10:00:00", g.serverTime)
    }

    @Test
    fun `等级_驼峰别名兜底`() {
        // MD3 fromJson 同时认 snake_case 与 camelCase
        val g = ListenStatsApi.parseGrade(json("""{"data":{"dSec":500,"pGrade":2,"pCurrentPoint":30,"pNextGradePoint":200}}"""))
        assertNotNull(g)
        assertEquals(500L, g!!.dSec)
        assertEquals(2, g.pGrade)
        assertEquals(30, g.pCurrentPoint)
        assertEquals(200, g.pNextGradePoint)
    }

    @Test
    fun `等级_data缺失时从根节点取`() {
        // MD3：json['data'] as Map? ?? json
        val g = ListenStatsApi.parseGrade(json("""{"d_sec":42,"p_grade":1}"""))
        assertNotNull(g)
        assertEquals(42L, g!!.dSec)
        assertEquals(1, g.pGrade)
    }

    @Test
    fun `等级_防御_数字以字符串漂移_字段缺失不崩`() {
        val g = ListenStatsApi.parseGrade(json("""{"data":{"d_sec":"98765","p_grade":"5","p_current_point":null,"servertime":1760000000}}"""))!!
        assertEquals(98765L, g.dSec)
        assertEquals(5, g.pGrade)
        // 缺失 / null 字段归一为 0，不抛异常
        assertEquals(0, g.pCurrentPoint)
        assertEquals(0, g.pNextGradePoint)
        // servertime 给了数字 → 原样转字符串
        assertEquals("1760000000", g.serverTime)
    }

    @Test
    fun `等级_无响应或业务失败回null`() {
        assertNull(ListenStatsApi.parseGrade(null))
        // 边车把业务错误包成 HTTP 502，KugouApi.getRaw 返回 null；但万一拿到带错误码的 200，
        // 也不能把它当成「等级 0」显示
        assertNull(ListenStatsApi.parseGrade(json("""{"status":0,"error_code":20017}""")))
        assertNull(ListenStatsApi.parseGrade(json("""{"status":1,"data":"不是对象"}""")))
        assertNull(ListenStatsApi.parseGrade(json("[]")))
    }

    @Test
    fun `等级_到下一级的进度_夹紧到0到1`() {
        fun grade(cur: Int, next: Int) = ListenStatsApi.GradeInfo(
            dSec = 0, duration = 0, pGrade = 1, pCurrentPoint = cur, pGradePoint = 0,
            pNextGrade = 2, pNextGradePoint = next, serverTime = "",
        )
        // MD3 _gradeProgress：cur / next，夹紧；分母为 0 不得除零
        assertEquals(0.4f, grade(120, 300).progressToNext(), 0.0001f)
        assertEquals(1f, grade(500, 300).progressToNext(), 0.0001f)
        assertEquals(0f, grade(120, 0).progressToNext(), 0.0001f, "分母为 0 不得除零")
        assertEquals(0f, grade(0, 300).progressToNext(), 0.0001f)
    }

    // ============================================================ 听歌偏好

    @Test
    fun `偏好_标准响应_三组权重JSON串`() {
        // lang/style/song_lang 是「JSON 字符串」，外层 JSON 里因此是转义过的引号
        val p = ListenStatsApi.parsePreference(json("""{"status":1,"error_code":0,"data":{"mode":"0","gender":"2","age":"2","lang":"{\"1\":100,\"3\":50}","style":"{\"1\":100,\"7\":100}","song_lang":"{\"L1\":100,\"L2\":50,\"S9\":0}"}}"""))
        assertNotNull(p)
        assertEquals("0", p!!.mode)
        assertEquals("2", p.gender)
        assertEquals("2", p.age)
        assertEquals(mapOf("1" to 100, "3" to 50), p.lang)
        assertEquals(mapOf("1" to 100, "7" to 100), p.style)
        assertEquals(mapOf("L1" to 100, "L2" to 50, "S9" to 0), p.songLang)
    }

    @Test
    fun `偏好_权重字段直接是对象时也接受`() {
        // MD3 _parseWeightMap：raw 是 Map 时直接用
        val p = ListenStatsApi.parsePreference(json("""{"data":{"lang":{"1":100},"style":[1,2],"song_lang":null}}"""))!!
        assertEquals(mapOf("1" to 100), p.lang)
        // 非对象 / 非 JSON 串 → 空 map，不崩
        assertTrue(p.style.isEmpty())
        assertTrue(p.songLang.isEmpty())
    }

    @Test
    fun `偏好_防御_权重值类型漂移`() {
        val p = ListenStatsApi.parsePreference(json("""{"data":{"mode":1,"gender":2,"lang":"{\"1\":\"80\",\"2\":\"abc\",\"3\":null}"}}"""))!!
        // 单值字段数字 → 字符串 id
        assertEquals("1", p.mode)
        assertEquals("2", p.gender)
        // 权重：数字串可转；非数字串与 null 跳过
        assertEquals(mapOf("1" to 80), p.lang)
        assertEquals("", p.age)
    }

    @Test
    fun `偏好_空响应与畸形响应`() {
        // 成功但什么都没设置：空对象是合法的「未设置」
        val empty = ListenStatsApi.parsePreference(json("""{"status":1,"data":{}}"""))
        assertNotNull(empty)
        assertEquals("", empty!!.mode)
        assertTrue(empty.lang.isEmpty())
        // 无响应 / 业务错误 / data 不是对象 → null（界面显示失败可重试，不是「未设置」）
        assertNull(ListenStatsApi.parsePreference(null))
        assertNull(ListenStatsApi.parsePreference(json("""{"status":0,"error_code":20010}""")))
        assertNull(ListenStatsApi.parsePreference(json("""{"data":[]}""")))
    }

    // ============================================================ 偏好更新

    @Test
    fun `偏好更新_响应判定成败`() {
        assertTrue(ListenStatsApi.parseUpdateResult(json("""{"status":1,"error_code":0}""")).ok)
        val bizFail = ListenStatsApi.parseUpdateResult(json("""{"status":0,"error_code":20010,"error_msg":"未登录"}"""))
        assertFalse(bizFail.ok)
        assertEquals("未登录", bizFail.message)
    }

    @Test
    fun `偏好更新_无响应算失败`() {
        val none = ListenStatsApi.parseUpdateResult(null)
        assertFalse(none.ok)
        assertTrue(none.message.isNotBlank())
    }

    // ============================================================ 月度 VIP 记录

    @Test
    fun `月度记录_标准响应`() {
        // 结构来自 MD3 sign_in_calendar_page 实测注释
        val page = ListenStatsApi.parseVipRecord(json("""{"status":1,"data":{"list":[{"day":"2026-06-07","receive_vip":1,"vip_type":"tvip"},{"day":"2026-06-07","receive_vip":1,"vip_type":"svip"},{"day":"2026/06/08","receive_vip":1,"vip_type":"svip"}]}}"""))
        assertFalse(page.failed)
        assertEquals(3, page.entries.size)
        assertEquals("2026-06-07", page.entries[0].day)
        assertEquals("tvip", page.entries[0].vipType)
        assertEquals("svip", page.entries[2].vipType)
        // 日期分隔符归一化：2026/06/08 → 2026-06-08
        assertEquals("2026-06-08", page.entries[2].day)
    }

    @Test
    fun `月度记录_record_list别名与根级list兜底`() {
        val page = ListenStatsApi.parseVipRecord(json("""{"data":{"record_list":[{"day":"2026-01-02","vip_type":"svip"}]}}"""))
        assertFalse(page.failed)
        assertEquals(1, page.entries.size)
        val rootList = ListenStatsApi.parseVipRecord(json("""{"list":[{"day":"2026-01-03","vip_type":"svip"}]}"""))
        assertFalse(rootList.failed)
        assertEquals("2026-01-03", rootList.entries.single().day)
    }

    @Test
    fun `月度记录_空列表是成功_无响应是失败`() {
        val empty = ListenStatsApi.parseVipRecord(json("""{"status":1,"data":{"list":[]}}"""))
        assertFalse(empty.failed, "成功但没领过 → 不是失败")
        assertTrue(empty.entries.isEmpty())
        assertTrue(ListenStatsApi.parseVipRecord(null).failed)
        assertTrue(ListenStatsApi.parseVipRecord(json("""{"status":0,"error_code":20002}""")).failed)
    }

    @Test
    fun `月度记录_防御_脏条目跳过_日期归一化`() {
        val page = ListenStatsApi.parseVipRecord(json("""{"data":{"list":["垃圾",null,{"day":"","vip_type":"svip"},{"day":1760000000,"vip_type":"svip"},{"day":"2026-6-7","vip_type":"svip"},{"day":"not-a-date","vip_type":"svip"}]}}"""))
        assertFalse(page.failed)
        // 能归一化出日期的才保留：秒级时间戳 / 非零填充日期；空串与垃圾日期丢弃
        // 顺序 = 夹具顺序：时间戳条目（1760000000 → 本机时区 2025-10-09）在前
        assertEquals(listOf("2025-10-09", "2026-06-07"), page.entries.map { it.day })
    }

    // ============================================================ 已购单曲

    @Test
    fun `已购单曲_标准响应_hash在audio_info里`() {
        val page = ListenStatsApi.parsePurchasedSongs(json("""{"status":1,"data":{"total":2,"goods":[{"album_audio_id":"A1","songname":"歌一","author_name":"甲","audio_info":{"hash":"H1","duration":215000,"album_name":"专辑一","album_id":"AL1","album_cover":"http://img/1/{size}.jpg"},"good_scid":"M1"},{"album_audio_id":"A2","audio_name":"歌二","singername":"乙","audio_info":{"hash_128":"H2","duration":180000}}]}}"""))
        assertFalse(page.failed)
        assertEquals(2, page.total)
        assertEquals(2, page.items.size)
        val s0 = page.items[0].song
        assertEquals("H1", s0.hash)
        assertEquals("歌一", s0.title)
        assertEquals("甲", s0.singer)
        assertEquals("专辑一", s0.albumName)
        assertEquals("AL1", s0.albumId)
        assertEquals(215, s0.durationSec)
        assertEquals("A1", s0.albumAudioId)
        assertEquals("http://img/1/400.jpg", s0.imageUrl)
        // hash 家族兜底：顶层没有 hash 时取 audio_info.hash_128
        assertEquals("H2", page.items[1].song.hash)
        assertEquals("歌二", page.items[1].song.title)
    }

    @Test
    fun `已购单曲_分页边界_total缺失则无更多_没到total则还有`() {
        val noTotal = ListenStatsApi.parsePurchasedSongs(json("""{"data":{"goods":[{"hash":"H1","songname":"a"}]}}"""))
        assertEquals(0, noTotal.total)
        assertFalse(noTotal.hasMore, "上游没给 total → 退化为无更多，不无限加载")

        val mid = ListenStatsApi.parsePurchasedSongs(json("""{"data":{"total":"5","count":9,"goods":[{"hash":"H1"},{"hash":"H2"}]}}"""))
        assertEquals(5, mid.total, "total 优先于 count，且字符串数字可转")
        assertTrue(mid.hasMore)

        val last = ListenStatsApi.parsePurchasedSongs(json("""{"data":{"total":2,"goods":[{"hash":"H1"},{"hash":"H2"}]}}"""))
        assertFalse(last.hasMore)
    }

    @Test
    fun `已购单曲_data直接是数组`() {
        // MD3 purchasedGoodsList：data 是 List 时直接用
        val page = ListenStatsApi.parsePurchasedSongs(json("""{"data":[{"hash":"H9","songname":"z"}]}"""))
        assertFalse(page.failed)
        assertEquals(1, page.items.size)
        assertEquals("H9", page.items.single().song.hash)
    }

    @Test
    fun `已购单曲_防御_无hash条目丢弃_非对象跳过`() {
        val page = ListenStatsApi.parsePurchasedSongs(json("""{"data":{"total":3,"goods":[{"songname":"无hash"},"垃圾",null,{"hash":"H3","songname":"ok"}]}}"""))
        assertEquals(1, page.items.size, "取不到 hash 的条目不留空 id 脏数据（MD3 同口径）")
        assertEquals("H3", page.items.single().song.hash)
    }

    @Test
    fun `已购单曲_空列表是成功_无响应是失败`() {
        val empty = ListenStatsApi.parsePurchasedSongs(json("""{"status":1,"data":{"goods":[],"total":0}}"""))
        assertFalse(empty.failed)
        assertTrue(empty.items.isEmpty())
        assertTrue(ListenStatsApi.parsePurchasedSongs(null).failed)
        // 有响应但找不到列表键 → 结构不对，按失败处理（不是「没买过」）
        assertTrue(ListenStatsApi.parsePurchasedSongs(json("""{"status":1,"data":{"foo":1}}""")).failed)
    }

    // ============================================================ 已购专辑

    @Test
    fun `已购专辑_标准响应`() {
        val page = ListenStatsApi.parsePurchasedAlbums(json("""{"status":1,"data":{"total":1,"goods":[{"album_id":"AL9","album_name":"专辑九","singer_name":"丙","cover":"//img.kugou.com/9/{size}.jpg"}]}}"""))
        assertFalse(page.failed)
        assertEquals(1, page.total)
        val a = page.items.single()
        assertEquals("AL9", a.albumId)
        assertEquals("专辑九", a.name)
        assertEquals("丙", a.singer)
        assertEquals("https://img.kugou.com/9/400.jpg", a.coverUrl, "协议相对路径补 https、{size} 替换为 400")
    }

    @Test
    fun `已购专辑_防御_缺album_id丢弃_无专辑名回退未知专辑`() {
        val page = ListenStatsApi.parsePurchasedAlbums(json("""{"data":{"goods":[{"album_name":"无id"},{"id":"AL7"},{"albumid":"AL8","name":"名"}]}}"""))
        assertEquals(2, page.items.size)
        assertEquals("未知专辑", page.items[0].name)
        assertEquals("AL8", page.items[1].albumId)
        assertEquals("名", page.items[1].name)
    }

    @Test
    fun `已购专辑_空列表是成功_无响应是失败`() {
        assertFalse(ListenStatsApi.parsePurchasedAlbums(json("""{"data":{"goods":[]}}""")).failed)
        assertTrue(ListenStatsApi.parsePurchasedAlbums(null).failed)
        assertTrue(ListenStatsApi.parsePurchasedAlbums(json("""{"status":0,"error_code":20017}""")).failed)
    }

    // ============================================================ 听歌排行

    @Test
    fun `排行_标准响应`() {
        val r = ListenStatsApi.parseListenRanking(json("""{"status":1,"error_code":0,"data":{"data_date":"2026-10-11","servertime":"1760000000","total_history":100,"total_week":20,"lists":[{"hash":"H1","songname":"歌一","author_name":"甲","listen_count":42,"timelen":215000,"cover":"http://img/1/{size}.jpg"},{"hash":"H2","filename":"乙 - 歌二.mp3","listen_count":"7","timelen":180000}]}}"""), type = 0)
        assertFalse(r.failed)
        assertEquals(0, r.type)
        assertEquals(2, r.songs.size)
        assertEquals("H1", r.songs[0].song.hash)
        assertEquals("歌一", r.songs[0].song.title)
        assertEquals("甲", r.songs[0].song.singer)
        assertEquals(42, r.songs[0].playCount)
        assertEquals(215, r.songs[0].song.durationSec)
        assertEquals("http://img/1/400.jpg", r.songs[0].song.imageUrl)
        // 第二条：filename「歌手 - 歌名.mp3」拆成歌手与歌名；次数以字符串漂移也读出来
        assertEquals("歌二", r.songs[1].song.title)
        assertEquals("乙", r.songs[1].song.singer)
        assertEquals(7, r.songs[1].playCount)
    }

    @Test
    fun `排行_type原样带回`() {
        val r = ListenStatsApi.parseListenRanking(json("""{"data":{"lists":[]}}"""), type = 1)
        assertEquals(1, r.type)
        assertFalse(r.failed)
    }

    @Test
    fun `排行_防御_嵌套info层与次数别名`() {
        // /user/history 的条目把歌曲字段包在 info 里；排行端点结构未文档化，同样防御
        val r = ListenStatsApi.parseListenRanking(json("""{"data":{"info":[{"play_count":5,"info":{"hash":"H5","name":"歌五","singername":"戊"}},{"pc":3,"song":{"hash":"H6","songname":"歌六","author_name":"己"}}]}}"""), type = 0)
        assertFalse(r.failed)
        assertEquals(listOf("H5", "H6"), r.songs.map { it.song.hash })
        assertEquals(listOf(5, 3), r.songs.map { it.playCount })
    }

    @Test
    fun `排行_防御_无hash条目跳过_次数缺失为null`() {
        val r = ListenStatsApi.parseListenRanking(json("""{"data":{"lists":[{"songname":"无hash"},"垃圾",null,{"hash":"H7","songname":"七"}]}}"""), type = 0)
        assertEquals(1, r.songs.size)
        assertEquals("H7", r.songs.single().song.hash)
        assertNull(r.songs.single().playCount, "上游没给次数 → null（UI 只显示排名）")
    }

    @Test
    fun `排行_空列表是成功_无响应或业务错误是失败`() {
        // MD3 实机确认的空响应样本
        val empty = ListenStatsApi.parseListenRanking(json("""{"status":1,"data":{"data_date":"","servertime":"","lists":[],"total_history":0,"total_week":0}}"""), type = 0)
        assertFalse(empty.failed, "成功但没有记录 → 不是失败")
        assertTrue(empty.songs.isEmpty())
        assertTrue(ListenStatsApi.parseListenRanking(null, 0).failed)
        // MD3 KugouListenRanking.fromJson：error_code != 0 或 status != 1 → ok = false
        assertTrue(ListenStatsApi.parseListenRanking(json("""{"status":0,"error_code":20017}"""), 0).failed)
    }

    // ============================================================ 听歌动态

    @Test
    fun `动态_标准响应`() {
        val d = ListenStatsApi.parseDynamics(json("""{"status":1,"data":{"list":[{"dynamic_id":"D1","user_id":1001,"nickname":"小明","avatar":"http://a/1.jpg","content":"分享了歌单","create_time":1760000000,"song_info":{"songname":"歌"},"type":1},{"user_id":1002,"nick_name":"小红","text":"听了首歌","add_time":"1760000500"}]}}"""))
        assertFalse(d.failed)
        assertEquals(2, d.entries.size)
        val e0 = d.entries[0]
        assertEquals("分享了歌单", e0.text)
        assertEquals("小明", e0.userName)
        assertEquals("http://a/1.jpg", e0.coverUrl)
        assertEquals(1760000000L, e0.timestampSec)
        val e1 = d.entries[1]
        assertEquals("听了首歌", e1.text)
        assertEquals("小红", e1.userName)
        assertEquals(1760000500L, e1.timestampSec, "时间戳以字符串给也要读出来")
    }

    @Test
    fun `动态_防御_脏条目跳过_字段缺失回默认值`() {
        val d = ListenStatsApi.parseDynamics(json("""{"data":{"list":["垃圾",null,{},{"content":"只剩文案"}]}}"""))
        assertFalse(d.failed)
        // 全空条目没有可展示内容 → 丢弃；只有文案的保留
        assertEquals(1, d.entries.size)
        assertEquals("只剩文案", d.entries.single().text)
        assertEquals("", d.entries.single().userName)
        assertEquals(0L, d.entries.single().timestampSec)
    }

    @Test
    fun `动态_空列表是成功_无响应是失败`() {
        val empty = ListenStatsApi.parseDynamics(json("""{"status":1,"data":{"list":[]}}"""))
        assertFalse(empty.failed)
        assertTrue(ListenStatsApi.parseDynamics(null).failed)
        assertTrue(ListenStatsApi.parseDynamics(json("""{"status":0,"error_code":20002}""")).failed)
    }

    /**
     * 业务错误与 status 分离的情况：部分接口业务失败时 status 仍为 1，只靠 error_code 表达。
     * 变异自检发现：此前的失败用例 status=0 与 error_code!=0 同时出现，把 error_code 判定改坏也杀不死，
     * 所以这里单独锁 error_code（含 errcode / err_code 别名）。
     */
    @Test
    fun `业务错误_status为1但error_code非零_各端点都算失败`() {
        val biz = json("""{"status":1,"error_code":20017,"error_msg":"登录已过期"}""")
        assertNull(ListenStatsApi.parseGrade(biz), "等级：error_code=20017 → null")
        assertNull(ListenStatsApi.parsePreference(biz), "偏好：error_code=20017 → null")
        assertTrue(ListenStatsApi.parseVipRecord(biz).failed, "月度记录")
        assertTrue(ListenStatsApi.parsePurchasedSongs(biz).failed, "已购单曲")
        assertTrue(ListenStatsApi.parsePurchasedAlbums(biz).failed, "已购专辑")
        assertTrue(ListenStatsApi.parseListenRanking(biz, 0).failed, "排行")
        assertTrue(ListenStatsApi.parseDynamics(biz).failed, "动态")
        assertFalse(ListenStatsApi.parseUpdateResult(biz).ok, "偏好更新")
        assertEquals("登录已过期", ListenStatsApi.parseUpdateResult(biz).message)
        // 别名：errcode / err_code
        assertTrue(ListenStatsApi.parseDynamics(json("""{"errcode":20028}""")).failed, "errcode 别名")
        assertTrue(ListenStatsApi.parseDynamics(json("""{"err_code":1}""")).failed, "err_code 别名")
        // 反过来：error_code 缺失 / 为 0 / 为字符串 "0" 都算成功
        assertFalse(ListenStatsApi.parseDynamics(json("""{"status":1,"data":{"list":[]}}""")).failed)
        assertFalse(ListenStatsApi.parseDynamics(json("""{"status":1,"error_code":"0","data":{"list":[]}}""")).failed)
        // status 为字符串 "1" 也算成功
        assertFalse(ListenStatsApi.parseDynamics(json("""{"status":"1","data":{"list":[]}}""")).failed)
    }
}
