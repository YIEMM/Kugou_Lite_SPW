package cn.spw.kugou.lite.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.PointerMatcher
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.onClick
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.host.PlaybackBridge
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.NativeBridge
import cn.spw.kugou.lite.sidecar.PersonalFm
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.SpectrumEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 动态真实频谱 Hero 音乐卡片（参考 `fm.html` + 真实 WASAPI 环回 FFT）。
 *
 * - 当插件正在播放歌曲时自动进入「正在播放」模式（仍可手动切回「私人 FM」）
 * - 背景采用真实 FFT 频谱（经 [SpectrumEngine] + [NativeBridge.spectrumCaptureTake]），
 *   不可用时安全降级为极低存在感的呼吸条
 * - 连续点击歌曲名 3 次触发搜索该曲；点击作者打开歌手页；点击专辑打开专辑页
 * - 右键弹出宿主原生 [SaltPopupMenu]（播放/暂停、下一首、MV、评论区、查看歌手/专辑、搜索等）
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FmHeroWaveCard(
    state: Async<List<Song>>,
    stationIndex: Int,
    onPlay: (List<Song>, Int) -> Unit,
    onSwitchStation: (Int) -> Unit,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit = {},
) {
    val c = KugouTheme.colors
    val stationLabel = PersonalFm.stations.getOrElse(stationIndex) { PersonalFm.stations[0] }.label

    // 轮询宿主当前播放状态（每 700ms 检查一次）
    var queueSnapshot by remember { mutableStateOf(emptyList<Song>()) }
    var playingTrackId by remember { mutableStateOf("") }
    var isHostPlaying by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            queueSnapshot = runCatching { TrackWatcher.snapshot() }.getOrDefault(emptyList())
            playingTrackId = runCatching { TrackWatcher.currentTrackId() }.getOrDefault("")
            isHostPlaying = runCatching { PlaybackBridge.isHostPlaying() }.getOrDefault(false) == true
            delay(700L)
        }
    }

    val fmSongs = (state as? Async.Success)?.value.orEmpty()
    var fmCursor by remember { mutableStateOf(0) }
    val safeFmIndex = if (fmSongs.isNotEmpty()) fmCursor.coerceIn(0, fmSongs.lastIndex) else 0
    val nextFmIndex = if (fmSongs.isNotEmpty()) (safeFmIndex + 1).mod(fmSongs.size) else 0

    // 随着播放自动同步私人 FM 卡片显示的当前曲目；提前保持队列余量 ≥ 5 首，不在最后一个才续拉。
    LaunchedEffect(playingTrackId, fmSongs.size) {
        if (playingTrackId.isNotBlank() && fmSongs.isNotEmpty()) {
            val matched = fmSongs.indexOfTrackId(playingTrackId)
            if (matched >= 0) {
                fmCursor = matched
            }
        }
        if (fmSongs.isNotEmpty() && fmSongs.size - safeFmIndex <= 5) {
            onLoadMore()
        }
    }

    // 在宿主队列中找到当前播放曲目
    val currentQueueIndex = remember(queueSnapshot, playingTrackId) {
        queueSnapshot.indexOfTrackId(playingTrackId)
    }
    val hasActiveSong = currentQueueIndex >= 0
    // 正在通过本插件播放歌曲时，自动默认进入「正在播放」模式
    var showNowPlaying by remember { mutableStateOf(hasActiveSong) }
    LaunchedEffect(hasActiveSong) {
        if (hasActiveSong) showNowPlaying = true
    }
    val activeViewIsNowPlaying = showNowPlaying && hasActiveSong

    val displaySong: Song? = if (activeViewIsNowPlaying) {
        queueSnapshot.getOrNull(currentQueueIndex)
    } else {
        fmSongs.getOrNull(safeFmIndex)
    }
    val nextSong: Song? = if (activeViewIsNowPlaying) {
        if (queueSnapshot.size > 1) queueSnapshot.getOrNull((currentQueueIndex + 1).mod(queueSnapshot.size)) else null
    } else if (fmSongs.size > 1) {
        fmSongs.getOrNull(nextFmIndex)
    } else {
        null
    }

    // 当前曲目封面（优先同步读取 RestoredCoverCache 已预缓存的回补地址，切歌首帧 0ms 命中不闪白）
    var displayFallbackUrl by remember(displaySong?.hash, displaySong?.title, displaySong?.singer) {
        mutableStateOf(displaySong?.let { RestoredCoverCache.getCached(it) })
    }
    val displayDirectUrl = displaySong?.coverUrl(240)
    LaunchedEffect(displaySong?.hash, displaySong?.title, displaySong?.singer, displayDirectUrl) {
        if (displayDirectUrl.isNullOrBlank() && displaySong != null && displaySong.title.isNotBlank()) {
            if (displayFallbackUrl.isNullOrBlank()) {
                displayFallbackUrl = RestoredCoverCache.resolve(displaySong)
            }
        }
    }
    val displayCoverUrl = displayDirectUrl ?: displayFallbackUrl

    // 下一首（+1）封面（统一 240px，直接走 RecognizeCardBgCache 供右下角缩略图复用，避免 CoverBox 二次拉取闪白）
    var nextFallbackUrl by remember(nextSong?.hash, nextSong?.title, nextSong?.singer) {
        mutableStateOf(nextSong?.let { RestoredCoverCache.getCached(it) })
    }
    val nextDirectUrl = nextSong?.coverUrl(240)
    LaunchedEffect(nextSong?.hash, nextSong?.title, nextSong?.singer, nextDirectUrl) {
        if (nextDirectUrl.isNullOrBlank() && nextSong != null && nextSong.title.isNotBlank()) {
            if (nextFallbackUrl.isNullOrBlank()) {
                nextFallbackUrl = RestoredCoverCache.resolve(nextSong)
            }
        }
    }
    val nextCoverUrl = nextDirectUrl ?: nextFallbackUrl

    // 复用 C++ JNI 封面主色提取（零重复下载）；+1 同步走同一缓存供右下角缩略图直接渲染
    val cardImgs = rememberRecognizeCardImages(displayCoverUrl)
    val nextCardImgs = rememberRecognizeCardImages(nextCoverUrl)

    // 后台顺序预缓存队列后续 +2/+3 首封面到 RestoredCoverCache + RecognizeCardBgCache（+1 已由 nextCardImgs 立即预热）
    val aheadPrefetchSongs = remember(
        activeViewIsNowPlaying,
        currentQueueIndex,
        queueSnapshot,
        safeFmIndex,
        fmSongs,
    ) {
        val sourceList = if (activeViewIsNowPlaying) queueSnapshot else fmSongs
        val curIdx = if (activeViewIsNowPlaying) currentQueueIndex else safeFmIndex
        if (sourceList.size <= 2 || curIdx !in sourceList.indices) {
            emptyList()
        } else {
            val maxAhead = minOf(3, sourceList.size - 1)
            (2..maxAhead)
                .map { offset -> sourceList[(curIdx + offset).mod(sourceList.size)] }
                .distinctBy { it.hash.ifBlank { "${it.title}|${it.singer}" } }
        }
    }
    val aheadPrefetchKeys = remember(aheadPrefetchSongs) {
        aheadPrefetchSongs.map { it.hash.ifBlank { "${it.title}|${it.singer}" } }
    }
    LaunchedEffect(aheadPrefetchKeys) {
        if (aheadPrefetchSongs.isEmpty()) return@LaunchedEffect
        // 轻微让路给当前曲目与 +1 下一首，避免抢占首屏解码/网络带宽
        delay(120L)
        for (song in aheadPrefetchSongs) {
            val direct = song.coverUrl(240)
            val url = if (!direct.isNullOrBlank()) {
                direct
            } else if (song.title.isNotBlank()) {
                RestoredCoverCache.resolve(song)
            } else {
                null
            }
            if (!url.isNullOrBlank() && RecognizeCardBgCache.get(url) == null) {
                withContext(Dispatchers.IO) { runCatching { RecognizeCardBgCache.loadPair(url) } }
            }
        }
    }
    val accentPrimary by animateColorAsState(
        targetValue = cardImgs?.dominantColor?.takeIf { it != Color.Unspecified } ?: c.accent,
        animationSpec = tween(600),
        label = "fmAccent1",
    )
    // 副色直接从封面主色做色相微偏（+26°）生成同系谐波色，不再硬用宿主蓝色，避免暖色封面右侧泛蓝。
    val derivedSecondary = remember(cardImgs?.dominantColor, c.accent) {
        val base = cardImgs?.dominantColor?.takeIf { it != Color.Unspecified } ?: c.accent
        shiftHue(base, 26f)
    }
    val accentSecondary by animateColorAsState(
        targetValue = derivedSecondary,
        animationSpec = tween(600),
        label = "fmAccent2",
    )

    // 真实 FFT 频谱采集与平滑
    val spectrumBars = rememberRealSpectrumBars(active = isHostPlaying || hasActiveSong)

    // 右键菜单与评论弹层状态
    var menuExpanded by remember { mutableStateOf(false) }
    var commentsSong by remember { mutableStateOf<Song?>(null) }
    // 当前展示歌曲的 MV 信息：无 MV 时隐藏右键「播放 MV」与卡片 MV 按钮
    var displayMvInfo by remember(displaySong?.albumAudioId, displaySong?.hash) {
        mutableStateOf(displaySong?.let { cn.spw.kugou.lite.sidecar.MvApi.cachedInfo(it) })
    }
    LaunchedEffect(displaySong?.albumAudioId, displaySong?.hash) {
        val song = displaySong ?: return@LaunchedEffect
        if (cn.spw.kugou.lite.sidecar.MvApi.hasCachedMv(song) == null) {
            val fetched = withContext(Dispatchers.IO) { cn.spw.kugou.lite.sidecar.MvApi.info(song) }
            if (displaySong.albumAudioId == song.albumAudioId && displaySong.hash == song.hash) {
                displayMvInfo = fetched
            }
        }
    }
    // 连续点击歌名 3 次触发搜索
    val titleTapTimes = remember(displaySong?.hash) { ArrayList<Long>(4) }

    fun openSongSearch(song: Song) {
        SearchPrefill.keyword = song.title
        PageNav.go(KugouLiteTab.Search)
    }

    fun openSongArtist(song: Song): Boolean {
        val ref = song.artists.firstOrNull { it.id.isNotBlank() }
        val artistId = ref?.id ?: song.artistIds.firstOrNull { it.isNotBlank() }.orEmpty()
        val artistName = ref?.name?.ifBlank { song.singer } ?: song.singer
        if (artistId.isBlank()) return false
        PageNav.openArtist(artistId, artistName)
        return true
    }

    fun openSongAlbum(song: Song): Boolean {
        val albumId = song.albumId
        val albumName = song.albumName.orEmpty()
        if (albumId.isBlank()) return false
        PageNav.openAlbum(albumId, albumName.ifBlank { "专辑" })
        return true
    }

    val outerCornerDp = LocalSaltCardCornerDp.current ?: cn.spw.kugou.lite.sidecar.DiscoverConfig.DEFAULT_CARD_CORNER_DP
    val cardShape = RoundedCornerShape(outerCornerDp.dp)
    val mainCoverCornerDp = (outerCornerDp * 0.65f).toInt().coerceIn(4, 14)
    val nextCoverCornerDp = (outerCornerDp * 0.45f).toInt().coerceIn(3, 10)
    val baseBg = if (c.isDark) Color(0xFF141720) else Color(0xFFF3F5F9)
    val ambientBrush = Brush.linearGradient(
        colors = listOf(
            accentPrimary.copy(alpha = if (c.isDark) 0.22f else 0.12f),
            baseBg.copy(alpha = 0.94f),
            accentSecondary.copy(alpha = if (c.isDark) 0.16f else 0.08f),
        ),
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .shadow(
                elevation = if (c.isDark) 14.dp else 6.dp,
                shape = cardShape,
                ambientColor = accentPrimary.copy(alpha = 0.35f),
                spotColor = accentPrimary.copy(alpha = 0.35f),
            )
            .clip(cardShape)
            .background(baseBg)
            .background(ambientBrush)
            .border(1.dp, accentPrimary.copy(alpha = if (c.isDark) 0.28f else 0.22f), cardShape)
            .onClick(matcher = PointerMatcher.mouse(PointerButton.Secondary)) {
                if (displaySong != null) menuExpanded = true
            },
    ) {
        // 真实 FFT 频谱背景层（左侧渐隐以保护文字清晰度）
        RealSpectrumCanvas(
            bars = spectrumBars,
            accent1 = accentPrimary,
            accent2 = accentSecondary,
            modifier = Modifier.matchParentSize(),
        )

        // 原生右键菜单
        if (displaySong != null) {
            SaltPopupMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                SaltPopupMenuItem(
                    text = if (activeViewIsNowPlaying && isHostPlaying) "暂停" else "播放",
                    icon = if (activeViewIsNowPlaying && isHostPlaying) GameIcons.Pause else GameIcons.Play,
                    onClick = {
                        menuExpanded = false
                        if (activeViewIsNowPlaying) {
                            if (isHostPlaying) PlaybackBridge.pauseForMv() else PlaybackBridge.resumeAfterMv()
                        } else if (fmSongs.isNotEmpty()) {
                            onPlay(fmSongs, safeFmIndex)
                        }
                    },
                )
                if (nextSong != null) {
                    SaltPopupMenuItem(
                        text = "下一首",
                        icon = GameIcons.Next,
                        sub = nextSong.title,
                        onClick = {
                            menuExpanded = false
                            if (activeViewIsNowPlaying && queueSnapshot.size > 1) {
                                playSongsFromQueue(
                                    queueSnapshot,
                                    (currentQueueIndex + 1).mod(queueSnapshot.size),
                                    queueSource = DiscoverSession.activeQueueSource,
                                    sourceLabel = DiscoverSession.activeQueueSourceLabel,
                                    sourceAction = DiscoverSession.activeQueueSourceAction,
                                )
                            } else if (fmSongs.isNotEmpty()) {
                                fmCursor = nextFmIndex
                                onPlay(fmSongs, nextFmIndex)
                            }
                        },
                    )
                }
                SaltPopupMenuItem(
                    text = "搜索歌曲",
                    icon = GameIcons.Search,
                    onClick = {
                        menuExpanded = false
                        openSongSearch(displaySong)
                    },
                )
                if (displayMvInfo != null) {
                    SaltPopupMenuItem(
                        text = "播放 MV",
                        icon = GameIcons.Mv,
                        onClick = {
                            menuExpanded = false
                            MvPromptState.request(displaySong, knownInfo = displayMvInfo)
                        },
                    )
                }
                SaltPopupMenuItem(
                    text = "评论区",
                    icon = GameIcons.Comment,
                    onClick = {
                        menuExpanded = false
                        commentsSong = displaySong
                    },
                )
                val hasArtist = displaySong.artists.any { it.id.isNotBlank() } ||
                    displaySong.artistIds.any { it.isNotBlank() }
                if (hasArtist) {
                    SaltPopupMenuItem(
                        text = "查看歌手",
                        icon = GameIcons.User,
                        sub = displaySong.singer,
                        onClick = {
                            menuExpanded = false
                            openSongArtist(displaySong)
                        },
                    )
                }
                if (displaySong.albumId.isNotBlank()) {
                    SaltPopupMenuItem(
                        text = "查看专辑",
                        icon = GameIcons.Music,
                        sub = displaySong.albumName.orEmpty().ifBlank { null },
                        onClick = {
                            menuExpanded = false
                            openSongAlbum(displaySong)
                        },
                    )
                }
                if (activeViewIsNowPlaying || hasActiveSong) {
                    SaltPopupMenuItem(
                        text = if (activeViewIsNowPlaying) "切换到私人 FM" else "切换到正在播放",
                        icon = GameIcons.Refresh,
                        onClick = {
                            menuExpanded = false
                            showNowPlaying = !activeViewIsNowPlaying
                        },
                    )
                }
                if (displaySong.hash.isNotBlank()) {
                    val targetSong = displaySong
                    val canSkipNowPlaying = activeViewIsNowPlaying && queueSnapshot.size > 1
                    val canSkipFm = !activeViewIsNowPlaying && fmSongs.size > 1
                    SaltPopupMenuItem(
                        text = if (nextSong != null) "屏蔽并切歌" else "屏蔽这首歌",
                        icon = GameIcons.Trash,
                        onClick = {
                            menuExpanded = false
                            cn.spw.kugou.lite.sidecar.ApiExec.runInteractive(
                                scope = "user:blacklist",
                                onResult = { r ->
                                    val res = r.getOrNull()
                                    if (res != null && res.ok) {
                                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                                            text = "已屏蔽「${targetSong.title}」",
                                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                                        )
                                        if (canSkipNowPlaying) {
                                            val latestQueue = runCatching { TrackWatcher.snapshot() }.getOrDefault(queueSnapshot)
                                            val latestTrackId = runCatching { TrackWatcher.currentTrackId() }.getOrDefault(playingTrackId)
                                            val curIdx = latestQueue.indexOfTrackId(latestTrackId)
                                            val stillSame = curIdx in latestQueue.indices &&
                                                latestQueue[curIdx].hash.equals(targetSong.hash, ignoreCase = true)
                                            if (stillSame && latestQueue.size > 1) {
                                                playSongsFromQueue(
                                                    latestQueue,
                                                    (curIdx + 1).mod(latestQueue.size),
                                                    queueSource = DiscoverSession.activeQueueSource,
                                                    sourceLabel = DiscoverSession.activeQueueSourceLabel,
                                                    sourceAction = DiscoverSession.activeQueueSourceAction,
                                                )
                                            }
                                        } else if (canSkipFm) {
                                            val stillSame = fmSongs.getOrNull(safeFmIndex)?.hash.equals(targetSong.hash, ignoreCase = true) == true
                                            if (stillSame && fmSongs.size > 1) {
                                                val next = (safeFmIndex + 1).mod(fmSongs.size)
                                                if (fmSongs.size - next <= 5) onLoadMore()
                                                fmCursor = next
                                                onPlay(fmSongs, next)
                                            }
                                        }
                                    } else {
                                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                                            text = res?.message?.ifBlank { null } ?: "屏蔽失败，请稍后重试",
                                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                                        )
                                    }
                                },
                            ) {
                                cn.spw.kugou.lite.sidecar.BlacklistApi.addSong(targetSong)
                            }
                        },
                    )
                }
            }
        }

        // 前景内容：左侧信息与控制 + 右侧主封面/下一首偏移封面
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f).padding(end = 20.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // 顶部双视图切换胶囊 + 频道切换/时长徽标
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FmViewTogglePill(
                        isNowPlaying = activeViewIsNowPlaying,
                        accent = accentPrimary,
                        canSwitchToNowPlaying = hasActiveSong,
                        onToggle = {
                            if (activeViewIsNowPlaying) {
                                showNowPlaying = false
                            } else if (hasActiveSong) {
                                showNowPlaying = true
                            } else if (fmSongs.isNotEmpty()) {
                                onPlay(fmSongs, safeFmIndex)
                                showNowPlaying = true
                            }
                        },
                    )

                    if (activeViewIsNowPlaying) {
                        val rawSourceLabel = DiscoverSession.activeQueueSourceLabel
                        val sourceText = rawSourceLabel.ifBlank {
                            displaySong?.albumName?.takeIf { it.isNotBlank() }?.let { "专辑 · $it" }
                                ?: "酷狗音乐"
                        }
                        val sourceClickAction: (() -> Unit)? = DiscoverSession.activeQueueSourceAction
                            ?: if (rawSourceLabel.isBlank() && displaySong?.albumId?.isNotBlank() == true) {
                                { PageNav.openAlbum(displaySong.albumId, displaySong.albumName ?: "专辑") }
                            } else {
                                null
                            }
                        Row(
                            modifier = Modifier
                                .widthIn(max = 220.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White.copy(alpha = if (c.isDark) 0.06f else 0.55f))
                                .border(1.dp, c.line, RoundedCornerShape(12.dp))
                                .let { base -> if (sourceClickAction != null) base.clickable(onClick = sourceClickAction) else base }
                                .padding(horizontal = 9.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            KugouIcon(vector = GameIcons.Music, size = 11.dp, tint = c.muted)
                            BasicText(
                                text = sourceText,
                                style = TextStyle(color = c.muted, fontSize = 11.sp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (sourceClickAction != null) {
                                BasicText(
                                    text = "›",
                                    style = TextStyle(color = c.muted, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                )
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White.copy(alpha = if (c.isDark) 0.06f else 0.55f))
                                .border(1.dp, c.line, RoundedCornerShape(12.dp))
                                .clickable { onSwitchStation((stationIndex + 1) % PersonalFm.stations.size) }
                                .padding(horizontal = 10.dp, vertical = 3.dp),
                        ) {
                            BasicText(
                                text = "$stationLabel ⇄",
                                style = TextStyle(color = c.muted, fontSize = 12.sp),
                            )
                        }
                    }
                }

                // 视图内容平滑切换
                AnimatedContent(
                    targetState = activeViewIsNowPlaying,
                    transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(150)) },
                    label = "fmViewSwitch",
                ) { inNowPlaying ->
                    if (inNowPlaying && displaySong != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                // 连续点击歌名 3 次搜索该歌曲
                                BasicText(
                                    text = displaySong.title,
                                    style = TextStyle(
                                        color = c.text,
                                        fontSize = 21.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable {
                                            val now = System.currentTimeMillis()
                                            titleTapTimes.add(now)
                                            titleTapTimes.removeAll { now - it > 750L }
                                            if (titleTapTimes.size >= 3) {
                                                titleTapTimes.clear()
                                                openSongSearch(displaySong)
                                            }
                                        },
                                )
                                FavoriteButton(displaySong)
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val canOpenArtist = displaySong.artists.any { it.id.isNotBlank() } ||
                                    displaySong.artistIds.any { it.isNotBlank() }
                                BasicText(
                                    text = displaySong.singer,
                                    style = TextStyle(
                                        color = c.text.copy(alpha = 0.88f),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    maxLines = 1,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .then(
                                            if (canOpenArtist) Modifier.clickable { openSongArtist(displaySong) }
                                            else Modifier,
                                        )
                                        .padding(horizontal = 2.dp, vertical = 1.dp),
                                )
                                val albumLabel = displaySong.albumName.orEmpty()
                                if (albumLabel.isNotBlank()) {
                                    BasicText("·", style = TextStyle(color = c.faint, fontSize = 13.sp))
                                    val canOpenAlbum = displaySong.albumId.isNotBlank()
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(Color.White.copy(alpha = if (c.isDark) 0.07f else 0.50f))
                                            .border(1.dp, c.line, RoundedCornerShape(6.dp))
                                            .then(
                                                if (canOpenAlbum) Modifier.clickable { openSongAlbum(displaySong) }
                                                else Modifier,
                                            )
                                            .padding(horizontal = 7.dp, vertical = 2.dp),
                                    ) {
                                        BasicText(
                                            text = albumLabel,
                                            style = TextStyle(color = c.muted, fontSize = 11.sp),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(top = 2.dp),
                            ) {
                                FmCircleIconButton(GameIcons.Prev) {
                                    if (queueSnapshot.isNotEmpty()) {
                                        val prevIdx = (currentQueueIndex - 1 + queueSnapshot.size).mod(queueSnapshot.size)
                                        playSongsFromQueue(
                                            queueSnapshot,
                                            prevIdx,
                                            queueSource = DiscoverSession.activeQueueSource,
                                            sourceLabel = DiscoverSession.activeQueueSourceLabel,
                                            sourceAction = DiscoverSession.activeQueueSourceAction,
                                        )
                                    }
                                }
                                FmPrimaryPlayCircle(
                                    playing = isHostPlaying,
                                    accent1 = accentSecondary,
                                    accent2 = accentPrimary,
                                ) {
                                    if (isHostPlaying) PlaybackBridge.pauseForMv()
                                    else PlaybackBridge.resumeAfterMv()
                                }
                                FmCircleIconButton(GameIcons.Next) {
                                    if (queueSnapshot.isNotEmpty()) {
                                        val nextIdx = (currentQueueIndex + 1).mod(queueSnapshot.size)
                                        playSongsFromQueue(
                                            queueSnapshot,
                                            nextIdx,
                                            queueSource = DiscoverSession.activeQueueSource,
                                            sourceLabel = DiscoverSession.activeQueueSourceLabel,
                                            sourceAction = DiscoverSession.activeQueueSourceAction,
                                        )
                                    }
                                }
                                FmCircleIconButton(GameIcons.Comment) {
                                    commentsSong = displaySong
                                }
                                if (displayMvInfo != null) {
                                    FmCircleIconButton(GameIcons.Mv) {
                                        MvPromptState.request(displaySong, knownInfo = displayMvInfo)
                                    }
                                }
                            }
                        }
                    } else {
                        when (val s = state) {
                            is Async.Idle, is Async.Loading -> {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    BasicText(
                                        text = "你的无限电台",
                                        style = TextStyle(color = c.text, fontSize = 24.sp, fontWeight = FontWeight.Bold),
                                    )
                                    BasicText(
                                        text = "正在获取私人 FM…",
                                        style = TextStyle(color = c.muted, fontSize = 13.sp),
                                    )
                                }
                            }
                            is Async.Failure -> {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    BasicText(
                                        text = "你的无限电台",
                                        style = TextStyle(color = c.text, fontSize = 24.sp, fontWeight = FontWeight.Bold),
                                    )
                                    BasicText(
                                        text = "加载失败：${s.message}",
                                        style = TextStyle(color = c.muted, fontSize = 13.sp),
                                    )
                                    SaltButton(text = "重新加载", icon = GameIcons.Refresh, onClick = onRetry)
                                }
                            }
                            is Async.Success -> {
                                if (fmSongs.isEmpty() && KugouApi.lastNeedsLogin) {
                                    LoginHint()
                                } else if (fmSongs.isEmpty()) {
                                    StateHint("暂无推荐")
                                } else {
                                    val first = fmSongs[safeFmIndex]
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        BasicText(
                                            text = "你的无限电台",
                                            style = TextStyle(
                                                color = c.text,
                                                fontSize = 24.sp,
                                                fontWeight = FontWeight.Bold,
                                            ),
                                            maxLines = 1,
                                        )
                                        BasicText(
                                            text = "${first.title} · ${first.singer}",
                                            style = TextStyle(color = c.muted, fontSize = 14.sp),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable {
                                                    val now = System.currentTimeMillis()
                                                    titleTapTimes.add(now)
                                                    titleTapTimes.removeAll { now - it > 750L }
                                                    if (titleTapTimes.size >= 3) {
                                                        titleTapTimes.clear()
                                                        openSongSearch(first)
                                                    }
                                                },
                                        )
                                        Spacer(Modifier.height(4.dp))
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            val fmIsCurrentTrack = hasActiveSong && listOf(first).indexOfTrackId(playingTrackId) >= 0
                                            val fmIsPlayingThis = fmIsCurrentTrack && isHostPlaying
                                            SaltButton(
                                                text = when {
                                                    fmIsPlayingThis -> "暂停"
                                                    fmIsCurrentTrack -> "继续播放"
                                                    else -> "开始播放"
                                                },
                                                icon = if (fmIsPlayingThis) GameIcons.Pause else GameIcons.Play,
                                                primary = true,
                                                onClick = {
                                                    if (fmIsPlayingThis) {
                                                        PlaybackBridge.pauseForMv()
                                                    } else if (fmIsCurrentTrack) {
                                                        PlaybackBridge.resumeAfterMv()
                                                    } else {
                                                        onPlay(fmSongs, safeFmIndex)
                                                    }
                                                },
                                            )
                                            FavoriteButton(first)
                                            FmCircleIconButton(GameIcons.Next) {
                                                if (fmSongs.isNotEmpty()) {
                                                    val next = if (safeFmIndex + 1 < fmSongs.size) safeFmIndex + 1 else 0
                                                    // 余量不足 5 首时立即在后台静默续拉，不回弹也不等最后一个才拉
                                                    if (fmSongs.size - next <= 5) {
                                                        onLoadMore()
                                                    }
                                                    fmCursor = next
                                                    // 正在播 FM 时点下一首立刻切播，不再只挪预览游标
                                                    if (fmIsCurrentTrack || DiscoverSession.activeQueueSource == ActiveQueueSource.PersonalFm) {
                                                        onPlay(fmSongs, next)
                                                    }
                                                }
                                            }
                                            BasicText(
                                                text = "${fmSongs.size} 首待播",
                                                style = TextStyle(color = c.faint, fontSize = 12.sp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 右侧封面舞台：116x116 圆角方形主封面 + 右下角偏移 46x46 下一首封面（适配 2 格 Bento 高度）
            if (displaySong != null) {
                Box(modifier = Modifier.size(130.dp)) {
                    Box(
                        modifier = Modifier
                            .size(116.dp)
                            .align(Alignment.Center)
                            .shadow(
                                elevation = 14.dp,
                                shape = RoundedCornerShape(mainCoverCornerDp.dp),
                                ambientColor = accentPrimary.copy(alpha = 0.50f),
                                spotColor = accentPrimary.copy(alpha = 0.50f),
                            )
                            .clip(RoundedCornerShape(mainCoverCornerDp.dp))
                            .background(c.subtle)
                            .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(mainCoverCornerDp.dp))
                            .clickable {
                                if (activeViewIsNowPlaying) {
                                    if (isHostPlaying) PlaybackBridge.pauseForMv() else PlaybackBridge.resumeAfterMv()
                                } else {
                                    onPlay(fmSongs, safeFmIndex)
                                }
                            },
                    ) {
                        val bmp = cardImgs?.sharp
                        if (bmp != null) {
                            Image(
                                bitmap = bmp,
                                contentDescription = displaySong.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            CoverBox(
                                displayCoverUrl,
                                116,
                                mainCoverCornerDp,
                                label = "${displaySong.title} - ${displaySong.singer}",
                            )
                        }
                    }

                    // 右下角偏移的下一首封面（点击立即切歌）
                    if (nextSong != null) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .align(Alignment.BottomEnd)
                                .offset(x = 2.dp, y = 2.dp)
                                .shadow(10.dp, RoundedCornerShape(nextCoverCornerDp.dp))
                                .clip(RoundedCornerShape(nextCoverCornerDp.dp))
                                .background(c.subtle)
                                .border(2.5.dp, baseBg, RoundedCornerShape(nextCoverCornerDp.dp))
                                .clickable {
                                    if (activeViewIsNowPlaying && queueSnapshot.size > 1) {
                                        val nextIdx = (currentQueueIndex + 1).mod(queueSnapshot.size)
                                        playSongsFromQueue(
                                            queueSnapshot,
                                            nextIdx,
                                            queueSource = DiscoverSession.activeQueueSource,
                                            sourceLabel = DiscoverSession.activeQueueSourceLabel,
                                            sourceAction = DiscoverSession.activeQueueSourceAction,
                                        )
                                    } else {
                                        val next = safeFmIndex + 1
                                        if (fmSongs.size - next <= 5) onLoadMore()
                                        val targetIdx = if (next < fmSongs.size) next else safeFmIndex
                                        fmCursor = targetIdx
                                        onPlay(fmSongs, targetIdx)
                                    }
                                },
                        ) {
                            val nextBmp = nextCardImgs?.sharp
                            if (nextBmp != null) {
                                Image(
                                    bitmap = nextBmp,
                                    contentDescription = "下一首：${nextSong.title}",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Box(
                                    modifier = Modifier.fillMaxSize().background(c.subtle),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    KugouIcon(vector = GameIcons.Music, size = 18.dp, tint = c.faint)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 评论区弹层（右键菜单或评论按钮打开）
    commentsSong?.let { song ->
        CommentsSheet(song = song, onClose = { commentsSong = null })
    }
}

/**
 * 订阅原生 WASAPI Loopback + Rust [SpectrumEngine] 输出 32 根平滑频谱条（0..1）。
 * 采集器不可用时安全返回全 0 数组，不抛异常、不阻塞 UI。
 */
@Composable
private fun rememberRealSpectrumBars(active: Boolean): List<Float> {
    val barCount = 32
    val bars = remember { mutableStateListOf<Float>().apply { repeat(barCount) { add(0f) } } }

    LaunchedEffect(active) {
        if (!active) {
            for (i in 0 until barCount) bars[i] = 0f
            return@LaunchedEffect
        }
        val engine = SpectrumEngine()
        if (!runCatching { engine.open() }.getOrDefault(false)) return@LaunchedEffect
        val alreadyActive = runCatching { NativeBridge.processSpectrumCaptureActive() }.getOrDefault(false)
        var started = false
        if (!alreadyActive) {
            started = runCatching { NativeBridge.processSpectrumCaptureStart(0) }.getOrDefault(0) != 0
        }
        try {
            while (true) {
                val pcm = runCatching { NativeBridge.processSpectrumCaptureTake() }.getOrDefault(ByteArray(0))
                if (pcm.isNotEmpty()) {
                    val sr = NativeBridge.processSpectrumCaptureSampleRate().takeIf { it > 0 } ?: 48000
                    val ch = NativeBridge.processSpectrumCaptureChannels().takeIf { it > 0 } ?: 2
                    val enc = NativeBridge.processSpectrumCaptureEncoding().takeIf { it > 0 } ?: 4
                    engine.feedPcm(pcm, sr, ch, enc)
                }
                val frame = engine.poll()
                if (frame != null && frame.bands.isNotEmpty()) {
                    val srcLen = frame.bands.size
                    for (i in 0 until barCount) {
                        val srcIdx = ((i.toFloat() / barCount) * srcLen).toInt().coerceIn(0, srcLen - 1)
                        val target = frame.bands[srcIdx].toFloat().coerceIn(0f, 1f)
                        val prev = bars[i]
                        // 快速上升、柔和回落，视觉更有律动感
                        bars[i] = if (target > prev) prev + (target - prev) * 0.58f
                        else prev + (target - prev) * 0.20f
                    }
                } else {
                    for (i in 0 until barCount) bars[i] = bars[i] * 0.90f
                }
                delay(33L)
            }
        } finally {
            runCatching { engine.close() }
            if (started) runCatching { NativeBridge.processSpectrumCaptureStop() }
        }
    }
    return bars
}

@Composable
private fun FmViewTogglePill(
    isNowPlaying: Boolean,
    accent: Color,
    canSwitchToNowPlaying: Boolean,
    onToggle: () -> Unit,
) {
    val c = KugouTheme.colors
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(accent.copy(alpha = if (c.isDark) 0.18f else 0.12f))
            .border(1.dp, accent.copy(alpha = 0.40f), shape)
            .clickable(onClick = onToggle)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (isNowPlaying || canSwitchToNowPlaying) accent else c.muted),
        )
        BasicText(
            text = if (isNowPlaying) "正在播放 ⇄" else "私人 FM ⇄",
            style = TextStyle(
                color = c.text,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            ),
        )
    }
}

@Composable
private fun FmCircleIconButton(
    icon: ImageVector,
    onClick: () -> Unit,
) {
    val c = KugouTheme.colors
    Box(
        modifier = Modifier
            .requiredSize(34.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = if (c.isDark) 0.08f else 0.60f))
            .border(1.dp, c.line, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        KugouIcon(vector = icon, size = 15.dp, tint = c.text)
    }
}

@Composable
private fun FmPrimaryPlayCircle(
    playing: Boolean,
    accent1: Color,
    accent2: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .requiredSize(38.dp)
            .clip(CircleShape)
            .background(Brush.linearGradient(listOf(accent1, accent2)))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        KugouIcon(
            vector = if (playing) GameIcons.Pause else GameIcons.Play,
            size = 16.dp,
            tint = Color(0xFF0A0F18),
        )
    }
}

/** 对颜色做 HSV 色相偏移，生成同色系副色以保持渐变协调自然。 */
private fun shiftHue(color: Color, degrees: Float): Color {
    val hsv = FloatArray(3)
    java.awt.Color.RGBtoHSB(
        (color.red * 255f).toInt().coerceIn(0, 255),
        (color.green * 255f).toInt().coerceIn(0, 255),
        (color.blue * 255f).toInt().coerceIn(0, 255),
        hsv,
    )
    hsv[0] = (hsv[0] + degrees / 360f).mod(1f)
    hsv[1] = (hsv[1] * 0.92f).coerceIn(0.30f, 0.85f)
    hsv[2] = (hsv[2] * 0.88f).coerceIn(0.45f, 0.90f)
    val rgb = java.awt.Color.HSBtoRGB(hsv[0], hsv[1], hsv[2])
    return Color(
        red = ((rgb ushr 16) and 0xFF) / 255f,
        green = ((rgb ushr 8) and 0xFF) / 255f,
        blue = (rgb and 0xFF) / 255f,
        alpha = 1f,
    )
}

/** 真实 FFT 频谱柱（中右区域从底部柔和升起，左侧淡出保护文字清晰度）。 */
@Composable
private fun RealSpectrumCanvas(
    bars: List<Float>,
    accent1: Color,
    accent2: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 1f || h <= 1f || bars.isEmpty()) return@Canvas

        val count = bars.size
        val startX = w * 0.30f
        val endX = w * 0.96f
        val totalSpan = (endX - startX).coerceAtLeast(1f)
        val slotW = totalSpan / count
        val barW = (slotW * 0.56f).coerceAtLeast(2.dp.toPx())
        val maxBarH = h * 0.62f
        val minBarH = 3.dp.toPx()

        for (i in 0 until count) {
            val t = i.toFloat() / (count - 1).coerceAtLeast(1)
            // 左侧柔和淡入，保护歌曲标题与按钮对比度
            val fadeMask = (t * 2.2f).coerceIn(0f, 1f) * ((1f - t) * 4f).coerceIn(0.25f, 1f)
            val v = bars[i].coerceIn(0f, 1f)
            val barH = (minBarH + v * maxBarH).coerceAtMost(h * 0.78f)
            val x = startX + i * slotW + (slotW - barW) / 2f
            val y = h - barH

            val topColor = accent2.copy(alpha = (0.12f + v * 0.36f) * fadeMask)
            val botColor = accent1.copy(alpha = (0.04f + v * 0.14f) * fadeMask)
            drawRoundRect(
                brush = Brush.verticalGradient(
                    colors = listOf(topColor, botColor),
                    startY = y,
                    endY = h,
                ),
                topLeft = Offset(x, y),
                size = Size(barW, barH),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
            )
        }
    }
}
