package cn.spw.kugou.lite.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.PhoneLoginApi
import cn.spw.kugou.lite.sidecar.SidecarManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 登录页模式。 */
private enum class LoginMode { QR, Phone }

/**
 * 登录页（Apple 极简风 + SaltUI 原生通透色系）：
 * - 顶部使用项目原生 [KugouLogo.Vector] 品牌图标；
 * - 卡片统一使用宿主原生半透明 [SaltCard] 与中性微透白，彻底融入背景无色温断层；
 * - 支持扫码登录与手机号验证码登录（含 60s 冷却与多账号选择）。
 */
@Composable
fun LoginPage(onLoginSuccess: () -> Unit = {}) {
    var mode by remember { mutableStateOf(LoginMode.QR) }
    var successDisplayName by remember { mutableStateOf<String?>(null) }
    val c = KugouTheme.colors
    val tintSurface = if (c.isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.04f)
    val tintActive = if (c.isDark) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.90f)
    val tintBorder = if (c.isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.08f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 88.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 460.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 顶部品牌欢迎头：使用真正的酷狗品牌 Logo
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 4.dp),
            ) {
                Image(
                    painter = rememberVectorPainter(KugouLogo.Vector),
                    contentDescription = "酷狗音乐",
                    modifier = Modifier.size(54.dp),
                )
                BasicText(
                    text = "登录酷狗音乐",
                    style = TextStyle(
                        color = c.text,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
                BasicText(
                    text = "同步你的歌单、红心收藏与无损音质权益",
                    style = TextStyle(color = c.muted, fontSize = 13.sp),
                )
            }

            // 已登录状态条（通透柔和胶囊，不生硬）
            if (AuthStore.isLoggedIn) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(tintSurface)
                        .border(1.dp, tintBorder, RoundedCornerShape(999.dp))
                        .padding(horizontal = 16.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(Color(0xFF34C759)))
                    BasicText(
                        text = "当前已登录：${AuthStore.nickname ?: AuthStore.userId}",
                        style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                    )
                }
            }

            AnimatedContent(
                targetState = successDisplayName,
                transitionSpec = {
                    (fadeIn(tween(260)) + scaleIn(initialScale = 0.94f, animationSpec = tween(260)))
                        .togetherWith(fadeOut(tween(180)))
                },
                label = "login-success-transition",
            ) { doneName ->
                if (doneName != null) {
                    LoginSuccessCard(
                        displayName = doneName,
                        onFinished = onLoginSuccess,
                    )
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        // Apple 风格通透分段切换器
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(tintSurface)
                                .border(1.dp, tintBorder, RoundedCornerShape(12.dp))
                                .padding(4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            listOf(
                                Triple(LoginMode.QR, "扫码登录", GameIcons.QrCode),
                                Triple(LoginMode.Phone, "手机号登录", GameIcons.Phone),
                            ).forEach { (m, label, icon) ->
                                val active = mode == m
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(36.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(if (active) tintActive else Color.Transparent)
                                        .clickable { mode = m },
                                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    KugouIcon(icon, size = 15.dp, tint = if (active) c.accent else c.muted)
                                    BasicText(
                                        text = label,
                                        style = TextStyle(
                                            color = if (active) c.text else c.muted,
                                            fontSize = 13.5.sp,
                                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                        ),
                                    )
                                }
                            }
                        }

                        // 主登录卡片（原生通透 SaltCard）
                        when (mode) {
                            LoginMode.QR -> QrLoginSection(onLoginSuccess = { successDisplayName = it })
                            LoginMode.Phone -> PhoneLoginSection(onLoginSuccess = { successDisplayName = it })
                        }

                        BasicText(
                            text = "登录凭证仅加密保存在本地插件目录，不会上传至任何第三方服务器",
                            style = TextStyle(color = c.faint, fontSize = 11.5.sp, textAlign = TextAlign.Center),
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

/** 扫码/快捷登录渠道。 */
private enum class QrChannel(val label: String, val hint: String, val accentColor: Color) {
    Kugou("酷狗 App", "请打开酷狗音乐 App 扫码确认", KugouLogo.BrandColor),
    QQ("QQ 登录", "请点击本机 QQ 快捷登录，或用手机 QQ 扫码", Color(0xFF12B7F5)),
    WeChat("微信扫码", "请打开微信扫码确认", Color(0xFF07C160)),
}

@Composable
private fun LoginSuccessCard(
    displayName: String,
    onFinished: () -> Unit,
) {
    val c = KugouTheme.colors
    val green = Color(0xFF34C759)
    val badgeScale = remember { Animatable(0.35f) }
    val haloScale = remember { Animatable(0.65f) }
    val haloAlpha = remember { Animatable(0.45f) }
    val checkProgress = remember { Animatable(0f) }
    val textAlpha = remember { Animatable(0f) }
    val textOffsetY = remember { Animatable(14f) }

    LaunchedEffect(displayName) {
        launch {
            badgeScale.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            )
        }
        launch {
            haloScale.animateTo(1.55f, tween(680, easing = FastOutSlowInEasing))
        }
        launch {
            haloAlpha.animateTo(0f, tween(680, easing = FastOutSlowInEasing))
        }
        launch {
            delay(130L)
            checkProgress.animateTo(1f, tween(360, easing = FastOutSlowInEasing))
        }
        launch {
            delay(200L)
            launch { textAlpha.animateTo(1f, tween(280)) }
            launch { textOffsetY.animateTo(0f, tween(280, easing = FastOutSlowInEasing)) }
        }
        delay(1_250L)
        onFinished()
    }

    SaltCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 42.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier.size(92.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .graphicsLayer {
                            scaleX = haloScale.value
                            scaleY = haloScale.value
                            alpha = haloAlpha.value
                        }
                        .clip(CircleShape)
                        .background(green),
                )
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .graphicsLayer {
                            scaleX = badgeScale.value
                            scaleY = badgeScale.value
                        }
                        .clip(CircleShape)
                        .background(green),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.size(34.dp)) {
                        val full = Path().apply {
                            moveTo(size.width * 0.16f, size.height * 0.52f)
                            lineTo(size.width * 0.41f, size.height * 0.77f)
                            lineTo(size.width * 0.85f, size.height * 0.27f)
                        }
                        val partial = Path()
                        val pm = PathMeasure()
                        pm.setPath(full, false)
                        pm.getSegment(0f, pm.length * checkProgress.value, partial, true)
                        drawPath(
                            path = partial,
                            color = Color.White,
                            style = Stroke(
                                width = 3.6.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.graphicsLayer {
                    alpha = textAlpha.value
                    translationY = textOffsetY.value
                },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BasicText(
                    text = "登录成功",
                    style = TextStyle(
                        color = c.text,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
                BasicText(
                    text = "欢迎回来，$displayName",
                    style = TextStyle(
                        color = c.muted,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                )
                BasicText(
                    text = "正在返回主页…",
                    style = TextStyle(
                        color = c.faint,
                        fontSize = 12.sp,
                    ),
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun QrLoginSection(onLoginSuccess: (String) -> Unit) {
    val c = KugouTheme.colors
    val tintSurface = if (c.isDark) Color.White.copy(alpha = 0.07f) else Color.Black.copy(alpha = 0.05f)
    val tintActive = if (c.isDark) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.92f)
    val tintBorder = if (c.isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.08f)

    var channel by remember { mutableStateOf(QrChannel.Kugou) }
    var qrBase64 by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf("正在获取二维码…") }
    var kugouKey by remember { mutableStateOf("") }
    var wxUuid by remember { mutableStateOf("") }
    var qqSession by remember { mutableStateOf<KugouApi.QqQrSession?>(null) }
    var generation by remember { mutableStateOf(0) }

    // 本机桌面版 QQ 快捷登录状态
    var qqQuickProbeGen by remember { mutableStateOf(0) }
    var qqQuickProbing by remember { mutableStateOf(false) }
    var qqQuickLoggingInUin by remember { mutableStateOf<String?>(null) }
    var qqQuickAccounts by remember { mutableStateOf<List<KugouApi.QqQuickAccount>>(emptyList()) }
    var qqQuickTk by remember { mutableStateOf("") }
    var qqQuickPort by remember { mutableStateOf(4301) }
    var qqQuickHint by remember { mutableStateOf("") }

    val pollSession = remember { mutableStateOf<QrPollSession?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            pollSession.value?.let {
                Diag.info("[login] 离开扫码登录：取消扫码轮询")
                it.cancel()
            }
        }
    }

    // 切到 QQ 渠道或点击「重新检测」时探测本机已登录的桌面版 QQ
    LaunchedEffect(channel, qqQuickProbeGen) {
        if (channel != QrChannel.QQ) return@LaunchedEffect
        qqQuickProbing = true
        qqQuickHint = "正在检测本机桌面版 QQ…"
        ApiExec.runInteractive(scope = "auth:qq-probe", cancelPreviousInScope = true, onResult = { r ->
            qqQuickProbing = false
            if (channel != QrChannel.QQ) return@runInteractive
            r.onSuccess { res ->
                if (res != null && res.accounts.isNotEmpty()) {
                    qqQuickAccounts = res.accounts
                    qqQuickTk = res.ptLocalTk
                    qqQuickPort = res.port
                    qqQuickHint = "检测到 ${res.accounts.size} 个本机 QQ 账号，点击即可快捷登录"
                } else {
                    qqQuickAccounts = emptyList()
                    qqQuickHint = res?.message?.ifBlank { "未检测到本机已登录的桌面版 QQ" }
                        ?: "未检测到本机已登录的桌面版 QQ"
                }
            }
            r.onFailure {
                qqQuickAccounts = emptyList()
                qqQuickHint = it.message?.takeIf { m -> m.isNotBlank() }?.let { m -> "检测本机 QQ 失败：$m" } ?: "检测本机 QQ 失败，请改用扫码登录"
            }
        }) {
            SidecarManager.ensureStarted() ?: return@runInteractive null
            KugouApi.qqQuickUins()
        }
    }

    LaunchedEffect(channel, generation) {
        pollSession.value?.cancel()
        pollSession.value = null
        kugouKey = ""
        wxUuid = ""
        qqSession = null
        statusText = "正在获取${channel.label}二维码…"
        qrBase64 = null
        val targetChannel = channel
        ApiExec.runInteractive(scope = "auth:qr", cancelPreviousInScope = true, onResult = { r ->
            if (channel != targetChannel) return@runInteractive
            r.onSuccess { payload ->
                when (payload) {
                    is KugouApi.QrKey -> {
                        kugouKey = payload.key
                        qrBase64 = payload.imageBase64.substringAfter("base64,", payload.imageBase64)
                        statusText = targetChannel.hint
                    }
                    is KugouApi.WxQrCreateResult -> {
                        wxUuid = payload.uuid
                        qrBase64 = payload.imageBase64.substringAfter("base64,", payload.imageBase64)
                        statusText = targetChannel.hint
                    }
                    is KugouApi.QqQrSession -> {
                        qqSession = payload
                        qrBase64 = payload.imageBase64.substringAfter("base64,", payload.imageBase64)
                        statusText = targetChannel.hint
                    }
                    else -> {
                        statusText = KugouApi.lastError?.takeIf { it.isNotBlank() }?.let { "获取${targetChannel.label}二维码失败：$it" }
                            ?: "获取${targetChannel.label}二维码失败，请稍后重试"
                    }
                }
            }
            r.onFailure { e -> statusText = e.message?.takeIf { it.isNotBlank() }?.let { "获取${targetChannel.label}二维码失败：$it" } ?: "获取${targetChannel.label}二维码失败，请稍后重试" }
        }) {
            SidecarManager.ensureStarted() ?: return@runInteractive null
            when (targetChannel) {
                QrChannel.Kugou -> KugouApi.qrKey()
                QrChannel.WeChat -> KugouApi.wxQrCreate()
                QrChannel.QQ -> KugouApi.qqQrCreate()
            }
        }
    }

    LaunchedEffect(channel, kugouKey, wxUuid, qqSession) {
        when (channel) {
            QrChannel.Kugou -> {
                if (kugouKey.isBlank()) return@LaunchedEffect
                pollSession.value?.cancel()
                val session = QrPollSession()
                pollSession.value = session
                val activeKey = kugouKey
                Diag.info("[login] 酷狗扫码轮询启动")
                Thread({
                    runQrPoll(
                        key = activeKey,
                        session = session,
                        onText = { statusText = it },
                        onSuccess = { token, userId, nickname ->
                            AuthStore.save(token, userId, nickname)
                            val who = nickname ?: userId
                            statusText = "登录成功：$who"
                            Diag.info("[login] 酷狗扫码登录成功 user=$who")
                            onLoginSuccess(who)
                        },
                    )
                }, "kugou-login-poll").apply { isDaemon = true }.start()
            }
            QrChannel.WeChat -> {
                if (wxUuid.isBlank()) return@LaunchedEffect
                pollSession.value?.cancel()
                val session = QrPollSession()
                pollSession.value = session
                val activeUuid = wxUuid
                Diag.info("[login] 微信扫码轮询启动")
                Thread({
                    runWxQrPoll(
                        uuid = activeUuid,
                        session = session,
                        onText = { statusText = it },
                        onSuccess = { token, userId, nickname, vipToken ->
                            AuthStore.save(token, userId, nickname, vipToken)
                            val who = nickname ?: userId
                            statusText = "登录成功：$who"
                            Diag.info("[login] 微信扫码登录成功 user=$who")
                            onLoginSuccess(who)
                        },
                    )
                }, "kugou-wx-login-poll").apply { isDaemon = true }.start()
            }
            QrChannel.QQ -> {
                val activeQq = qqSession ?: return@LaunchedEffect
                pollSession.value?.cancel()
                val session = QrPollSession()
                pollSession.value = session
                Diag.info("[login] QQ 扫码轮询启动")
                Thread({
                    runQqQrPoll(
                        qqSession = activeQq,
                        session = session,
                        onText = { statusText = it },
                        onSuccess = { token, userId, nickname, vipToken ->
                            AuthStore.save(token, userId, nickname, vipToken)
                            val who = nickname ?: userId
                            statusText = "登录成功：$who"
                            Diag.info("[login] QQ 扫码登录成功 user=$who")
                            onLoginSuccess(who)
                        },
                    )
                }, "kugou-qq-login-poll").apply { isDaemon = true }.start()
            }
        }
    }

    SaltCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 渠道子切换器：酷狗 App / QQ 登录 / 微信扫码
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(tintSurface)
                    .border(1.dp, tintBorder, RoundedCornerShape(10.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                QrChannel.entries.forEach { ch ->
                    val active = channel == ch
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) tintActive else Color.Transparent)
                            .clickable {
                                if (channel != ch) {
                                    channel = ch
                                }
                            },
                        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (active) ch.accentColor else c.faint.copy(alpha = 0.5f)),
                        )
                        BasicText(
                            text = ch.label,
                            style = TextStyle(
                                color = if (active) c.text else c.muted,
                                fontSize = 12.5.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                        )
                    }
                }
            }

            // QQ 专属：本机桌面版 QQ 一键快捷登录区
            if (channel == QrChannel.QQ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(tintSurface)
                        .border(1.dp, tintBorder, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        BasicText(
                            text = if (qqQuickProbing) "正在检测本机 QQ…" else "本机 QQ 快捷登录",
                            style = TextStyle(
                                color = c.text,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                        BasicText(
                            text = if (qqQuickProbing) "检测中" else "重新检测",
                            style = TextStyle(
                                color = if (qqQuickProbing) c.faint else QrChannel.QQ.accentColor,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(enabled = !qqQuickProbing && qqQuickLoggingInUin == null) {
                                    qqQuickProbeGen++
                                }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }

                    if (qqQuickAccounts.isNotEmpty()) {
                        qqQuickAccounts.forEach { acc ->
                            val isBusy = qqQuickLoggingInUin == acc.uin
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (c.isDark) Color.White.copy(alpha = 0.08f) else Color.White.copy(alpha = 0.85f))
                                    .border(1.dp, tintBorder, RoundedCornerShape(10.dp))
                                    .clickable(enabled = qqQuickLoggingInUin == null) {
                                        qqQuickLoggingInUin = acc.uin
                                        statusText = "正在通过本机 QQ（${acc.nickname}）快捷登录…"
                                        val tk = qqQuickTk
                                        val port = qqQuickPort
                                        ApiExec.runInteractive(scope = "auth:login", onResult = { r ->
                                            qqQuickLoggingInUin = null
                                            r.onSuccess { (login, err) ->
                                                if (login != null) {
                                                    pollSession.value?.cancel()
                                                    AuthStore.save(login.token, login.userId, login.nickname, login.vipToken)
                                                    val who = login.nickname ?: login.userId
                                                    statusText = "登录成功：$who"
                                                    Diag.info("[login] QQ 快捷登录成功 user=$who")
                                                    onLoginSuccess(who)
                                                } else {
                                                    statusText = err ?: "QQ 快捷登录失败，请改用下方扫码"
                                                }
                                            }
                                            r.onFailure {
                                                statusText = it.message?.takeIf { m -> m.isNotBlank() }?.let { m -> "QQ 快捷登录失败：$m" } ?: "QQ 快捷登录失败，请改用下方扫码"
                                            }
                                        }) {
                                            KugouApi.qqQuickLogin(acc.uin, tk, port)
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(30.dp)
                                            .clip(CircleShape)
                                            .background(QrChannel.QQ.accentColor.copy(alpha = 0.18f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        BasicText(
                                            text = "Q",
                                            style = TextStyle(
                                                color = QrChannel.QQ.accentColor,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Bold,
                                            ),
                                        )
                                    }
                                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        BasicText(
                                            text = acc.nickname,
                                            style = TextStyle(color = c.text, fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                                        )
                                        BasicText(
                                            text = acc.uin,
                                            style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                                        )
                                    }
                                }
                                BasicText(
                                    text = if (isBusy) "登录中…" else "一键登录",
                                    style = TextStyle(
                                        color = if (isBusy) c.muted else QrChannel.QQ.accentColor,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                )
                            }
                        }
                    } else if (qqQuickHint.isNotBlank()) {
                        BasicText(
                            text = qqQuickHint,
                            style = TextStyle(color = c.muted, fontSize = 12.sp),
                        )
                    }
                }
            }

            val b64 = qrBase64
            Box(
                modifier = Modifier
                    .size(212.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White)
                    .padding(12.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (b64 != null) {
                    val bitmap = remember(b64) { decodePng(b64) }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = "${channel.label}二维码",
                            modifier = Modifier.size(188.dp),
                        )
                    } else {
                        BasicText("二维码加载失败，请刷新重试", style = TextStyle(color = Color(0xFF666666), fontSize = 13.sp))
                    }
                } else {
                    BasicText("加载中…", style = TextStyle(color = Color(0xFF888888), fontSize = 13.sp))
                }
            }

            val isOk = statusText.startsWith("登录成功")
            val isErr = statusText.contains("失败") ||
                statusText.contains("过期") ||
                statusText.contains("取消") ||
                statusText.contains("受限") ||
                statusText.contains("拦截")
            val dotColor = when {
                isOk -> Color(0xFF34C759)
                isErr -> Color(0xFFFF453A)
                else -> channel.accentColor
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(tintSurface)
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
                BasicText(
                    text = statusText,
                    style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                )
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(tintSurface)
                    .border(1.dp, tintBorder, RoundedCornerShape(10.dp))
                    .clickable { generation++ }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                KugouIcon(GameIcons.Refresh, size = 14.dp, tint = c.text)
                BasicText(
                    text = "刷新二维码",
                    style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

@Composable
private fun PhoneLoginSection(onLoginSuccess: (String) -> Unit) {
    val c = KugouTheme.colors
    val fieldBg = if (c.isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.04f)
    val fieldBorder = if (c.isDark) Color.White.copy(alpha = 0.11f) else Color.Black.copy(alpha = 0.10f)

    var mobile by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf("请输入手机号并获取短信验证码") }
    var sending by remember { mutableStateOf(false) }
    var loggingIn by remember { mutableStateOf(false) }
    var cooldown by remember { mutableStateOf(0) }
    var accounts by remember { mutableStateOf<List<PhoneLoginApi.AccountOption>>(emptyList()) }

    LaunchedEffect(cooldown) {
        if (cooldown > 0) {
            delay(1_000L)
            cooldown--
        }
    }

    fun doLogin(selectedUserId: String? = null) {
        if (loggingIn) return
        val m = mobile.trim()
        val v = code.trim()
        if (!PhoneLoginApi.isValidMobile(m)) {
            statusText = "请输入正确的 11 位手机号"
            return
        }
        if (!PhoneLoginApi.isValidCode(v)) {
            statusText = "请输入 4~8 位数字验证码"
            return
        }
        loggingIn = true
        statusText = "正在登录…"
        ApiExec.runInteractive(scope = "auth:login", onResult = { r ->
            loggingIn = false
            r.onSuccess { res ->
                when (res) {
                    is PhoneLoginApi.LoginResult.Success -> {
                        AuthStore.save(res.token, res.userId, res.nickname, res.vipToken)
                        accounts = emptyList()
                        val who = res.nickname ?: res.userId
                        statusText = "登录成功：$who"
                        onLoginSuccess(who)
                    }
                    is PhoneLoginApi.LoginResult.MultiAccount -> {
                        accounts = res.accounts
                        statusText = "该手机号绑定了多个账号，请在下方选择"
                    }
                    is PhoneLoginApi.LoginResult.Failure -> {
                        statusText = res.message
                    }
                }
            }
            r.onFailure { e -> statusText = e.message?.takeIf { it.isNotBlank() }?.let { "登录失败：$it" } ?: "登录失败，请稍后重试" }
        }) {
            PhoneLoginApi.login(m, v, selectedUserId)
        }
    }

    SaltCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(
                    text = "手机号码",
                    style = TextStyle(color = c.muted, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(fieldBg)
                        .border(1.dp, fieldBorder, RoundedCornerShape(11.dp))
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BasicText(
                        text = "+86",
                        style = TextStyle(color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                    )
                    Box(Modifier.width(1.dp).height(18.dp).background(fieldBorder))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (mobile.isEmpty()) {
                            BasicText("请输入 11 位手机号", style = TextStyle(color = c.faint, fontSize = 14.sp))
                        }
                        BasicTextField(
                            value = mobile,
                            onValueChange = { value ->
                                mobile = value.filter { it.isDigit() }.take(11)
                                accounts = emptyList()
                            },
                            singleLine = true,
                            textStyle = TextStyle(color = c.text, fontSize = 14.sp),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(
                    text = "短信验证码",
                    style = TextStyle(color = c.muted, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(fieldBg)
                        .border(1.dp, fieldBorder, RoundedCornerShape(11.dp))
                        .padding(start = 14.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (code.isEmpty()) {
                            BasicText("请输入验证码", style = TextStyle(color = c.faint, fontSize = 14.sp))
                        }
                        BasicTextField(
                            value = code,
                            onValueChange = { value -> code = value.filter { it.isDigit() }.take(8) },
                            singleLine = true,
                            textStyle = TextStyle(color = c.text, fontSize = 14.sp),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    val canSend = !sending && cooldown == 0 && PhoneLoginApi.isValidMobile(mobile)
                    Box(
                        modifier = Modifier
                            .height(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (canSend) c.accent.copy(alpha = 0.16f) else Color.Transparent)
                            .clickable(enabled = canSend) {
                                sending = true
                                statusText = "正在发送验证码…"
                                val target = mobile.trim()
                                ApiExec.runInteractive(scope = "auth:sms", onResult = { r ->
                                    sending = false
                                    r.onSuccess { res ->
                                        statusText = res.message
                                        if (res.ok) cooldown = PhoneLoginApi.CAPTCHA_COOLDOWN_SEC
                                    }
                                    r.onFailure { e -> statusText = e.message?.takeIf { it.isNotBlank() }?.let { "发送失败：$it" } ?: "发送失败，请稍后重试" }
                                }) {
                                    PhoneLoginApi.sendCaptcha(target)
                                }
                            }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = when {
                                sending -> "发送中…"
                                cooldown > 0 -> "${cooldown}s"
                                else -> "获取验证码"
                            },
                            style = TextStyle(
                                color = if (canSend) c.accent else c.faint,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }
            }

            BasicText(
                text = statusText,
                style = TextStyle(
                    color = when {
                        statusText.startsWith("登录成功") -> Color(0xFF34C759)
                        statusText.contains("失败") || statusText.contains("正确") -> Color(0xFFFF453A)
                        else -> c.muted
                    },
                    fontSize = 12.5.sp,
                ),
            )

            val canLogin = !loggingIn && PhoneLoginApi.isValidMobile(mobile) && PhoneLoginApi.isValidCode(code)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (canLogin) c.accent else fieldBg)
                    .clickable(enabled = canLogin) { doLogin() },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = if (loggingIn) "登录中…" else "登录",
                    style = TextStyle(
                        color = if (canLogin) Color.White else c.faint,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            }
        }
    }

    if (accounts.isNotEmpty()) {
        SaltCard(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicText(
                    text = "选择要登录的账号",
                    style = TextStyle(color = c.muted, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                accounts.forEach { acc ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(fieldBg)
                            .clickable { doLogin(acc.userId) }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            BasicText(
                                text = acc.nickname,
                                style = TextStyle(color = c.text, fontSize = 14.sp, fontWeight = FontWeight.Medium),
                            )
                            BasicText(
                                text = "ID：${acc.userId}",
                                style = TextStyle(color = c.muted, fontSize = 12.sp),
                            )
                        }
                        KugouIcon(GameIcons.ChevronRight, size = 15.dp, tint = c.muted)
                    }
                }
            }
        }
    }
}

private fun decodePng(b64: String): ImageBitmap? = try {
    val bytes = java.util.Base64.getDecoder().decode(b64)
    val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))
    img?.toComposeImageBitmap()
} catch (e: Throwable) {
    Diag.warn("[login] 二维码解码失败：${e.message}")
    null
}
