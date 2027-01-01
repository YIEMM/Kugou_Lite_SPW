package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.ExploreApi
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Rank
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.rememberAsyncState
import java.util.Locale

/** 排行榜列表（Apple Music + SaltUI 通透重构：自适应封面画廊 + 页内实时搜索）。 */
@Composable
fun RankPage() {
    val c = KugouTheme.colors
    val state = rememberAsyncState<List<Rank>?>()
    var reload by remember { mutableStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    LaunchedEffect(reload) { state.load { KugouApi.ranks() } }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = coverGridColumns((maxWidth - 56.dp).value.coerceAtLeast(320f))

        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (val s = state.value) {
                is Async.Idle, is Async.Loading -> StatusBlock("正在加载排行榜…")
                is Async.Failure -> StatusBlock("加载失败：${s.message}，点击重试", onRetry = { reload++ })
                is Async.Success -> {
                    val list = s.value
                    when {
                        list == null -> StatusBlock(
                            if (KugouApi.lastNeedsLogin) "需要登录酷狗账号，点击重试"
                            else KugouApi.lastError?.takeIf { it.isNotBlank() }?.let { "加载失败：$it，点击重试" } ?: "加载失败，点击重试",
                            onRetry = { reload++ },
                        )
                        list.isEmpty() -> StatusBlock("暂无榜单")
                        else -> {
                            val trimmedQuery = searchQuery.trim()
                            val filtered = remember(list, trimmedQuery) {
                                if (trimmedQuery.isEmpty()) list
                                else {
                                    val q = trimmedQuery.lowercase(Locale.ROOT)
                                    list.filter { it.name.lowercase(Locale.ROOT).contains(q) }
                                }
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 20.dp, end = 16.dp, top = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BasicText(
                                    text = if (trimmedQuery.isEmpty()) "全部榜单 · ${list.size} 个" else "匹配 ${filtered.size} / ${list.size} 个",
                                    style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                                )
                                AppleInlineSearchBox(
                                    query = searchQuery,
                                    onQueryChange = { searchQuery = it },
                                    placeholder = "搜索排行榜",
                                    modifier = Modifier.widthIn(min = 160.dp, max = 230.dp),
                                )
                            }

                            if (filtered.isEmpty()) {
                                StatusBlock("未找到与「$trimmedQuery」匹配的榜单")
                            } else {
                                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        gridRows(filtered, cols).forEach { row ->
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                row.forEach { r ->
                                                    CoverGridCard(
                                                        coverUrl = r.coverUrl?.replace("{size}", "300"),
                                                        title = r.name,
                                                        subtitle = if (r.songCount > 0) "${r.songCount} 首" else "榜单",
                                                        modifier = Modifier.weight(1f),
                                                    ) { PageNav.openRank(r.id, r.name) }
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
        }
    }
}

/**
 * 每日推荐（Apple Music + SaltUI 通透重构）：
 * - 分段胶囊 `AppleSegmentedPills`（今日 / 风格推荐 / 历史）+ 播放全部 + 页内实时搜索；
 * - 风格推荐采用玻璃质感胶囊 chips；历史支持按日回看与快速返回。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DailyPage() {
    val c = KugouTheme.colors
    val today = rememberAsyncState<List<Song>?>()
    val style = rememberAsyncState<List<Song>>()
    val history = rememberAsyncState<List<ExploreApi.EverydayDay>>()
    var tab by remember { mutableStateOf(0) }
    var styleTag by remember { mutableStateOf("S14") }
    var pickedDay by remember { mutableStateOf<ExploreApi.EverydayDay?>(null) }
    var searchQuery by remember(tab, styleTag, pickedDay) { mutableStateOf("") }
    var todayRetry by remember { mutableStateOf(0) }
    var styleRetry by remember { mutableStateOf(0) }
    var historyRetry by remember { mutableStateOf(0) }

    LaunchedEffect(todayRetry) { today.load { KugouApi.dailyRecommend() } }
    LaunchedEffect(styleTag, styleRetry) { style.load { ExploreApi.styleRecommend(styleTag) } }
    LaunchedEffect(historyRetry) { history.load { ExploreApi.everydayHistory() } }

    val activeSongs: List<Song> = when (tab) {
        0 -> (today.value as? Async.Success)?.value.orEmpty()
        1 -> (style.value as? Async.Success)?.value.orEmpty()
        else -> pickedDay?.songs.orEmpty()
    }
    val trimmedQuery = searchQuery.trim()

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showAlbum = maxWidth.value >= TABLE_ALBUM_MIN_WIDTH_DP

        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 顶部工具栏：分段胶囊 + 播放全部 + 实时搜索框
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppleSegmentedPills(
                        tabs = listOf("今日", "风格推荐", "历史"),
                        selected = tab,
                        onSelect = { tab = it },
                    )
                    if (activeSongs.isNotEmpty()) {
                        AppleHeroActionButton(
                            text = "播放全部",
                            icon = GameIcons.Play,
                            primary = true,
                            onDark = false,
                            onClick = { playSongsFromQueue(activeSongs, 0, sourceLabel = "每日推荐", sourceAction = { PageNav.openDaily() }) },
                        )
                    }
                }
                AppleInlineSearchBox(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    placeholder = if (tab == 2 && pickedDay == null) "搜索推荐日期" else "搜索推荐歌曲",
                    modifier = Modifier.widthIn(min = 150.dp, max = 230.dp),
                )
            }

            when (tab) {
                0 -> SongTableState(
                    state = today.value,
                    emptyText = "今日暂无推荐",
                    showAlbum = showAlbum,
                    searchQuery = trimmedQuery,
                    onRetry = { todayRetry++ },
                )
                1 -> {
                    val styles = listOf("S14" to "华语流行", "S13" to "欧美", "S15" to "日语", "S16" to "韩语")
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        styles.forEach { (id, label) ->
                            val selected = id == styleTag
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (selected) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f))
                                    .border(
                                        1.dp,
                                        if (selected) c.accent.copy(alpha = 0.50f) else Color.White.copy(alpha = 0.09f),
                                        RoundedCornerShape(999.dp),
                                    )
                                    .clickable { styleTag = id }
                                    .padding(horizontal = 13.dp, vertical = 5.dp),
                            ) {
                                BasicText(
                                    text = label,
                                    style = TextStyle(
                                        color = if (selected) c.text else c.muted,
                                        fontSize = 12.5.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    SongTableState(
                        state = style.value,
                        emptyText = "该风格暂无推荐",
                        showAlbum = showAlbum,
                        searchQuery = trimmedQuery,
                        onRetry = { styleRetry++ },
                    )
                }
                else -> {
                    when (val hs = history.value) {
                        is Async.Idle, is Async.Loading -> StatusBlock("正在加载推荐历史…")
                        is Async.Failure -> StatusBlock("加载失败：${hs.message}，点击重试", onRetry = { historyRetry++ })
                        is Async.Success -> {
                            val days = hs.value
                            val day = pickedDay
                            if (day == null) {
                                val filteredDays = remember(days, trimmedQuery) {
                                    if (trimmedQuery.isEmpty()) days
                                    else {
                                        val q = trimmedQuery.lowercase(Locale.ROOT)
                                        days.filter { it.title.lowercase(Locale.ROOT).contains(q) }
                                    }
                                }
                                when {
                                    days.isEmpty() -> StatusBlock("暂无推荐历史")
                                    filteredDays.isEmpty() -> StatusBlock("未找到与「$trimmedQuery」匹配的推荐日期")
                                    else -> SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                            filteredDays.forEach { d ->
                                                CollectionRow(
                                                    coverUrl = d.songs.firstOrNull()?.coverUrl(240),
                                                    title = d.title,
                                                    subtitle = "${d.songs.size} 首",
                                                    onClick = { pickedDay = d },
                                                )
                                            }
                                        }
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .height(30.dp)
                                            .clip(RoundedCornerShape(15.dp))
                                            .background(Color.White.copy(alpha = 0.08f))
                                            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(15.dp))
                                            .clickable { pickedDay = null }
                                            .padding(horizontal = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        KugouIcon(GameIcons.Prev, size = 12.dp, tint = c.text)
                                        BasicText(
                                            text = "返回日期",
                                            style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                        )
                                    }
                                    BasicText(
                                        text = "${day.title} · ${day.songs.size} 首",
                                        style = TextStyle(color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                SongTableState(
                                    state = Async.Success(day.songs),
                                    emptyText = "该日无曲目",
                                    showAlbum = showAlbum,
                                    searchQuery = trimmedQuery,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 歌曲表格状态渲染（Daily 页内部复用，支持页内搜索与重试）。 */
@Composable
private fun SongTableState(
    state: Async<List<Song>?>,
    emptyText: String,
    showAlbum: Boolean = true,
    searchQuery: String = "",
    onRetry: (() -> Unit)? = null,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> StatusBlock("正在加载…")
        is Async.Failure -> StatusBlock("加载失败：${s.message}，点击重试", onRetry = onRetry)
        is Async.Success -> {
            val list = s.value
            when {
                list == null -> StatusBlock(
                    if (KugouApi.lastNeedsLogin) "需要登录酷狗账号，点击重试"
                    else KugouApi.lastError?.takeIf { it.isNotBlank() }?.let { "加载失败：$it，点击重试" } ?: "加载失败，点击重试",
                    onRetry = onRetry,
                )
                list.isEmpty() -> StatusBlock(emptyText)
                else -> {
                    val filteredIndexed = remember(list, searchQuery) {
                        if (searchQuery.isEmpty()) {
                            list.mapIndexed { idx, song -> idx to song }
                        } else {
                            val q = searchQuery.lowercase(Locale.ROOT)
                            list.mapIndexedNotNull { idx, song ->
                                val hit = song.title.lowercase(Locale.ROOT).contains(q) ||
                                    song.singer.lowercase(Locale.ROOT).contains(q) ||
                                    (song.albumName?.lowercase(Locale.ROOT)?.contains(q) == true)
                                if (hit) idx to song else null
                            }
                        }
                    }
                    if (filteredIndexed.isEmpty()) {
                        StatusBlock("未找到与「$searchQuery」匹配的歌曲")
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            filteredIndexed.forEach { (origIdx, song) ->
                                DataTableRow(
                                    index = String.format(Locale.ROOT, "%02d", origIdx + 1),
                                    coverUrl = song.coverUrl(120),
                                    title = song.title,
                                    subtitle = song.singer,
                                    album = song.albumName,
                                    duration = song.durationText,
                                    showAlbum = showAlbum,
                                    onRowClick = { playSongsFromQueue(list, origIdx, sourceLabel = "每日推荐", sourceAction = { PageNav.openDaily() }) },
                                    favorite = song,
                                    onMv = { requestMv(song) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
