package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.sidecar.Album
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/**
 * 专辑页（Apple Music 风格沉浸式重构）：
 * - 顶部封面主色模糊氛围 Hero + 184dp 圆角大封面 + 粗体标题/可点击歌手 + 播放/随机播放大按钮；
 * - 中部曲目列表（复用 DataTableRow，支持右键菜单、收藏与 MV）；
 * - 底部 Apple 风格极简发行日期与总时长注脚。
 */
@Composable
fun AlbumPage() {
    val albumId = PageNav.albumId
    val c = KugouTheme.colors
    val detailState = rememberAsyncState<Album?>()
    val songsState = rememberAsyncState<List<Song>?>()
    var searchQuery by remember(albumId) { mutableStateOf("") }
    var firstScreenRetry by remember { mutableStateOf(0) }

    LaunchedEffect(albumId, firstScreenRetry) {
        detailState.load { if (albumId.isBlank()) null else KugouApi.albumDetail(albumId) }
        songsState.load { if (albumId.isBlank()) emptyList() else KugouApi.albumSongs(albumId) }
    }

    val album = (detailState.value as? Async.Success)?.value
    val songs = (songsState.value as? Async.Success)?.value.orEmpty()
    val coverUrl = album?.coverUrl(480) ?: songs.firstOrNull()?.coverUrl(480)
    val heroImages = rememberRecognizeCardImages(coverUrl)
    val albumTitle = album?.name?.takeIf { it.isNotBlank() } ?: PageNav.detailTitle.ifBlank { "专辑" }
    val primaryArtist = songs.firstOrNull()?.artists?.firstOrNull { it.clickable }
    val artistName = album?.artist?.takeIf { it.isNotBlank() } ?: songs.firstOrNull()?.singer.orEmpty()
    val totalMinutes = remember(songs) {
        val sec = songs.sumOf { it.durationSec.coerceAtLeast(0) }
        if (sec >= 60) sec / 60 else 0
    }

    Column(Modifier.fillMaxWidth().padding(bottom = 88.dp)) {
        // Apple Music 风格沉浸式专辑 Hero
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(c.cardBackground)
                .border(1.dp, c.line, RoundedCornerShape(18.dp)),
        ) {
            if (heroImages != null) {
                Image(
                    bitmap = heroImages.blurred,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
            }
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = if (heroImages != null) 0.28f else 0.04f),
                            0.55f to Color.Black.copy(alpha = if (heroImages != null) 0.56f else 0.08f),
                            1f to c.cardBackground.copy(alpha = if (heroImages != null) 0.94f else 1f),
                        ),
                    ),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                // 184dp 大尺寸圆角专辑封面
                Box(
                    modifier = Modifier
                        .size(184.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.coverPlaceholder)
                        .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(14.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (heroImages != null) {
                        Image(
                            bitmap = heroImages.sharp,
                            contentDescription = albumTitle,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        KugouIcon(GameIcons.Music, size = 44.dp, tint = c.faint)
                    }
                }

                // 右侧元数据与操作按钮
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val badge = album?.type?.takeIf { it.isNotBlank() } ?: "专辑"
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (heroImages != null) Color.White.copy(alpha = 0.16f) else c.subtle,
                            )
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        BasicText(
                            text = badge.uppercase(),
                            style = TextStyle(
                                color = if (heroImages != null) Color.White.copy(alpha = 0.9f) else c.muted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.6.sp,
                            ),
                        )
                    }

                    BasicText(
                        text = albumTitle,
                        style = TextStyle(
                            color = if (heroImages != null) Color.White else c.text,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold,
                            lineHeight = 34.sp,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    if (artistName.isNotBlank()) {
                        BasicText(
                            text = artistName,
                            style = TextStyle(
                                color = if (heroImages != null) c.accent.copy(alpha = 0.95f) else c.accent,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = if (primaryArtist != null) {
                                Modifier.clickable { PageNav.openArtist(primaryArtist.id, primaryArtist.name) }
                            } else {
                                Modifier
                            },
                        )
                    }

                    val meta = buildList {
                        album?.publishDate?.takeIf { it.isNotBlank() }?.let { add(it) }
                        val cnt = if (songs.isNotEmpty()) songs.size else album?.songCount ?: 0
                        if (cnt > 0) add("$cnt 首歌曲")
                        if (totalMinutes > 0) add("约 $totalMinutes 分钟")
                    }.joinToString(" · ")
                    if (meta.isNotBlank()) {
                        BasicText(
                            text = meta,
                            style = TextStyle(
                                color = if (heroImages != null) Color.White.copy(alpha = 0.72f) else c.muted,
                                fontSize = 13.sp,
                            ),
                            maxLines = 1,
                        )
                    }

                    Spacer(Modifier.height(6.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppleHeroActionButton(
                            text = "播放",
                            icon = GameIcons.Play,
                            primary = true,
                            enabled = songs.isNotEmpty(),
                            onDark = heroImages != null,
                            onClick = {
                                if (songs.isNotEmpty()) {
                                    val jump = if (albumId.isNotBlank()) ({ PageNav.openAlbum(albumId, albumTitle) }) else null
                                    playSongsFromQueue(songs, 0, sourceLabel = albumTitle, sourceAction = jump)
                                }
                            },
                        )
                        AppleHeroActionButton(
                            text = "随机播放",
                            icon = GameIcons.Sort,
                            primary = false,
                            enabled = songs.isNotEmpty(),
                            onDark = heroImages != null,
                            onClick = {
                                if (songs.isNotEmpty()) {
                                    val jump = if (albumId.isNotBlank()) ({ PageNav.openAlbum(albumId, albumTitle) }) else null
                                    playSongsFromQueue(songs.shuffled(), 0, sourceLabel = albumTitle, sourceAction = jump)
                                }
                            },
                        )
                    }
                }
            }
        }

        // 曲目列表标题 + 专辑内实时搜索框
        val trimmedQuery = searchQuery.trim()
        val filteredIndexed = remember(songs, trimmedQuery) {
            if (trimmedQuery.isEmpty()) {
                songs.mapIndexed { idx, song -> idx to song }
            } else {
                val q = trimmedQuery.lowercase(Locale.ROOT)
                songs.mapIndexedNotNull { idx, song ->
                    val hit = song.title.lowercase(Locale.ROOT).contains(q) ||
                        song.singer.lowercase(Locale.ROOT).contains(q)
                    if (hit) idx to song else null
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 16.dp, top = 12.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = if (trimmedQuery.isEmpty()) "曲目列表" else "匹配 ${filteredIndexed.size} / ${songs.size} 首",
                style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
            )
            AppleInlineSearchBox(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "搜索专辑内曲目",
                modifier = Modifier.widthIn(min = 160.dp, max = 230.dp),
            )
        }

        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            when (val s = songsState.value) {
                is Async.Idle, is Async.Loading -> ListRow("正在加载专辑曲目…", "")
                is Async.Failure -> ListRow("加载失败：${s.message}（点击重试）", "", onClick = { firstScreenRetry++ })
                is Async.Success -> {
                    val list = s.value
                    when {
                        list == null -> ListRow(
                            if (KugouApi.lastNeedsLogin) "需要登录酷狗账号（点击重试）"
                            else "加载失败：${KugouApi.lastError ?: "未知错误"}（点击重试）",
                            "",
                            onClick = { firstScreenRetry++ },
                        )
                        list.isEmpty() -> ListRow("该专辑暂无曲目", "")
                        filteredIndexed.isEmpty() -> ListRow("未找到与「$trimmedQuery」匹配的曲目", "")
                        else -> filteredIndexed.forEach { (origIdx, song) ->
                            DataTableRow(
                                index = (origIdx + 1).toString().padStart(2, '0'),
                                coverUrl = song.coverUrl(120) ?: album?.coverUrl(120),
                                title = song.title,
                                subtitle = song.singer,
                                album = null,
                                duration = song.durationText,
                                showAlbum = false,
                                onRowClick = {
                                    val jump = if (albumId.isNotBlank()) ({ PageNav.openAlbum(albumId, albumTitle) }) else null
                                    playSongsFromQueue(list, origIdx, sourceLabel = albumTitle, sourceAction = jump)
                                },
                                favorite = song,
                                onMv = { requestMv(song) },
                            )
                        }
                    }
                }
            }
        }

        // Apple Music 风格底部发行注脚
        if (songs.isNotEmpty() || album?.publishDate != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                album?.publishDate?.takeIf { it.isNotBlank() }?.let {
                    BasicText(
                        text = "发行日期：$it",
                        style = TextStyle(color = c.faint, fontSize = 12.sp),
                    )
                }
                if (songs.isNotEmpty()) {
                    val durSummary = if (totalMinutes > 0) " · 共约 $totalMinutes 分钟" else ""
                    BasicText(
                        text = "${songs.size} 首歌曲$durSummary",
                        style = TextStyle(color = c.faint, fontSize = 12.sp),
                    )
                }
            }
        }
    }
}

/** Apple Music 风格圆角胶囊主/次操作按钮（供专辑页与歌手页复用）。 */
@Composable
internal fun AppleHeroActionButton(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    primary: Boolean,
    enabled: Boolean = true,
    onDark: Boolean = true,
    onClick: () -> Unit,
) {
    val c = KugouTheme.colors
    val bg = when {
        !enabled -> c.subtle.copy(alpha = 0.45f)
        primary -> c.accent
        onDark -> Color.White.copy(alpha = 0.16f)
        else -> c.subtle
    }
    val fg = when {
        !enabled -> c.faint
        primary -> Color.White
        onDark -> Color.White
        else -> c.text
    }
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .height(38.dp)
            .clip(shape)
            .background(bg)
            .then(
                if (!primary && onDark && enabled) {
                    Modifier.border(1.dp, Color.White.copy(alpha = 0.22f), shape)
                } else {
                    Modifier
                },
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        KugouIcon(icon, size = 15.dp, tint = fg)
        BasicText(
            text = text,
            style = TextStyle(
                color = fg,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            maxLines = 1,
        )
    }
}
