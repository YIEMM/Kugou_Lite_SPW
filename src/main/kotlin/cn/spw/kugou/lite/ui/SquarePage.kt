package cn.spw.kugou.lite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.ExploreApi
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.SquareApi
import cn.spw.kugou.lite.sidecar.SquarePlaylist
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/**
 * 歌单广场。
 *
 * ## 数据源（实测，规格附录）
 *
 * - 分类：`/playlist/tags` → 6 个父分组（场景/主题/语种/风格/心情/年代）；
 *   这里取前 5 个作 Tab，其余归入最后一个。**「精选」= category_id=0**（默认推荐流）。
 * - 歌单：`/top/playlist?module_id=2&category_id=&page=&pagesize=`
 *   → `special_list[]` + `has_next`；「加载更多」用底部按钮追加（不做无限滚动）。
 *
 * ## 失败与迟到响应（2026-12-12）
 *
 * - 请求失败显示「加载失败，点击重试」，不再冒充「这个分类暂时没有歌单」；
 *   「加载更多」失败只在这一行提示，列表与按钮保留；
 * - 每次重拉第一页换一个令牌，「加载更多」的回包令牌不符就丢弃
 *   （见 [squareLoadMoreApplies]）。
 *
 * ## 为什么不用 /sheet/…
 *
 * `/sheet/…` 实测是**曲谱广场**接口（返回 AI 弹唱谱），与歌单无关 —— 裁决见附录。
 */
@Composable
fun SquarePage() {
    val tagsState = rememberAsyncState<SquareApi.TagsPage>()
    val listState = rememberAsyncState<SquareApi.SquarePage>()
    var tab by remember { mutableStateOf(0) }                 // 0=精选，1..=各父分组
    var activeTag by remember { mutableStateOf("0") }         // 当前 category_id
    var page by remember { mutableStateOf(1) }
    var loaded by remember { mutableStateOf(ArrayList<SquarePlaylist>()) }
    var hasNext by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    /** 「加载更多」这一行的失败提示（null = 没有失败）；重拉第一页或重试成功时清掉。 */
    var moreError by remember { mutableStateOf<String?>(null) }
    /**
     * 列表令牌：每次重拉第一页自增。「加载更多」的回包带着发出时的令牌回来，
     * 对不上就说明列表已经不是当时那个了（见 [squareLoadMoreApplies]）。
     */
    var listToken by remember { mutableStateOf(0) }
    /** 分类标签的重试计数：点「重试」时自增以重发请求。 */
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

    // 首次进入 / Tab 切换时拉第一页
    LaunchedEffect(activeTag) { reload() }

    // 第一页结果回填
    LaunchedEffect(listState.value) {
        val s = listState.value
        if (s is Async.Success) {
            loaded = ArrayList(s.value.items)
            hasNext = s.value.hasNext
        }
    }

    /** 「加载更多」：追加下一页（底部按钮与失败提示行共用）。 */
    fun loadMore() {
        if (loadingMore) return
        loadingMore = true
        moreError = null
        val next = page + 1
        // 发出时的令牌：回包回来时列表若已重拉（切 Tab / 重试），这次结果作废
        val token = listToken
        ApiExec.run(onResult = { res ->
            // 已不是当时那个列表：丢弃，不碰 page / loaded / loadingMore
            if (!squareLoadMoreApplies(token, listToken)) return@run
            loadingMore = false
            res.fold(
                onSuccess = { r ->
                    if (r.failed) {
                        // 失败不是「到底了」：列表与按钮都留着，只提示这一行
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

    // 外层由 KugouLitePage 的 SubPage 提供宿主原生页框（标题 + 返回），
    // 这里不要再套 SaltScreen（双层会双标题栏，且内层返回键会退出整个插件页）。
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
            if (tabs.size > 1) {
                SlidingTabBar(tabs = tabs, selected = tab, onSelect = { idx ->
                    tab = idx
                    activeTag = if (idx == 0) "0" else groups.getOrNull(idx - 1)?.tagId ?: "0"
                })
            } else if (tagsPage?.failed == true) {
                // 标签没拿到 ≠ 没有标签：留一句可点的提示，页面只剩「精选」时用户才知道少了什么
                Text3(
                    text = "分类标签加载失败，点击重试",
                    color = KugouTheme.colors.muted,
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clickable { tagsReload++ },
                )
            }

            // 子标签 chips（当前父分组的 son[]）
            val children = if (tab > 0) groups.getOrNull(tab - 1)?.children.orEmpty() else emptyList()
            if (children.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    FlowRow {
                        children.take(12).forEach { child ->
                            TagChip(child.name, child.tagId == activeTag) {
                                activeTag = child.tagId
                            }
                        }
                    }
                }
            }

            when (val s = listState.value) {
                is Async.Idle, is Async.Loading -> if (loaded.isEmpty()) StatusCardSimple("正在加载…")
                is Async.Failure -> if (loaded.isEmpty()) {
                    StatusCardSimple("加载失败：${s.message}，点击重试", onRetry = { reload() })
                }
                is Async.Success -> Unit
            }

            if (loaded.isNotEmpty()) {
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        gridRows(loaded, SQUARE_GRID_COLUMNS).forEach { row ->
                            Row(Modifier.fillMaxWidth()) {
                                row.forEach { pl ->
                                    CoverGridCard(
                                        coverUrl = pl.coverUrl?.replace("{size}", "300"),
                                        title = pl.name,
                                        subtitle = SquareApi.playCountText(pl.playCount) + " 播放",
                                        modifier = Modifier.weight(1f).padding(4.dp),
                                    ) { PageNav.openPlaylist(pl.collectionId, pl.name) }
                                }
                                repeat(SQUARE_GRID_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }

                if (hasNext) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Text3(
                            text = if (loadingMore) "加载中…" else "加载更多",
                            color = if (loadingMore) KugouTheme.colors.faint else KugouTheme.colors.text,
                            modifier = Modifier.clickable(enabled = !loadingMore) { loadMore() },
                        )
                    }
                }

                moreError?.let { err ->
                    Text3(
                        text = err,
                        color = KugouTheme.colors.muted,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .clickable(enabled = !loadingMore) { loadMore() },
                    )
                }
            } else if ((listState.value as? Async.Success)?.value?.failed == true) {
                // 请求没成功 ≠ 这个分类没有歌单
                StatusCardSimple("加载失败，点击重试", onRetry = { reload() })
            } else if (listState.value is Async.Success) {
                StatusCardSimple("这个分类暂时没有歌单")
            }
        }
    }

/**
 * 播放历史：按日期分组的密集列表。
 *
 * ## 翻页（bp 游标）
 *
 * `/user/history` 实测返回**非时间序**，且靠 **bp 游标**翻页——边车只转发
 * userid/token/bp，`page`/`pagesize` 会被丢弃（所以旧实现永远只有第一页）。
 * 这里持「扁平条目 + 游标 + loading + error + pagesLoaded」：每页回来后与已有条目
 * 合并去重、整体重排，再按日期分组（`remember(entries)` 派生，不每帧重算）。
 * **不能直接拼接各页的 `List<HistoryDay>`**：第 2 页可能含与第 1 页末尾同一天的
 * 记录，拼接会让同一天出现两次、顺序错乱。
 *
 * 滚到底自动拉下一页；失败保留已加载数据、游标不前进，等用户点「点击重试」再发。
 * 空页（解析层已不带游标）或整页重复即停止自动翻页，用户重进页面会重新加载。
 */
@Composable
fun HistoryPage() {
    val state = rememberAsyncState<ExploreApi.HistoryPage>()
    // 扁平条目 = 首页 + 各翻页去重合并后的结果
    var entries by remember { mutableStateOf<List<ExploreApi.HistoryEntry>>(emptyList()) }
    var nextBp by remember { mutableStateOf<String?>(null) }      // 下一页游标；null = 到底
    // 产出当前 nextBp 的那次请求所用的游标（首页不带 bp → null）。只在成功时更新：
    // 失败时它不动，重试前 nextBp 仍 != requestedBp，historyShouldLoadMore 才放行
    var requestedBp by remember { mutableStateOf<String?>(null) }
    var pagesLoaded by remember { mutableStateOf(0) }             // 已成功加载的页数
    // 最近一次成功的翻页是否 0 新增（整页重复）。true 时停止自动翻页；首页回填时清掉
    var lastPageAddedNothing by remember { mutableStateOf(false) }
    var moreLoading by remember { mutableStateOf(false) }
    var moreError by remember { mutableStateOf<String?>(null) }
    var footerY by remember { mutableStateOf(Float.POSITIVE_INFINITY) }
    var retryTick by remember { mutableStateOf(0) }
    var mergedTick by remember { mutableStateOf(0) }              // 每次成功追加自增，驱动触发器重跑

    val windowHeightPx = LocalWindowInfo.current.containerSize.height
    // 分组结果由扁平条目派生：只在条目变化时重算
    val days = remember(entries) { ExploreApi.groupHistoryDays(entries) }

    /** 进页面 / 首页失败后重试：重拉首页并清空翻页状态。 */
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

    /**
     * 拉下一页并追加（footer 触发 / 点击重试共用）。
     *
     * 只在请求成功后记账（nextBp / requestedBp / pagesLoaded / lastPageAddedNothing）：失败
     * 留在原页等重试，已加载的数据不动。该不该发由 historyShouldLoadMore 统一判定。
     */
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
                        // 请求没成功 ≠ 空页（空页才判到底）：保留已加载数据，游标不前进。
                        // 原因日志由 ExploreApi.historyPage 在请求现场记（那里 lastError 最准）
                        moreError = "播放历史接口无响应"
                        return@fold
                    }
                    val before = entries.size
                    val merged = mergeHistoryEntries(entries, page.entries)
                    // 整页重复 = 合并前后条数相同。entries 从首页回填起就是归一去重过的列表，
                    // 所以条数没涨就等于这一页全是已有记录
                    val addedNothing = merged.size == before
                    if (!addedNothing) entries = merged
                    nextBp = page.nextBp
                    requestedBp = bp
                    pagesLoaded += 1
                    lastPageAddedNothing = addedNothing
                    mergedTick++
                    if (addedNothing) {
                        // 游标震荡 / 回显游标：再翻也是原地打转，停止自动翻页（重进页面可刷新）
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
                    // R22：失败必须可诊断 —— 用户可见「点击重试」，不静默吞掉
                    moreError = e.message ?: "请求失败"
                    Diag.warn("history", "播放历史第 ${pagesLoaded + 1} 页失败：${e.message}")
                },
            )
        }) { ExploreApi.historyPage(bp) }
    }

    /** 状态行：「正在加载更多…」（灰字不可点）/「…点击重试」（可点）。 */
    @Composable
    fun StatusLine(text: String, onClick: (() -> Unit)? = null) {
        val base = Modifier.fillMaxWidth()
        Row(
            // clickable 放在 padding 之前（SearchPage 同款）：纵向 10dp 的留白算在点击区里
            if (onClick != null) base.clickable { onClick() }.padding(vertical = 10.dp) else base.padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
        ) {
            Text3(text, color = if (onClick != null) KugouTheme.colors.text else KugouTheme.colors.muted)
        }
    }

    // 进页面拉第一页
    LaunchedEffect(Unit) { loadFirstPage() }

    // 首页结果回填（含「首页失败 → 点击重试」后的再次成功）。
    // 用 state.value 作 key：Idle → Loading → Success 每次变化都会重跑
    LaunchedEffect(state.value) {
        val first = (state.value as? Async.Success)?.value ?: return@LaunchedEffect
        // 首页先归一去重，翻页的「无新增」判定才准：loadMore 用「合并前后条数是否相等」判整页重复，
        // 首页若自带页内重复，下一次合并会先把这些重复去掉 → 新增数少算、误判为无新增而停翻并丢掉新记录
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

    // 外层由 SubPage 提供页框（同 SquarePage 的说明）。
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> StatusCardSimple("正在加载…")
            is Async.Failure -> SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                StatusLine("加载失败：${s.message}，点击重试") { loadFirstPage() }
            }
            is Async.Success -> {
                val first = s.value
                when {
                    // 首页请求没成功（网络 / 边车 / 登录态）：不能当成「没有记录」。
                    // 未登录是其中一种，沿用「需要登录酷狗账号」文案
                    first.failed && KugouApi.lastNeedsLogin -> StatusCardSimple("需要登录酷狗账号")
                    first.failed -> SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        StatusLine("加载失败，点击重试") { loadFirstPage() }
                    }
                    // 首页刚回来、回填前的过渡帧：按加载中处理，避免闪一帧「还没有播放记录」
                    pagesLoaded == 0 -> StatusCardSimple("正在加载…")
                    entries.isEmpty() -> StatusCardSimple(
                        if (KugouApi.lastNeedsLogin) "需要登录酷狗账号"
                        else "还没有播放记录",
                    )
                    else -> {
                        days.forEach { day ->
                            SaltGroupTitle(day.label)
                            SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                    day.songs.forEachIndexed { i, song ->
                                        DataTableRow(
                                            index = "▶",
                                            coverUrl = song.coverUrl(120),
                                            title = song.title,
                                            subtitle = song.singer,
                                            album = song.albumName,
                                            duration = song.durationText,
                                            onRowClick = { playSongsFromQueue(day.songs, i) },
                                            favorite = song,
                                            onMv = { requestMv(song) },
                                        )
                                    }
                                }
                            }
                        }

                        // 触底加载 footer（SearchPage 单曲 tab 同款）：1px 占位的 positionInRoot
                        // 进入视口（含提前量）即拉下一页。失败后等用户点「点击重试」再试
                        // （不自动重试，否则滚动事件会连环打失败请求）；mergedTick 让
                        // 「追加后 footer 仍在视口」的页继续自动翻。
                        if (nextBp != null) {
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
                                    // 清错误再自增：触发器在 error 非空时会直接返回
                                    moreError = null
                                    retryTick++
                                }
                            }
                            // 窗口高度也作 key（DiscoverAutoloadTrigger 同款）：高度由 0 变为合法时
                            // 不必等滚动就重新判定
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

/** 广场封面网格列数（内容区宽度稳定，固定三列）。 */
private const val SQUARE_GRID_COLUMNS = 3

/** 标签 chip。 */
@Composable
private fun TagChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text3(
        text = label,
        color = if (selected) KugouTheme.colors.text else KugouTheme.colors.muted,
        modifier = Modifier
            .padding(end = 8.dp, bottom = 8.dp)
            .background(
                if (selected) KugouTheme.colors.selectedBackground else KugouTheme.colors.subtle,
                RoundedCornerShape(999.dp),
            )
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 5.dp),
        maxLines = 1,
    )
}

/**
 * 简单状态卡（本文件内部用，避免依赖 BrowsePages 的私有实现）。
 * 给了 [onRetry] 时整张卡可点（文案自带「点击重试」）。
 */
@Composable
private fun StatusCardSimple(text: String, onRetry: (() -> Unit)? = null) {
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
