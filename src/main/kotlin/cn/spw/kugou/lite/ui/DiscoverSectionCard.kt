@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.sidecar.AlbumBrief
import cn.spw.kugou.lite.sidecar.Song

/**
 * 发现页的单个区块卡片。
 *
 * 2026-12 美化升级：
 * - 歌曲行与专辑卡全部接入原生 SaltUI 3.1.0 右键菜单（`SaltPopupMenu`）；
 * - 歌曲行增加悬停高亮底色与圆角；
 * - 专辑卡片整块可点（此前只有标题文字可点，封面点不了）。
 */
@Composable
fun DiscoverSectionCard(
    title: String,
    songs: List<Song>,
    allSongs: List<Song>,
    onMore: () -> Unit,
    onPick: (List<Song>, Int) -> Unit,
    modifier: Modifier = Modifier,
    onRefresh: (() -> Unit)? = null,
    columns: Int = 1,
) {
    if (songs.isEmpty()) return
    SaltCard(modifier) {
        SectionHeader(
            title = title,
            onMore = onMore,
            onRefresh = onRefresh,
            onPlayAll = { if (allSongs.isNotEmpty()) onPick(allSongs, 0) },
        )
        val cols = columns.coerceIn(1, 2)
        val fillHeight = LocalSaltCardFillHeight.current
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .let { if (fillHeight) it.weight(1f) else it }
                .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
            verticalArrangement = if (fillHeight) Arrangement.SpaceEvenly else Arrangement.Top,
        ) {
            if (cols == 1) {
                songs.forEachIndexed { index, song ->
                    val globalIndex = allSongs.indexOfFirst { it.hash == song.hash && it.hash.isNotBlank() }
                        .takeIf { it >= 0 } ?: index
                    SectionSongRow(
                        song = song,
                        onClick = { onPick(allSongs, globalIndex) },
                        onMore = onMore,
                    )
                }
            } else {
                songs.chunked(cols).forEach { rowSongs ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowSongs.forEachIndexed { colIdx, song ->
                            val globalIndex = allSongs.indexOfFirst { it.hash == song.hash && it.hash.isNotBlank() }
                                .takeIf { it >= 0 } ?: colIdx
                            Box(Modifier.weight(1f)) {
                                SectionSongRow(
                                    song = song,
                                    onClick = { onPick(allSongs, globalIndex) },
                                    onMore = onMore,
                                )
                            }
                        }
                        if (rowSongs.size < cols) {
                            Box(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AlbumSectionCard(
    title: String,
    albums: List<AlbumBrief>,
    allAlbums: List<AlbumBrief>,
    onMore: () -> Unit,
    onPick: (List<AlbumBrief>, Int) -> Unit,
    modifier: Modifier = Modifier,
    columnsPerRow: Int = 3,
) {
    if (albums.isEmpty()) return
    val c = KugouTheme.colors
    val cols = columnsPerRow.coerceIn(1, 6)
    SaltCard(modifier) {
        SectionHeader(title, onMore)
        val fillHeight = LocalSaltCardFillHeight.current
        Column(
            Modifier
                .fillMaxWidth()
                .let { if (fillHeight) it.weight(1f) else it }
                .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
            verticalArrangement = if (fillHeight) Arrangement.SpaceEvenly else Arrangement.spacedBy(4.dp),
        ) {
            albums.chunked(cols).forEachIndexed { rowIdx, rowAlbums ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowAlbums.forEachIndexed { colIdx, album ->
                        val index = rowIdx * cols + colIdx
                        var hovered by remember { mutableStateOf(false) }
                        var menuOpen by remember { mutableStateOf(false) }
                        val openThis = {
                            val i = allAlbums.indexOfFirst { it.id == album.id }
                                .takeIf { it >= 0 } ?: index
                            onPick(allAlbums, i)
                        }
                        Box(Modifier.weight(1f)) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (hovered) c.hover else androidx.compose.ui.graphics.Color.Transparent)
                                    .clickable { openThis() }
                                    .onPointerEvent(PointerEventType.Enter) { hovered = true }
                                    .onPointerEvent(PointerEventType.Exit) { hovered = false }
                                    .onPointerEvent(PointerEventType.Press) { event ->
                                        if (event.button == PointerButton.Secondary) menuOpen = true
                                    }
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                CoverBox(
                                    url = album.coverAt(240),
                                    sizeDp = 72,
                                    cornerDp = 8,
                                    label = album.name,
                                )
                                Text3(
                                    text = album.name,
                                    color = c.text,
                                    modifier = Modifier.padding(top = 6.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            SaltPopupMenu(
                                expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                            ) {
                                SaltPopupMenuItem(
                                    text = "打开专辑",
                                    sub = album.name,
                                    onClick = {
                                        menuOpen = false
                                        openThis()
                                    },
                                )
                                SaltPopupMenuItem(
                                    text = "查看全部",
                                    onClick = {
                                        menuOpen = false
                                        onMore()
                                    },
                                )
                            }
                        }
                    }
                    repeat(cols - rowAlbums.size) {
                        Box(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** 区块标题行：左侧标题，右侧可选「一键播放」、刷新 `↻` 与 `›` 进详情。 */
@Composable
private fun SectionHeader(
    title: String,
    onMore: () -> Unit,
    onRefresh: (() -> Unit)? = null,
    onPlayAll: (() -> Unit)? = null,
) {
    val c = KugouTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text3(
            text = title,
            color = c.text,
            modifier = Modifier
                .weight(1f)
                .padding(end = 6.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    KugouIcon(GameIcons.Play, size = 10.dp, tint = c.accent)
                    androidx.compose.foundation.text.BasicText(
                        text = "播放",
                        style = androidx.compose.ui.text.TextStyle(
                            color = c.accent,
                            fontSize = 11.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                        ),
                    )
                }
            }
            if (onRefresh != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onRefresh() }
                        .padding(horizontal = 5.dp, vertical = 4.dp),
                ) {
                    KugouIcon(GameIcons.Refresh, size = 14.dp, tint = c.muted)
                }
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onMore() }
                    .padding(horizontal = 5.dp, vertical = 4.dp),
            ) {
                KugouIcon(GameIcons.ChevronRight, size = 14.dp, tint = c.muted)
            }
        }
    }
}

/** 区块内一行紧凑歌曲：40dp 封面 + 歌名 + 歌手 + 悬停高亮 + 原生 SaltUI 右键菜单。 */
@Composable
private fun SectionSongRow(song: Song, onClick: () -> Unit, onMore: () -> Unit) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val isPlaying = NowPlayingUiState.matches(song)

    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(
                    when {
                        isPlaying -> c.accent.copy(alpha = if (c.isDark) 0.14f else 0.10f)
                        hovered -> c.hover
                        else -> androidx.compose.ui.graphics.Color.Transparent
                    },
                )
                .songRowGestures(
                    song = song,
                    onPlayList = onClick,
                    onOpenMenu = { menuOpen = true },
                    onHoverChanged = { hovered = it },
                )
                .padding(horizontal = 6.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverBox(song.coverUrl(120), 40, 6, label = "${song.title} - ${song.singer}")
            Column(Modifier.padding(start = 10.dp).weight(1f)) {
                Text3(
                    text = song.title,
                    color = if (isPlaying) c.accent else c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text3(
                    text = song.singer,
                    color = if (isPlaying) c.accent.copy(alpha = 0.78f) else c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isPlaying) {
                Box(Modifier.padding(start = 6.dp, end = 2.dp)) {
                    KugouIcon(GameIcons.Play, size = 12.dp, tint = c.accent)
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
                    enqueueRowSong(song, RowEnqueueMode.NextOnly)
                },
            )
            SaltPopupMenuItem(
                text = "插入下一首并切换",
                icon = GameIcons.Play,
                onClick = {
                    menuOpen = false
                    enqueueRowSong(song, RowEnqueueMode.NextAndPlay)
                },
            )
            if (song.artistIds.isNotEmpty() || song.artists.isNotEmpty()) {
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
            SaltPopupMenuItem(
                text = "查看全部",
                icon = GameIcons.ChevronRight,
                onClick = {
                    menuOpen = false
                    onMore()
                },
            )
        }
    }
}
