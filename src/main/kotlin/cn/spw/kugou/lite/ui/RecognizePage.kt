@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package cn.spw.kugou.lite.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.RecognizeApi
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.SystemLoopbackCapture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.roundToInt

/** 可取消的识曲会话（避免离开页面后后台线程继续采集/发请求）。 */
private class RecognizeSession {
    val cancelled = AtomicBoolean(false)
    fun cancel() {
        cancelled.set(true)
    }
}

private const val MAX_RECOGNIZE_ROUNDS = 4
private const val SEGMENT_DURATION_MS = 5_000L
private const val LONG_PRESS_EXPAND_MS = 180L
private const val LONG_PRESS_SCRUB_COOLDOWN_MS = 200L
private const val WHEEL_COOLDOWN_MS = 120L

/**
 * 听歌识曲页 —— 融合 Salt Player 克制美学与流畅层叠卡片交互。
 *
 * - **待机 / 聆听态**：居中圆形按钮 + 3 层声波扩散环 + 7 根实时律动音频条；
 * - **结果态**：
 *   - 视觉居中（适配宿主标题栏与底部迷你播放条高度）；
 *   - 纯 GPU `graphicsLayer` 变换（`translationX` / `translationY` / `rotationZ` / `scale`），
 *     零每帧布局重排，消除卡顿；
 *   - **滚轮切换**：上下/左右滚轮直接前后切卡；
 *   - **长按扇形展开**：按住 180ms 自动展开全部卡片，按住横向拖拽浏览并切换选中，松手自动收起；
 *   - **左右拖拽切换** + 点击后方卡片选中 + 原生 `SaltPopupMenu` 右键菜单。
 */
@Composable
fun RecognizePage(
    onPick: (Song, List<Song>, Int) -> Unit = { _, queue, index -> playSongsFromQueue(queue, index) },
) {
    val c = KugouTheme.colors
    var running by remember { mutableStateOf(false) }
    var round by remember { mutableIntStateOf(0) }
    var level by remember { mutableFloatStateOf(0f) }
    var statusText by remember { mutableStateOf("点击按钮识别本机正在播放的音乐") }
    var results by remember { mutableStateOf<List<Song>>(emptyList()) }
    var errorText by remember { mutableStateOf<String?>(null) }

    // 卡片交互状态：virtualIndex 为连续递增/递减的整数游标，
    // 驱动单个连续浮点弹簧实现丝滑的滚轮/拖拽/长按扇形切换动画！
    var virtualIndex by remember { mutableIntStateOf(0) }
    val activeIndex = if (results.isEmpty()) 0 else ((virtualIndex % results.size) + results.size) % results.size
    var expanded by remember { mutableStateOf(false) }
    var listView by remember { mutableStateOf(false) }
    var swipeDx by remember { mutableFloatStateOf(0f) }
    var browseOffsetX by remember { mutableFloatStateOf(0f) }
    var lastWheelAt by remember { mutableLongStateOf(0L) }

    // 驱动扩散环与律动音频条的轻量计时器（仅在 running 时运行）
    var animElapsedMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(running) {
        if (!running) {
            animElapsedMs = 0L
            return@LaunchedEffect
        }
        val start = System.currentTimeMillis()
        while (running) {
            animElapsedMs = System.currentTimeMillis() - start
            delay(33L)
        }
    }

    val sessionHolder = remember { mutableStateOf<RecognizeSession?>(null) }

    fun stopRecognition() {
        sessionHolder.value?.cancel()
        sessionHolder.value = null
        running = false
        level = 0f
    }

    DisposableEffect(Unit) {
        onDispose { stopRecognition() }
    }

    fun startRecognition() {
        stopRecognition()
        val session = RecognizeSession()
        sessionHolder.value = session
        running = true
        round = 0
        results = emptyList()
        virtualIndex = 0
        expanded = false
        swipeDx = 0f
        browseOffsetX = 0f
        errorText = null
        statusText = "正在捕获本机播放音频…"

        Thread({
            try {
                for (r in 1..MAX_RECOGNIZE_ROUNDS) {
                    if (session.cancelled.get()) break
                    round = r
                    statusText = "第 $r/$MAX_RECOGNIZE_ROUNDS 轮 · 正在聆听本机音频…"

                    val seg = SystemLoopbackCapture.recordSegment(
                        durationMs = SEGMENT_DURATION_MS,
                        shouldCancel = { session.cancelled.get() },
                        onLevel = { lvl -> if (!session.cancelled.get()) level = lvl },
                    )

                    if (session.cancelled.get()) break
                    if (seg.error != null) {
                        errorText = seg.error
                        statusText = "采集失败"
                        break
                    }
                    if (seg.pcm16LeMono.isEmpty()) {
                        statusText = "未检测到本机播放声音，重试中…"
                        continue
                    }

                    statusText = "第 $r/$MAX_RECOGNIZE_ROUNDS 轮 · 正在匹配曲库…"
                    val processed = RecognizeApi.processPcm(
                        input = seg.pcm16LeMono,
                        fromHz = seg.sampleRate,
                        toHz = RecognizeApi.TARGET_SAMPLE_RATE,
                    )
                    if (processed.maxAmplitude < RecognizeApi.SILENCE_AMPLITUDE_THRESHOLD) {
                        statusText = "第 $r/$MAX_RECOGNIZE_ROUNDS 轮 · 当前声音过小"
                        continue
                    }

                    val match = RecognizeApi.matchAudio(processed.pcm)
                    if (session.cancelled.get()) break
                    if (match.errorMessage != null) {
                        errorText = match.errorMessage
                        statusText = "识别出错"
                        break
                    }
                    if (match.songs.isNotEmpty()) {
                        statusText = "找到 ${match.songs.size} 首候选，正在加载信息…"
                        val enriched = RecognizeApi.enrichSongs(match.songs)
                        if (session.cancelled.get()) break
                        results = enriched
                        virtualIndex = 0
                        statusText = "已识别到 ${enriched.size} 首候选歌曲"
                        break
                    } else if (r == MAX_RECOGNIZE_ROUNDS) {
                        statusText = "未能识别出歌曲，请稍后重试"
                    }
                }
            } catch (e: Throwable) {
                Diag.warn("recognize", "听歌识曲线程异常：${e.message}")
                errorText = e.message?.takeIf { it.isNotBlank() } ?: "识别过程中出现异常，请重试"
                statusText = "识别中断"
            } finally {
                if (sessionHolder.value === session) {
                    running = false
                    level = 0f
                }
            }
        }, "kugou-recognize").apply { isDaemon = true }.start()
    }

    // 视觉居中：在宿主二级页滚动容器内留出均衡上下空间（避开底部迷你播放条）
    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (results.isEmpty()) {
            Spacer(Modifier.height(96.dp))
            ListenStage(
                running = running,
                round = round,
                level = level,
                elapsedMs = animElapsedMs,
                statusText = statusText,
                errorText = errorText,
                onToggle = { if (running) stopRecognition() else startRecognition() },
            )
        } else if (listView) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text3(text = "已识别到 ${results.size} 首候选歌曲", color = c.muted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SaltButton(text = "卡片视图", onClick = { listView = false }, icon = GameIcons.Recognize)
                    SaltButton(text = "重新识别", onClick = { startRecognition() }, primary = true, icon = GameIcons.Refresh)
                }
            }
            SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Column(Modifier.fillMaxWidth()) {
                    results.forEachIndexed { idx, song ->
                        val dur = if (song.durationSec > 0) song.durationText else "--:--"
                        DataTableRow(
                            index = (idx + 1).toString(),
                            coverUrl = song.imageUrl,
                            title = song.title,
                            subtitle = song.singer.ifBlank { "未知歌手" },
                            album = song.albumName,
                            duration = dur,
                            favorite = song,
                            onRowClick = { onPick(song, results, idx) },
                        )
                    }
                }
            }
        } else {
            Spacer(Modifier.height(72.dp))
            RecognizeCardDeck(
                songs = results,
                virtualIndex = virtualIndex,
                activeIndex = activeIndex,
                expanded = expanded,
                swipeDx = swipeDx,
                browseOffsetX = browseOffsetX,
                onVirtualIndexChange = { virtualIndex = it },
                onExpandedChange = { expanded = it },
                onBrowseOffsetChange = { browseOffsetX = it },
                onSwipeDelta = { dx -> swipeDx = dx },
                onSwipeEnd = { finalDx ->
                    if (results.size > 1) {
                        when {
                            finalDx < -RecognizeDeckMath.SWIPE_THRESHOLD_PX -> virtualIndex++
                            finalDx > RecognizeDeckMath.SWIPE_THRESHOLD_PX -> virtualIndex--
                        }
                    }
                    swipeDx = 0f
                },
                onWheelStep = { dir ->
                    val now = System.currentTimeMillis()
                    if (now - lastWheelAt >= WHEEL_COOLDOWN_MS && results.size > 1) {
                        lastWheelAt = now
                        virtualIndex += dir
                    }
                },
                onPlay = { idx -> onPick(results[idx], results, idx) },
            )

            // 动态胶囊圆点指示器（放大点击热区至 24dp 高，视觉圆点仍保持 6dp 纤细）
            Row(
                modifier = Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(results.size) { i ->
                    val selected = i == activeIndex
                    val dotWidth by animateDpAsState(
                        targetValue = if (selected) 22.dp else 7.dp,
                        animationSpec = spring(dampingRatio = 0.8f, stiffness = 320f),
                        label = "deckDotW",
                    )
                    var hovered by remember { mutableStateOf(false) }
                    Box(
                        modifier = Modifier
                            .height(24.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .onPointerEvent(PointerEventType.Enter) { hovered = true }
                            .onPointerEvent(PointerEventType.Exit) { hovered = false }
                            .clickable {
                                val diff = i - activeIndex
                                val shortest = when {
                                    diff > results.size / 2 -> diff - results.size
                                    diff < -results.size / 2 -> diff + results.size
                                    else -> diff
                                }
                                if (shortest != 0) virtualIndex += shortest
                            }
                            .padding(horizontal = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .height(6.dp)
                                .width(dotWidth)
                                .clip(RoundedCornerShape(3.dp))
                                .background(
                                    when {
                                        selected -> c.text.copy(alpha = 0.95f)
                                        hovered -> c.text.copy(alpha = 0.65f)
                                        else -> c.faint.copy(alpha = 0.45f)
                                    },
                                ),
                        )
                    }
                }
            }

            // 简洁操作提示
            Text3(
                text = "滚轮 / 左右拖拽切换 · 长按展开浏览 · 双击播放",
                color = c.muted,
                modifier = Modifier.padding(top = 8.dp),
            )

            // 操作按钮栏（去掉「展开全部」按钮，改由长按触发）
            Row(
                modifier = Modifier.padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SaltButton(
                    text = "列表视图",
                    onClick = { listView = true },
                    icon = GameIcons.List,
                )
                SaltButton(
                    text = "重新识别",
                    onClick = { startRecognition() },
                    primary = true,
                    icon = GameIcons.Refresh,
                )
            }
        }
    }
}

/** 居中圆形「听歌识曲」舞台：声波扩散环 + 7 根实时律动音频条。 */
@Composable
private fun ListenStage(
    running: Boolean,
    round: Int,
    level: Float,
    elapsedMs: Long,
    statusText: String,
    errorText: String?,
    onToggle: () -> Unit,
) {
    val c = KugouTheme.colors
    val btnScale by animateFloatAsState(
        targetValue = if (running) 1.04f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "listenBtnScale",
    )

    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier.size(220.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (running) {
                for (ring in 0..2) {
                    val rs = RecognizeDeckMath.pulseRingState(elapsedMs, ring)
                    Box(
                        modifier = Modifier
                            .size(134.dp)
                            .graphicsLayer {
                                scaleX = rs.scale
                                scaleY = rs.scale
                                alpha = rs.alpha
                            }
                            .border(2.dp, c.accent.copy(alpha = 0.7f), CircleShape),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(134.dp)
                    .graphicsLayer {
                        scaleX = btnScale
                        scaleY = btnScale
                    }
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(
                            if (running) listOf(c.accent, c.accent.copy(alpha = 0.75f))
                            else listOf(c.cardBackground, c.selectedBackground),
                        ),
                    )
                    .border(
                        width = if (running) 2.dp else 1.5.dp,
                        color = if (running) Color.White.copy(alpha = 0.55f) else c.accent.copy(alpha = 0.65f),
                        shape = CircleShape,
                    )
                    .clickable { onToggle() },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    KugouIcon(
                        vector = GameIcons.Recognize,
                        size = 34.dp,
                        tint = if (running) Color.White else c.accent,
                    )
                    BasicText(
                        text = if (running) "停止识别" else "听歌识曲",
                        style = TextStyle(
                            color = if (running) Color.White else c.text,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.height(24.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (i in 0..6) {
                val frac = if (running) RecognizeDeckMath.soundBarFraction(level, i, elapsedMs) else 0.22f
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height((22f * frac).dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(if (running) c.accent else c.faint.copy(alpha = 0.35f)),
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        Text3(text = if (running && round > 0) statusText else statusText, color = c.text)
        Text3(
            text = "捕获本机系统音频环回（WASAPI Loopback）· 自动补全封面与歌词",
            color = c.muted,
            modifier = Modifier.padding(top = 6.dp),
        )
        errorText?.let { err ->
            Text3(text = err, color = c.danger, modifier = Modifier.padding(top = 10.dp))
        }
    }
}

/**
 * 层叠卡片舞台：
 * - 单一 `expandAnim` 驱动整叠扇形展开/收起（消除双重弹簧导致的拖影与卡顿）；
 * - 鼠标滚轮切换；
 * - 180ms 长按扇形展开，按住拖拽浏览切卡，松手自动收起；
 * - 普通左右拖拽切换顶层卡片。
 */
@Composable
private fun RecognizeCardDeck(
    songs: List<Song>,
    virtualIndex: Int,
    activeIndex: Int,
    expanded: Boolean,
    swipeDx: Float,
    browseOffsetX: Float,
    onVirtualIndexChange: (Int) -> Unit,
    onExpandedChange: (Boolean) -> Unit,
    onBrowseOffsetChange: (Float) -> Unit,
    onSwipeDelta: (Float) -> Unit,
    onSwipeEnd: (Float) -> Unit,
    onWheelStep: (Int) -> Unit,
    onPlay: (Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val currentVirtual by rememberUpdatedState(virtualIndex)

    // 长按进度环状态（仅在按下后 180ms 内显示）
    var pressPos by remember { mutableStateOf<Offset?>(null) }
    val pressProgress = remember { Animatable(0f) }

    // 柔和动态环境光（从已缓存的 64×86 封面主色取色，零额外开销）
    val activeSong = songs.getOrNull(activeIndex)
    val rawAmbient = activeSong?.imageUrl?.let { RecognizeCardBgCache.get(it)?.dominantColor } ?: KugouTheme.colors.accent
    val ambientColor by animateColorAsState(
        targetValue = rawAmbient,
        animationSpec = tween(durationMillis = 650),
        label = "deckAmbient",
    )

    // 业界最佳实践：仅 3 个全局连续浮点弹簧，在 GPU 合成层驱动整叠卡片，
    // 兼顾优雅物理观感与 60/120fps 性能。
    val activePosState = animateFloatAsState(
        targetValue = virtualIndex.toFloat(),
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 240f),
        label = "deckActivePos",
    )
    val expandState = animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.80f, stiffness = 230f),
        label = "deckExpand",
    )
    val browseState = animateFloatAsState(
        targetValue = browseOffsetX,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 320f),
        label = "deckBrowse",
    )

    val poses = RecognizeDeckMath.computeContinuousPoses(
        total = songs.size,
        activePos = activePosState.value,
        expand = expandState.value,
        swipeX = swipeDx,
        swipeRotation = swipeDx * 0.05f,
        browseOffsetX = browseState.value,
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(440.dp)
            // 鼠标滚轮直接前后切卡（带动连续游标弹簧平滑滑出+补位）
            .onPointerEvent(PointerEventType.Scroll) { event ->
                val delta = event.changes.firstOrNull()?.scrollDelta ?: return@onPointerEvent
                val step = when {
                    delta.y > 0.1f || delta.x > 0.1f -> 1
                    delta.y < -0.1f || delta.x < -0.1f -> -1
                    else -> 0
                }
                if (step != 0) onWheelStep(step)
            }
            // 修复关键 Bug：pointerInput 绝不能以 activeIndex 为 key！
            .pointerInput(songs.size) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startX = down.position.x
                    val startY = down.position.y
                    var moved = false
                    var longExpanded = false
                    pressPos = down.position

                    val longPressJob: Job = scope.launch {
                        pressProgress.snapTo(0f)
                        pressProgress.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(durationMillis = LONG_PRESS_EXPAND_MS.toInt()),
                        )
                        if (!moved) {
                            longExpanded = true
                            pressPos = null
                            onExpandedChange(true)
                        }
                    }

                    var lastDx = 0f
                    var lastScrubAt = 0L
                    var lastAnchorX = startX
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break

                            val dx = change.position.x - startX
                            val dy = change.position.y - startY
                            lastDx = dx

                            if (!moved && hypot(dx, dy) > 8f) {
                                moved = true
                                if (!longExpanded) {
                                    longPressJob.cancel()
                                    pressPos = null
                                }
                            }

                            if (longExpanded) {
                                // 展开态长按拖拽：纯节流（不暂存积压位移），每 0.2s 最多切换一张。
                                val deltaFromAnchor = change.position.x - lastAnchorX
                                if (kotlin.math.abs(deltaFromAnchor) >= 72f) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastScrubAt >= LONG_PRESS_SCRUB_COOLDOWN_MS) {
                                        lastScrubAt = now
                                        val dir = if (deltaFromAnchor < 0f) 1 else -1
                                        onVirtualIndexChange(currentVirtual + dir)
                                    }
                                    lastAnchorX = change.position.x
                                }
                            } else if (moved) {
                                onSwipeDelta(dx * 0.85f)
                            }
                        }
                    } finally {
                        longPressJob.cancel()
                        pressPos = null
                        if (longExpanded) {
                            onBrowseOffsetChange(0f)
                            onExpandedChange(false)
                        } else if (moved) {
                            onSwipeEnd(lastDx)
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // 极淡动态环境光（GPU 径向渐变，随选中卡封面主色柔和过渡）
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        0f to ambientColor.copy(alpha = 0.22f),
                        0.55f to ambientColor.copy(alpha = 0.07f),
                        1f to Color.Transparent,
                    ),
                ),
        )

        songs.forEachIndexed { idx, song ->
            RecognizeDeckCard(
                song = song,
                pose = poses[idx],
                onSelect = {
                    val diff = idx - activeIndex
                    val shortest = when {
                        diff > songs.size / 2 -> diff - songs.size
                        diff < -songs.size / 2 -> diff + songs.size
                        else -> diff
                    }
                    onVirtualIndexChange(virtualIndex + shortest)
                },
                onPlay = { onPlay(idx) },
            )
        }

        // 长按 180ms 进度环反馈（绘制在光标位置）
        pressPos?.let { p ->
            val progress = pressProgress.value
            Canvas(modifier = Modifier.fillMaxSize().zIndex(200f)) {
                val r = 24.dp.toPx()
                val topLeft = Offset(p.x - r, p.y - r)
                drawCircle(
                    color = Color.White.copy(alpha = 0.20f),
                    radius = r,
                    center = p,
                    style = Stroke(width = 3.dp.toPx()),
                )
                drawArc(
                    color = Color(0xFF8AE2FF),
                    startAngle = -90f,
                    sweepAngle = 360f * progress,
                    useCenter = false,
                    topLeft = topLeft,
                    size = Size(r * 2, r * 2),
                    style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round),
                )
            }
        }
    }
}

/**
 * 单张层叠卡片：
 * - 所有位移/旋转/缩放均在 `graphicsLayer` 内执行（GPU 合成，零布局重排，丝滑 60/120fps）；
 * - 离屏模糊封面背景（缓存命中零计算）。
 */
@Composable
private fun RecognizeDeckCard(
    song: Song,
    pose: DeckCardPose,
    onSelect: () -> Unit,
    onPlay: () -> Unit,
) {
    val c = KugouTheme.colors
    var menuOpen by remember { mutableStateOf(false) }
    val cardImages = rememberRecognizeCardImages(song.imageUrl)

    // 仅为最前选中卡加载简洁歌词预览（后台 IO 线程）
    var lyricLines by remember(song.hash) { mutableStateOf<List<String>>(emptyList()) }
    var lyricCursor by remember(song.hash) { mutableIntStateOf(0) }
    LaunchedEffect(song.hash, pose.isActive) {
        if (!pose.isActive || song.hash.isBlank() || lyricLines.isNotEmpty()) return@LaunchedEffect
        val lines = withContext(Dispatchers.IO) {
            val raw = runCatching { KugouApi.lyricByHash(song.hash, song.title, song.singer) }.getOrNull()
                ?: return@withContext emptyList()
            raw.lineSequence()
                .map { line -> line.replace(Regex("""\[[^\]]*]"""), "").replace(Regex("""<[^>]*>"""), "").trim() }
                .filter { it.isNotEmpty() && !it.startsWith("{") }
                .take(40)
                .toList()
        }
        if (lines.isNotEmpty()) lyricLines = lines
    }
    LaunchedEffect(lyricLines, pose.isActive) {
        if (!pose.isActive || lyricLines.size <= 1) return@LaunchedEffect
        while (true) {
            delay(3_200L)
            lyricCursor = (lyricCursor + 1) % lyricLines.size
        }
    }

    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier = Modifier
            .zIndex(pose.zIndex)
            .graphicsLayer {
                translationX = pose.offsetX * density
                translationY = pose.offsetY * density
                rotationZ = pose.rotationDeg
                scaleX = pose.scale
                scaleY = pose.scale
            }
            .width(320.dp)
            .height(412.dp)
            .clip(shape)
            .background(if (c.isDark) Color(0xFF1E2028) else Color(0xFF2B2E38))
            .border(
                width = if (pose.isActive) 2.dp else 1.dp,
                color = if (pose.isActive) Color.White.copy(alpha = 0.88f) else Color.White.copy(alpha = 0.16f),
                shape = shape,
            )
            .combinedClickable(
                onClick = { if (!pose.isActive) onSelect() },
                onDoubleClick = { if (pose.isActive) onPlay() },
            )
            .onPointerEvent(PointerEventType.Press) { event ->
                if (event.button == PointerButton.Secondary) menuOpen = true
            },
    ) {
        if (cardImages != null) {
            Image(
                bitmap = cardImages.blurred,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().alpha(pose.brightness),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.42f),
                        0.45f to Color.Black.copy(alpha = 0.18f),
                        1f to Color.Black.copy(alpha = 0.72f),
                    ),
                ),
        )

        Column(
            modifier = Modifier.fillMaxSize().padding(18.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // 顶部毛玻璃面板：左封面 | 右歌名/歌手/专辑
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White.copy(alpha = 0.14f))
                    .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(16.dp))
                    .padding(11.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(62.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(Color.White.copy(alpha = 0.12f)),
                ) {
                    if (cardImages != null) {
                        Image(
                            bitmap = cardImages.sharp,
                            contentDescription = "${song.title} - ${song.singer}",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(
                        text = song.title,
                        style = TextStyle(color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.Bold, lineHeight = 19.sp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BasicText(
                        text = song.singer.ifBlank { "未知歌手" },
                        style = TextStyle(color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = listOfNotNull(
                        song.albumName?.takeIf { it.isNotBlank() },
                        song.durationSec.takeIf { it > 0 }?.let { song.durationText },
                    ).joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        BasicText(
                            text = meta,
                            style = TextStyle(color = Color.White.copy(alpha = 0.68f), fontSize = 11.5.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // 非选中卡片淡隐歌词与底部操作按钮，防止展开态后方卡片内容穿帮
            val contentAlpha by animateFloatAsState(
                targetValue = if (pose.isActive) 1f else 0f,
                animationSpec = tween(durationMillis = 180),
                label = "cardContentAlpha",
            )

            // 中间三行歌词预览区
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp)
                    .graphicsLayer { alpha = contentAlpha },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (lyricLines.isNotEmpty()) {
                    val prev = lyricLines[(lyricCursor - 1 + lyricLines.size) % lyricLines.size]
                    val curr = lyricLines[lyricCursor % lyricLines.size]
                    val next = lyricLines[(lyricCursor + 1) % lyricLines.size]
                    BasicText(
                        text = prev,
                        style = TextStyle(color = Color.White.copy(alpha = 0.42f), fontSize = 13.sp, textAlign = TextAlign.Center),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().graphicsLayer { scaleX = 0.92f; scaleY = 0.92f },
                    )
                    BasicText(
                        text = curr,
                        style = TextStyle(color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    BasicText(
                        text = next,
                        style = TextStyle(color = Color.White.copy(alpha = 0.42f), fontSize = 13.sp, textAlign = TextAlign.Center),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().graphicsLayer { scaleX = 0.92f; scaleY = 0.92f },
                    )
                } else {
                    BasicText(
                        text = if (pose.isActive) "双击卡片或点播放键 · 滚轮或长按浏览" else "点击切换到此候选",
                        style = TextStyle(color = Color.White.copy(alpha = 0.65f), fontSize = 13.sp, textAlign = TextAlign.Center),
                    )
                }
            }

            // 右下角操作按钮：收藏 + 播放
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = contentAlpha },
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.28f))
                        .border(1.dp, Color.White.copy(alpha = 0.38f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    FavoriteButton(song)
                }
                Spacer(Modifier.width(10.dp))
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                        .clickable { onPlay() },
                    contentAlignment = Alignment.Center,
                ) {
                    KugouIcon(
                        vector = GameIcons.Play,
                        size = 18.dp,
                        tint = Color(0xFF111318),
                    )
                }
            }
        }

        // 原生 SaltUI 右键菜单
        SaltPopupMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            SaltPopupMenuItem(
                text = "立即播放",
                icon = GameIcons.Play,
                onClick = {
                    menuOpen = false
                    onPlay()
                },
            )
            val artistId = song.artists.firstOrNull { it.id.isNotBlank() }?.id
                ?: song.artistIds.firstOrNull { it.isNotBlank() }.orEmpty()
            if (artistId.isNotBlank()) {
                SaltPopupMenuItem(
                    text = "前往歌手",
                    sub = song.singer,
                    icon = GameIcons.User,
                    onClick = {
                        menuOpen = false
                        PageNav.openArtist(artistId, song.singer)
                    },
                )
            }
            if (song.albumId.isNotBlank()) {
                SaltPopupMenuItem(
                    text = "前往专辑",
                    sub = song.albumName,
                    icon = GameIcons.Song,
                    onClick = {
                        menuOpen = false
                        PageNav.openAlbum(song.albumId, song.albumName.orEmpty())
                    },
                )
            }
        }
    }
}
