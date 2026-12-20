package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.AlbumBrief
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Playlist
import cn.spw.kugou.lite.sidecar.SearchApi
import cn.spw.kugou.lite.sidecar.SearchResult
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/**
 * 搜索页。
 *
 * ## 为什么用 `BasicTextField` 而不是宿主原生输入框
 *
 * 宿主（Salt / Voxzen）**没有暴露可复用的输入框原生组件** —— 已用
 * `list_markers.py` 扫描过全部 42147 个 class，`TextField` 相关的
 * `com.moriafly.salt.ui.*` 组件只有展示型（Text / Card / Item / Switch 等），
 * 没有文本输入。因此这里退回 Compose Foundation 的 `BasicTextField` 自绘外观，
 * 其余所有容器与按钮仍用宿主原生控件。
 *
 * ## 搜索不自动触发
 *
 * 只在用户按「搜索」或回车时发请求。一边打字一边请求会打爆第三方接口
 * （它有 2 分钟缓存和频率限制），也会让 UI 抖动。
 */
/**
 * 搜索页 —— 2026-11 改版：热搜词 + 输入建议 + 综合 Tab。
 *
 * ## 三态
 *
 * 1. **空态**（未提交检索词）：搜索框 + 热搜词 chips（`/search/hot`），
 *    输入中显示建议列表（`/search/suggest`，300ms 防抖，点建议即检索）
 * 2. **结果态**（回车或点热搜/建议）：`SlidingTabBar` 四个 Tab
 *    （单曲/歌手/专辑/歌单），**懒加载**——首次切入才发对应请求；
 *    计数来自各端点 total（`/search/complex` 实测不可用，裁决 R2）
 * 3. 各 Tab 内容：单曲 `DataTableRow`、歌手/专辑/歌单 `CoverGridCard` 网格
 *
 * ## 回车提交保留
 *
 * `SearchBox` 的 `onPreviewKeyEvent` 回车拦截不变；只提交不实时搜索，
 * 建议是唯一跟随输入的请求（防抖 + 轻量）。
 */
/** 搜索结果的封面网格列数（内容区宽度稳定，固定三列）。 */
private const val SEARCH_GRID_COLUMNS = 3

// ============================================================
// 单曲 tab 分页纯逻辑（SearchPagingTest 钉住）
// ============================================================

/** footer 几何判定的提前量（px）：footer 顶部进入视口底缘下方 200px（≈ 末尾三行）就先触发。 */
internal const val SEARCH_FOOTER_SLACK_PX = 200f

/**
 * 下一页页码 = 已请求过的页数 + 1。
 *
 * ## 为什么不用 MD3 的「本地条数 ~/ 30 + 1」
 *
 * MD3 kugou_provider.dart:863 用 `currentCount ~/ 30 + 1` 推页码，前提是
 * 「每页都拉满 pagesize」。但酷狗服务端对 pagesize 有内部上限、可能少回
 * （PlaylistPagingTest 记录过请求 50 只回 48 的实例）：一旦某页少回，
 * 本地条数整除就会算错页码、反复重拉同一页。服务端 `page=N` 就回第 N 页
 * 窗口，按「请求过几页」记账不会错位。
 */
internal fun searchNextPage(pagesLoaded: Int): Int = if (pagesLoaded < 1) 1 else pagesLoaded + 1

/**
 * 把一批翻页结果按 hash 去重后追加到现有列表尾部。
 *
 * 翻页窗口在服务端可能重叠（同页数据边界抖动），同 hash 只保留首次出现；
 * 原列表顺序与内容原样保留（纯函数返回新列表），列表只在尾部增长，
 * 详情滚动位置不被打断。hash 为空的歌无法标识身份（搜索结果理论都有 hash，
 * 但防御性保留），直接追加不参与去重 —— MD3 kugou_provider.dart:872 同款口径。
 */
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

/**
 * 单曲 tab 的「还有没有下一页」判定：已加载数 < 服务端 total 才继续。
 *
 * ## 与歌单续拉（hasMorePages）的差异
 *
 * QueueExtend.hasMorePages 在 total 未知（0）但本页有数据时保守地继续试 ——
 * 那里是手动「加载更多」，试错成本由用户承担。搜索页 footer 常驻视口会
 * **自动**反复触发，「未知就继续」等于死循环拉取；而 /search 有歌时必回
 * total（KugouApi.search 对缺失 total 用 songs.size 兜底），total ≤ 0 或
 * loaded ≤ 0 只可能是空页，一律判停。
 */
internal fun searchHasMore(total: Int, loaded: Int): Boolean =
    loaded > 0 && total > 0 && loaded < total

/**
 * 把翻页请求的可空返回值收敛成非空（lead 裁决 A）。
 *
 * [KugouApi.search] 返回 `SearchResult?`：登录态失效/网络层异常时是 null。
 * 翻页拿到 null 必须**显式报错走 onFailure**（footer 变「点击重试」），
 * 不能静默当空页把分页判停 —— 空页与「这次请求根本没成功」是两回事。
 * 抛出的异常由 [ApiExec.run] 捕获转 Result.failure，不会崩线程。
 */
internal fun searchPageOrError(pageResult: SearchResult?): SearchResult =
    pageResult ?: error("搜索接口无响应")

/**
 * footer 几何判定：footer 顶部进入视口（含提前量）即认为「接近末尾」。
 *
 * 与 MD3 search_page.dart L597 的 `pixels >= maxScrollExtent - 200` 同一数值；
 * 本页面是整页滚动（插件拿不到 ScrollState），所以与刷歌推荐详情页一样改用
 * footer 的 positionInRoot 做几何判定（DiscoverAutoload.discoverFooterReached 同款）。
 * 视口高度非法（0/负，宿主布局异常）时不触发。
 */
internal fun searchFooterReached(
    footerY: Float,
    rootHeightPx: Int,
    slackPx: Float = SEARCH_FOOTER_SLACK_PX,
): Boolean {
    if (rootHeightPx <= 0) return false
    return footerY < rootHeightPx + slackPx
}

/**
 * 翻页回包是否属于上一轮搜索（2026-12-12）。
 *
 * 翻页走裸 `ApiExec.run`，不像第一页那样有 `MutableAsyncState` 的代号保护。
 * 成功分支原本自己比对关键词，**失败分支没有**：旧关键词的翻页失败在新关键词
 * 搜索之后才到达，会把「加载失败，点击重试」安到新关键词头上，并且让新关键词的
 * 自动翻页停住（错误非空时触发器直接返回）。
 *
 * 按轮次而不是按关键词比对：同一个关键词重新搜一遍，上一轮还在途的翻页同样作废
 * （否则它的第 2 页会拼进新一轮的第 1 页后面，页码记账也跟着乱）。
 */
internal fun searchPageIsStale(requestGen: Int, currentGen: Int): Boolean =
    requestGen != currentGen

@Composable
fun SearchPage(onPick: (Song, List<Song>, Int) -> Unit) {
    var keyword by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf("") }
    var selectedTab by remember { mutableStateOf(0) }

    val songState = rememberAsyncState<SearchResult?>()
    val artistState = rememberAsyncState<List<cn.spw.kugou.lite.sidecar.Artist>>()
    val albumState = rememberAsyncState<SearchApi.SearchPage<AlbumBrief>?>()
    val specialState = rememberAsyncState<SearchApi.SearchPage<Playlist>?>()
    val hotState = rememberAsyncState<List<String>>()
    val suggestState = rememberAsyncState<List<String>>()

    // 单曲 tab 分页状态（对照 MD3 loadMoreSearchResults，Task 2）
    var songPagesLoaded by remember { mutableStateOf(0) } // 已请求过的页数（翻页记账，见 searchNextPage）
    var songMoreLoading by remember { mutableStateOf(false) }
    var songMoreError by remember { mutableStateOf<String?>(null) }
    var songFooterY by remember { mutableStateOf(Float.POSITIVE_INFINITY) }
    var songRetryTick by remember { mutableStateOf(0) }
    var songMergedTick by remember { mutableStateOf(0) } // 每次成功追加自增，驱动触发器重跑
    // 单曲搜索的轮次：每次 resetSongPaging 自增。翻页回包凭它判断是否已过期（见 searchPageIsStale）
    var songSearchGen by remember { mutableStateOf(0) }

    /** 新关键词提交时重置单曲分页状态（与 songState.reset() 配对调用）。 */
    fun resetSongPaging() {
        songSearchGen++
        songPagesLoaded = 0
        songMoreLoading = false
        songMoreError = null
        songFooterY = Float.POSITIVE_INFINITY
        songRetryTick = 0
        songMergedTick = 0
    }

    /**
     * 拉取单曲下一页并追加（footer 触发 / 失败重试共用）。
     *
     * 页码按「已请求页数 + 1」记账（searchNextPage），只在翻页请求成功后记账 ——
     * 失败留在同一页等重试。防过期：dispatch 时捕获当前搜索轮次，回调到达时
     * 轮次已变（换了关键词，或同一关键词重新搜过）则整体作废 —— 成功、失败都不落地，
     * 连 loading 标记也不碰（它此刻属于新一轮）。只比对关键词还不够：失败分支
     * 此前没有比对，旧关键词的失败会把「点击重试」安到新关键词头上。
     */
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
        ApiExec.run({ result ->
            // 属于上一轮搜索：整体丢弃（见 searchPageIsStale）
            if (searchPageIsStale(gen, songSearchGen)) return@run
            songMoreLoading = false
            result.fold(
                onSuccess = { pageResult ->
                    if (query != submitted) return@fold // 关键词已换：旧结果作废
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
                    // R22：失败必须可诊断 —— 用户可见「点击重试」，不静默吞掉
                    songMoreError = e.message ?: "请求失败"
                    Diag.warn("search-ext", "单曲翻页失败：${e.message}")
                },
            )
        }) {
            // null（登录失效/网络层失败）→ 显式报错走 onFailure 显示「点击重试」，
            // 不能静默当空页终止分页（lead 裁决 A）
            searchPageOrError(KugouApi.search(query, page = page))
        }
    }

    // 热搜词：进页面拉一次
    LaunchedEffect(Unit) { hotState.load { SearchApi.hotWords() } }
    // 输入建议：300ms 防抖；已提交的同词不再拉建议
    LaunchedEffect(keyword) {
        // 关键词一变就作废旧建议（BUG-53）：否则 300ms 防抖期间界面上还是
        // 上一个词的建议，用户点了会搜到他没输入的东西。
        suggestState.reset()
        kotlinx.coroutines.delay(300)
        if (keyword.isNotBlank() && keyword != submitted) {
            suggestState.load { SearchApi.suggest(keyword) }
        }
    }
    // 懒加载：切到某 Tab 才发该 Tab 的请求；单曲 Tab 在提交时立即加载。
    // 判定走 shouldLoadForTab（曾用 `== null` 恒假导致一个请求都不发，见该函数注释）。
    LaunchedEffect(submitted, selectedTab) {
        if (submitted.isBlank()) return@LaunchedEffect
        when (selectedTab) {
            0 -> if (shouldLoadForTab(songState.value)) {
                // 首屏即第 1 页：dispatch 前同步记账。刻意不在 load 的 block 里写
                // songPagesLoaded —— block 跑在后台线程且不受 generation 防护，
                // 用户快速改词后迟到的旧 block 会把新会话的记账污染成 1。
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

    BoxWithConstraints(Modifier.fillMaxWidth()) {
    val showAlbum = maxWidth.value >= TABLE_ALBUM_MIN_WIDTH_DP
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                SearchBox(
                    value = keyword,
                    onValueChange = { keyword = it },
                    onSubmit = {
                        if (keyword.isNotBlank()) {
                            submitted = keyword
                            selectedTab = 0
                            resetSongPaging()
                            songState.reset()
                            artistState.reset()
                            albumState.reset()
                            specialState.reset()
                        }
                    },
                )
            }
        }

        when {
            // -------------------------------------------------- 空态：热搜 + 建议
            showHot -> {
                when (val h = hotState.value) {
                    is Async.Success -> if (h.value.isNotEmpty()) {
                        SaltGroupTitle("热搜")
                        SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                                androidx.compose.foundation.layout.FlowRow {
                                    h.value.take(20).forEach { word ->
                                        HotChip(word) {
                                            keyword = word
                                            submitted = word
                                            selectedTab = 0
                                            resetSongPaging(); songState.reset(); artistState.reset(); albumState.reset(); specialState.reset()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    else -> Unit // 热搜拉取中/失败不占位
                }
            }

            // -------------------------------------------------- 输入中：建议
            showSuggest -> {
                val list = (suggestState.value as Async.Success).value
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        list.take(10).forEach { hint ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        keyword = hint
                                        submitted = hint
                                        selectedTab = 0
                                        resetSongPaging(); songState.reset(); artistState.reset(); albumState.reset(); specialState.reset()
                                    }
                                    .padding(horizontal = 16.dp, vertical = 9.dp),
                            ) {
                                Text3("⌕", color = KugouTheme.colors.faint)
                                Text3(
                                    text = hint,
                                    color = KugouTheme.colors.text,
                                    modifier = Modifier.padding(start = 10.dp),
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            // -------------------------------------------------- 结果态：综合 Tab
            showResults -> {
                val songTotal = (songState.value as? Async.Success)?.value?.total?.takeIf { it > 0 }
                // 歌手端点实测**无 total 字段**，所以不显示计数（不要用当前页条数冒充）
                val albumTotal = (albumState.value as? Async.Success)?.value?.total?.takeIf { it > 0 }
                val specialTotal = (specialState.value as? Async.Success)?.value?.total?.takeIf { it > 0 }
                val tabs = listOf(
                    "单曲" + (songTotal?.let { " $it" } ?: ""),
                    "歌手",
                    "专辑" + (albumTotal?.let { " $it" } ?: ""),
                    "歌单" + (specialTotal?.let { " $it" } ?: ""),
                    "有声书",
                )
                SlidingTabBar(tabs = tabs, selected = selectedTab, onSelect = { selectedTab = it })

                when (selectedTab) {
                    0 -> {
                        SongResultList(submitted, songState.value, showAlbum, onPick)
                        // 单曲 tab 分页 footer（对照 MD3 search_page.dart L593-601 触底加载）。
                        // 模式与刷歌推荐详情页（DetailPage L438-454）一致：1px 占位 footer
                        // 的 positionInRoot 进入视口（含提前量）即拉下一页。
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
                                    Text3("正在加载更多…", color = KugouTheme.colors.muted)
                                }
                                songMoreError != null -> Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            // 清错误再自增：触发器在 error 非空时会直接返回
                                            songMoreError = null
                                            songRetryTick++
                                        }
                                        .padding(vertical = 10.dp),
                                    horizontalArrangement = Arrangement.Center,
                                ) {
                                    Text3("加载失败，点击重试", color = KugouTheme.colors.text)
                                }
                            }
                            // 自动触发：footer 进入视口即拉下一页。失败后等用户点
                            // 「点击重试」再试（不自动重试，否则滚动事件会连环打失败请求）；
                            // songMergedTick 让「追加后 footer 仍在视口」的页继续自动翻。
                            LaunchedEffect(songFooterY, songRetryTick, songMergedTick, submitted) {
                                if (songMoreError != null) return@LaunchedEffect
                                if (!searchFooterReached(songFooterY, windowHeightPx)) return@LaunchedEffect
                                loadMoreSongs()
                            }
                        }
                    }
                    1 -> ArtistGrid(artistState.value)
                    2 -> AlbumGrid(albumState.value)
                    3 -> SpecialGrid(specialState.value)
                    // 有声书分区（T-H）：自带懒加载（active 且关键词非空才发请求），不进上面的 LaunchedEffect。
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
                    else "搜索失败：${KugouApi.lastError ?: "未知错误"}",
                )
                result.songs.isEmpty() -> StatusCard("没有找到「$query」相关的歌曲")
                else -> {
                    SaltGroupTitle("找到 ${result.total} 首")
                    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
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
                                    // 右键「播放 MV」：没有关联 MV 的歌点下去不会有反应（见 requestMv）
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

/** 搜索结果·歌手网格（实测无头像 → 占位音符封面）。 */
@Composable
private fun ArtistGrid(state: Async<List<cn.spw.kugou.lite.sidecar.Artist>>) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> StatusCard("正在搜索…")
        is Async.Failure -> StatusCard("搜索失败：${s.message}")
        is Async.Success -> {
            val artists = s.value
            if (artists.isEmpty()) {
                StatusCard("没有找到相关歌手")
            } else {
                SaltGroupTitle("歌手")
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        gridRows(artists, SEARCH_GRID_COLUMNS).forEach { row ->
                            Row(Modifier.fillMaxWidth()) {
                                row.forEach { artist ->
                                    CoverGridCard(
                                        coverUrl = null,
                                        title = artist.name,
                                        subtitle = "歌手",
                                        modifier = Modifier.weight(1f).padding(4.dp),
                                    ) { PageNav.openArtist(artist.id, artist.name) }
                                }
                                repeat(SEARCH_GRID_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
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
private fun AlbumGrid(state: Async<SearchApi.SearchPage<AlbumBrief>?>) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> StatusCard("正在搜索…")
        is Async.Failure -> StatusCard("搜索失败：${s.message}")
        is Async.Success -> {
            val page = s.value
            if (page == null || page.items.isEmpty()) {
                StatusCard("没有找到相关专辑")
            } else {
                SaltGroupTitle("专辑")
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        gridRows(page.items, SEARCH_GRID_COLUMNS).forEach { row ->
                            Row(Modifier.fillMaxWidth()) {
                                row.forEach { album ->
                                    CoverGridCard(
                                        coverUrl = album.coverAt(300),
                                        title = album.name,
                                        subtitle = album.artist,
                                        modifier = Modifier.weight(1f).padding(4.dp),
                                    ) { PageNav.openAlbum(album.id, album.name) }
                                }
                                repeat(SEARCH_GRID_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 搜索结果·歌单网格（点进统一详情页，gid）。 */
@Composable
private fun SpecialGrid(state: Async<SearchApi.SearchPage<Playlist>?>) {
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
                SaltGroupTitle("歌单")
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        gridRows(page.items, SEARCH_GRID_COLUMNS).forEach { row ->
                            Row(Modifier.fillMaxWidth()) {
                                row.forEach { pl ->
                                    CoverGridCard(
                                        coverUrl = pl.coverAt(300),
                                        title = pl.name,
                                        subtitle = "${pl.songCount} 首",
                                        modifier = Modifier.weight(1f).padding(4.dp),
                                    ) { PageNav.openPlaylist(pl.id, pl.name) }
                                }
                                repeat(SEARCH_GRID_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 热搜词 chip（选中态用 subtle，不用 accent —— 反目标约束）。 */
@Composable
private fun HotChip(word: String, onClick: () -> Unit) {
    Text3(
        text = word,
        color = KugouTheme.colors.text,
        modifier = Modifier
            .padding(end = 8.dp, bottom = 8.dp)
            .background(
                KugouTheme.colors.subtle,
                RoundedCornerShape(999.dp),
            )
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 5.dp),
        maxLines = 1,
    )
}

/**
 * 自绘搜索框（支持回车提交）。
 *
 * ## 回车提交的实现
 *
 * 用 `Modifier.onPreviewKeyEvent` 拦 `Key.Enter`。选 `onPreviewKeyEvent`
 * 而不是 `onKeyEvent`：BasicTextField 内部会消费方向键/编辑键，
 * 预览阶段拦截才能保证回车一定被我们拿到。
 *
 * 同时保留右侧「搜索」按钮点击，两种方式都能触发。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun SearchBox(
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(38.dp)
            .background(KugouTheme.colors.subtle, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(color = KugouTheme.colors.text, fontSize = 14.sp),
            cursorBrush = SolidColor(KugouTheme.colors.accent),
            modifier = Modifier
                .weight(1f)
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown &&
                        (event.key == Key.Enter || event.key == Key.NumPadEnter)
                    ) {
                        onSubmit()
                        true
                    } else {
                        false
                    }
                },
        )
        Text3(
            text = "搜索",
            color = KugouTheme.colors.text,
            modifier = Modifier.clickable { onSubmit() },
        )
    }
}

/** 状态提示卡片。 */
@Composable
private fun StatusCard(message: String) {
    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text3(text = message, color = KugouTheme.colors.muted)
        }
    }
}

/**
 * 自绘文本。
 *
 * 用 Compose 的 `Text` 是因为这几处需要自定义颜色/字号，而宿主的
 * `SaltText` 只暴露 text/modifier/maxLines/overflow（不带 style），
 * 无法表达「次要说明文字用暗一点的颜色」这种层级。
 */
@Composable
internal fun Text3(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    overflow: androidx.compose.ui.text.style.TextOverflow = androidx.compose.ui.text.style.TextOverflow.Clip,
) {
    androidx.compose.foundation.text.BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(color = color, fontSize = 14.sp),
        maxLines = maxLines,
        overflow = overflow,
    )
}
