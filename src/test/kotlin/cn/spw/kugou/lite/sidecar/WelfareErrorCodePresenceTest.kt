package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 福利判定的「error_code==0 算成功」只对**明确写了** error_code 的回包成立（2026-12-13）。
 *
 * 边车自己没把请求送达上游时回的是 HTTP 502 + `{"status":0,"msg":{}}`，里面没有 error_code
 * （request.rs `transport_error`；「边车空闲后第一个请求立刻 502」就是这一种）。
 * [parseYouthResp] 对缺失的 error_code 缺省成 0，不区分的话这种回包就成了「签到成功」。
 * 参照实现（MD3 脚本）里字段缺失并不等于 0 —— 是这个移植把语义带偏了。
 * 端到端的签到流程见 `WelfareSignInTest`「三之二」。
 */
class WelfareErrorCodePresenceTest {

    private val missing = YouthResp(status = 0, errorCode = 0, errorMsg = "", ssaCode = "", hasErrorCode = false)
    private val explicitZero = YouthResp(status = 0, errorCode = 0, errorMsg = "", ssaCode = "", hasErrorCode = true)

    @Test
    fun `解析：有没有 error_code 这个字段是分开记的`() {
        assertTrue(parseYouthResp(JsonLite.parse("""{"status":0,"error_code":0}""")).hasErrorCode)
        assertTrue(parseYouthResp(JsonLite.parse("""{"status":0,"error_code":131001}""")).hasErrorCode)
        assertFalse(parseYouthResp(JsonLite.parse("""{"status":0,"msg":{}}""")).hasErrorCode)
        assertFalse(parseYouthResp(JsonLite.parse("""{"status":1}""")).hasErrorCode)
        assertFalse(parseYouthResp("<html>busy</html>").hasErrorCode)
        assertFalse(parseYouthResp(null).hasErrorCode)
    }

    @Test
    fun `判定：error_code 缺失时 status 不为 1 一律不算成功`() {
        assertEquals(ClaimVerdict.FAILURE, classifyClaim(missing))
        assertEquals(ClaimVerdict.FAILURE, classifyUpgrade(missing))
    }

    @Test
    fun `判定：error_code 明确为 0 仍然算成功（对齐 MD3 claimOk）`() {
        assertEquals(ClaimVerdict.SUCCESS, classifyClaim(explicitZero))
        assertEquals(ClaimVerdict.UPGRADE_OK, classifyUpgrade(explicitZero))
    }

    @Test
    fun `判定：status 为 1 时成功，不看 error_code`() {
        val ok = YouthResp(status = 1, errorCode = 0, errorMsg = "", ssaCode = "", hasErrorCode = false)
        assertEquals(ClaimVerdict.SUCCESS, classifyClaim(ok))
        assertEquals(ClaimVerdict.UPGRADE_OK, classifyUpgrade(ok))
    }

    @Test
    fun `缺失 error_code 的回包落在「其余失败」：文案落回本地码表，业务分支不受影响`() {
        assertEquals(welfareMessage(0), friendlyWelfareMsg(missing))
        assertEquals(
            ClaimVerdict.ALREADY,
            classifyClaim(parseYouthResp(JsonLite.parse("""{"status":0,"error_code":131001}"""))),
        )
    }
}
