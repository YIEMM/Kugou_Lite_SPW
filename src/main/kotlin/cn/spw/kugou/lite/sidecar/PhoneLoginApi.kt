package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag

/**
 * 手机号验证码登录 API（`/captcha/sent` + `/login/cellphone`）。
 *
 * 严格遵循 R17：所有酷狗服务端通信与签名均由 `sidecar/rust` 完成，
 * 本文件只负责参数校验、通过 [KugouApi.getJsonAllowBizError] 调用本地边车、
 * 以及解析响应（含多账号 `error_code = 34175` 分支）。
 */
object PhoneLoginApi {

    private const val TAG = "phone-login"

    /** 酷狗服务端多账号错误码：同一手机号绑定多个账号时返回，需选定 userid 后重提。 */
    internal const val ERROR_MULTI_ACCOUNT = 34175

    /** 短信验证码重发冷却秒数。 */
    internal const val CAPTCHA_COOLDOWN_SEC = 60

    /** 发送验证码结果。 */
    data class CaptchaSendResult(
        val ok: Boolean,
        val message: String,
    )

    /** 多账号候选条目（`error_code = 34175` 时由 `data.info_list` 返回）。 */
    data class AccountOption(
        val userId: String,
        val nickname: String,
        val pic: String = "",
    )

    /** 手机号登录结果。 */
    sealed class LoginResult {
        data class Success(
            val token: String,
            val userId: String,
            val nickname: String?,
            val vipToken: String?,
        ) : LoginResult()

        data class MultiAccount(
            val accounts: List<AccountOption>,
        ) : LoginResult()

        data class Failure(
            val message: String,
            val errorCode: Int = 0,
        ) : LoginResult()
    }

    /** 校验中国大陆 11 位手机号（纯函数）。 */
    internal fun isValidMobile(raw: String): Boolean {
        val m = raw.trim()
        return m.length == 11 && m[0] == '1' && m.all { it.isDigit() }
    }

    /** 校验短信验证码（4~8 位数字，纯函数）。 */
    internal fun isValidCode(raw: String): Boolean {
        val c = raw.trim()
        return c.length in 4..8 && c.all { it.isDigit() }
    }

    /**
     * 解析 `/captcha/sent` 响应。
     *
     * 上游约定：`status == 1` 且 `error_code == 0` 视为发送成功；
     * 其余情况优先展示 `error_msg` / `data` / `error` 中的可读信息。
     */
    internal fun parseCaptchaResponse(body: KugouApi.UpstreamBody?): CaptchaSendResult {
        if (body == null) {
            return CaptchaSendResult(false, KugouApi.lastError ?: "发送失败：网络或边车异常")
        }
        val obj = JsonLite.asObject(body.body)
            ?: return CaptchaSendResult(false, "发送失败：响应格式异常（HTTP ${body.httpStatus}）")
        val status = JsonLite.asInt(obj["status"])
        val errCode = JsonLite.asInt(obj["error_code"])
            .takeIf { it != 0 } ?: JsonLite.asInt(obj["errcode"])
        if (status == 1 && errCode == 0) {
            return CaptchaSendResult(true, "验证码已发送，请注意查收")
        }
        val msg = extractErrorMessage(obj, body.httpStatus)
        return CaptchaSendResult(false, msg)
    }

    /**
     * 解析 `/login/cellphone` 响应。
     *
     * 注意：Rust 边车会把多账号响应（`error_code = 34175`）包成 HTTP 502，
     * 所以必须走 [KugouApi.getJsonAllowBizError] 读取错误流 JSON，再在此处判断。
     */
    internal fun parseLoginResponse(body: KugouApi.UpstreamBody?): LoginResult {
        if (body == null) {
            return LoginResult.Failure(KugouApi.lastError ?: "登录失败：网络或边车异常")
        }
        val obj = JsonLite.asObject(body.body)
            ?: return LoginResult.Failure("登录失败：响应格式异常（HTTP ${body.httpStatus}）")

        val status = JsonLite.asInt(obj["status"])
        val errCode = JsonLite.asInt(obj["error_code"])
            .takeIf { it != 0 } ?: JsonLite.asInt(obj["errcode"])

        // 1) 多账号选择分支（即使 HTTP 502 也携带 data.info_list）
        if (errCode == ERROR_MULTI_ACCOUNT) {
            val infoList = JsonLite.asArray(JsonLite.dig(obj, "data", "info_list")).orEmpty()
                .mapNotNull { item ->
                    val m = JsonLite.asObject(item) ?: return@mapNotNull null
                    val uid = JsonLite.asString(m["userid"])?.takeIf { it.isNotBlank() }
                        ?: return@mapNotNull null
                    val nick = JsonLite.asString(m["nickname"])?.takeIf { it.isNotBlank() } ?: uid
                    val pic = JsonLite.asString(m["pic"]).orEmpty()
                    AccountOption(userId = uid, nickname = nick, pic = pic)
                }
            if (infoList.isNotEmpty()) {
                return LoginResult.MultiAccount(infoList)
            }
        }

        // 2) 成功分支
        if (status == 1 && errCode == 0) {
            val data = JsonLite.asObject(obj["data"])
            val token = JsonLite.asString(data?.get("token"))?.takeIf { it.isNotBlank() }
            val userId = JsonLite.asString(data?.get("userid"))?.takeIf { it.isNotBlank() }
            if (token != null && userId != null) {
                val nickname = JsonLite.asString(data?.get("nickname"))?.takeIf { it.isNotBlank() }
                val vipToken = JsonLite.asString(data?.get("vip_token"))?.takeIf { it.isNotBlank() }
                return LoginResult.Success(
                    token = token,
                    userId = userId,
                    nickname = nickname,
                    vipToken = vipToken,
                )
            }
            return LoginResult.Failure("登录响应缺少凭证信息，请重试")
        }

        // 3) 失败分支
        return LoginResult.Failure(extractErrorMessage(obj, body.httpStatus), errCode)
    }

    /** 发送手机验证码（阻塞，需在后台线程调用）。 */
    fun sendCaptcha(mobile: String): CaptchaSendResult {
        val cleaned = mobile.trim()
        if (!isValidMobile(cleaned)) {
            return CaptchaSendResult(false, "请输入正确的 11 位手机号")
        }
        SidecarManager.ensureStarted() ?: return CaptchaSendResult(false, "边车未就绪，请稍后重试")
        val body = KugouApi.getJsonAllowBizError(
            path = "/captcha/sent",
            params = mapOf("mobile" to cleaned),
            noCache = true,
        )
        val result = parseCaptchaResponse(body)
        if (result.ok) {
            Diag.info(TAG, "短信验证码已发送")
        } else {
            Diag.warn(TAG, "短信验证码发送失败：${result.message}")
        }
        return result
    }

    /** 手机验证码登录（阻塞，需在后台线程调用）。 */
    fun login(mobile: String, code: String, userId: String? = null): LoginResult {
        val cleanedMobile = mobile.trim()
        val cleanedCode = code.trim()
        if (!isValidMobile(cleanedMobile)) {
            return LoginResult.Failure("请输入正确的 11 位手机号")
        }
        if (!isValidCode(cleanedCode)) {
            return LoginResult.Failure("请输入 4~8 位数字验证码")
        }
        SidecarManager.ensureStarted() ?: return LoginResult.Failure("边车未就绪，请稍后重试")
        val params = buildMap {
            put("mobile", cleanedMobile)
            put("code", cleanedCode)
            if (!userId.isNullOrBlank()) put("userid", userId.trim())
        }
        val body = KugouApi.getJsonAllowBizError(
            path = "/login/cellphone",
            params = params,
            noCache = true,
        )
        val result = parseLoginResponse(body)
        when (result) {
            is LoginResult.Success ->
                Diag.info(TAG, "手机号登录成功：user=${result.nickname ?: result.userId}")
            is LoginResult.MultiAccount ->
                Diag.info(TAG, "手机号绑定多账号：${result.accounts.size} 个")
            is LoginResult.Failure ->
                Diag.warn(TAG, "手机号登录失败：${result.message}（code=${result.errorCode}）")
        }
        return result
    }

    private fun extractErrorMessage(obj: Map<String, Any?>, httpStatus: Int): String {
        val candidates = listOf(
            JsonLite.asString(obj["error_msg"]),
            JsonLite.asString(obj["errmsg"]),
            JsonLite.asString(obj["error"]),
            JsonLite.asString(obj["data"]),
        )
        val found = candidates.firstOrNull { !it.isNullOrBlank() }
        if (found != null) return found
        val code = JsonLite.asInt(obj["error_code"])
            .takeIf { it != 0 } ?: JsonLite.asInt(obj["errcode"])
        return if (code != 0) "操作失败（错误码 $code）" else "操作失败（HTTP $httpStatus）"
    }
}
