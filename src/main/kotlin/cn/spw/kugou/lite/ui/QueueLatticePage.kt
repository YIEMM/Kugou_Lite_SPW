@file:OptIn(com.moriafly.salt.ui.UnstableSaltUiApi::class)

package cn.spw.kugou.lite.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.host.AmllExternalPlayback
import cn.spw.kugou.lite.host.LyricsRegistry
import cn.spw.kugou.lite.host.PlaybackBridge
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.mv.MvPlayerEngine
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.DiscoverApi
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.MvApi
import cn.spw.kugou.lite.sidecar.MvLoad
import cn.spw.kugou.lite.sidecar.Song
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.material.glass
import com.moriafly.salt.ui.material.glassSource
import com.moriafly.salt.ui.material.rememberGlassSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 将宿主当前播放的 `trackId`（通常形如 `kugou-<hash>` 或 `kugou-<albumAudioId>`）精确匹配到队列下标。
 *
 * 严格要求候选字段非空后再判等，避免空 `hash` 在 `playingTrackId.contains("")` 下恒为 true，
 * 导致无论播放哪首歌都被错误锁死在队列第 1 首。
 */
internal fun List<Song>.indexOfTrackId(playingTrackId: String): Int {
    if (isEmpty() || playingTrackId.isBlank()) return -1
    val bareId = playingTrackId.removePrefix("kugou-")
    if (bareId.isBlank()) return -1
    val exact = indexOfFirst { s ->
        val expected = s.hash.ifBlank { s.albumAudioId }
        expected.isNotBlank() && bareId.equals(expected, ignoreCase = true)
    }
    if (exact >= 0) return exact
    return indexOfFirst { s ->
        (s.hash.isNotBlank() && bareId.equals(s.hash, ignoreCase = true)) ||
            (s.albumAudioId.isNotBlank() && bareId.equals(s.albumAudioId, ignoreCase = true)) ||
            (s.songId.isNotBlank() && bareId.equals(s.songId, ignoreCase = true))
    }
}

/** 拼接墙专用精简矢量图标（定位准星 / 月亮关灯 / 返回左箭头）。 */
private val LatticeLocateIcon: ImageVector by lazy {
    ImageVector.Builder("LatticeLocate", 18.dp, 18.dp, 24f, 24f)
        .addPath(
            PathParser().parsePathString("M12 2v4M12 18v4M2 12h4M18 12h4M12 8a4 4 0 1 0 0 8 4 4 0 1 0 0-8z").toNodes(),
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
        ).build()
}

private val LatticeMoonIcon: ImageVector by lazy {
    ImageVector.Builder("LatticeMoon", 18.dp, 18.dp, 24f, 24f)
        .addPath(
            PathParser().parsePathString("M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z").toNodes(),
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2f,
            strokeLineJoin = StrokeJoin.Round,
        ).build()
}

private val LatticeBackIcon: ImageVector by lazy {
    ImageVector.Builder("LatticeBack", 18.dp, 18.dp, 24f, 24f)
        .addPath(
            PathParser().parsePathString("M15 18l-6-6 6-6").toNodes(),
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2.2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ).build()
}

private val LatticeNextIcon: ImageVector by lazy {
    ImageVector.Builder("LatticeNext", 18.dp, 18.dp, 24f, 24f)
        .addPath(
            PathParser().parsePathString("M5 5l9 7-9 7V5zM19 5v14").toNodes(),
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ).build()
}

private val LatticeSettingsIcon: ImageVector by lazy {
    ImageVector.Builder("LatticeSettings", 18.dp, 18.dp, 24f, 24f)
        .addPath(
            PathParser().parsePathString("M4 6h7M15 6h5M4 12h11M19 12h1M4 18h5M13 18h7M13 4a2 2 0 1 0 0 4 2 2 0 1 0 0-4zM17 10a2 2 0 1 0 0 4 2 2 0 1 0 0-4zM11 16a2 2 0 1 0 0 4 2 2 0 1 0 0-4z").toNodes(),
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ).build()
}

private val LatticeCloseIcon: ImageVector by lazy {
    ImageVector.Builder("LatticeClose", 18.dp, 18.dp, 24f, 24f)
        .addPath(
            PathParser().parsePathString("M6 6l12 12M18 6L6 18").toNodes(),
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2.1f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ).build()
}

private fun formatMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(m, s)
}

/**
 * Folia Lattice 无限队列拼接墙（原生 Compose Desktop 实现）。
 *
 * - 实时同步宿主播放队列与进度，自动补足推荐池至至少 100 首不重复歌曲
 * - 展开主砖（6×6 = 808×808）内置实时同步歌词与真实进度条
 * - 右侧实时毛玻璃悬浮栏：定位当前 / 关灯聚焦 / ＋ 添加新歌 / 下一首
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun QueueLatticePage(onBack: () -> Unit) {
    val c = KugouTheme.colors
    val density = LocalDensity.current

    // 实时同步宿主播放队列、播放状态、当前位置与歌词
    var queueSnapshot by remember { mutableStateOf(emptyList<Song>()) }
    var playingTrackId by remember { mutableStateOf("") }
    var isHostPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var rawLyrics by remember { mutableStateOf<String?>(null) }
    var rawLyricsForId by remember { mutableStateOf("") }

    // 额外自动补齐/手动添加的推荐歌单池与自研静默缓冲条状态
    var extraSongs by remember { mutableStateOf(emptyList<Song>()) }
    var loadingMore by remember { mutableStateOf(false) }
    var bufferNotice by remember { mutableStateOf<String?>(null) }
    var bufferProgress by remember { mutableFloatStateOf(0f) }
    var autoReplenishDone by remember(DiscoverSession.activeQueueSource) { mutableStateOf(false) }
    var discoverOffset by remember { mutableIntStateOf(DiscoverSession.playNum) }

    LaunchedEffect(Unit) {
        var lastSyncWallNs = 0L
        var lastSampledPos = -1L
        var lastTid = ""
        while (true) {
            val nowNs = System.nanoTime()
            val snap = runCatching { TrackWatcher.snapshot() }.getOrDefault(emptyList())
            val tid = runCatching { TrackWatcher.currentTrackId() }.getOrDefault("")
            val playing = runCatching { PlaybackBridge.isHostPlaying() }.getOrDefault(false) == true
            val pos = if (tid.isNotBlank()) runCatching { TrackWatcher.sampledPositionOf(tid) }.getOrNull() else null

            // 切歌瞬间立即清空旧歌歌词与进度，杜绝残留上首歌词几秒钟
            if (tid != lastTid) {
                lastTid = tid
                rawLyrics = null
                rawLyricsForId = tid
                positionMs = 0L
                lastSampledPos = -1L
                lastSyncWallNs = 0L
            }

            queueSnapshot = snap
            playingTrackId = tid
            isHostPlaying = playing
            if (pos != null && pos != lastSampledPos) {
                lastSampledPos = pos
                positionMs = pos
                lastSyncWallNs = nowNs
            } else if (playing && lastSyncWallNs > 0L) {
                // 两次采样之间按本地时钟丝滑插值，让逐字渐变高亮更连贯
                val dtMs = ((nowNs - lastSyncWallNs) / 1_000_000L).coerceIn(0L, 2_000L)
                positionMs = lastSampledPos.coerceAtLeast(0L) + dtMs
            }

            if (tid.isNotBlank() && (rawLyrics == null || rawLyricsForId != tid)) {
                val lrc = runCatching { LyricsRegistry.get(tid) }.getOrNull()
                if (!lrc.isNullOrBlank()) {
                    rawLyrics = lrc
                    rawLyricsForId = tid
                }
            }
            delay(if (playing) 33L else 180L)
        }
    }

    // 拼接墙严格跟随当前宿主播放队列（来源为 PersonalFm 或 Discover 时才允许自动/手动补充并同步进宿主队列）
    val queueSource = DiscoverSession.activeQueueSource
    val canReplenish = queueSource == ActiveQueueSource.PersonalFm || queueSource == ActiveQueueSource.Discover

    val effectiveQueue: List<Song> = remember(queueSnapshot) {
        val seen = HashSet<String>()
        val merged = ArrayList<Song>(queueSnapshot.size)
        for (s in queueSnapshot) {
            val key = s.hash.ifBlank { "${s.title}|${s.singer}" }
            if (seen.add(key)) merged.add(s)
        }
        merged
    }

    /**
     * 按当前队列来源真实补充新歌，并直接同步追加到宿主播放队列（TrackWatcher + PlaybackBridge）：
     * - PersonalFm：走统一 [FmContinuation.extend]（syncHostQueue = true）
     * - Discover：拉取 `DiscoverApi.homeDiscover` 后去重追加进宿主队列
     * - Other（歌单/专辑/本地队列等）：绝不混入无关推荐歌
     */
    fun fetchMoreIntoWall(targetMin: Int) {
        if (!canReplenish || loadingMore) return
        loadingMore = true
        bufferProgress = 0.12f
        bufferNotice = "正在静默补充队列…"
        val startOffset = discoverOffset
        val fmSession = DiscoverSession.fmSession
        ApiExec.run(onResult = { res ->
            loadingMore = false
            val pair = res.getOrNull()
            if (pair != null) {
                discoverOffset = pair.first
                val addedCount = pair.second
                bufferProgress = 1f
                bufferNotice = if (addedCount > 0) "已静默追加 +$addedCount 首" else null
            } else {
                bufferProgress = 0f
                bufferNotice = null
            }
        }) {
            var offset = startOffset
            var rounds = 0
            val batch = ArrayList<Song>()
            val initialSnap = TrackWatcher.snapshot()
            val seen = initialSnap.mapTo(HashSet()) { it.hash.ifBlank { "${it.title}|${it.singer}" } }
            while (rounds < 4) {
                val curCount = initialSnap.size + batch.size
                if (rounds > 0 && curCount >= targetMin) break
                when (queueSource) {
                    ActiveQueueSource.PersonalFm -> {
                        if (fmSession == null) break
                        // 先只拉取不直接触发宿主原生追加，避免连环弹出「队列末尾」
                        val pulled = DiscoverSession.ensureFmContinuation(fmSession).extend(syncHostQueue = false)
                        if (pulled.isEmpty()) break
                        for (s in pulled) {
                            val key = s.hash.ifBlank { "${s.title}|${s.singer}" }
                            if (seen.add(key)) batch.add(s)
                        }
                    }
                    ActiveQueueSource.Discover -> {
                        val chunk = runCatching { DiscoverApi.homeDiscover(offset) }.getOrDefault(emptyList())
                        if (chunk.isEmpty()) break
                        offset += chunk.size
                        for (s in chunk) {
                            val key = s.hash.ifBlank { "${s.title}|${s.singer}" }
                            if (seen.add(key)) batch.add(s)
                        }
                    }
                    ActiveQueueSource.Other -> break
                }
                rounds++
                val prog = ((initialSnap.size + batch.size).toFloat() / targetMin.coerceAtLeast(1).toFloat()).coerceIn(0.2f, 0.92f)
                bufferProgress = prog
                bufferNotice = "正在静默补充队列 (${initialSnap.size + batch.size}/$targetMin)…"
            }
            if (batch.isNotEmpty()) {
                TrackWatcher.appendToQueue(batch)
                PlaybackBridge.appendToQueue(
                    TrackWatcher.snapshot(),
                    TrackWatcher.currentTrackId(),
                    resolveStream = { KugouApi.streamUrl(it) },
                    silent = true,
                )
            }
            offset to batch.size
        }
    }

    // 仅当当前来源是「私人 FM」或「刷歌推荐」且真实队列不足 100 首时，静默补足一次并由顶部缓冲条展示进度
    LaunchedEffect(queueSource, effectiveQueue.size, autoReplenishDone) {
        if (canReplenish && !autoReplenishDone && effectiveQueue.size in 1 until 100 && !loadingMore) {
            autoReplenishDone = true
            fetchMoreIntoWall(targetMin = 100)
        }
    }

    // 静默追加完成提示短暂停留 2.4s 后自动收起缓冲条
    LaunchedEffect(bufferNotice, loadingMore) {
        if (!loadingMore && bufferNotice != null) {
            delay(2400L)
            bufferNotice = null
            bufferProgress = 0f
        }
    }

    val playingQueueIdx = remember(effectiveQueue, playingTrackId) {
        effectiveQueue.indexOfTrackId(playingTrackId)
    }
    val currentSong = effectiveQueue.getOrNull(playingQueueIdx) ?: effectiveQueue.firstOrNull()
    val heroImgs = rememberRecognizeCardImages(currentSong?.coverUrl(300))
    val accent by animateColorAsState(
        targetValue = heroImgs?.dominantColor?.takeIf { it != Color.Unspecified } ?: c.accent,
        animationSpec = tween(550),
        label = "latticeAccent",
    )

    val parsedLyrics = remember(rawLyrics, playingTrackId) { LatticeLyricsParser.parse(rawLyrics) }

    // 相机与交互状态
    var camX by remember { mutableFloatStateOf(34f) }
    var camY by remember { mutableFloatStateOf(80f) }
    var velX by remember { mutableFloatStateOf(0f) }
    var velY by remember { mutableFloatStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }
    var lightsOut by remember { mutableStateOf(false) }
    var showSettingsPopover by remember { mutableStateOf(false) }
    var expandedKey by remember { mutableStateOf<QueueLatticeMath.InstanceKey?>(null) }
    var userZoom by remember { mutableFloatStateOf(1f) }
    var targetUserZoom by remember { mutableFloatStateOf(1f) }
    var zoomAnchorX by remember { mutableFloatStateOf(0f) }
    var zoomAnchorY by remember { mutableFloatStateOf(0f) }

    val blurCoverBg = DiscoverSession.latticeBlurCoverBg
    val mvBgEnabled = DiscoverSession.latticeMvBgEnabled
    val hideLyricsOnMv = DiscoverSession.latticeHideLyricsOnMv
    val adaptTileToMv = DiscoverSession.latticeAdaptTileToMv
    val hideControls = DiscoverSession.latticeHideControls
    val hideControlsOnlyOnMv = DiscoverSession.latticeHideControlsOnlyOnMv
    val mvAudioTakeover = DiscoverSession.latticeMvAudioTakeover
    val mvVolumeBalance = DiscoverSession.latticeMvVolumeBalance

    // 展开卡片背景官方 MV 引擎（支持静音同步模式与「仅 MV 发声」接管播放模式）
    val mvBgEngine = remember { MvPlayerEngine() }
    val mvSessionGen = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    var mvBgFrame by remember { mutableStateOf<ImageBitmap?>(null) }
    var mvBgStatus by remember { mutableStateOf<String?>(null) }
    var mvActiveHash by remember { mutableStateOf("") }
    var latticeDanmakuOn by remember { mutableStateOf(cn.spw.kugou.lite.sidecar.Settings.danmakuEnabled) }
    var mvTakeoverActive by remember { mutableStateOf(false) }
    var mvTakeoverPaused by remember { mutableStateOf(false) }
    var mvPositionMs by remember { mutableLongStateOf(0L) }
    var mvDurationMs by remember { mutableLongStateOf(0L) }
    var mvSeekRequestMs by remember { mutableLongStateOf(-1L) }
    var pausedHostForMv by remember { mutableStateOf(false) }
    var autoNextSignal by remember { mutableIntStateOf(0) }
    val latestHostPlaying by rememberUpdatedState(isHostPlaying)
    val latestPositionMs by rememberUpdatedState(positionMs)
    val latestMvAudioTakeover by rememberUpdatedState(mvAudioTakeover)
    val latestMvVolumeBalance by rememberUpdatedState(mvVolumeBalance)
    val latestMvTakeoverPaused by rememberUpdatedState(mvTakeoverPaused)

    fun computeMvTargetVolume(balance: Float): Double {
        val hostVol = AmllExternalPlayback.hostVolumePercent().toDouble().coerceIn(0.0, 100.0)
        return (hostVol * balance.toDouble()).coerceIn(0.0, 100.0)
    }

    suspend fun fadeMvVolume(
        from: Double,
        to: Double,
        durationMs: Long = 250L,
        abortIf: () -> Boolean = { false },
    ): Double {
        if (abortIf()) return from
        if (abs(to - from) < 0.3 || durationMs <= 0L) {
            withContext(Dispatchers.IO) { mvBgEngine.setVolume(to) }
            return to
        }
        val steps = 10
        val stepMs = (durationMs / steps).coerceAtLeast(15L)
        var current = from
        for (i in 1..steps) {
            if (abortIf()) return current
            val t = i.toFloat() / steps.toFloat()
            val eased = t * t * (3f - 2f * t)
            val v = from + (to - from) * eased
            withContext(Dispatchers.IO) { mvBgEngine.setVolume(v) }
            current = v
            delay(stepMs)
            if (abortIf()) return current
        }
        return to
    }

    DisposableEffect(Unit) {
        onDispose {
            if (pausedHostForMv) {
                pausedHostForMv = false
                PlaybackBridge.resumeAfterMv()
            }
            mvBgEngine.shutdown()
        }
    }

    val mvTargetSong = if (mvBgEnabled && expandedKey != null && playingQueueIdx >= 0) currentSong else null
    val mvTargetKey = mvTargetSong?.let { it.albumAudioId.ifBlank { it.hash } }.orEmpty()

    LaunchedEffect(mvBgEnabled, mvTargetKey, expandedKey != null) {
        val myGen = mvSessionGen.incrementAndGet()
        fun isCurrentSession(): Boolean = mvSessionGen.get() == myGen
        mvBgFrame = null
        mvActiveHash = ""
        mvTakeoverActive = false
        mvTakeoverPaused = false
        mvPositionMs = 0L
        mvDurationMs = 0L
        mvSeekRequestMs = -1L
        if (!mvBgEnabled) {
            mvBgStatus = null
            if (pausedHostForMv) {
                pausedHostForMv = false
                PlaybackBridge.resumeAfterMv()
            }
            withContext(Dispatchers.IO) { mvBgEngine.closePlayer() }
            return@LaunchedEffect
        }
        val song = mvTargetSong
        if (song == null) {
            mvBgStatus = if (expandedKey == null) "展开当前曲目后生效" else "暂无播放曲目"
            if (pausedHostForMv) {
                pausedHostForMv = false
                PlaybackBridge.resumeAfterMv()
            }
            withContext(Dispatchers.IO) { mvBgEngine.closePlayer() }
            return@LaunchedEffect
        }
        mvBgStatus = "正在检索官方 MV…"
        val (resolvedHash, officialUrls) = withContext(Dispatchers.IO) {
            mvBgEngine.closePlayer()
            val info = runCatching { MvApi.info(song) }.getOrNull()
            if (info == null || !info.isOfficial) {
                "" to emptyList()
            } else {
                val h = info.sources.firstOrNull()?.hash.orEmpty()
                val urls = when (val loaded = runCatching { MvApi.load(song, qualityIndex = 0) }.getOrNull()) {
                    is MvLoad.Ready -> loaded.urls.filter { it.isNotBlank() }
                    else -> emptyList()
                }
                h to urls
            }
        }
        if (!isCurrentSession()) return@LaunchedEffect
        if (officialUrls.isEmpty()) {
            mvBgStatus = "当前曲目无官方 MV，已回退封面"
            if (pausedHostForMv) {
                pausedHostForMv = false
                PlaybackBridge.resumeAfterMv()
            }
            return@LaunchedEffect
        }
        mvActiveHash = resolvedHash
        val initialTakeover = latestMvAudioTakeover
        val startSec = if (initialTakeover) 0.0 else (latestPositionMs.coerceAtLeast(0L) / 1000.0)
        var urlIdx = 0
        var opened = false
        while (urlIdx < officialUrls.size && isCurrentSession()) {
            val candidate = officialUrls[urlIdx]
            opened = withContext(Dispatchers.IO) {
                mvBgEngine.setVolume(0.0)
                val ok = mvBgEngine.open(candidate, title = "${song.title} (背景MV)", resumeSeconds = startSec)
                if (ok) {
                    mvBgEngine.setVolume(0.0)
                    if (!initialTakeover && !latestHostPlaying) mvBgEngine.pause()
                }
                ok
            }
            if (opened) break
            urlIdx += 1
        }
        if (!isCurrentSession()) return@LaunchedEffect
        if (!opened) {
            mvBgStatus = "官方 MV 解码启动失败，已回退封面"
            if (pausedHostForMv) {
                pausedHostForMv = false
                PlaybackBridge.resumeAfterMv()
            }
            return@LaunchedEffect
        }

        var appliedVol = 0.0
        var wasTakeover = initialTakeover
        var autoNextFired = false
        var lastHostPauseGuardMs = 0L
        var lastHostSyncMs = 0L
        var lastSyncedHostPosMs = -1L
        var hostSeekStuckCount = 0
        val songDurationMs = (song.durationSec.toLong() * 1000L).coerceAtLeast(0L)
        if (initialTakeover) {
            if (latestHostPlaying && PlaybackBridge.pauseForMv()) {
                pausedHostForMv = true
                lastHostPauseGuardMs = System.currentTimeMillis()
            }
            mvTakeoverActive = true
            mvTakeoverPaused = false
            mvBgStatus = "仅 MV 发声 · 接管播放中"
            appliedVol = fadeMvVolume(
                from = 0.0,
                to = computeMvTargetVolume(latestMvVolumeBalance),
                durationMs = 250L,
                abortIf = { !isCurrentSession() || latestMvTakeoverPaused || !latestMvAudioTakeover },
            )
            if (!isCurrentSession()) return@LaunchedEffect
            if (latestMvTakeoverPaused) {
                withContext(Dispatchers.IO) {
                    mvBgEngine.setVolume(0.0)
                    mvBgEngine.pause()
                }
                appliedVol = 0.0
            }
        } else {
            mvBgStatus = "官方 MV 静音同步中"
        }

        var lastSeekAtMs = 0L
        try {
            while (true) {
                val wantTakeover = latestMvAudioTakeover
                if (wantTakeover && !wasTakeover) {
                    wasTakeover = true
                    lastSyncedHostPosMs = -1L
                    hostSeekStuckCount = 0
                    if (latestHostPlaying && PlaybackBridge.pauseForMv()) {
                        pausedHostForMv = true
                        lastHostPauseGuardMs = System.currentTimeMillis()
                    }
                    mvTakeoverActive = true
                    mvTakeoverPaused = false
                    withContext(Dispatchers.IO) { mvBgEngine.play() }
                    mvBgStatus = "仅 MV 发声 · 接管播放中"
                    appliedVol = fadeMvVolume(
                        from = appliedVol,
                        to = computeMvTargetVolume(latestMvVolumeBalance),
                        durationMs = 250L,
                        abortIf = { !isCurrentSession() || latestMvTakeoverPaused || !latestMvAudioTakeover },
                    )
                    if (!isCurrentSession()) break
                    if (latestMvTakeoverPaused) {
                        withContext(Dispatchers.IO) {
                            mvBgEngine.setVolume(0.0)
                            mvBgEngine.pause()
                        }
                        appliedVol = 0.0
                    }
                } else if (!wantTakeover && wasTakeover) {
                    wasTakeover = false
                    lastSyncedHostPosMs = -1L
                    hostSeekStuckCount = 0
                    appliedVol = fadeMvVolume(appliedVol, 0.0, 250L, abortIf = { !isCurrentSession() })
                    if (!isCurrentSession()) break
                    mvTakeoverActive = false
                    mvTakeoverPaused = false
                    if (pausedHostForMv) {
                        pausedHostForMv = false
                        PlaybackBridge.resumeAfterMv()
                    }
                    mvBgStatus = "官方 MV 静音同步中"
                }

                if (!isCurrentSession()) break
                // 若异步解码报错，优先尝试下一个备用直链；全部失败则退出接管并恢复宿主播放，避免静音卡死
                if (mvBgEngine.status == MvPlayerEngine.Status.Failed) {
                    urlIdx += 1
                    if (urlIdx < officialUrls.size) {
                        val fallbackUrl = officialUrls[urlIdx]
                        val retryOk = withContext(Dispatchers.IO) {
                            mvBgEngine.setVolume(0.0)
                            mvBgEngine.open(fallbackUrl, title = "${song.title} (背景MV备用)", resumeSeconds = 0.0)
                        }
                        if (retryOk) {
                            appliedVol = 0.0
                            delay(33L)
                            continue
                        }
                    }
                    mvBgStatus = "官方 MV 解码失败，已回退封面"
                    break
                }

                if (wasTakeover) {
                    val nowMs = System.currentTimeMillis()
                    // 宿主静音/暂停守卫：防止切歌缓冲延迟起播或误触宿主底栏导致双音轨/无法暂停
                    if (latestHostPlaying && nowMs - lastHostPauseGuardMs > 450L) {
                        if (PlaybackBridge.pauseForMv()) {
                            pausedHostForMv = true
                        }
                        lastHostPauseGuardMs = nowMs
                    }
                    val seekReq = mvSeekRequestMs
                    if (seekReq >= 0L) {
                        mvSeekRequestMs = -1L
                        withContext(Dispatchers.IO) { mvBgEngine.seek(seekReq / 1000.0) }
                    }
                    val wantPaused = latestMvTakeoverPaused
                    val st = withContext(Dispatchers.IO) { mvBgEngine.state() }
                    mvPositionMs = (st.positionSeconds * 1000.0).toLong().coerceAtLeast(0L)
                    mvDurationMs = (st.durationSeconds * 1000.0).toLong().coerceAtLeast(0L)
                    if (wantPaused) {
                        if (!st.paused) {
                            appliedVol = fadeMvVolume(
                                from = appliedVol,
                                to = 0.0,
                                durationMs = 200L,
                                abortIf = { !isCurrentSession() || !latestMvTakeoverPaused },
                            )
                            if (isCurrentSession() && latestMvTakeoverPaused) {
                                withContext(Dispatchers.IO) {
                                    mvBgEngine.setVolume(0.0)
                                    mvBgEngine.pause()
                                }
                                appliedVol = 0.0
                            }
                        } else if (appliedVol > 0.5) {
                            withContext(Dispatchers.IO) { mvBgEngine.setVolume(0.0) }
                            appliedVol = 0.0
                        }
                        mvBgStatus = "仅 MV 发声 · 已暂停"
                    } else if (st.paused) {
                        withContext(Dispatchers.IO) { mvBgEngine.play() }
                        mvBgStatus = "仅 MV 发声 · 接管播放中"
                        appliedVol = fadeMvVolume(
                            from = appliedVol,
                            to = computeMvTargetVolume(latestMvVolumeBalance),
                            durationMs = 250L,
                            abortIf = { !isCurrentSession() || latestMvTakeoverPaused || !latestMvAudioTakeover },
                        )
                        if (isCurrentSession() && latestMvTakeoverPaused) {
                            withContext(Dispatchers.IO) {
                                mvBgEngine.setVolume(0.0)
                                mvBgEngine.pause()
                            }
                            appliedVol = 0.0
                        }
                    } else {
                        mvBgStatus = "仅 MV 发声 · 接管播放中"
                        val desiredVol = computeMvTargetVolume(latestMvVolumeBalance)
                        if (abs(desiredVol - appliedVol) > 0.5) {
                            withContext(Dispatchers.IO) { mvBgEngine.setVolume(desiredVol) }
                            appliedVol = desiredVol
                        }
                    }

                    // 仅保留「用户手动拖动宿主底栏 → 反向同步 MV 进度」：
                    // 不再在 MV 接管期间周期性调用 WorkshopApi.playback.seekTo()，
                    // 否则暂停中的网络音频流被反复 seek 会触发 Salt Player 原生「加载中…」缓冲胶囊。
                    if (st.durationSeconds > 1.0 && mvDurationMs > 1000L && songDurationMs > 2000L) {
                        val curHostPos = latestPositionMs.coerceAtLeast(0L)
                        if (lastSyncedHostPosMs < 0L) {
                            lastSyncedHostPosMs = curHostPos
                        } else if (nowMs - lastHostSyncMs > 700L && abs(curHostPos - lastSyncedHostPosMs) > 2200L) {
                            val mappedMvMs = ((curHostPos.toDouble() / songDurationMs.toDouble()) * mvDurationMs.toDouble())
                                .toLong()
                                .coerceIn(0L, (mvDurationMs - 500L).coerceAtLeast(0L))
                            withContext(Dispatchers.IO) { mvBgEngine.seek(mappedMvMs / 1000.0) }
                            mvPositionMs = mappedMvMs
                            lastSyncedHostPosMs = curHostPos
                            lastHostSyncMs = nowMs
                        }
                    }

                    if (st.durationSeconds > 5.0 && !wantPaused && !autoNextFired && st.positionSeconds >= st.durationSeconds - 0.45) {
                        autoNextFired = true
                        appliedVol = fadeMvVolume(appliedVol, 0.0, 250L, abortIf = { !isCurrentSession() })
                        pausedHostForMv = false
                        autoNextSignal += 1
                    }
                    val frame = withContext(Dispatchers.IO) { mvBgEngine.pollFrame() }
                    if (frame != null && isCurrentSession()) { mvBgFrame = frame }
                } else {
                    val hostPlaying = latestHostPlaying
                    val hostSec = latestPositionMs.coerceAtLeast(0L) / 1000.0
                    val nowMs = System.currentTimeMillis()
                    val frame = withContext(Dispatchers.IO) {
                        val st = mvBgEngine.state()
                        if (hostPlaying && st.paused) {
                            mvBgEngine.play()
                        } else if (!hostPlaying && !st.paused) {
                            mvBgEngine.pause()
                        }
                        if (st.durationSeconds > 1.0 && abs(st.positionSeconds - hostSec) > 1.35 && nowMs - lastSeekAtMs > 1500L) {
                            val clamped = hostSec.coerceIn(0.0, (st.durationSeconds - 0.5).coerceAtLeast(0.0))
                            mvBgEngine.seek(clamped)
                            lastSeekAtMs = nowMs
                        }
                        mvBgEngine.pollFrame()
                    }
                    if (frame != null && isCurrentSession()) { mvBgFrame = frame }
                }
                delay(33L)
            }
        } finally {
            // 仅当本会话仍是最新会话（非切歌被新会话接替）时才执行关闭与恢复宿主，
            // 彻底根除旧 LaunchedEffect 的 NonCancellable 180ms 淡出把新 MV 刚打开的句柄关掉的竞态！
            if (isCurrentSession()) {
                withContext(NonCancellable) {
                    if (appliedVol > 0.5) {
                        fadeMvVolume(appliedVol, 0.0, 180L, abortIf = { !isCurrentSession() })
                    }
                    if (isCurrentSession()) {
                        mvBgFrame = null
                        mvTakeoverActive = false
                        mvTakeoverPaused = false
                        mvPositionMs = 0L
                        mvDurationMs = 0L
                        withContext(Dispatchers.IO) { mvBgEngine.closePlayer() }
                        if (pausedHostForMv) {
                            pausedHostForMv = false
                            PlaybackBridge.resumeAfterMv()
                        }
                    }
                }
            }
        }
    }

    var flightTarget by remember { mutableStateOf<Pair<Float, Float>?>(null) }
    var flightStart by remember { mutableStateOf(0f to 0f) }
    var flightStartNs by remember { mutableStateOf(0L) }

    LaunchedEffect(flightTarget, isDragging) {
        if (flightTarget != null) {
            flightStart = camX to camY
            flightStartNs = withFrameNanos { it }
            val durNs = 420_000_000L
            while (flightTarget != null) {
                val now = withFrameNanos { it }
                val t = ((now - flightStartNs).toFloat() / durNs).coerceIn(0f, 1f)
                val eased = 1f - (1f - t).pow(4)
                val tgt = flightTarget ?: break
                camX = flightStart.first + (tgt.first - flightStart.first) * eased
                camY = flightStart.second + (tgt.second - flightStart.second) * eased
                if (t >= 1f) flightTarget = null
            }
        } else if (!isDragging && (abs(velX) > 0.1f || abs(velY) > 0.1f)) {
            while (!isDragging && (abs(velX) > 0.1f || abs(velY) > 0.1f)) {
                withFrameNanos {
                    camX += velX
                    camY += velY
                    velX *= 0.90f
                    velY *= 0.90f
                }
            }
            velX = 0f
            velY = 0f
        }
    }

    val railGlass = rememberGlassSource()
    var lastPlayingId by remember { mutableStateOf("") }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF070709)),
    ) {
        val vpW = with(density) { maxWidth.toPx() }
        val vpH = with(density) { maxHeight.toPx() }
        val baseScale = QueueLatticeMath.scaleForWidth(maxWidth.value)
        val curBaseScale by rememberUpdatedState(baseScale)
        val curVpW by rememberUpdatedState(vpW)
        val curVpH by rememberUpdatedState(vpH)
        val scale = (baseScale * userZoom).coerceIn(0.28f, 1.80f)

        // 丝滑锚点缩放动画：在每一帧以指数阻尼逼近目标倍率，并实时锁定鼠标光标/视口中心的世界坐标
        LaunchedEffect(targetUserZoom) {
            if (abs(targetUserZoom - userZoom) <= 0.0008f) return@LaunchedEffect
            var prevNs = withFrameNanos { it }
            while (abs(targetUserZoom - userZoom) > 0.0008f) {
                val nowNs = withFrameNanos { it }
                val dt = ((nowNs - prevNs).toFloat() / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                prevNs = nowNs

                val b = curBaseScale
                val oldScale = (b * userZoom).coerceIn(0.28f, 1.80f)
                val alpha = 1f - exp(-dt * 18f)
                val nextZoom = userZoom + (targetUserZoom - userZoom) * alpha
                val snappedZoom = if (abs(targetUserZoom - nextZoom) <= 0.0012f) targetUserZoom else nextZoom
                val newScale = (b * snappedZoom).coerceIn(0.28f, 1.80f)
                val wx = (zoomAnchorX - camX) / oldScale
                val wy = (zoomAnchorY - camY) / oldScale
                userZoom = snappedZoom
                camX = zoomAnchorX - wx * newScale
                camY = zoomAnchorY - wy * newScale
            }
        }

        fun applyZoom(nextTargetZoom: Float, anchorX: Float, anchorY: Float) {
            val clampedZoom = nextTargetZoom.coerceIn(0.45f, 2.20f)
            zoomAnchorX = anchorX
            zoomAnchorY = anchorY
            flightTarget = null
            velX = 0f
            velY = 0f
            targetUserZoom = clampedZoom
        }

        val expandedQueueIdx = remember(expandedKey, effectiveQueue.size) {
            val exp = expandedKey ?: return@remember -1
            if (effectiveQueue.isEmpty()) return@remember -1
            val geom = QueueLatticeMath.geometry(effectiveQueue.size)
            QueueLatticeMath.slotQueueIndex(exp.bc, exp.br, exp.slot, geom, effectiveQueue.size)
        }
        val expandAspect: Float? = remember(adaptTileToMv, mvBgFrame?.width, mvBgFrame?.height, expandedQueueIdx, playingQueueIdx) {
            val frame = mvBgFrame
            if (adaptTileToMv && frame != null && frame.width > 0 && frame.height > 0 && expandedQueueIdx == playingQueueIdx && playingQueueIdx >= 0) {
                frame.width.toFloat() / frame.height.toFloat()
            } else {
                null
            }
        }

        fun flyTo(key: QueueLatticeMath.InstanceKey, instant: Boolean) {
            val target = QueueLatticeMath.cameraToCenter(key, expandedKey, vpW, vpH, scale, expandAspect)
            velX = 0f
            velY = 0f
            if (instant) {
                flightTarget = null
                camX = target.first
                camY = target.second
            } else {
                flightTarget = target
            }
        }

        fun locateAndFocus(targetIdx: Int, instant: Boolean) {
            if (effectiveQueue.isEmpty()) return
            val key = QueueLatticeMath.locateNearestInstance(
                queueIndex = targetIdx.coerceAtLeast(0),
                totalEntries = effectiveQueue.size,
                camX = camX,
                camY = camY,
                viewportW = vpW,
                viewportH = vpH,
                scale = scale,
            ) ?: return
            expandedKey = key
            flyTo(key, instant)
        }

        // 宿主侧边栏展开/收起导致视口宽度或响应式基础缩放变化时，自动重新居中当前展开主砖
        // （不依赖 userZoom，避免手动缩放时打断光标锚点）
        LaunchedEffect(vpW.toInt(), baseScale) {
            val curExp = expandedKey
            if (curExp != null) {
                flyTo(curExp, instant = true)
            }
        }

        // MV 适配导致展开主砖按实际画面比例变形时，平滑重新居中
        LaunchedEffect(expandAspect) {
            val curExp = expandedKey
            if (curExp != null) {
                flyTo(curExp, instant = false)
            }
        }

        // 「仅 MV 发声」模式下官方 MV 播放结束，自动切换队列下一首
        LaunchedEffect(autoNextSignal) {
            if (autoNextSignal <= 0 || effectiveQueue.isEmpty()) return@LaunchedEffect
            val curIdx = playingQueueIdx.coerceAtLeast(0)
            val nextIdx = (curIdx + 1).mod(effectiveQueue.size)
            pausedHostForMv = false
            playSongsFromQueue(
                effectiveQueue,
                nextIdx,
                queueSource = queueSource,
                sourceLabel = DiscoverSession.activeQueueSourceLabel,
                sourceAction = DiscoverSession.activeQueueSourceAction,
            )
            locateAndFocus(nextIdx, instant = false)
        }

        LaunchedEffect(playingTrackId, effectiveQueue.size) {
            if (effectiveQueue.isEmpty()) return@LaunchedEffect
            val targetIdx = if (playingQueueIdx >= 0) playingQueueIdx else 0
            if (expandedKey == null) {
                locateAndFocus(targetIdx, instant = true)
                lastPlayingId = playingTrackId
            } else if (playingTrackId.isNotBlank() && playingTrackId != lastPlayingId) {
                lastPlayingId = playingTrackId
                locateAndFocus(targetIdx, instant = false)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .glassSource(railGlass)
                .clipToBounds()
                .background(
                    Brush.radialGradient(
                        colors = listOf(accent.copy(alpha = 0.16f), Color(0xFF070709)),
                    ),
                )
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = {
                            isDragging = true
                            flightTarget = null
                            velX = 0f
                            velY = 0f
                        },
                        onDragEnd = { isDragging = false },
                        onDragCancel = { isDragging = false },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            camX += dragAmount.x
                            camY += dragAmount.y
                            velX = dragAmount.x * 0.85f
                            velY = dragAmount.y * 0.85f
                        },
                    )
                }
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Scroll) {
                                val mod = event.keyboardModifiers
                                val change = event.changes.firstOrNull() ?: continue
                                if (mod.isCtrlPressed || mod.isMetaPressed) {
                                    val deltaY = change.scrollDelta.y
                                    if (deltaY != 0f) {
                                        val factor = if (deltaY < 0f) 1.12f else (1f / 1.12f)
                                        applyZoom(targetUserZoom * factor, change.position.x, change.position.y)
                                        change.consume()
                                    }
                                    continue
                                }
                                val scroll = change.scrollDelta
                                val dx = (if (mod.isShiftPressed) scroll.y else scroll.x) * 42f
                                val dy = (if (mod.isShiftPressed) 0f else scroll.y) * 42f
                                flightTarget = null
                                camX -= dx
                                camY -= dy
                                velX = -dx * 0.14f
                                velY = -dy * 0.14f
                                change.consume()
                            }
                        }
                    }
                },
        ) {
            if (effectiveQueue.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        BasicText(
                            text = if (loadingMore) "正在加载推荐歌曲…" else "队列为空，点击右侧 ＋ 添加歌曲",
                            style = TextStyle(color = c.muted, fontSize = 15.sp),
                        )
                        SaltButton(text = "返回发现页", onClick = onBack, primary = true)
                    }
                }
            } else {
                val visible = QueueLatticeMath.visibleInstances(
                    camX = camX,
                    camY = camY,
                    viewportW = vpW,
                    viewportH = vpH,
                    scale = scale,
                    totalEntries = effectiveQueue.size,
                    expanded = expandedKey,
                    expandAspect = expandAspect,
                )

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            translationX = camX
                            translationY = camY
                            scaleX = scale
                            scaleY = scale
                            transformOrigin = TransformOrigin(0f, 0f)
                        },
                ) {
                    visible.forEach { inst ->
                        val song = effectiveQueue[inst.queueIndex]
                        val isCurrent = inst.queueIndex == playingQueueIdx
                        androidx.compose.runtime.key(inst.key.id) {
                            val tileTakeover = isCurrent && inst.isExpanded && mvTakeoverActive
                            val tileMvActive = isCurrent && inst.isExpanded && mvBgFrame != null && mvActiveHash.isNotBlank()
                            val tileDanmaku = rememberMvDanmakuState(
                                mvHash = if (tileMvActive) mvActiveHash else "",
                                durationMs = if (mvDurationMs > 0L) mvDurationMs else (song.durationSec.toLong() * 1000L),
                                title = song.title,
                                enabled = tileMvActive && latticeDanmakuOn,
                            )
                            LatticePosterTile(
                                inst = inst,
                                song = song,
                                isCurrent = isCurrent,
                                isHostPlaying = if (tileTakeover) !mvTakeoverPaused else isHostPlaying,
                                positionMs = when {
                                    tileTakeover -> mvPositionMs
                                    isCurrent -> positionMs
                                    else -> 0L
                                },
                                durationOverrideMs = if (tileTakeover && mvDurationMs > 0L) mvDurationMs else 0L,
                                lyrics = if (isCurrent && inst.isExpanded) parsedLyrics else emptyList(),
                                lightsOut = lightsOut,
                                blurCoverBg = blurCoverBg,
                                mvFrame = if (isCurrent && inst.isExpanded) mvBgFrame else null,
                                mvDanmakuItems = if (tileMvActive && latticeDanmakuOn) tileDanmaku.items else emptyList(),
                                mvDanmakuOn = latticeDanmakuOn,
                                onToggleMvDanmaku = {
                                    val next = !latticeDanmakuOn
                                    latticeDanmakuOn = next
                                    cn.spw.kugou.lite.sidecar.Settings.setDanmakuEnabled(next)
                                },
                                isMvTakeover = tileTakeover,
                                hideLyricsOnMv = hideLyricsOnMv,
                                hideControls = hideControls,
                                hideControlsOnlyOnMv = hideControlsOnlyOnMv,
                                accent = accent,
                                onSingleClick = {
                                    if (!inst.isExpanded) {
                                        expandedKey = inst.key
                                        flyTo(inst.key, instant = false)
                                    } else if (tileTakeover) {
                                        mvTakeoverPaused = !mvTakeoverPaused
                                    }
                                },
                                onDoubleClick = {
                                    pausedHostForMv = false
                                    expandedKey = inst.key
                                    playSongsFromQueue(
                                        effectiveQueue,
                                        inst.queueIndex,
                                        queueSource = queueSource,
                                        sourceLabel = DiscoverSession.activeQueueSourceLabel,
                                        sourceAction = DiscoverSession.activeQueueSourceAction,
                                    )
                                    flyTo(inst.key, instant = false)
                                },
                                onPrev = {
                                    pausedHostForMv = false
                                    val prevIdx = (inst.queueIndex - 1 + effectiveQueue.size).mod(effectiveQueue.size)
                                    playSongsFromQueue(
                                        effectiveQueue,
                                        prevIdx,
                                        queueSource = queueSource,
                                        sourceLabel = DiscoverSession.activeQueueSourceLabel,
                                        sourceAction = DiscoverSession.activeQueueSourceAction,
                                    )
                                    locateAndFocus(prevIdx, instant = false)
                                },
                                onNext = {
                                    pausedHostForMv = false
                                    val nextIdx = (inst.queueIndex + 1).mod(effectiveQueue.size)
                                    playSongsFromQueue(
                                        effectiveQueue,
                                        nextIdx,
                                        queueSource = queueSource,
                                        sourceLabel = DiscoverSession.activeQueueSourceLabel,
                                        sourceAction = DiscoverSession.activeQueueSourceAction,
                                    )
                                    locateAndFocus(nextIdx, instant = false)
                                },
                                onTogglePlay = {
                                    if (tileTakeover) {
                                        mvTakeoverPaused = !mvTakeoverPaused
                                    } else if (isCurrent && isHostPlaying) {
                                        PlaybackBridge.pauseForMv()
                                    } else if (isCurrent) {
                                        PlaybackBridge.resumeAfterMv()
                                    } else {
                                        pausedHostForMv = false
                                        playSongsFromQueue(
                                            effectiveQueue,
                                            inst.queueIndex,
                                            queueSource = queueSource,
                                            sourceLabel = DiscoverSession.activeQueueSourceLabel,
                                            sourceAction = DiscoverSession.activeQueueSourceAction,
                                        )
                                    }
                                },
                                onSeek = if (tileTakeover) { targetMs -> mvSeekRequestMs = targetMs } else null,
                                onCollapse = { expandedKey = null },
                            )
                        }
                    }
                }
            }
        }

        // 右侧极窄实时毛玻璃悬浮栏（仅 FM / 刷歌推荐模式显示「＋」补充新歌按钮）
        val railItems = buildList {
            add(
                HubRailItem(
                    label = "返回",
                    icon = LatticeBackIcon,
                    selected = false,
                    isAction = true,
                    onClick = onBack,
                ),
            )
            add(
                HubRailItem(
                    label = "定位",
                    icon = LatticeLocateIcon,
                    selected = false,
                    isAction = true,
                    onClick = { locateAndFocus(if (playingQueueIdx >= 0) playingQueueIdx else 0, instant = false) },
                ),
            )
            add(
                HubRailItem(
                    label = "关灯",
                    icon = LatticeMoonIcon,
                    selected = lightsOut,
                    isAction = true,
                    onClick = { lightsOut = !lightsOut },
                ),
            )
            if (canReplenish) {
                add(
                    HubRailItem(
                        label = "添加",
                        icon = HubAddIcon,
                        selected = loadingMore,
                        isAction = true,
                        onClick = { fetchMoreIntoWall(targetMin = effectiveQueue.size + 25) },
                    ),
                )
            }
            add(
                HubRailItem(
                    label = "下一首",
                    icon = LatticeNextIcon,
                    isAction = true,
                    onClick = {
                        if (effectiveQueue.isNotEmpty()) {
                            val nextIdx = (playingQueueIdx + 1).mod(effectiveQueue.size)
                            playSongsFromQueue(
                                effectiveQueue,
                                nextIdx,
                                queueSource = queueSource,
                                sourceLabel = DiscoverSession.activeQueueSourceLabel,
                                sourceAction = DiscoverSession.activeQueueSourceAction,
                            )
                            locateAndFocus(nextIdx, instant = false)
                        }
                    },
                ),
            )
            add(
                HubRailItem(
                    label = "设置",
                    icon = LatticeSettingsIcon,
                    selected = showSettingsPopover,
                    isAction = true,
                    onClick = { showSettingsPopover = !showSettingsPopover },
                ),
            )
        }
        // 右侧竖向布局：上方 FloatingRightRail，下方间距 10dp 独立停靠的毛玻璃缩放小面板（两枚等宽 42dp 胶囊自然对齐）
        val zoomPanelShape = RoundedCornerShape(21.dp)
        val zoomFraction = ((userZoom - 0.45f) / (2.20f - 0.45f)).coerceIn(0f, 1f)
        Column(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FloatingRightRail(
                items = railItems,
                ownerKey = "queue-lattice",
                glassSource = railGlass,
            )

            Column(
                modifier = Modifier
                    .width(42.dp)
                    .glass(source = railGlass, shape = zoomPanelShape, effect = SaltTheme.glassEffect)
                    .clip(zoomPanelShape)
                    .border(1.dp, Color.White.copy(alpha = if (c.isDark) 0.16f else 0.36f), zoomPanelShape)
                    .padding(vertical = 6.dp, horizontal = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable { applyZoom(targetUserZoom * 1.18f, curVpW / 2f, curVpH / 2f) },
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText("+", style = TextStyle(color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold))
                }
                // 细长竖向缩放刻度条（从底部向上按当前倍率填充）
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height(48.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.18f)),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        modifier = Modifier
                            .width(4.dp)
                            .height((48f * zoomFraction).dp.coerceAtLeast(4.dp))
                            .clip(RoundedCornerShape(999.dp))
                            .background(accent),
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { applyZoom(1f, curVpW / 2f, curVpH / 2f) }
                        .padding(horizontal = 1.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "${(userZoom * 100f).roundToInt()}%",
                        style = TextStyle(
                            color = Color.White.copy(alpha = 0.90f),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 1,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable { applyZoom(targetUserZoom / 1.18f, curVpW / 2f, curVpH / 2f) },
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText("−", style = TextStyle(color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold))
                }
            }
        }

        // 右侧设置小浮窗（停靠在悬浮栏左侧，实时生效不遮挡拖拽漫游）
        AnimatedVisibility(
            visible = showSettingsPopover,
            enter = fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.94f),
            exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.94f),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 64.dp),
        ) {
            val popoverShape = RoundedCornerShape(18.dp)
            Column(
                modifier = Modifier
                    .width(276.dp)
                    .heightIn(max = 520.dp)
                    .glass(source = railGlass, shape = popoverShape, effect = SaltTheme.glassEffect)
                    .clip(popoverShape)
                    .background(Color(0xC20E1018))
                    .border(1.dp, Color.White.copy(alpha = if (c.isDark) 0.18f else 0.36f), popoverShape)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    BasicText(
                        text = "拼接墙显示设置",
                        style = TextStyle(
                            color = Color.White,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.10f))
                            .clickable { showSettingsPopover = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        KugouIcon(LatticeCloseIcon, size = 13.dp, tint = Color.White.copy(alpha = 0.88f))
                    }
                }

                LatticeSettingSectionTitle("背景与视觉")
                LatticeSettingToggleRow(
                    title = "歌词背景模糊",
                    subtitle = "展开卡片封面启用高斯模糊",
                    checked = blurCoverBg,
                    onCheckedChange = { DiscoverSession.latticeBlurCoverBg = it },
                )
                LatticeSettingToggleRow(
                    title = "关灯模式",
                    subtitle = "压暗周围未展开的专辑封面",
                    checked = lightsOut,
                    onCheckedChange = { lightsOut = it },
                )

                LatticeSettingSectionTitle("官方 MV 背景")
                LatticeSettingToggleRow(
                    title = "背景显示官方 MV",
                    subtitle = if (mvBgEnabled && !mvBgStatus.isNullOrBlank()) mvBgStatus!! else "仅官方 MV，静音同步播放",
                    checked = mvBgEnabled,
                    onCheckedChange = { DiscoverSession.latticeMvBgEnabled = it },
                )
                LatticeSettingToggleRow(
                    title = "MV 时隐藏歌词",
                    subtitle = "背景播放官方 MV 时隐藏中央歌词",
                    checked = hideLyricsOnMv,
                    enabled = mvBgEnabled,
                    onCheckedChange = { DiscoverSession.latticeHideLyricsOnMv = it },
                )
                LatticeSettingToggleRow(
                    title = "磁贴自动适配 MV 大小",
                    subtitle = "按官方 MV 画面比例自动缩放展开磁贴",
                    checked = adaptTileToMv,
                    enabled = mvBgEnabled,
                    onCheckedChange = { DiscoverSession.latticeAdaptTileToMv = it },
                )
                LatticeSettingToggleRow(
                    title = "仅 MV 发声（MV 接管播放）",
                    subtitle = "暂停宿主音频由 MV 发声，250ms 淡入淡出，播完自动下一首",
                    checked = mvAudioTakeover,
                    enabled = mvBgEnabled,
                    onCheckedChange = { DiscoverSession.latticeMvAudioTakeover = it },
                )
                LatticeVolumeBalanceRow(
                    balance = mvVolumeBalance,
                    actualVolumePercent = computeMvTargetVolume(mvVolumeBalance),
                    enabled = mvBgEnabled && mvAudioTakeover,
                    accent = accent,
                    onChange = { DiscoverSession.latticeMvVolumeBalance = it },
                )

                LatticeSettingSectionTitle("磁贴操控")
                LatticeSettingToggleRow(
                    title = "隐藏磁贴播放操控栏",
                    subtitle = "隐藏展开磁贴底部的切歌与进度条",
                    checked = hideControls,
                    onCheckedChange = { DiscoverSession.latticeHideControls = it },
                )
                LatticeSettingToggleRow(
                    title = "仅在显示官方 MV 时启用",
                    subtitle = "仅在背景播放官方 MV 时隐藏操控栏",
                    checked = hideControlsOnlyOnMv,
                    enabled = hideControls,
                    onCheckedChange = { DiscoverSession.latticeHideControlsOnlyOnMv = it },
                )
            }
        }

        // 顶部居中状态提示条 + 自研静默追加缓冲条（替代宿主反复弹出的「队列末尾」提示）
        val animBufProg by animateFloatAsState(
            targetValue = bufferProgress.coerceIn(0f, 1f),
            animationSpec = tween(220),
            label = "latticeBufProg",
        )
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 60.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0xDC0B0D14))
                .border(1.dp, Color.White.copy(alpha = 0.20f), RoundedCornerShape(999.dp)),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val statusText = when {
                bufferNotice != null -> "拼接墙 · ${bufferNotice} · 共 ${effectiveQueue.size} 首"
                loadingMore -> "拼接墙 · 正在静默补充队列…"
                else -> "拼接墙 · ${effectiveQueue.size} 首 · 拖拽/滚轮漫游 · Ctrl+滚轮缩放"
            }
            BasicText(
                text = statusText,
                style = TextStyle(color = Color.White.copy(alpha = 0.88f), fontSize = 11.sp),
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
            AnimatedVisibility(
                visible = loadingMore || bufferNotice != null,
                enter = fadeIn(tween(140)),
                exit = fadeOut(tween(240)),
            ) {
                Box(
                    modifier = Modifier
                        .width(180.dp)
                        .padding(bottom = 3.dp)
                        .height(2.5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.16f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(animBufProg)
                            .height(2.5.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(accent),
                    )
                }
            }
        }
    }
}

/**
 * 从左到右的「隐形光条」像素级逐字扫光渲染。
 *
 * 使用离屏合成（[CompositingStrategy.Offscreen]）+ `BlendMode.DstIn`：
 * 按音节真实时间戳算出已唱字符偏移 [litChars]，再借助 `TextLayoutResult` 对每一行独立生成
 * 柔和水平渐变遮罩（已唱区域 alpha=1.0，光条羽化区 1.0→0.32，未唱区域 0.32），支持多行无缝衔接。
 */
@Composable
private fun KaraokeSweepText(
    text: String,
    words: List<LatticeWord>,
    positionMs: Long,
    style: TextStyle,
    maxLines: Int = 2,
) {
    var layout by remember(text) { mutableStateOf<TextLayoutResult?>(null) }

    // 按音节真实起止时间计算当前连续「已照亮字符数」（支持长音、停顿与连读）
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LatticeSettingSectionTitle(title: String) {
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
private fun LatticeSettingToggleRow(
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
private fun LatticeVolumeBalanceRow(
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
            // 100% 原音倍率参考刻度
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
private fun LatticePosterTile(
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
    // 当重启恢复的队列歌曲暂无封面时，按歌名哈希生成低饱和协调渐变底，避免一片死黑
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
            // 使用 wrapContentSize(TopStart, unbounded = true) + size：防止宿主侧边栏展开压缩视口时，
            // Compose 把 808x808 主砖钳制缩小，同时避免 requiredSize 超出父容器后自动居中导致左上偏移、右下留黑缝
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
        // 背景图层：开启官方 MV 且视频帧就绪时优先播放静音官方 MV；否则展示高清封面（展开态支持 GPU 高斯模糊）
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

        // 定向渐暗遮罩（官方 MV 模式放轻中间暗度保留画面观感；歌词模式加强对比度）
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

        // 左上角锐利序号徽标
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
            // 仅 MV 舞台叠加滚动弹幕（不含歌曲弹幕）
            if (showingMv && mvDanmakuOn && mvDanmakuItems.isNotEmpty()) {
                DanmakuOverlay(
                    items = mvDanmakuItems,
                    positionMs = { positionMs },
                    enabled = true,
                    modifier = Modifier.fillMaxSize().padding(top = 64.dp, bottom = 104.dp),
                )
            }

            // 右上角：MV 弹幕开关 + 收藏 + 收起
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

            // MV 接管暂停态轻量中央视觉反馈（隐藏操控栏时一目了然，单击磁贴即可恢复播放）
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

                // 中央实时同步歌词区（官方 MV 背景生效且勾选「MV 时隐藏歌词」时让出中央画面）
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

                // 底部实时播控条（支持点击与拖拽跳转进度；可按设置隐藏或仅在官方 MV 时隐藏）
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
                    // 扩大垂直热区至 24dp，拖拽时消费事件避免连带拖动背后拼接墙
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
                        text = if (isCurrent) "${formatMs(displayPosMs)} / ${song.durationText}" else song.durationText,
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
