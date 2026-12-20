package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DanmakuApi] 的纯解析测试（/song/barrage、/video/barrage 及其发送，T-F）。
 *
 * 夹具用 MD3 实测注释里的真实响应形状（kugou_api_client.dart L3763-3821、
 * song_barrage_mapper.dart）：
 * - 条目数组在**顶层 `list`**（不在 data 里），`status=1` / `err_code=0` / `msg="success"`；
 * - `childrenid` 是 **JSON 数字**（如 100285259），空池时是空串；
 * - 条目是评论池形态：`content` / `id` / `user_name` / `like{likenum}`，
 *   **没有任何播放位置字段**（`addtime` 是发表墙上时间，不能当时间点用）。
 *
 * 弹幕是锦上添花的功能：上游任何字段缺失 / 类型漂移都不允许抛异常。
 */
class DanmakuApiTest {

    private val duration = 240_000L

    /** 实测形状：顶层 list + 数字型 childrenid。 */
    private val songListJson = """
        {"status":1,"err_code":0,"msg":"success","count":3,"childrenid":100285259,
         "list":[
           {"id":"c1","content":"  前奏绝了  ","user_name":"小酷","addtime":"2026-11-01",
            "like":{"likenum":12,"haslike":0}},
           {"id":"c2","content":"副歌起飞","user_name":"路过的","like":3},
           {"id":"c3","content":"","user_name":"潜水员","like":0}
         ]}
    """.trimIndent()

    @Test
    fun `解析_歌曲弹幕_标准形状_条目归一并按时间排序`() {
        val list = DanmakuApi.parseList(JsonLite.parse(songListJson), duration)
        assertEquals("100285259", list.specialId)
        // 空文本条目被丢弃，只剩 2 条
        assertEquals(2, list.items.size)
        assertTrue(list.items.zipWithNext().all { (a, b) -> a.timeMs <= b.timeMs }, "必须按时间升序")
        val byId = list.items.associateBy { it.id }
        assertEquals("前奏绝了", byId.getValue("c1").text)
        assertEquals("小酷", byId.getValue("c1").user)
        assertEquals(12, byId.getValue("c1").likes)
        assertEquals(3, byId.getValue("c2").likes)
        // 池里没有时间字段：时间轴由时长合成，必须都落在 [0, duration) 内
        assertTrue(list.items.all { it.timeMs in 0 until duration })
    }

    @Test
    fun `解析_歌曲弹幕_热评优先铺开_高赞靠前且等距`() {
        val list = DanmakuApi.parseList(JsonLite.parse(songListJson), duration)
        // 2 条铺满 240s：居中等距 → 60s、180s
        assertEquals(listOf(60_000L, 180_000L), list.items.map { it.timeMs })
        // 高赞（12 赞的 c1）在前
        assertEquals("c1", list.items[0].id)
        assertEquals("c2", list.items[1].id)
    }

    @Test
    fun `解析_歌曲弹幕_空池回空列表且specialId为空`() {
        // 实测空池：count=0 + list=[] + childrenid=""
        val list = DanmakuApi.parseList(
            JsonLite.parse("""{"status":1,"err_code":0,"msg":"success","count":0,"list":[],"childrenid":""}"""),
            duration,
        )
        assertTrue(list.items.isEmpty())
        assertEquals("", list.specialId)
    }

    @Test
    fun `解析_歌曲弹幕_时长未知时不合成时间轴`() {
        // 时长未知（0）就没法合成时间轴：宁可不出弹幕，也不能全堆在开头
        val list = DanmakuApi.parseList(JsonLite.parse(songListJson), 0L)
        assertTrue(list.items.isEmpty())
    }

    @Test
    fun `解析_歌曲弹幕_原生时间字段优先于合成`() {
        // 上游将来带时间即自动生效（MD3 parseDanmakuList 的同款兼容）
        val root = JsonLite.parse(
            """{"childrenid":7,"list":[
                {"id":"a","content":"后出现","time":90000},
                {"id":"b","content":"先出现","timepoint":"30000"}]}""",
        )
        val list = DanmakuApi.parseList(root, duration)
        assertEquals(listOf("b", "a"), list.items.map { it.id })
        assertEquals(30_000L, list.items[0].timeMs)
        assertEquals(90_000L, list.items[1].timeMs)
    }

    @Test
    fun `解析_防御_条目为裸数组或嵌在data里也能取到`() {
        val bare = DanmakuApi.parseList(JsonLite.parse("""[{"id":"x","content":"裸数组"}]"""), duration)
        assertEquals(1, bare.items.size)
        val nested = DanmakuApi.parseList(
            JsonLite.parse("""{"data":{"list":[{"id":"y","content":"嵌套"}]}}"""),
            duration,
        )
        assertEquals(1, nested.items.size)
        assertEquals("嵌套", nested.items[0].text)
    }

    @Test
    fun `解析_防御_字段缺失或类型漂移不崩`() {
        val root = JsonLite.parse(
            """{"childrenid":"100285259","list":[
                "垃圾数据", null, 42,
                {"content":"没有id和昵称","time":1000},
                {"id":9,"content":"数字id","time":2000,"like":{"likenum":"7"},"user_name":123},
                {"id":"neg","content":"负时间","time":-5},
                {"id":"str","content":"字符串时间","time":" 45000 "}
            ]}""",
        )
        val list = DanmakuApi.parseList(root, duration)
        // 非 map 条目跳过；负时间丢弃；字符串 childrenid 原样保留
        assertEquals("100285259", list.specialId)
        val ids = list.items.map { it.id }
        assertTrue("neg" !in ids, "负时间条目必须丢弃")
        assertEquals(3, list.items.size)
        val strTime = list.items.first { it.id == "str" }
        assertEquals(45_000L, strTime.timeMs)
        val numId = list.items.first { it.id == "9" }
        assertEquals(7, numId.likes)
        assertEquals("123", numId.user)
        val anon = list.items.first { it.text == "没有id和昵称" }
        assertEquals("", anon.user)
        assertEquals(0, anon.likes)
    }

    @Test
    fun `解析_原生时间与无时间混排时_只收带时间的条目`() {
        // 与 MD3 parseDanmakuList 一致：一旦命中原生时间字段就整体走原生分支，
        // 不再把无时间的条目合成进时间轴（两套时间基准混在一起会叠字）
        val list = DanmakuApi.parseList(
            JsonLite.parse("""{"list":[{"id":"a","content":"有时间","time":5000},{"id":"b","content":"无时间"}]}"""),
            duration,
        )
        assertEquals(listOf("a"), list.items.map { it.id })
    }
    @Test
    fun `解析_防御_根缺失或畸形回空列表`() {
        val bads = listOf(
            null,
            JsonLite.parse("""{"status":0}"""),
            JsonLite.parse("""{"list":"不是数组"}"""),
            "字符串",
        )
        for (bad in bads) {
            val list = DanmakuApi.parseList(bad, duration)
            assertTrue(list.items.isEmpty(), "输入 $bad 应归一为空列表")
        }
    }

    @Test
    fun `解析_MV弹幕_与歌曲同构`() {
        val list = DanmakuApi.parseList(
            JsonLite.parse("""{"status":1,"childrenid":"V9","list":[{"id":"m1","content":"MV 真香","like":5}]}"""),
            180_000L,
        )
        assertEquals("V9", list.specialId)
        assertEquals("MV 真香", list.items.single().text)
        assertEquals(5, list.items.single().likes)
    }

    // ------------------------------------------------------------ 发送

    @Test
    fun `发送_成功判据_status为1且错误码缺省或为0`() {
        val ok1 = DanmakuApi.parseSend(JsonLite.parse("""{"status":1,"error_code":0}"""))
        assertTrue(ok1.ok)
        assertNull(ok1.errorCode)
        // message 是非空 String：成功时约定为空串（见 SendResult 文档）
        assertEquals("", ok1.message)
        val ok2 = DanmakuApi.parseSend(JsonLite.parse("""{"status":1}"""))
        assertTrue(ok2.ok)
    }

    @Test
    fun `发送_业务失败带上游文案与错误码`() {
        val r = DanmakuApi.parseSend(JsonLite.parse("""{"status":0,"error_code":20030,"msg":"包含敏感词"}"""))
        assertFalse(r.ok)
        assertEquals(20030, r.errorCode)
        assertEquals("包含敏感词", r.message)
        assertNull(r.verificationEventId)
    }

    @Test
    fun `发送_需要安全验证`() {
        // 边车在业务错误的 502 body 里注入 ssaCode（见 KugouApi.UpstreamBody 的注释）
        val r = DanmakuApi.parseSend(JsonLite.parse("""{"status":0,"error_code":20028,"ssaCode":"EVT-1"}"""))
        assertFalse(r.ok)
        assertEquals(20028, r.errorCode)
        assertEquals("EVT-1", r.verificationEventId)
    }

    @Test
    fun `发送_空响应归一为失败不抛`() {
        val r = DanmakuApi.parseSend(null)
        assertFalse(r.ok)
        assertTrue(r.message.isNotBlank())
        // msg 是空对象（transport 失败时上游的形态）也不得抛
        val r2 = DanmakuApi.parseSend(JsonLite.parse("""{"status":0,"msg":{},"error_code":0}"""))
        assertFalse(r2.ok)
    }

    @Test
    fun `发送_错误码字符串漂移也能读出`() {
        val r = DanmakuApi.parseSend(JsonLite.parse("""{"status":"0","error_code":"20030","msg":"x"}"""))
        assertFalse(r.ok)
        assertEquals(20030, r.errorCode)
    }
}
