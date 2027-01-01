package cn.spw.kugou.lite.sidecar

/**
 * 酷狗扫码与第三方登录（酷狗 App 扫码 / 微信开放平台 / QQ 扫码 / QQ 快捷登录）实现。
 *
 * 对外仍由 [KugouApi] 门面暴露，保持全部既有调用点与数据类路径不变。
 */
internal object KugouAuthLoginApi {

    private fun parseOpenplatLogin(json: Any?): KugouApi.OpenplatLoginResult? {
        if (JsonLite.asInt(JsonLite.dig(json, "status")) != 1) return null
        val data = JsonLite.dig(json, "data")
        val token = JsonLite.asString(JsonLite.dig(data, "token"))?.takeIf { it.isNotBlank() } ?: return null
        val userId = JsonLite.asString(JsonLite.dig(data, "userid"))?.takeIf { it.isNotBlank() } ?: return null
        val nickname = JsonLite.asString(JsonLite.dig(data, "nickname"))?.takeIf { it.isNotBlank() }
        val vipToken = JsonLite.asString(JsonLite.dig(data, "vip_token"))?.takeIf { it.isNotBlank() }
        return KugouApi.OpenplatLoginResult(
            token = token,
            userId = userId,
            nickname = nickname,
            vipToken = vipToken,
        )
    }

    fun qrKey(): KugouApi.QrKey? {
        val json = KugouApi.getRaw("/login/qr/key", mapOf("_t" to System.nanoTime().toString())) ?: return null
        val key = JsonLite.asString(JsonLite.dig(json, "data", "qrcode")) ?: return null
        val img = JsonLite.asString(JsonLite.dig(json, "data", "qrcode_img")).orEmpty()
        return KugouApi.QrKey(key, img)
    }

    fun qrCheck(key: String): KugouApi.QrStatus? {
        val json = KugouApi.getRaw("/login/qr/check", mapOf("key" to key)) ?: return null
        val data = JsonLite.dig(json, "data")
        return KugouApi.QrStatus(
            status = JsonLite.asInt(JsonLite.dig(data, "status")),
            token = JsonLite.asString(JsonLite.dig(data, "token")),
            userId = JsonLite.asString(JsonLite.dig(data, "userid")),
            nickname = JsonLite.asString(JsonLite.dig(data, "nickname")),
        )
    }

    fun wxQrCreate(): KugouApi.WxQrCreateResult? {
        val json = KugouApi.getRaw("/login/wx/create", mapOf("_t" to System.nanoTime().toString())) ?: return null
        val uuid = JsonLite.asString(JsonLite.dig(json, "uuid"))?.takeIf { it.isNotBlank() } ?: return null
        val img = JsonLite.asString(JsonLite.dig(json, "qrcode", "qrcodebase64"))
            ?.takeIf { it.isNotBlank() }
            ?: return null
        return KugouApi.WxQrCreateResult(uuid = uuid, imageBase64 = img)
    }

    fun wxQrCheck(uuid: String): KugouApi.WxQrStatus? {
        val json = KugouApi.getRaw("/login/wx/check", mapOf("uuid" to uuid, "_t" to System.nanoTime().toString())) ?: return null
        val code = JsonLite.asInt(JsonLite.dig(json, "wx_errcode"), -1)
        val wxCode = JsonLite.asString(JsonLite.dig(json, "wx_code"))?.takeIf { it.isNotBlank() }
        return KugouApi.WxQrStatus(errcode = code, wxCode = wxCode)
    }

    fun wxOpenplatLogin(code: String): KugouApi.OpenplatLoginResult? {
        val json = KugouApi.getRaw("/login/openplat", mapOf("code" to code, "_t" to System.nanoTime().toString())) ?: return null
        return parseOpenplatLogin(json)
    }

    fun qqQrCreate(): KugouApi.QqQrSession? {
        val json = KugouApi.getRaw("/login/qq/qr/create", mapOf("_t" to System.nanoTime().toString())) ?: return null
        val img = JsonLite.asString(JsonLite.dig(json, "qrcode"))?.takeIf { it.isNotBlank() } ?: return null
        val qrsig = JsonLite.asString(JsonLite.dig(json, "qrsig"))?.takeIf { it.isNotBlank() } ?: return null
        val ptqrtoken = JsonLite.asString(JsonLite.dig(json, "ptqrtoken"))?.takeIf { it.isNotBlank() } ?: return null
        val ptLoginSig = JsonLite.asString(JsonLite.dig(json, "pt_login_sig")).orEmpty()
        val ptOpenloginData = JsonLite.asString(JsonLite.dig(json, "pt_openlogin_data")).orEmpty()
        val xloginUrl = JsonLite.asString(JsonLite.dig(json, "xlogin_url")).orEmpty()
        val cookie = JsonLite.asString(JsonLite.dig(json, "cookie")).orEmpty()
        return KugouApi.QqQrSession(
            imageBase64 = img,
            qrsig = qrsig,
            ptqrtoken = ptqrtoken,
            ptLoginSig = ptLoginSig,
            ptOpenloginData = ptOpenloginData,
            xloginUrl = xloginUrl,
            cookie = cookie,
        )
    }

    fun qqQrCheck(session: KugouApi.QqQrSession): KugouApi.QqQrCheckResult? {
        val json = KugouApi.getRaw(
            "/login/qq/qr/check",
            mapOf(
                "qrsig" to session.qrsig,
                "ptqrtoken" to session.ptqrtoken,
                "pt_login_sig" to session.ptLoginSig,
                "pt_openlogin_data" to session.ptOpenloginData,
                "xlogin_url" to session.xloginUrl,
                "cookie" to session.cookie,
                "_t" to System.nanoTime().toString(),
            ),
        ) ?: return null
        parseOpenplatLogin(json)?.let { login ->
            return KugouApi.QqQrCheckResult(
                state = "success",
                message = "登录成功",
                login = login,
            )
        }
        val state = JsonLite.asString(JsonLite.dig(json, "status")).orEmpty().ifBlank { "error" }
        val msg = JsonLite.asString(JsonLite.dig(json, "msg")).orEmpty()
        return KugouApi.QqQrCheckResult(state = state, message = msg)
    }

    fun qqQuickUins(): KugouApi.QqQuickProbeResult? {
        val json = KugouApi.getRaw("/login/qq/quick/uins", mapOf("_t" to System.nanoTime().toString())) ?: return null
        val tk = JsonLite.asString(JsonLite.dig(json, "pt_local_tk")).orEmpty()
        val port = JsonLite.asInt(JsonLite.dig(json, "port"), 4301)
        val msg = JsonLite.asString(JsonLite.dig(json, "msg")).orEmpty()
        val rawAccounts = JsonLite.asArray(JsonLite.dig(json, "accounts")).orEmpty()
        val accounts = rawAccounts.mapNotNull { item ->
            val uin = JsonLite.asString(JsonLite.dig(item, "uin"))?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val nickname = JsonLite.asString(JsonLite.dig(item, "nickname"))?.takeIf { it.isNotBlank() } ?: uin
            KugouApi.QqQuickAccount(uin = uin, nickname = nickname)
        }
        return KugouApi.QqQuickProbeResult(accounts = accounts, ptLocalTk = tk, port = port, message = msg)
    }

    fun qqQuickLogin(uin: String, ptLocalTk: String, port: Int): Pair<KugouApi.OpenplatLoginResult?, String?> {
        val json = KugouApi.getRaw(
            "/login/qq/quick/login",
            mapOf(
                "uin" to uin,
                "pt_local_tk" to ptLocalTk,
                "port" to port.toString(),
                "_t" to System.nanoTime().toString(),
            ),
        ) ?: return null to (KugouApi.lastError ?: "请求本机 QQ 快捷登录失败")
        parseOpenplatLogin(json)?.let { return it to null }
        val msg = JsonLite.asString(JsonLite.dig(json, "msg"))
            ?.takeIf { it.isNotBlank() }
            ?: "QQ 快捷登录未返回有效凭据，请改用下方 QQ 扫码"
        return null to msg
    }
}
