package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.ExploreMoreApi
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.SquareApi
import cn.spw.kugou.lite.sidecar.SquarePlaylist
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/**
 * 场景音乐面板：顶部展示场景画廊，选中后下方直接展开该场景歌曲并支持一键播放。
 */
@Composable
fun SceneMusicPanel(cols: Int) {
    val c = KugouTheme.colors
    val scenesState = rememberAsyncState<List<ExploreMoreApi.SceneItem>?>()
    val songsState = rememberAsyncState<List<Song>?>()
    var selected by remember { mutableStateOf<ExploreMoreApi.SceneItem?>(null) }
    var reload by remember { mutableStateOf(0) }
    var commentsSong by remember { mutableStateOf<Song?>(null) }
    commentsSong?.let { CommentsSheet(it, onClose = { commentsSong = null }) }

    LaunchedEffect(reload) {
        scenesState.load { ExploreMoreApi.fetchScenes() }
    }
    LaunchedEffect(selected?.id) {
        val target = selected ?: return@LaunchedEffect
        songsState.load { ExploreMoreApi.fetchSceneSongs(target.id, page = 1, pageSize = 40) }
    }

    when (val s = scenesState.value) {
        is Async.Idle, is Async.Loading -> StatusCardSimple("正在加载场景音乐…")
        is Async.Failure -> StatusCardSimple("场景音乐加载失败：${s.message}，点击重试", onRetry = { reload++ })
        is Async.Success -> {
            val scenes = s.value.orEmpty()
            if (scenes.isEmpty()) {
                StatusCardSimple("暂无可用场景，点击重试", onRetry = { reload++ })
            } else {
                val active = selected
                if (active != null) {
                    InlineTrackDeck(
                        title = "场景 · ${active.name}",
                        subtitle = active.subtitle,
                        songsState = songsState.value,
                        onBack = { selected = null },
                        onRetry = {
                            songsState.load { ExploreMoreApi.fetchSceneSongs(active.id, page = 1, pageSize = 40) }
                        },
                        onComments = { commentsSong = it },
                    )
                } else {
                    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            gridRows(scenes, cols).forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    row.forEach { item ->
                                        CoverGridCard(
                                            coverUrl = item.coverUrl?.replace("{size}", "300"),
                                            title = item.name,
                                            subtitle = item.subtitle.ifBlank { "点击收听场景歌单" },
                                            modifier = Modifier.weight(1f),
                                        ) { selected = item }
                                    }
                                    repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 主题歌单面板：展示酷狗官方主题歌单，选中后展开歌曲列表并可直接播放。
 */
@Composable
fun ThemePlaylistPanel(cols: Int) {
    val themesState = rememberAsyncState<List<ExploreMoreApi.ThemeItem>?>()
    val songsState = rememberAsyncState<List<Song>?>()
    var selected by remember { mutableStateOf<ExploreMoreApi.ThemeItem?>(null) }
    var reload by remember { mutableStateOf(0) }
    var commentsSong by remember { mutableStateOf<Song?>(null) }
    commentsSong?.let { CommentsSheet(it, onClose = { commentsSong = null }) }

    LaunchedEffect(reload) {
        themesState.load { ExploreMoreApi.fetchThemePlaylists() }
    }
    LaunchedEffect(selected?.id) {
        val target = selected ?: return@LaunchedEffect
        songsState.load { ExploreMoreApi.fetchThemeTracks(target.id) }
    }

    when (val s = themesState.value) {
        is Async.Idle, is Async.Loading -> StatusCardSimple("正在加载主题歌单…")
        is Async.Failure -> StatusCardSimple("主题歌单加载失败：${s.message}，点击重试", onRetry = { reload++ })
        is Async.Success -> {
            val themes = s.value.orEmpty()
            if (themes.isEmpty()) {
                StatusCardSimple("暂无主题歌单，点击重试", onRetry = { reload++ })
            } else {
                val active = selected
                if (active != null) {
                    InlineTrackDeck(
                        title = "主题 · ${active.name}",
                        subtitle = active.subtitle,
                        songsState = songsState.value,
                        onBack = { selected = null },
                        onRetry = { songsState.load { ExploreMoreApi.fetchThemeTracks(active.id) } },
                        onComments = { commentsSong = it },
                    )
                } else {
                    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            gridRows(themes, cols).forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    row.forEach { item ->
                                        CoverGridCard(
                                            coverUrl = item.coverUrl?.replace("{size}", "300"),
                                            title = item.name,
                                            subtitle = item.subtitle.ifBlank { "主题歌单" },
                                            modifier = Modifier.weight(1f),
                                        ) { selected = item }
                                    }
                                    repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * IP 专区面板：展示二次元 / 影视 / 游戏等 IP 专区，点入查看该 IP 下的关联歌单并直达歌单详情页。
 */
@Composable
fun IpZonePanel(cols: Int) {
    val c = KugouTheme.colors
    val zonesState = rememberAsyncState<List<ExploreMoreApi.IpZoneItem>?>()
    val playlistsState = rememberAsyncState<List<SquarePlaylist>?>()
    var selected by remember { mutableStateOf<ExploreMoreApi.IpZoneItem?>(null) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        zonesState.load { ExploreMoreApi.fetchIpZones() }
    }
    LaunchedEffect(selected?.id) {
        val target = selected ?: return@LaunchedEffect
        playlistsState.load { ExploreMoreApi.fetchIpPlaylists(target.id, page = 1, pageSize = 40) }
    }

    when (val s = zonesState.value) {
        is Async.Idle, is Async.Loading -> StatusCardSimple("正在加载 IP 专区…")
        is Async.Failure -> StatusCardSimple("IP 专区加载失败：${s.message}，点击重试", onRetry = { reload++ })
        is Async.Success -> {
            val zones = s.value.orEmpty()
            if (zones.isEmpty()) {
                StatusCardSimple("暂无 IP 专区，点击重试", onRetry = { reload++ })
            } else {
                val active = selected
                if (active != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            SettingsPill(label = "← 返回 IP 专区", selected = false, onClick = { selected = null })
                            BasicText(
                                text = active.name,
                                style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                            )
                        }
                        when (val ps = playlistsState.value) {
                            is Async.Idle, is Async.Loading -> StatusCardSimple("正在加载「${active.name}」歌单…")
                            is Async.Failure -> StatusCardSimple(
                                "加载失败：${ps.message}，点击重试",
                                onRetry = {
                                    playlistsState.load { ExploreMoreApi.fetchIpPlaylists(active.id, page = 1, pageSize = 40) }
                                },
                            )
                            is Async.Success -> {
                                val pls = ps.value.orEmpty()
                                if (pls.isEmpty()) {
                                    StatusCardSimple("该 IP 专区暂无歌单")
                                } else {
                                    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                        Column(
                                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            gridRows(pls, cols).forEach { row ->
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                    row.forEach { pl ->
                                                        CoverGridCard(
                                                            coverUrl = pl.coverUrl?.replace("{size}", "300"),
                                                            title = pl.name,
                                                            subtitle = if (pl.playCount > 0L) SquareApi.playCountText(pl.playCount) + " 播放" else active.name,
                                                            modifier = Modifier.weight(1f),
                                                        ) {
                                                            PageNav.openPlaylist(
                                                                pl.collectionId,
                                                                pl.name,
                                                                coverUrl = pl.coverUrl?.replace("{size}", "480").orEmpty(),
                                                            )
                                                        }
                                                    }
                                                    repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            gridRows(zones, cols).forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    row.forEach { item ->
                                        CoverGridCard(
                                            coverUrl = item.coverUrl?.replace("{size}", "300"),
                                            title = item.name,
                                            subtitle = item.subtitle.ifBlank { "IP 专区" },
                                            modifier = Modifier.weight(1f),
                                        ) { selected = item }
                                    }
                                    repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineTrackDeck(
    title: String,
    subtitle: String,
    songsState: Async<List<Song>?>,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onComments: (Song) -> Unit,
) {
    val c = KugouTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SettingsPill(label = "← 返回", selected = false, onClick = onBack)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(
                    text = title,
                    style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                )
                if (subtitle.isNotBlank()) {
                    BasicText(
                        text = subtitle,
                        style = TextStyle(color = c.muted, fontSize = 12.sp),
                    )
                }
            }
            val loadedSongs = (songsState as? Async.Success)?.value.orEmpty()
            if (loadedSongs.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(c.accent)
                        .clickable {
                            playSongsFromQueue(loadedSongs, 0, sourceLabel = title)
                        }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "播放全部 (${loadedSongs.size})",
                        style = TextStyle(color = Color.White, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        }

        when (songsState) {
            is Async.Idle, is Async.Loading -> StatusCardSimple("正在加载曲目列表…")
            is Async.Failure -> StatusCardSimple("加载失败：${songsState.message}，点击重试", onRetry = onRetry)
            is Async.Success -> {
                val songs = songsState.value.orEmpty()
                if (songs.isEmpty()) {
                    StatusCardSimple("该合集暂无可播曲目，点击重试", onRetry = onRetry)
                } else {
                    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                            songs.forEachIndexed { idx, song ->
                                DataTableRow(
                                    index = (idx + 1).toString().padStart(2, '0'),
                                    coverUrl = song.coverUrl(120),
                                    title = song.title,
                                    subtitle = song.singer,
                                    album = song.albumName,
                                    duration = song.durationText,
                                    favorite = song,
                                    onMv = { MvPromptState.request(song) },
                                    onComments = { onComments(song) },
                                    onRowClick = {
                                        playSongsFromQueue(songs, idx, sourceLabel = title)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
