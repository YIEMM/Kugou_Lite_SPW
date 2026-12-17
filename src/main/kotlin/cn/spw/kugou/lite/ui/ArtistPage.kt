package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.AlbumBrief
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.ExploreApi
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/**
 * 歌手页（2026-11 改版）。
 *
 * ## 结构
 *
 * 头部横幅（头像 + 名字 + 专辑/歌曲/粉丝数 + 关注按钮）→ 三个 Tab：
 * **热门歌曲** / **专辑** / **歌手信息**。
 *
 * ## 关注状态（裁决 R3）
 *
 * `/artist/detail` 的 `user_status` 实测**不随 follow/unfollow 变化**
 * （请求成功但状态不变），所以：
 * - 首帧以 `user_status` 作参考（0=未关注）
 * - 点击后**乐观翻转** UI 状态并立即发请求
 * - 请求失败才回滚
 *
 * 这是装饰性功能，短暂不一致可接受；真机验证时会确认最终语义。
 *
 * ## 「一次拉全」（P1）
 *
 * 两个列表接口默认只回 30 条，早期各调一次就完事 → **歌手页永远只有
 * 30 首歌 / 30 张专辑**，第 31 条之后对用户不存在，也没有任何提示。
 *
 * 现在改成「先出第一页 → 后台循环追加」，判据抽成纯函数放在
 * [ArtistPaging] 里（[artistSongsHasMore] / [shouldContinueArtistPaging]），
 * 这里只负责编排。三个关键约束：
 *
 * 1. **首屏状态与累计列表分开存**。`hotState` 只表示首屏的 Async 状态；
 *    追加只写 [hotSongs]。否则每翻一页都把状态打回 Loading，整块内容会
 *    闪一下、滚动位置也归零。
 * 2. **失败保留已加载部分**。追加失败只记一条 `hotLoadError`，不清空列表
 *    —— 用户至少还能听/看前面拿到的；失败的页不算翻过，页脚那条提示
 *    同时是重试入口（2026-12-13，见 [artistMoreFailedHint]）。诊断信息走 [Diag]（R22）。
 * 3. **有页上限**（[ARTIST_MAX_PAGES]）。头部歌手 1000+ 首，无上限地连发
 *    请求会触发酷狗频控（详情页已有实测教训），反而把本来能用的页面拖死。
 */
@Composable
fun ArtistPage() {
    val artistId = PageNav.artistId
    val detailState = rememberAsyncState<ExploreApi.ArtistDetail?>()
    // 首屏状态：只表示「第一页」的加载结果（Idle/Loading/Failure/Success）
    val hotState = rememberAsyncState<KugouApi.ArtistSongPage>()
    val albumState = rememberAsyncState<ExploreApi.AlbumPage>()
    var tab by remember { mutableStateOf(0) }
    var following by remember { mutableStateOf(false) }
    var followBusy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    // 2026-12-17（P4/U2）：首屏失败的可点重试令牌——重跑详情 + 热门歌曲第一页 + 专辑第一页。
    var firstScreenRetry by remember(artistId) { mutableStateOf(0) }

    // ------------------------------------------------ 分页累计状态（歌曲）
    //
    // 全部按 artistId remember：切换歌手时整体重建，避免上一个歌手的列表串进来。
    var hotSongs by remember(artistId) { mutableStateOf<List<Song>>(emptyList()) }
    var hotTotal by remember(artistId) { mutableStateOf(0) }
    var hotPage by remember(artistId) { mutableStateOf(0) }
    var hotHasMore by remember(artistId) { mutableStateOf(false) }
    var hotCapped by remember(artistId) { mutableStateOf(false) }
    var hotLoadingMore by remember(artistId) { mutableStateOf(false) }
    var hotLoadError by remember(artistId) { mutableStateOf<String?>(null) }

    // ------------------------------------------------ 分页累计状态（专辑）
    var albumItems by remember(artistId) { mutableStateOf<List<AlbumBrief>>(emptyList()) }
    var albumTotal by remember(artistId) { mutableStateOf(0) }
    var albumPage by remember(artistId) { mutableStateOf(0) }
    var albumHasMore by remember(artistId) { mutableStateOf(false) }
    var albumCapped by remember(artistId) { mutableStateOf(false) }
    var albumLoadingMore by remember(artistId) { mutableStateOf(false) }
    var albumLoadError by remember(artistId) { mutableStateOf<String?>(null) }

    LaunchedEffect(artistId, firstScreenRetry) {
        if (artistId.isBlank()) return@LaunchedEffect
        // 切换歌手：先把上一个歌手的累计状态清掉（remember(artistId) 已重建，
        // 这里再显式清一次是为了「同一 artistId 但页面被重新进入」的情况）
        hotSongs = emptyList(); hotTotal = 0; hotPage = 0
        hotHasMore = false; hotCapped = false; hotLoadingMore = false; hotLoadError = null
        albumItems = emptyList(); albumTotal = 0; albumPage = 0
        albumHasMore = false; albumCapped = false; albumLoadingMore = false; albumLoadError = null

        detailState.load { ExploreApi.artistDetail(artistId) }
        // 不要把 Result 就地抹平成空列表（N23）：网络失败 / 未登录 / JSON 异常
        // 全都变成 Success(emptyList()) → UI 显示「该歌手暂无歌曲」，
        // 用户永远不知道该去登录还是重试。这里保留失败态交给 UI 呈现。
        hotState.load {
            KugouApi.artistSongPage(artistId, page = 1, pageSize = ARTIST_SONGS_PAGE_SIZE, sort = "hot")
        }
        albumState.load { ExploreApi.artistAlbums(artistId, page = 1, pageSize = ARTIST_ALBUMS_PAGE_SIZE) }
    }

    /**
     * 拉下一批热门歌曲并**追加**到 [hotSongs]。
     *
     * 防重入靠 [hotLoadingMore]。为什么用回调递归而不是 suspend 循环：与
     * [DetailPage.requestNextPage] 保持同一套写法 —— 每次 `ApiExec.run` 只是
     * 往线程池**提交**一个任务然后返回，不会在栈上叠递归。
     */
    fun requestNextHotPage() {
        if (hotLoadingMore || !hotHasMore) return
        val next = hotPage + 1
        if (!shouldContinueArtistPaging(hotPage, ARTIST_MAX_PAGES)) {
            // 数据层面还有更多，但已经到上限：记下来给 UI 提示「可能未拉全」
            hotCapped = true
            hotHasMore = false
            Diag.info("[artist] 热门歌曲已达页数上限 $ARTIST_MAX_PAGES，停止续拉（已 ${hotSongs.size} 首）")
            return
        }
        hotLoadingMore = true
        // 发请求前清掉上一轮的失败提示（重试入口就是那条提示，见 artistMoreFailedHint）：
        // 否则重试成功后页脚还写着「后续加载失败」。
        hotLoadError = null
        ApiExec.run(onResult = { res ->
            // 页面已经切到别的歌手：这批结果作废，不能写进新歌手的列表
            if (PageNav.artistId != artistId) return@run
            val page = res.getOrNull()
            if (res.isFailure || page == null || page.failed) {
                // 失败**保留已加载部分**（R22）：只记诊断 + 一条轻提示，不清空列表
                val msg = res.exceptionOrNull()?.message ?: "网络请求失败"
                hotLoadError = msg
                // 失败的页不算「翻过」（2026-12-13，与详情页同一条规则，见 detailPageAfterFailedMore）：
                // 页码不动、hasMore 保持真 —— 页脚的失败提示就是重试入口，点下去请求的还是第 next 页。
                // 以前这里把 hasMore 清掉，列表停在半截，只能退出重进。
                // 不会自动重试：这里直接 return，不再调 requestNextHotPage；首屏的 LaunchedEffect
                // 也不以 hotHasMore 为 key。
                hotHasMore = detailPageAfterFailedMore(pageBeforeRequest = next - 1).hasMore
                hotLoadingMore = false
                Diag.warn("[artist] 热门歌曲第 $next 页失败，保留已加载 ${hotSongs.size} 首：$msg")
                return@run
            }
            hotPage = next
            // 总数只有首页可信（与 DetailPage 的教训一致：后续页的 total 常被服务端
            // 改写成 1）。所以只在「还没有可信总数」时采纳。
            if (hotTotal <= 0 && page.total > 0) hotTotal = page.total
            // 去重：服务端在边界会重复返回上一页末尾的曲目
            val existing = hotSongs.map { it.hash.ifBlank { it.albumAudioId } }.toHashSet()
            val fresh = page.songs.filter { s ->
                val key = s.hash.ifBlank { s.albumAudioId }
                key.isNotBlank() && existing.add(key)
            }
            if (fresh.isNotEmpty()) hotSongs = hotSongs + fresh
            hotHasMore = artistSongsHasMore(
                loadedCount = hotSongs.size,
                pageSize = ARTIST_SONGS_PAGE_SIZE,
                lastBatchSize = page.rawCount,
                total = hotTotal.takeIf { it > 0 },
            )
            hotLoadingMore = false
            Diag.info(
                "[artist] 热门歌曲第 $next 页：${page.songs.size} 首（新增 ${fresh.size}，累计 ${hotSongs.size}，" +
                    "总数 ${if (hotTotal > 0) hotTotal else "未知"}，还有更多=$hotHasMore）",
            )
            if (hotHasMore) requestNextHotPage()
        }) {
            KugouApi.artistSongPage(artistId, page = next, pageSize = ARTIST_SONGS_PAGE_SIZE, sort = "hot")
        }
    }

    /**
     * 拉下一批专辑并追加到 [albumItems]。
     *
     * 专辑的 total 在响应顶层且每页都可信，所以直接按 total 判。
     */
    fun requestNextAlbumPage() {
        if (albumLoadingMore || !albumHasMore) return
        val next = albumPage + 1
        if (!shouldContinueArtistPaging(albumPage, ARTIST_MAX_PAGES)) {
            albumCapped = true
            albumHasMore = false
            Diag.info("[artist] 专辑已达页数上限 $ARTIST_MAX_PAGES，停止续拉（已 ${albumItems.size} 张）")
            return
        }
        albumLoadingMore = true
        // 同上：发请求前清掉上一轮的失败提示
        albumLoadError = null
        ApiExec.run(onResult = { res ->
            if (PageNav.artistId != artistId) return@run
            val page = res.getOrNull()
            // page.failed：接口失败回的是 failed=true 的空页，不是「这一页到底」（AlbumPage 2026-12-13 起带该标记）
            if (res.isFailure || page == null || page.failed) {
                val msg = res.exceptionOrNull()?.message ?: "网络请求失败"
                albumLoadError = msg
                // 失败的页不算「翻过」（2026-12-13，同热门歌曲）：页码不动、hasMore 保持真，页脚提示即重试入口。
                albumHasMore = detailPageAfterFailedMore(pageBeforeRequest = next - 1).hasMore
                albumLoadingMore = false
                Diag.warn("[artist] 专辑第 $next 页失败，保留已加载 ${albumItems.size} 张：$msg")
                return@run
            }
            albumPage = next
            if (albumTotal <= 0 && page.total > 0) albumTotal = page.total
            val existing = albumItems.mapNotNull { it.id }.toHashSet()
            val fresh = page.items.filter { al -> existing.add(al.id) }
            if (fresh.isNotEmpty()) albumItems = albumItems + fresh
            albumHasMore = artistSongsHasMore(
                loadedCount = albumItems.size,
                pageSize = ARTIST_ALBUMS_PAGE_SIZE,
                lastBatchSize = page.items.size,
                total = albumTotal.takeIf { it > 0 },
            )
            albumLoadingMore = false
            Diag.info(
                "[artist] 专辑第 $next 页：${page.items.size} 张（新增 ${fresh.size}，累计 ${albumItems.size}，" +
                    "总数 ${if (albumTotal > 0) albumTotal else "未知"}，还有更多=$albumHasMore）",
            )
            if (albumHasMore) requestNextAlbumPage()
        }) {
            // ExploreApi.artistAlbums 的既有返回结构不动（别的调用方在用），
            // 这里的 total 就取它的 AlbumPage.total
            ExploreApi.artistAlbums(artistId, page = next, pageSize = ARTIST_ALBUMS_PAGE_SIZE)
        }
    }

    // 首屏到达后回填累计列表，并启动续拉
    LaunchedEffect(hotState.value) {
        val s = hotState.value
        if (s !is Async.Success) return@LaunchedEffect
        val page = s.value
        // 接口失败（没登录 / 网络异常 / 风控）回的是 failed=true 的空页，不是「没有歌」（2026-12-13）：
        // 不回填、不启动续拉，界面由 artistSectionState 还原成失败态。
        if (page.failed) return@LaunchedEffect
        // 走到这里一定是「请求成功」——失败是 Failure 态，不会进 Success。
        // 所以空列表就是该歌手确实没歌。
        hotSongs = page.songs
        hotTotal = page.total
        hotPage = 1
        hotHasMore = artistSongsHasMore(
            loadedCount = page.songs.size,
            pageSize = ARTIST_SONGS_PAGE_SIZE,
            lastBatchSize = page.rawCount,
            total = page.total.takeIf { it > 0 },
        )
        if (hotHasMore) requestNextHotPage()
    }
    LaunchedEffect(albumState.value) {
        val s = albumState.value
        if (s !is Async.Success) return@LaunchedEffect
        val page = s.value
        // 接口失败回的是 failed=true 的空页，不是「没有专辑」（2026-12-13）：不回填、不启动续拉，
        // 界面由 artistSectionState 还原成失败态。
        if (page.failed) return@LaunchedEffect
        albumItems = page.items
        albumTotal = page.total
        albumPage = 1
        albumHasMore = artistSongsHasMore(
            loadedCount = page.items.size,
            pageSize = ARTIST_ALBUMS_PAGE_SIZE,
            lastBatchSize = page.items.size,
            total = page.total.takeIf { it > 0 },
        )
        if (albumHasMore) requestNextAlbumPage()
    }

    // 详情到达后初始化关注状态：服务端 user_status 或本地记录（R3 关注态不回落）
    LaunchedEffect(detailState.value) {
        (detailState.value as? Async.Success)?.value?.let { d ->
            following = FollowStore.isFollowing(artistId, d.userStatus)
        }
    }

    val detail = (detailState.value as? Async.Success)?.value
    val name = detail?.name ?: PageNav.detailTitle.ifBlank { "歌手" }
    val meta = buildString {
        if (detail != null) {
            if (detail.albumCount > 0) append("${detail.albumCount} 张专辑 · ")
            append("${detail.songCount} 首歌曲")
            if (detail.fansNums > 0) append(" · ${fansText(detail.fansNums)} 粉丝")
        } else {
            append("歌手")
        }
    }

    // ⚠️ 不要在这里再套 SaltScreen —— 调用方（KugouLitePage 的 SubPage）
    // 已经提供宿主原生页框（标题栏 + 返回键 + 滚动容器）。双层会得到双标题栏、
    // 双返回键与嵌套滚动，且内层返回键回落 PageState::requestBack 会直接退出
    // 整个插件页而不是弹栈（整分支审查 Critical）。
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showAlbum = maxWidth.value >= TABLE_ALBUM_MIN_WIDTH_DP
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
                PageHero(coverUrl = detail?.avatarUrl?.replace("{size}", "240"), title = name, meta = meta) {
                    HeroChip(if (following) "已关注" else "＋ 关注") {
                        if (followBusy) return@HeroChip
                        // 未登录：明确提示，不发请求、不改状态（避免静默回滚）
                        if (!cn.spw.kugou.lite.sidecar.AuthStore.isLoggedIn) {
                            notice = "关注需要先登录（设置 → 登录）"
                            return@HeroChip
                        }
                        followBusy = true
                        val target = !following
                        following = target // 乐观翻转
                        FollowStore.setFollowing(artistId, target) // 本地记住（R3）
                        ApiExec.run(onResult = { res ->
                            val ok = res.getOrDefault(false)
                            if (!ok) {
                                following = !target
                                FollowStore.setFollowing(artistId, !target)
                                notice = "关注操作失败，请稍后重试"
                                Diag.warn("[artist] 关注操作失败，已回滚")
                            }
                            followBusy = false
                        }) {
                            if (target) ExploreApi.follow(artistId) else ExploreApi.unfollow(artistId)
                        }
                    }
                    // 「播放热门」用**累计**列表：用户看到的全部就是能播的全部
                    val hot = hotSongs.ifEmpty { (hotState.value as? Async.Success)?.value?.songs.orEmpty() }
                    if (hot.isNotEmpty()) {
                        HeroChip("▶ 播放热门") { playSongsFromQueue(hot, 0) }
                    }
                }

                notice?.let {
                    Text3(
                        text = it,
                        color = KugouTheme.colors.muted,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }

                SlidingTabBar(
                    tabs = listOf("热门歌曲", "专辑", "信息"),
                    selected = tab,
                    onSelect = { tab = it },
                )

                when (tab) {
                    0 -> HotSongs(
                        // failed=true 的空页还原成失败态：否则会显示「该歌手暂无歌曲」
                        state = artistSectionState(hotState.value) { it.failed },
                        songs = hotSongs,
                        hasMore = hotHasMore,
                        loadingMore = hotLoadingMore,
                        remaining = artistRemainingHint(hotSongs.size, hotTotal.takeIf { it > 0 }),
                        capped = hotCapped,
                        loadError = hotLoadError,
                        showAlbum = showAlbum,
                        // 续拉失败的页脚就是重试入口（失败不算翻过，请求的还是刚才那一页）
                        onRetry = { requestNextHotPage() },
                        onRetryFirst = { firstScreenRetry++ },
                    )
                    1 -> Albums(
                        // 同热门歌曲：failed=true 的空页还原成失败态，否则会显示「该歌手暂无专辑」
                        state = artistSectionState(albumState.value) { it.failed },
                        items = albumItems,
                        hasMore = albumHasMore,
                        loadingMore = albumLoadingMore,
                        remaining = artistRemainingHint(albumItems.size, albumTotal.takeIf { it > 0 }),
                        capped = albumCapped,
                        loadError = albumLoadError,
                        onRetry = { requestNextAlbumPage() },
                        onRetryFirst = { firstScreenRetry++ },
                    )
                    else -> Info(detail)
                }
        }
    }
}

/** 歌手页专辑网格列数（内容区宽度稳定，固定三列）。 */
private const val ARTIST_GRID_COLUMNS = 3

/** 粉丝数文本。 */
private fun fansText(n: Long): String = when {
    n >= 10_000 -> "${n / 10_000}万"
    else -> n.toString()
}

/** 头部操作胶囊。 */
@Composable
private fun HeroChip(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text3(text = label, color = KugouTheme.colors.text, maxLines = 1)
    }
}

/** Tab 1：热门歌曲。 */
@Composable
private fun HotSongs(
    state: Async<KugouApi.ArtistSongPage>,
    songs: List<Song>,
    /** 续拉失败之后是否还算有下一页（失败不算翻过时为真，页脚提示才是重试入口）。 */
    hasMore: Boolean,
    loadingMore: Boolean,
    remaining: Int?,
    capped: Boolean,
    loadError: String?,
    showAlbum: Boolean,
    onRetry: () -> Unit,
    onRetryFirst: () -> Unit,
) {
    when (state) {
        is Async.Idle, is Async.Loading -> ArtistStatus("正在加载…")
        is Async.Failure -> ArtistStatus("加载失败：${state.message}（点击重试）", onClick = onRetryFirst)
        is Async.Success -> {
            // 渲染**累计**列表；songs 为空时才回落到首屏快照（防时序空窗）
            val list = songs.ifEmpty { state.value.songs }
            if (list.isEmpty()) {
                ArtistStatus("该歌手暂无歌曲")
            } else {
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        list.forEachIndexed { index, song ->
                            DataTableRow(
                                index = String.format(Locale.ROOT, "%02d", index + 1),
                                coverUrl = song.coverUrl(120),
                                title = song.title,
                                subtitle = song.singer,
                                album = song.albumName,
                                duration = song.durationText,
                                showAlbum = showAlbum,
                                onRowClick = { playSongsFromQueue(list, index) },
                                onMv = { requestMv(song) },
                                cells = DataTableCells(
                                    onAlbum = if (song.albumId.isNotBlank()) {
                                        { PageNav.openAlbum(song.albumId, song.albumName ?: "专辑") }
                                    } else null,
                                ),
                                favorite = song,
                            )
                        }
                    }
                }
                PagingFooter(
                    loadingMore = loadingMore,
                    remaining = remaining,
                    capped = capped,
                    loadError = loadError,
                    loaded = list.size,
                    unit = "首",
                    hasMore = hasMore,
                    onRetry = onRetry,
                )
            }
        }
    }
}

/** Tab 2：专辑网格。 */
@Composable
private fun Albums(
    state: Async<ExploreApi.AlbumPage>,
    items: List<AlbumBrief>,
    /** 同 [HotSongs.hasMore]。 */
    hasMore: Boolean,
    loadingMore: Boolean,
    remaining: Int?,
    capped: Boolean,
    loadError: String?,
    onRetry: () -> Unit,
    onRetryFirst: () -> Unit,
) {
    when (state) {
        is Async.Idle, is Async.Loading -> ArtistStatus("正在加载…")
        is Async.Failure -> ArtistStatus("加载失败：${state.message}（点击重试）", onClick = onRetryFirst)
        is Async.Success -> {
            val list = items.ifEmpty { state.value.items }
            if (list.isEmpty()) {
                ArtistStatus("该歌手暂无专辑")
            } else {
                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        gridRows(list, ARTIST_GRID_COLUMNS).forEach { row ->
                            Row(Modifier.fillMaxWidth()) {
                                row.forEach { al: AlbumBrief ->
                                    CoverGridCard(
                                        coverUrl = al.coverAt(300),
                                        title = al.name,
                                        subtitle = al.artist,
                                        modifier = Modifier.weight(1f).padding(4.dp),
                                    ) { PageNav.openAlbum(al.id, al.name) }
                                }
                                repeat(ARTIST_GRID_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
                PagingFooter(
                    loadingMore = loadingMore,
                    remaining = remaining,
                    capped = capped,
                    loadError = loadError,
                    loaded = list.size,
                    unit = "张",
                    hasMore = hasMore,
                    onRetry = onRetry,
                )
            }
        }
    }
}

/**
 * 续拉进度 / 失败提示。
 *
 * 只做**轻提示**，不占位、不遮内容：追加是后台行为，不该打断浏览。
 * 失败时保留「已加载 N」，让用户知道前面的是好的（R22）。
 *
 * 失败提示在「还有下一页」时同时是重试入口（2026-12-13，见 [artistMoreFailedHint]）。
 *
 * @param hasMore 失败之后是否还算有下一页；为假时失败提示不可点
 * @param onRetry 点击失败提示时的回调（重新请求刚才失败的那一页）
 */
@Composable
private fun PagingFooter(
    loadingMore: Boolean,
    remaining: Int?,
    capped: Boolean,
    loadError: String?,
    loaded: Int,
    unit: String,
    hasMore: Boolean,
    onRetry: () -> Unit,
) {
    if (loadError != null) {
        // 文案与「能不能点」由同一个 hasMore 决定：没承诺「点击重试」就不会响应点击。
        Text3(
            text = artistMoreFailedHint(loaded, unit, loadError, hasMore),
            color = if (hasMore) KugouTheme.colors.text else KugouTheme.colors.muted,
            modifier = Modifier
                .clickable(enabled = hasMore) { onRetry() }
                .padding(horizontal = 16.dp, vertical = 6.dp),
        )
        return
    }
    val text = when {
        loadingMore && remaining != null && remaining > 0 -> "正在加载剩余 $remaining $unit…"
        loadingMore -> "正在加载更多…"
        capped -> "已加载 $loaded $unit（已达上限，可能未拉全）"
        else -> null
    } ?: return
    Text3(
        text = text,
        color = KugouTheme.colors.muted,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

/** Tab 3：歌手信息。 */
@Composable
private fun Info(detail: ExploreApi.ArtistDetail?) {
    if (detail == null) {
        ArtistStatus("暂无信息")
        return
    }
    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            val intro = detail.intro?.takeIf { it.isNotBlank() }
            if (intro == null) {
                Text3("暂无简介", color = KugouTheme.colors.muted)
            } else {
                Text3(text = intro, color = KugouTheme.colors.text)
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                SmallStat("${detail.songCount}", "歌曲")
                SmallStat("${detail.albumCount}", "专辑")
                SmallStat(fansText(detail.fansNums), "粉丝")
            }
        }
    }
}

/** 信息页小指标。 */
@Composable
private fun SmallStat(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text3(text = value, color = KugouTheme.colors.text)
        Text3(text = label, color = KugouTheme.colors.muted, modifier = Modifier.padding(top = 1.dp))
    }
}

/** 状态提示。 */
@Composable
private fun ArtistStatus(text: String, onClick: (() -> Unit)? = null) {
    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .let { if (onClick != null) it.clickable { onClick() } else it }
                .padding(horizontal = 16.dp, vertical = 22.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text3(text, color = KugouTheme.colors.muted)
        }
    }
}
