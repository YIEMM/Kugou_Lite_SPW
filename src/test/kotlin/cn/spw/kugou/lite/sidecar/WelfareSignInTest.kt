package cn.spw.kugou.lite.sidecar

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 签到链路回归（对齐 MD3Music 口径）。
 *
 * ## 根因（真机日志铁证）
 *
 * `kugou-lite.log`：
 * ```
 * [WARN] [api] /youth/day/vip 返回 502：{"error_msg":"","data":"","status":0,"error_code":131001}
 * [INFO] [welfare] sign → ✗ 签到请求无响应，请稍后重试
 * ```
 *
 * rust 边车（与 MD3Music 的本地服务器逐字节一致）会把上游「业务错误」
 * （status=0 或 error_code!=0，例如 131001 今日已领取、30002 次数用光、
 * 20028 需二次验证）包装成 **HTTP 502 + 原始 JSON body** 返回。
 * MD3 的 dio `_post` 在 DioException catch 里 **返回 e.response.data**，
 * 所以 MD3 仍能读到 error_code 并判「今日已领取 → 继续 upgrade → 签到成功」。
 * 而插件 `KugouApi.post()` 对非 2xx 一律 return null —— error_code 全部丢失，
 * 签到永远显示「请求无响应」。
 *
 * ## 契约
 * - 非 2xx 的 JSON body 必须保留（MD3 `_post` 的 DioException catch 语义）
 * - claim 判定：status==1 ‖ **明确写了**的 error_code==0 成功（字段缺失不算，2026-12-13，见「三之二」）；
 *   131001=今日已领取（继续 upgrade）；
 *   20028+ssaCode=需二次验证；**20033 不算已领取**（MD3 口径里 claimAlreadyDone 只有 131001）
 * - upgrade 判定：status==1 ‖ error_code==0；20030/131001/上游中文提示（已升级/已领取/…）
 *   算已升级过（MD3 `_containsUpgradeDoneHint`）
 * - 20028 二次验证桥接：/get/verify/info + /verify/user/info（MD3 getVerifyInfo/verifyUserInfo）
 */
class WelfareSignInTest {

    private var server: HttpServer? = null
    private var tempDir: java.nio.file.Path? = null
    private var originUserId: String? = null

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("welfare_test")
        WelfareApi.configure(tempDir!!.toFile())
        // AuthStore.userId 是 private set：反射保存 + 注入测试账号
        val field = AuthStore::class.java.getDeclaredField("userId").apply { isAccessible = true }
        originUserId = field.get(AuthStore) as String?
        field.set(AuthStore, "10086")
    }

    @AfterTest
    fun tearDown() {
        setBaseUrl(null)
        server?.stop(0)
        server = null
        val field = AuthStore::class.java.getDeclaredField("userId").apply { isAccessible = true }
        field.set(AuthStore, originUserId)
        tempDir?.toFile()?.deleteRecursively()
    }

    /** 起一个按路径响应固定状态码/响应体的本地服务，并把边车 baseUrl 指过去。 */
    private fun serve(vararg routes: Pair<String, Pair<Int, String>>) {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        for ((path, resp) in routes) {
            val (status, body) = resp
            s.createContext(path) { exchange ->
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        s.start()
        server = s
        setBaseUrl("http://127.0.0.1:${s.address.port}")
    }

    /** `SidecarManager.baseUrl` 是 private，测试用反射改；传 null 复原。 */
    private fun setBaseUrl(value: String?) {
        val field = SidecarManager::class.java.getDeclaredField("baseUrl").apply { isAccessible = true }
        field.set(SidecarManager, value)
    }

    // ------------------------------------------------------------------
    // 一、纯判定逻辑（真实日志响应体）
    // ------------------------------------------------------------------

    /** 真机日志原文：`/youth/day/vip 返回 502：{"error_msg":"","data":"","status":0,"error_code":131001}` */
    private fun realAlreadyClaimedBody(): Any? =
        JsonLite.parse("""{"error_msg":"","data":"","status":0,"error_code":131001}""")

    @Test
    fun `真实日志的 502 响应体判为今日已领取`() {
        val resp = parseYouthResp(realAlreadyClaimedBody())
        assertEquals(0, resp.status)
        assertEquals(131001, resp.errorCode)
        assertEquals(ClaimVerdict.ALREADY, classifyClaim(resp))
    }

    @Test
    fun `status 1 判为成功`() {
        val resp = parseYouthResp(JsonLite.parse("""{"status":1,"error_code":0,"data":{}}"""))
        assertEquals(ClaimVerdict.SUCCESS, classifyClaim(resp))
        assertEquals(ClaimVerdict.UPGRADE_OK, classifyUpgrade(resp))
    }

    @Test
    fun `error_code 0 也算成功（对齐 MD3 claimOk）`() {
        val resp = parseYouthResp(JsonLite.parse("""{"status":0,"error_code":0}"""))
        assertEquals(ClaimVerdict.SUCCESS, classifyClaim(resp))
    }

    @Test
    fun `claim 20033 不算已领取（MD3 claimAlreadyDone 只认 131001）`() {
        val resp = parseYouthResp(JsonLite.parse("""{"status":0,"error_code":20033}"""))
        assertEquals(ClaimVerdict.FAILURE, classifyClaim(resp))
        // 文案仍指向「今日已签到」，用户能看懂
        assertEquals("今日已签到，无需重复领取", welfareMessage(20033))
    }

    @Test
    fun `20028 且响应带 ssaCode 时判为需二次验证`() {
        // rust create_request 会在 502 body 里注入 edt/sid/ssaCode（response.js 同款）
        val resp = parseYouthResp(
            JsonLite.parse("""{"status":0,"error_code":20028,"edt":"E","sid":"S","ssaCode":"gz_tx_event_1"}""")
        )
        assertEquals(ClaimVerdict.NEED_VERIFY, classifyClaim(resp))
        assertEquals("gz_tx_event_1", resp.ssaCode)
    }

    @Test
    fun `20028 无 ssaCode 时仍判为失败`() {
        val resp = parseYouthResp(JsonLite.parse("""{"status":0,"error_code":20028}"""))
        assertEquals(ClaimVerdict.FAILURE, classifyClaim(resp))
    }

    @Test
    fun `upgrade 20030 或 131001 算已升级过`() {
        assertEquals(
            ClaimVerdict.UPGRADE_ALREADY,
            classifyUpgrade(parseYouthResp(JsonLite.parse("""{"status":0,"error_code":20030}""")))
        )
        assertEquals(
            ClaimVerdict.UPGRADE_ALREADY,
            classifyUpgrade(parseYouthResp(JsonLite.parse("""{"status":0,"error_code":131001}""")))
        )
    }

    @Test
    fun `upgrade 上游中文提示含已升级也算已升级过（MD3 _containsUpgradeDoneHint）`() {
        val resp = parseYouthResp(
            JsonLite.parse("""{"status":0,"error_code":99999,"error_msg":"今日已升级过概念版"}""")
        )
        assertEquals(ClaimVerdict.UPGRADE_ALREADY, classifyUpgrade(resp))
    }

    @Test
    fun `upgrade 普通失败保持失败`() {
        val resp = parseYouthResp(JsonLite.parse("""{"status":0,"error_code":20002}"""))
        assertEquals(ClaimVerdict.FAILURE, classifyUpgrade(resp))
    }

    @Test
    fun `上游中文 error_msg 优先于本地码表（MD3 _ensureChineseOrFallback）`() {
        val resp = parseYouthResp(
            JsonLite.parse("""{"status":0,"error_code":20002,"error_msg":"活动太火爆啦，请稍后再试"}""")
        )
        assertEquals("活动太火爆啦，请稍后再试", friendlyWelfareMsg(resp))
    }

    @Test
    fun `空 error_msg 或英文 error_msg 落回码表`() {
        assertEquals(
            "酷狗拒绝领取（账号风控或功能已停用），可稍后重试或前往手机端领取",
            friendlyWelfareMsg(parseYouthResp(JsonLite.parse("""{"status":0,"error_code":20002,"error_msg":""}""")))
        )
        assertEquals(
            "领取失败（错误码：123）",
            friendlyWelfareMsg(parseYouthResp(JsonLite.parse("""{"status":0,"error_code":123,"error_msg":"quota exceeded"}""")))
        )
    }

    // ------------------------------------------------------------------
    // 二、HTTP 层：非 2xx 的 JSON body 必须保留（根因回归）
    // ------------------------------------------------------------------

    @Test
    fun `非 2xx 业务响应保留 JSON body`() {
        serve(
            "/youth/day/vip" to (502 to """{"error_msg":"","data":"","status":0,"error_code":131001}""")
        )
        val raw = KugouApi.postJsonAllowBizError("/youth/day/vip", mapOf("receive_day" to "2026-11-28"))
        assertNotNull(raw, "502 的 JSON body 必须保留（MD3 _post 的 DioException catch 语义）")
        assertEquals(502, raw.httpStatus)
        assertEquals(131001, JsonLite.asInt(JsonLite.dig(raw.body, "error_code")))
    }

    @Test
    fun `claimDayVip 对 502 加 131001 返回今日已签到（核心回归）`() {
        serve(
            "/youth/day/vip" to (502 to """{"error_msg":"","data":"","status":0,"error_code":131001}""")
        )
        val (ok, msg) = WelfareApi.claimDayVip("2026-11-28")
        assertTrue(ok, "131001=今日已领取必须视为可继续升级，而不是「请求无响应」")
        assertEquals("今日已签到，无需重复领取", msg)
    }

    @Test
    fun `claimDayVip 对 200 成功响应返回成功`() {
        serve(
            "/youth/day/vip" to (200 to """{"status":1,"error_code":0,"data":{"vip_day":1}}""")
        )
        val (ok, msg) = WelfareApi.claimDayVip("2026-11-28")
        assertTrue(ok)
        assertEquals("畅听 VIP 领取成功", msg)
    }

    @Test
    fun `claimDayVip 对 502 加 20028 加 ssaCode 提示需要安全验证`() {
        serve(
            "/youth/day/vip" to (502 to """{"status":0,"error_code":20028,"edt":"E","sid":"S","ssaCode":"gz_tx_event_9"}""")
        )
        val (ok, msg) = WelfareApi.claimDayVip("2026-11-28")
        assertTrue(!ok)
        assertTrue(msg.contains("安全验证"), "应提示需要二次安全验证：$msg")
        assertTrue(msg.contains("gz_tx_event_9"), "文案应携带 eventid 供验证流程使用：$msg")
    }

    @Test
    fun `claimAdVip 对 502 加 30002 返回次数用光`() {
        serve(
            "/youth/vip" to (502 to """{"status":0,"error_code":30002}""")
        )
        val (ok, msg) = WelfareApi.claimAdVip()
        assertTrue(ok)
        assertEquals("今日领取次数已用光", msg)
    }

    @Test
    fun `claimListenSong 对 502 加 130012 返回今日已领取`() {
        serve(
            "/youth/listen/song" to (502 to """{"status":0,"error_code":130012}""")
        )
        val (ok, msg) = WelfareApi.claimListenSong()
        assertTrue(ok)
        assertEquals("今日已领取", msg)
    }

    @Test
    fun `claimDayVip 对 200 加 20002 风控给出明确文案`() {
        serve(
            "/youth/day/vip" to (200 to """{"status":0,"error_code":20002,"error_msg":""}""")
        )
        val (ok, msg) = WelfareApi.claimDayVip("2026-11-28")
        assertTrue(!ok)
        assertEquals("酷狗拒绝领取（账号风控或功能已停用），可稍后重试或前往手机端领取", msg)
    }

    // ------------------------------------------------------------------
    // 三、signIn 两步流程 + 打勾
    // ------------------------------------------------------------------

    @Test
    fun `claim 已领取加 upgrade 成功则签到成功并打勾`() {
        serve(
            "/youth/day/vip" to (502 to """{"status":0,"error_code":131001}"""),
            "/youth/day/vip/upgrade" to (200 to """{"status":1,"error_code":0}"""),
        )
        val (ok, msg) = WelfareApi.signIn("2026-11-28")
        assertTrue(ok, msg)
        assertEquals("签到成功（概念版会员）", msg)
        assertTrue(WelfareApi.signedDays("10086").contains("2026-11-28"), "成功必须写入打卡日历")
    }

    @Test
    fun `claim 真失败时不升级也不打勾`() {
        serve(
            "/youth/day/vip" to (502 to """{"status":0,"error_code":20002}"""),
            "/youth/day/vip/upgrade" to (200 to """{"status":1,"error_code":0}"""),
        )
        val (ok, msg) = WelfareApi.signIn("2026-11-28")
        assertTrue(!ok)
        assertEquals("酷狗拒绝领取（账号风控或功能已停用），可稍后重试或前往手机端领取", msg)
        assertTrue(!WelfareApi.signedDays("10086").contains("2026-11-28"), "失败不得写入打卡日历")
    }

    @Test
    fun `claim 成功加 upgrade 已升级过仍算签到成功`() {
        serve(
            "/youth/day/vip" to (200 to """{"status":1,"error_code":0}"""),
            "/youth/day/vip/upgrade" to (502 to """{"status":0,"error_code":20030}"""),
        )
        val (ok, msg) = WelfareApi.signIn("2026-11-28")
        assertTrue(ok, msg)
        assertEquals("签到成功（概念版会员）", msg)
    }

    // ------------------------------------------------------------------
    // 三之二、没送到上游的回包不能算成功（2026-12-13）
    //
    // 边车自己没把请求送达上游时，回的是 HTTP 502 + `{"status":0,"msg":{}}`，里面**没有 error_code**
    // （request.rs `transport_error`；「边车空闲后第一个请求立刻 502」就是这一种，见 NServerErrorRetryTest）。
    // 而 parseYouthResp 对缺失的 error_code 缺省成 0，判定又是「status==1 或 error_code==0」——
    // 于是签到被判成成功、当天打了勾，实际什么都没领。参照实现（MD3 脚本）里「字段缺失」并不等于 0。
    // ------------------------------------------------------------------

    @Test
    fun `请求没送到上游时签到算失败，不打勾`() {
        serve(
            "/youth/day/vip" to (502 to """{"status":0,"msg":{}}"""),
            "/youth/day/vip/upgrade" to (502 to """{"status":0,"msg":{}}"""),
        )
        val (ok, msg) = WelfareApi.signIn("2026-11-28")
        assertFalse(ok, "边车没把请求送到上游，不能算签到成功：$msg")
        assertFalse(WelfareApi.signedDays("10086").contains("2026-11-28"), "没领到就不得写入打卡日历")
    }

    @Test
    fun `回包不是 JSON 时签到也算失败`() {
        serve(
            "/youth/day/vip" to (502 to "<html>busy</html>"),
            "/youth/day/vip/upgrade" to (502 to "<html>busy</html>"),
        )
        val (ok, msg) = WelfareApi.signIn("2026-11-28")
        assertFalse(ok, "回包不是 JSON，不能算签到成功：$msg")
        assertFalse(WelfareApi.signedDays("10086").contains("2026-11-28"), "没领到就不得写入打卡日历")
    }

    @Test
    fun `升级那一步没送到上游时签到算失败，不打勾`() {
        serve(
            "/youth/day/vip" to (200 to """{"status":1,"error_code":0}"""),
            "/youth/day/vip/upgrade" to (502 to """{"status":0,"msg":{}}"""),
        )
        val (ok, msg) = WelfareApi.signIn("2026-11-28")
        assertFalse(ok, "升级没送到上游，不能算签到成功：$msg")
        assertFalse(WelfareApi.signedDays("10086").contains("2026-11-28"), "没升成就不得写入打卡日历")
    }

    // ------------------------------------------------------------------
    // 四、20028 二次验证桥接（对齐 MD3 getVerifyInfo / verifyUserInfo）
    // ------------------------------------------------------------------

    @Test
    fun `verifyInfo 桥接解析 v_type 与 txappid`() {
        val requests = mutableListOf<String>()
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/get/verify/info") { exchange ->
            requests.add(exchange.requestURI.toString())
            val bypass = exchange.requestHeaders.getFirst("x-apicache-bypass") != null
            val body = if (bypass) {
                """{"status":1,"error_code":0,"data":{"v_type":23,"txappid":"203461723"}}"""
            } else {
                """{"status":0,"error_code":-1}"""
            }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        s.start()
        server = s
        setBaseUrl("http://127.0.0.1:${s.address.port}")

        val info = WelfareApi.verifyInfo("gz_tx_event_1")

        assertNotNull(info, "验证格式查询必须返回 v_type/txappid")
        assertEquals(23, info.vType)
        assertEquals("203461723", info.txappid)
        assertTrue(requests[0].contains("eventid=gz_tx_event_1"), "eventid 必须透传：${requests[0]}")
        assertTrue(requests[0].contains("t="), "验证接口必须带 t 戳绕缓存（MD3 noCache parity）：${requests[0]}")
    }

    @Test
    fun `submitVerifyCode 桥接成功与失败`() {
        serve(
            "/verify/user/info" to (200 to """{"status":1,"error_code":0}"""),
        )
        assertTrue(WelfareApi.submitVerifyCode("gz_tx_event_1", 23, "ticket%3Dxxx"))
    }
}
