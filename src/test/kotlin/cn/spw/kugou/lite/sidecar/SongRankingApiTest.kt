package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [SongRankingApi] 的纯解析测试（/song/ranking 歌曲成绩单，SDD T6）。
 *
 * 样例结构与 MD3 实测注释逐字对齐（kugou_models.dart L2587-2665）：
 * - 实测响应只有 `data.title1`（如「已上榜 4/17」）与 `data.title2`（平台总述），
 *   **没有 `title` 字段**（title 仅作旧口径兜底）；
 * - `data.info[]` 是各平台成就卡：platform_name / ranking_num / ranking_times /
 *   last_time / platform_logo。上游汇总接口**没有「变化方向」字段**——
 *   ranking_num 只是当前名次快照，解析只锁实测存在的字段，不臆造；
 * - rust 侧 misc.rs::handle_song_ranking 纯透传（/grow/v1/song_ranking/
 *   play_page/ranking_info），无字段加工。
 *
 * 解析必须防御：上游任何字段缺失 / 类型漂移（数字变字符串）/ 条目为非对象，
 * 都不允许抛异常崩 UI——成绩单是锦上添花的功能，失败宁可空显。
 */
class SongRankingApiTest {

    @Test
    fun `解析_标准响应_各平台条目字段`() {
        val root = JsonLite.parse(
            """{"status":1,"data":{
                "title1":"已上榜 4/17",
                "title2":"该歌曲共登上 17 个榜单",
                "info":[
                    {"platform":1,"platform_name":"酷狗TOP500","ranking_num":3,
                     "ranking_times":12,"last_time":"2026-11-20",
                     "platform_logo":"http://imge.kugou.com/stdmusic/1.png"},
                    {"platform":2,"platform_name":"飙升榜","ranking_num":0,
                     "ranking_times":1,"last_time":"2026-01-02",
                     "platform_logo":"http://imge.kugou.com/stdmusic/2.png"}]}}""",
        )
        val r = SongRankingApi.parse(root)
        assertNotNull(r)
        assertEquals("已上榜 4/17", r.title)
        assertEquals("该歌曲共登上 17 个榜单", r.summary)
        assertEquals(2, r.entries.size)
        val e0 = r.entries[0]
        assertEquals(1, e0.platform)
        assertEquals("酷狗TOP500", e0.platformName)
        assertEquals(3, e0.rankingNum)
        assertEquals(12, e0.rankingTimes)
        assertEquals("2026-11-20", e0.lastTime)
        assertEquals("http://imge.kugou.com/stdmusic/1.png", e0.logoUrl)
        // ranking_num=0 保留原值：是否显示「暂无排名」由 UI 层判断
        assertEquals(0, r.entries[1].rankingNum)
    }

    @Test
    fun `解析_title缺失时回退title1兜底`() {
        // MD3 实测：上游只发 title1；这里锁 title(旧口径)→title1 的兜底顺序
        val root = JsonLite.parse("""{"data":{"title1":"已上榜 2/9","info":[]}}""")
        val r = SongRankingApi.parse(root)!!
        assertEquals("已上榜 2/9", r.title)
        assertEquals("", r.summary)
        assertTrue(r.entries.isEmpty())
    }

    @Test
    fun `解析_防御_info缺失回空列表不崩`() {
        val root = JsonLite.parse("""{"data":{"title1":"已上榜 1/1"}}""")
        val r = SongRankingApi.parse(root)!!
        assertTrue(r.entries.isEmpty())
    }

    @Test
    fun `解析_防御_条目字段缺失不崩且回默认值`() {
        val root = JsonLite.parse(
            """{"data":{"info":[
                {"platform":3},
                {"platform_name":"某榜单","ranking_num":"5","ranking_times":"2","last_time":123}
            ]}}""",
        )
        val r = SongRankingApi.parse(root)!!
        assertEquals(2, r.entries.size)
        // 第 1 条：名次/次数/时间全缺 → 默认值（0/0/空串），不抛异常
        assertEquals(3, r.entries[0].platform)
        assertEquals("", r.entries[0].platformName)
        assertEquals(0, r.entries[0].rankingNum)
        assertEquals(0, r.entries[0].rankingTimes)
        assertEquals("", r.entries[0].lastTime)
        // 第 2 条：数字以字符串形态漂移（上游历史口径），asInt 兜住；last_time 给了数字
        assertEquals("某榜单", r.entries[1].platformName)
        assertEquals(5, r.entries[1].rankingNum)
        assertEquals(2, r.entries[1].rankingTimes)
        assertEquals("123", r.entries[1].lastTime)
    }

    @Test
    fun `解析_防御_非对象条目被跳过`() {
        val root = JsonLite.parse(
            """{"data":{"info":["垃圾数据",null,{"platform_name":"正常榜单","ranking_num":8}]}}""",
        )
        val r = SongRankingApi.parse(root)!!
        assertEquals(1, r.entries.size)
        assertEquals("正常榜单", r.entries[0].platformName)
        assertEquals(8, r.entries[0].rankingNum)
    }

    @Test
    fun `解析_null或畸形输入回null`() {
        assertNull(SongRankingApi.parse(null))
        assertNull(SongRankingApi.parse(JsonLite.parse("""{"status":0}""")))
        assertNull(SongRankingApi.parse(JsonLite.parse("""{"data":"不是对象"}""")))
    }

    @Test
    fun `DataTableRow保留onRanking入口参数`() {
        // 锁定 CommonUi.DataTableRow 的入口参数（T6）：存在名为 onRanking 的可选回调。
        // 用源码断言而非反射：DataTableRow 是 internal @Composable，默认参数会生成
        // 多个合成重载，按名找参数比按签名找更稳（参照 ComposableArityTest 的教训）。
        val src = java.io.File("src/main/kotlin/cn/spw/kugou/lite/ui/CommonUi.kt").readText()
        assertTrue(src.contains("onRanking: (() -> Unit)? = null"), "DataTableRow 必须保留 onRanking 可选参数（默认 null，不影响现有调用点）")
    }
}
