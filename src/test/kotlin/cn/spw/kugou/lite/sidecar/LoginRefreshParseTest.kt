package cn.spw.kugou.lite.sidecar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * token 自动刷新（P0）与手动导入校验路径（P1）的解析层测试。
 *
 * ## 对照基准
 *
 * 上游 md3 `refreshLogin`（kugou_api_client.dart:3911）：
 * `GET /login/token?token=&userid=`，`status==1` 且 `data.token/userid` 同时存在才算成功，
 * `vip_token` 缺失不影响。rust 边车 `handle_token`（login.rs:618）透传上游
 * `{status, data:{token, userid, vip_token, ...}}`，业务失败被包成 HTTP 502 + `status:0`。
 *
 * 解析函数是纯函数：输入 JSON 树（[JsonLite.parse] 结果），不触网。
 */
class LoginRefreshParseTest {

    // ---------------------------------------------------- parseRefreshResponse

    @Test
    fun `刷新响应解析出新登录态`() {
        val json = JsonLite.parse(
            "{\"status\":1,\"data\":{\"token\":\"TK1\",\"userid\":\"12345\",\"vip_token\":\"VT\",\"vip_type\":\"2\"}}",
        )
        val r = KugouApi.parseRefreshResponse(json)
        assertNotNull(r)
        assertEquals("TK1", r!!.token)
        assertEquals("12345", r.userId)
        assertEquals("VT", r.vipToken)
        // login_by_token 响应不带昵称，保留现有昵称由调用方负责
        assertNull(r.nickname)
    }

    @Test
    fun `userid 为数字时也能解析`() {
        // JsonLite 把整数解析成 Double，userid 必须转回不带 .0 的字符串
        val json = JsonLite.parse(
            "{\"status\":1,\"data\":{\"token\":\"TK\",\"userid\":211417224}}",
        )
        assertEquals("211417224", KugouApi.parseRefreshResponse(json)!!.userId)
    }

    @Test
    fun `vip_token 缺失不影响刷新成功`() {
        val json = JsonLite.parse(
            "{\"status\":1,\"data\":{\"token\":\"TK\",\"userid\":\"1\"}}",
        )
        val r = KugouApi.parseRefreshResponse(json)
        assertNotNull(r)
        assertNull(r!!.vipToken)
    }

    @Test
    fun `缺 token 的刷新响应无效`() {
        val json = JsonLite.parse(
            "{\"status\":1,\"data\":{\"userid\":\"1\"}}",
        )
        assertNull(KugouApi.parseRefreshResponse(json))
    }

    @Test
    fun `缺 userid 的刷新响应无效`() {
        val json = JsonLite.parse(
            "{\"status\":1,\"data\":{\"token\":\"TK\"}}",
        )
        assertNull(KugouApi.parseRefreshResponse(json))
    }

    @Test
    fun `业务失败的刷新响应无效`() {
        // rust 把上游业务错误包成 status:0（可能带 error_code 20017）
        val json = JsonLite.parse("{\"status\":0,\"error_code\":20017,\"errcode\":20017}")
        assertNull(KugouApi.parseRefreshResponse(json))
    }

    @Test
    fun `空 token 或空 userid 视为无效`() {
        val json = JsonLite.parse(
            "{\"status\":1,\"data\":{\"token\":\"\",\"userid\":\"1\"}}",
        )
        assertNull(KugouApi.parseRefreshResponse(json))
    }

    @Test
    fun `非对象输入返回 null`() {
        assertNull(KugouApi.parseRefreshResponse(null))
        assertNull(KugouApi.parseRefreshResponse("garbage"))
        assertNull(KugouApi.parseRefreshResponse(listOf(1, 2)))
    }

    // ---------------------------------------------------- needsLoginBody（失效检测判定）

    @Test
    fun `三种失效码触发刷新判定`() {
        assertTrue(KugouApi.needsLoginBody("{\"error_code\":20017}"))
        assertTrue(KugouApi.needsLoginBody("{\"error_code\":20018}"))
        assertTrue(KugouApi.needsLoginBody("{\"errcode\":20028}"))
        assertTrue(KugouApi.needsLoginBody("本次请求需要验证"))
    }

    @Test
    fun `普通响应不触发刷新判定`() {
        assertFalse(KugouApi.needsLoginBody("{\"status\":1,\"data\":{}}"))
        assertFalse(KugouApi.needsLoginBody(""))
        // 20021 之类无关错误码不能误判
        assertFalse(KugouApi.needsLoginBody("{\"error_code\":20021}"))
    }
}

/**
 * 手动导入校验路径（P1）：先调 refreshLogin 验真伪，无效**不落盘**。
 *
 * 编排函数 [KugouApi.importManualToken] 注入刷新函数（AuthStore 由测试自行 configure），测试用假实现验证：
 * - 校验失败 → 返回 null 且 AuthStore 保持原样（绝不写盘）；
 * - 校验成功 → AuthStore 已重写为新 token。
 */
class ManualImportTest {

    private fun resetAuth(dir: File) {
        AuthStore.clear()
        AuthStore.configure(dir)
    }

    @Test
    fun `校验失败不落盘且返回 null`(@TempDir dir: File) {
        resetAuth(dir)
        AuthStore.save("OLD", "OLDUID", "旧昵称")
        var called = 0
        val result = KugouApi.importManualToken("BAD", "BADUID") { _, _ ->
            called++
            null
        }
        assertNull(result, "无效 token 必须返回 null 让 UI 报「token 无效」")
        assertEquals(1, called, "校验只调一次刷新")
        assertEquals("OLD", AuthStore.token, "校验失败绝不能动现有登录态")
        assertEquals("OLDUID", AuthStore.userId)
        assertEquals("旧昵称", AuthStore.nickname)
    }

    @Test
    fun `校验成功重写登录态`(@TempDir dir: File) {
        resetAuth(dir)
        val result = KugouApi.importManualToken("NEW", "NEWUID") { t, u ->
            assertEquals("NEW", t)
            assertEquals("NEWUID", u)
            KugouApi.RefreshedLogin("REFRESHED", u, "VT-9", null)
        }
        assertEquals("NEWUID", result, "成功时返回账号描述供 UI 展示")
        assertEquals("REFRESHED", AuthStore.token, "落盘的应是刷新后的新 token")
        assertEquals("NEWUID", AuthStore.userId)
        assertEquals("VT-9", AuthStore.vipToken)
        // 文件里也不能有明文 token
        val props = File(dir, "auth.properties").readText()
        assertFalse(props.contains("REFRESHED"))
        assertFalse(props.contains("VT-9"))
    }

    @Test
    fun `空白输入直接拒绝不发请求`(@TempDir dir: File) {
        resetAuth(dir)
        AuthStore.save("OLD", "OLDUID", null)
        var called = 0
        assertNull(KugouApi.importManualToken("  ", "U") { _, _ -> called++; null })
        assertNull(KugouApi.importManualToken("T", "") { _, _ -> called++; null })
        assertEquals(0, called, "空白输入不该发起网络请求")
        assertEquals("OLD", AuthStore.token)
    }
}

/**
 * AuthStore 的 vip_token 可选键（P0）：加密落盘、旧文件兼容。
 */
class AuthStoreVipTokenTest {

    @Test
    fun `save 携带 vip_token 加密落盘并可回读`(@TempDir dir: File) {
        AuthStore.clear()
        AuthStore.configure(dir)
        AuthStore.save("T1", "U1", "昵称", "VIP-SECRET")
        assertEquals("VIP-SECRET", AuthStore.vipToken)
        // 文件里是密文
        val raw = File(dir, "auth.properties").readText()
        assertFalse(raw.contains("VIP-SECRET"), "vip_token 必须加密存储")
        assertTrue(raw.contains("vipTokenEnc"))
        // 重新加载（模拟重启）恢复。注意不能 clear()：它会删掉 auth.properties
        // 文件本身；configure() → load() 会用文件内容覆写全部内存字段。
        AuthStore.configure(dir)
        assertEquals("T1", AuthStore.token)
        assertEquals("VIP-SECRET", AuthStore.vipToken)
        assertEquals("昵称", AuthStore.nickname)
    }

    @Test
    fun `save 不带 vip_token 保留现有值`(@TempDir dir: File) {
        AuthStore.clear()
        AuthStore.configure(dir)
        AuthStore.save("T1", "U1", null, "KEEP")
        AuthStore.save("T2", "U1", null)
        assertEquals("KEEP", AuthStore.vipToken, "默认参数语义：null = 保留，旧调用方零影响")
        AuthStore.configure(dir)
        assertEquals("T2", AuthStore.token)
        assertEquals("KEEP", AuthStore.vipToken)
    }

    @Test
    fun `save 空串清除 vip_token`(@TempDir dir: File) {
        AuthStore.clear()
        AuthStore.configure(dir)
        AuthStore.save("T1", "U1", null, "OLD")
        AuthStore.save("T2", "U1", null, "")
        assertNull(AuthStore.vipToken)
        AuthStore.clear()
        AuthStore.configure(dir)
        assertNull(AuthStore.vipToken)
    }

    @Test
    fun `旧文件（无 vip_token 键）加载兼容`(@TempDir dir: File) {
        // 用 Properties.store 构造旧文件——Properties.load 按 ISO-8859-1 解码，
        // 手写 UTF-8 中文昵称必乱码；真实旧文件本来就是 store 的转义产物。
        val enc = TokenCryptor(dir).encrypt("OLD-TOKEN")!!
        val legacy = java.util.Properties().apply {
            setProperty("tokenEnc", enc)
            setProperty("userid", "42")
            setProperty("nickname", "老用户")
        }
        java.io.FileOutputStream(File(dir, "auth.properties")).use { legacy.store(it, "legacy") }
        AuthStore.configure(dir)
        assertEquals("OLD-TOKEN", AuthStore.token)
        assertEquals("42", AuthStore.userId)
        assertEquals("老用户", AuthStore.nickname)
        assertNull(AuthStore.vipToken, "旧文件没有 vip_token，不得炸出异常")
        AuthStore.clear()
    }
}
