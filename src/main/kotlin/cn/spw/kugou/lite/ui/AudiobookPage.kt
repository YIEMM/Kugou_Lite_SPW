package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.LongaudioApi
import cn.spw.kugou.lite.sidecar.LongaudioApi.AlbumResult
import cn.spw.kugou.lite.sidecar.LongaudioApi.LongaudioAlbum
import cn.spw.kugou.lite.sidecar.KugouApi

/**
 * 有声书（长音频）页面：首页 + 专辑详情 + 搜索结果区块（第二阶段 T-H）。
 *
 * 三个入口都是**可独立组合**的 composable，接线（Tab 枚举 / 侧栏 / 路由 / 搜索页分区）
 * 由 lead 合并时统一做，见 task-H 报告的「接入补丁清单」。
 *
 * 所有请求都走 [ApiExec.run]（阻塞 HTTP 绝不进组合期），结果写回 MutableState。
 */

/**
 * 有声书首页：分类标签筛选 + 四个推荐区块（横向卡片）+ 分类 / 免费库列表（分页）。
 *
 * @param onOpenAlbum 点击专辑时回调（通常接 PageNav 路由到 [AudiobookAlbumPage]）；
 *    不传则不响应点击，方便预览 / 测试。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AudiobookPage(
    modifier: Modifier = Modifier,
    onOpenAlbum: (LongaudioAlbum) -> Unit = {},
    onSearch: () -> Unit = {},
) {
    val c = KugouTheme.colors
    // 四个推荐区块各自独立加载：一个失败不拖累其余三个
    var daily by remember { mutableStateOf(AlbumResult(emptyList())) }
    var rank by remember { mutableStateOf(AlbumResult(emptyList())) }
    var week by remember { mutableStateOf(AlbumResult(emptyList())) }
    var vip by remember { mutableStateOf(AlbumResult(emptyList())) }
    var sectionsLoading by remember { mutableStateOf(true) }
    var sectionsRetry by remember { mutableIntStateOf(0) }

    LaunchedEffect(sectionsRetry) {
        sectionsLoading = true
        ApiExec.run(onResult = { res ->
            // 四个请求在同一个后台任务里串行发：它们互不依赖，但并发射满 3 线程的池会挤占播放相关请求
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

    // 分类标签：拿不到就不显示筛选条（列表仍可用默认分类 906）
    var tags by remember { mutableStateOf(emptyList<LongaudioApi.LongaudioTag>()) }
    var tagsRetry by remember { mutableIntStateOf(0) }
    var tagsFailed by remember { mutableStateOf(false) }
    LaunchedEffect(tagsRetry) {
        ApiExec.run(onResult = { res ->
            tags = res.getOrDefault(emptyList())
            tagsFailed = res.isFailure || tags.isEmpty()
        }) { LongaudioApi.fetchTagList() }
    }

    // 分类 / 免费库列表（分页）。切分类 = 清空重来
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
            // 失败判定同时看异常和 failed 标志（接口失败回的是 failed=true 的空页，与详情页同口径）
            if (page == null || page.failed) {
                // 保留已加载部分，页码不前进：失败后按钮就是重试入口
                libraryFailed = true
                libraryError = page?.error ?: res.exceptionOrNull()?.message ?: KugouApi.lastError
                libraryLoading = false
                Diag.warn("audiobook", "分类 $tag 第 $next 页失败：${libraryError}")
                return@run
            }
            // 切过分类后到达的旧结果直接丢弃（tag 已变）
            if (tag != activeTag) { libraryLoading = false; return@run }
            library = mergeDistinctByKey(library, page.items) { it.id }
            libraryPage = next
            libraryHasMore = !page.isEnd && page.items.isNotEmpty()
            libraryLoading = false
        }) { LongaudioApi.fetchAlbumList(tagId = tag, page = next, pageSize = AUDIOBOOK_FREE_PAGE_SIZE) }
    }

    LaunchedEffect(activeTag) { loadLibrary(reset = true) }

    Column(modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        // 搜索入口：一行可点的提示条（真正的搜索页接线见接入补丁清单）
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .clickable(onClick = onSearch)
                .background(c.subtle, RoundedCornerShape(8.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text3(text = "搜索有声书、评书、广播剧", color = c.muted)
        }

        if (tags.size > 1 || tagsFailed) {
            SaltGroupTitle("分类")
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                AudiobookChip("全部", activeTag == AUDIOBOOK_TAG_ALL) { activeTag = AUDIOBOOK_TAG_ALL }
                tags.take(24).forEach { tag ->
                    AudiobookChip(tag.name, activeTag == tag.tagId) { activeTag = tag.tagId }
                }
                if (tagsFailed) {
                    Text3(
                        text = "分类标签加载失败，点击重试",
                        color = c.muted,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp).clickable { tagsRetry++ },
                    )
                }
            }
        }

        AudiobookSection("每日推荐", daily, sectionsLoading, onRetry = { sectionsRetry++ }, onOpen = onOpenAlbum)
        AudiobookSection("排行榜推荐", rank, sectionsLoading, onRetry = { sectionsRetry++ }, onOpen = onOpenAlbum)
        AudiobookSection("每周推荐", week, sectionsLoading, onRetry = { sectionsRetry++ }, onOpen = onOpenAlbum)
        AudiobookSection("VIP 推荐（仅显示无需听书会员的章节）", vip, sectionsLoading, onRetry = { sectionsRetry++ }, onOpen = onOpenAlbum)

        SaltGroupTitle("免费听书库")
        SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                if (library.isEmpty() && !libraryFailed) {
                    ListRow(if (libraryLoading) "正在加载…" else "暂无内容", "")
                }
                library.forEach { album ->
                    AudiobookListRow(album, onClick = { onOpenAlbum(album) })
                }
                if (libraryFailed) {
                    ListRow("加载失败：${libraryError ?: "网络异常"}，点击重试", "", onClick = { loadLibrary(reset = false) })
                } else if (libraryHasMore && library.isNotEmpty()) {
                    ListRow(if (libraryLoading) "加载中…" else "加载更多", "", onClick = {
                        if (audiobookShouldLoadMore(libraryHasMore, libraryLoading, libraryFailed, libraryPage, AUDIOBOOK_FREE_MAX_PAGES)) {
                            loadLibrary(reset = false)
                        }
                    })
                }
            }
        }
    }
}


/**
 * 听书专辑详情：封面 + 简介 + 分页章节列表。
 *
 * @param albumId 专辑 id；
 * @param albumHint 从列表带过来的信息（封面 / 名字），详情还没回来时先用它占位；
 * @param onBack 返回回调（外层页框由调用方提供，见接入补丁清单）——本页不自己套 SaltScreen，
 *    避免 SubPage 双标题栏。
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

    // 章节分页状态（切换专辑时整体重置）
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
                // 失败：保留已加载章节，页码不前进；hasMore 保持真，按钮就是重试入口
                moreFailed = true
                moreError = page?.error ?: res.exceptionOrNull()?.message ?: KugouApi.lastError
                loadingMore = false
                Diag.warn("audiobook", "专辑 $id 第 $next 页章节失败：${moreError}")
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
    // 隐藏的付费章节数 = 已加载原始条数 - 可播放行数
    val hidden = (audios.size - rows.size).coerceAtLeast(0)

    Column(modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        // 头部：大封面 + 名字 + 作者 · 集数 + 简介
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.Top) {
            AudiobookCover(album?.coverTemplate?.replace("{size}", "300"), album?.name, sizeDp = 140)
            Column(Modifier.padding(start = 16.dp)) {
                Text3(text = album?.name ?: "有声书", color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val meta = audiobookAlbumMeta(album?.author ?: album?.authors?.joinToString("、"), album?.audioCount ?: 0)
                if (meta.isNotBlank()) Text3(text = meta, color = c.muted, modifier = Modifier.padding(top = 6.dp))
                if (detail.failed) {
                    Text3(
                        text = "详情加载失败，点击重试",
                        color = c.muted,
                        modifier = Modifier.padding(top = 6.dp).clickable { retry++ },
                    )
                }
            }
        }
        album?.intro?.let { intro ->
            SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text3(text = intro, color = c.muted, modifier = Modifier.padding(14.dp))
            }
        }

        // 章节操作：从第 1 章起播（队列 = 过滤付费后的全部已加载章节）
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (rows.isNotEmpty()) {
                Text3(
                    text = "播放全部",
                    color = c.text,
                    modifier = Modifier.clickable { playSongsFromQueue(rows.map { it.song }, 0) },
                )
            }
            audiobookHiddenChapterText(hidden)?.let { Text3(text = it, color = c.faint) }
        }

        SaltGroupTitle("章节")
        SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                if (rows.isEmpty() && !moreFailed) {
                    ListRow(if (loadingMore) "正在加载…" else "暂无可播放章节", "")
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
                        onRowClick = { playSongsFromQueue(rows.map { it.song }, rows.indexOf(row)) },
                    )
                }
                if (moreFailed) {
                    ListRow("加载失败：${moreError ?: "网络异常"}，点击重试", "", onClick = { loadPage(reset = false) })
                } else if (hasMore) {
                    ListRow(if (loadingMore) "加载中…" else "加载更多", "", onClick = {
                        if (audiobookShouldLoadMore(hasMore, loadingMore, moreFailed, pagesLoaded)) loadPage(reset = false)
                    })
                }
            }
        }
    }
}

/**
 * 搜索页「有声书」分区：按关键词搜听书专辑。
 *
 * @param keyword 搜索词；空白时不发请求（显示空态）
 * @param active 该分区当前是否可见：不可见时不发请求（懒加载，与搜索页其它 Tab 同口径）
 * @param requestKey 搜索页每次发起搜索时自增的令牌，用来区分「同一个词再搜一次」
 */
@Composable
fun AudiobookSearchSection(
    keyword: String,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    requestKey: Int = 0,
    onOpenAlbum: (LongaudioAlbum) -> Unit = {},
) {
    val c = KugouTheme.colors
    var result by remember { mutableStateOf<AlbumResult?>(null) }
    var loading by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }

    LaunchedEffect(keyword, active, requestKey, retry) {
        if (!active || keyword.isBlank()) { result = null; loading = false; return@LaunchedEffect }
        loading = true
        val kw = keyword
        ApiExec.run(onResult = { res ->
            // 先发后到：词已经变了就丢弃
            if (kw != keyword) { loading = false; return@run }
            result = res.getOrNull() ?: AlbumResult(emptyList(), failed = true, error = res.exceptionOrNull()?.message)
            loading = false
        }) { LongaudioApi.search(kw) }
    }

    Column(modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        SaltGroupTitle("有声书")
        SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                val r = result
                when {
                    loading -> ListRow("正在搜索…", "")
                    r == null -> ListRow("输入关键词搜索有声书", "")
                    r.failed -> ListRow("搜索失败：${r.error ?: KugouApi.lastError ?: "网络异常"}，点击重试", "", onClick = { retry++ })
                    r.items.isEmpty() -> ListRow("没有找到相关的有声书", "")
                    else -> r.items.forEach { album -> AudiobookListRow(album, onClick = { onOpenAlbum(album) }) }
                }
            }
        }
    }
}

/** 推荐区块：标题 + 横向滚动的专辑卡片；空则整块折叠，失败给一行可点重试。 */
@Composable
private fun AudiobookSection(
    title: String,
    result: AlbumResult,
    loading: Boolean,
    onRetry: () -> Unit,
    onOpen: (LongaudioAlbum) -> Unit,
) {
    val c = KugouTheme.colors
    when {
        loading -> Unit
        result.failed -> {
            SaltGroupTitle(title)
            SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                ListRow("加载失败：${result.error ?: KugouApi.lastError ?: "网络异常"}，点击重试", "", onClick = onRetry)
            }
        }
        result.items.isEmpty() -> Unit // 折叠，不占高度
        else -> {
            SaltGroupTitle(title)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                result.items.take(20).forEach { album ->
                    Column(
                        Modifier.width(128.dp).clickable { onOpen(album) }.padding(vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        AudiobookCover(album.coverTemplate?.replace("{size}", "300"), album.name, sizeDp = 128)
                        Text3(text = album.name, color = c.text, modifier = Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text3(text = album.author.orEmpty(), color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/** 专辑列表行：小封面 + 名字 + 作者 · 集数。 */
@Composable
private fun AudiobookListRow(album: LongaudioAlbum, onClick: () -> Unit) {
    val c = KugouTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AudiobookCover(album.coverTemplate?.replace("{size}", "120"), album.name, sizeDp = 56)
        Column(Modifier.weight(1f)) {
            Text3(text = album.name, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = audiobookAlbumMeta(album.author ?: album.authors.joinToString("、"), album.audioCount)
            if (meta.isNotBlank()) Text3(text = meta, color = c.muted, modifier = Modifier.padding(top = 2.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** 方形封面；加载中 / 失败显示音符占位（与 AlbumPage.AlbumCover 同款）。 */
@Composable
private fun AudiobookCover(url: String?, label: String?, sizeDp: Int) {
    val bitmap = rememberCover(url, label = label)
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.size(sizeDp.dp).background(KugouTheme.colors.coverPlaceholder, shape),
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
            Text3("♪", color = KugouTheme.colors.faint)
        }
    }
}

/** 可点的分类 chip（选中底色 / 未选中浅底）。 */
@Composable
private fun AudiobookChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = KugouTheme.colors
    Text3(
        text = label,
        color = if (selected) c.text else c.muted,
        modifier = Modifier
            .padding(end = 8.dp, bottom = 8.dp)
            .background(if (selected) c.selectedBackground else c.subtle, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}
