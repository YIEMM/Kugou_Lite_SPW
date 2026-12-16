package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * JsonLite 数值边界（网络与接口层复查，2026-12-13）。
 *
 * ## 背景
 *
 * 2026-12-12 那一批已经让**JSON 数字**在放得进 Long 时按 Long 保存（不丢精度）。
 * 但酷狗大量 id 是以**字符串**形式给的（`"fileid":"…"`、`"userid":"…"`、
 * `"listid":"…"`），同一条「整数不丢精度」的纪律对字符串形态没有兑现：
 * [JsonLite.asLong] / [JsonLite.asInt] 对字符串一律先转 Double 再取整，
 * 2^53 以上的整数末位被舍掉。
 *
 * 上游把某个字段从数字改成字符串（或反过来）是常态（各接口命名都不统一），
 * 所以两种形态必须给出同一个精确值。
 */
class NJsonLiteBoundaryTest {

    // ---------------------------------------------------- 字符串形态的整数

    @Test
    fun `字符串形态的 2 的 53 次方加一不丢精度`() {
        // 9007199254740993 = 2^53 + 1：Double 只能表示到 …992
        assertEquals(9007199254740993L, JsonLite.asLong("9007199254740993"))
    }

    @Test
    fun `负数字符串同样不丢精度`() {
        assertEquals(-9007199254740993L, JsonLite.asLong("-9007199254740993"))
    }

    @Test
    fun `字符串形态与数字形态给出同一个值`() {
        val json = JsonLite.parse("""{"a":"9007199254740993","b":9007199254740993}""")
        val obj = JsonLite.asObject(json)!!
        assertEquals(JsonLite.asLong(obj["b"]), JsonLite.asLong(obj["a"]), "同一数值的两种形态必须相等")
    }

    @Test
    fun `超出 Long 的数字字符串仍走 Double 兜底不抛异常`() {
        // 放不进 Long 的仍然是「一个很大的数」，不能因此让整份响应失败
        assertEquals(1.0E19.toLong(), JsonLite.asLong("10000000000000000000"))
    }

    @Test
    fun `非整数字符串保持原有取整行为`() {
        assertEquals(318L, JsonLite.asLong("318.7"))
        assertEquals(318, JsonLite.asInt("318.7"))
        assertEquals(100_000L, JsonLite.asLong("1e5"))
        assertEquals(100_000, JsonLite.asInt("1e5"))
    }

    @Test
    fun `非法与空白字符串仍回默认值`() {
        assertEquals(0L, JsonLite.asLong(""))
        assertEquals(0L, JsonLite.asLong("   "))
        assertEquals(0L, JsonLite.asLong("abc"))
        assertEquals(-7L, JsonLite.asLong("abc", -7L))
        assertEquals(0, JsonLite.asInt("abc"))
        assertEquals(3, JsonLite.asInt("", 3))
        assertNull(JsonLite.asString(null))
    }

    @Test
    fun `纯数字字符串的 asLong 优先按整数读不再先绕 Double`() {
        // 2^63 - 1：旧实现经 Double 后饱和成同一个值，新实现直接读到同一个值 —— 锁住不回退
        assertEquals(Long.MAX_VALUE, JsonLite.asLong("9223372036854775807"))
        assertEquals(Long.MIN_VALUE, JsonLite.asLong("-9223372036854775808"))
    }

    @Test
    fun `Int 取值对放不进 Int 的字符串保持饱和语义`() {
        // 旧行为：Double.toInt() 饱和。新实现 toIntOrNull 失败后仍走这条兜底
        assertEquals(Int.MAX_VALUE, JsonLite.asInt("3000000000"))
        assertEquals(Int.MIN_VALUE, JsonLite.asInt("-3000000000"))
    }

    // ---------------------------------------------------- 落到字段上

    @Test
    fun `歌曲的 fileid 以字符串给且超过 2 的 53 次方时读得准`() {
        val song = KugouApi.parseSongForTest(
            JsonLite.parse("""{"FileName":"a - b","OriSongName":"b","FileHash":"H1","fileid":"9007199254740993"}"""),
        )
        requireNotNull(song)
        assertEquals(9007199254740993L, song.fileId, "fileid 是取消收藏时真正发给上游的参数，错一位就删错歌")
    }

    @Test
    fun `刷新响应里字符串形态的 userid 原样保留`() {
        // parseRefreshResponse 走 asString：字符串不被改写，数字经 numberToPlainString 吐纯数字
        val json = JsonLite.parse("""{"status":1,"data":{"token":"TK","userid":"9007199254740993"}}""")
        assertEquals("9007199254740993", KugouApi.parseRefreshResponse(json)?.userId)
    }

    // ---------------------------------------------------- \u 转义的严格性

    @Test
    fun `反斜杠 u 转义只接受四位十六进制`() {
        // toIntOrNull(16) 会接受正负号：「反斜杠 u 加号 041」被静默读成 U+001F，
        // 「反斜杠 u 减号 123」读成一个负数码点。
        // JSON 规定转义后面必须是 4 个 HEXDIG，别的都该报 Malformed。
        // （注释里不能直接写出那个转义，见 JsonLite 文件头的 kapt 坑）
        val plus = '"' + "\\" + "u+041" + '"'
        val minus = '"' + "\\" + "u-123" + '"'
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse(plus) }
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse(minus) }
    }

    @Test
    fun `合法的代理对转义拼成一个码点`() {
        // U+1F600 = 高代理 D83D + 低代理 DE00
        val text = '"' + "\\" + "uD83D" + "\\" + "uDE00" + '"'
        val parsed = JsonLite.parse(text) as String
        assertEquals(2, parsed.length)
        assertEquals(0x1F600, parsed.codePointAt(0))
    }

    @Test
    fun `重复键后者覆盖前者`() {
        val obj = JsonLite.asObject(JsonLite.parse("""{"status":0,"status":1}"""))!!
        assertEquals(1, JsonLite.asInt(obj["status"]))
    }

    // ---------------------------------------------------- 数字形态的边界（锁定既有行为）

    @Test
    fun `Long 溢出的 JSON 数字退回 Double 而不是报错`() {
        val json = JsonLite.parse("""{"a":9223372036854775808,"b":123}""")
        val obj = JsonLite.asObject(json)!!
        assertTrue(obj["a"] is Double, "放不进 Long 的数字按 Double 保存")
        assertTrue(obj["b"] is Long, "放得进 Long 的数字必须按 Long 保存")
    }

    @Test
    fun `负数科学计数法与前导零`() {
        val obj = JsonLite.asObject(JsonLite.parse("""{"a":-0,"b":1.5e3,"c":007,"d":-12}"""))!!
        assertEquals(0L, JsonLite.asLong(obj["a"]))
        assertEquals(1500.0, obj["b"])
        assertEquals(7L, obj["c"])
        assertEquals(-12L, obj["d"])
    }

    @Test
    fun `坏数字报 Malformed`() {
        for (bad in listOf("""{"a":1.2.3}""", """{"a":-}""", """{"a":1e}""", """{"a":01e+}""", """{"a":.5}""")) {
            assertFailsWith<JsonLite.Malformed>(bad) { JsonLite.parse(bad) }
        }
    }

    @Test
    fun `嵌套深度超限报 Malformed 且深度计数会恢复`() {
        val deep = "[".repeat(300) + "]".repeat(300)
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse(deep) }
        // 深度计数在 finally 里回退：上一次超限不能影响下一次解析
        assertEquals(0L, JsonLite.parse("0"))
        val ok = "[".repeat(200) + "]".repeat(200)
        assertTrue(JsonLite.parse(ok) is List<*>)
    }
}
