package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 20028 二次安全验证的纯逻辑测试（eventid 解析 + 验证状态机 + 验证页契约）。
 *
 * 链路背景（对应 sidecar/WelfareApi.kt 的 20028 桥接）：
 * - 签到遇 20028 时文案带 `（eventid=ssaCode）`，UI 从文案解析 eventid
 *   （signIn 只回 (Boolean, String)，ssaCode 不单独透出，文案是唯一通道）；
 * - verifyInfo(eventid) 查验证格式（v_type=23 腾讯滑块 / 32 短信）；
 * - 浏览器完成滑块后用户粘贴 `KGCodeTX|{...}` 票据，submitVerifyCode 提交；
 * - 提交成功后 UI 自动重试一次 signIn（对齐 MD3 的 verifyAttempted 语义）。
 */
class WelfareVerifyTest {

    // ------------------------------------------------------ eventid 解析

    @Test
    fun `从签到失败文案解析 eventid（带勾叉前缀与全角括号）`() {
        // runWelfare 会拼 "✗ " 前缀，verifyNeededMsg 用全角括号包 eventid
        val msg = "✗ 签到需要安全验证：请完成滑块验证后重试（eventid=20261128abc123）"
        assertEquals("20261128abc123", parseVerifyEventId(msg))
    }

    @Test
    fun `无前缀的裸文案也能解析`() {
        assertEquals(
            "123456",
            parseVerifyEventId("签到需要安全验证：请完成滑块验证后重试（eventid=123456）"),
        )
    }

    @Test
    fun `eventid 在全角右括号处截断`() {
        assertEquals(
            "abc",
            parseVerifyEventId("签到需要安全验证：请完成滑块验证后重试（eventid=abc）后面还有字"),
        )
    }

    @Test
    fun `普通失败文案解析为 null`() {
        assertNull(parseVerifyEventId("✗ 今日已签到，无需重复领取"))
        assertNull(parseVerifyEventId("✗ 签到请求无响应，请稍后重试"))
    }

    @Test
    fun `20028 但无 eventid 的文案解析为 null`() {
        // ssaCode 为空时 verifyNeededMsg 落回 welfareMessage(20028)，不含 eventid=
        assertNull(parseVerifyEventId("✗ 酷狗拒绝领取：账号可能不符合资格，或该功能已停用"))
    }

    @Test
    fun `eventid 后跟空格也截断`() {
        assertEquals("abc123", parseVerifyEventId("eventid=abc123 其余文本"))
    }

    @Test
    fun `eventid 键存在但值为空返回 null`() {
        assertNull(parseVerifyEventId("（eventid=）"))
    }

    // ------------------------------------------------------ 验证状态机

    private val idle = WelfareVerifyState.Idle

    @Test
    fun `begin 后进入查询验证格式态并携带 eventid`() {
        val s = beginVerify(idle, "e1")
        assertEquals(WelfareVerifyState.LoadingInfo("e1"), s)
    }

    @Test
    fun `查询到 v_type 23 且 txappid 非空进入等待票据态`() {
        val s = onVerifyInfo(beginVerify(idle, "e1"), vType = 23, txappid = "1986032526")
        assertEquals(WelfareVerifyState.AwaitTicket("e1", 23, "1986032526"), s)
    }

    @Test
    fun `txappid 为空判定为链路失败（MD3 同款口径）`() {
        val s = onVerifyInfo(beginVerify(idle, "e1"), vType = 23, txappid = "")
        assertEquals(WelfareVerifyState.VerifyFailed("e1", VERIFY_INFO_FAIL_MSG), s)
    }

    @Test
    fun `v_type 32 短信类型暂不支持（对齐 MD3 仅实现滑块）`() {
        val s = onVerifyInfo(beginVerify(idle, "e1"), vType = 32, txappid = "1986032526")
        assertEquals(WelfareVerifyState.Unsupported("e1", 32), s)
    }

    @Test
    fun `查询请求失败进入失败态`() {
        val s = onVerifyInfoFailed(beginVerify(idle, "e1"))
        assertEquals(WelfareVerifyState.VerifyFailed("e1", VERIFY_INFO_FAIL_MSG), s)
    }

    @Test
    fun `非空票据提交进入提交态`() {
        val awaiting = WelfareVerifyState.AwaitTicket("e1", 23, "app1")
        val s = startSubmit(awaiting, "KGCodeTX|{\"ticket\":\"t\",\"randstr\":\"r\",\"txappid\":\"app1\"}")
        assertTrue(s is WelfareVerifyState.Submitting)
        assertEquals("KGCodeTX|{\"ticket\":\"t\",\"randstr\":\"r\",\"txappid\":\"app1\"}", s.code)
    }

    @Test
    fun `空白票据不进入提交态`() {
        val awaiting = WelfareVerifyState.AwaitTicket("e1", 23, "app1")
        assertEquals(awaiting, startSubmit(awaiting, "   "))
    }

    @Test
    fun `非等待票据态不能提交`() {
        assertEquals(idle, startSubmit(idle, "code"))
    }

    @Test
    fun `提交成功进入完成态`() {
        val submitting = WelfareVerifyState.Submitting("e1", 23, "app1", "code")
        assertEquals(WelfareVerifyState.Done, onSubmitResult(submitting, ok = true))
    }

    @Test
    fun `提交失败回到等待票据态允许重新粘贴`() {
        val submitting = WelfareVerifyState.Submitting("e1", 23, "app1", "code")
        assertEquals(WelfareVerifyState.AwaitTicket("e1", 23, "app1"), onSubmitResult(submitting, ok = false))
    }

    // ------------------------------------------------------ 验证网页契约

    @Test
    fun `验证页加载腾讯 TCaptcha 官方脚本`() {
        assertTrue(buildCaptchaHtml("1986032526").contains("turing.captcha.qcloud.com/TCaptcha.js"))
    }

    @Test
    fun `验证页内嵌 txappid`() {
        assertTrue(buildCaptchaHtml("1986032526").contains("1986032526"))
    }

    @Test
    fun `验证页按 KGCodeTX 前缀拼 verifycode 并含 ticket randstr 字段`() {
        val html = buildCaptchaHtml("1986032526")
        // 酷狗要求的 verifycode 契约：KGCodeTX|{ticket,randstr,txappid}（verify.rs / MD3 同款）
        assertTrue(html.contains("KGCodeTX|"))
        assertTrue(html.contains("ticket"))
        assertTrue(html.contains("randstr"))
    }

    @Test
    fun `验证页把 verifycode 展示出来供复制`() {
        // 浏览器方案的关键：滑块回调只发生在页面 JS 里，必须把票据显示出来让用户带回插件
        assertTrue(buildCaptchaHtml("1986032526").contains("textarea"))
    }

    @Test
    fun `txappid 只允许安全字符防止注入`() {
        assertEquals("1986_03-25", safeTxappid("1986_03-25"))
        assertNull(safeTxappid("<script>"))
        assertNull(safeTxappid("a b"))
        assertNull(safeTxappid("\"onload="))
        assertNull(safeTxappid(""))
    }

    // ------------------------------------------------------ WebView2 helper 主路径
    // helper 协议：stdout 输出一行 {"ticket":"KGCodeTX|..."}（成功）或
    // {"ticket":""}（超时/取消）后退出；Kotlin 解析后自动提交。

    @Test
    fun `helper 命令行包含 exe 路径与 txappid 超时参数`() {
        val exe = java.io.File("C:/x/verify_helper.exe")
        val cmd = buildHelperCommand(exe, "1986032526", 300)
        assertEquals(
            listOf(exe.absolutePath, "--txappid", "1986032526", "--timeout", "300"),
            cmd,
        )
    }

    @Test
    fun `helper 超时参数被夹紧在 30 到 600 秒`() {
        val low = buildHelperCommand(java.io.File("e.exe"), "a", 5)
        assertEquals("30", low[low.size - 1])
        val high = buildHelperCommand(java.io.File("e.exe"), "a", 9999)
        assertEquals("600", high[high.size - 1])
    }

    @Test
    fun `helper 默认超时是 300 秒`() {
        assertEquals(300, DEFAULT_HELPER_TIMEOUT_SEC)
    }

    @Test
    fun `解析 helper 成功输出中的票据（嵌套 JSON 转义）`() {
        // serde_json 序列化：ticket 值本身是 KGCodeTX|{...}，双引号被转义
        val out = """{"ticket":"KGCodeTX|{\"ticket\":\"t1\",\"randstr\":\"r1\",\"txappid\":\"a\"}"}"""
        assertEquals(
            """KGCodeTX|{"ticket":"t1","randstr":"r1","txappid":"a"}""",
            parseHelperTicket(out),
        )
    }

    @Test
    fun `helper 超时输出空票据解析为 null`() {
        assertNull(parseHelperTicket("""{"ticket":""}"""))
        assertNull(parseHelperTicket(""))
    }

    @Test
    fun `helper 启动失败输出 error 对象解析为 null`() {
        assertNull(parseHelperTicket("""{"error":"WebView2 runtime missing"}"""))
        assertNull(parseHelperTicket("not json at all"))
    }

    @Test
    fun `helper exe 资源名与打包路径一致`() {
        assertEquals("verify_helper.exe", HELPER_EXE_NAME)
        assertEquals("native/verify_helper.exe", HELPER_RESOURCE_PATH)
    }
}
