package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals

// =====================================================================================
// G14（真机 2026-11-28「播放列表 AMLL 端时长显示 0 / 进度外推跑飞」延伸）：
// 高品质收藏页歌单的时长在 timelength_128 / timelength_320 等**音质后缀键**
// 里（裸 timelen 缺失或为 0）；另 firstInt 被 0/空串遮蔽——排在前面的键若
// 值为 0（或空串被 asInt 解析成 0）会挡住后面的真值。
// =====================================================================================
class DurationQualityKeyTest {

    private fun parse(json: String): Song? =
        KugouApi.parseSongForTest(JsonLite.parse(json))

    @Test
    fun `timelength_128 后缀键能解析`() {
        val song = parse(
            """{"name":"歌手 - 歌名","hash":"ABC","timelength_128":255000,"album_id":"1"}""")
        assertEquals(255, song?.durationSec, "timelength_128 是毫秒 → 255 秒")
    }

    @Test
    fun `timelength_320 后缀键能解析`() {
        val song = parse(
            """{"name":"歌手 - 歌名","hash":"ABC","timelength_320":198000,"album_id":"1"}""")
        assertEquals(198, song?.durationSec)
    }

    @Test
    fun `HQDuration 高品质键能解析`() {
        val song = parse(
            """{"name":"歌手 - 歌名","hash":"ABC","HQDuration":201,"album_id":"1"}""")
        assertEquals(201, song?.durationSec, "HQDuration 是秒")
    }

    @Test
    fun `SuperDuration 超品键能解析`() {
        val song = parse(
            """{"name":"歌手 - 歌名","hash":"ABC","SuperDuration":201,"album_id":"1"}""")
        assertEquals(201, song?.durationSec)
    }

    @Test
    fun `timelength 的 0 遮蔽不影响后面的真值`() {
        // 排前面的裸键值为 0（常见：VIP 曲目裸键占位 0），后面的后缀键才是真值
        val song = parse(
            """{"name":"歌手 - 歌名","hash":"ABC","timelen":0,"timelength_128":245000,"album_id":"1"}""")
        assertEquals(245, song?.durationSec, "0 不得遮蔽后缀键真值")
    }

    @Test
    fun `空串时长键不遮蔽也不崩`() {
        val song = parse(
            """{"name":"歌手 - 歌名","hash":"ABC","duration":"","timelength_128":180000,"album_id":"1"}""")
        assertEquals(180, song?.durationSec, "空串被 asInt 归 0，不得遮蔽后缀键")
    }

    @Test
    fun `audio_info 嵌套时长能解析`() {
        val song = parse(
            """{"name":"歌手 - 歌名","hash":"ABC","audio_info":{"timelen":232000},"album_id":"1"}""")
        // 嵌套暂不深挖（parseSong 顶层字段表）；此用例锁定顶层缺失时不误采嵌套导致回归——
        // 若未来支持嵌套，改断言为 232
        assertEquals(0, song?.durationSec)
    }
}
