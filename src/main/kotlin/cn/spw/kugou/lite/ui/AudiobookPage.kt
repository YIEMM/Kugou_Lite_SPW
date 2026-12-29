@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.spw.kugou.lite.ui

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.LongaudioApi
import cn.spw.kugou.lite.sidecar.LongaudioApi.AlbumResult
import cn.spw.kugou.lite.sidecar.LongaudioApi.LongaudioAlbum

/**
 * 有声书（长音频）页面（Apple Music + SaltUI 通透重构）：
 * - [AudiobookPage]：胶囊搜索入口 + `AppleSegmentedPills` 推荐画廊 + 分类玻璃筛选 + 免费听书库；
 * - [AudiobookAlbumPage]：沉浸式氛围 Hero 头图 + 可折叠简介 + `DataTableRow` 分页章节列表；
 * - [AudiobookSearchSection]：搜索页有声书分区。
 */
@Composable
fun AudiobookPage(
    modifier: Modifier = Modifier,
    onOpenAlbum: (LongaudioAlbum) -> Unit = {},
    onSearch: () -> Unit = {},
) {
    val c = KugouTheme.colors
    var daily by remember { mutableStateOf(AlbumResult(emptyList())) }
    var rank by remember { mutableStateOf(AlbumResult(emptyList())) }
    var week by remember { mutableStateOf(AlbumResult(emptyList())) }
    var vip by remember { mutableStateOf(AlbumResult(emptyList())) }
    var sectionsLoading by remember { mutableStateOf(true) }
    var sectionsRetry by remember { mutableIntStateOf(0) }
    var activeSpotlight by remember { mutableIntStateOf(0) }

    LaunchedEffect(sectionsRetry) {
        sectionsLoading = true
        ApiExec.run(onResult = { res ->
            res.fold(
                onSuccess = { four ->
                    daily = four[0]
                    rank = four[1]
                    week = four[2]
                    vip = four[3]
                },
                onFailure = { e ->
                    Diag.warn("audiobook", "首页推荐区块加载异常：${e.message}")
                    val failed = AlbumResult(emptyList(), failed = true, error = e.message)
                    daily = failed; rank = failed; week = failed; vip = failed
                },
            )
            sectionsLoading = false
        }) {
            listOf(LongaudioApi.fetchDaily(), LongaudioApi.fetchRank(), LongaudioApi.fetchWeek(), LongaudioApi.fetchVip())
        }
    }

    var tags by remember { mutableStateOf(emptyList<LongaudioApi.LongaudioTag>()) }
    var tagsRetry by remember { mutableIntStateOf(0) }
    var tagsFailed by remember { mutableStateOf(false) }
    LaunchedEffect(tagsRetry) {
        ApiExec.run(onResult = { res ->
            tags = res.getOrDefault(emptyList())
            tagsFailed = res.isFailure || tags.isEmpty()
        }) { LongaudioApi.fetchTagList() }
    }

    var activeTag by remember { mutableIntStateOf(AUDIOBOOK_TAG_ALL) }
    var library by remember { mutableStateOf(emptyList<LongaudioAlbum>()) }
    var libraryPage by remember { mutableIntStateOf(0) }
    var libraryHasMore by remember { mutableStateOf(true) }
    var libraryLoading by remember { mutableStateOf(false) }
    var libraryFailed by remember { mutableStateOf(false) }
    var libraryError by remember { mutableStateOf<String?>(null) }

    fun loadLibrary(reset: Boolean) {
        if (reset) {
            library = emptyList()
            libraryPage = 0
            libraryHasMore = true
        }
        if (libraryLoading) return
        libraryLoading = true
        libraryFailed = false
        val tag = activeTag
        val next = audiobookNextPage(libraryPage)
        ApiExec.run(onResult = { res ->
            val page = res.getOrNull()
            if (page == null || page.failed) {
                libraryFailed = true
                libraryError = page?.error ?: res.exceptionOrNull()?.message ?: KugouApi.lastError
                libraryLoading = false
                Diag.warn("audiobook", "分类 $tag 第 $next 页失败：$libraryError")
                return@run
            }
            if (tag != activeTag) { libraryLoading = false; return@run }
            library = mergeDistinctByKey(library, page.items) { it.id }
            libraryPage = next
            libraryHasMore = !page.isEnd && page.items.isNotEmpty()
            libraryLoading = false
        }) { LongaudioApi.fetchAlbumList(tagId = tag, page = next, pageSize = AUDIOBOOK_FREE_PAGE_SIZE) }
    }

    LaunchedEffect(activeTag) { loadLibrary(reset = true) }

    val spotlightTabs = listOf("每日推荐", "排行榜", "每周精选", "VIP 推荐")
    val activeResult = when (activeSpotlight) {
        0 -> daily
        1 -> rank
        2 -> week
        else -> vip
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 88.dp),
    ) {
        val gridCols = when {
            maxWidth >= 920.dp -> 6
            maxWidth >= 680.dp -> 4
            else -> 3
        }
        val listCols = if (maxWidth >= 780.dp) 2 else 1

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1) 顶部搜索入口 + 推荐分段胶囊
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AppleSegmentedPills(
                    tabs = spotlightTabs,
                    selected = activeSpotlight,
                    onSelect = { activeSpotlight = it },
                )
                Spacer(Modifier.weight(1f))
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(17.dp))
                        .background(c.subtle)
                        .border(0.8.dp, c.line.copy(alpha = 0.65f), RoundedCornerShape(17.dp))
                        .clickable(onClick = onSearch)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    KugouIcon(GameIcons.Search, size = 14.dp, tint = c.muted)
                    BasicText(
                        text = "搜索有声书、评书、广播剧",
                        style = TextStyle(color = c.muted, fontSize = 12.sp),
                        maxLines = 1,
                    )
                }
            }

            // 2) 推荐精选封面画廊卡片
            SaltCard(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        BasicText(
                            text = if (activeSpotlight == 3) "VIP 推荐（仅展示可免费收听章节）" else spotlightTabs[activeSpotlight],
                            style = TextStyle(color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { sectionsRetry++ }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        ) {
                            KugouIcon(GameIcons.Refresh, size = 14.dp, tint = c.muted)
                        }
                    }

                    when {
                        sectionsLoading -> StateHint("正在加载有声书推荐…")
                        activeResult.failed -> StateHint("加载失败：${activeResult.error ?: KugouApi.lastError ?: "网络异常"}") {
                            Text3("点击重试", color = c.text, modifier = Modifier.clickable { sectionsRetry++ })
                        }
                        activeResult.items.isEmpty() -> StateHint("该分区暂无推荐内容")
                        else -> {
                            activeResult.items.take(gridCols * 2).chunked(gridCols).forEach { rowAlbums ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    rowAlbums.forEach { album ->
                                        AudiobookGridTile(
                                            album = album,
                                            onClick = { onOpenAlbum(album) },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    repeat(gridCols - rowAlbums.size) {
                                        Box(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3) 分类标签筛选
            if (tags.size > 1 || tagsFailed) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BasicText(
                        text = "全部分类",
                        style = TextStyle(color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.padding(start = 2.dp),
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AudiobookChip("全部", activeTag == AUDIOBOOK_TAG_ALL) { activeTag = AUDIOBOOK_TAG_ALL }
                        tags.take(24).forEach { tag ->
                            AudiobookChip(tag.name, activeTag == tag.tagId) { activeTag = tag.tagId }
                        }
                        if (tagsFailed) {
                            BasicText(
                                text = "分类加载失败，点击重试",
                                style = TextStyle(color = c.danger, fontSize = 12.sp),
                                modifier = Modifier
                                    .clickable { tagsRetry++ }
                                    .padding(horizontal = 6.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }

            // 4) 免费听书库列表
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(
                    text = "免费听书库",
                    style = TextStyle(color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.padding(start = 2.dp),
                )
                SaltCard(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (library.isEmpty() && !libraryFailed) {
                            StateHint(if (libraryLoading) "正在加载听书库…" else "该分类暂无内容")
                        } else {
                            if (listCols == 1) {
                                library.forEach { album ->
                                    AudiobookListRow(album, onClick = { onOpenAlbum(album) })
                                }
                            } else {
                                library.chunked(2).forEach { pair ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        pair.forEach { album ->
                                            Box(Modifier.weight(1f)) {
                                                AudiobookListRow(album, onClick = { onOpenAlbum(album) })
                                            }
                                        }
                                        if (pair.size < 2) Box(Modifier.weight(1f))
                                    }
                                }
                            }
                        }

                        if (libraryFailed) {
                            AudiobookFooterPill(
                                text = "加载失败：${libraryError ?: "网络异常"} · 点击重试",
                                danger = true,
                                onClick = { loadLibrary(reset = false) },
                            )
                        } else if (libraryHasMore && library.isNotEmpty()) {
                            AudiobookFooterPill(
                                text = if (libraryLoading) "正在加载更多…" else "加载更多",
                                danger = false,
                                enabled = !libraryLoading,
                                onClick = {
                                    if (audiobookShouldLoadMore(libraryHasMore, libraryLoading, libraryFailed, libraryPage, AUDIOBOOK_FREE_MAX_PAGES)) {
                                        loadLibrary(reset = false)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 听书专辑详情页（Apple Music 沉浸式 Hero 重构）：
 * 顶部大封面 + 渐变氛围卡 + 播放全部主按钮 + 可折叠简介 + `DataTableRow` 分页章节列表。
 */
@Composable
fun AudiobookAlbumPage(
    albumId: String,
    modifier: Modifier = Modifier,
    albumHint: LongaudioAlbum? = null,
) {
    val c = KugouTheme.colors
    var detail by remember(albumId) { mutableStateOf(LongaudioApi.AlbumDetailResult.EMPTY) }
    var detailLoading by remember(albumId) { mutableStateOf(true) }
    var retry by remember(albumId) { mutableIntStateOf(0) }
    var introExpanded by remember(albumId) { mutableStateOf(false) }

    var audios by remember(albumId) { mutableStateOf(emptyList<LongaudioApi.LongaudioAudio>()) }
    var pagesLoaded by remember(albumId) { mutableIntStateOf(0) }
    var hasMore by remember(albumId) { mutableStateOf(true) }
    var loadingMore by remember(albumId) { mutableStateOf(false) }
    var moreFailed by remember(albumId) { mutableStateOf(false) }
    var moreError by remember(albumId) { mutableStateOf<String?>(null) }

    fun loadPage(reset: Boolean) {
        if (reset) {
            audios = emptyList()
            pagesLoaded = 0
            hasMore = true
        }
        if (loadingMore) return
        loadingMore = true
        moreFailed = false
        val id = albumId
        val next = audiobookNextPage(pagesLoaded)
        ApiExec.run(onResult = { res ->
            val page = res.getOrNull()
            if (page == null || page.failed) {
                moreFailed = true
                moreError = page?.error ?: res.exceptionOrNull()?.message ?: KugouApi.lastError
                loadingMore = false
                Diag.warn("audiobook", "专辑 $id 第 $next 页章节失败：$moreError")
                return@run
            }
            if (id != albumId) { loadingMore = false; return@run }
            audios = mergeDistinctByKey(audios, page.audios) { it.hash.ifBlank { it.albumAudioId } }
            pagesLoaded = next
            hasMore = page.hasMore
            loadingMore = false
        }) { LongaudioApi.fetchAlbumAudios(id, page = next, pageSize = AUDIOBOOK_PAGE_SIZE) }
    }

    LaunchedEffect(albumId, retry) {
        detailLoading = true
        ApiExec.run(onResult = { res ->
            detail = res.getOrNull() ?: LongaudioApi.AlbumDetailResult(null, failed = true, error = res.exceptionOrNull()?.message)
            detailLoading = false
        }) { LongaudioApi.fetchAlbumDetail(albumId) }
        loadPage(reset = true)
    }

    val album = detail.album ?: albumHint
    val rows = audiobookChapterRows(audios)
    val hidden = (audios.size - rows.size).coerceAtLeast(0)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1) 沉浸式 Hero 头部卡片
        SaltCard(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                c.accent.copy(alpha = if (c.isDark) 0.16f else 0.09f),
                                Color.Transparent,
                            ),
                        ),
                    )
                    .padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                AudiobookCover(album?.coverTemplate?.replace("{size}", "300"), album?.name, sizeDp = 152)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(c.accent.copy(alpha = 0.16f))
                            .padding(horizontal = 9.dp, vertical = 3.dp),
                    ) {
                        BasicText(
                            text = album?.category?.takeIf { it.isNotBlank() } ?: "有声书",
                            style = TextStyle(color = c.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                        )
                    }
                    BasicText(
                        text = album?.name ?: "有声书",
                        style = TextStyle(color = c.text, fontSize = 21.sp, fontWeight = FontWeight.Bold),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = audiobookAlbumMeta(album?.author ?: album?.authors?.joinToString("、"), album?.audioCount ?: 0)
                    if (meta.isNotBlank()) {
                        BasicText(
                            text = meta,
                            style = TextStyle(color = c.muted, fontSize = 13.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        AppleHeroActionButton(
                            text = "播放全部",
                            icon = GameIcons.Play,
                            primary = true,
                            enabled = rows.isNotEmpty(),
                            onDark = c.isDark,
                            onClick = {
                                if (rows.isNotEmpty()) {
                                    val label = album?.name?.takeIf { it.isNotBlank() } ?: PageNav.detailTitle.ifBlank { "有声书" }
                                    val jump = album?.let { a -> ({ PageNav.openAudiobookAlbum(a) }) }
                                    playSongsFromQueue(rows.map { it.song }, 0, sourceLabel = label, sourceAction = jump)
                                }
                            },
                        )
                        audiobookHiddenChapterText(hidden)?.let {
                            BasicText(
                                text = it,
                                style = TextStyle(color = c.faint, fontSize = 11.sp),
                            )
                        }
                    }
                    if (detail.failed && !detailLoading) {
                        BasicText(
                            text = "详情加载失败，点击重试",
                            style = TextStyle(color = c.danger, fontSize = 12.sp),
                            modifier = Modifier.clickable { retry++ },
                        )
                    }
                }
            }
        }

        // 2) 可折叠简介卡片
        album?.intro?.takeIf { it.isNotBlank() }?.let { intro ->
            SaltCard(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { introExpanded = !introExpanded }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BasicText(
                        text = intro,
                        style = TextStyle(color = c.muted, fontSize = 13.sp, lineHeight = 19.sp),
                        maxLines = if (introExpanded) Int.MAX_VALUE else 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (intro.length > 90) {
                        BasicText(
                            text = if (introExpanded) "收起简介" else "展开全部简介",
                            style = TextStyle(color = c.accent, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }
        }

        // 3) 章节列表卡片
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BasicText(
                text = "章节列表",
                style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
            )
            if (rows.isNotEmpty()) {
                BasicText(
                    text = "已加载 ${rows.size} 章",
                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                )
            }
        }

        SaltCard(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
            ) {
                if (rows.isEmpty() && !moreFailed) {
                    StateHint(if (loadingMore) "正在加载章节…" else "暂无可播放章节")
                }
                rows.forEach { row ->
                    DataTableRow(
                        index = row.ordinal.toString(),
                        coverUrl = album?.coverTemplate?.replace("{size}", "120"),
                        title = row.song.title,
                        subtitle = row.song.singer,
                        album = null,
                        duration = row.song.durationText,
                        showAlbum = false,
                        onRowClick = {
                            val label = album?.name?.takeIf { it.isNotBlank() } ?: PageNav.detailTitle.ifBlank { "有声书" }
                            val jump = album?.let { a -> ({ PageNav.openAudiobookAlbum(a) }) }
                            playSongsFromQueue(rows.map { it.song }, rows.indexOf(row), sourceLabel = label, sourceAction = jump)
                        },
                    )
                }
                if (moreFailed) {
                    AudiobookFooterPill(
                        text = "加载失败：${moreError ?: "网络异常"} · 点击重试",
                        danger = true,
                        onClick = { loadPage(reset = false) },
                    )
                } else if (hasMore && rows.isNotEmpty()) {
                    AudiobookFooterPill(
                        text = if (loadingMore) "正在加载更多章节…" else "加载更多章节",
                        danger = false,
                        enabled = !loadingMore,
                        onClick = {
                            if (audiobookShouldLoadMore(hasMore, loadingMore, moreFailed, pagesLoaded)) {
                                loadPage(reset = false)
                            }
                        },
                    )
                }
            }
        }
    }
}

/** 搜索页「有声书」分区。 */
@Composable
fun AudiobookSearchSection(
    keyword: String,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    requestKey: Int = 0,
    onOpenAlbum: (LongaudioAlbum) -> Unit = {},
) {
    var result by remember { mutableStateOf<AlbumResult?>(null) }
    var loading by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }

    LaunchedEffect(keyword, active, requestKey, retry) {
        if (!active || keyword.isBlank()) { result = null; loading = false; return@LaunchedEffect }
        loading = true
        val kw = keyword
        ApiExec.run(onResult = { res ->
            if (kw != keyword) { loading = false; return@run }
            result = res.getOrNull() ?: AlbumResult(emptyList(), failed = true, error = res.exceptionOrNull()?.message)
            loading = false
        }) { LongaudioApi.search(kw) }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        SaltCard(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val r = result
                when {
                    loading -> StateHint("正在搜索有声书…")
                    r == null -> StateHint("输入关键词搜索有声书")
                    r.failed -> StateHint("搜索失败：${r.error ?: KugouApi.lastError ?: "网络异常"}") {
                        Text3("点击重试", color = KugouTheme.colors.text, modifier = Modifier.clickable { retry++ })
                    }
                    r.items.isEmpty() -> StateHint("没有找到相关的有声书")
                    else -> r.items.forEach { album -> AudiobookListRow(album, onClick = { onOpenAlbum(album) }) }
                }
            }
        }
    }
}

@Composable
private fun AudiobookGridTile(
    album: LongaudioAlbum,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (hovered) c.hover else Color.Transparent)
            .clickable(onClick = onClick)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AudiobookCover(album.coverTemplate?.replace("{size}", "300"), album.name, sizeDp = 104)
        BasicText(
            text = album.name,
            style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 7.dp),
        )
        val sub = album.author?.takeIf { it.isNotBlank() }
            ?: if (album.audioCount > 0) "${album.audioCount} 集" else ""
        if (sub.isNotBlank()) {
            BasicText(
                text = sub,
                style = TextStyle(color = c.muted, fontSize = 11.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun AudiobookListRow(album: LongaudioAlbum, onClick: () -> Unit) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (hovered) c.hover else Color.Transparent)
            .clickable(onClick = onClick)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AudiobookCover(album.coverTemplate?.replace("{size}", "120"), album.name, sizeDp = 54)
        Column(Modifier.weight(1f)) {
            BasicText(
                text = album.name,
                style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = audiobookAlbumMeta(album.author ?: album.authors.joinToString("、"), album.audioCount)
            if (meta.isNotBlank()) {
                BasicText(
                    text = meta,
                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
        KugouIcon(GameIcons.ChevronRight, size = 14.dp, tint = c.faint)
    }
}

@Composable
private fun AudiobookCover(url: String?, label: String?, sizeDp: Int) {
    val bitmap = rememberCover(url, label = label)
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(shape)
            .background(KugouTheme.colors.coverPlaceholder)
            .border(0.6.dp, KugouTheme.colors.line.copy(alpha = 0.5f), shape),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(sizeDp.dp).clip(shape),
            )
        } else {
            KugouIcon(GameIcons.Audiobook, size = (sizeDp / 3).coerceIn(18, 36).dp, tint = KugouTheme.colors.faint)
        }
    }
}

@Composable
private fun AudiobookChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = KugouTheme.colors
    val shape = RoundedCornerShape(999.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) c.accent.copy(alpha = 0.18f) else c.subtle)
            .border(
                width = 0.8.dp,
                color = if (selected) c.accent.copy(alpha = 0.45f) else c.line.copy(alpha = 0.55f),
                shape = shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                color = if (selected) c.accent else c.muted,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun AudiobookFooterPill(
    text: String,
    danger: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val c = KugouTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(if (danger) c.danger.copy(alpha = 0.14f) else c.subtle)
                .border(
                    width = 0.8.dp,
                    color = if (danger) c.danger.copy(alpha = 0.35f) else c.line.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(999.dp),
                )
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 7.dp),
        ) {
            BasicText(
                text = text,
                style = TextStyle(
                    color = if (danger) c.danger else c.text,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
    }
}
