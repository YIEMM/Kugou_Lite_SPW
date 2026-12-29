package cn.spw.kugou.lite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.text.style.TextOverflow
import cn.spw.kugou.lite.host.MiniNoticeTone
import cn.spw.kugou.lite.host.MiniPlayerNotice
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.host.BufferShow
import cn.spw.kugou.lite.host.miniPlayerGlassSource
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.material.glass

/** 胶囊尺寸，照示例：148×44，圆角 22。 */
internal val CAPSULE_WIDTH = 148.dp
internal val CAPSULE_HEIGHT = 44.dp
private val CAPSULE_RADIUS = 22.dp

private val ACCENT_A = Color(0xFF5AC8FA)
private val ACCENT_B = Color(0xFF7B6CFF)

/**
 * 缓冲胶囊（样式来自用户 2026-12-05 给的示例「亚克力加载胶囊 148×44」）。
 *
 * | 状态 | 边缘 | 左侧 | 右侧 |
 * |---|---|---|---|
 * | [BufferShow.Downloading] | 边缘进度条，从左到右亮起 | 呼吸的小圆点 | 百分比 |
 * | [BufferShow.Waiting] | 边缘加载条，一段光带沿边缘跑一圈 | 呼吸的小圆点 | 三个跳动的点 |
 *
 * ## 底由宿主的玻璃来画
 *
 * 用户要求（2026-12-05）：「把乳白这些颜色全去掉，让宿主自绘」，而且背景要真的模糊。
 * 胶囊的底是 `Modifier.glass(...)` —— 宿主界面库（Salt UI）的玻璃，模糊的是宿主登记为
 * 「播放栏玻璃来源」的那层内容，也就是播放栏背后被模糊的同一层。来源与效果都跟播放栏一致：
 * 来源见 [miniPlayerGlassSource]（与播放栏共用，所以宿主没给播放栏开玻璃时胶囊也没有），
 * 效果是 `SaltTheme.glassEffect`（宿主主题配的那一种）。这里不画任何底色、边框、高光、投影；
 * 文字与细线用宿主主题的文字色。
 *
 * 这之前走过两段弯路：手画的乳白渐变（用户：「把乳白颜色全去掉」），以及 `Modifier.material()`
 * （它跟的是宿主「壁纸材质」设置，用户设成「无」时只剩半透明底色，实测「没有模糊」）。
 *
 * 拿不到宿主玻璃时（宿主更新改了结构、反查不上），用半透明的主题背景色垫一下，保证看得清。
 */
// Salt UI 的玻璃接口标注为「可能变动」：宿主升级后若签名变了，这里是第一个编译不过的地方
@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun BufferCapsule(show: BufferShow, modifier: Modifier = Modifier) {
    // 显示以来的毫秒数，驱动全部动画
    val phase = remember { mutableLongStateOf(0L) }
    // 平滑后的进度：下载进度每 120ms 才来一次，直接画会一格一格跳
    val shown = remember { mutableFloatStateOf(0f) }
    val current by rememberUpdatedState(show)
    LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (true) {
            withFrameNanos { now -> phase.longValue = (now - start) / 1_000_000L }
            val target = (current as? BufferShow.Downloading)?.fraction ?: 0f
            shown.floatValue += (target - shown.floatValue) * 0.22f
        }
    }

    val progress = if (show is BufferShow.Downloading) shown.floatValue else 0f
    val shape = RoundedCornerShape(CAPSULE_RADIUS)
    val textColor = SaltTheme.colors.text
    val glass = miniPlayerGlassSource()
    val base = if (glass != null) {
        // clip 放在 glass 之后：只裁我们自己的内容（细环的柔光别溢出轮廓），不动玻璃本身
        modifier.glass(source = glass, shape = shape, effect = SaltTheme.glassEffect).clip(shape)
    } else {
        modifier.background(SaltTheme.colors.background.copy(alpha = 0.55f), shape)
    }
    val waiting = show == BufferShow.Waiting
    Box(base) {
        Canvas(Modifier.matchParentSize()) {
            drawCapsuleEdge(progress, phase.longValue, waiting, trackColor = textColor.copy(alpha = 0.18f))
        }
        Row(
            Modifier.fillMaxSize().padding(start = 9.dp, end = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(26.dp)) {
                    val scale = capsuleDotScale(phase.longValue)
                    val alpha = capsuleDotAlpha(phase.longValue)
                    val radius = 3.dp.toPx() * scale
                    drawCircle(ACCENT_B, radius = radius + 4.dp.toPx(), alpha = 0.28f * alpha)
                    drawCircle(
                        Brush.linearGradient(listOf(ACCENT_A, ACCENT_B)),
                        radius = radius,
                        alpha = alpha,
                    )
                }
            }
            Spacer(Modifier.width(7.dp))
            BasicText(
                text = "加载中",
                style = TextStyle(
                    fontSize = 12.sp,
                    letterSpacing = 0.5.sp,
                    color = textColor.copy(alpha = 0.78f),
                ),
            )
            Spacer(Modifier.weight(1f))
            Box(Modifier.widthIn(min = 34.dp), contentAlignment = Alignment.CenterEnd) {
                if (show is BufferShow.Downloading) {
                    BasicText(
                        text = "${capsulePercent(progress)}%",
                        style = TextStyle(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.2.sp,
                            color = textColor.copy(alpha = 0.9f),
                            fontFeatureSettings = "tnum",
                        ),
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        repeat(3) { i ->
                            val lift = capsuleDotLift(phase.longValue, i)
                            Canvas(
                                Modifier
                                    .size(3.dp)
                                    .offset(y = (-1 * lift).dp),
                            ) {
                                drawCircle(textColor.copy(alpha = 0.72f), alpha = capsuleDotBlink(phase.longValue, i))
                            }
                            if (i < 2) Spacer(Modifier.width(2.5.dp))
                        }
                    }
                }
            }
        }
    }
}

/**
 * 胶囊边缘的细环。
 *
 * - 下载中：环被一个从左往右展开的矩形裁出，等于「从左到右亮起」。
 * - 等待中：一段光带**沿着边缘跑**。用虚线的相位偏移实现 —— 虚线天然贴着轮廓走，
 *   不会飞出去。早先把整个描边形状旋转，转起来的圆角矩形和胶囊轮廓对不上，光带就画飞了
 *   （用户 2026-12-05：「乱飘」）。
 */
internal fun DrawScope.drawCapsuleEdge(
    progress: Float,
    tMs: Long,
    waiting: Boolean,
    trackColor: Color,
) {
    val w = size.width
    val h = size.height
    val r = CAPSULE_RADIUS.toPx()
    val inset = 1.7.dp.toPx()
    val stroke = 1.7.dp.toPx()
    val topLeft = Offset(inset, inset)
    val rect = Size(w - inset * 2f, h - inset * 2f)
    val corner = CornerRadius(r - inset, r - inset)
    val gradient = Brush.horizontalGradient(listOf(ACCENT_A, ACCENT_B), startX = inset, endX = w - inset)

    // 底环
    drawRoundRect(trackColor, topLeft, rect, corner, style = Stroke(stroke))

    if (!waiting) {
        if (progress <= 0f) return
        val reach = inset + rect.width * progress.coerceIn(0f, 1f)
        // 裁剪框的上、下、左要盖住描边的**外侧半边**：描边以轮廓为中心线、内外各伸一半，
        // 框正好压在轮廓上的话亮线只剩轨道线的一半粗（BufferCapsuleEdgeTest 抓到的）。
        // 右边停在进度线再多伸半根线，线头是平的。
        clipRect(left = 0f, top = 0f, right = reach + stroke / 2f, bottom = h) {
            drawRoundRect(gradient, topLeft, rect, corner, style = Stroke(stroke * 3f), alpha = 0.22f)
            drawRoundRect(gradient, topLeft, rect, corner, style = Stroke(stroke))
        }
        return
    }

    // 光带：周长的 28%，1.3 秒跑一圈
    val perimeter = capsulePerimeter(rect.width, rect.height, r - inset)
    val band = perimeter * 0.28f
    val offset = capsuleTravel(tMs) * perimeter
    val dash = PathEffect.dashPathEffect(floatArrayOf(band, perimeter - band), phase = -offset)
    drawRoundRect(gradient, topLeft, rect, corner, style = Stroke(stroke * 3f, pathEffect = dash), alpha = 0.22f)
    drawRoundRect(gradient, topLeft, rect, corner, style = Stroke(stroke, pathEffect = dash))
}

/** 圆角矩形的周长。 */
internal fun capsulePerimeter(width: Float, height: Float, cornerRadius: Float): Float =
    2f * (width + height - 4f * cornerRadius) + 2f * Math.PI.toFloat() * cornerRadius

/** 等待光带沿边缘跑过的比例（0..1），1.3 秒一圈，与 [capsuleSpinDegrees] 同周期。 */
internal fun capsuleTravel(tMs: Long): Float = capsuleSpinDegrees(tMs) / 360f

/**
 * 播放栏上方的悬浮提示胶囊：与 [BufferCapsule] 共用宿主播放栏实时毛玻璃（[miniPlayerGlassSource]），
 * 用于承载风控、登录失效、频控与无版权等播放提示，不再挤占歌单页面正文空间。
 */
@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun MiniPlayerNoticeCapsule(
    notice: MiniPlayerNotice,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(20.dp)
    val textColor = SaltTheme.colors.text
    val glass = miniPlayerGlassSource()
    val dotColor = when (notice.tone) {
        MiniNoticeTone.Warning -> Color(0xFFFF9F0A)
        MiniNoticeTone.Accent -> ACCENT_A
        MiniNoticeTone.Neutral -> textColor.copy(alpha = 0.55f)
    }
    val borderColor = when (notice.tone) {
        MiniNoticeTone.Warning -> Color(0xFFFF9F0A).copy(alpha = 0.42f)
        MiniNoticeTone.Accent -> ACCENT_A.copy(alpha = 0.42f)
        MiniNoticeTone.Neutral -> textColor.copy(alpha = 0.14f)
    }
    val base = if (glass != null) {
        modifier
            .height(40.dp)
            .glass(source = glass, shape = shape, effect = SaltTheme.glassEffect)
            .clip(shape)
            .border(0.8.dp, borderColor, shape)
    } else {
        modifier
            .height(40.dp)
            .clip(shape)
            .background(SaltTheme.colors.background.copy(alpha = 0.82f), shape)
            .border(0.8.dp, borderColor, shape)
    }

    Row(
        modifier = base.padding(start = 13.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        BasicText(
            text = notice.text,
            style = TextStyle(
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = textColor.copy(alpha = 0.92f),
            ),
            modifier = Modifier.widthIn(max = 380.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val actionLabel = notice.actionLabel
        val onAction = notice.onAction
        if (actionLabel != null && onAction != null) {
            val pillBg = when (notice.tone) {
                MiniNoticeTone.Warning -> Color(0xFFFF9F0A).copy(alpha = 0.24f)
                MiniNoticeTone.Accent -> ACCENT_A.copy(alpha = 0.24f)
                MiniNoticeTone.Neutral -> textColor.copy(alpha = 0.12f)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(pillBg)
                    .border(0.6.dp, borderColor, RoundedCornerShape(12.dp))
                    .clickable {
                        onDismiss()
                        onAction()
                    }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = actionLabel,
                    style = TextStyle(
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = textColor,
                    ),
                    maxLines = 1,
                )
            }
        }
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .clickable { onDismiss() },
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "×",
                style = TextStyle(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = textColor.copy(alpha = 0.55f),
                ),
            )
        }
    }
}
