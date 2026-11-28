package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// =====================================================================================
// 云音频回退：无歌手信息的标题匹配（真机缺陷 2026-11-28 22:30「5:20AM」案）。
//
// ## 缺陷现场
//
// 队列里的歌 hash 受版权限制（status=3）→ 走云音频回退搜索「5:20AM」→
// 返回 10 条 → preferSameSinger(singer="") 直接返回 null（N22 防串歌保护
// 对无歌手信息场景一刀切）→ 静默放弃 → 补流失败重试 3 次同路 → 整首播不出。
// 注意「5:20AM」来自普通歌单，文件名无「歌手 - 」前缀，singer 必为空串；
// 这类歌走回退的先决条件本就是「搜索同名」，标题一致即可信，不能因为
// 无歌手校验就一刀切放弃。
//
// ## 修订契约
//
// singer 为空：仍按「精确标题优先」挑选——先挑标题（规范化后）与目标
// 完全相等的候选；有多条等价时取第一条（上游搜索排序本身就是相关性排序）；
// 一个都没有才返回 null。这与 N22 的立意一致：N22 反对的是「无从判断时
// 随便拿一首」，而「搜索词与标题完全相等」本身就是最强的相关性证据。
// =====================================================================================
class CloudAudioFallbackNoSingerTest {

    private fun hit(title: String, singer: String, hash: String) = SearchHit(title, singer, hash)

    @Test
    fun `无歌手信息时选标题完全相等的候选`() {
        val candidates = listOf(
            hit("5:20AM (Live)", "某乐队", "H1"),
            hit("5:20AM", "佚名歌手", "H2"),
            hit("5:20AM (Remix)", "DJ 某", "H3"),
        )
        assertEquals("H2", preferSameSinger(candidates, "", targetTitle = "5:20AM")!!.hash)
    }

    // R-3（审查）修订：原「多条取第一条」与 singleOrNull 语义冲突——
    // 云歌单文件名搜索下多条标题全等意味着无法确认哪条对，串歌代价高于播不出。
    // 见下方「多条标题全等候选拒绝挑选」用例。

    @Test
    fun `无歌手信息且无精确标题匹配时返回null`() {
        val candidates = listOf(
            hit("5:20AM (Live)", "某乐队", "H1"),
            hit("520AM", "别人", "H2"),
        )
        assertNull(preferSameSinger(candidates, "", targetTitle = "5:20AM"), "标题都对不上时宁可放弃也不瞎猜")
    }

    @Test
    fun `有歌手信息时行为不变（回归）`() {
        val candidates = listOf(
            hit("5:20AM", "张三", "H1"),
            hit("5:20AM", "李四", "H2"),
        )
        assertEquals("H1", preferSameSinger(candidates, "张三")!!.hash)
        // 歌手不一致 + 多个精确候选 → 仍拒绝（N22 防串歌）
        assertNull(preferSameSinger(candidates, "王五"))
    }

    // ---------------------------------------------------------------- R-3（审查）

    /** 多条标题全等时拒绝挑选（singleOrNull 语义）：云歌单串歌风险高于播不出。 */
    @Test
    fun `多条标题全等候选拒绝挑选`() {
        val picked = preferSameSinger(
            listOf(
                SearchHit("5:20AM", "翻唱甲", "HASH_A"),
                SearchHit("5:20AM", "翻唱乙", "HASH_B"),
            ),
            singer = "",
            targetTitle = "5:20AM",
        )
        assertEquals(null, picked, "多条等价候选时不可瞎猜，放弃比串歌安全")
    }
}