package cn.spw.kugou.lite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
 * 签到日历（福利页 · Apple Music + SaltUI 通透重构）：
 * - 宽屏双栏自适应布局：左栏月历打卡 + 实时圆弧进度环，右栏一键领取 + 会员权益 + 自动签到开关；
 * - 完整保留 20028 二次安全验证（WebView2 helper 主路径 + 浏览器粘贴兜底）与 VipStatus 最晚到期逻辑。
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

    // 20028 二次验证状态
    var verifyState by remember { mutableStateOf<WelfareVerifyState>(WelfareVerifyState.Idle) }
    var verifyInput by remember { mutableStateOf("") }
    var verifyNote by remember { mutableStateOf("") }
    var helperBusy by remember { mutableStateOf(false) }
    var dismissedFor by remember { mutableStateOf<String?>(null) }

    // 会员到期信息（/user/vip/detail）
    var busiVipList by remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(Unit) {
        if (!AuthStore.isLoggedIn) return@LaunchedEffect
        ApiExec.run(onResult = { res ->
            val json = res.getOrNull() ?: return@run
            busiVipList = JsonLite.dig(json, "data", "busi_vip")
                ?: JsonLite.asObject(json)?.get("busi_vip")
            Diag.info("[welfare] vip/detail busi_vip=${busiVipList != null}")
        }) { KugouApi.getRaw("/user/vip/detail") }
    }

    fun signBlock(): Pair<Boolean, String> {
        val day = receiveDayFrom(WelfareApi.serverTimestampSec())
        WelfareApi.markTriedToday(userId, day)
        return WelfareApi.signIn(day)
    }

    fun runWelfare(key: String, userIdValue: String, block: () -> Pair<Boolean, String>) {
        if (busy != null) return
        busy = key
        ApiExec.run(onResult = { res ->
            val (ok, msg) = res.getOrElse { e -> false to (e.message?.takeIf { it.isNotBlank() }?.let { "操作失败：$it" } ?: "操作失败，请稍后重试") }
            message = (if (ok) "✓ " else "✗ ") + msg
            WelfareApi.lastResult = message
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

    fun startVerify(eventid: String) {
        if (busy != null) return
        verifyState = beginVerify(verifyState, eventid)
        ApiExec.run(onResult = { res ->
            verifyState = res.fold(
                onSuccess = { info ->
                    if (info == null) onVerifyInfoFailed(verifyState)
                    else onVerifyInfo(verifyState, info.vType, info.txappid)
                },
                onFailure = {
                    Diag.info("[welfare] verify info 异常：${it.message}")
                    onVerifyInfoFailed(verifyState)
                },
            )
            Diag.info("[welfare] verify info → $verifyState")
        }, block = { WelfareApi.verifyInfo(eventid) })
    }

    fun openVerifyPage(txappid: String) {
        ApiExec.run(onResult = { res ->
            verifyNote = res.fold(
                onSuccess = { err ->
                    err ?: "验证页已在浏览器打开：完成滑块后，复制 KGCodeTX 开头的验证码粘贴到下方"
                },
                onFailure = { e -> e.message?.takeIf { it.isNotBlank() }?.let { "打开验证页失败：$it" } ?: "打开验证页失败，请稍后重试" },
            )
        }, block = { openCaptchaPage(txappid) })
    }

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

    val todayKey = "${today.year}-${today.monthValue.toString().padStart(2, '0')}-${today.dayOfMonth.toString().padStart(2, '0')}"
    val signedToday = todayKey in signedDays
    val monthly = signedDays.count { d ->
        d.startsWith("${today.year}-${today.monthValue.toString().padStart(2, '0')}")
    }
    val pendingEventId = parseVerifyEventId(message)
    val verifyVisible = verifyState != WelfareVerifyState.Idle ||
        (pendingEventId != null && dismissedFor != message)

    val actionsCard: @Composable () -> Unit = {
        SaltCard(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                c.accent.copy(alpha = if (c.isDark) 0.14f else 0.08f),
                                Color.Transparent,
                            ),
                        ),
                    )
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        BasicText(
                            text = "每日福利领取",
                            style = TextStyle(color = c.text, fontSize = 17.sp, fontWeight = FontWeight.Bold),
                        )
                        BasicText(
                            text = if (AuthStore.isLoggedIn) "概念版畅听 VIP 打卡与任务领取" else "请先登录酷狗账号再领取福利",
                            style = TextStyle(color = c.muted, fontSize = 12.sp),
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                if (signedToday) c.accent.copy(alpha = 0.18f) else c.subtle,
                            )
                            .border(
                                width = 0.8.dp,
                                color = if (signedToday) c.accent.copy(alpha = 0.45f) else c.line.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(999.dp),
                            )
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        BasicText(
                            text = if (signedToday) "✓ 今日已签" else "今日待签",
                            style = TextStyle(
                                color = if (signedToday) c.accent else c.muted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WelfareButton(
                        label = "每日签到",
                        icon = GameIcons.Check,
                        primary = true,
                        loading = busy == "sign",
                        c = c,
                        modifier = Modifier.weight(1f),
                    ) { runWelfare("sign", userId) { signBlock() } }

                    WelfareButton(
                        label = "听歌领取",
                        icon = GameIcons.Music,
                        primary = false,
                        loading = busy == "listen",
                        c = c,
                        modifier = Modifier.weight(1f),
                    ) { runWelfare("listen", userId) { WelfareApi.claimListenSong() } }

                    WelfareButton(
                        label = "广告领取",
                        icon = GameIcons.Play,
                        primary = false,
                        loading = busy == "ad",
                        c = c,
                        modifier = Modifier.weight(1f),
                    ) { runWelfare("ad", userId) { WelfareApi.claimAdVip() } }
                }

                // 状态提示条（兼容「自动签到 ✓/✗ ...」与手动「✓/✗ ...」两种前缀）
                val isErr = message.contains("✗")
                val isOk = !isErr && message.contains("✓")
                val bannerBg = when {
                    isOk -> c.accent.copy(alpha = if (c.isDark) 0.14f else 0.09f)
                    isErr -> c.danger.copy(alpha = if (c.isDark) 0.14f else 0.08f)
                    else -> c.subtle
                }
                val bannerTextColor = when {
                    isOk -> c.text
                    isErr -> c.danger
                    else -> c.muted
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(bannerBg)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                ) {
                    BasicText(
                        text = when {
                            message.isNotBlank() -> message
                            !AuthStore.isLoggedIn -> "请先登录酷狗账号后再签到"
                            else -> "点击上方按钮即可领取；开启自动签到后每天自动尝试一次"
                        },
                        style = TextStyle(color = bannerTextColor, fontSize = 12.sp, lineHeight = 18.sp),
                        maxLines = 3,
                    )
                }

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
                        onSubmit = { submitTicketAndRetry(verifyInput) },
                        onDismiss = {
                            dismissedFor = message
                            verifyState = WelfareVerifyState.Idle
                            verifyNote = ""
                        },
                        c = c,
                    )
                }
            }
        }
    }

    val calendarCard: @Composable () -> Unit = {
        SaltCard(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    BasicText(
                        text = "${today.year} 年 ${today.monthValue} 月",
                        style = TextStyle(color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold),
                    )
                    BasicText(
                        text = "本月打卡 $monthly / ${today.lengthOfMonth()} 天",
                        style = TextStyle(color = c.muted, fontSize = 12.sp),
                    )
                }

                Row(Modifier.fillMaxWidth()) {
                    listOf("一", "二", "三", "四", "五", "六", "日").forEach { w ->
                        BasicText(
                            text = w,
                            style = TextStyle(
                                color = c.faint,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                CalendarGrid(today, signedDays, c)
                StatFooter(monthly, today.lengthOfMonth(), c)
            }
        }
    }

    val settingsAndVipColumn: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            busiVipList?.let { VipExpirySection(it, c) }
            SaltCard(Modifier.fillMaxWidth()) {
                SaltSwitchRow(
                    title = "启动时自动签到",
                    subtitle = "打开插件页时自动尝试领取，每天仅尝试一次",
                    checked = auto,
                    onCheckedChange = { next ->
                        auto = next
                        WelfareApi.autoSignIn = next
                    },
                )
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 88.dp),
    ) {
        val wide = maxWidth >= 780.dp
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (wide) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.weight(1.08f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        calendarCard()
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        actionsCard()
                        settingsAndVipColumn()
                    }
                }
            } else {
                actionsCard()
                calendarCard()
                settingsAndVipColumn()
            }

            BasicText(
                text = "注：概念版福利接口可能受风控或停用影响（错误码 20002 / 20028），失败会如实提示且不影响听歌；月历打卡记录按账号保存在本地。",
                style = TextStyle(color = c.faint, fontSize = 11.sp, lineHeight = 16.sp),
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun WelfareButton(
    label: String,
    icon: ImageVector? = null,
    primary: Boolean = false,
    loading: Boolean,
    c: KugouColors,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val active = enabled && !loading && AuthStore.isLoggedIn
    val shape = RoundedCornerShape(10.dp)
    val bg = when {
        !active -> c.subtle.copy(alpha = 0.55f)
        primary -> c.accent
        else -> c.subtle
    }
    val fg = when {
        !active -> c.faint
        primary -> Color.White
        else -> c.text
    }
    Row(
        modifier = modifier
            .height(38.dp)
            .clip(shape)
            .background(bg)
            .then(
                if (!primary && active) Modifier.border(0.8.dp, c.line.copy(alpha = 0.65f), shape)
                else Modifier,
            )
            .clickable(enabled = active, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null && !loading) {
            KugouIcon(vector = icon, size = 14.dp, tint = fg)
            Spacer(Modifier.width(5.dp))
        }
        BasicText(
            text = if (loading) "处理中…" else label,
            style = TextStyle(
                color = fg,
                fontSize = 13.sp,
                fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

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
    c: KugouColors,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(c.subtle.copy(alpha = 0.7f))
            .border(1.dp, c.accent.copy(alpha = 0.30f), RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                BasicText(
                    text = "需要安全验证",
                    style = TextStyle(color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                )
                BasicText(
                    text = "酷狗要求完成二次安全验证后才能继续签到",
                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            BasicText(
                text = "收起",
                style = TextStyle(color = c.muted, fontSize = 12.sp),
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }

        when (state) {
            WelfareVerifyState.Idle -> {
                val eid = pendingEventId
                if (eid != null) {
                    BasicText(
                        text = "验证事件：$eid",
                        style = TextStyle(color = c.faint, fontSize = 11.sp),
                        maxLines = 1,
                    )
                    WelfareButton(
                        label = "开始验证",
                        primary = true,
                        loading = busy,
                        c = c,
                        modifier = Modifier.fillMaxWidth(),
                    ) { onStart(eid) }
                }
            }

            is WelfareVerifyState.LoadingInfo -> BasicText(
                text = "正在获取验证参数…",
                style = TextStyle(color = c.muted, fontSize = 12.sp),
                maxLines = 2,
            )

            is WelfareVerifyState.AwaitTicket -> {
                BasicText(
                    text = "点击「打开验证窗口」完成滑块验证；若窗口无法打开，可改用「浏览器验证」并粘贴验证码",
                    style = TextStyle(color = c.muted, fontSize = 12.sp, lineHeight = 18.sp),
                )
                if (note.isNotBlank()) {
                    BasicText(
                        text = note,
                        style = TextStyle(color = c.accent, fontSize = 11.sp, lineHeight = 16.sp),
                        maxLines = 3,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WelfareButton(
                        label = "打开验证窗口",
                        primary = true,
                        loading = helperBusy,
                        c = c,
                        modifier = Modifier.weight(1f),
                    ) { onAuto(state.txappid) }
                    WelfareButton(
                        label = "浏览器验证",
                        primary = false,
                        loading = false,
                        c = c,
                        modifier = Modifier.weight(1f),
                    ) { onOpenPage(state.txappid) }
                }
                BasicTextField(
                    value = input,
                    onValueChange = onInput,
                    textStyle = TextStyle(color = c.text, fontSize = 13.sp),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(c.pageBackground.copy(alpha = 0.5f))
                        .border(1.dp, c.line, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    decorationBox = { inner ->
                        Box {
                            if (input.isEmpty()) {
                                BasicText(
                                    text = "浏览器验证时粘贴 KGCodeTX|{…} 验证码",
                                    style = TextStyle(color = c.faint, fontSize = 12.sp),
                                )
                            }
                            inner()
                        }
                    },
                )
                WelfareButton(
                    label = "提交验证",
                    primary = true,
                    loading = false,
                    c = c,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = input.isNotBlank(),
                ) { onSubmit() }
            }

            is WelfareVerifyState.Submitting -> BasicText(
                text = "正在提交验证码…",
                style = TextStyle(color = c.muted, fontSize = 12.sp),
            )

            is WelfareVerifyState.Unsupported -> {
                BasicText(
                    text = "当前账号需要短信或其他验证（类型 ${state.vType}），插件暂不支持。请在手机酷狗完成验证后重试签到",
                    style = TextStyle(color = c.muted, fontSize = 12.sp, lineHeight = 18.sp),
                )
                WelfareButton("重新验证", loading = busy, c = c, modifier = Modifier.fillMaxWidth()) {
                    onStart(state.eventid)
                }
            }

            is WelfareVerifyState.VerifyFailed -> {
                BasicText(
                    text = state.reason,
                    style = TextStyle(color = c.danger, fontSize = 12.sp),
                    maxLines = 2,
                )
                WelfareButton("重新验证", loading = busy, c = c, modifier = Modifier.fillMaxWidth()) {
                    onStart(state.eventid)
                }
            }

            WelfareVerifyState.Done -> BasicText(
                text = "验证成功，正在重试签到…",
                style = TextStyle(color = c.accent, fontSize = 12.sp),
            )
        }
    }
}

/** 月历网格：固定 40dp 行高，避免 aspectRatio(1f) 把月历撑出屏幕。 */
@Composable
private fun CalendarGrid(today: LocalDate, signed: Set<String>, c: KugouColors) {
    val first = today.withDayOfMonth(1)
    val leading = first.dayOfWeek.value - 1
    val days = today.lengthOfMonth()
    val cells = buildList<Int?> {
        repeat(leading) { add(null) }
        (1..days).forEach { add(it) }
        while (size % 7 != 0) add(null)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        cells.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth()) {
                week.forEach { day ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (day != null) {
                            val dateKey = "${today.year}-${today.monthValue.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
                            val isSigned = dateKey in signed
                            val isToday = day == today.dayOfMonth
                            val isFuture = day > today.dayOfMonth
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            isSigned -> c.accent
                                            isToday -> c.accent.copy(alpha = 0.14f)
                                            else -> Color.Transparent
                                        },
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
                                BasicText(
                                    text = day.toString(),
                                    style = TextStyle(
                                        color = when {
                                            isSigned -> Color.White
                                            isToday -> c.accent
                                            isFuture -> c.faint
                                            else -> c.text.copy(alpha = 0.85f)
                                        },
                                        fontSize = 13.sp,
                                        fontWeight = if (isSigned || isToday) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                )
                            }
                            if (isSigned) {
                                Box(
                                    modifier = Modifier
                                        .size(13.dp)
                                        .align(Alignment.BottomEnd)
                                        .clip(CircleShape)
                                        .background(if (c.isDark) Color(0xFF1F242D) else Color.White)
                                        .border(1.dp, c.accent, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    BasicText(
                                        text = "✓",
                                        style = TextStyle(color = c.accent, fontSize = 8.sp, fontWeight = FontWeight.Bold),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 真实圆弧进度环统计条。 */
@Composable
private fun StatFooter(received: Int, total: Int, c: KugouColors) {
    val ratio = if (total > 0) (received.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    val pct = (ratio * 100f).toInt()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(c.subtle)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(50.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(50.dp)) {
                val stroke = 4.dp.toPx()
                val inset = stroke / 2f
                val arcSize = Size(size.width - stroke, size.height - stroke)
                drawArc(
                    color = c.accent.copy(alpha = 0.20f),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                if (ratio > 0f) {
                    drawArc(
                        color = c.accent,
                        startAngle = -90f,
                        sweepAngle = 360f * ratio,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                }
            }
            BasicText(
                text = "$pct%",
                style = TextStyle(color = c.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold),
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            BasicText(
                text = "本月已打卡",
                style = TextStyle(color = c.muted, fontSize = 12.sp),
            )
            Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(top = 2.dp)) {
                BasicText(
                    text = "$received",
                    style = TextStyle(color = c.text, fontSize = 18.sp, fontWeight = FontWeight.Bold),
                )
                BasicText(
                    text = " / $total 天",
                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
        }
        if (received > 0) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(c.accent.copy(alpha = 0.16f))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                BasicText(
                    text = "坚持中",
                    style = TextStyle(color = c.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

/** 会员到期卡片（畅听/概念各取 VipStatus.findActiveBusiVip 最晚到期记录）。 */
@Composable
private fun VipExpirySection(busiList: Any, c: KugouColors) {
    SaltCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BasicText(
                text = "会员权益到期",
                style = TextStyle(color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
            )
            VipExpiryRow("畅听会员", VipStatus.findActiveBusiVip(busiList, "tvip"), c)
            VipExpiryRow("概念会员", VipStatus.findActiveBusiVip(busiList, "svip"), c)
        }
    }
}

@Composable
private fun VipExpiryRow(
    title: String,
    active: Map<String, Any?>?,
    c: KugouColors,
) {
    val endTime = JsonLite.asString(active?.get("vip_end_time"))
    val dimmed = active == null
    val relText = if (dimmed) null else VipStatus.formatVipExpireText(endTime)
    val absText = if (dimmed) null else VipStatus.formatVipDateTime(endTime)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(c.subtle)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(if (dimmed) c.faint else c.accent),
        )
        Spacer(Modifier.width(8.dp))
        BasicText(
            text = title,
            style = TextStyle(
                color = if (dimmed) c.faint else c.text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            ),
        )
        Spacer(Modifier.weight(1f))
        Column(horizontalAlignment = Alignment.End) {
            BasicText(
                text = when {
                    dimmed -> "未开通"
                    relText != null -> relText
                    else -> absText.orEmpty()
                },
                style = TextStyle(
                    color = if (dimmed) c.faint else c.text,
                    fontSize = 12.sp,
                    fontWeight = if (dimmed) FontWeight.Normal else FontWeight.SemiBold,
                ),
            )
            if (!dimmed && relText != null && !absText.isNullOrBlank()) {
                BasicText(
                    text = absText,
                    style = TextStyle(color = c.muted, fontSize = 10.sp),
                )
            }
        }
    }
}
