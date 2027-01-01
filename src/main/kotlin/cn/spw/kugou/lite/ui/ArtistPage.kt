package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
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
    var tab by remember(artistId) { mutableStateOf(0) }
    var searchQuery by remember(artistId) { mutableStateOf("") }
    var following by remember { mutableStateOf(false) }
    var followBusy by remember { mutableStateOf(false) }
    var blocked by remember(artistId) { mutableStateOf(cn.spw.kugou.lite.sidecar.BlacklistApi.isSingerBlocked(artistId)) }
    var blockBusy by remember(artistId) { mutableStateOf(false) }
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
        ApiExec.runScoped(scope = "page:artist", onResult = { res ->
            // 页面已经切到别的歌手：这批结果作废，不能写进新歌手的列表
            if (PageNav.artistId != artistId) return@runScoped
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
                return@runScoped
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
        ApiExec.runScoped(scope = "page:artist", onResult = { res ->
            if (PageNav.artistId != artistId) return@runScoped
            val page = res.getOrNull()
            // page.failed：接口失败回的是 failed=true 的空页，不是「这一页到底」（AlbumPage 2026-12-13 起带该标记）
            if (res.isFailure || page == null || page.failed) {
                val msg = res.exceptionOrNull()?.message ?: "网络请求失败"
                albumLoadError = msg
                // 失败的页不算「翻过」（2026-12-13，同热门歌曲）：页码不动、hasMore 保持真，页脚提示即重试入口。
                albumHasMore = detailPageAfterFailedMore(pageBeforeRequest = next - 1).hasMore
                albumLoadingMore = false
                Diag.warn("[artist] 专辑第 $next 页失败，保留已加载 ${albumItems.size} 张：$msg")
                return@runScoped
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
        val isTwoCol = maxWidth >= 520.dp
        val inlineSearchBar = maxWidth >= 540.dp
        val albumCols = if (maxWidth >= 740.dp) 4 else 3
        val c = KugouTheme.colors
        val avatarUrl = detail?.avatarUrl?.replace("{size}", "480")
        val heroImages = rememberRecognizeCardImages(avatarUrl)
        val hot = hotSongs.ifEmpty { (hotState.value as? Async.Success)?.value?.songs.orEmpty() }
        val albums = albumItems.ifEmpty { (albumState.value as? Async.Success)?.value?.items.orEmpty() }

        Column(Modifier.fillMaxWidth().padding(bottom = 88.dp)) {
            // Apple Music 风格紧凑艺人 Hero 横幅（196dp，通透暗幕，贴合宿主毛玻璃）
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .height(196.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White.copy(alpha = 0.05f))
                    .border(1.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(18.dp)),
            ) {
                if (heroImages != null) {
                    Image(
                        bitmap = heroImages.blurred,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0f to Color.Black.copy(alpha = if (heroImages != null) 0.18f else 0.04f),
                                0.55f to Color.Black.copy(alpha = if (heroImages != null) 0.42f else 0.08f),
                                1f to Color.Black.copy(alpha = if (heroImages != null) 0.68f else 0.16f),
                            ),
                        ),
                )
                Row(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp, vertical = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(96.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.08f))
                            .border(2.dp, Color.White.copy(alpha = 0.30f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (heroImages != null) {
                            Image(
                                bitmap = heroImages.sharp,
                                contentDescription = name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            KugouIcon(GameIcons.User, size = 38.dp, tint = c.muted)
                        }
                    }

                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        BasicText(
                            text = name,
                            style = TextStyle(
                                color = if (heroImages != null) Color.White else c.text,
                                fontSize = 28.sp,
                                fontWeight = FontWeight.Bold,
                                lineHeight = 32.sp,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        BasicText(
                            text = meta,
                            style = TextStyle(
                                color = if (heroImages != null) Color.White.copy(alpha = 0.78f) else c.muted,
                                fontSize = 13.sp,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            modifier = Modifier.padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppleHeroActionButton(
                                text = "播放热门",
                                icon = GameIcons.Play,
                                primary = true,
                                enabled = hot.isNotEmpty(),
                                onDark = heroImages != null,
                                onClick = {
                                    if (hot.isNotEmpty()) {
                                        val jump = if (artistId.isNotBlank()) ({ PageNav.openArtist(artistId, name) }) else null
                                        playSongsFromQueue(hot, 0, sourceLabel = name, sourceAction = jump)
                                    }
                                },
                            )
                            AppleHeroActionButton(
                                text = "随机",
                                icon = GameIcons.Sort,
                                primary = false,
                                enabled = hot.isNotEmpty(),
                                onDark = heroImages != null,
                                onClick = {
                                    if (hot.isNotEmpty()) {
                                        val jump = if (artistId.isNotBlank()) ({ PageNav.openArtist(artistId, name) }) else null
                                        playSongsFromQueue(hot.shuffled(), 0, sourceLabel = name, sourceAction = jump)
                                    }
                                },
                            )
                            ArtistFollowPill(
                                following = following,
                                onDark = heroImages != null,
                                onClick = {
                                    if (followBusy) return@ArtistFollowPill
                                    if (!cn.spw.kugou.lite.sidecar.AuthStore.isLoggedIn) {
                                        notice = "请先登录酷狗账号后再关注"
                                        return@ArtistFollowPill
                                    }
                                    followBusy = true
                                    val target = !following
                                    following = target
                                    FollowStore.setFollowing(artistId, target)
                                    ApiExec.runInteractive(scope = "user:follow", onResult = { res ->
                                        val ok = res.getOrDefault(false)
                                        if (!ok) {
                                            following = !target
                                            FollowStore.setFollowing(artistId, !target)
                                            notice = if (target) "关注失败，请稍后重试" else "取消关注失败，请稍后重试"
                                            Diag.warn("[artist] 关注操作失败，已回滚")
                                        }
                                        followBusy = false
                                    }) {
                                        if (target) ExploreApi.follow(artistId) else ExploreApi.unfollow(artistId)
                                    }
                                },
                            )
                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(17.dp))
                                    .background(
                                        when {
                                            blocked -> Color(0xFFFF6B6B).copy(alpha = 0.22f)
                                            heroImages != null -> Color.White.copy(alpha = 0.14f)
                                            else -> Color.White.copy(alpha = 0.07f)
                                        },
                                    )
                                    .border(
                                        1.dp,
                                        if (blocked) Color(0xFFFF6B6B).copy(alpha = 0.45f) else Color.White.copy(alpha = 0.18f),
                                        RoundedCornerShape(17.dp),
                                    )
                                    .clickable(enabled = !blockBusy && artistId.isNotBlank()) {
                                        if (!cn.spw.kugou.lite.sidecar.AuthStore.isLoggedIn) {
                                            notice = "请先登录酷狗账号后再屏蔽歌手"
                                            return@clickable
                                        }
                                        blockBusy = true
                                        val targetBlock = !blocked
                                        ApiExec.runInteractive(scope = "user:blacklist", onResult = { res ->
                                            blockBusy = false
                                            val r = res.getOrNull()
                                            if (r != null && r.ok) {
                                                blocked = targetBlock
                                                notice = if (targetBlock) "已将「$name」加入黑名单" else "已将「$name」移出黑名单"
                                            } else {
                                                notice = r?.message?.ifBlank { null } ?: if (targetBlock) "屏蔽失败，请稍后重试" else "移出黑名单失败，请稍后重试"
                                            }
                                        }) {
                                            if (targetBlock) cn.spw.kugou.lite.sidecar.BlacklistApi.addSinger(artistId, name)
                                            else cn.spw.kugou.lite.sidecar.BlacklistApi.removeSinger(artistId, name)
                                        }
                                    }
                                    .padding(horizontal = 13.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = if (blocked) "已屏蔽" else "屏蔽",
                                    style = TextStyle(
                                        color = if (blocked) Color(0xFFFF8A8A) else if (heroImages != null) Color.White else c.text,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            notice?.let {
                Text3(
                    text = it,
                    color = c.muted,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }

            // 分段胶囊切换栏 + 歌手旗下歌曲/专辑实时搜索框
            if (inlineSearchBar) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppleSegmentedPills(
                        tabs = listOf("精选", "歌曲", "专辑", "关于"),
                        selected = tab,
                        onSelect = { tab = it },
                    )
                    Spacer(Modifier.width(12.dp))
                    AppleInlineSearchBox(
                        query = searchQuery,
                        onQueryChange = { searchQuery = it },
                        placeholder = "搜索歌曲或专辑",
                        modifier = Modifier.widthIn(min = 160.dp, max = 230.dp).weight(1f, fill = false),
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AppleSegmentedPills(
                        tabs = listOf("精选", "歌曲", "专辑", "关于"),
                        selected = tab,
                        onSelect = { tab = it },
                    )
                    AppleInlineSearchBox(
                        query = searchQuery,
                        onQueryChange = { searchQuery = it },
                        placeholder = "搜索歌手旗下的歌曲或专辑",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            val artistSourceJump: (() -> Unit)? = if (artistId.isNotBlank()) {
                { PageNav.openArtist(artistId, name) }
            } else null
            val q = searchQuery.trim()
            if (q.isNotEmpty()) {
                ArtistSearchResults(
                    query = q,
                    songs = hot,
                    albums = albums,
                    albumCols = albumCols,
                    showAlbum = showAlbum,
                    stillLoading = hotLoadingMore || albumLoadingMore,
                    sourceLabel = name,
                    sourceAction = artistSourceJump,
                )
            } else {
                when (tab) {
                    0 -> ArtistOverview(
                        detail = detail,
                        hotSongs = hot,
                        hotState = artistSectionState(hotState.value) { it.failed },
                        albums = albums,
                        albumState = artistSectionState(albumState.value) { it.failed },
                        isTwoCol = isTwoCol,
                        albumCols = albumCols,
                        onSeeAllSongs = { tab = 1 },
                        onSeeAllAlbums = { tab = 2 },
                        onSeeAbout = { tab = 3 },
                        onRetryFirst = { firstScreenRetry++ },
                        sourceLabel = name,
                        sourceAction = artistSourceJump,
                    )
                    1 -> HotSongs(
                        state = artistSectionState(hotState.value) { it.failed },
                        songs = hotSongs,
                        hasMore = hotHasMore,
                        loadingMore = hotLoadingMore,
                        remaining = artistRemainingHint(hotSongs.size, hotTotal.takeIf { it > 0 }),
                        capped = hotCapped,
                        loadError = hotLoadError,
                        showAlbum = showAlbum,
                        onRetry = { requestNextHotPage() },
                        onRetryFirst = { firstScreenRetry++ },
                        sourceLabel = name,
                        sourceAction = artistSourceJump,
                    )
                    2 -> Albums(
                        state = artistSectionState(albumState.value) { it.failed },
                        items = albumItems,
                        columns = albumCols,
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
}

/** 干净的文本胶囊关注按钮（替代容易误解的点赞大拇指图标）。 */
@Composable
private fun ArtistFollowPill(
    following: Boolean,
    onDark: Boolean,
    onClick: () -> Unit,
) {
    val c = KugouTheme.colors
    val bg = when {
        following -> c.accent.copy(alpha = 0.22f)
        onDark -> Color.White.copy(alpha = 0.14f)
        else -> Color.White.copy(alpha = 0.08f)
    }
    val border = when {
        following -> c.accent.copy(alpha = 0.55f)
        onDark -> Color.White.copy(alpha = 0.22f)
        else -> Color.White.copy(alpha = 0.12f)
    }
    val fg = when {
        following -> if (onDark) Color.White else c.accent
        onDark -> Color.White
        else -> c.text
    }
    Box(
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(17.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = if (following) "✓ 已关注" else "+ 关注",
            style = TextStyle(color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
        )
    }
}

/** Apple Music / macOS 风格分段胶囊切换栏（供歌手页及其他重构页面复用）。 */
@Composable
internal fun AppleSegmentedPills(
    tabs: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(11.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(11.dp))
            .horizontalScroll(rememberScrollState())
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEachIndexed { idx, label ->
            val active = idx == selected
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (active) Color.White.copy(alpha = 0.15f) else Color.Transparent)
                    .clickable { onSelect(idx) }
                    .padding(horizontal = 13.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = label,
                    style = TextStyle(
                        color = if (active) c.text else c.muted,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

/** 通用 Apple 风格内联胶囊搜索框（供歌手页、专辑页、歌单页复用）。 */
@Composable
internal fun AppleInlineSearchBox(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    Row(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(17.dp))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        KugouIcon(GameIcons.Search, size = 14.dp, tint = c.muted)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                BasicText(
                    text = placeholder,
                    style = TextStyle(color = c.faint, fontSize = 12.5.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = TextStyle(color = c.text, fontSize = 12.5.sp),
                cursorBrush = SolidColor(c.accent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.12f))
                    .clickable { onQueryChange("") },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = "×",
                    style = TextStyle(color = c.text, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

/** 歌手页内联搜索结果（实时匹配旗下已加载的歌曲与专辑）。 */
@Composable
private fun ArtistSearchResults(
    query: String,
    songs: List<Song>,
    albums: List<AlbumBrief>,
    albumCols: Int,
    showAlbum: Boolean,
    stillLoading: Boolean,
    sourceLabel: String? = null,
    sourceAction: (() -> Unit)? = null,
) {
    val c = KugouTheme.colors
    val q = query.lowercase(Locale.ROOT)
    val matchedSongs = remember(q, songs) {
        songs.filter { s ->
            s.title.lowercase(Locale.ROOT).contains(q) ||
                s.singer.lowercase(Locale.ROOT).contains(q) ||
                (s.albumName?.lowercase(Locale.ROOT)?.contains(q) == true)
        }
    }
    val matchedAlbums = remember(q, albums) {
        albums.filter { al ->
            al.name.lowercase(Locale.ROOT).contains(q) ||
                al.artist.lowercase(Locale.ROOT).contains(q)
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = "搜索「$query」：${matchedSongs.size} 首歌曲 · ${matchedAlbums.size} 张专辑",
                style = TextStyle(color = c.muted, fontSize = 12.5.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (stillLoading) {
                BasicText(
                    text = "仍在加载更多…",
                    style = TextStyle(color = c.faint, fontSize = 11.5.sp),
                )
            }
        }

        if (matchedSongs.isEmpty() && matchedAlbums.isEmpty()) {
            SaltCard(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 28.dp)) {
                    Text3(
                        text = if (stillLoading) "暂未匹配到「$query」，正在继续拉取该歌手更多作品…" else "未在已加载的作品中找到与「$query」匹配的歌曲或专辑",
                        color = c.muted,
                    )
                }
            }
            return
        }

        if (matchedSongs.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(
                    text = "匹配歌曲（${matchedSongs.size}）",
                    style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    matchedSongs.forEachIndexed { index, song ->
                        DataTableRow(
                            index = String.format(Locale.ROOT, "%02d", index + 1),
                            coverUrl = song.coverUrl(120),
                            title = song.title,
                            subtitle = song.singer,
                            album = song.albumName,
                            duration = song.durationText,
                            showAlbum = showAlbum,
                            onRowClick = { playSongsFromQueue(matchedSongs, index, sourceLabel = sourceLabel, sourceAction = sourceAction) },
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
        }

        if (matchedAlbums.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(
                    text = "匹配专辑（${matchedAlbums.size}）",
                    style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
                SaltCard(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        gridRows(matchedAlbums, albumCols).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { al ->
                                    CoverGridCard(
                                        coverUrl = al.coverAt(300),
                                        title = al.name,
                                        subtitle = al.artist,
                                        modifier = Modifier.weight(1f),
                                    ) { PageNav.openAlbum(al.id, al.name) }
                                }
                                repeat(albumCols - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Apple Music 风格「精选」总览页：热门单曲 2×4 置顶 → 焦点双栏（代表专辑 + 艺人速览）→ 专辑画廊。 */
@Composable
private fun ArtistOverview(
    detail: ExploreApi.ArtistDetail?,
    hotSongs: List<Song>,
    hotState: Async<KugouApi.ArtistSongPage>,
    albums: List<AlbumBrief>,
    albumState: Async<ExploreApi.AlbumPage>,
    isTwoCol: Boolean,
    albumCols: Int,
    onSeeAllSongs: () -> Unit,
    onSeeAllAlbums: () -> Unit,
    onSeeAbout: () -> Unit,
    onRetryFirst: () -> Unit,
    sourceLabel: String? = null,
    sourceAction: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // 1) 热门歌曲置顶：Apple Music 经典 2 列 × 4 行，统一收在原生通透 SaltCard 内
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppleSectionHeader(
                title = "热门歌曲",
                actionLabel = if (hotSongs.size > 8) "全部 ${hotSongs.size} 首" else "查看全部",
                onAction = onSeeAllSongs,
            )
            when (hotState) {
                is Async.Idle, is Async.Loading -> ArtistStatusInline("正在加载热门歌曲…")
                is Async.Failure -> ArtistStatusInline("加载失败：${hotState.message}（点击重试）", onClick = onRetryFirst)
                is Async.Success -> {
                    if (hotSongs.isEmpty()) {
                        ArtistStatusInline("该歌手暂无歌曲")
                    } else {
                        val preview = hotSongs.take(8)
                        val cols = if (isTwoCol) 2 else 1
                        SaltCard(Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                gridRows(preview, cols).forEachIndexed { rowIdx, row ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        row.forEachIndexed { colIdx, song ->
                                            val realIdx = rowIdx * cols + colIdx
                                            AppleCompactSongTile(
                                                song = song,
                                                modifier = Modifier.weight(1f),
                                                onClick = { playSongsFromQueue(hotSongs, realIdx, sourceLabel = sourceLabel, sourceAction = sourceAction) },
                                            )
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

        // 2) 代表专辑 + 艺人速览（原生通透 SaltCard，默认窗宽即可双栏并排）
        val latestAlbum = albums.firstOrNull()
        if (latestAlbum != null || detail != null) {
            if (isTwoCol && latestAlbum != null && detail != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    FeaturedAlbumCard(latestAlbum, Modifier.weight(1.05f))
                    ArtistBioQuickCard(detail, onSeeAbout, Modifier.weight(1f))
                }
            } else {
                if (latestAlbum != null) FeaturedAlbumCard(latestAlbum, Modifier.fillMaxWidth())
                if (detail != null) ArtistBioQuickCard(detail, onSeeAbout, Modifier.fillMaxWidth())
            }
        }

        // 3) 精选专辑画廊（最多 2 行）
        if (albums.isNotEmpty() || albumState is Async.Failure) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AppleSectionHeader(
                    title = "专辑",
                    actionLabel = if (albums.size > albumCols * 2) "全部 ${albums.size} 张" else "查看全部",
                    onAction = onSeeAllAlbums,
                )
                if (albumState is Async.Failure) {
                    ArtistStatusInline("专辑加载失败：${albumState.message}（点击重试）", onClick = onRetryFirst)
                } else {
                    val previewAlbums = albums.take(albumCols * 2)
                    SaltCard(Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            gridRows(previewAlbums, albumCols).forEach { row ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    row.forEach { al ->
                                        CoverGridCard(
                                            coverUrl = al.coverAt(300),
                                            title = al.name,
                                            subtitle = al.artist,
                                            modifier = Modifier.weight(1f),
                                        ) { PageNav.openAlbum(al.id, al.name) }
                                    }
                                    repeat(albumCols - row.size) { Spacer(Modifier.weight(1f)) }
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
private fun AppleSectionHeader(title: String, actionLabel: String, onAction: () -> Unit) {
    val c = KugouTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        BasicText(
            text = title,
            style = TextStyle(color = c.text, fontSize = 17.sp, fontWeight = FontWeight.Bold),
        )
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onAction)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            BasicText(
                text = actionLabel,
                style = TextStyle(color = c.accent, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
            )
            KugouIcon(GameIcons.ChevronRight, size = 14.dp, tint = c.accent)
        }
    }
}

@Composable
private fun FeaturedAlbumCard(album: AlbumBrief, modifier: Modifier = Modifier) {
    val c = KugouTheme.colors
    val bmp = rememberCover(album.coverAt(300), label = album.name)
    SaltCard(modifier = modifier.height(124.dp)) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .clickable { PageNav.openAlbum(album.id, album.name) }
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(96.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.White.copy(alpha = 0.06f)),
                contentAlignment = Alignment.Center,
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = album.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    KugouIcon(GameIcons.Music, size = 26.dp, tint = c.faint)
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BasicText(
                    text = "代表专辑",
                    style = TextStyle(color = c.accent, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                )
                BasicText(
                    text = album.name,
                    style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = album.artist,
                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ArtistBioQuickCard(
    detail: ExploreApi.ArtistDetail,
    onSeeAbout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    SaltCard(modifier = modifier.height(124.dp)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clickable(onClick = onSeeAbout)
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = "关于艺人",
                    style = TextStyle(color = c.text, fontSize = 14.sp, fontWeight = FontWeight.Bold),
                )
                BasicText(
                    text = "${detail.songCount} 首 · ${fansText(detail.fansNums)} 粉",
                    style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                    maxLines = 1,
                )
            }
            BasicText(
                text = detail.intro?.takeIf { it.isNotBlank() } ?: "暂无艺人简介，点击查看详细统计数据。",
                style = TextStyle(color = c.muted, fontSize = 12.sp, lineHeight = 17.sp),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 轻量无边框单曲行（置于 SaltCard 内，避免沉重的嵌套黑框）。 */
@Composable
private fun AppleCompactSongTile(
    song: Song,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = KugouTheme.colors
    val bmp = rememberCover(song.coverUrl(120), label = song.title)
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.White.copy(alpha = 0.06f)),
            contentAlignment = Alignment.Center,
        ) {
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = song.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                KugouIcon(GameIcons.Music, size = 17.dp, tint = c.faint)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                text = song.title,
                style = TextStyle(color = c.text, fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = song.albumName?.takeIf { it.isNotBlank() } ?: song.singer
            BasicText(
                text = sub,
                style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (song.durationText.isNotBlank()) {
            BasicText(
                text = song.durationText,
                style = TextStyle(color = c.faint, fontSize = 11.5.sp),
                maxLines = 1,
            )
        }
    }
}

/** 粉丝数文本。 */
private fun fansText(n: Long): String = when {
    n >= 10_000 -> "${n / 10_000}万"
    else -> n.toString()
}

/** Tab 1：全部热门歌曲。 */
@Composable
private fun HotSongs(
    state: Async<KugouApi.ArtistSongPage>,
    songs: List<Song>,
    hasMore: Boolean,
    loadingMore: Boolean,
    remaining: Int?,
    capped: Boolean,
    loadError: String?,
    showAlbum: Boolean,
    onRetry: () -> Unit,
    onRetryFirst: () -> Unit,
    sourceLabel: String? = null,
    sourceAction: (() -> Unit)? = null,
) {
    when (state) {
        is Async.Idle, is Async.Loading -> ArtistStatus("正在加载…")
        is Async.Failure -> ArtistStatus("加载失败：${state.message}（点击重试）", onClick = onRetryFirst)
        is Async.Success -> {
            val list = songs.ifEmpty { state.value.songs }
            if (list.isEmpty()) {
                ArtistStatus("该歌手暂无歌曲")
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    list.forEachIndexed { index, song ->
                        DataTableRow(
                            index = String.format(Locale.ROOT, "%02d", index + 1),
                            coverUrl = song.coverUrl(120),
                            title = song.title,
                            subtitle = song.singer,
                            album = song.albumName,
                            duration = song.durationText,
                            showAlbum = showAlbum,
                            onRowClick = { playSongsFromQueue(list, index, sourceLabel = sourceLabel, sourceAction = sourceAction) },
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

/** Tab 2：专辑网格（自适应 3/4 列）。 */
@Composable
private fun Albums(
    state: Async<ExploreApi.AlbumPage>,
    items: List<AlbumBrief>,
    columns: Int,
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
                    Column(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        gridRows(list, columns).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { al: AlbumBrief ->
                                    CoverGridCard(
                                        coverUrl = al.coverAt(300),
                                        title = al.name,
                                        subtitle = al.artist,
                                        modifier = Modifier.weight(1f),
                                    ) { PageNav.openAlbum(al.id, al.name) }
                                }
                                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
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

/** Tab 3：关于歌手（原生通透统计卡片 + 舒适排版简介）。 */
@Composable
private fun Info(detail: ExploreApi.ArtistDetail?) {
    val c = KugouTheme.colors
    if (detail == null) {
        ArtistStatus("暂无信息")
        return
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SmallStat("${detail.songCount}", "全部歌曲", Modifier.weight(1f))
            SmallStat("${detail.albumCount}", "发行专辑", Modifier.weight(1f))
            SmallStat(fansText(detail.fansNums), "酷狗粉丝", Modifier.weight(1f))
        }
        SaltCard(Modifier.fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicText(
                    text = "艺人简介",
                    style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                )
                val intro = detail.intro?.takeIf { it.isNotBlank() }
                BasicText(
                    text = intro ?: "暂无详细简介",
                    style = TextStyle(
                        color = if (intro != null) c.text.copy(alpha = 0.88f) else c.muted,
                        fontSize = 13.5.sp,
                        lineHeight = 22.sp,
                    ),
                )
            }
        }
    }
}

/** 信息页指标卡片（原生通透 SaltCard）。 */
@Composable
private fun SmallStat(value: String, label: String, modifier: Modifier = Modifier) {
    val c = KugouTheme.colors
    SaltCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 14.dp, horizontal = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            BasicText(
                text = value,
                style = TextStyle(color = c.text, fontSize = 20.sp, fontWeight = FontWeight.Bold),
            )
            BasicText(
                text = label,
                style = TextStyle(color = c.muted, fontSize = 12.sp),
            )
        }
    }
}

/** 状态提示（带外边距，用于独立 Tab）。 */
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

/** 状态提示（无外边距，用于已有 horizontal padding 的 Overview）。 */
@Composable
private fun ArtistStatusInline(text: String, onClick: (() -> Unit)? = null) {
    SaltCard(Modifier.fillMaxWidth()) {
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
