@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.sidecar.DiscoverConfig
import cn.spw.kugou.lite.sidecar.ListenStatsApi
import cn.spw.kugou.lite.sidecar.Song

/**
 * 发现页扩展小组件集合：
 * - [CoverGridWidgetCard]：封面网格小组件（精选歌单 / 热门榜单 / 有声书推荐）
 * - [ListenTopWidgetCard]：本周听歌榜（带排名徽章与播放次数）
 * - [QuickShortcutsWidgetCard]：快捷入口（听歌识曲 / 拼接墙 / 每日签到等一键直达）
 *
 * 所有小组件均完整适配 [DiscoverConfig.CardSize] 的 4 档尺寸（标准 / 加长 / 宽幅 / 大号）。
 */

internal data class CoverGridItem(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val coverUrl: String?,
    val onClick: () -> Unit,
    /** 封面右上角迷你角标（如曲目数「42首」或「我喜欢」）。 */
    val badge: String? = null,
    /** 非空时悬停封面右下角浮现「▶ 一键播放」按钮，右键菜单也增加「立即播放」。 */
    val onPlay: (() -> Unit)? = null,
    /** 非空时右键菜单提供移除操作（如从历史播放歌单移除）。 */
    val onRemove: (() -> Unit)? = null,
    val removeLabel: String = "从历史移除",
)

/** 通用封面网格小组件卡片：1 列展示 3 列封面，通栏展示 6 列封面，加长/大号自动展示两行；支持悬停一键播与右键菜单。 */
@Composable
internal fun CoverGridWidgetCard(
    title: String,
    items: List<CoverGridItem>,
    onMore: (() -> Unit)? = null,
    columnsPerRow: Int = 3,
    onRefresh: (() -> Unit)? = null,
    onClear: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val c = KugouTheme.colors
    val cols = columnsPerRow.coerceIn(1, 6)
    SaltCard(modifier) {
        WidgetHeader(title = title, onMore = onMore, onRefresh = onRefresh, onClear = onClear)
        val fillHeight = LocalSaltCardFillHeight.current
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .let { if (fillHeight) it.weight(1f) else it }
                .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
            verticalArrangement = if (fillHeight) Arrangement.SpaceEvenly else Arrangement.spacedBy(4.dp),
        ) {
            items.chunked(cols).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowItems.forEach { item ->
                        var hovered by remember { mutableStateOf(false) }
                        var menuOpen by remember { mutableStateOf(false) }
                        Box(Modifier.weight(1f)) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (hovered) c.hover else Color.Transparent)
                                    .clickable(onClick = item.onClick)
                                    .onPointerEvent(PointerEventType.Enter) { hovered = true }
                                    .onPointerEvent(PointerEventType.Exit) { hovered = false }
                                    .onPointerEvent(PointerEventType.Press) { event ->
                                        if (event.button == PointerButton.Secondary) menuOpen = true
                                    }
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box(Modifier.size(72.dp)) {
                                    CoverBox(
                                        url = item.coverUrl,
                                        sizeDp = 72,
                                        cornerDp = 8,
                                        label = item.title,
                                    )
                                    if (!item.badge.isNullOrBlank()) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .padding(4.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(Color.Black.copy(alpha = 0.58f))
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                        ) {
                                            BasicText(
                                                text = item.badge,
                                                style = TextStyle(
                                                    color = Color.White,
                                                    fontSize = 9.5.sp,
                                                    fontWeight = FontWeight.Medium,
                                                ),
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                    if (hovered && item.onPlay != null) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.BottomEnd)
                                                .padding(5.dp)
                                                .size(26.dp)
                                                .clip(CircleShape)
                                                .background(c.accent.copy(alpha = 0.94f))
                                                .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                                                .clickable(onClick = item.onPlay),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            KugouIcon(GameIcons.Play, size = 12.dp, tint = Color.White)
                                        }
                                    }
                                }
                                Text3(
                                    text = item.title,
                                    color = c.text,
                                    modifier = Modifier.padding(top = 6.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (item.subtitle.isNotBlank()) {
                                    BasicText(
                                        text = item.subtitle,
                                        style = TextStyle(color = c.muted, fontSize = 11.sp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                            }
                            SaltPopupMenu(
                                expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                            ) {
                                if (item.onPlay != null) {
                                    SaltPopupMenuItem(
                                        text = "立即播放",
                                        icon = GameIcons.Play,
                                        onClick = {
                                            menuOpen = false
                                            item.onPlay.invoke()
                                        },
                                    )
                                }
                                SaltPopupMenuItem(
                                    text = "打开详情",
                                    sub = item.title,
                                    onClick = {
                                        menuOpen = false
                                        item.onClick()
                                    },
                                )
                                if (item.onRemove != null) {
                                    SaltPopupMenuItem(
                                        text = item.removeLabel,
                                        onClick = {
                                            menuOpen = false
                                            item.onRemove.invoke()
                                        },
                                    )
                                }
                            }
                        }
                    }
                    repeat(cols - rowItems.size) {
                        Box(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** 本周听歌榜小组件：展示个人高频循环曲目，带排名徽章与云端播放次数。 */
@Composable
internal fun ListenTopWidgetCard(
    title: String,
    items: List<ListenStatsApi.RankedSong>,
    allSongs: List<Song>,
    onMore: () -> Unit,
    onPick: (List<Song>, Int) -> Unit,
    columns: Int = 1,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val cols = columns.coerceIn(1, 2)
    SaltCard(modifier) {
        WidgetHeader(
            title = title,
            onMore = onMore,
            onPlayAll = { if (allSongs.isNotEmpty()) onPick(allSongs, 0) },
        )
        val fillHeight = LocalSaltCardFillHeight.current
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .let { if (fillHeight) it.weight(1f) else it }
                .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
            verticalArrangement = if (fillHeight) Arrangement.SpaceEvenly else Arrangement.Top,
        ) {
            if (cols == 1) {
                items.forEachIndexed { idx, ranked ->
                    val globalIndex = allSongs.indexOfFirst {
                        it.hash == ranked.song.hash && it.hash.isNotBlank()
                    }.takeIf { it >= 0 } ?: idx
                    RankedSongRow(
                        rank = idx + 1,
                        item = ranked,
                        onClick = { onPick(allSongs, globalIndex) },
                    )
                }
            } else {
                items.chunked(cols).forEachIndexed { rowIdx, rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowItems.forEachIndexed { colIdx, ranked ->
                            val rank = rowIdx * cols + colIdx + 1
                            val globalIndex = allSongs.indexOfFirst {
                                it.hash == ranked.song.hash && it.hash.isNotBlank()
                            }.takeIf { it >= 0 } ?: (rank - 1)
                            Box(Modifier.weight(1f)) {
                                RankedSongRow(
                                    rank = rank,
                                    item = ranked,
                                    onClick = { onPick(allSongs, globalIndex) },
                                )
                            }
                        }
                        if (rowItems.size < cols) {
                            Box(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RankedSongRow(
    rank: Int,
    item: ListenStatsApi.RankedSong,
    onClick: () -> Unit,
) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val isTop3 = rank <= 3
    val isPlaying = NowPlayingUiState.matches(item.song)
    Box {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(
                when {
                    isPlaying -> c.accent.copy(alpha = if (c.isDark) 0.14f else 0.10f)
                    hovered -> c.hover
                    else -> Color.Transparent
                },
            )
            .songRowGestures(
                song = item.song,
                onPlayList = onClick,
                onOpenMenu = { menuOpen = true },
                onHoverChanged = { hovered = it },
            )
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(22.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(if (isTop3 || isPlaying) c.accent.copy(alpha = 0.16f) else Color.Transparent)
                .padding(vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (isPlaying) {
                KugouIcon(GameIcons.Play, size = 11.dp, tint = c.accent)
            } else {
                BasicText(
                    text = rank.toString(),
                    style = TextStyle(
                        color = if (isTop3) c.accent else c.muted,
                        fontSize = 11.sp,
                        fontWeight = if (isTop3) FontWeight.Bold else FontWeight.Medium,
                        textAlign = TextAlign.Center,
                    ),
                )
            }
        }
        Box(Modifier.padding(start = 6.dp)) {
            CoverBox(
                url = item.song.coverUrl(120),
                sizeDp = 38,
                cornerDp = 5,
                label = "${item.song.title} - ${item.song.singer}",
            )
        }
        Column(Modifier.padding(start = 10.dp).weight(1f)) {
            Text3(
                text = item.song.title,
                color = if (isPlaying) c.accent else c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text3(
                text = item.song.singer,
                color = if (isPlaying) c.accent.copy(alpha = 0.78f) else c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        item.playCount?.takeIf { it > 0 }?.let { count ->
            Box(
                modifier = Modifier
                    .padding(start = 6.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.subtle)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                BasicText(
                    text = "${count}次",
                    style = TextStyle(color = c.muted, fontSize = 10.sp, fontWeight = FontWeight.Medium),
                )
            }
        }
    }
    SaltPopupMenu(
        expanded = menuOpen,
        onDismissRequest = { menuOpen = false },
    ) {
        SaltPopupMenuItem(
            text = "立即播放",
            icon = GameIcons.Play,
            onClick = {
                menuOpen = false
                onClick()
            },
        )
        SaltPopupMenuItem(
            text = "下一首播放",
            icon = GameIcons.Next,
            onClick = {
                menuOpen = false
                enqueueRowSong(item.song, RowEnqueueMode.NextOnly)
            },
        )
        SaltPopupMenuItem(
            text = "插入下一首并切换",
            icon = GameIcons.Play,
            onClick = {
                menuOpen = false
                enqueueRowSong(item.song, RowEnqueueMode.NextAndPlay)
            },
        )
    }
    }
}

private data class ShortcutTile(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val accentTint: Boolean = false,
    val onClick: () -> Unit,
)

/** 快捷入口小组件：纯本地零延迟，按尺寸自动切换 2×2 / 2×4 / 4×1 / 4×2 瓷贴网格。 */
@Composable
internal fun QuickShortcutsWidgetCard(
    cardSize: DiscoverConfig.CardSize,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    val allTiles = remember {
        listOf(
            ShortcutTile("听歌识曲", "识别此刻旋律", GameIcons.Recognize, accentTint = true) {
                PageNav.openRecognize()
            },
            ShortcutTile("拼接墙", "无限队列漫游", GameIcons.Square, accentTint = true) {
                PageNav.openQueueLattice()
            },
            ShortcutTile("每日签到", "领取概念 VIP", GameIcons.Daily) {
                PageNav.go(KugouLiteTab.Welfare)
            },
            ShortcutTile("听歌数据", "等级与听歌榜", GameIcons.Chart) {
                PageNav.openUserStats()
            },
            ShortcutTile("歌单广场", "发现精选歌单", GameIcons.Music) {
                PageNav.openSquare()
            },
            ShortcutTile("排行榜", "全站热门榜单", GameIcons.Ranks) {
                PageNav.go(KugouLiteTab.Ranks)
            },
            ShortcutTile("播放历史", "回顾最近听过", GameIcons.History) {
                PageNav.openHistory()
            },
            ShortcutTile("有声书", "精选长音频", GameIcons.Audiobook) {
                PageNav.openAudiobook()
            },
        )
    }

    val cols = if (cardSize.spanFull) 4 else 2
    val visibleCount = if (cardSize.tall) 8 else 4
    val showSubtitle = cardSize.spanFull || cardSize.tall
    val tiles = allTiles.take(visibleCount)

    SaltCard(modifier) {
        WidgetHeader(title = "快捷入口", onMore = null)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            tiles.chunked(cols).forEach { rowTiles ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowTiles.forEach { tile ->
                        var hovered by remember { mutableStateOf(false) }
                        val shape = RoundedCornerShape(10.dp)
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(shape)
                                .background(
                                    when {
                                        hovered -> c.hover
                                        tile.accentTint -> c.accent.copy(alpha = if (c.isDark) 0.12f else 0.08f)
                                        else -> c.subtle
                                    },
                                )
                                .border(
                                    width = 0.8.dp,
                                    color = if (tile.accentTint) c.accent.copy(alpha = 0.25f) else c.line.copy(alpha = 0.55f),
                                    shape = shape,
                                )
                                .clickable(onClick = tile.onClick)
                                .onPointerEvent(PointerEventType.Enter) { hovered = true }
                                .onPointerEvent(PointerEventType.Exit) { hovered = false }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        if (tile.accentTint) c.accent.copy(alpha = 0.20f)
                                        else c.text.copy(alpha = 0.07f),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                KugouIcon(
                                    vector = tile.icon,
                                    size = 15.dp,
                                    tint = if (tile.accentTint) c.accent else c.text,
                                )
                            }
                            Column(Modifier.weight(1f)) {
                                BasicText(
                                    text = tile.title,
                                    style = TextStyle(
                                        color = c.text,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (showSubtitle) {
                                    BasicText(
                                        text = tile.subtitle,
                                        style = TextStyle(color = c.muted, fontSize = 11.sp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 1.dp),
                                    )
                                }
                            }
                        }
                    }
                    repeat(cols - rowTiles.size) {
                        Box(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/**
 * 本地缓存与音质仪表盘小组件：
 * 遵守「零启动预热」约束——默认仅 0ms 读取内存已有快照，点击刷新才按需后台扫描。
 */
@Composable
internal fun CacheStatusWidgetCard(
    cardSize: DiscoverConfig.CardSize,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    var entries by remember { mutableStateOf(cn.spw.kugou.lite.sidecar.AudioCache.peekCachedEntries()) }
    var scanning by remember { mutableStateOf(false) }

    fun triggerScan() {
        if (scanning) return
        scanning = true
        cn.spw.kugou.lite.sidecar.ApiExec.runScoped(
            scope = "widget:cache-scan",
            lane = cn.spw.kugou.lite.sidecar.ApiLane.BACKGROUND,
            onResult = { res ->
                scanning = false
                res.onSuccess { entries = it }
            },
        ) {
            cn.spw.kugou.lite.sidecar.AudioCache.entriesFast(forceRefresh = true)
        }
    }

    val list = entries
    val totalBytes = remember(list) { list?.sumOf { it.totalBytes } ?: 0L }
    val limitGb = cn.spw.kugou.lite.sidecar.Settings.cacheLimitGb.coerceAtLeast(1)
    val limitBytes = limitGb.toLong() * 1024L * 1024L * 1024L
    val ratio = if (list != null && limitBytes > 0L) {
        (totalBytes.toDouble() / limitBytes.toDouble()).toFloat().coerceIn(0f, 1f)
    } else 0f
    val sizeLabel = remember(totalBytes) {
        when {
            totalBytes >= 1024L * 1024L * 1024L -> String.format("%.2f GB", totalBytes / (1024.0 * 1024.0 * 1024.0))
            totalBytes >= 1024L * 1024L -> String.format("%.1f MB", totalBytes / (1024.0 * 1024.0))
            totalBytes > 0L -> "${totalBytes / 1024L} KB"
            else -> "0 MB"
        }
    }
    val qualityLabel = cn.spw.kugou.lite.sidecar.Settings.quality.label

    SaltCard(modifier) {
        WidgetHeader(
            title = "缓存与音质",
            onMore = { PageNav.go(KugouLiteTab.CacheManage) },
            onRefresh = { triggerScan() },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Column {
                    BasicText(
                        text = when {
                            scanning -> "正在扫描…"
                            list != null -> sizeLabel
                            else -> "点击刷新统计"
                        },
                        style = TextStyle(
                            color = c.text,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    BasicText(
                        text = when {
                            list != null -> "${list.size} 首本地曲目 · 上限 ${limitGb} GB"
                            else -> "上限 ${limitGb} GB · 按需扫描不拖慢启动"
                        },
                        style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(c.accent.copy(alpha = 0.14f))
                        .border(0.8.dp, c.accent.copy(alpha = 0.28f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    BasicText(
                        text = qualityLabel,
                        style = TextStyle(color = c.accent, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                    )
                }
            }

            // 容量进度条
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(c.subtle),
            ) {
                if (ratio > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(ratio.coerceAtLeast(0.03f))
                            .height(6.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (ratio > 0.85f) c.danger else c.accent),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CacheActionPill(
                    label = if (cardSize.spanFull) "打开缓存管理" else "缓存管理",
                    primary = true,
                    onClick = { PageNav.go(KugouLiteTab.CacheManage) },
                    modifier = Modifier.weight(1f),
                )
                CacheActionPill(
                    label = if (cardSize.spanFull) "调整音质与存储" else "音质设置",
                    primary = false,
                    onClick = { PageNav.go(KugouLiteTab.Settings) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun CacheActionPill(
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(9.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(
                when {
                    hovered -> c.hover
                    primary -> c.accent.copy(alpha = if (c.isDark) 0.16f else 0.11f)
                    else -> c.subtle
                },
            )
            .border(
                width = 0.8.dp,
                color = if (primary) c.accent.copy(alpha = 0.30f) else c.line.copy(alpha = 0.6f),
                shape = shape,
            )
            .clickable(onClick = onClick)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                color = if (primary) c.accent else c.text,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

/** 扩展小组件统一标题栏（与 DiscoverSectionCard 视觉完全对齐）。 */
@Composable
private fun WidgetHeader(
    title: String,
    onMore: (() -> Unit)?,
    onRefresh: (() -> Unit)? = null,
    onPlayAll: (() -> Unit)? = null,
    onClear: (() -> Unit)? = null,
) {
    val c = KugouTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text3(title, color = c.text)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (onPlayAll != null) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(c.accent.copy(alpha = 0.14f))
                        .clickable(onClick = onPlayAll)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    KugouIcon(GameIcons.Play, size = 10.dp, tint = c.accent)
                    BasicText(
                        text = "播放",
                        style = TextStyle(color = c.accent, fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    )
                }
            }
            if (onClear != null) {
                var confirmingClear by remember(title) { mutableStateOf(false) }
                if (confirmingClear) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(c.danger.copy(alpha = 0.16f))
                                .clickable {
                                    confirmingClear = false
                                    onClear()
                                }
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                        ) {
                            BasicText(
                                text = "确认清空",
                                style = TextStyle(color = c.danger, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { confirmingClear = false }
                                .padding(horizontal = 5.dp, vertical = 3.dp),
                        ) {
                            BasicText(
                                text = "保留",
                                style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { confirmingClear = true }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    ) {
                        BasicText(
                            text = "清空",
                            style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                        )
                    }
                }
            }
            if (onRefresh != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onRefresh)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    KugouIcon(GameIcons.Refresh, size = 14.dp, tint = c.muted)
                }
            }
            if (onMore != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onMore)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    KugouIcon(GameIcons.ChevronRight, size = 14.dp, tint = c.muted)
                }
            }
        }
    }
}
