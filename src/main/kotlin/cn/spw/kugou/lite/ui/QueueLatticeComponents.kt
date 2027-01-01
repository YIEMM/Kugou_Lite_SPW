@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
)

package cn.spw.kugou.lite.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.sidecar.Song
import kotlin.math.abs
import kotlin.math.roundToInt

internal val LatticeCloseIcon: ImageVector by lazy {
    ImageVector.Builder("LatticeClose", 18.dp, 18.dp, 24f, 24f)
        .addPath(
            PathParser().parsePathString("M6 6l12 12M18 6L6 18").toNodes(),
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2.1f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ).build()
}

internal fun formatLatticeMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(m, s)
}

/**
 * 拼接墙播放时钟平滑锁相环（PLL）状态机。
 *
 * 解决三类实机问题：
 * 1. 宿主/MV 采样小幅滞后或超前（|偏差| <= [snapThresholdMs]）时，不直接硬覆盖（会回弹）也不硬冻结
 *    （会卡顿），而是按 0.80x~1.25x 微微调速在约 1 秒内丝滑吸收误差；
 * 2. 点击/拖动进度条触发异步 seek 后，在 [seekHoldMs] 锁定期内忽略旧位置回报，防止松手回弹；
 * 3. 暂停恢复时重锚本地时钟，切歌时立即清零。
 */
internal class LatticePlaybackClock(
    private val snapThresholdMs: Long = 1_800L,
    private val seekHoldMs: Long = 1_200L,
    private val seekConvergeToleranceMs: Long = 1_500L,
    private val maxFrameStepMs: Long = 200L,
    private val deadbandMs: Long = 30L,
    private val minRate: Double = 0.80,
    private val maxRate: Double = 1.25,
) {
    private var positionDoubleMs: Double = 0.0
    val positionMs: Long
        get() = positionDoubleMs.toLong().coerceAtLeast(0L)

    private var lastTrackId: String = ""
    private var hasAnchor: Boolean = false
    private var lastSampledPos: Long = -1L
    private var lastSampleWallMs: Long = 0L
    private var lastFrameWallMs: Long = 0L
    private var wasPlaying: Boolean = false
    private var pendingSeekTargetMs: Long = -1L
    private var pendingSeekUntilMs: Long = 0L

    fun reset(trackId: String = "") {
        lastTrackId = trackId
        positionDoubleMs = 0.0
        hasAnchor = false
        lastSampledPos = -1L
        lastSampleWallMs = 0L
        lastFrameWallMs = 0L
        wasPlaying = false
        pendingSeekTargetMs = -1L
        pendingSeekUntilMs = 0L
    }

    fun requestSeek(targetMs: Long, nowMs: Long) {
        val clamped = targetMs.coerceAtLeast(0L)
        positionDoubleMs = clamped.toDouble()
        hasAnchor = true
        lastSampledPos = clamped
        lastSampleWallMs = nowMs
        lastFrameWallMs = nowMs
        pendingSeekTargetMs = clamped
        pendingSeekUntilMs = nowMs + seekHoldMs
    }

    fun update(
        trackId: String,
        sampledPosMs: Long?,
        isPlaying: Boolean,
        nowMs: Long,
    ): Long {
        if (trackId != lastTrackId) {
            reset(trackId)
        }

        val frameDtMs = if (lastFrameWallMs > 0L) {
            (nowMs - lastFrameWallMs).coerceIn(0L, maxFrameStepMs)
        } else {
            0L
        }
        lastFrameWallMs = nowMs

        // 暂停 -> 恢复：重锚采样时钟，避免把暂停期间的墙钟差当成播放进度
        if (isPlaying && !wasPlaying && hasAnchor) {
            lastSampleWallMs = nowMs
            lastSampledPos = positionMs
        }
        wasPlaying = isPlaying

        // 1. 主动 seek 锁定期：忽略尚未收敛到目标附近的旧宿主/MV 位置，同时按 1.0x 平滑推进
        if (pendingSeekTargetMs >= 0L) {
            val converged = sampledPosMs != null && abs(sampledPosMs - pendingSeekTargetMs) <= seekConvergeToleranceMs
            val expired = nowMs >= pendingSeekUntilMs
            if (converged) {
                val pos = sampledPosMs!!.coerceAtLeast(0L)
                pendingSeekTargetMs = -1L
                pendingSeekUntilMs = 0L
                lastSampledPos = pos
                lastSampleWallMs = nowMs
                hasAnchor = true
                // 收敛后交由平滑调速吸收残余小误差，避免二次跳动
                if (abs(pos - positionDoubleMs) > snapThresholdMs) {
                    positionDoubleMs = pos.toDouble()
                }
            } else if (!expired) {
                if (isPlaying && frameDtMs > 0L) {
                    positionDoubleMs += frameDtMs.toDouble()
                }
                return positionMs
            } else {
                pendingSeekTargetMs = -1L
                pendingSeekUntilMs = 0L
            }
        }

        // 2. 吸收新采样作为目标参考点
        if (sampledPosMs != null && sampledPosMs != lastSampledPos) {
            val pos = sampledPosMs.coerceAtLeast(0L)
            lastSampledPos = pos
            lastSampleWallMs = nowMs
            if (!hasAnchor) {
                hasAnchor = true
                positionDoubleMs = pos.toDouble()
                return positionMs
            }
            val delta = pos - positionDoubleMs
            // 暂停态或大幅跳转（用户拖动宿主底栏 / 单曲循环回零）：立即跟随
            if (!isPlaying || abs(delta) > snapThresholdMs) {
                positionDoubleMs = pos.toDouble()
                return positionMs
            }
        }

        // 3. 播放中每帧按平滑锁相速度推进（0.80x ~ 1.25x），既不回弹也不卡顿
        if (isPlaying && hasAnchor && frameDtMs > 0L) {
            val targetPosMs = if (lastSampleWallMs > 0L) {
                lastSampledPos.toDouble() + (nowMs - lastSampleWallMs).coerceIn(0L, 2_000L).toDouble()
            } else {
                positionDoubleMs
            }
            val errMs = targetPosMs - positionDoubleMs
            val rate = if (abs(errMs) <= deadbandMs) {
                1.0
            } else {
                (1.0 + errMs / 1_000.0).coerceIn(minRate, maxRate)
            }
            positionDoubleMs += frameDtMs.toDouble() * rate
        }

        return positionMs
    }
}

/**
 * 逐字卡拉 OK 光条平滑扫过组件。
 *
 * 按音节真实时间戳算出已唱字符偏移 [litChars]，再借助 `TextLayoutResult` 对每一行独立生成
 * 柔和水平渐变遮罩（已唱区域 alpha=1.0，光条羽化区 1.0→0.32，未唱区域 0.32），支持多行无缝衔接。
 */
@Composable
internal fun KaraokeSweepText(
    text: String,
    words: List<LatticeWord>,
    positionMs: Long,
    style: TextStyle,
    maxLines: Int = 2,
) {
    var layout by remember(text) { mutableStateOf<TextLayoutResult?>(null) }

    val totalChars = text.length.coerceAtLeast(1)
    var litChars = 0f
    var cursor = 0
    for (w in words) {
        val len = w.text.length
        if (len <= 0) continue
        val dur = (w.endMs - w.startMs).coerceIn(60L, 4000L).toFloat()
        val p = when {
            positionMs >= w.endMs -> 1f
            positionMs <= w.startMs -> 0f
            else -> ((positionMs - w.startMs).toFloat() / dur).coerceIn(0f, 1f)
        }
        litChars = (cursor + len * p)
        if (p < 1f) break
        cursor += len
    }
    if (cursor >= totalChars) litChars = totalChars.toFloat()

    BasicText(
        text = text,
        style = style,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { layout = it },
        modifier = Modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val tl = layout
                if (tl == null || size.width <= 1f || size.height <= 1f) return@drawWithContent
                val baseAlpha = 0.32f
                val featherPx = 42.dp.toPx()

                for (lineIdx in 0 until tl.lineCount) {
                    val lStart = tl.getLineStart(lineIdx)
                    val lEnd = tl.getLineEnd(lineIdx, visibleEnd = true).coerceAtLeast(lStart + 1)
                    val top = tl.getLineTop(lineIdx)
                    val bottom = tl.getLineBottom(lineIdx)
                    val lineH = (bottom - top).coerceAtLeast(1f)
                    val lineLeft = tl.getLineLeft(lineIdx)
                    val lineRight = tl.getLineRight(lineIdx).coerceAtLeast(lineLeft + 1f)
                    val lineW = (lineRight - lineLeft).coerceAtLeast(1f)

                    val frac = ((litChars - lStart) / (lEnd - lStart).coerceAtLeast(1)).coerceIn(0f, 1f)
                    val sweepX = lineLeft + frac * lineW

                    val brush = when {
                        frac <= 0f -> Brush.horizontalGradient(
                            colors = listOf(Color.White.copy(alpha = baseAlpha), Color.White.copy(alpha = baseAlpha)),
                            startX = lineLeft,
                            endX = lineRight,
                        )
                        frac >= 1f -> Brush.horizontalGradient(
                            colors = listOf(Color.White, Color.White),
                            startX = lineLeft,
                            endX = lineRight,
                        )
                        else -> {
                            val softStart = (sweepX - featherPx * 0.55f).coerceAtLeast(lineLeft)
                            val softEnd = (sweepX + featherPx * 0.45f).coerceAtMost(lineRight).coerceAtLeast(softStart + 1f)
                            Brush.horizontalGradient(
                                0f to Color.White,
                                ((softStart - lineLeft) / lineW).coerceIn(0f, 1f) to Color.White,
                                ((softEnd - lineLeft) / lineW).coerceIn(0f, 1f) to Color.White.copy(alpha = baseAlpha),
                                1f to Color.White.copy(alpha = baseAlpha),
                                startX = lineLeft,
                                endX = lineRight,
                            )
                        }
                    }

                    drawRect(
                        brush = brush,
                        topLeft = Offset(0f, top),
                        size = Size(size.width, lineH),
                        blendMode = BlendMode.DstIn,
                    )
                }
            },
    )
}

@Composable
internal fun LatticeSettingSectionTitle(title: String) {
    BasicText(
        text = title,
        style = TextStyle(
            color = Color.White.copy(alpha = 0.56f),
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.6.sp,
        ),
        modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 0.dp),
    )
}

@Composable
internal fun LatticeSettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val alpha = if (enabled) 1f else 0.45f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = if (checked && enabled) 0.10f else 0.05f))
            .border(1.dp, Color.White.copy(alpha = if (checked && enabled) 0.18f else 0.08f), RoundedCornerShape(12.dp))
            .let { base -> if (enabled) base.clickable { onCheckedChange(!checked) } else base }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            BasicText(
                text = title,
                style = TextStyle(
                    color = Color.White.copy(alpha = 0.95f * alpha),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = subtitle,
                style = TextStyle(
                    color = Color.White.copy(alpha = 0.62f * alpha),
                    fontSize = 10.sp,
                    lineHeight = 13.sp,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        SaltSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = Modifier.graphicsLayer { this.alpha = alpha },
        )
    }
}

@Composable
internal fun LatticeVolumeBalanceRow(
    balance: Float,
    actualVolumePercent: Double,
    enabled: Boolean,
    accent: Color,
    onChange: (Float) -> Unit,
) {
    val alpha = if (enabled) 1f else 0.45f
    val latestOnChange by rememberUpdatedState(onChange)
    var dragging by remember { mutableStateOf(false) }
    val maxBalance = 1.5f
    val fraction = (balance / maxBalance).coerceIn(0f, 1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = if (enabled) 0.08f else 0.04f))
            .border(1.dp, Color.White.copy(alpha = if (enabled) 0.14f else 0.08f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BasicText(
                text = "MV 音量平衡",
                style = TextStyle(
                    color = Color.White.copy(alpha = 0.95f * alpha),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
            )
            BasicText(
                text = "${(balance * 100f).roundToInt()}% · 实际 ${actualVolumePercent.roundToInt()}%",
                style = TextStyle(
                    color = Color.White.copy(alpha = 0.72f * alpha),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp)
                .let { base ->
                    if (!enabled) base else base
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                val f = (offset.x / size.width.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                                latestOnChange((f * maxBalance).coerceIn(0f, maxBalance))
                            }
                        }
                        .pointerInput(Unit) {
                            detectHorizontalDragGestures(
                                onDragStart = { offset ->
                                    dragging = true
                                    val f = (offset.x / size.width.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                                    latestOnChange((f * maxBalance).coerceIn(0f, maxBalance))
                                },
                                onHorizontalDrag = { change, _ ->
                                    change.consume()
                                    val f = (change.position.x / size.width.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                                    latestOnChange((f * maxBalance).coerceIn(0f, maxBalance))
                                },
                                onDragEnd = { dragging = false },
                                onDragCancel = { dragging = false },
                            )
                        }
                },
        ) {
            val cy = size.height / 2f
            val thumbR = if (dragging) 5.5.dp.toPx() else 4.5.dp.toPx()
            val trackH = 3.5.dp.toPx()
            val startX = thumbR
            val endX = (size.width - thumbR).coerceAtLeast(startX)
            val fillX = startX + (endX - startX) * fraction
            val unityX = startX + (endX - startX) * (1f / maxBalance)

            drawLine(
                color = Color.White.copy(alpha = 0.16f * alpha),
                start = Offset(startX, cy),
                end = Offset(endX, cy),
                strokeWidth = trackH,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = Color.White.copy(alpha = 0.36f * alpha),
                start = Offset(unityX, cy - 4.dp.toPx()),
                end = Offset(unityX, cy + 4.dp.toPx()),
                strokeWidth = 1.2.dp.toPx(),
                cap = StrokeCap.Round,
            )
            if (fillX > startX) {
                drawLine(
                    color = accent.copy(alpha = alpha),
                    start = Offset(startX, cy),
                    end = Offset(fillX, cy),
                    strokeWidth = trackH,
                    cap = StrokeCap.Round,
                )
            }
            drawCircle(
                color = Color.White.copy(alpha = alpha),
                radius = thumbR,
                center = Offset(fillX, cy),
            )
        }
    }
}

@Composable
internal fun LatticePosterTile(
    inst: QueueLatticeMath.PlacedInstance,
    song: Song,
    isCurrent: Boolean,
    isHostPlaying: Boolean,
    positionMs: Long,
    durationOverrideMs: Long = 0L,
    lyrics: List<LatticeLyricLine>,
    lightsOut: Boolean,
    blurCoverBg: Boolean,
    mvFrame: ImageBitmap?,
    mvDanmakuItems: List<cn.spw.kugou.lite.sidecar.DanmakuApi.DanmakuItem> = emptyList(),
    mvDanmakuOn: Boolean = false,
    onToggleMvDanmaku: (() -> Unit)? = null,
    isMvTakeover: Boolean = false,
    hideLyricsOnMv: Boolean,
    hideControls: Boolean,
    hideControlsOnlyOnMv: Boolean,
    accent: Color,
    onSingleClick: () -> Unit,
    onDoubleClick: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeek: ((Long) -> Unit)? = null,
    onCollapse: () -> Unit,
) {
    val density = LocalDensity.current
    val springSpec = spring<Float>(stiffness = 300f, dampingRatio = 0.88f)
    val animX by animateFloatAsState(targetValue = inst.worldX, animationSpec = springSpec, label = "px")
    val animY by animateFloatAsState(targetValue = inst.worldY, animationSpec = springSpec, label = "py")
    val animW by animateFloatAsState(targetValue = inst.worldW, animationSpec = springSpec, label = "pw")
    val animH by animateFloatAsState(targetValue = inst.worldH, animationSpec = springSpec, label = "ph")

    val wDp = with(density) { animW.toDp() }
    val hDp = with(density) { animH.toDp() }
    var fallbackCoverUrl by remember(song.hash, song.title) { mutableStateOf<String?>(null) }
    val baseCoverUrl = song.coverUrl(300)
    val hiResCoverUrl = if (inst.isExpanded) song.coverUrl(480) else null
    LaunchedEffect(song.hash, baseCoverUrl) {
        if (baseCoverUrl.isNullOrBlank() && song.title.isNotBlank()) {
            fallbackCoverUrl = RestoredCoverCache.resolve(song)
        }
    }
    val baseImgs = rememberRecognizeCardImages(baseCoverUrl ?: fallbackCoverUrl)
    val hiResImgs = rememberRecognizeCardImages(hiResCoverUrl)
    val imgs = hiResImgs ?: baseImgs
    val fallbackBrush = remember(song.hash, song.title) {
        val seed = (song.hash.ifBlank { song.title }).hashCode()
        val hue = ((seed and 0x7FFFFFFF) % 360).toFloat()
        val c1 = Color.hsv(hue, 0.36f, 0.26f)
        val c2 = Color.hsv((hue + 32f) % 360f, 0.42f, 0.14f)
        Brush.linearGradient(listOf(c1, c2))
    }

    Box(
        modifier = Modifier
            .graphicsLayer {
                translationX = animX
                translationY = animY
            }
            .wrapContentSize(align = Alignment.TopStart, unbounded = true)
            .size(width = wDp, height = hDp)
            .clipToBounds()
            .background(fallbackBrush)
            .then(
                if (isCurrent) Modifier.border(3.dp, accent)
                else Modifier,
            )
            .combinedClickable(
                onClick = onSingleClick,
                onDoubleClick = onDoubleClick,
            ),
    ) {
        val showingMv = inst.isExpanded && mvFrame != null
        val shouldHideControls = hideControls && (!hideControlsOnlyOnMv || showingMv)
        val bmp = imgs?.sharp
        if (showingMv) {
            Image(
                bitmap = mvFrame!!,
                contentDescription = "${song.title} MV",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = song.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .let { base ->
                        if (inst.isExpanded && blurCoverBg) {
                            base
                                .graphicsLayer {
                                    scaleX = 1.08f
                                    scaleY = 1.08f
                                }
                                .blur(radius = 22.dp, edgeTreatment = BlurredEdgeTreatment.Rectangle)
                        } else {
                            base
                        }
                    },
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    when {
                        showingMv -> Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.50f),
                                Color.Black.copy(alpha = 0.12f),
                                Color.Black.copy(alpha = if (shouldHideControls) 0.42f else 0.78f),
                            ),
                        )
                        inst.isExpanded -> Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.58f),
                                Color.Black.copy(alpha = 0.48f),
                                Color.Black.copy(alpha = 0.86f),
                            ),
                        )
                        else -> Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.06f),
                                Color.Black.copy(alpha = 0.24f),
                                Color.Black.copy(alpha = 0.88f),
                            ),
                        )
                    },
                ),
        )

        if (lightsOut && !isCurrent && !inst.isExpanded) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.80f)))
        }

        val badgeText = (if (isCurrent) "正在播放 · " else "") + (inst.queueIndex + 1).toString().padStart(2, '0')
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(14.dp)
                .background(Color.Black.copy(alpha = if (isCurrent) 0.82f else 0.62f))
                .padding(horizontal = 9.dp, vertical = 5.dp),
        ) {
            BasicText(
                text = badgeText,
                style = TextStyle(
                    color = if (isCurrent) accent else Color(0xFFF7F4EE),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.2.sp,
                ),
            )
        }

        if (inst.isExpanded) {
            if (showingMv && mvDanmakuOn && mvDanmakuItems.isNotEmpty()) {
                DanmakuOverlay(
                    items = mvDanmakuItems,
                    positionMs = { positionMs },
                    enabled = true,
                    modifier = Modifier.fillMaxSize().padding(top = 64.dp, bottom = 104.dp),
                )
            }

            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(22.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showingMv && onToggleMvDanmaku != null) {
                    Box(
                        modifier = Modifier
                            .height(44.dp)
                            .background(if (mvDanmakuOn) accent.copy(alpha = 0.78f) else Color.Black.copy(alpha = 0.50f))
                            .border(1.dp, Color.White.copy(alpha = 0.25f))
                            .clickable(onClick = onToggleMvDanmaku)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = if (mvDanmakuOn) "弹" else "弹关",
                            style = TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold),
                        )
                    }
                }
                FavoriteButton(song)
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(Color.Black.copy(alpha = 0.50f))
                        .border(1.dp, Color.White.copy(alpha = 0.22f))
                        .clickable(onClick = onCollapse),
                    contentAlignment = Alignment.Center,
                ) {
                    KugouIcon(LatticeCloseIcon, size = 18.dp, tint = Color.White)
                }
            }

            AnimatedVisibility(
                visible = showingMv && isMvTakeover && !isHostPlaying,
                enter = fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.85f),
                exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = 0.85f),
                modifier = Modifier.align(Alignment.Center),
            ) {
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.56f))
                        .border(1.5.dp, Color.White.copy(alpha = 0.32f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    KugouIcon(
                        vector = GameIcons.Play,
                        size = 34.dp,
                        tint = Color.White,
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 28.dp, vertical = 26.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.padding(top = 42.dp)) {
                    BasicText(
                        text = song.title,
                        style = TextStyle(
                            color = Color.White,
                            fontSize = 40.sp,
                            fontWeight = FontWeight.ExtraBold,
                            lineHeight = 44.sp,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BasicText(
                        text = listOfNotNull(song.singer, song.albumName?.takeIf { it.isNotBlank() }).joinToString(" · "),
                        style = TextStyle(
                            color = Color.White.copy(alpha = 0.80f),
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                if (showingMv && hideLyricsOnMv) {
                    Spacer(Modifier.weight(1f))
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        if (lyrics.isNotEmpty()) {
                            val activeIdx = remember(lyrics, positionMs) {
                                var idx = 0
                                for (i in lyrics.indices) {
                                    if (lyrics[i].timeMs <= positionMs) idx = i else break
                                }
                                idx
                            }
                            AnimatedContent(
                                targetState = activeIdx,
                                transitionSpec = {
                                    val dir = if (targetState >= initialState) 1 else -1
                                    (slideInVertically(tween(280)) { dir * it / 6 } + fadeIn(tween(220))) togetherWith
                                        (slideOutVertically(tween(220)) { -dir * it / 6 } + fadeOut(tween(160)))
                                },
                                label = "latticeLyricScroll",
                            ) { targetIdx ->
                                val windowStart = (targetIdx - 2).coerceAtLeast(0)
                                val windowEnd = (targetIdx + 2).coerceAtMost(lyrics.lastIndex)
                                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                    for (i in windowStart..windowEnd) {
                                        val dist = abs(i - targetIdx)
                                        val isCurLine = dist == 0
                                        val lineObj = lyrics[i]
                                        if (isCurLine && lineObj.words.isNotEmpty()) {
                                            Column {
                                                KaraokeSweepText(
                                                    text = lineObj.text,
                                                    words = lineObj.words,
                                                    positionMs = positionMs,
                                                    style = TextStyle(
                                                        color = Color.White,
                                                        fontSize = 42.sp,
                                                        lineHeight = 52.sp,
                                                        fontWeight = FontWeight.ExtraBold,
                                                    ),
                                                    maxLines = 2,
                                                )
                                                if (!lineObj.translation.isNullOrBlank()) {
                                                    BasicText(
                                                        text = lineObj.translation,
                                                        style = TextStyle(
                                                            color = Color.White.copy(alpha = 0.72f),
                                                            fontSize = 20.sp,
                                                            lineHeight = 26.sp,
                                                            fontWeight = FontWeight.Medium,
                                                        ),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.padding(top = 4.dp),
                                                    )
                                                }
                                            }
                                        } else {
                                            Column {
                                                BasicText(
                                                    text = lineObj.text,
                                                    style = TextStyle(
                                                        color = when {
                                                            isCurLine -> Color.White
                                                            dist == 1 -> Color.White.copy(alpha = 0.58f)
                                                            else -> Color.White.copy(alpha = 0.30f)
                                                        },
                                                        fontSize = if (isCurLine) 42.sp else 26.sp,
                                                        lineHeight = if (isCurLine) 50.sp else 32.sp,
                                                        fontWeight = if (isCurLine) FontWeight.ExtraBold else FontWeight.SemiBold,
                                                    ),
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (isCurLine && !lineObj.translation.isNullOrBlank()) {
                                                    BasicText(
                                                        text = lineObj.translation,
                                                        style = TextStyle(
                                                            color = Color.White.copy(alpha = 0.72f),
                                                            fontSize = 20.sp,
                                                            lineHeight = 26.sp,
                                                            fontWeight = FontWeight.Medium,
                                                        ),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.padding(top = 4.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (isCurrent) {
                            BasicText(
                                text = "暂无同步歌词",
                                style = TextStyle(color = Color.White.copy(alpha = 0.42f), fontSize = 24.sp),
                            )
                        }
                    }
                }

                if (!shouldHideControls) {
                    val durationMs = (if (durationOverrideMs > 0L) durationOverrideMs else song.durationSec.toLong() * 1000L).coerceAtLeast(1L)
                    var dragFraction by remember(song.hash) { mutableStateOf<Float?>(null) }
                    val fraction = dragFraction ?: if (isCurrent) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
                    val displayPosMs = dragFraction?.let { (it * durationMs).toLong() } ?: positionMs
                    val latestOnSeek by rememberUpdatedState(onSeek)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color.Black.copy(alpha = 0.56f))
                            .border(1.dp, Color.White.copy(alpha = 0.16f))
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Box(Modifier.size(40.dp).clickable(onClick = onPrev), contentAlignment = Alignment.Center) {
                            KugouIcon(GameIcons.Prev, size = 20.dp, tint = Color.White)
                        }
                        Box(Modifier.size(44.dp).clickable(onClick = onTogglePlay), contentAlignment = Alignment.Center) {
                            KugouIcon(
                                vector = if (isCurrent && isHostPlaying) GameIcons.Pause else GameIcons.Play,
                                size = 24.dp,
                                tint = accent,
                            )
                        }
                        Box(Modifier.size(40.dp).clickable(onClick = onNext), contentAlignment = Alignment.Center) {
                            KugouIcon(GameIcons.Next, size = 20.dp, tint = Color.White)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(24.dp)
                                .pointerInput(isCurrent, durationMs) {
                                    if (!isCurrent) return@pointerInput
                                    detectTapGestures { offset ->
                                        val frac = (offset.x / size.width.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                                        val targetMs = (frac * durationMs).toLong().coerceAtLeast(0L)
                                        val customSeek = latestOnSeek
                                        if (customSeek != null) customSeek(targetMs)
                                        else runCatching { com.xuncorp.spw.workshop.api.WorkshopApi.playback.seekTo(targetMs) }
                                    }
                                }
                                .pointerInput(isCurrent, durationMs) {
                                    if (!isCurrent) return@pointerInput
                                    detectHorizontalDragGestures(
                                        onDragStart = { offset ->
                                            dragFraction = (offset.x / size.width.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                                        },
                                        onHorizontalDrag = { change, _ ->
                                            change.consume()
                                            dragFraction = (change.position.x / size.width.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                                        },
                                        onDragEnd = {
                                            val finalFrac = dragFraction
                                            dragFraction = null
                                            if (finalFrac != null) {
                                                val targetMs = (finalFrac * durationMs).toLong().coerceAtLeast(0L)
                                                val customSeek = latestOnSeek
                                                if (customSeek != null) customSeek(targetMs)
                                                else runCatching { com.xuncorp.spw.workshop.api.WorkshopApi.playback.seekTo(targetMs) }
                                            }
                                        },
                                        onDragCancel = { dragFraction = null },
                                    )
                                },
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(if (dragFraction != null) 6.dp else 4.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color.White.copy(alpha = 0.22f)),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(fraction)
                                        .height(if (dragFraction != null) 6.dp else 4.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(accent),
                                )
                            }
                            if (isCurrent) {
                                BoxWithConstraints(Modifier.fillMaxWidth()) {
                                    val thumbSize = if (dragFraction != null) 14.dp else 10.dp
                                    val offsetX = (maxWidth * fraction) - (thumbSize / 2)
                                    Box(
                                        modifier = Modifier
                                            .padding(start = offsetX.coerceAtLeast(0.dp))
                                            .size(thumbSize)
                                            .clip(CircleShape)
                                            .background(Color.White),
                                    )
                                }
                            }
                        }
                        BasicText(
                            text = if (isCurrent) "${formatLatticeMs(displayPosMs)} / ${song.durationText}" else song.durationText,
                            style = TextStyle(color = Color.White.copy(alpha = 0.88f), fontSize = 14.sp, fontWeight = FontWeight.Bold),
                        )
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BasicText(
                    text = song.title,
                    style = TextStyle(
                        color = Color(0xFFF7F4EE),
                        fontSize = if (inst.worldW >= 380f) 32.sp else 24.sp,
                        fontWeight = FontWeight.ExtraBold,
                        lineHeight = if (inst.worldW >= 380f) 34.sp else 26.sp,
                    ),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = song.singer,
                    style = TextStyle(
                        color = Color(0xFFF7F4EE).copy(alpha = 0.78f),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
