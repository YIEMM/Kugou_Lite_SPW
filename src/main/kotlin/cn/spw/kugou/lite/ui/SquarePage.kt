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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.ExploreApi
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.SquareApi
import cn.spw.kugou.lite.sidecar.SquarePlaylist
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/**
 * 歌单广场（Apple Music + SaltUI 原生通透重构）：
 * - 分段胶囊主分类 `AppleSegmentedPills`（精选 + 5 大父分类）；
 * - 玻璃质感子标签 chips（选中态带主题色微光边框）；
 * - 自适应 3/4 列封面画廊 + 底部玻璃「加载更多」胶囊。
 */
@Composable
fun SquarePage() {
    val tagsState = rememberAsyncState<SquareApi.TagsPage>()
    val listState = rememberAsyncState<SquareApi.SquarePage>()
    var mode by remember { mutableStateOf(0) } // 0=歌单广场 1=场景音乐 2=主题歌单 3=IP专区
    var tab by remember { mutableStateOf(0) }
    var activeTag by remember { mutableStateOf("0") }
    var page by remember { mutableStateOf(1) }
    var loaded by remember { mutableStateOf(ArrayList<SquarePlaylist>()) }
    var hasNext by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var moreError by remember { mutableStateOf<String?>(null) }
    var listToken by remember { mutableStateOf(0) }
    var tagsReload by remember { mutableStateOf(0) }

    LaunchedEffect(tagsReload) { tagsState.load { SquareApi.tagsPage() } }

    val tagsPage = (tagsState.value as? Async.Success)?.value
    val groups = tagsPage?.groups.orEmpty()
    val tabs = listOf("精选") + groups.take(5).map { it.name }

    fun reload() {
        page = 1
        loaded = ArrayList()
        hasNext = true
        loadingMore = false
        moreError = null
        listToken++
        listState.load { SquareApi.playlists(categoryId = activeTag, page = 1) }
    }

    LaunchedEffect(activeTag) { reload() }

    LaunchedEffect(listState.value) {
        val s = listState.value
        if (s is Async.Success) {
            loaded = ArrayList(s.value.items)
            hasNext = s.value.hasNext
        }
    }

    fun loadMore() {
        if (loadingMore) return
        loadingMore = true
        moreError = null
        val next = page + 1
        val token = listToken
        ApiExec.runScoped(scope = "page:square", onResult = { res ->
            if (!squareLoadMoreApplies(token, listToken)) return@runScoped
            loadingMore = false
            res.fold(
                onSuccess = { r ->
                    if (r.failed) {
                        moreError = "加载失败：${KugouApi.lastError ?: "网络异常"}，点击重试"
                        Diag.warn("square", "广场第 $next 页加载失败：${KugouApi.lastError}")
                    } else {
                        page = next
                        loaded = ArrayList(appendSquarePage(loaded, r))
                        hasNext = r.hasNext
                    }
                },
                onFailure = { e ->
                    moreError = "加载失败：${e.message ?: "网络异常"}，点击重试"
                    Diag.warn("square", "广场第 $next 页加载异常：${e.message}")
                },
            )
        }) { SquareApi.playlists(categoryId = activeTag, page = next) }
    }

    val c = KugouTheme.colors
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = if (maxWidth >= 740.dp) 4 else SQUARE_GRID_COLUMNS

        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 顶层发现模式切换：歌单广场 / 场景音乐 / 主题歌单 / IP 专区
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppleSegmentedPills(
                    tabs = listOf("歌单广场", "场景音乐", "主题歌单", "IP 专区"),
                    selected = mode,
                    onSelect = { mode = it },
                )
            }

            when (mode) {
                1 -> SceneMusicPanel(cols = cols)
                2 -> ThemePlaylistPanel(cols = cols)
                3 -> IpZonePanel(cols = cols)
                else -> {
            if (tabs.size > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppleSegmentedPills(
                        tabs = tabs,
                        selected = tab,
                        onSelect = { idx ->
                            tab = idx
                            activeTag = if (idx == 0) "0" else groups.getOrNull(idx - 1)?.tagId ?: "0"
                        },
                    )
                }
            } else if (tagsPage?.failed == true) {
                Text3(
                    text = "分类标签加载失败，点击重试",
                    color = c.muted,
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clickable { tagsReload++ },
                )
            }

            // 子标签 chips
            val children = if (tab > 0) groups.getOrNull(tab - 1)?.children.orEmpty() else emptyList()
            if (children.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    children.take(16).forEach { child ->
                        TagChip(child.name, child.tagId == activeTag) {
                            activeTag = child.tagId
                        }
                    }
                }
            }

            when (val s = listState.value) {
                is Async.Idle, is Async.Loading -> if (loaded.isEmpty()) StatusCardSimple("正在加载歌单…")
                is Async.Failure -> if (loaded.isEmpty()) {
                    StatusCardSimple("加载失败：${s.message}，点击重试", onRetry = { reload() })
                }
                is Async.Success -> Unit
            }

            if (loaded.isNotEmpty()) {
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        gridRows(loaded, cols).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                row.forEach { pl ->
                                    CoverGridCard(
                                        coverUrl = pl.coverUrl?.replace("{size}", "300"),
                                        title = pl.name,
                                        subtitle = SquareApi.playCountText(pl.playCount) + " 播放",
                                        modifier = Modifier.weight(1f),
                                    ) { PageNav.openPlaylist(pl.collectionId, pl.name, coverUrl = pl.coverUrl?.replace("{size}", "480").orEmpty()) }
                                }
                                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }

                if (hasNext) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color.White.copy(alpha = 0.08f))
                                .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(18.dp))
                                .clickable(enabled = !loadingMore) { loadMore() }
                                .padding(horizontal = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = if (loadingMore) "正在加载更多…" else "加载更多歌单",
                                style = TextStyle(
                                    color = if (loadingMore) c.faint else c.text,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                            )
                        }
                    }
                }

                moreError?.let { err ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !loadingMore) { loadMore() }
                            .padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Text3(text = err, color = c.muted)
                    }
                }
            } else if ((listState.value as? Async.Success)?.value?.failed == true) {
                StatusCardSimple("加载失败，点击重试", onRetry = { reload() })
            } else if (listState.value is Async.Success) {
                StatusCardSimple("这个分类暂时没有歌单")
            }
                }
            }
        }
    }
}

/**
 * 播放历史（Apple Music + SaltUI 原生通透重构）：
 * - 顶部操作栏（已加载条数 + 播放全部胶囊 + 实时页内搜索框）；
 * - 按日期分组的原生通透列表 + bp 游标自动触底翻页。
 */
@Composable
fun HistoryPage() {
    val state = rememberAsyncState<ExploreApi.HistoryPage>()
    var entries by remember { mutableStateOf<List<ExploreApi.HistoryEntry>>(emptyList()) }
    var nextBp by remember { mutableStateOf<String?>(null) }
    var requestedBp by remember { mutableStateOf<String?>(null) }
    var pagesLoaded by remember { mutableStateOf(0) }
    var lastPageAddedNothing by remember { mutableStateOf(false) }
    var moreLoading by remember { mutableStateOf(false) }
    var moreError by remember { mutableStateOf<String?>(null) }
    var footerY by remember { mutableStateOf(Float.POSITIVE_INFINITY) }
    var retryTick by remember { mutableStateOf(0) }
    var mergedTick by remember { mutableStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }

    val windowHeightPx = LocalWindowInfo.current.containerSize.height
    val c = KugouTheme.colors
    val trimmedQuery = searchQuery.trim()
    val filteredEntries = remember(entries, trimmedQuery) {
        if (trimmedQuery.isEmpty()) entries
        else {
            val q = trimmedQuery.lowercase(Locale.ROOT)
            entries.filter { e ->
                e.song.title.lowercase(Locale.ROOT).contains(q) ||
                    e.song.singer.lowercase(Locale.ROOT).contains(q) ||
                    (e.song.albumName?.lowercase(Locale.ROOT)?.contains(q) == true)
            }
        }
    }
    val days = remember(filteredEntries) { ExploreApi.groupHistoryDays(filteredEntries) }

    fun loadFirstPage() {
        entries = emptyList()
        nextBp = null
        requestedBp = null
        pagesLoaded = 0
        lastPageAddedNothing = false
        moreError = null
        footerY = Float.POSITIVE_INFINITY
        state.load { ExploreApi.historyPage() }
    }

    fun loadMore() {
        if (!historyShouldLoadMore(nextBp, moreLoading, moreError != null, requestedBp, pagesLoaded, lastPageAddedNothing)) return
        val bp = nextBp ?: return
        moreLoading = true
        moreError = null
        ApiExec.run({ result ->
            moreLoading = false
            result.fold(
                onSuccess = { page ->
                    if (page.failed) {
                        moreError = "加载播放历史失败，请稍后重试"
                        return@fold
                    }
                    val before = entries.size
                    val merged = mergeHistoryEntries(entries, page.entries)
                    val addedNothing = merged.size == before
                    if (!addedNothing) entries = merged
                    nextBp = page.nextBp
                    requestedBp = bp
                    pagesLoaded += 1
                    lastPageAddedNothing = addedNothing
                    mergedTick++
                    if (addedNothing) {
                        Diag.info("history", "播放历史第 $pagesLoaded 页没有新增，停止自动翻页（bp=$bp → ${page.nextBp ?: "无"}）")
                    } else {
                        Diag.info(
                            "history",
                            "播放历史第 $pagesLoaded 页 → ${page.entries.size} 条" +
                                "（nextBp=${page.nextBp ?: "无"}），新增 ${entries.size - before} 条（累计 ${entries.size} 条）",
                        )
                    }
                    if (page.nextBp == bp) {
                        Diag.info("history", "播放历史游标未前进（仍为 $bp），停止翻页")
                    } else if (page.nextBp != null && pagesLoaded >= HISTORY_MAX_PAGES) {
                        Diag.info("history", "播放历史已达页数上限 $HISTORY_MAX_PAGES，停止自动翻页（已 ${entries.size} 条）")
                    }
                },
                onFailure = { e ->
                    moreError = e.message ?: "请求失败"
                    Diag.warn("history", "播放历史第 ${pagesLoaded + 1} 页失败：${e.message}")
                },
            )
        }) { ExploreApi.historyPage(bp) }
    }

    @Composable
    fun StatusLine(text: String, onClick: (() -> Unit)? = null) {
        val base = Modifier.fillMaxWidth()
        Row(
            if (onClick != null) base.clickable { onClick() }.padding(vertical = 10.dp) else base.padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
        ) {
            Text3(text, color = if (onClick != null) c.text else c.muted)
        }
    }

    LaunchedEffect(Unit) { loadFirstPage() }

    LaunchedEffect(state.value) {
        val first = (state.value as? Async.Success)?.value ?: return@LaunchedEffect
        entries = mergeHistoryEntries(emptyList(), first.entries)
        nextBp = first.nextBp
        requestedBp = null
        lastPageAddedNothing = false
        if (first.failed) {
            Diag.warn("history", "播放历史第 1 页失败：接口无响应")
        } else {
            pagesLoaded = 1
            Diag.info("history", "播放历史第 1 页 → ${first.entries.size} 条（nextBp=${first.nextBp ?: "无"}）")
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (entries.isNotEmpty()) {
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
                    AppleHeroActionButton(
                        text = "播放全部",
                        icon = GameIcons.Play,
                        primary = true,
                        onDark = false,
                        onClick = {
                            val list = filteredEntries.map { it.song }
                            if (list.isNotEmpty()) {
                                playSongsFromQueue(list, 0, sourceLabel = "播放历史", sourceAction = { PageNav.openHistory() })
                            }
                        },
                    )
                    BasicText(
                        text = if (trimmedQuery.isEmpty()) "共 ${entries.size} 首" else "匹配 ${filteredEntries.size} / ${entries.size} 首",
                        style = TextStyle(color = c.muted, fontSize = 12.5.sp),
                    )
                }
                AppleInlineSearchBox(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    placeholder = "搜索播放历史",
                    modifier = Modifier.widthIn(min = 160.dp, max = 230.dp),
                )
            }
        }

        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> StatusCardSimple("正在加载播放历史…")
            is Async.Failure -> SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                StatusLine("加载失败：${s.message}，点击重试") { loadFirstPage() }
            }
            is Async.Success -> {
                val first = s.value
                when {
                    first.failed && KugouApi.lastNeedsLogin -> StatusCardSimple("需要登录酷狗账号")
                    first.failed -> SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        StatusLine("加载失败，点击重试") { loadFirstPage() }
                    }
                    pagesLoaded == 0 -> StatusCardSimple("正在加载播放历史…")
                    entries.isEmpty() -> StatusCardSimple(
                        if (KugouApi.lastNeedsLogin) "需要登录酷狗账号"
                        else "还没有播放记录",
                    )
                    days.isEmpty() -> StatusCardSimple("未找到与「$trimmedQuery」匹配的播放记录")
                    else -> {
                        days.forEach { day ->
                            BasicText(
                                text = day.label,
                                style = TextStyle(color = c.text, fontSize = 14.5.sp, fontWeight = FontWeight.Bold),
                                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 6.dp),
                            )
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                day.songs.forEachIndexed { i, song ->
                                    DataTableRow(
                                        index = String.format(Locale.ROOT, "%02d", i + 1),
                                        coverUrl = song.coverUrl(120),
                                        title = song.title,
                                        subtitle = song.singer,
                                        album = song.albumName,
                                        duration = song.durationText,
                                        onRowClick = { playSongsFromQueue(day.songs, i, sourceLabel = "播放历史", sourceAction = { PageNav.openHistory() }) },
                                        favorite = song,
                                        onMv = { requestMv(song) },
                                    )
                                }
                            }
                        }

                        if (nextBp != null && trimmedQuery.isEmpty()) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .onGloballyPositioned { coord ->
                                        footerY = coord.positionInRoot().y
                                    },
                            )
                            when {
                                moreLoading -> StatusLine("正在加载更多…")
                                moreError != null -> StatusLine("加载失败，点击重试") {
                                    moreError = null
                                    retryTick++
                                }
                            }
                            LaunchedEffect(footerY, retryTick, mergedTick, windowHeightPx) {
                                if (moreError != null) return@LaunchedEffect
                                if (!historyFooterReached(footerY, windowHeightPx)) return@LaunchedEffect
                                loadMore()
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 广场默认封面网格列数。 */
private const val SQUARE_GRID_COLUMNS = 3

/** 子标签玻璃胶囊。 */
@Composable
private fun TagChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = KugouTheme.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f))
            .border(
                1.dp,
                if (selected) c.accent.copy(alpha = 0.50f) else Color.White.copy(alpha = 0.09f),
                RoundedCornerShape(999.dp),
            )
            .clickable(onClick = onClick)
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

/** 简单状态卡。 */
@Composable
internal fun StatusCardSimple(text: String, onRetry: (() -> Unit)? = null) {
    SaltCard(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .let { if (onRetry != null) it.clickable { onRetry() } else it },
    ) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 20.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text3(text, color = KugouTheme.colors.muted)
        }
    }
}
