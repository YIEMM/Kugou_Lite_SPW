package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.NTestSupport.Rep
import java.io.File
import org.junit.jupiter.api.AfterEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * 日志脱敏（2026-12-13，「已知待办」第 3 条）。
 *
 * 两个层面：
 *
 * 1. **端到端**：[KugouApi] 里只有两处会把上游回复写进日志（风控、写请求的非 2xx），都必须先过
 *    [KugouApi.redactForLog]。这里对着真实日志文件核对：让假边车在每个可能被记日志的响应里
 *    都塞进 token / vip_token / 带签名的地址，再把这一段日志原文捞出来，一个秘密都不许出现。
 *    秘密每次运行都是新造的（带纳秒戳），不会和日志文件里的旧内容撞上。
 * 2. **纯函数**：[KugouApi.redactForLog] 的覆盖面逐项钉住。
 */
class NLogRedactionTest {

    private lateinit var dir: File

    @AfterEach
    fun tearDown() {
        KugouApi.resetRefreshStateForTest()
        NTestSupport.cleanup()
    }

    /** 读 [from] 之后追加到日志文件里的全部内容。 */
    private fun logAppendedSince(log: File, from: Long): String {
        val bytes = log.readBytes()
        if (bytes.size <= from) return ""
        return String(bytes, from.toInt(), (bytes.size - from).toInt(), Charsets.UTF_8)
    }

    @Test
    fun `会被记进日志的上游回复一个秘密都不漏`(@TempDir dir: File) {
        this.dir = dir
        val token = "TKSECRET${System.nanoTime()}"
        val vip = "VIPSECRET${System.nanoTime()}"
        val uid = "UIDSECRET${System.nanoTime()}"
        val sig = "SIGSECRET${System.nanoTime()}"
        val qr = "QRSECRET${System.nanoTime()}"
        val accessKey = "AKSECRET${System.nanoTime()}"
        NTestSupport.login(dir, token = token, userId = uid, nickname = "昵称")
        AuthStore.save(token, uid, "昵称", vip)

        // 上游回复的最坏情况：凭证以字段形式出现，还藏在一条带签名的地址里
        val leaky = """{"status":0,"errcode":20028,"error":"本次请求需要验证","token":"$token",""" +
            """"vip_token":"$vip","userid":"$uid","accesskey":"$accessKey","edt":"E1",""" +
            """"url":"http://cdn.example/x.mp3?signature=$sig&token=$token"}"""
        val html = "<html><body>login failed: $token</body></html>"
        val log = Diag.logFileForTest
        val from = log.length()

        NTestSupport.FakeSidecar({ req ->
            when (req.path) {
                "/song/url" -> Rep(502, leaky) // 风控：checkAuth 记 redactForLog(body)
                "/playlist/tracks/add" -> Rep(502, leaky) // 写失败：post 记 redactForLog(text)
                "/login/token" -> Rep(502, html) // 非 JSON
                "/search/lyric" -> Rep(500, leaky) // 读请求的非 2xx
                "/login/qr/key" -> Rep(200, """{"status":1,"data":{"qrcode":"$qr","qrcode_img":"data:image/png;base64,AAAA"}}""")
                "/song/url-ok" -> Rep(200, """{"status":1,"url":["http://cdn.example/y.mp3?signature=$sig&token=$token"],"extName":"mp3"}""")
                else -> null
            }
        }).install().use {
            val song = NTestSupport.song("H1")
            assertNull(KugouApi.streamUrl(song, quality = "128"))
            assertTrue(KugouApi.lastRiskControl)
            assertFalse(KugouApi.addToPlaylist("100", song))
            assertNull(KugouApi.refreshLogin(token, uid))
            assertEquals(emptyList(), KugouApi.searchLyric("H1"))
            assertNotNull(KugouApi.qrKey())
            // 取流成功：带签名的直链绝不进日志
            val info = KugouApi.getRaw("/song/url-ok")
            assertNotNull(info)
        }

        val text = logAppendedSince(log, from)
        assertTrue(text.isNotBlank(), "这一段里应当有日志")
        for (secret in listOf(token, vip, sig, accessKey, qr)) {
            assertFalse(text.contains(secret), "日志里出现了凭证「$secret」")
        }
        // 该留的线索要留着，否则没法排障
        assertTrue(text.contains("触发酷狗风控"), text)
        assertTrue(text.contains("20028"), "错误码要留下：$text")
        assertTrue(text.contains("\"token\":\"***\""), "凭证字段应被抹成星号：$text")
    }

    // ============================================================ redactForLog 纯函数

    @Test
    fun `凭证类字段不论大小写与写法都被抹掉`() {
        // 2026-12-13 接手时修正脚手架：`secret` 与 `password` 两个键此前少了开头的引号
        // （拼接处连出来是 `,secret":"S"`，不是 JSON 字段），它们的值自然抹不掉。
        // 用例的本意是一份**合法**的 JSON，这里把引号补齐。
        val raw = """{"token":"T1","Token":"T2","vip_token":"T3","clientToken":9123,"cookie":"a=b","Cookie":"c=d",""" +
            """"secret":"S","userid":10086,"user_id":"7","session":"X","sign":"G","signature":"H","dfid":"D",""" +
            """"password":"P","pwd":"Q","accesskey":"K","access_key":"K2","verifycode":"V","qrcode":"QR"}"""
        val out = KugouApi.redactForLog(raw)
        for (v in listOf("T1", "T2", "T3", "9123", "a=b", "c=d", "S", "10086", "7", "X", "G", "H", "D", "P", "Q", "K2", "V", "QR")) {
            assertFalse(out.contains(v), "凭证值 $v 没被抹掉：$out")
        }
    }

    @Test
    fun `冒号两侧有空白 数字形态的凭证也被抹掉`() {
        val out = KugouApi.redactForLog("""{ "token" : "abc" , "userid" : 42 }""")
        assertFalse(out.contains("abc"))
        assertFalse(out.contains("42"))
        assertTrue(out.contains("***"))
    }

    @Test
    fun `藏在地址里的签名与 token 也被抹掉`() {
        val raw = """{"url":"http://cdn.example/x.mp3?signature=SIG123&token=TOK456","backupUrl":["http://cdn2/y.mp3?accesskey=AK9&token=TOK7"]}"""
        val out = KugouApi.redactForLog(raw)
        assertFalse(out.contains("SIG123"), out)
        assertFalse(out.contains("TOK456"), out)
        assertFalse(out.contains("TOK7"), out)
        assertFalse(out.contains("AK9"), out)
    }

    @Test
    fun `无关字段原样保留 错误码与文案都在`() {
        val raw = """{"status":0,"errcode":20028,"error":"本次请求需要验证","edt":"E1","stage":"/v2/post","mixsongid":318}"""
        val out = KugouApi.redactForLog(raw)
        assertEquals(raw, out)
    }

    @Test
    fun `超长回复截断到 300 字 而且先脱敏后截断`() {
        val raw = """{"padding":"${"x".repeat(400)}","token":"SECRET-AT-END"}"""
        val out = KugouApi.redactForLog(raw)
        assertTrue(out.length <= 301, "只留 300 字加一个省略号，实际 ${out.length}")
        assertFalse(out.contains("SECRET-AT-END"))
    }

    @Test
    fun `含 token 字样的非凭证键宁可多抹`() {
        // 键名匹配是子串匹配：token_count 这类也会被抹。日志里少一个计数无伤大雅，漏一个凭证不行
        val out = KugouApi.redactForLog("""{"token_count":3,"status":1}""")
        assertFalse(out.contains("token_count\":3"))
        assertTrue(out.contains("\"status\":1"))
    }
}
