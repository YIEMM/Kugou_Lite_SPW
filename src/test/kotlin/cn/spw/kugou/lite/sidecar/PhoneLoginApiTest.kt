package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PhoneLoginApiTest {

    @Test
    fun mobileValidationAcceptsValidChineseMobile() {
        assertTrue(PhoneLoginApi.isValidMobile("13800138000"))
        assertTrue(PhoneLoginApi.isValidMobile("  19912345678  "))
        assertFalse(PhoneLoginApi.isValidMobile("23800138000"))
        assertFalse(PhoneLoginApi.isValidMobile("1380013800"))
        assertFalse(PhoneLoginApi.isValidMobile("138001380001"))
        assertFalse(PhoneLoginApi.isValidMobile("1380013800a"))
        assertFalse(PhoneLoginApi.isValidMobile(""))
    }

    @Test
    fun codeValidationAccepts4To8Digits() {
        assertTrue(PhoneLoginApi.isValidCode("1234"))
        assertTrue(PhoneLoginApi.isValidCode("123456"))
        assertTrue(PhoneLoginApi.isValidCode("12345678"))
        assertFalse(PhoneLoginApi.isValidCode("123"))
        assertFalse(PhoneLoginApi.isValidCode("123456789"))
        assertFalse(PhoneLoginApi.isValidCode("12ab"))
    }

    @Test
    fun parseCaptchaSuccess() {
        val body = KugouApi.UpstreamBody(
            httpStatus = 200,
            body = JsonLite.parse("""{"status":1,"error_code":0,"data":{"count":1}}"""),
        )
        val res = PhoneLoginApi.parseCaptchaResponse(body)
        assertTrue(res.ok)
    }

    @Test
    fun parseCaptchaBusinessFailureUsesErrorMsg() {
        val raw = """{"status":0,"error_code":34185,"error_msg":"操作过于频繁"}"""
        val body = KugouApi.UpstreamBody(502, JsonLite.parse(raw))
        val res = PhoneLoginApi.parseCaptchaResponse(body)
        assertFalse(res.ok)
        assertEquals("操作过于频繁", res.message)
    }

    @Test
    fun parseLoginSuccessExtractsCredentials() {
        val raw = """{"status":1,"error_code":0,"data":{"token":"tok_abc","userid":123456,"nickname":"小明","vip_token":"vt_xyz"}}"""
        val body = KugouApi.UpstreamBody(200, JsonLite.parse(raw))
        val res = assertIs<PhoneLoginApi.LoginResult.Success>(PhoneLoginApi.parseLoginResponse(body))
        assertEquals("tok_abc", res.token)
        assertEquals("123456", res.userId)
        assertEquals("小明", res.nickname)
        assertEquals("vt_xyz", res.vipToken)
    }

    @Test
    fun parseLoginMultiAccountHandlesHttp502() {
        val raw = """{"status":0,"error_code":34175,"data":{"info_list":[{"userid":111,"nickname":"主账号","pic":"http://a/1.jpg"},{"userid":222,"nickname":"小号"}]}}"""
        val body = KugouApi.UpstreamBody(502, JsonLite.parse(raw))
        val res = assertIs<PhoneLoginApi.LoginResult.MultiAccount>(PhoneLoginApi.parseLoginResponse(body))
        assertEquals(2, res.accounts.size)
        assertEquals("111", res.accounts[0].userId)
        assertEquals("主账号", res.accounts[0].nickname)
        assertEquals("222", res.accounts[1].userId)
    }

    @Test
    fun parseLoginFailureWhenMissingToken() {
        val raw = """{"status":1,"error_code":0,"data":{"userid":123456}}"""
        val body = KugouApi.UpstreamBody(200, JsonLite.parse(raw))
        val res = assertIs<PhoneLoginApi.LoginResult.Failure>(PhoneLoginApi.parseLoginResponse(body))
        assertTrue(res.message.contains("凭证"))
    }
}
