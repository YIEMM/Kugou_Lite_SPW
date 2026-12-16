package cn.spw.kugou.lite.diag

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 日志出口兜底脱敏（2026-12-13）。
 *
 * ## 为什么要做在出口
 *
 * 「日志里不能出现 token」是红线，但此前只靠各调用点自觉调 `KugouApi.redactForLog`
 * （全仓 3 处调用）。任何一条新加的日志把上游回复、请求地址或异常信息原样拼进去，
 * token 就落盘了 —— 而这个文件正是用户反馈问题时会附上的。所以 [Diag.write] 统一过一遍：
 * 认得出的凭证字段一律抹成 `***`，与调用点那一份口径一致（宁可多抹，不可漏一个）。
 *
 * 用例都是端到端的：真写一行日志、再从日志文件里读回来核对。
 */
class DiagRedactTest {

    /** 写一行带探针的日志，把这一行从日志文件里读回来。 */
    private fun logged(msg: String): String {
        val probe = "REDACT-PROBE-" + System.nanoTime()
        Diag.info("redact", "$probe $msg")
        return Diag.logFileForTest.useLines { seq -> seq.last { it.contains(probe) } }
    }

    @Test
    fun `请求地址查询串里的 token 不落盘`() {
        val line = logged("请求失败 url=http://127.0.0.1:1/song/url?hash=ABCDEF&token=SECRET1&album_id=7")
        assertFalse(line.contains("SECRET1"), line)
        assertTrue(line.contains("token=***"), line)
        assertTrue(line.contains("hash=ABCDEF"), "不是凭证的参数要留着，否则日志没法排查：$line")
    }

    @Test
    fun `上游回复 JSON 里的凭证字段不落盘`() {
        val line = logged("""上游回复 {"errcode":20028,"token":"SECRET2","userid":12345678,"nickname":"小明"}""")
        assertFalse(line.contains("SECRET2"), line)
        assertFalse(line.contains("12345678"), line)
        assertTrue(line.contains("\"token\":\"***\""), line)
        assertTrue(line.contains("\"nickname\":\"小明\""), "不是凭证的字段要留着：$line")
        assertTrue(line.contains("\"errcode\":20028"), line)
    }

    @Test
    fun `键值对形态的凭证不落盘`() {
        val line = logged("请求参数 {hash=ABCDEF, dfid=SECRET3, user_id=SECRET4, cookie=SECRET5}")
        assertFalse(line.contains("SECRET3"), line)
        assertFalse(line.contains("SECRET4"), line)
        assertFalse(line.contains("SECRET5"), line)
        assertTrue(line.contains("hash=ABCDEF"), line)
    }

    @Test
    fun `网络域补的键名在出口也抹：口径与调用点那份一致`() {
        // 2026-12-13：KugouApi.redactForLog 这一批补了 accesskey / verifycode / qrcode / password / pwd
        // （歌词的 accesskey、二次验证的验证码、扫码登录的轮询 key）。出口是最后一道网，键名不能比调用点少。
        val json = logged("""上游回复 {"accesskey":"SECRET9","verifycode":"SECRET10","qrcode":"SECRET11","password":"SECRET12","pwd":"SECRET13","status":1}""")
        for (s in listOf("SECRET9", "SECRET10", "SECRET11", "SECRET12", "SECRET13")) assertFalse(json.contains(s), json)
        assertTrue(json.contains("\"status\":1"), "不是凭证的字段要留着：$json")
        val kv = logged("歌词参数 accesskey=SECRET14&verifycode=SECRET15&qrcode=SECRET16&password=SECRET17&pwd=SECRET18&hash=ABCDEF")
        for (s in listOf("SECRET14", "SECRET15", "SECRET16", "SECRET17", "SECRET18")) assertFalse(kv.contains(s), kv)
        assertTrue(kv.contains("hash=ABCDEF"), kv)
    }

    @Test
    fun `Authorization 头不落盘`() {
        val line = logged("header Authorization: Bearer SECRET6.SECRET6")
        assertFalse(line.contains("SECRET6"), line)
        assertTrue(line.contains("Bearer ***"), line)
    }

    @Test
    fun `异常信息与堆栈里的凭证也不落盘`() {
        val probe = "REDACT-PROBE-" + System.nanoTime()
        val e = RuntimeException("connect failed: https://kugou.example/api?signature=SECRET7&x=1")
        Diag.error("redact", "$probe 取流异常", e)
        // error() 写两行：文案一行、异常与堆栈一行（堆栈后续行以 tab 开头）
        val lines = Diag.logFileForTest.readLines()
        val at = lines.indexOfFirst { it.contains(probe) }
        assertTrue(at >= 0, "应能读到这一条错误日志")
        val block = lines.drop(at).take(3)
        assertTrue(block.size >= 2 && block[1].contains("RuntimeException"), "第二行应是异常信息：${block.joinToString("\n")}")
        assertTrue(block.none { it.contains("SECRET7") }, block.joinToString("\n"))
    }

    @Test
    fun `普通日志一字不改`() {
        val msg = "播放历史上报完成：kugou-ABCDEF123456（阈值 60s）isPlaying=true position=1500ms " +
            "sinceSwitch=800ms download=false 登录=true 用户=小明 cur_mark=99999998 album_audio_id=108433450"
        assertTrue(logged(msg).endsWith(" $msg"), "没有凭证的日志不能被改动：${logged(msg)}")
    }

    @Test
    fun `已经抹过的再过一遍也不变，空值不动`() {
        val line = logged("token=*** token=SECRET8&x=1 token=&y=2 token=\"\"")
        assertFalse(line.contains("SECRET8"), line)
        assertTrue(line.contains("token=*** token=***&x=1 token=&y=2 token=\"\""), line)
    }

    @Test
    fun `畸形的消息也不会让日志出口出事`() {
        // 落单的代理项、超长的无空格串、只有分隔符：都不能抛异常
        val weird = Char(0xD83D).toString() + " token=" + "x".repeat(200_000) + " &&&& \"\"\"\" ::: " + Char(0xD83D)
        val line = logged(weird)
        assertFalse(line.contains("token=" + "x".repeat(50)), "超长凭证也要被抹掉")
        val probe = "REDACT-PROBE-" + System.nanoTime()
        Diag.info("redact", "$probe ${Char(0xD83D)} = : ")
        assertTrue(Diag.logFileForTest.useLines { seq -> seq.any { it.contains(probe) } })
    }
}
