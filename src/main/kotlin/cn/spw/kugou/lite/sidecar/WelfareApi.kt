package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Properties

/**
 * 福利模块（签到 / 领 VIP），参考 md3Music 的签到实现。
 *
 * ## md3 的签到流程（照搬）
 *
 * 1. 用服务器时间 `/server/now` 算 `receive_day`（本地时区可能错一天）
 * 2. `/youth/day/vip?receive_day=...` 领「畅听 VIP」（POST，body 带日期）
 * 3. `/youth/day/vip/upgrade` 升级「概念版 VIP」（POST）
 * 4. 可选：`/youth/vip` 广告上报领 VIP 小时数（一天有次数上限 30002）
 *
 * 错误码（与 md3 逐分支对齐）：131001 今日已领取（claim 已领态，继续升级）、
 * 20030/131001/上游中文提示 已升级过（upgrade 已领态）、20018 登录过期、
 * 20028+ssaCode 需二次安全验证（走 [verifyInfo]→滑块→[submitVerifyCode] 后重试）、
 * 20033 文案同为「今日已签到」但 md3 口径里 claim 不放行、
 * 20002 上游风控（本账号实测稳定返回）。
 *
 * ## 响应读取口径（2026-11-28 修复「签到无法正常签到」）
 *
 * rust 边车把上游业务错误包成 **HTTP 502 + 原始 JSON body**（与 md3 本地
 * 服务器一致）。md3 的 dio 在 DioException catch 里返回 body，所以能读到
 * error_code；插件早期用 `postRaw`（非 2xx 返回 null），131001/30002/20028
 * 全被吞成「请求无响应」。现在福利四接口全部走
 * [KugouApi.postJsonAllowBizError]：非 2xx 的 JSON body 照常解析。
 *
 * ## 「自动 + 失败提示」
 *
 * [WelfareSettings.autoSignIn] 打开后，每次插件页启动会尝试一次；
 * 同一天只试一次（本地按账号隔离记录），失败把原因显示在设置页。
 *
 * ⚠️ 这些接口是酷狗「概念版/青春版」的福利，官方随时可能停用或风控。
 * 本模块只负责如实调用并展示结果，不保证一定领得到。
 */
object WelfareApi {

    private const val TAG = "welfare"
    private const val FILE_NAME = "welfare.properties"
    private const val KEY_AUTO = "autoSignIn"
    // tried = 今天已尝试过（防自动重复请求）；signed = 今天确实领到了（日历打勾）
    private const val KEY_TRIED_PREFIX = "tried_"
    private const val KEY_SIGNED_PREFIX = "signed_"
    private const val KEY_LAST_RESULT = "lastResult"

    private var file: File? = null
    @Volatile private var cache: Properties? = null

    fun configure(dataDir: File) {
        file = File(dataDir, FILE_NAME)
        cache = null
    }

    /** 自动签到开关（默认关，避免每次启动都打上游风控接口）。 */
    var autoSignIn: Boolean
        get() = props().getProperty(KEY_AUTO, "false") == "true"
        set(value) = update { it.setProperty(KEY_AUTO, value.toString()) }

    /** 上次签到结果文案（供设置页显示）。 */
    var lastResult: String
        get() = props().getProperty(KEY_LAST_RESULT, "").orEmpty()
        set(value) = update { it.setProperty(KEY_LAST_RESULT, value) }

    /** 今天是否已经尝试过签到（按账号隔离）。 */
    fun alreadyTriedToday(userId: String, day: String): Boolean =
        props().getProperty("${KEY_TRIED_PREFIX}${userId}_$day") == "1"

    /** 标记今天已尝试（无论成败，避免同一天反复打风控接口）。 */
    fun markTriedToday(userId: String, day: String) = update { p ->
        p.setProperty("${KEY_TRIED_PREFIX}${userId}_$day", "1")
        // 只保留最近 40 天的记录，避免文件无限增长
        pruneDayKeys(p, KEY_TRIED_PREFIX, 40)
    }

    // ------------------------------------------------------------ 网络

    /** 服务器时间戳（秒）；失败返回本地时间。 */
    fun serverTimestampSec(): Long {
        val json = KugouApi.getRaw("/server/now") ?: return System.currentTimeMillis() / 1000
        return JsonLite.asLong(JsonLite.dig(json, "data", "timestamp"))
            .takeIf { it > 0 } ?: (System.currentTimeMillis() / 1000)
    }

    /** 领畅听 VIP（基础签到）。@return (是否成功或已领, 文案) */
    fun claimDayVip(day: String): Pair<Boolean, String> =
        claimDayVipFull(day).let { it.ok to it.msg }

    /**
     * 领畅听 VIP（结构化版，[signIn] 用它拿 ssaCode）。
     *
     * 必须走 [KugouApi.postJsonAllowBizError]：上游「今日已领取」（131001）等
     * 业务响应被 rust 边车包成 HTTP 502 + JSON body，走 [KugouApi.postRaw] 会
     * 拿到 null（真机日志：`返回 502：{"status":0,"error_code":131001}` →
     * `sign → ✗ 签到请求无响应`）——这正是「签到无法正常签到」的根因。
     */
    internal fun claimDayVipFull(day: String): StepResult {
        val raw = KugouApi.postJsonAllowBizError("/youth/day/vip", mapOf("receive_day" to day))
            ?: return StepResult(false, "签到请求无响应，请稍后重试")
        val resp = parseYouthResp(raw.body)
        Diag.info(TAG, "领畅听VIP day=$day status=${resp.status} code=${resp.errorCode} http=${raw.httpStatus}")
        return when (classifyClaim(resp)) {
            ClaimVerdict.SUCCESS -> StepResult(true, "畅听 VIP 领取成功")
            // 131001 = 今日已领取（MD3 claimAlreadyDone）：不阻断第二步升级
            ClaimVerdict.ALREADY -> StepResult(true, "今日已签到，无需重复领取")
            ClaimVerdict.NEED_VERIFY -> StepResult(false, verifyNeededMsg(resp.ssaCode), resp.ssaCode)
            else -> StepResult(false, friendlyWelfareMsg(resp))
        }
    }

    /** 升级概念版 VIP（签到第二步）。 */
    fun upgradeDayVip(): Pair<Boolean, String> =
        upgradeDayVipFull().let { it.ok to it.msg }

    /** 升级概念版 VIP（结构化版，[signIn] 用）。判定对齐 MD3 upgrade 分支。 */
    internal fun upgradeDayVipFull(): StepResult {
        val raw = KugouApi.postJsonAllowBizError("/youth/day/vip/upgrade")
            ?: return StepResult(false, "升级请求无响应")
        val resp = parseYouthResp(raw.body)
        Diag.info(TAG, "升级概念版 status=${resp.status} code=${resp.errorCode} http=${raw.httpStatus}")
        return when (classifyUpgrade(resp)) {
            ClaimVerdict.UPGRADE_OK -> StepResult(true, "概念版 VIP 升级成功")
            ClaimVerdict.UPGRADE_ALREADY -> StepResult(true, "已升级过概念版，无需重复领取")
            ClaimVerdict.NEED_VERIFY -> StepResult(false, verifyNeededMsg(resp.ssaCode), resp.ssaCode)
            else -> StepResult(false, friendlyWelfareMsg(resp))
        }
    }

    /** 广告上报领 VIP 小时数（独立福利，有每日次数上限）。 */
    fun claimAdVip(): Pair<Boolean, String> {
        val raw = KugouApi.postJsonAllowBizError("/youth/vip")
            ?: return false to "广告领取请求无响应"
        val resp = parseYouthResp(raw.body)
        val hours = JsonLite.asInt(JsonLite.dig(raw.body, "data", "award_vip_hour"))
        Diag.info(TAG, "广告领取 status=${resp.status} code=${resp.errorCode} hours=$hours http=${raw.httpStatus}")
        // MD3 parseAdClaimOutcome 口径：status==1 成功；30002 = 次数用光（已完成态）
        return when {
            resp.status == 1 -> true to if (hours > 0) "领取成功，获得 $hours 小时 VIP" else "领取成功"
            resp.errorCode == 30002 -> true to "今日领取次数已用光"
            else -> false to friendlyWelfareMsg(resp)
        }
    }

    /**
     * 听歌上报领 VIP（md3 的「听歌领取」按钮）。
     *
     * 端点 `/youth/listen/song`，Rust 里对应 youth.rs 的 `handle_listen_song`。
     * `130012` = 今日已领取，视为成功。
     */
    fun claimListenSong(): Pair<Boolean, String> {
        val raw = KugouApi.postJsonAllowBizError("/youth/listen/song")
            ?: return false to "听歌领取请求无响应"
        val resp = parseYouthResp(raw.body)
        Diag.info(TAG, "听歌领取 status=${resp.status} code=${resp.errorCode} http=${raw.httpStatus}")
        return when {
            resp.status == 1 -> true to "听歌领取成功"
            resp.errorCode == 130012 -> true to "今日已领取"
            else -> false to friendlyWelfareMsg(resp)
        }
    }

    /**
     * 本地已签日期集合（yyyy-MM-dd）。
     *
     * 服务端 `/youth/month/vip/record` 在部分账号返回 20002（风控），
     * 所以日历以本地记录为准 —— 与 md3 的「本地兜底」一致。
     */
    fun signedDays(userId: String): Set<String> {
        val prefix = "${KEY_SIGNED_PREFIX}${userId}_"
        return props().stringPropertyNames()
            .filter { it.startsWith(prefix) && props().getProperty(it) == "1" }
            .map { it.removePrefix(prefix) }
            .toSet()
    }

    /**
     * 标记某天签到**成功**（日历打勾用）。
     *
     * 与 [markTriedToday] 区分：try 是「今天试过一次」（防重复请求），
     * success 是「确实领到了」（打卡日历）。当前实现合并成一条记录：
     * 签到成功时才写入打勾；失败只写 tried 不入 signedDays。
     */
    fun markSigned(userId: String, day: String) = update { p ->
        p.setProperty("${KEY_SIGNED_PREFIX}${userId}_$day", "1")
        // signed_ 键同样只增不减 —— 一年下来 365 条，文件无限膨胀（N17）。
        // 与 tried_ 同策略：按日期保留最近 60 天（日历一屏最多两个月）。
        pruneDayKeys(p, KEY_SIGNED_PREFIX, 60)
    }

    /** 完整签到：领畅听 → 升级概念版。第一步失败（非已领）就不做第二步。 */
    fun signIn(day: String): Pair<Boolean, String> {
        val claim = claimDayVipFull(day)
        if (!claim.ok) return false to claim.msg
        val upgrade = upgradeDayVipFull()
        return if (upgrade.ok) {
            // 成功才在日历打勾；失败只算「已尝试」
            markSigned(AuthStore.userId.orEmpty(), day)
            true to "签到成功（概念版会员）"
        } else {
            false to "畅听 VIP 已领取，但升级概念版失败：${upgrade.msg}"
        }
    }

    // ------------------------------------------------------------ 20028 二次验证桥接
    //
    // MD3 链路：签到响应 error_code=20028 且带 ssaCode（rust 边车注入的
    // eventid）→ getVerifyInfo 查验证类型 → 前端弹腾讯滑块 → verifyUserInfo
    // 提交 verifycode → 重试 signIn（重试会命中 131001 已领取，不阻断）。
    // 这里提供前两步的 Kotlin→rust 桥接；滑块 UI 与重试编排由设置页接入
    // （verifyInfo → 弹滑块 → submitVerifyCode → 再调一次 signIn）。

    /** /get/verify/info 的验证格式：v_type=23 腾讯滑块 / 32 短信。 */
    data class VerifyInfo(val vType: Int, val txappid: String)

    /**
     * 20028 二次验证第一步：查询验证码格式（MD3 getVerifyInfo）。
     * noCache=true 绕过边车 apicache——验证状态绝不能吃 120s 旧缓存。
     * @return null = 查询失败或缺 txappid（MD3 同款判定：txappid 为空不可验证）
     */
    fun verifyInfo(eventid: String): VerifyInfo? {
        val raw = KugouApi.getJsonAllowBizError(
            "/get/verify/info",
            mapOf("eventid" to eventid),
            noCache = true,
        ) ?: return null
        val vType = JsonLite.asInt(JsonLite.dig(raw.body, "data", "v_type"), 23)
        val txappid = JsonLite.asString(JsonLite.dig(raw.body, "data", "txappid")).orEmpty()
        if (txappid.isEmpty()) return null
        return VerifyInfo(vType, txappid)
    }

    /**
     * 20028 二次验证第二步：提交滑块 verifycode（MD3 verifyUserInfo）。
     * sid/edt 由 rust 侧行为指纹模拟自动生成（verify.rs 的 gen_sid_edt），无需传。
     */
    fun submitVerifyCode(eventid: String, vType: Int, verifycode: String): Boolean {
        val raw = KugouApi.getJsonAllowBizError(
            "/verify/user/info",
            mapOf(
                "eventid" to eventid,
                "v_type" to vType.toString(),
                "verifycode" to verifycode,
            ),
            noCache = true,
        ) ?: return false
        // 2026-12-13：这个入口连非 2xx 的回包也返回。边车 transport_error（HTTP 502 +
        // `{"status":0,"msg":{}}`）里根本没有 error_code，缺省值 0 会被下一行当成「验证通过」——
        // 滑块票据根本没送到上游，界面却按通过处理。非 2xx 一律算失败。
        if (raw.httpStatus !in 200..299) {
            Diag.warn(TAG, "提交验证码失败：HTTP ${raw.httpStatus}")
            return false
        }
        val resp = parseYouthResp(raw.body)
        // MD3：result['status'] == 1 || result['error_code'] == 0 视为验证通过
        return resp.status == 1 || resp.errorCode == 0
    }

    /** 20028 文案：带 eventid 供验证流程接力（verifyInfo → 滑块 → submitVerifyCode → 重试 signIn）。 */
    private fun verifyNeededMsg(ssaCode: String): String =
        if (ssaCode.isEmpty()) welfareMessage(20028)
        else "签到需要安全验证：请完成滑块验证后重试（eventid=$ssaCode）"

    // ------------------------------------------------------------ 存储

    /**
     * 存储锁（N17）。
     *
     * 早期 `props()` 只在 `cache` 为空时读文件，而 `cache` 只有 `@Volatile`
     * 没有 synchronized：首次并发调用会各自 load 出一个 Properties 实例，
     * 后写的把先写的整个覆盖 —— 读-改-写丢更新。现在所有读写都持这把锁。
     */
    private val lock = Any()

    /** 读缓存（持锁；首次从文件加载）。 */
    private fun props(): Properties = synchronized(lock) { propsLocked() }

    /** 必须已持 [lock] 才能调用。 */
    private fun propsLocked(): Properties {
        cache?.let { return it }
        val p = Properties()
        val f = file
        if (f != null && f.isFile) {
            runCatching { f.inputStream().use { p.load(it) } }
                .onFailure { Diag.warn(TAG, "读取福利配置失败：${it.message}") }
        }
        cache = p
        return p
    }

    /** 写文件 + 更新缓存（持锁）。 */
    private fun save(p: Properties) = synchronized(lock) { saveLocked(p) }

    /** 必须已持 [lock] 才能调用。 */
    private fun saveLocked(p: Properties) {
        cache = p
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
        }
        // 2026-12-13 起经 NAtomicProps 落盘（先写临时文件再整体替换），写失败时旧文件原样还在。
        // 内存里的值（cache）在上面已经更新：写不进磁盘时本次会话内仍然生效。
        if (!NAtomicProps.store(f, p, "Kugou Lite welfare settings")) {
            Diag.warn(TAG, "保存福利配置失败，磁盘上仍是之前的那一份")
        }
    }

    /**
     * 原子读-改-写（N17）：整个「读出 → 修改 → 落盘」在一个临界区里完成，
     * 并发调用不会互相覆盖。
     */
    private inline fun update(block: (Properties) -> Unit) {
        synchronized(lock) {
            val p = propsLocked()
            block(p)
            saveLocked(p)
        }
    }
}

// ---------------------------------------------------------------- 纯逻辑（单测）

/**
 * youth 福利接口响应四要素。
 *
 * rust 边车把上游业务响应（含 HTTP 502 包装的失败/已领取/需验证）原样透传，
 * 业务错误时还会在 body 注入 `edt/sid/ssaCode`（等价参考实现 request.js），
 * 所以四要素都从同一棵 JSON 树里取。
 */
internal class YouthResp(
    val status: Int,
    val errorCode: Int,
    val errorMsg: String,
    val ssaCode: String,
    /**
     * 回包里**有没有** `error_code` 这个字段（2026-12-13）。
     * [errorCode] 对缺失的字段缺省成 0，而成功判定里有一支是「error_code==0」—— 不区分的话，
     * 边车没把请求送到上游的回包（HTTP 502 + `{"status":0,"msg":{}}`，没有 error_code）就成了「成功」。
     * 参照实现（MD3 脚本）里字段缺失并不等于 0。
     */
    val hasErrorCode: Boolean = true,
)

/** 解析 youth 响应（error_msg 缺失时回退 msg，与 MD3 `error_msg ?? msg` 同序）。 */
internal fun parseYouthResp(body: Any?): YouthResp = YouthResp(
    status = JsonLite.asInt(JsonLite.dig(body, "status")),
    errorCode = JsonLite.asInt(JsonLite.dig(body, "error_code")),
    errorMsg = (JsonLite.asString(JsonLite.dig(body, "error_msg"))
        ?: JsonLite.asString(JsonLite.dig(body, "msg"))).orEmpty(),
    ssaCode = JsonLite.asString(JsonLite.dig(body, "ssaCode")).orEmpty(),
    hasErrorCode = JsonLite.dig(body, "error_code") != null,
)

/**
 * 单步判定结果。
 * @param ok 本步是否放行（「今日已领取」也是 ok=true：不阻断第二步）
 * @param msg 展示文案
 * @param ssaCode 20028 时 rust 注入的验证事件 id（NEED_VERIFY 分支才有）
 */
internal data class StepResult(val ok: Boolean, val msg: String, val ssaCode: String = "")

/**
 * 福利单步判定（对齐 MD3 `_signInOnce` / `parseAdClaimOutcome` 的分支口径）。
 *
 * claim 用：SUCCESS / ALREADY / NEED_VERIFY / FAILURE；
 * upgrade 用：UPGRADE_OK / UPGRADE_ALREADY / NEED_VERIFY / FAILURE。
 */
internal enum class ClaimVerdict {
    /** claim 成功：status==1，或 error_code **明确**为 0（MD3 claimOk；字段缺失不算，见 [YouthResp.hasErrorCode]） */
    SUCCESS,
    /** 今日已领取（131001）——MD3 claimAlreadyDone，不阻断 upgrade */
    ALREADY,
    /** upgrade 成功：status==1，或 error_code 明确为 0（MD3 upgradeOk） */
    UPGRADE_OK,
    /** 已升级过概念版（20030/131001/上游中文提示）——MD3 upgradeAlreadyDone */
    UPGRADE_ALREADY,
    /** 20028 且响应带 ssaCode——需二次安全验证（腾讯滑块/短信） */
    NEED_VERIFY,
    /** 其余失败 */
    FAILURE,
}

/**
 * claim（领畅听 VIP）判定。
 *
 * ## 为什么 20033 不在「已领取」白名单里
 *
 * 与 MD3 逐分支对齐：`claimAlreadyDone` **只有 131001**；20033 走失败分支，
 * 只是 `_mapYouthVipError` 给它的文案恰好也是「今日已签到，无需重复领取」。
 * 旧实现把 20033 当成功继续升级，属于口径漂移（好在 [welfareMessage] 文案
 * 一致，用户无感；此处修正为与上游完全一致）。
 */
internal fun classifyClaim(resp: YouthResp): ClaimVerdict = when {
    resp.status == 1 || (resp.hasErrorCode && resp.errorCode == 0) -> ClaimVerdict.SUCCESS
    resp.errorCode == 131001 -> ClaimVerdict.ALREADY
    resp.errorCode == 20028 && resp.ssaCode.isNotEmpty() -> ClaimVerdict.NEED_VERIFY
    else -> ClaimVerdict.FAILURE
}

/** upgrade（升级概念版）判定。297002 为真机实测的「已经领取过升级vip奖励」。 */
internal fun classifyUpgrade(resp: YouthResp): ClaimVerdict = when {
    resp.status == 1 || (resp.hasErrorCode && resp.errorCode == 0) -> ClaimVerdict.UPGRADE_OK
    resp.errorCode == 20030 || resp.errorCode == 131001 || resp.errorCode == 297002 ||
        containsUpgradeDoneHint(resp.errorMsg) -> ClaimVerdict.UPGRADE_ALREADY
    resp.errorCode == 20028 && resp.ssaCode.isNotEmpty() -> ClaimVerdict.NEED_VERIFY
    else -> ClaimVerdict.FAILURE
}

/** MD3 `_containsUpgradeDoneHint`：识别上游「已升级/已经领取过」类中文/英文提示。 */
internal fun containsUpgradeDoneHint(msg: String): Boolean =
    msg.contains("已升级") || msg.contains("已领取") || msg.contains("已经领取") ||
        msg.contains("已签到") || msg.contains("升级过") || msg.contains("已领取过") ||
        msg.contains("已是") || msg.lowercase().contains("already")

/**
 * MD3 `_ensureChineseOrFallback`：上游给的中文 error_msg 优先展示（上游最懂
 * 具体原因），空文案/英文文案视为不可友好展示，落回本地码表。
 */
internal fun friendlyWelfareMsg(resp: YouthResp): String =
    resp.errorMsg.takeIf { it.isNotEmpty() && it.contains(Regex("[\\u4e00-\\u9fa5]")) }
        ?: welfareMessage(resp.errorCode)

/** 本地已签记录的键（按账号隔离，与 md3 的 `settings_signed_days_$userid` 同思路）。 */
fun signedDaysKey(userId: String): String = "welfare_signed_$userId"

/**
 * 按键尾部日期清理带日期的键，保留最新 [keep] 条（N17）。
 *
 * 键形如 `prefix_userId_yyyy-MM-dd`。清理规则：取每个键尾部的日期串
 * （最后一个 `_` 之后的部分）按字典序排序（ISO 日期字典序 = 时间序），
 * 从最旧开始删，直到剩余 [keep] 条。
 *
 * 早期只有 `tried_` 走这个逻辑（而且用的是「键名排序后按数量截断」，
 * 多账号混用时可能误删新账号记录）；`signed_` 则完全没有清理，
 * 一年积累 365 条让 welfare.properties 无限膨胀。
 *
 * 抽成纯函数便于单测（N06N16N17FixTest）。
 */
internal fun pruneDayKeys(p: Properties, prefix: String, keep: Int) {
    if (keep <= 0) return
    val keys = p.stringPropertyNames().filter { it.startsWith(prefix) }
    if (keys.size <= keep) return
    val sorted = keys.sortedBy { it.substringAfterLast('_') }
    sorted.take(keys.size - keep).forEach { p.remove(it) }
}

/** 服务器时间戳 → `YYYY-MM-DD`（按给定时区偏移，默认 +8）。 */
fun receiveDayFrom(timestampSec: Long, zoneOffsetHours: Int = 8): String =
    // Locale.ROOT（N19）：默认 Locale 下部分语言会用非 ASCII 数字，
    // 而签到接口要求严格的 yyyy-MM-dd。
    DateTimeFormatter.ofPattern("yyyy-MM-dd", java.util.Locale.ROOT)
        .withZone(ZoneOffset.ofHours(zoneOffsetHours))
        .format(Instant.ofEpochSecond(timestampSec))

/** 福利接口错误码 → 中文提示（对照 md3 的 `_mapYouthVipError`）。 */
fun welfareMessage(code: Int): String = when (code) {
    131001, 20033 -> "今日已签到，无需重复领取"
    20030 -> "已升级过概念版，无需重复领取"
    20006 -> "签名错误，请重新登录后重试"
    20010 -> "参数错误（领取日期格式有误）"
    20018 -> "登录已过期，请重新扫码登录"
    20028 -> "酷狗拒绝领取：账号可能不符合资格，或该功能已停用"
    20034 -> "领取失败：领取次数已达上限"
    // 实测本账号稳定返回 20002，上游风控/网关拒绝，给明确可操作的提示
    20002 -> "酷狗拒绝领取（账号风控或功能已停用），可稍后重试或前往手机端领取"
    else -> "领取失败（错误码：$code）"
}
