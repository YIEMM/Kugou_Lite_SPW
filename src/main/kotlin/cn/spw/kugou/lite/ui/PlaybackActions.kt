package cn.spw.kugou.lite.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.PlaybackBridge
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 当前宿主播放队列的来源分类（用于拼接墙严格跟随来源补充新歌）。 */
internal enum class ActiveQueueSource {
    PersonalFm,
    Discover,
    Other,
}

/** 点歌代号：连点切歌时，旧点歌任务即使在网络回调临界点也绝不覆盖新选中的歌曲。 */
private val playPickGen = java.util.concurrent.atomic.AtomicLong(0L)

private val HeartFilledIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "HeartFilled",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser()
            .parsePathString("M12 21.35l-1.45-1.32C5.4 15.36 2 12.28 2 8.5 2 5.42 4.42 3 7.5 3c1.74 0 3.41.81 4.5 2.09C13.09 3.81 14.76 3 16.5 3 19.58 3 22 5.42 22 8.5c0 3.78-3.4 6.86-8.55 11.54L12 21.35z")
            .toNodes(),
        fill = SolidColor(Color.White),
    ).build()
}

private val HeartOutlineIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "HeartOutline",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser()
            .parsePathString("M12 20.5l-1.35-1.23C5.8 14.88 2.5 11.9 2.5 8.5 2.5 5.85 4.6 3.75 7.25 3.75c1.55 0 3.05.72 4.02 1.86l.73.85.73-.85c.97-1.14 2.47-1.86 4.02-1.86 2.65 0 4.75 2.1 4.75 4.75 0 3.4-3.3 6.38-8.15 10.77L12 20.5z")
            .toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 1.9f,
        strokeLineJoin = StrokeJoin.Round,
        strokeLineCap = StrokeCap.Round,
    ).build()
}

/**
 * 通用的「从列表点歌」流程，供所有页面共用。
 *
 * 取流 → 下载到本地缓存（含封面/歌词）→ 建立整条播放队列 → 播放
 */
internal fun playSongsFromQueue(
    queue: List<Song>,
    index: Int,
    needMore: (() -> Unit)? = null,
    onUnplayable: ((Song, String) -> Unit)? = null,
    queueSource: ActiveQueueSource = ActiveQueueSource.Other,
    sourceLabel: String? = null,
    sourceAction: (() -> Unit)? = null,
) {
    val song = queue.getOrNull(index) ?: return
    NowPlayingUiState.rememberPlayed(song)
    DiscoverSession.activeQueueSource = queueSource
    DiscoverSession.activeQueueSourceLabel = when {
        !sourceLabel.isNullOrBlank() -> sourceLabel.trim()
        queueSource == ActiveQueueSource.PersonalFm -> "私人 FM"
        queueSource == ActiveQueueSource.Discover -> "刷歌推荐"
        else -> ""
    }
    DiscoverSession.activeQueueSourceAction = sourceAction

    val pickKey = queue.size.toString() + ":" + (queue.firstOrNull()?.hash ?: "") +
        ":" + (queue.lastOrNull()?.hash ?: "") + ":" + index
    if (!PickGuard.shouldProceed(pickKey)) {
        Diag.info("[page] 忽略重复点歌回调：「${song.title}」（防抖窗口内）")
        return
    }
    Diag.info("[page] 点歌「${song.title}」- ${song.singer}（${index + 1}/${queue.size}）")
    val pickedTrackId = cn.spw.kugou.lite.sidecar.trackIdOf(song)
    val myPickGen = playPickGen.incrementAndGet()
    cn.spw.kugou.lite.host.PlaybackNoticeBar.clear()
    cn.spw.kugou.lite.host.BufferIndicator.beginPicked(pickedTrackId)
    ApiExec.runInteractive(
        scope = "play:pick",
        cancelPreviousInScope = true,
        interruptBackground = true,
        onResult = { result ->
            if (playPickGen.get() != myPickGen) return@runInteractive
            result.onFailure {
                Diag.warn("[page] 播放流程异常：${it.message}")
                cn.spw.kugou.lite.host.BufferIndicator.clear()
            }
        },
        isStale = { playPickGen.get() != myPickGen },
    ) {
        try {
            val stream = KugouApi.streamUrl(song)
            if (playPickGen.get() != myPickGen) return@runInteractive
            if (stream == null) {
                val reason = KugouApi.lastError ?: "未知原因"
                Diag.warn("[page] 取流失败：$reason")

                val cached = AudioCache.localFileOrNull(song)
                if (cached != null) {
                    Diag.info("[page] 取流失败但命中本地缓存，直接播放「${song.title}」")
                    TrackWatcher.duringPick(pickedTrackId) {
                        val okLocal = PlaybackBridge.playQueue(
                            queue, index, { s -> KugouApi.streamUrl(s) }, cached,
                        )
                        if (!okLocal) {
                            PlaybackBridge.play(
                                song,
                                cn.spw.kugou.lite.sidecar.StreamInfo(
                                    url = "",
                                    backupUrls = emptyList(),
                                    bitRate = 0,
                                    fileSize = 0,
                                    extName = "mp3",
                                    durationSec = 0,
                                ),
                                cached,
                            )
                        }
                        TrackWatcher.updateQueue(queue, index, needMore)
                        TrackWatcher.start()
                    }
                    return@runInteractive
                }

                val isRisk = KugouApi.lastRiskControl
                val isLogin = KugouApi.lastNeedsLogin
                val riskEventId = KugouApi.lastRiskEventId
                val kind = classifyPlayFailure(reason, riskControl = isRisk, needsLogin = isLogin)
                val retryPick: () -> Unit = {
                    playSongsFromQueue(
                        queue = queue,
                        index = index,
                        needMore = needMore,
                        onUnplayable = onUnplayable,
                        sourceLabel = sourceLabel,
                        sourceAction = sourceAction,
                        queueSource = queueSource,
                    )
                }
                when (kind) {
                    PlayFailureKind.RiskControl -> {
                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                            text = "触发酷狗安全验证（20028），验证后可播放「${song.title}」",
                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                            actionLabel = "立即验证",
                            onAction = {
                                SecurityVerifyState.open(
                                    eventId = riskEventId,
                                    songTitle = song.title,
                                    onVerifiedRetry = retryPick,
                                )
                            },
                        )
                        SecurityVerifyState.open(
                            eventId = riskEventId,
                            songTitle = song.title,
                            onVerifiedRetry = retryPick,
                        )
                    }
                    PlayFailureKind.LoginExpired -> {
                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                            text = "登录已失效，请重新登录后播放",
                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Accent,
                            actionLabel = "去登录",
                            onAction = { PageNav.go(KugouLiteTab.Login) },
                        )
                    }
                    PlayFailureKind.Transient -> {
                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                            text = "暂时无法播放「${song.title}」：$reason",
                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                        )
                    }
                    PlayFailureKind.NoCopyright -> {
                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                            text = "「${song.title}」暂无版权或受权限限制（$reason）",
                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                        )
                    }
                }
                onUnplayable?.invoke(song, reason)
                return@runInteractive
            }

            val lrc = runCatching {
                KugouApi.lyricByHash(KugouApi.lyricKeyFor(song.hash, song.albumAudioId), song.title, song.singer)
            }.getOrNull()
            cn.spw.kugou.lite.host.LyricsRegistry.put(
                cn.spw.kugou.lite.sidecar.trackIdOf(song),
                lrc,
            )
            val local = AudioCache.ensureLocal(song, stream, lrc) { fraction ->
                cn.spw.kugou.lite.host.BufferIndicator.download(pickedTrackId, fraction)
            }
            if (local == null) {
                Diag.warn(
                    "[page] 本地缓存失败，回退 HTTP 直链「${song.title}」：" +
                        "CDN 直链有时效/防盗链，宿主播放失败会静默跳歌；" +
                        "若复现请对照 [cache] 全部地址下载失败 / 等待并发下载超时",
                )
            }

            if (playPickGen.get() != myPickGen) return@runInteractive
            TrackWatcher.duringPick(pickedTrackId) {
                val ok = PlaybackBridge.playQueue(queue, index, { s -> KugouApi.streamUrl(s) }, local)
                if (!ok) {
                    Diag.warn("[page] 建立队列失败，回退单曲播放")
                    PlaybackBridge.play(song, stream, local)
                }
                TrackWatcher.updateQueue(queue, index, needMore)
                TrackWatcher.start()
            }
        } finally {
            if (playPickGen.get() == myPickGen) {
                cn.spw.kugou.lite.host.BufferIndicator.end(pickedTrackId)
            }
        }
    }
}

/** 收藏按钮：点击 = 喜欢，长按 = 加入歌单。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FavoriteButton(song: Song) {
    var favorited by remember(song.hash) { mutableStateOf(false) }
    var busy by remember(song.hash) { mutableStateOf(false) }
    var pickerVisible by remember(song.hash) { mutableStateOf(false) }

    LaunchedEffect(song.hash, FavoriteUiSync.version) {
        if (!AuthStore.isLoggedIn) return@LaunchedEffect
        favorited = withContext(Dispatchers.IO) {
            runCatching { KugouApi.isFavorite(song) }.getOrDefault(false)
        }
    }

    if (pickerVisible) {
        PlaylistPickerSheet(
            visible = pickerVisible,
            song = song,
            onDismiss = { pickerVisible = false },
        )
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .padding(start = 6.dp)
            .size(28.dp)
            .clip(CircleShape)
            .combinedClickable(
                enabled = !busy,
                onLongClick = {
                    if (!AuthStore.isLoggedIn) {
                        Diag.warn("[ui] 加入歌单需要先登录酷狗账号")
                        return@combinedClickable
                    }
                    pickerVisible = true
                },
                onClick = {
                    if (!AuthStore.isLoggedIn) {
                        Diag.warn("[ui] 收藏需要先登录酷狗账号")
                        return@combinedClickable
                    }
                    busy = true
                    ApiExec.runInteractive(scope = "user:favorite", onResult = { r ->
                        busy = false
                        r.onSuccess { ok ->
                            if (ok) {
                                favorited = !favorited
                            } else {
                                Diag.warn("[ui] 收藏失败：${KugouApi.lastError ?: "未知原因"}")
                            }
                        }
                        r.onFailure { busy = false }
                    }) {
                        if (favorited) {
                            KugouApi.removeFromFavorites(song)
                        } else {
                            KugouApi.addToFavorites(song)
                        }
                    }
                },
            ),
    ) {
        KugouIcon(
            vector = if (favorited) HeartFilledIcon else HeartOutlineIcon,
            size = 16.dp,
            tint = when {
                busy -> KugouTheme.colors.faint.copy(alpha = 0.5f)
                favorited -> KugouTheme.colors.favorite
                else -> KugouTheme.colors.muted
            },
        )
    }
}

/** 列表行（纯展示，可选点击）。 */
@Composable
internal fun ListRow(
    title: String,
    subtitle: String,
    onClick: (() -> Unit)? = null,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .let { if (onClick != null) it.clickable { onClick() } else it }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text3(text = title, color = KugouTheme.colors.text)
        if (subtitle.isNotBlank()) {
            Text3(
                text = subtitle,
                color = KugouTheme.colors.muted,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}
