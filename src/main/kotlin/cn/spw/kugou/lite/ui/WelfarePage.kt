package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.JsonLite
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.VipStatus
import cn.spw.kugou.lite.sidecar.WelfareApi
import cn.spw.kugou.lite.sidecar.receiveDayFrom
import java.time.LocalDate

/**
 * 签到日历（福利页）—— 复刻 md3Music 的 `SignInCalendarPage`。
 *
 * ## 结构（与 md3 一致）
 *
 * ```
 * 卡片
 *  ├ 月份标题「2026 年 11 月」
 *  ├ 三个 tonal 按钮：签到 / 听歌领取 / 广告领取
 *  ├ 周一~周日表头
 *  ├ 月历网格（已签=实心圆+勾、今天=描边、未来=淡灰）
 *  ├ 统计条：进度 + 「本月已打卡 N / 30 天」+ 坚持中
 *  └ 会员到期信息（服务端拿得到才显示）
 * ```
 *
 * ## 数据来源
 *
 * 服务端 `/youth/month/vip/record` 在部分账号返回 20002（风控），
 * 所以打卡记录以**本地按账号隔离**的记录为准（md3 也是本地兜底）。
 *
 * ## 为什么独立成页
 *
 * 用户明确要求「做成 MD3Music 的那种形式」：md3 的签到是独立二级页，
 * 从「我的」会员卡片进入，日历不挤压其它内容。设置页只留一个入口卡片。
 */
@Composable
fun WelfarePage() {
    val c = KugouTheme.colors
    val today = LocalDate.now()
    val userId = AuthStore.userId.orEmpty()

    var signedDays by remember { mutableStateOf(WelfareApi.signedDays(userId)) }
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf(WelfareApi.lastResult) }
    var auto by remember { mutableStateOf(WelfareApi.autoSignIn) }

    // ------------------------------------------------ 20028 二次验证状态
    // R15：signIn 只回 (Boolean, String)，ssaCode 拼在文案里 —— eventid 从文案解析。
    // 验证走「浏览器滑块 + 粘贴票据」降级方案（详见 WelfareVerify.kt 的 R15 注释）。
    var verifyState by remember { mutableStateOf<WelfareVerifyState>(WelfareVerifyState.Idle) }
    var verifyInput by remember { mutableStateOf("") }
    var verifyNote by remember { mutableStateOf("") }
    /** helper 主路径进行中（防重复开验证窗口）。 */
    var helperBusy by remember { mutableStateOf(false) }
    /** 收起卡片时记住对应文案；文案不变就不重复弹（新 20028 文案不同会重新亮卡）。 */
    var dismissedFor by remember { mutableStateOf<String?>(null) }

    // ------------------------------------------------------ 会员到期信息
    // /user/vip/detail（rust 边车 user.rs 已有该路由）的 data.busi_vip。
    // 拉取失败（未登录/风控/边车未就绪）保持 null → 整块隐藏，与页头注释
    // 「会员到期信息（服务端拿得到才显示）」口径一致。
    var busiVipList by remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(Unit) {
        if (!AuthStore.isLoggedIn) return@LaunchedEffect
        // getRaw 是阻塞 HTTP：不能在界面线程的效果协程里直接调（2026-12-13）—— 请求期间整个
        // 宿主界面卡住不动，网络慢时要等到超时。交给 ApiExec 的后台线程，结果回来再写状态。
        ApiExec.run(onResult = { res ->
            val json = res.getOrNull() ?: return@run
            // MD3 KugouUserVipDetail.fromJson 同款容错：data 缺失时从根节点取
            busiVipList = JsonLite.dig(json, "data", "busi_vip")
                ?: JsonLite.asObject(json)?.get("busi_vip")
            Diag.info("[welfare] vip/detail busi_vip=${busiVipList != null}")
        }) { KugouApi.getRaw("/user/vip/detail") }
    }

    /** 签到块（签到按钮与验证成功后的自动重试共用）。 */
    fun signBlock(): Pair<Boolean, String> {
        val day = receiveDayFrom(WelfareApi.serverTimestampSec())
        WelfareApi.markTriedToday(userId, day)
        return WelfareApi.signIn(day)
    }

    /** 统一的后台执行 + 结果回写，避免每个按钮重复写一遍。 */
    fun runWelfare(key: String, userIdValue: String, block: () -> Pair<Boolean, String>) {
        if (busy != null) return
        busy = key
        ApiExec.run(onResult = { res ->
            val (ok, msg) = res.getOrElse { false to "请求异常：${it.message}" }
            message = (if (ok) "✓ " else "✗ ") + msg
            WelfareApi.lastResult = message
            // 任何福利结果落地都收起验证卡片（新一轮结果取代旧流程）
            verifyState = WelfareVerifyState.Idle
            verifyNote = ""
            if (ok && key == "sign") {
                val day = receiveDayFrom(WelfareApi.serverTimestampSec())
                WelfareApi.markSigned(userIdValue, day)
                signedDays = WelfareApi.signedDays(userIdValue)
            }
            busy = null
            Diag.info("[welfare] $key → $message")
        }, block)
    }

    // ------------------------------------------------ 20028 二次验证编排
    // 对齐 MD3 _handleVerifyCaptcha：查格式 → 弹滑块 → 提交 → 重试一次签到
    // （重试会命中 131001 已领取，不阻断升级，见 kugou_provider.dart 的
    // verifyAttempted 语义）。

    /** 验证第一步：查验证格式（v_type / txappid）。 */
    fun startVerify(eventid: String) {
        if (busy != null) return
        verifyState = beginVerify(verifyState, eventid)
        ApiExec.run(onResult = { res ->
            verifyState = res.fold(
                onSuccess = { info ->
                    if (info == null) {
                        onVerifyInfoFailed(verifyState)
                    } else {
                        onVerifyInfo(verifyState, info.vType, info.txappid)
                    }
                },
                onFailure = {
                    Diag.info("[welfare] verify info 异常：${it.message}")
                    onVerifyInfoFailed(verifyState)
                },
            )
            Diag.info("[welfare] verify info → $verifyState")
        }, block = { WelfareApi.verifyInfo(eventid) })
    }

    /** 验证第二步：写临时验证页并用系统默认浏览器打开（兜底路径）。 */
    fun openVerifyPage(txappid: String) {
        ApiExec.run(onResult = { res ->
            verifyNote = res.fold(
                onSuccess = { err ->
                    err ?: "验证页已在浏览器打开：完成滑块后，复制 KGCodeTX 开头的验证码粘贴到下方"
                },
                onFailure = { "打开验证页失败：${it.message}" },
            )
        }, block = { openCaptchaPage(txappid) })
    }

    /**
     * 验证第三步：提交票据并自动重试一次签到（MD3 verifyAttempted 语义）。
     * helper 自动回流与手动粘贴两条路径共用（票据契约相同）。
     */
    fun submitTicketAndRetry(ticket: String) {
        val s = startSubmit(verifyState, ticket)
        if (s !is WelfareVerifyState.Submitting) return
        verifyState = s
        ApiExec.run(onResult = { res ->
            val ok = res.getOrElse { false }
            Diag.info("[welfare] verify submit ok=$ok")
            verifyState = onSubmitResult(s, ok)
            if (ok) {
                verifyInput = ""
                runWelfare("sign", userId) { signBlock() }
            }
        }, block = { WelfareApi.submitVerifyCode(s.eventid, s.vType, s.code) })
    }

    /** 兜底路径的提交入口：用户粘贴的票据。 */
    fun submitVerifyTicket() {
        submitTicketAndRetry(verifyInput)
    }

    /**
     * 验证主路径（R15）：启动 WebView2 helper，等滑块票据自动回流并提交。
     *
     * helper 缺失/启动失败/超时/输出不可解析 → [runHelperForTicket] 返回
     * null → 自动回退浏览器+粘贴路径（[openVerifyPage]）。
     */
    fun startAutoVerify(txappid: String) {
        if (busy != null || helperBusy) return
        if (verifyState !is WelfareVerifyState.AwaitTicket) return
        helperBusy = true
        verifyNote = "已打开验证窗口：完成滑块后将自动提交（最多等 5 分钟）"
        ApiExec.run(onResult = { res ->
            helperBusy = false
            val ticket = res.getOrElse { null }
            if (ticket == null) {
                verifyNote = "自动验证不可用，已改为浏览器验证"
                openVerifyPage(txappid)
            } else {
                submitTicketAndRetry(ticket)
            }
        }, block = { runHelperForTicket(txappid) })
    }

    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // ------------------------------------------------------ 月份标题
            Text3(
                text = "${today.year} 年 ${today.monthValue} 月",
                color = c.text,
                modifier = Modifier.padding(bottom = 14.dp),
            )

            // ------------------------------------------------------ 三个按钮
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WelfareButton("签到", busy == "sign", c, Modifier.weight(1f)) {
                    runWelfare("sign", userId) { signBlock() }
                }
                WelfareButton("听歌领取", busy == "listen", c, Modifier.weight(1f)) {
                    runWelfare("listen", userId) { WelfareApi.claimListenSong() }
                }
                WelfareButton("广告领取", busy == "ad", c, Modifier.weight(1f)) {
                    runWelfare("ad", userId) { WelfareApi.claimAdVip() }
                }
            }

            Text3(
                text = when {
                    message.isNotBlank() -> message
                    !AuthStore.isLoggedIn -> "未登录：签到需要先登录酷狗账号"
                    else -> "点击上方按钮领取；签到每天只自动尝试一次"
                },
                color = c.muted,
                modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
                maxLines = 2,
            )

            // ------------------------------------------------------ 20028 二次验证卡片
            // 验证流程进行中（或当前文案带 eventid 且未收起）时展示
            val pendingEventId = parseVerifyEventId(message)
            val verifyVisible = verifyState != WelfareVerifyState.Idle ||
                (pendingEventId != null && dismissedFor != message)
            if (verifyVisible) {
                WelfareVerifyCard(
                    state = verifyState,
                    pendingEventId = pendingEventId,
                    note = verifyNote,
                    input = verifyInput,
                    busy = busy != null,
                    helperBusy = helperBusy,
                    onInput = { verifyInput = it },
                    onStart = { startVerify(it) },
                    onAuto = { startAutoVerify(it) },
                    onOpenPage = { openVerifyPage(it) },
                    onSubmit = { submitVerifyTicket() },
                    onDismiss = {
                        dismissedFor = message
                        verifyState = WelfareVerifyState.Idle
                        verifyNote = ""
                    },
                    c = c,
                )
            }

            // ------------------------------------------------------ 自动签到开关
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable {
                        val next = !auto
                        auto = next
                        WelfareApi.autoSignIn = next
                    }
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text3("自动签到", color = c.text)
                    Text3(
                        text = "打开插件页时自动尝试，每天一次",
                        color = c.muted,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Text3(
                    text = if (auto) "● 开" else "○ 关",
                    color = if (auto) c.text else c.faint,
                )
            }

            // ------------------------------------------------------ 星期表头
            Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 6.dp)) {
                listOf("一", "二", "三", "四", "五", "六", "日").forEach { w ->
                    Text3(
                        text = w,
                        color = c.faint,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                }
            }

            // ------------------------------------------------------ 月历网格
            CalendarGrid(today, signedDays, c)

            // ------------------------------------------------------ 统计条
            val monthly = signedDays.count { d ->
                d.startsWith("${today.year}-${today.monthValue.toString().padStart(2, '0')}")
            }
            StatFooter(monthly, today.lengthOfMonth(), c)

            // ------------------------------------------------------ 会员到期信息
            // 每行经 VipStatus.findActiveBusiVip 取该业务线**最晚到期**的已开通
            // 记录：签到领的短期会员不得盖住购买的长期会员（根因见 VipStatus 注释）。
            val busiList = busiVipList
            if (busiList != null) {
                VipExpirySection(busiList, c)
            }
        }
    }

    // 风控说明放卡片外，避免把日历挤长
    Text3(
        text = "注：概念版福利接口可能被风控或停用（错误码 20002/20028），失败会如实提示，不影响听歌。打卡记录以本地为准。",
        color = c.faint,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

/** 一个 tonal 小按钮（md3 的 FilledButton.tonalIcon 同款语义：中性底色）。 */
@Composable
private fun WelfareButton(
    label: String,
    loading: Boolean,
    c: cn.spw.kugou.lite.ui.KugouColors,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .background(c.subtle, RoundedCornerShape(8.dp))
            .clickable(enabled = enabled && !loading && AuthStore.isLoggedIn) { onClick() }
            .padding(vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text3(
            text = if (loading) "…" else label,
            color = if (loading || !enabled || !AuthStore.isLoggedIn) c.faint else c.text,
            maxLines = 1,
        )
    }
}

/**
 * 20028 二次安全验证的行内卡片。
 *
 * ## R15：主路径 = WebView2 验证窗口，兜底 = 浏览器 + 粘贴
 *
 * 验证本质是腾讯 TCaptcha 滑块网页（v_type=23，见 WelfareVerify.kt 的 R15
 * 注释）。主路径由 `sidecar/webview_helper`（wry+tao 独立 exe）弹出 WebView2
 * 窗口，滑块完成后票据经 IPC 自动回流并提交，用户无需粘贴；helper 不可用时
 * 退回「系统浏览器打开验证页 + 复制 KGCodeTX 粘贴」。
 *
 * ## 用户视角步骤（v_type=23）
 *
 * 1. 「开始验证」→ 查验证参数（eventid 来自签到失败文案）；
 * 2. 「打开验证窗口」→ WebView2 弹窗拖滑块 → 完成后自动提交并重试签到；
 * 3. 自动路径失败时点「浏览器验证」→ 复制页面验证码粘贴提交。
 */
@Composable
private fun WelfareVerifyCard(
    state: WelfareVerifyState,
    pendingEventId: String?,
    note: String,
    input: String,
    busy: Boolean,
    helperBusy: Boolean,
    onInput: (String) -> Unit,
    onStart: (String) -> Unit,
    onAuto: (String) -> Unit,
    onOpenPage: (String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
    c: cn.spw.kugou.lite.ui.KugouColors,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .border(1.dp, c.line, RoundedCornerShape(10.dp))
            .padding(top = 10.dp, bottom = 10.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text3("需要安全验证", color = c.text)
                Text3(
                    text = "酷狗要求完成二次安全验证后才能继续签到",
                    color = c.muted,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Text3(
                text = "收起",
                color = c.muted,
                modifier = Modifier
                    .clickable { onDismiss() }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }

        Column(Modifier.padding(horizontal = 14.dp)) {
            when (state) {
                WelfareVerifyState.Idle -> {
                    val eid = pendingEventId
                    if (eid != null) {
                        Text3(
                            text = "验证事件：$eid",
                            color = c.faint,
                            modifier = Modifier.padding(top = 6.dp),
                            maxLines = 1,
                        )
                        WelfareButton(
                            "开始验证",
                            loading = busy,
                            c = c,
                            modifier = Modifier.padding(top = 8.dp),
                        ) { onStart(eid) }
                    }
                }
                is WelfareVerifyState.LoadingInfo -> Text3(
                    text = "正在获取验证参数…（eventid=${state.eventid}）",
                    color = c.muted,
                    modifier = Modifier.padding(top = 6.dp),
                    maxLines = 2,
                )
                is WelfareVerifyState.AwaitTicket -> {
                    Text3(
                        text = "① 点「打开验证窗口」，在弹出的窗口里拖动滑块，完成后自动提交",
                        color = c.muted,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Text3(
                        text = "② 自动验证不可用时点「浏览器验证」：完成滑块后复制验证码粘贴到下面提交",
                        color = c.muted,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    if (note.isNotBlank()) {
                        Text3(
                            text = note,
                            color = c.faint,
                            modifier = Modifier.padding(top = 6.dp),
                            maxLines = 3,
                        )
                    }
                    Row(
                        Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // 主路径（R15）：WebView2 helper 自动回流票据
                        WelfareButton("打开验证窗口", loading = helperBusy, c = c) {
                            onAuto(state.txappid)
                        }
                        // 兜底路径：系统浏览器 + 粘贴（helper 失败时也会自动切到这条）
                        WelfareButton("浏览器验证", loading = false, c = c) {
                            onOpenPage(state.txappid)
                        }
                    }
                    androidx.compose.foundation.text.BasicTextField(
                        value = input,
                        onValueChange = onInput,
                        textStyle = androidx.compose.ui.text.TextStyle(color = c.text),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .background(c.subtle, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        decorationBox = { inner ->
                            Box {
                                if (input.isEmpty()) Text3("浏览器验证时粘贴 KGCodeTX|{…} 验证码", color = c.faint)
                                inner()
                            }
                        },
                    )
                    WelfareButton(
                        "提交验证",
                        loading = false,
                        c = c,
                        modifier = Modifier.padding(top = 8.dp),
                        enabled = input.isNotBlank(),
                    ) { onSubmit() }
                }
                is WelfareVerifyState.Submitting -> Text3(
                    text = "正在提交验证码…",
                    color = c.muted,
                    modifier = Modifier.padding(top = 6.dp),
                )
                is WelfareVerifyState.Unsupported -> {
                    Text3(
                        text = "该账号要求短信验证（v_type=${state.vType}），桌面插件暂不支持；" +
                            "请在手机酷狗完成验证后回来重试签到。",
                        color = c.muted,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    WelfareButton(
                        "重新查询",
                        loading = busy,
                        c = c,
                        modifier = Modifier.padding(top = 8.dp),
                    ) { onStart(state.eventid) }
                }
                is WelfareVerifyState.VerifyFailed -> {
                    Text3(
                        text = state.reason,
                        color = c.muted,
                        modifier = Modifier.padding(top = 6.dp),
                        maxLines = 2,
                    )
                    WelfareButton(
                        "重试查询",
                        loading = busy,
                        c = c,
                        modifier = Modifier.padding(top = 8.dp),
                    ) { onStart(state.eventid) }
                }
                WelfareVerifyState.Done -> Text3(
                    text = "验证成功，正在重试签到…",
                    color = c.muted,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

/**
 * 月历网格：周一开头，7 列；已签=实心圆+勾、今天=描边、未来=淡灰。
 * 与 md3 的 `_buildCalendarGrid` 一一对应。
 */
@Composable
private fun CalendarGrid(today: LocalDate, signed: Set<String>, c: cn.spw.kugou.lite.ui.KugouColors) {
    val first = today.withDayOfMonth(1)
    // LocalDate.weekday: Mon=1..Sun=7 → 周一开头的前导空格数
    val leading = first.dayOfWeek.value - 1
    val days = today.lengthOfMonth()
    val cells = buildList<Int?> {
        repeat(leading) { add(null) }
        (1..days).forEach { add(it) }
        while (size % 7 != 0) add(null)
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            cells.chunked(7).forEach { week ->
                Row(Modifier.fillMaxWidth()) {
                    week.forEach { day ->
                        // ⚠️ 用固定 36dp 行高，不要用 aspectRatio(1f)：
                        // 那会让每行高度 ≈ 屏幕宽/7（约 90dp），5 行就把日历撑出屏幕，
                        // 统计条和进度环被挤到看不见（真机验证踩到）。
                        // md3 里也是固定 32dp 的圆。
                        Box(
                            Modifier
                                .weight(1f)
                                .height(36.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (day != null) {
                                val dateKey = "${today.year}-${today.monthValue.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
                                val isSigned = dateKey in signed
                                val isToday = day == today.dayOfMonth
                                val isFuture = day > today.dayOfMonth
                                Box(
                                    Modifier
                                        .size(30.dp)
                                        .background(
                                            color = when {
                                                isSigned -> c.accent
                                                isToday -> c.subtle
                                                else -> Color.Transparent
                                            },
                                            shape = CircleShape,
                                        )
                                        .then(
                                            if (isToday && !isSigned) {
                                                Modifier.border(1.5.dp, c.accent, CircleShape)
                                            } else {
                                                Modifier
                                            },
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text3(
                                        text = day.toString(),
                                        color = when {
                                            isSigned -> c.pageBackground
                                            isToday -> c.text
                                            isFuture -> c.faint
                                            else -> c.muted
                                        },
                                        maxLines = 1,
                                    )
                                }
                                // 已签：右下角小圆勾（md3 同款），不压日期数字
                                if (isSigned) {
                                    Box(
                                        Modifier
                                            .size(13.dp)
                                            .background(c.selectedBackground, CircleShape)
                                            .align(Alignment.BottomEnd),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text3("✓", color = c.text, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 统计条：进度环 + 「本月已打卡 N / 30 天」+ 坚持中标签。 */
@Composable
private fun StatFooter(received: Int, total: Int, c: cn.spw.kugou.lite.ui.KugouColors) {
    val pct = if (total > 0) (received * 100f / total) else 0f
    Row(
        Modifier
            .fillMaxWidth()
            .background(c.subtle, RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 简化进度环：用圆环边框 + 百分比文字（避免引入 Canvas 依赖）
        Box(
            Modifier
                .size(52.dp)
                .border(3.dp, c.accent.copy(alpha = 0.25f), CircleShape)
                .border(
                    if (pct > 0) 3.dp else 0.dp,
                    c.accent,
                    CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text3(text = "${pct.toInt()}%", color = c.accent, maxLines = 1)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text3("本月已打卡", color = c.muted, maxLines = 1)
            Row {
                Text3("$received", color = c.text, maxLines = 1)
                Text3(" / $total 天", color = c.muted, maxLines = 1)
            }
        }
        if (received > 0) {
            Box(
                Modifier
                    .background(c.selectedBackground, RoundedCornerShape(999.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text3("坚持中", color = c.text, maxLines = 1)
            }
        }
    }
}

/**
 * 会员到期区块（MD3 sign_in_calendar_page 的 _buildVipExpirySection 同款）：
 * 畅听/概念两行。每行经 [VipStatus.findActiveBusiVip] 取该业务线**最晚到期**
 * 的已开通记录——取第一条会把签到领的短期会员当成最终状态（根因见 VipStatus）。
 */
@Composable
private fun VipExpirySection(busiList: Any, c: cn.spw.kugou.lite.ui.KugouColors) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(c.subtle, RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Text3("会员到期时间", color = c.muted, maxLines = 1)
        VipExpiryRow("畅听会员", VipStatus.findActiveBusiVip(busiList, "tvip"), c)
        VipExpiryRow("概念会员", VipStatus.findActiveBusiVip(busiList, "svip"), c)
    }
}

/**
 * 单行会员到期信息（MD3 _buildExpiryRow 同款）：相对时间优先，右侧精确日期；
 * 未开通灰显。到期时间缺失/无法解析时只显示精确日期（"--"）。
 */
@Composable
private fun VipExpiryRow(
    title: String,
    active: Map<String, Any?>?,
    c: cn.spw.kugou.lite.ui.KugouColors,
) {
    val endTime = JsonLite.asString(active?.get("vip_end_time"))
    val dimmed = active == null
    val relText = if (dimmed) null else VipStatus.formatVipExpireText(endTime)
    val absText = if (dimmed) null else VipStatus.formatVipDateTime(endTime)
    val status = when {
        dimmed -> "未开通"
        relText != null -> "$relText · $absText"
        else -> absText.orEmpty()
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text3(title, color = if (dimmed) c.faint else c.text, maxLines = 1)
        Spacer(Modifier.weight(1f))
        Text3(status, color = if (dimmed) c.faint else c.muted, maxLines = 1)
    }
}
