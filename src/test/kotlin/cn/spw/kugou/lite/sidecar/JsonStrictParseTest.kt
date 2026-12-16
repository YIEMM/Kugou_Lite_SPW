package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [JsonLite] 解析严格性与整数精度（2026-12-12，交接文档遗留缺陷）。
 *
 * 三条都是 [cn.spw.kugou.lite.audit.BugProbeTest] 里曾经的「缺陷锁定」用例翻正后的补充回归：
 *
 * - probe04：顶层值之后的尾随垃圾被静默接受 —— 截断 / 拼接错的响应会被当成合法数据；
 * - probe05：超过 2^53 的整数按 Double 存，末位丢精度（fileid 等长整型 id 会错）；
 * - probe11：`asString` 对 ≥ 1e15 的整数吐科学计数法，拼进 URL 就废了。
 */
class JsonStrictParseTest {

    // ---------------------------------------------------------------- 尾随内容

    @Test
    fun `顶层值之后还有内容必须报错`() {
        assertFailsWith<JsonLite.Malformed>("尾随垃圾不该被静默接受") {
            JsonLite.parse("""{"status":1} this-is-not-json""")
        }
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse("""{"a":1}{"a":2}""") }
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse("[1,2]x") }
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse("1 2") }
    }

    @Test
    fun `首尾空白与换行仍然合法`() {
        assertEquals(1, JsonLite.asInt(JsonLite.dig(JsonLite.parse("  {\"status\":1}  \n\t "), "status")))
        assertEquals(1, JsonLite.asInt(JsonLite.dig(JsonLite.parse("\n{\"status\":1}\r\n"), "status")))
        assertEquals(7L, JsonLite.asLong(JsonLite.parse(" 7 ")))
    }

    @Test
    fun `UTF-8 BOM 不影响解析`() {
        // 上游偶尔带 BOM（记事本改过的本地文件、某些网关）；旧实现把 BOM 当非法字符直接拒掉
        val text = Char(0xFEFF) + """{"status":1,"name":"x"}"""
        val root = JsonLite.parse(text)
        assertEquals(1, JsonLite.asInt(JsonLite.dig(root, "status")))
        assertEquals("x", JsonLite.asString(JsonLite.dig(root, "name")))
    }

    @Test
    fun `空输入与只有空白的输入报错`() {
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse("") }
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse("   \n ") }
    }

    @Test
    fun `结构错误仍然报错`() {
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse("""{"a":1,}""") }
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse("""{"a" 1}""") }
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse("""[1 2]""") }
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse("""{"a":}""") }
    }

    // ---------------------------------------------------------------- 整数精度

    @Test
    fun `超过 2 的 53 次方的整数不丢精度`() {
        val root = JsonLite.parse("""{"fileid":9007199254740993}""")
        assertEquals(9007199254740993L, JsonLite.asLong(JsonLite.dig(root, "fileid")))
        assertEquals("9007199254740993", JsonLite.asString(JsonLite.dig(root, "fileid")))
    }

    @Test
    fun `Long 边界附近的整数原样保留`() {
        assertEquals(Long.MAX_VALUE, JsonLite.asLong(JsonLite.parse("9223372036854775807")))
        assertEquals("9223372036854775807", JsonLite.asString(JsonLite.parse("9223372036854775807")))
        assertEquals(Long.MIN_VALUE, JsonLite.asLong(JsonLite.parse("-9223372036854775808")))
        // 超出 Long 的整数退回 Double（不丢「是个很大的数」这个事实，也不抛）：
        // 输出仍是纯数字串（20 位），不带指数
        val huge = JsonLite.asString(JsonLite.parse("12345678901234567890"))!!
        assertEquals(20, huge.length, "超出 Long 的整数也应输出纯数字：$huge")
        assertTrue(huge.all { it.isDigit() }, "不得出现科学计数法：$huge")
        // 非整数的 -0.0 不带负号
        assertEquals("0", JsonLite.asString(JsonLite.parse("-0.0")))
    }

    @Test
    fun `15 位以上的整数 id 不变成科学计数法`() {
        val root = JsonLite.parse("""{"album_audio_id":1234567890123456,"small":211417224}""")
        assertEquals("1234567890123456", JsonLite.asString(JsonLite.dig(root, "album_audio_id")))
        assertEquals("211417224", JsonLite.asString(JsonLite.dig(root, "small")))
    }

    @Test
    fun `负整数与零`() {
        assertEquals("-123456789012345678", JsonLite.asString(JsonLite.parse("-123456789012345678")))
        assertEquals(0L, JsonLite.asLong(JsonLite.parse("0")))
        assertEquals("0", JsonLite.asString(JsonLite.parse("-0")))
    }

    @Test
    fun `小数与指数仍是小数`() {
        assertEquals(1.5, JsonLite.parse("1.5"))
        assertEquals("1.5", JsonLite.asString(JsonLite.parse("1.5")))
        // 1e3 是 Double 1000.0：整数值的小数照旧吐不带 .0 的字符串
        assertEquals("1000", JsonLite.asString(JsonLite.parse("1e3")))
        assertEquals(0.1, JsonLite.parse("0.1"))
        assertEquals(-2.25, JsonLite.parse("-2.25"))
    }

    @Test
    fun `取值辅助对长整数仍然容错`() {
        val root = JsonLite.parse("""{"a":9007199254740993,"b":"123456789012345678901234567890","c":true}""")
        // 字符串形式的数字仍按旧的宽松口径转（Double 精度，行为不变）
        assertTrue(JsonLite.asLong(JsonLite.dig(root, "b")) > 0L)
        assertEquals(true, JsonLite.asBoolean(JsonLite.dig(root, "c")))
        assertNull(JsonLite.asString(JsonLite.dig(root, "nope")))
        // 远超 Int 的整数 asInt 不抛（截断，与 Double.toInt 的饱和口径不必一致，只要求不炸）
        JsonLite.asInt(JsonLite.dig(root, "a"))
    }

    @Test
    fun `大整数 id 拼进请求参数不变形`() {
        // 真实用法：KugouApi.firstString 把数字 id 转成字符串再拼 query
        val root = JsonLite.parse("""{"data":{"info":[{"listid":1234567890123456,"name":"歌单"}]}}""")
        val info = JsonLite.asArray(JsonLite.dig(root, "data", "info"))!!.first()
        val obj = JsonLite.asObject(info)!!
        assertEquals("1234567890123456", JsonLite.asString(obj["listid"]))
        assertEquals(1234567890123456L, JsonLite.asLong(obj["listid"]))
    }
}
