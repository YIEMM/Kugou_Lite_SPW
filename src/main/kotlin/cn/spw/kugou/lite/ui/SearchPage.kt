package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.AlbumBrief
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Playlist
import cn.spw.kugou.lite.sidecar.SearchApi
import cn.spw.kugou.lite.sidecar.SearchResult
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/** 搜索结果的默认封面网格列数。 */
private const val SEARCH_GRID_COLUMNS = 3

// ============================================================
// 单曲 tab 分页纯逻辑（SearchPagingTest 钉住）
// ============================================================

/** footer 几何判定的提前量（px）：footer 顶部进入视口底缘下方 200px（≈ 末尾三行）就先触发。 */
internal const val SEARCH_FOOTER_SLACK_PX = 200f

internal fun searchNextPage(pagesLoaded: Int): Int = if (pagesLoaded < 1) 1 else pagesLoaded + 1

internal fun searchMergeSongs(existing: List<Song>, batch: List<Song>): List<Song> {
    val seen = HashSet<String>(existing.size * 2)
    existing.forEach { song -> if (song.hash.isNotBlank()) seen.add(song.hash.trim()) }
    return buildList {
        addAll(existing)
        batch.forEach { song ->
            val key = song.hash.trim().takeIf { it.isNotEmpty() }
            if (key == null || seen.add(key)) {
                add(song)
            }
        }
    }
}

internal fun searchHasMore(total: Int, loaded: Int): Boolean =
    loaded > 0 && total > 0 && loaded < total

internal fun searchPageOrError(pageResult: SearchResult?): SearchResult =
    pageResult ?: error("搜索暂时不可用，请稍后重试")

internal fun searchFooterReached(
    footerY: Float,
    rootHeightPx: Int,
    slackPx: Float = SEARCH_FOOTER_SLACK_PX,
): Boolean {
    if (rootHeightPx <= 0) return false
    return footerY < rootHeightPx + slackPx
}

internal fun searchPageIsStale(requestGen: Int, currentGen: Int): Boolean =
    requestGen != currentGen

/** 跨页预填搜索词（如主页歌曲名连点 3 次或右键菜单直达搜索）。 */
internal object SearchPrefill {
    var keyword: String? = null
    fun consume(): String? = keyword.also { keyword = null }?.trim()?.takeIf { it.isNotEmpty() }
}

/** 顶栏搜索框与搜索页共享的实时搜索状态。 */
internal object HubSearchState {
    var keyword by mutableStateOf("")
    var submitted by mutableStateOf("")
    var submitTick by mutableStateOf(0)

    fun submit(raw: String = keyword) {
        val q = raw.trim()
        if (q.isEmpty()) return
        keyword = q
        submitted = q
        submitTick++
    }

    fun clear() {
        keyword = ""
        submitted = ""
    }
}

/**
 * 搜索页（与顶栏胶囊搜索框一体化）：
 * - 输入直接在顶栏胶囊搜索框内完成，页面不再重复堆第二个搜索框；
 * - 空态热搜词玻璃胶囊（前三名带序号强调）；
 * - 输入态 300ms 防抖建议列表；
 * - 结果态分段胶囊 `AppleSegmentedPills`（单曲 / 歌手 / 专辑 / 歌单 / 有声书）+ 自适应 3/4 列网格。
 */
@Composable
fun SearchPage(onPick: (Song, List<Song>, Int) -> Unit) {
    val keyword = HubSearchState.keyword
    val submitted = HubSearchState.submitted
    val submitTick = HubSearchState.submitTick
    var selectedTab by remember { mutableStateOf(0) }

    val songState = rememberAsyncState<SearchResult?>()
    val artistState = rememberAsyncState<List<cn.spw.kugou.lite.sidecar.Artist>>()
    val albumState = rememberAsyncState<SearchApi.SearchPage<AlbumBrief>?>()
    val specialState = rememberAsyncState<SearchApi.SearchPage<Playlist>?>()
    val hotState = rememberAsyncState<List<String>>()
    val suggestState = rememberAsyncState<List<String>>()

    var songPagesLoaded by remember { mutableStateOf(0) }
    var songMoreLoading by remember { mutableStateOf(false) }
    var songMoreError by remember { mutableStateOf<String?>(null) }
    var songFooterY by remember { mutableStateOf(Float.POSITIVE_INFINITY) }
    var songRetryTick by remember { mutableStateOf(0) }
    var songMergedTick by remember { mutableStateOf(0) }
    var songSearchGen by remember { mutableStateOf(0) }

    fun resetSongPaging() {
        songSearchGen++
        songPagesLoaded = 0
        songMoreLoading = false
        songMoreError = null
        songFooterY = Float.POSITIVE_INFINITY
        songRetryTick = 0
        songMergedTick = 0
    }

    // 每次顶栏或页面内提交新搜索词时，重置各 Tab 缓存与单曲分页
    LaunchedEffect(submitTick) {
        if (submitTick == 0 || submitted.isBlank()) return@LaunchedEffect
        selectedTab = 0
        resetSongPaging()
        songState.reset()
        artistState.reset()
        albumState.reset()
        specialState.reset()
    }

    // 清空关键词时顺带重置分页状态
    LaunchedEffect(submitted) {
        if (submitted.isBlank()) {
            resetSongPaging()
        }
    }

    fun loadMoreSongs() {
        if (submitted.isBlank()) return
        val current = (songState.value as? Async.Success)?.value ?: return
        if (songMoreLoading || songMoreError != null) return
        if (!searchHasMore(current.total, current.songs.size)) return
        val page = searchNextPage(songPagesLoaded)
        val query = submitted
        val gen = songSearchGen
        songMoreLoading = true
        songMoreError = null
        ApiExec.runScoped(scope = "page:search", onResult = { result ->
            if (searchPageIsStale(gen, songSearchGen)) return@runScoped
            songMoreLoading = false
            result.fold(
                onSuccess = { pageResult ->
                    if (query != submitted) return@fold
                    val existing = (songState.value as? Async.Success)?.value ?: return@fold
                    val merged = searchMergeSongs(existing.songs, pageResult.songs)
                    val total = if (pageResult.total > 0) pageResult.total else existing.total
                    songPagesLoaded = page
                    songState.value = Async.Success(SearchResult(merged, total))
                    songMergedTick++
                    Diag.info(
                        "search-ext",
                        "单曲翻页 p$page → 上游 ${pageResult.songs.size} 首，新增 ${merged.size - existing.songs.size} 首（累计 ${merged.size}/$total）",
                    )
                },
                onFailure = { e ->
                    songMoreError = e.message ?: "请求失败"
                    Diag.warn("search-ext", "单曲翻页失败：${e.message}")
                },
            )
        }) {
            searchPageOrError(KugouApi.search(query, page = page))
        }
    }

    LaunchedEffect(Unit) {
        hotState.load { SearchApi.hotWords() }
        val prefill = SearchPrefill.consume()
        if (prefill != null) {
            HubSearchState.submit(prefill)
        }
    }

    LaunchedEffect(keyword) {
        suggestState.reset()
        kotlinx.coroutines.delay(300)
        if (keyword.isNotBlank() && keyword != submitted) {
            suggestState.load { SearchApi.suggest(keyword) }
        }
    }

    LaunchedEffect(submitted, selectedTab, submitTick) {
        if (submitted.isBlank()) return@LaunchedEffect
        when (selectedTab) {
            0 -> if (shouldLoadForTab(songState.value)) {
                songPagesLoaded = 1
                songState.load { KugouApi.search(submitted) }
            }
            1 -> if (shouldLoadForTab(artistState.value)) {
                artistState.load { SearchApi.searchArtists(submitted) }
            }
            2 -> if (shouldLoadForTab(albumState.value)) {
                albumState.load { SearchApi.searchAlbums(submitted) }
            }
            3 -> if (shouldLoadForTab(specialState.value)) {
                specialState.load { SearchApi.searchSpecial(submitted) }
            }
        }
    }

    val showResults = submitted.isNotBlank()
    val suggestLoaded = (suggestState.value as? Async.Success)?.value
    val showSuggest = !showResults && keyword.isNotBlank() && !suggestLoaded.isNullOrEmpty()
    val showHot = !showResults && !showSuggest
    val c = KugouTheme.colors

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showAlbum = maxWidth.value >= TABLE_ALBUM_MIN_WIDTH_DP
        val gridCols = if (maxWidth >= 740.dp) 4 else SEARCH_GRID_COLUMNS

        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                // 空态：热搜词
                showHot -> {
                    when (val h = hotState.value) {
                        is Async.Success -> if (h.value.isNotEmpty()) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                BasicText(
                                    text = "大家都在搜",
                                    style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                                    modifier = Modifier.padding(horizontal = 4.dp),
                                )
                                SaltCard(Modifier.fillMaxWidth()) {
                                    FlowRow(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 14.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        h.value.take(20).forEachIndexed { idx, word ->
                                            HotChip(word = word, rank = idx + 1) {
                                                HubSearchState.submit(word)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        else -> Unit
                    }
                }

                // 输入态：实时建议
                showSuggest -> {
                    val list = (suggestState.value as Async.Success).value
                    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                            list.take(10).forEach { hint ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { HubSearchState.submit(hint) }
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    KugouIcon(GameIcons.Search, size = 15.dp, tint = c.muted)
                                    BasicText(
                                        text = hint,
                                        style = TextStyle(color = c.text, fontSize = 14.sp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                // 结果态：分段胶囊 Tab + 自适应内容区
                showResults -> {
                    val songTotal = (songState.value as? Async.Success)?.value?.total?.takeIf { it > 0 }
                    val albumTotal = (albumState.value as? Async.Success)?.value?.total?.takeIf { it > 0 }
                    val specialTotal = (specialState.value as? Async.Success)?.value?.total?.takeIf { it > 0 }
                    val tabs = listOf(
                        "单曲" + (songTotal?.let { " $it" } ?: ""),
                        "歌手",
                        "专辑" + (albumTotal?.let { " $it" } ?: ""),
                        "歌单" + (specialTotal?.let { " $it" } ?: ""),
                        "有声书",
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppleSegmentedPills(
                            tabs = tabs,
                            selected = selectedTab,
                            onSelect = { selectedTab = it },
                        )
                    }

                    when (selectedTab) {
                        0 -> {
                            SongResultList(submitted, songState.value, showAlbum, onPick)
                            val windowHeightPx = LocalWindowInfo.current.containerSize.height
                            val success = songState.value as? Async.Success
                            val loadedSongs = success?.value?.songs
                            if (loadedSongs != null && loadedSongs.isNotEmpty() &&
                                searchHasMore(success.value.total, loadedSongs.size)
                            ) {
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(1.dp)
                                        .onGloballyPositioned { coord ->
                                            songFooterY = coord.positionInRoot().y
                                        },
                                )
                                when {
                                    songMoreLoading -> Row(
                                        Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                        horizontalArrangement = Arrangement.Center,
                                    ) {
                                        Text3("正在加载更多…", color = c.muted)
                                    }
                                    songMoreError != null -> Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                songMoreError = null
                                                songRetryTick++
                                            }
                                            .padding(vertical = 10.dp),
                                        horizontalArrangement = Arrangement.Center,
                                    ) {
                                        Text3("加载失败，点击重试", color = c.text)
                                    }
                                }
                                LaunchedEffect(songFooterY, songRetryTick, songMergedTick, submitted) {
                                    if (songMoreError != null) return@LaunchedEffect
                                    if (!searchFooterReached(songFooterY, windowHeightPx)) return@LaunchedEffect
                                    loadMoreSongs()
                                }
                            }
                        }
                        1 -> ArtistGrid(artistState.value, gridCols)
                        2 -> AlbumGrid(albumState.value, gridCols)
                        3 -> SpecialGrid(specialState.value, gridCols)
                        4 -> AudiobookSearchSection(
                            keyword = submitted,
                            active = selectedTab == 4,
                            requestKey = submitted.hashCode(),
                            onOpenAlbum = { PageNav.openAudiobookAlbum(it) },
                        )
                    }
                }
            }
        }
    }
}

/** 搜索结果·单曲：DataTableRow 列表，行点击进播放队列。 */
@Composable
private fun SongResultList(
    query: String,
    state: Async<SearchResult?>,
    showAlbum: Boolean,
    onPick: (Song, List<Song>, Int) -> Unit,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> StatusCard("正在搜索…")
        is Async.Failure -> StatusCard("搜索失败：${s.message}")
        is Async.Success -> {
            val result = s.value
            when {
                result == null -> StatusCard(
                    if (KugouApi.lastNeedsLogin) "需要先登录酷狗账号（设置 → 扫码登录）"
                    else KugouApi.lastError?.takeIf { it.isNotBlank() }?.let { "搜索失败：$it" } ?: "搜索失败，请稍后重试",
                )
                result.songs.isEmpty() -> StatusCard("没有找到「$query」相关的歌曲")
                else -> {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        result.songs.forEachIndexed { index, song ->
                            DataTableRow(
                                index = String.format(Locale.ROOT, "%02d", index + 1),
                                coverUrl = song.coverUrl(120),
                                title = song.title,
                                subtitle = song.singer,
                                album = song.albumName,
                                duration = song.durationText,
                                showAlbum = showAlbum,
                                onRowClick = { onPick(song, result.songs, index) },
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

/** 搜索结果·歌手网格。 */
@Composable
private fun ArtistGrid(state: Async<List<cn.spw.kugou.lite.sidecar.Artist>>, cols: Int) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> StatusCard("正在搜索…")
        is Async.Failure -> StatusCard("搜索失败：${s.message}")
        is Async.Success -> {
            val artists = s.value
            if (artists.isEmpty()) {
                StatusCard("没有找到相关歌手")
            } else {
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        gridRows(artists, cols).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { artist ->
                                    CoverGridCard(
                                        coverUrl = null,
                                        title = artist.name,
                                        subtitle = "歌手",
                                        modifier = Modifier.weight(1f),
                                    ) { PageNav.openArtist(artist.id, artist.name) }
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

/** 搜索结果·专辑网格。 */
@Composable
private fun AlbumGrid(state: Async<SearchApi.SearchPage<AlbumBrief>?>, cols: Int) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> StatusCard("正在搜索…")
        is Async.Failure -> StatusCard("搜索失败：${s.message}")
        is Async.Success -> {
            val page = s.value
            if (page == null || page.items.isEmpty()) {
                StatusCard("没有找到相关专辑")
            } else {
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        gridRows(page.items, cols).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { album ->
                                    CoverGridCard(
                                        coverUrl = album.coverAt(300),
                                        title = album.name,
                                        subtitle = album.artist,
                                        modifier = Modifier.weight(1f),
                                    ) { PageNav.openAlbum(album.id, album.name) }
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

/** 搜索结果·歌单网格。 */
@Composable
private fun SpecialGrid(state: Async<SearchApi.SearchPage<Playlist>?>, cols: Int) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> StatusCard("正在搜索…")
        is Async.Failure -> StatusCard("搜索失败：${s.message}")
        is Async.Success -> {
            val page = s.value
            if (page == null || page.items.isEmpty()) {
                StatusCard(
                    if (KugouApi.lastNeedsLogin) "需要先登录酷狗账号"
                    else "没有找到相关歌单",
                )
            } else {
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        gridRows(page.items, cols).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { pl ->
                                    CoverGridCard(
                                        coverUrl = pl.coverAt(300),
                                        title = pl.name,
                                        subtitle = "${pl.songCount} 首",
                                        modifier = Modifier.weight(1f),
                                    ) { PageNav.openPlaylist(pl.id, pl.name, coverUrl = pl.coverAt(480).orEmpty()) }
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

/** 热搜词玻璃胶囊（前三名带微弱序号提示）。 */
@Composable
private fun HotChip(word: String, rank: Int, onClick: () -> Unit) {
    val c = KugouTheme.colors
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color.White.copy(alpha = 0.07f))
            .border(1.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (rank <= 3) {
            BasicText(
                text = "$rank",
                style = TextStyle(color = c.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold),
            )
        }
        BasicText(
            text = word,
            style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 状态提示卡片。 */
@Composable
private fun StatusCard(message: String) {
    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(Modifier.fillMaxWidth().padding(18.dp)) {
            Text3(text = message, color = KugouTheme.colors.muted)
        }
    }
}

/**
 * 自绘文本（跨页面复用）。
 */
@Composable
internal fun Text3(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(color = color, fontSize = 14.sp),
        maxLines = maxLines,
        overflow = overflow,
    )
}
