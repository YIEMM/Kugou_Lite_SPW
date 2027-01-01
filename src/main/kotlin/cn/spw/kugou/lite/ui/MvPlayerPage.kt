package cn.spw.kugou.lite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.AmllExternalPlayback
import cn.spw.kugou.lite.host.PlaybackBridge
import cn.spw.kugou.lite.mv.MvPlayerEngine
import cn.spw.kugou.lite.mv.MvPlayerState
import cn.spw.kugou.lite.sidecar.MvApi
import cn.spw.kugou.lite.sidecar.MvInfo
import cn.spw.kugou.lite.sidecar.MvLoad
import cn.spw.kugou.lite.sidecar.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 待用户确认播放的用户制作（UGC）MV。 */
internal data class PendingUgcMv(
    val song: Song,
    val info: MvInfo,
    val displayTitle: String,
    val author: String?,
)

/**
 * 全局 MV 打开协调器：
 * - 官方 MV（`isOfficial == true`）：直接进入播放页；
 * - 用户制作 MV（`isOfficial == false`）：先弹确认弹窗，展示「用户制作的 XXX」，用户点「观看」才进入；
 * - 无 MV（`null`）：静默忽略，不跳转。
 */
internal object MvPromptState {
    var pending by mutableStateOf<PendingUgcMv?>(null)
        private set

    fun request(song: Song, knownInfo: MvInfo? = null) {
        val cached = knownInfo ?: MvApi.cachedInfo(song)
        if (cached != null) {
            handleResolved(song, cached)
            return
        }
        Thread({
            val info = MvApi.info(song)
            if (info == null) {
                Diag.info("[mv] 「${song.title}」没有可播放的 MV，静默忽略")
                return@Thread
            }
            handleResolved(song, info)
        }, "mv-request-${song.hash.take(8)}").apply { isDaemon = true }.start()
    }

    private fun handleResolved(song: Song, info: MvInfo) {
        if (info.isOfficial) {
            PageNav.openMv(song)
            return
        }
        val knownTitle = info.title?.takeIf { it.isNotBlank() }
        if (knownTitle != null) {
            pending = PendingUgcMv(
                song = song,
                info = info,
                displayTitle = knownTitle,
                author = info.author?.takeIf { it.isNotBlank() },
            )
            return
        }
        // 避免在 UI 线程同步拉取 UGC 详情标题导致卡顿
        Thread({
            val title = runCatching { MvApi.fetchDetail(info.videoId).title }
                .getOrNull()?.takeIf { it.isNotBlank() }
                ?: "${song.title} 相关视频"
            pending = PendingUgcMv(
                song = song,
                info = info,
                displayTitle = title,
                author = info.author?.takeIf { it.isNotBlank() },
            )
        }, "mv-ugc-detail-${song.hash.take(8)}").apply { isDaemon = true }.start()
    }

    fun confirm() {
        val target = pending ?: return
        pending = null
        PageNav.openMv(target.song)
    }

    fun dismiss() {
        pending = null
    }
}

/**
 * 全局 UGC MV 确认弹窗：挂在 [KugouLitePage] 根层，供所有页面共用。
 */
@Composable
internal fun MvConfirmDialogHost() {
    val req = MvPromptState.pending ?: return
    val c = KugouTheme.colors
    Dialog(
        onDismissRequest = { MvPromptState.dismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 320.dp, max = 440.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(c.cardBackground.copy(alpha = 0.96f))
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(18.dp))
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BasicText(
                text = "未找到官方 MV",
                style = TextStyle(color = c.text, fontSize = 17.sp, fontWeight = FontWeight.Bold),
            )
            val authorPart = if (!req.author.isNullOrBlank()) "（作者：${req.author}）" else ""
            BasicText(
                text = "仅找到用户上传的「${req.displayTitle}」$authorPart",
                style = TextStyle(color = c.muted, fontSize = 13.5.sp, lineHeight = 20.sp),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            ) {
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(17.dp))
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(17.dp))
                        .clickable { MvPromptState.dismiss() }
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "暂不观看",
                        style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    )
                }
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(17.dp))
                        .background(c.accent)
                        .clickable { MvPromptState.confirm() }
                        .padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "观看此视频",
                        style = TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        }
    }
}

/**
 * MV 播放页 —— 真·内嵌渲染（Windows Media Foundation 原生硬解 + 离屏帧直出 Compose 画布）。
 *
 * Apple TV+ / SaltUI 影院通透风格：
 * - 16:9 影院画布（点击画面直接切换播放/暂停，暂停时浮现毛玻璃播放胶囊）；
 * - 统一通透控制甲板（可拖拽进度条 + 音量滑轨 + 分段清晰度胶囊）；
 * - 底部关联曲目信息卡（封面 + 标题 + 可点击歌手 + 官方/UGC 徽章）。
 */
@Composable
internal fun MvPlayerPage(song: Song) {
    val c = KugouTheme.colors
    // 每次新进 MV 页一次性同步当前宿主音量；进入后完全独立，不再跟随宿主变化
    val initialVolume = remember(song.hash) {
        AmllExternalPlayback.hostVolumePercent().toDouble().coerceIn(0.0, 100.0)
    }
    val engine = remember(song.hash) {
        MvPlayerEngine().apply { setVolume(initialVolume) }
    }

    var state by remember(song.hash) { mutableStateOf<MvLoad?>(null) }
    var engineStatus by remember(song.hash) { mutableStateOf(MvPlayerEngine.Status.Idle) }
    var qualityIndex by remember(song.hash) { mutableStateOf(0) }
    var volume by remember(song.hash) { mutableStateOf(initialVolume) }
    var playerState by remember(song.hash) { mutableStateOf(MvPlayerState()) }
    var videoFrame by remember(song.hash) { mutableStateOf<ImageBitmap?>(null) }
    var wasPlayingBefore by remember(song.hash) { mutableStateOf(false) }

    // 进入：暂停宿主，记录进来前是否在播
    LaunchedEffect(song.hash) {
        wasPlayingBefore = PlaybackBridge.isHostPlaying() == true
        if (wasPlayingBefore) {
            PlaybackBridge.pauseForMv()
        } else {
            Diag.info("MvPlayer", "进入 MV 时主播放器未在播放，退出后不恢复")
        }
    }

    // 退出：关闭内嵌原生播放器与本地代理，再恢复宿主播放
    DisposableEffect(song.hash) {
        onDispose {
            runCatching { engine.shutdown() }
            if (wasPlayingBefore) {
                runCatching { PlaybackBridge.resumeAfterMv() }
            }
            Diag.info("MvPlayer", "已离开 MV 页（进来前在播=$wasPlayingBefore）")
        }
    }

    // 加载：查地址 → 启动内嵌原生播放器（切清晰度时保留进度自动续播）
    LaunchedEffect(song.hash, qualityIndex) {
        val resumeSec = if (engineStatus == MvPlayerEngine.Status.Ready) playerState.positionSeconds else 0.0
        state = null
        engineStatus = MvPlayerEngine.Status.Connecting
        val result = withContext(Dispatchers.IO) { MvApi.load(song, qualityIndex) }
        state = result
        if (result is MvLoad.Ready) {
            val title = result.detail.title?.takeIf { it.isNotBlank() }
                ?: result.info.title?.takeIf { it.isNotBlank() }
                ?: "${song.title} MV"
            val ok = withContext(Dispatchers.IO) {
                engine.open(result.urls.first(), title = title, resumeSeconds = resumeSec)
            }
            engineStatus = engine.status
            if (!ok) {
                Diag.warn("MvPlayer", "打开 MV 失败：${engine.lastError}")
            }
        } else {
            engineStatus = MvPlayerEngine.Status.Idle
        }
    }

    // 60Hz 固定节拍视频帧拉取 + 低频状态同步（避免 pollFrame 耗时与固定 sleep 叠加导致掉帧卡顿）
    LaunchedEffect(song.hash, engineStatus) {
        var tick = 0
        while (engineStatus == MvPlayerEngine.Status.Ready) {
            val startNs = System.nanoTime()
            val frame = withContext(Dispatchers.Default) { engine.pollFrame() }
            if (frame != null) {
                videoFrame = frame
            }
            if (tick % 15 == 0) {
                playerState = withContext(Dispatchers.Default) { engine.state() }
                if (engine.status == MvPlayerEngine.Status.Failed) {
                    engineStatus = MvPlayerEngine.Status.Failed
                    break
                }
            }
            tick++
            val budgetMs = if (playerState.paused) 80L else 16L
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val remainMs = (budgetMs - elapsedMs).coerceAtLeast(1L)
            delay(remainMs)
        }
    }

    val ready = state as? MvLoad.Ready
    val mvInfo = ready?.info
    val title = ready?.detail?.title?.takeIf { it.isNotBlank() }
        ?: mvInfo?.title?.takeIf { it.isNotBlank() }
        ?: "${song.title} MV"
    val primaryArtist = song.artists.firstOrNull { it.clickable }
    val coverBmp = rememberCover(song.coverUrl(160), label = song.title)
    var danmakuOn by remember { mutableStateOf(cn.spw.kugou.lite.sidecar.Settings.danmakuEnabled) }
    var danmakuInputOpen by remember(song.hash) { mutableStateOf(false) }
    val activeMvHash = mvInfo?.sources?.getOrNull(qualityIndex)?.hash
        ?: mvInfo?.sources?.firstOrNull()?.hash.orEmpty()
    val activeMvDurationMs = ((playerState.durationSeconds.takeIf { it > 0.0 }
        ?: (ready?.detail?.durationSec?.takeIf { it > 0 }?.toDouble())
        ?: (mvInfo?.durationSec?.toDouble() ?: 0.0)) * 1000.0).toLong()
    val mvDanmaku = rememberMvDanmakuState(
        mvHash = activeMvHash,
        durationMs = activeMvDurationMs,
        title = title,
        enabled = danmakuOn && engineStatus == MvPlayerEngine.Status.Ready,
    )

    val videoCanvas: @Composable (Modifier) -> Unit = { canvasMod ->
        Box(
            modifier = canvasMod
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF0A0C10))
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
                .clickable(enabled = engineStatus == MvPlayerEngine.Status.Ready) {
                    if (playerState.paused) engine.play() else engine.pause()
                    playerState = playerState.copy(paused = !playerState.paused)
                },
            contentAlignment = Alignment.Center,
        ) {
            when {
                state is MvLoad.NoMv -> MvHint("这首歌没有可播放的 MV", c.muted)
                state is MvLoad.Failed -> MvHint((state as MvLoad.Failed).reason, c.muted)
                engineStatus == MvPlayerEngine.Status.Failed ->
                    MvHint(engine.lastError ?: "MV 播放失败，请稍后重试", c.muted)
                engineStatus == MvPlayerEngine.Status.Ready -> {
                    val bmp = videoFrame
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                        if (danmakuOn && mvDanmaku.items.isNotEmpty()) {
                            DanmakuOverlay(
                                items = mvDanmaku.items,
                                positionMs = { (playerState.positionSeconds * 1000.0).toLong().coerceAtLeast(0L) },
                                enabled = danmakuOn,
                                modifier = Modifier.fillMaxSize().padding(top = 14.dp, bottom = 40.dp),
                            )
                        }
                        if (playerState.paused) {
                            Box(
                                modifier = Modifier
                                    .size(62.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.58f))
                                    .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                KugouIcon(GameIcons.Play, size = 26.dp, tint = Color.White)
                            }
                        }
                    } else {
                        MvHint("正在缓冲视频画面…", Color.White.copy(alpha = 0.65f))
                    }
                }
                else -> MvHint("正在加载 MV…", Color.White.copy(alpha = 0.65f))
            }
        }
    }

    val controlDeck: @Composable () -> Unit = {
        SaltCard(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 进度条 + 时间（拖动时左侧实时预览目标时间）
                val duration = playerState.durationSeconds
                val position = playerState.positionSeconds
                var dragPreviewSec by remember(song.hash) { mutableStateOf<Double?>(null) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BasicText(
                        text = formatClock(dragPreviewSec ?: position),
                        style = TextStyle(
                            color = c.muted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.End,
                        ),
                        modifier = Modifier.width(42.dp),
                    )
                    MvProgressBar(
                        position = position,
                        duration = duration,
                        modifier = Modifier.weight(1f),
                        onPreview = { sec -> dragPreviewSec = sec },
                        onSeek = { target ->
                            dragPreviewSec = null
                            engine.seek(target)
                            playerState = playerState.copy(positionSeconds = target)
                        },
                    )
                    BasicText(
                        text = formatClock(duration),
                        style = TextStyle(color = c.muted, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        modifier = Modifier.width(42.dp),
                    )
                }

                // 播放/暂停（纯 SVG 矢量图标）+ 固定宽度音量胶囊 + 清晰度分段胶囊
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val paused = playerState.paused
                    val canControl = engineStatus == MvPlayerEngine.Status.Ready
                    val btnFg = if (canControl) Color.White else c.faint
                    Row(
                        modifier = Modifier
                            .height(34.dp)
                            .widthIn(min = 78.dp)
                            .clip(RoundedCornerShape(17.dp))
                            .background(if (canControl) c.accent else Color.White.copy(alpha = 0.08f))
                            .clickable(enabled = canControl) {
                                if (paused) engine.play() else engine.pause()
                                playerState = playerState.copy(paused = !paused)
                            }
                            .padding(start = 13.dp, end = 15.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                    ) {
                        KugouIcon(
                            vector = if (paused) GameIcons.Play else GameIcons.Pause,
                            size = 14.dp,
                            tint = btnFg,
                        )
                        BasicText(
                            text = if (paused) "播放" else "暂停",
                            style = TextStyle(
                                color = btnFg,
                                fontSize = 13.sp,
                                lineHeight = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            modifier = Modifier.offset(y = (-0.5).dp),
                        )
                    }

                    // 紧凑音量胶囊（SVG 喇叭图标 + 滑轨 + 定宽百分比，杜绝 0%~100% 宽度跳动）
                    var lastNonZeroVolume by remember(song.hash) {
                        mutableStateOf(initialVolume.takeIf { it > 0.5 } ?: 20.0)
                    }
                    Row(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(RoundedCornerShape(17.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(1.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(17.dp))
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .clickable {
                                    if (volume > 0.5) {
                                        lastNonZeroVolume = volume
                                        volume = 0.0
                                    } else {
                                        volume = lastNonZeroVolume.coerceAtLeast(20.0)
                                    }
                                    engine.setVolume(volume)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            KugouIcon(
                                vector = if (volume <= 0.5) MvMuteIcon else MvVolumeIcon,
                                size = 15.dp,
                                tint = if (volume <= 0.5) c.faint else c.text,
                            )
                        }
                        MvVolumeBar(
                            volume = volume,
                            modifier = Modifier.width(72.dp),
                            onChange = { v ->
                                volume = v
                                if (v > 0.5) lastNonZeroVolume = v
                                engine.setVolume(v)
                            },
                        )
                        BasicText(
                            text = "${volume.toInt()}%",
                            style = TextStyle(
                                color = c.text,
                                fontSize = 11.5.sp,
                                textAlign = TextAlign.End,
                            ),
                            modifier = Modifier.width(34.dp),
                        )
                    }

                    Spacer(Modifier.weight(1f))

                    // MV 弹幕开关与发送入口（仅 MV 生效，同步写入 Settings.danmakuEnabled）
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val dmLabel = when {
                            !danmakuOn -> "弹幕 关"
                            mvDanmaku.loading -> "弹幕…"
                            mvDanmaku.items.isNotEmpty() -> "弹幕 ${mvDanmaku.items.size}"
                            else -> "弹幕 开"
                        }
                        Box(
                            modifier = Modifier
                                .height(30.dp)
                                .clip(RoundedCornerShape(15.dp))
                                .background(if (danmakuOn) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f))
                                .border(
                                    1.dp,
                                    if (danmakuOn) c.accent.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.10f),
                                    RoundedCornerShape(15.dp),
                                )
                                .clickable {
                                    val next = !danmakuOn
                                    danmakuOn = next
                                    cn.spw.kugou.lite.sidecar.Settings.setDanmakuEnabled(next)
                                    if (!next) danmakuInputOpen = false
                                }
                                .padding(horizontal = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = dmLabel,
                                style = TextStyle(
                                    color = if (danmakuOn) c.text else c.muted,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                            )
                        }
                        if (danmakuOn && activeMvHash.isNotBlank()) {
                            Box(
                                modifier = Modifier
                                    .height(30.dp)
                                    .clip(RoundedCornerShape(15.dp))
                                    .background(if (danmakuInputOpen) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f))
                                    .border(
                                        1.dp,
                                        if (danmakuInputOpen) c.accent.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.10f),
                                        RoundedCornerShape(15.dp),
                                    )
                                    .clickable { danmakuInputOpen = !danmakuInputOpen }
                                    .padding(horizontal = 11.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = if (danmakuInputOpen) "收起" else "发弹幕",
                                    style = TextStyle(color = c.text, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                )
                            }
                        }
                    }

                    if (mvInfo != null && mvInfo.sources.size > 1) {
                        QualityChip(mvInfo, qualityIndex, c) { idx -> qualityIndex = idx }
                    }
                }
                if (danmakuOn && danmakuInputOpen && activeMvHash.isNotBlank()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        DanmakuInputBar(
                            onSend = { text ->
                                mvDanmaku.send(text, (playerState.positionSeconds * 1000.0).toLong())
                            },
                            enabled = !mvDanmaku.sending,
                        )
                        mvDanmaku.notice?.let { msg ->
                            BasicText(
                                text = msg,
                                style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }

    val horizontalInfoCard: @Composable () -> Unit = {
        SaltCard(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.White.copy(alpha = 0.06f)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (coverBmp != null) {
                        Image(
                            bitmap = coverBmp,
                            contentDescription = song.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        KugouIcon(GameIcons.Music, size = 20.dp, tint = c.faint)
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    BasicText(
                        text = title,
                        style = TextStyle(color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val sub = if (mvInfo != null && !mvInfo.isOfficial && !mvInfo.author.isNullOrBlank()) {
                        "作者：${mvInfo.author}"
                    } else {
                        song.singer
                    }
                    BasicText(
                        text = sub,
                        style = TextStyle(
                            color = if (primaryArtist != null && (mvInfo?.isOfficial != false)) c.accent else c.muted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (primaryArtist != null && (mvInfo?.isOfficial != false)) {
                            Modifier.clickable { PageNav.openArtist(primaryArtist.id, primaryArtist.name) }
                        } else {
                            Modifier
                        },
                    )
                }

                if (mvInfo != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                if (mvInfo.isOfficial) c.accent.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.08f),
                            )
                            .border(
                                1.dp,
                                if (mvInfo.isOfficial) c.accent.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.10f),
                                RoundedCornerShape(999.dp),
                            )
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        BasicText(
                            text = if (mvInfo.isOfficial) "官方 MV" else "用户制作",
                            style = TextStyle(
                                color = if (mvInfo.isOfficial) c.accent else c.muted,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }
            }
        }
    }

    // 动态响应式影院布局：宽屏双栏（左舞台+右详情侧栏） / 中屏居中影院 / 窄屏紧凑单栏
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
    ) {
        when {
            maxWidth >= 1020.dp -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        videoCanvas(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 540.dp)
                                .aspectRatio(16f / 9f, matchHeightConstraintsFirst = false),
                        )
                        controlDeck()
                    }
                    MvSidebarInfoCard(
                        song = song,
                        title = title,
                        mvInfo = mvInfo,
                        primaryArtistId = primaryArtist?.id,
                        primaryArtistName = primaryArtist?.name,
                        coverBmp = coverBmp,
                        durationSec = playerState.durationSeconds,
                        qualityIndex = qualityIndex,
                        onSelectQuality = { qualityIndex = it },
                        modifier = Modifier.width(300.dp),
                    )
                }
            }
            maxWidth >= 720.dp -> {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(
                        modifier = Modifier.widthIn(max = 840.dp).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        videoCanvas(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 480.dp)
                                .aspectRatio(16f / 9f, matchHeightConstraintsFirst = false),
                        )
                        controlDeck()
                        horizontalInfoCard()
                    }
                }
            }
            else -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    videoCanvas(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                    controlDeck()
                    horizontalInfoCard()
                }
            }
        }
    }
}

/** 宽屏双栏模式的右侧影院详情卡：大图封面 + 曲目元数据 + 清晰度速览。 */
@Composable
private fun MvSidebarInfoCard(
    song: Song,
    title: String,
    mvInfo: MvInfo?,
    primaryArtistId: String?,
    primaryArtistName: String?,
    coverBmp: ImageBitmap?,
    durationSec: Double,
    qualityIndex: Int,
    onSelectQuality: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    SaltCard(modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(168.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White.copy(alpha = 0.06f))
                        .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(14.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (coverBmp != null) {
                        Image(
                            bitmap = coverBmp,
                            contentDescription = song.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        KugouIcon(GameIcons.Music, size = 36.dp, tint = c.faint)
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (mvInfo != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                if (mvInfo.isOfficial) c.accent.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.08f),
                            )
                            .border(
                                1.dp,
                                if (mvInfo.isOfficial) c.accent.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.10f),
                                RoundedCornerShape(999.dp),
                            )
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        BasicText(
                            text = if (mvInfo.isOfficial) "官方 MV" else "用户制作",
                            style = TextStyle(
                                color = if (mvInfo.isOfficial) c.accent else c.muted,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }
                if (durationSec > 0.5) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    ) {
                        BasicText(
                            text = formatClock(durationSec),
                            style = TextStyle(color = c.muted, fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(
                    text = title,
                    style = TextStyle(color = c.text, fontSize = 17.sp, fontWeight = FontWeight.Bold, lineHeight = 23.sp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val sub = if (mvInfo != null && !mvInfo.isOfficial && !mvInfo.author.isNullOrBlank()) {
                    "作者：${mvInfo.author}"
                } else {
                    song.singer
                }
                val canOpenArtist = !primaryArtistId.isNullOrBlank() && !primaryArtistName.isNullOrBlank() && (mvInfo?.isOfficial != false)
                BasicText(
                    text = sub,
                    style = TextStyle(
                        color = if (canOpenArtist) c.accent else c.muted,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (canOpenArtist) {
                        Modifier.clickable { PageNav.openArtist(primaryArtistId!!, primaryArtistName!!) }
                    } else {
                        Modifier
                    },
                )
                if (!song.albumName.isNullOrBlank()) {
                    BasicText(
                        text = "专辑 · ${song.albumName}",
                        style = TextStyle(color = c.faint, fontSize = 12.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (mvInfo != null && mvInfo.sources.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    BasicText(
                        text = "画质",
                        style = TextStyle(color = c.muted, fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                    )
                    QualityChip(mvInfo, qualityIndex, c, onSelectQuality)
                }
            }
        }
    }
}

@Composable
private fun MvHint(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color.White.copy(alpha = 0.08f))
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        BasicText(
            text = text,
            style = TextStyle(color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium),
        )
    }
}

@Composable
private fun QualityChip(
    info: MvInfo,
    selected: Int,
    c: KugouColors,
    onSelect: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(10.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        info.sources.forEachIndexed { idx, source ->
            val active = idx == selected
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (active) Color.White.copy(alpha = 0.16f) else Color.Transparent)
                    .clickable { onSelect(idx) }
                    .padding(horizontal = 9.dp, vertical = 5.dp),
            ) {
                BasicText(
                    text = source.label,
                    style = TextStyle(
                        color = if (active) c.text else c.muted,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                )
            }
        }
    }
}

@Composable
private fun MvProgressBar(
    position: Double,
    duration: Double,
    modifier: Modifier = Modifier,
    onPreview: (Double?) -> Unit = {},
    onSeek: (Double) -> Unit,
) {
    val c = KugouTheme.colors
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val latestDuration by rememberUpdatedState(duration)
    val latestOnPreview by rememberUpdatedState(onPreview)
    val latestOnSeek by rememberUpdatedState(onSeek)
    val fraction = dragFraction ?: if (duration > 0) (position / duration).toFloat().coerceIn(0f, 1f) else 0f

    Canvas(
        modifier = modifier
            .height(22.dp)
            .pointerFraction(
                onChange = { f ->
                    dragFraction = f
                    val dur = latestDuration
                    if (dur > 0) latestOnPreview(f.toDouble() * dur)
                },
                onCommit = { f ->
                    dragFraction = null
                    latestOnPreview(null)
                    val dur = latestDuration
                    if (dur > 0) latestOnSeek(f.toDouble() * dur)
                },
            ),
    ) {
        val cy = size.height / 2f
        val thumbR = if (dragFraction != null) 6.dp.toPx() else 5.dp.toPx()
        val trackH = 4.dp.toPx()
        val startX = thumbR
        val endX = (size.width - thumbR).coerceAtLeast(startX)
        val fillX = startX + (endX - startX) * fraction.coerceIn(0f, 1f)

        drawLine(
            color = Color.White.copy(alpha = 0.16f),
            start = Offset(startX, cy),
            end = Offset(endX, cy),
            strokeWidth = trackH,
            cap = StrokeCap.Round,
        )
        if (fillX > startX) {
            drawLine(
                color = c.accent,
                start = Offset(startX, cy),
                end = Offset(fillX, cy),
                strokeWidth = trackH,
                cap = StrokeCap.Round,
            )
        }
        drawCircle(
            color = Color.White,
            radius = thumbR,
            center = Offset(fillX, cy),
        )
    }
}

@Composable
private fun MvVolumeBar(
    volume: Double,
    modifier: Modifier = Modifier,
    onChange: (Double) -> Unit,
) {
    val c = KugouTheme.colors
    var dragging by remember { mutableStateOf(false) }
    val latestOnChange by rememberUpdatedState(onChange)
    val fraction = (volume / 100.0).toFloat().coerceIn(0f, 1f)

    Canvas(
        modifier = modifier
            .height(20.dp)
            .pointerFraction(
                onChange = { f ->
                    dragging = true
                    latestOnChange((f * 100f).toDouble())
                },
                onCommit = { f ->
                    dragging = false
                    latestOnChange((f * 100f).toDouble())
                },
            ),
    ) {
        val cy = size.height / 2f
        val thumbR = if (dragging) 5.5.dp.toPx() else 4.5.dp.toPx()
        val trackH = 3.5.dp.toPx()
        val startX = thumbR
        val endX = (size.width - thumbR).coerceAtLeast(startX)
        val fillX = startX + (endX - startX) * fraction

        drawLine(
            color = Color.White.copy(alpha = 0.16f),
            start = Offset(startX, cy),
            end = Offset(endX, cy),
            strokeWidth = trackH,
            cap = StrokeCap.Round,
        )
        if (fillX > startX) {
            drawLine(
                color = c.accent,
                start = Offset(startX, cy),
                end = Offset(fillX, cy),
                strokeWidth = trackH,
                cap = StrokeCap.Round,
            )
        }
        drawCircle(
            color = Color.White,
            radius = thumbR,
            center = Offset(fillX, cy),
        )
    }
}

private fun Modifier.pointerFraction(
    onChange: (Float) -> Unit,
    onCommit: (Float) -> Unit,
): Modifier = this.pointerInput(Unit) {
    fun fractionAt(x: Float): Float {
        val w = size.width.toFloat()
        if (w <= 0f) return 0f
        return (x / w).coerceIn(0f, 1f)
    }
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var last = fractionAt(down.position.x)
        onChange(last)
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            last = fractionAt(change.position.x)
            onChange(last)
            change.consume()
            if (!change.pressed) break
        }
        onCommit(last)
    }
}

/** 音量开启矢量图标（2px 圆角描边喇叭 + 声波）。 */
private val MvVolumeIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "MvVolume",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser().parsePathString("M11 5L6 9H2V15H6L11 19V5Z").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).addPath(
        pathData = PathParser().parsePathString("M15.5 8.5C16.8 9.8 16.8 14.2 15.5 15.5 M18.5 5.8C21.2 8.5 21.2 15.5 18.5 18.2").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
    ).build()
}

/** 静音矢量图标（2px 圆角描边喇叭 + 叉号）。 */
private val MvMuteIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "MvMute",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser().parsePathString("M11 5L6 9H2V15H6L11 19V5Z").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).addPath(
        pathData = PathParser().parsePathString("M16 9L22 15 M22 9L16 15").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
    ).build()
}

/** 秒 → mm:ss（超过一小时显示 h:mm:ss）。 */
internal fun formatClock(seconds: Double): String {
    if (seconds.isNaN() || seconds <= 0.0) return "00:00"
    val total = seconds.toLong()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%02d:%02d".format(m, s)
    }
}
