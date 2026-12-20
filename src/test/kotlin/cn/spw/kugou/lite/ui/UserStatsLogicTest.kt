package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.ListenStatsApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [UserStatsPage] 的纯逻辑测试（第二阶段 T-G）。
 *
 * 页面本身只做组合（不触网、不算业务）；可测的规则全部抽成 internal 顶层函数：
 * - 听歌时长格式化（MD3 _formatTotalDuration 同口径）；
 * - 偏好权重的提交 JSON（MD3 _buildWeightJson / _buildSongLangJson 同口径：选中 100、
 *   未选保持服务端值且 >50 压回 50、服务端没出现过的未选标签不提交；song_lang 固定
 *   标签序 + 未知标签原样保留）；
 * - 官方约束校验（语种不可全部屏蔽；加大 DJ 时不可屏蔽翻唱）；
 * - 月度 VIP 记录的当月过滤（只显示概念版 svip）；
 * - 排行类型文案。
 */
class UserStatsLogicTest {

    // ------------------------------------------------------------ 时长

    @Test
    fun `时长格式化_天小时分`() {
        assertEquals("0 分钟", formatListenDuration(0))
        assertEquals("0 分钟", formatListenDuration(-5))
        assertEquals("5 分钟", formatListenDuration(300))
        assertEquals("1小时3分", formatListenDuration(3600 + 180))
        assertEquals("2天3小时", formatListenDuration(2 * 86400 + 3 * 3600 + 59 * 60))
    }

    // ------------------------------------------------------------ 偏好权重 JSON

    @Test
    fun `语言风格权重_选中100_未选压回50_未知未选不提交`() {
        val server = mapOf("1" to 100, "2" to 80, "9" to 30)
        val json = buildWeightJson(selected = setOf("2", "5"), serverMap = server)
        // 选中 → 100；服务端 >50 的未选压回 50；服务端 ≤50 的保持；5 是新选的要带上；
        // 服务端没有的「未选标签」不提交（官方示例只带选中的 100 与已知降权的 50）
        // 顺序与 MD3 一致：服务端已有键按原序在前，服务端没有的新选中项追加在后
        assertEquals("""{"1":50,"2":100,"9":30,"5":100}""", json)
    }

    @Test
    fun `歌曲推荐强度_固定标签序_未知标签保留`() {
        val server = mapOf("L1" to 100, "S9" to 100, "X7" to 20)
        val current = mutableMapOf("L2" to 0)   // 只改了 L2
        val json = buildSongLangJson(current, server)
        // 固定标签序：已知标签逐个给值（current → server → 50），服务端未知标签原样追加
        assertTrue(json.contains(""""L1":100"""), json)
        assertTrue(json.contains(""""L2":0"""), json)
        assertTrue(json.contains(""""S9":100"""), json)
        assertTrue(json.contains(""""X7":20"""), json)
        assertTrue(json.contains(""""L5":50"""), "未出现的已知标签默认 50")
        // 固定标签序：L1 < L2 < L5 < S9 < X7（未知标签在最后）
        val pos = listOf(json.indexOf(""""L1""""), json.indexOf(""""L2""""), json.indexOf(""""L5""""), json.indexOf(""""S9""""), json.indexOf(""""X7""""))
        assertTrue(pos.zipWithNext().all { (a, b) -> a < b }, "顺序：$pos")
    }

    @Test
    fun `偏好约束_语种不可全部屏蔽`() {
        val allBlocked = SONG_LANG_TAGS.associate { it.first to 0 }
        assertFalse(validateSongLang(allBlocked).isOk)
        assertTrue(validateSongLang(allBlocked).message.contains("语种"), "提示要说清原因")
        // 保留一个语种即可
        val keepOne = allBlocked.toMutableMap().also { it["L1"] = 50 }
        assertTrue(validateSongLang(keepOne).isOk)
    }

    @Test
    fun `偏好约束_加大DJ时不可屏蔽翻唱`() {
        val m = SONG_LANG_TAGS.associate { it.first to 50 }.toMutableMap()
        m["S9"] = 100
        assertTrue(validateSongLang(m).isOk, "只加大 DJ、翻唱默认 → 合法")
        m["T1"] = 0
        assertFalse(validateSongLang(m).isOk)
        assertTrue(validateSongLang(m).message.contains("翻唱"))
        // DJ 默认时屏蔽翻唱是允许的
        m["S9"] = 50
        assertTrue(validateSongLang(m).isOk)
    }

    @Test
    fun `偏好权重默认值_服务端没给的标签视为50`() {
        // 服务端 songLang 为空 → 全部 50；给了的夹紧到 0..100
        val initial = initialSongLang(emptyMap())
        assertEquals(SONG_LANG_TAGS.associate { it.first to 50 }, initial)
        val clamped = initialSongLang(mapOf("L1" to 500, "L2" to -3, "S9" to 100))
        assertEquals(100, clamped["L1"])
        assertEquals(0, clamped["L2"])
        assertEquals(100, clamped["S9"])
        assertEquals(50, clamped["T1"])
    }

    // ------------------------------------------------------------ 月度记录

    @Test
    fun `月度记录_只取当月概念版svp`() {
        val entries = listOf(
            ListenStatsApi.VipRecordEntry("2026-12-01", "svip"),
            ListenStatsApi.VipRecordEntry("2026-12-05", "tvip"),   // 畅听不算打卡（必须独占一天：与 svip 同日的话过滤与否结果相同，变异自检抓到过）
            ListenStatsApi.VipRecordEntry("2026-11-30", "svip"),   // 上个月
            ListenStatsApi.VipRecordEntry("2026-12-07", "svip"),   // 与第一条同日重复
            ListenStatsApi.VipRecordEntry("2026-12-20", "svip"),
        )
        assertEquals(setOf(1, 7, 20), receivedDaysOfMonth(entries, year = 2026, month = 12))
        assertFalse(5 in receivedDaysOfMonth(entries, year = 2026, month = 12), "tvip 那天不算")
        // 换到 11 月看：只有 11-30 的 svip 算
        assertEquals(setOf(30), receivedDaysOfMonth(entries, year = 2026, month = 11))
        assertTrue(receivedDaysOfMonth(emptyList(), 2026, 12).isEmpty())
    }

    // ------------------------------------------------------------ 文案

    @Test
    fun `排行类型文案`() {
        assertEquals(listOf("最近一周", "全部累计"), RANKING_TYPES.map { it.second })
    }
}
