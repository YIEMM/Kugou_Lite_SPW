package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.WelfareApi
import kotlinx.coroutines.delay

/**
 * 播放取流失败的归类：把「风控」「登录失效」「瞬态/频控」与「真无版权」彻底拆开，
 * 避免账号风控或登录过期时把正常歌曲误标成「无版权」。
 */
internal enum class PlayFailureKind {
    /** 20028 安全风控：需在本客户端或官方客户端完成安全验证。 */
    RiskControl,

    /** 20017/20018 登录态失效或未登录：需重新登录。 */
    LoginExpired,

    /** 频控 / 网络抖动 / 边车未就绪：瞬态故障，可重试，不标无版权。 */
    Transient,

    /** 版权 / 地区 / 会员限制或无可用地址：曲目本身不可播。 */
    NoCopyright,
}

/** 根据失败原因与网络层认证状态归类播放失败原因。 */
internal fun classifyPlayFailure(
    reason: String,
    riskControl: Boolean = KugouApi.lastRiskControl,
    needsLogin: Boolean = KugouApi.lastNeedsLogin,
): PlayFailureKind = when {
    riskControl || reason.contains("安全验证") || reason.contains("风控") -> PlayFailureKind.RiskControl
    needsLogin || reason.contains("登录") -> PlayFailureKind.LoginExpired
    reason.contains("频控") || reason.contains("网络") || reason.contains("在线服务") || reason.contains("超时") ->
        PlayFailureKind.Transient
    else -> PlayFailureKind.NoCopyright
}

/**
 * 全局 20028 安全验证弹窗状态：任意页面点歌触发酷狗风控时都可唤起本客户端内滑块验证，
 * 验证通过后自动回调 [Request.onVerifiedRetry] 继续播放刚才点选的歌曲。
 */
internal object SecurityVerifyState {
    data class Request(
        val eventId: String?,
        val songTitle: String? = null,
        val onVerifiedRetry: (() -> Unit)? = null,
    )

    var pending by mutableStateOf<Request?>(null)
        private set

    fun open(
        eventId: String?,
        songTitle: String? = null,
        onVerifiedRetry: (() -> Unit)? = null,
    ) {
        pending = Request(
            eventId = eventId?.takeIf { it.isNotBlank() },
            songTitle = songTitle?.takeIf { it.isNotBlank() },
            onVerifiedRetry = onVerifiedRetry,
        )
    }

    fun dismiss() {
        pending = null
    }
}

/**
 * 全局 20028 安全验证弹窗：挂在 [KugouLitePage] 根层，复用 [WelfareVerifyState] 状态机、
 * WebView2 `verify_helper.exe` 自动滑块与浏览器兜底粘贴验证。
 */
@Composable
internal fun SecurityVerifyDialogHost() {
    val req = SecurityVerifyState.pending ?: return
    val c = KugouTheme.colors

    var verifyState by remember(req) { mutableStateOf<WelfareVerifyState>(WelfareVerifyState.Idle) }
    var note by remember(req) { mutableStateOf("") }
    var input by remember(req) { mutableStateOf("") }
    var helperBusy by remember(req) { mutableStateOf(false) }

    fun fetchVerifyInfo(eventId: String) {
        verifyState = beginVerify(verifyState, eventId)
        note = ""
        ApiExec.runInteractive(scope = "auth:verify", cancelPreviousInScope = true, onResult = { res ->
            verifyState = res.fold(
                onSuccess = { info ->
                    if (info == null) onVerifyInfoFailed(verifyState)
                    else onVerifyInfo(verifyState, info.vType, info.txappid)
                },
                onFailure = {
                    Diag.warn("[verify] 查询验证参数异常：${it.message}")
                    onVerifyInfoFailed(verifyState)
                },
            )
            Diag.info("[verify] 播放风控 verifyInfo → $verifyState")
        }, block = { WelfareApi.verifyInfo(eventId) })
    }

    fun openBrowserFallback(txappid: String) {
        ApiExec.runInteractive(scope = "auth:verify", onResult = { res ->
            note = res.fold(
                onSuccess = { err ->
                    err ?: "验证页已在浏览器打开：完成滑块后复制 KGCodeTX 开头的验证码粘贴到下方"
                },
                onFailure = { "打开验证页失败：${it.message}" },
            )
        }, block = { openCaptchaPage(txappid) })
    }

    fun submitTicket(ticket: String) {
        val submitting = startSubmit(verifyState, ticket)
        if (submitting !is WelfareVerifyState.Submitting) return
        verifyState = submitting
        note = ""
        ApiExec.runInteractive(scope = "auth:verify", onResult = { res ->
            val ok = res.getOrElse { false }
            Diag.info("[verify] 播放风控提交验证码 ok=$ok")
            verifyState = onSubmitResult(submitting, ok)
            if (ok) {
                input = ""
                KugouApi.clearRiskControlState()
                cn.spw.kugou.lite.host.PlaybackNoticeBar.clear()
            } else {
                note = "验证未通过或已过期，请重新拖动滑块再试"
            }
        }, block = { WelfareApi.submitVerifyCode(submitting.eventid, submitting.vType, submitting.code) })
    }

    fun startAutoWindow(txappid: String) {
        if (helperBusy) return
        if (verifyState !is WelfareVerifyState.AwaitTicket) return
        helperBusy = true
        note = "已打开安全验证窗口：完成滑块后会自动提交（最长等待 5 分钟）"
        ApiExec.runInteractive(scope = "auth:verify", onResult = { res ->
            helperBusy = false
            val ticket = res.getOrElse { null }
            if (ticket == null) {
                note = "内置验证窗口不可用，已自动改为浏览器验证"
                openBrowserFallback(txappid)
            } else {
                submitTicket(ticket)
            }
        }, block = { runHelperForTicket(txappid) })
    }

    // 弹窗打开且带 eventid 时自动拉取验证参数，少点一次
    LaunchedEffect(req) {
        val eid = req.eventId
        if (!eid.isNullOrBlank()) {
            fetchVerifyInfo(eid)
        }
    }

    // 验证通过后短暂停留反馈，随即关闭弹窗并自动重试点选歌曲
    LaunchedEffect(verifyState) {
        if (verifyState == WelfareVerifyState.Done) {
            delay(650L)
            val retry = req.onVerifiedRetry
            SecurityVerifyState.dismiss()
            retry?.invoke()
        }
    }

    Dialog(
        onDismissRequest = { if (!helperBusy) SecurityVerifyState.dismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 360.dp, max = 480.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(c.cardBackground.copy(alpha = 0.97f))
                .border(1.dp, c.accent.copy(alpha = 0.28f), RoundedCornerShape(18.dp))
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    BasicText(
                        text = "酷狗安全验证",
                        style = TextStyle(color = c.text, fontSize = 17.sp, fontWeight = FontWeight.Bold),
                    )
                    val sub = if (req.songTitle != null) {
                        "播放「${req.songTitle}」触发风控（20028），完成验证后自动继续播放"
                    } else {
                        "当前账号触发酷狗安全风控（20028），完成验证后即可恢复播放"
                    }
                    BasicText(
                        text = sub,
                        style = TextStyle(color = c.muted, fontSize = 12.5.sp, lineHeight = 18.sp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicText(
                    text = "×",
                    style = TextStyle(color = c.muted, fontSize = 18.sp, fontWeight = FontWeight.Medium),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { SecurityVerifyState.dismiss() }
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }

            if (req.eventId.isNullOrBlank()) {
                BasicText(
                    text = "本次酷狗风控响应未返回验证事件 ID（ssaCode），无法直接拉起滑块。你可以先在酷狗官方客户端完成一次验证后再回来重试，或切换其他账号登录。",
                    style = TextStyle(color = c.muted, fontSize = 13.sp, lineHeight = 19.sp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                ) {
                    VerifyActionButton("去切换账号", primary = false, c = c) {
                        SecurityVerifyState.dismiss()
                        PageNav.go(KugouLiteTab.Login)
                    }
                    VerifyActionButton("已完成验证，重试", primary = true, c = c) {
                        val retry = req.onVerifiedRetry
                        SecurityVerifyState.dismiss()
                        retry?.invoke()
                    }
                }
            } else {
                when (val s = verifyState) {
                    WelfareVerifyState.Idle,
                    is WelfareVerifyState.LoadingInfo,
                    -> {
                        BasicText(
                            text = "正在获取滑块验证参数…",
                            style = TextStyle(color = c.muted, fontSize = 13.sp),
                        )
                    }

                    is WelfareVerifyState.AwaitTicket -> {
                        BasicText(
                            text = "① 点「打开验证窗口」拖动滑块，通过后自动提交并播放\n② 若内置窗口不可用，可点「浏览器验证」复制验证码粘贴提交",
                            style = TextStyle(color = c.muted, fontSize = 12.5.sp, lineHeight = 19.sp),
                        )
                        if (note.isNotBlank()) {
                            BasicText(
                                text = note,
                                style = TextStyle(color = c.accent, fontSize = 12.sp, lineHeight = 17.sp),
                                maxLines = 3,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            VerifyActionButton(
                                label = if (helperBusy) "等待滑块验证…" else "打开验证窗口",
                                primary = true,
                                enabled = !helperBusy,
                                c = c,
                                modifier = Modifier.weight(1f),
                            ) { startAutoWindow(s.txappid) }
                            VerifyActionButton(
                                label = "浏览器验证",
                                primary = false,
                                enabled = !helperBusy,
                                c = c,
                                modifier = Modifier.weight(1f),
                            ) { openBrowserFallback(s.txappid) }
                        }
                        BasicTextField(
                            value = input,
                            onValueChange = { input = it },
                            textStyle = TextStyle(color = c.text, fontSize = 13.sp),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.pageBackground.copy(alpha = 0.55f))
                                .border(1.dp, c.line, RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            decorationBox = { inner ->
                                Box {
                                    if (input.isEmpty()) {
                                        BasicText(
                                            text = "浏览器验证时，粘贴 KGCodeTX|{…} 验证码",
                                            style = TextStyle(color = c.faint, fontSize = 12.sp),
                                        )
                                    }
                                    inner()
                                }
                            },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        ) {
                            VerifyActionButton("取消", primary = false, c = c) {
                                SecurityVerifyState.dismiss()
                            }
                            VerifyActionButton(
                                label = "提交验证",
                                primary = true,
                                enabled = input.isNotBlank() && !helperBusy,
                                c = c,
                            ) { submitTicket(input) }
                        }
                    }

                    is WelfareVerifyState.Submitting -> {
                        BasicText(
                            text = "正在向酷狗提交验证结果…",
                            style = TextStyle(color = c.accent, fontSize = 13.sp),
                        )
                    }

                    is WelfareVerifyState.Unsupported -> {
                        BasicText(
                            text = "酷狗对当前账号要求短信/非滑块验证（v_type=${s.vType}），桌面插件暂无法直接下发短信；请在手机酷狗完成一次验证后点下方重试。",
                            style = TextStyle(color = c.muted, fontSize = 13.sp, lineHeight = 19.sp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        ) {
                            VerifyActionButton("重新查询", primary = false, c = c) {
                                fetchVerifyInfo(s.eventid)
                            }
                            VerifyActionButton("已验证，重试播放", primary = true, c = c) {
                                val retry = req.onVerifiedRetry
                                SecurityVerifyState.dismiss()
                                retry?.invoke()
                            }
                        }
                    }

                    is WelfareVerifyState.VerifyFailed -> {
                        BasicText(
                            text = s.reason,
                            style = TextStyle(color = c.danger, fontSize = 13.sp, lineHeight = 19.sp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        ) {
                            VerifyActionButton("关闭", primary = false, c = c) {
                                SecurityVerifyState.dismiss()
                            }
                            VerifyActionButton("重试获取", primary = true, c = c) {
                                fetchVerifyInfo(s.eventid)
                            }
                        }
                    }

                    WelfareVerifyState.Done -> {
                        BasicText(
                            text = "✓ 安全验证已通过，正在自动继续播放…",
                            style = TextStyle(color = Color(0xFF34C759), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VerifyActionButton(
    label: String,
    primary: Boolean,
    c: KugouColors,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val bg = when {
        !enabled -> Color.White.copy(alpha = 0.05f)
        primary -> c.accent
        else -> Color.White.copy(alpha = 0.08f)
    }
    val fg = when {
        !enabled -> c.faint
        primary -> Color.White
        else -> c.text
    }
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(bg)
            .then(
                if (!primary) Modifier.border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(17.dp))
                else Modifier,
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = TextStyle(color = fg, fontSize = 13.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}
