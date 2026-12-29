package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.foundation.Image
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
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
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.DiscoverApi
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/**
 * 统一详情页 —— 合并原先 5 条详情路径。
 *
 * | detailType | 来源页面 | 数据 | 操作组 |
 * |---|---|---|---|
 * | `playlist` | 我的音乐 / 搜索歌单 / 广场 | `/playlist/track/all` | 播放全部 |
 * | `rank` | 排行榜列表 | `/rank/audio` | 播放全部 |
 * | `square` | 歌单广场 | 同 playlist（gid） | 播放全部 |
 * | `daily` | 每日推荐 | `/everyday/recommend` | 播放全部 |
 * | `discover` | 发现页区块「›」 | `DiscoverApi.*`（按 sectionId） | 播放全部 |
 * | `album` | 歌曲行专辑名 / 发现新碟 | `/album/songs` | 播放全部 |
 *
 * ## 为什么合并
 *
 * 旧实现里 `SongListPage`（歌单/榜单）与 `DiscoverDetailPage`（发现区块）
 * 是两套几乎一样的代码，改动要同步两处；专辑项点击还只记日志不跳转。
 * 合并后一个文件管全部详情，`PageNav.detailType` 决定标题与数据源。
 *
 * ## 表格列
 *
 * 统一用 [DataTableRow]（# / 封面 / 标题+歌手 / 专辑 / 时长）；
 * 内容宽度 < 440dp 隐藏专辑列（LS 断点，规格 §5.8）。
 * 榜单类型额外在歌曲行下方显示歌手（榜单数据无专辑名时自然为空）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailPage() {
    val type = PageNav.detailType.ifBlank {
        // 兼容旧调用点（openRank/openPlaylist 已带 type，这里兜底）
        when {
            PageNav.detailRankId.isNotBlank() -> "rank"
            PageNav.detailPlaylistId.isNotBlank() -> "playlist"
            PageNav.detailSectionId.isNotBlank() -> "discover"
            PageNav.albumId.isNotBlank() -> "album"
            else -> "playlist"
        }
    }
    val rankId = PageNav.detailRankId
    val playlistId = PageNav.detailPlaylistId
    val sectionId = PageNav.detailSectionId
    val albumId = PageNav.albumId
    val title = PageNav.detailTitle.ifBlank { defaultTitle(type) }
    val declaredCount = PageNav.declaredCount
    val numericListId = PageNav.numericListId
    val passedCoverUrl = PageNav.detailCoverUrl

    val songs = rememberAsyncState<List<Song>>()
    val albums = rememberAsyncState<List<AlbumBrief>>()
    // 分页：以服务端声明的总数为准判断是否还有下一页。
    // 分页状态。
    //
    // ## 一次拉全（用户要求）
    //
    // 歌单详情不再「首屏只拉 50 首 + 手动加载更多」，而是**首屏就循环拉完**
    // （每页 100 条，最多 20 页 = 2000 首，足够覆盖常见歌单）。
    // 理由：用户明确要求「一下子全部加载出来」；分页交互对歌单浏览没价值，
    // 而且旧实现的「加载更多」按钮容易被忽略，看起来就像「歌单少了歌」。
    var page by remember { mutableStateOf(1) }
    var allSongs by remember { mutableStateOf(ArrayList<Song>()) }
    var hasMore by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    /** 上一页「加载更多」失败了：按钮改写成重试提示（hasMore 保持真，见 [detailPageAfterFailedMore]）。 */
    var moreLoadFailed by remember { mutableStateOf(false) }
    /** 服务端声明的曲目总数（0 = 未知）。优先用它，其次用列表页带过来的 declaredCount。 */
    var serverTotal by remember { mutableStateOf(0) }
    /** 首页服务端返回的**原始**条数（含被版权屏蔽的占位项，用于分页判定）。 */
    var firstPageRawCount by remember { mutableStateOf(0) }
    /** 累计因版权屏蔽被丢弃的条目数（用于头部提示）。 */
    var droppedTotal by remember { mutableStateOf(0) }
    /** 点无版权歌曲时的提示文案（显示成一条横幅）。 */
    // 播放异常提示统一挂到底部播放栏上方毛玻璃胶囊（PlaybackNoticeBar），不再在页面正文插宽横幅
    /**
     * 榜单拉取上限（P1 TOP500）。
     *
     * 由列表页传来的 `songcount` 推导（[rankSongsCap]）：TOP100 只拉到 100 首就够，
     * 不必为了 500 白拉空页；未知时才按 [RANK_TOP_CAP] 兜底。
     * 非榜单详情页这个值不参与任何判定。
     */
    var rankCap by remember { mutableStateOf(RANK_TOP_CAP) }
    /** 榜单服务端声明的总数（0 = 该榜单响应里没有这个字段，退回「满页续拉」）。 */
    var rankServerTotal by remember { mutableStateOf(0) }
    /** 榜单首页的**原始**条数（含屏蔽占位），用于「满页 → 还有下一页」的判定。 */
    var rankFirstRawCount by remember { mutableStateOf(0) }
    /**
     * 已探测到的无版权曲目：`hash → true`。
     *
     * 判定只认**实际取流结果**（`media_privilege` 与可播性无关，实测反证见
     * [KugouApi.probePlayability] 的注释）。
     */
    var noCopyright by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    // G17 持续加载（刷歌推荐详情）：footer 顶部 y（未量到时 +∞）+ 重试计数 + 视口高度。
    // 详情页是宿主整页滚动，拿不到 ScrollState/最后可见项下标，
    // 所以用 footer 几何判定代替「末项 ≥ size-3」下标口径（两者语义等价）。
    var autoloadFooterY by remember { mutableStateOf(Float.POSITIVE_INFINITY) }
    var autoloadRetryTick by remember { mutableStateOf(0) }
    val windowHeightPx = LocalWindowInfo.current.containerSize.height

    // ---------------------------------------------- T6b：成绩单弹层状态
    //
    // showRankingFor.current 非 null = 弹层打开（值是被点「榜」行的 album_audio_id）。
    // 开关规则（打开覆盖旧值、关闭归 null、空白 id 忽略）收进
    // [DetailRankingSheetState]（纯逻辑测试 DetailRankingEntryTest 锁定），
    // 行内入口与弹层 onDismiss 共用同一份状态，规则不会在两处漂移。
    val showRankingFor = remember { DetailRankingSheetState() }

    // T-E 评论弹层：current = 要看评论的那首歌；null = 关闭。开关规则与成绩单弹层同形态
    // （打开覆盖旧值、关闭归 null、null 入参忽略），行内入口与弹层 onClose 共用一份状态。
    val showCommentsFor = remember { DetailCommentsSheetState() }
    // 歌单 / 专辑评论：整页级弹层（评论对象是列表本身而不是某一首歌）。
    var showPlaylistComments by remember { mutableStateOf(false) }
    // 歌单收藏状态：区分自建歌单（不显示收藏按钮）、已收藏（高亮「已收藏」可取消）、未收藏（可收藏）。
    val collectScope = rememberCoroutineScope()
    var isOwnPlaylist by remember(type, playlistId) { mutableStateOf(false) }
    var isCollectedPlaylist by remember(type, playlistId) { mutableStateOf(false) }
    var collectedListId by remember(type, playlistId) { mutableStateOf("") }
    var collectBusy by remember(type, playlistId) { mutableStateOf(false) }
    LaunchedEffect(type, playlistId) {
        if ((type == "playlist" || type == "square") && playlistId.isNotBlank() && cn.spw.kugou.lite.sidecar.AuthStore.isLoggedIn) {
            val mine = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { KugouApi.userPlaylists(fresh = false) }.getOrDefault(emptyList())
            }
            val matched = mine.firstOrNull { p ->
                p.id == playlistId ||
                    p.listCreateGid == playlistId ||
                    p.fetchGid == playlistId ||
                    (numericListId.isNotBlank() && p.listId == numericListId)
            }
            if (matched != null) {
                isOwnPlaylist = matched.isOwn
                isCollectedPlaylist = !matched.isOwn
                collectedListId = matched.listId
            } else {
                isOwnPlaylist = false
                isCollectedPlaylist = false
                collectedListId = ""
            }
        }
    }
    var showAlbumComments by remember { mutableStateOf(false) }
    // 页内实时搜索（切歌单/榜单/区块时自动清空）
    var searchQuery by remember(type, rankId, playlistId, sectionId, albumId) { mutableStateOf("") }
    LaunchedEffect(type, rankId, playlistId, sectionId, albumId) {
        // G17：重进详情页/切区块 = 新会话。清掉上一批的错误与「流干涸」标记，
        // 否则上一会话的失败文案/干涸态会错误地带到新批次上。
        // T6b：切详情页/换区块 = 新会话，成绩单弹层一并清掉（旧 id 不该带到新页面）
        showRankingFor.close()
        DiscoverSession.autoload.reset()
        DiscoverSession.autoloadError = null
        DiscoverSession.autoloadLoading = false
        DiscoverSession.autoloadStaleRounds = 0
        page = 1
        allSongs = ArrayList()
        hasMore = true
        moreLoadFailed = false
        serverTotal = 0
        firstPageRawCount = 0
        droppedTotal = 0
        // 榜单上限按列表页声明的曲目数推导（见 rankSongsCap 的注释）。
        // 声明数未知（0）时退回 RANK_TOP_CAP，也就是 TOP500 的最大规模。
        rankCap = rankSongsCap(declaredCount)
        rankServerTotal = 0
        rankFirstRawCount = 0
        when (type) {
            // 榜单只拉首屏一页，剩下的交给下方 rankRequestNextPage 循环追加。
            // 不能用 ALL_AT_ONCE_PAGE_SIZE：榜单接口的安全 pagesize 没有实测过，
            // 沿用 rankSongs 的既有默认值才能保证行为不回归。
            "rank" -> songs.load {
                val p = KugouApi.rankSongPage(rankId, page = 1, pageSize = RANK_PAGE_SIZE)
                // 失败必须显式报错：空列表会被渲染成「暂无歌曲」，
                // 用户会以为榜单真的没歌（与歌单/专辑同一条 BUG-03 教训）。
                if (p.failed) error(LOAD_FAILED_MESSAGE)
                // 分页记账：用**原始**条数（含屏蔽占位），否则会提前判定到底
                rankServerTotal = p.total
                rankFirstRawCount = p.rawCount
                p.songs
            }
            "album" -> songs.load {
                val p = KugouApi.albumSongPage(albumId, page = 1, pageSize = ALL_AT_ONCE_PAGE_SIZE)
                // 接口失败必须显式报错：否则空列表会被渲染成「暂无歌曲」，
                // 用户以为专辑真的没歌（BUG-03 同类问题）。
                if (p.failed) error(LOAD_FAILED_MESSAGE)
                serverTotal = p.total
                firstPageRawCount = p.rawCount
                droppedTotal = p.droppedCount
                p.songs
            }
            "daily" -> songs.load { discoverSectionList(DiscoverApi.dailyRecommend()) }
            "discover" -> when (sectionId) {
                "daily" -> songs.load { discoverSectionList(DiscoverApi.dailyRecommend()) }
                "discover" -> {
                    // 复用区块当前批次：详情页重拉 homeDiscover()（默认游标 0）会拿到新一批，
                    // 表现为「打开歌曲列表直接替代了原来的歌」（换一批修复引入的回归，2026-11-28）。
                    // 批次为空（异常入口/无帧数据）才回退重拉（noCache，至少不吃 2 分钟缓存回放）。
                    val batch = PageNav.discoverBatch
                    if (batch.isNotEmpty()) {
                        songs.value = Async.Success(batch)
                    } else {
                        songs.load { runCatching { DiscoverApi.homeDiscover() }.getOrDefault(emptyList()) }
                    }
                }
                // 接口失败 ≠ 确实没有（2026-12-13，见 discoverSectionList）：失败进 Failure 分支显示「加载失败」，
                // 以前折成空列表后被渲染成「该列表暂无歌曲」（与上面 rank / album 分支同一条教训）。
                "newSongs" -> songs.load { discoverSectionList(DiscoverApi.newSongs()) }
                "newAlbums" -> albums.load { discoverSectionList(DiscoverApi.newAlbums()) }
                else -> songs.load { emptyList() }
            }
            // playlist / square：用大页一次拿尽可能多（listId 有值时走 /new 接口拿到完整曲目）
            else -> songs.load {
                val p = KugouApi.playlistSongPage(
                    globalCollectionId = playlistId,
                    page = 1,
                    pageSize = ALL_AT_ONCE_PAGE_SIZE,
                    listId = PageNav.numericListId,
                )
                // 同上：网络失败 ≠ 空歌单。详见 LOAD_FAILED_MESSAGE 的注释。
                if (p.failed) error(LOAD_FAILED_MESSAGE)
                serverTotal = p.total
                firstPageRawCount = p.rawCount
                droppedTotal = p.droppedCount
                p.songs
            }
        }
    }

    // ---------------------------------------------- G17 会话批次同步（2026-11-29 三重故障之三）
    //
    // 详情页复用首页批次后，DiscoverAutoloadTrigger 追加的是 **DiscoverSession.discover**，
    // 而本页渲染的是本地 allSongs —— 旧实现里 autoload 即使真拉到了新歌，
    // 详情页也看不见，只有退出重进（帧批次重新带入 merged）才可见。
    // 这正是用户体感「滚到底没反应、退出重进才有新内容」的另一半根因。
    // 这里把会话批次单向同步进 allSongs：autoload 追加 → 重组 → 列表即时增长，
    // 滚动位置由宿主滚动容器保持（只在尾部追加，前缀不变）。
    // 位置必须在 @Composable 顶层（与数据装载 LaunchedEffect 同级）：when 分支之间
    // 只能放「条件 -> 表达式」，裸语句编译不过；且 LaunchedEffect 是 @Composable，
    // 不能在另一个 LaunchedEffect 的协程体里调用。
    LaunchedEffect(type, sectionId) {
        if (type != "discover" || sectionId != "discover") return@LaunchedEffect
        // 首帧同步：批次复用路径 songs.value 已设 Success，allSongs 由上方回填覆盖；
        // 这里只兜「异常入口（批次为空、回退重拉）」下会话先于 songs 就绪的情况。
        while (true) {
            kotlinx.coroutines.delay(400)
            val session = (DiscoverSession.discover.value as? Async.Success)?.value.orEmpty()
            if (session.isEmpty()) continue
            if (allSongs.size < session.size) {
                // 只在会话增长时收敛（换一批重拉会整批替换，交给 type/sectionId 重组处理）
                allSongs = ArrayList(session)
            }
        }
    }

    // 首页结果回填 + 判定是否还有下一页（首屏用大页，所以按大页口径算位置）
    LaunchedEffect(songs.value) {
        val s = songs.value
        if (s is Async.Success) {
            allSongs = ArrayList(s.value)
            val total = if (serverTotal > 0) serverTotal else declaredCount
            hasMore = when (type) {
                // 歌单有屏蔽占位：按「翻过的位置」判断
                "playlist", "square" -> hasMoreAfterPage(
                    pageNo = 1,
                    pageSize = ALL_AT_ONCE_PAGE_SIZE,
                    rawCount = firstPageRawCount,
                    serverTotal = total,
                )
                // 专辑没有屏蔽占位问题，按已解析条数判断
                "album" -> hasMorePages(s.value.size, total)
                // 榜单：服务端没有可信 total，只能按「本页是否满页」+ 上限判断。
                // 首屏这一页就是 lastBatchSize，后面每页由 rankRequestNextPage 再判一次。
                "rank" -> rankSongsHasMore(
                    loadedCount = s.value.size,
                    pageSize = RANK_PAGE_SIZE,
                    // 用原始条数而非解析条数：屏蔽占位会让解析结果少几首，
                    // 拿它判满页会误判成「到底」（详见 KugouApi.SongPage.rawCount）。
                    lastBatchSize = if (rankFirstRawCount > 0) rankFirstRawCount else s.value.size,
                    cap = rankCap,
                    serverTotal = rankServerTotal,
                )
                else -> false
            }
        }
    }

    /**
     * 拉下一页并追加（手动按钮与自动续拉共用）。
     *
     * 自动续拉由 [TrackWatcher] 在「队列快播完」时回调，跑在监听线程上；
     * 所以这里自己负责防重入（[loadingMore]）。
     */

    /**
     * 榜单「一次拉全」：拉下一页并追加，拉到 [rankCap] 或拉不动为止。
     *
     * ## 为什么要专门一套（P1 TOP500）
     *
     * 榜单详情以前只调一次 `rankSongs(rankId)`（默认 pagesize=50），于是
     * TOP500 这类榜单永远只显示前 50 首，用户看到的就是「榜单少了 450 首」。
     *
     * 与歌单/搜索的差异（也是不能直接复用的原因）：
     * - **没有可信 total**：`/rank/audio` 的 `data` 下只有歌曲数组，
     *   没有列表接口那种 `list_info.count`，所以只能按「满页 → 还有下一页」推进；
     * - **有天然上限**：榜单是有限长度的（TOP500 = 500），攒够上限就停，
     *   顺序拉取的页数因此有界（500/50 = 最多 10 页）。
     *
     * ## 失败与去重
     *
     * - 失败**不丢已加载部分**：只停下并记日志，已经拉到的歌继续显示；
     * - 按 hash/albumAudioId 去重：服务端分页窗口在边界可能重叠，
     *   重复项会让列表「跳一下」并打断滚动位置，所以绝不重复追加。
     *
     * 追加是**只在尾部增长**（前缀不变），宿主滚动容器因此能保持滚动位置。
     */
    fun rankRequestNextPage() {
        if (loadingMore || !hasMore) return
        loadingMore = true
        moreLoadFailed = false
        val next = page + 1
        cn.spw.kugou.lite.sidecar.ApiExec.runScoped(scope = "page:detail", onResult = { res ->
            val pageData = res.getOrNull()
            // 失败判定要**同时**看异常和 failed 标志：
            // rankSongPage 在「有响应但解析不出数组 / 请求失败」时返回的是
            // SongPage(failed = true) 而不是抛异常。只判 null 的话失败页会被当成
            // 空批继续推进页码，看起来像「拉完了」，实际是静默丢数据（BUG-03 同类）。
            if (pageData == null || pageData.failed) {
                // 失败：保留已加载部分，页码不前进、也不判到底 —— 「加载更多」留着当重试入口
                // （见 detailPageAfterFailedMore）；只留下可诊断的日志（R22）
                hasMore = detailPageAfterFailedMore(pageBeforeRequest = page).hasMore
                moreLoadFailed = true
                loadingMore = false
                Diag.warn(
                    "[detail] 榜单 ${rankId} 第 $next 页失败，保留已加载 ${allSongs.size} 首：" +
                        (res.exceptionOrNull()?.message ?: "接口未返回曲目数组"),
                )
                return@runScoped
            }
            val batch = pageData.songs
            page = next
            // 总数只在「还没拿到过」时采纳（与歌单一致：后续页的计数字段不总可靠）
            if (rankServerTotal <= 0 && pageData.total > 0) rankServerTotal = pageData.total
            // 去重：同一首（按 hash，空则退回 albumAudioId）只保留首次出现
            val existingKeys = allSongs.map { s -> s.hash.ifBlank { s.albumAudioId } }.toHashSet()
            val fresh = batch.filter { s ->
                val key = s.hash.ifBlank { s.albumAudioId }
                key.isNotBlank() && existingKeys.add(key)
            }
            if (fresh.isNotEmpty()) {
                // 只在尾部追加：列表前缀不变，滚动位置不会被重置
                allSongs = ArrayList<Song>(allSongs.size + fresh.size).apply {
                    addAll(allSongs)
                    addAll(fresh)
                }
            }
            hasMore = rankSongsHasMore(
                loadedCount = allSongs.size,
                pageSize = RANK_PAGE_SIZE,
                // 原始条数（含屏蔽占位）才是「这页是否满页」的真实依据
                lastBatchSize = pageData.rawCount,
                cap = rankCap,
                serverTotal = rankServerTotal,
            )
            loadingMore = false
            Diag.info(
                "[detail] 榜单 ${rankId} 第 $next 页：本批 ${batch.size} 首（原始 ${pageData.rawCount} 条），" +
                    "累计 ${allSongs.size}/$rankCap，声明总数 $rankServerTotal，还有更多=$hasMore",
            )
            // 还有就接着拉。上限保证递归深度有界（最多 rankCap/RANK_PAGE_SIZE 轮）。
            if (hasMore) rankRequestNextPage()
        }) {
            KugouApi.rankSongPage(rankId, page = next, pageSize = RANK_PAGE_SIZE)
        }
    }

    fun requestNextPage() {
        if (loadingMore || !hasMore) return
        // 榜单走单独的循环拉取（判据不同：没有可信 total，靠满页 + 上限）
        if (type == "rank") {
            rankRequestNextPage()
            return
        }
        if (type != "playlist" && type != "square" && type != "album") return
        loadingMore = true
        moreLoadFailed = false
        val next = page + 1
        cn.spw.kugou.lite.sidecar.ApiExec.runScoped(scope = "page:detail", onResult = { res ->
            // 失败判定要同时看异常和 failed 标志（与榜单分支一致）：接口失败回的是 failed=true 的空页。
            // 失败不算「翻过」这一页，更不能按「这页 0 条」判到底 —— 那会让列表半截结束，
            // 而且「加载更多」按钮跟着消失，用户没有重试入口（2026-12-13，见 detailPageAfterFailedMore）。
            val got = res.getOrNull()
            if (res.isFailure || got == null || got.failed) {
                val step = detailPageAfterFailedMore(pageBeforeRequest = page)
                page = step.page
                hasMore = step.hasMore
                moreLoadFailed = true
                loadingMore = false
                Diag.warn(
                    "[detail] 第 $next 页加载失败，保留已加载 ${allSongs.size} 首，点「加载更多」重试：" +
                        (res.exceptionOrNull()?.message ?: "接口未返回曲目数组"),
                )
                return@runScoped
            }
            val pageData = got
            val more = pageData.songs.orEmpty()
            page = next
            // ⚠️ 总数只在**第 1 页**可信：实测第 2 页的 list_info.count 会变成 1
            // （服务端只对首页返回准确总数）。所以这里只在「还没有可信总数」时采纳，
            // 绝不每页覆盖 —— 否则第 2 页会把 122 覆盖成 1，分页当场停住。
            if (serverTotal <= 0 && pageData != null && pageData.total > 0) {
                serverTotal = pageData.total
            }
            if (pageData != null) droppedTotal += pageData.droppedCount
            // 去重：服务端在某些边界会重复返回上一页末尾的曲目，按 hash/albumAudioId 过滤
            val existingKeys = allSongs.map { s -> s.hash.ifBlank { s.albumAudioId } }.toHashSet()
            val fresh = more.filter { s ->
                val key = s.hash.ifBlank { s.albumAudioId }
                key.isNotBlank() && existingKeys.add(key)
            }
            val merged = ArrayList<Song>(allSongs.size + fresh.size).apply {
                addAll(allSongs); addAll(fresh)
            }
            if (fresh.isNotEmpty()) {
                allSongs = merged
                // ⚠️ 只在「本歌单确实正在播放」时才同步宿主队列。
                //
                // 用户反馈：打开歌单时播放列表会莫名刷新、播放被中断。
                // 根因是一次性拉全要走 requestNextPage，早期版本**每翻一页**
                // 都无条件调 appendToQueue 重建宿主队列 —— 用户只是在浏览
                // 歌单，播放队列却被替换了好几次。
                //
                // 判据：当前播放曲目 id 必须能在本歌单列表里找到。
                // 找不到就说明用户没在播这个歌单，纯加载数据即可。
                val curId = currentPlayingTrackId()
                val isPlayingThisPlaylist = curId.isNotBlank() &&
                    cn.spw.kugou.lite.host.PlaybackBridge.isPlayingFrom(merged)
                if (isPlayingThisPlaylist) {
                    runCatching {
                        cn.spw.kugou.lite.host.TrackWatcher.appendToQueue(fresh)
                        cn.spw.kugou.lite.host.PlaybackBridge.appendToQueue(
                            allSongs = merged,
                            currentTrackId = curId,
                            resolveStream = { s -> KugouApi.streamUrl(s) },
                            silent = true,
                        )
                    }.onFailure { Diag.warn("[detail] 追加队列失败：${it.message}") }
                } else {
                    Diag.info("[detail] 第 $next 页已加载，非当前播放歌单，不重建播放队列")
                }
            } else {
                allSongs = merged
            }
            // 判据（三件事分开，别混）：
            // - 「这页有没有数据」用**原始条数**（含被屏蔽占位，否则会被误判为到底）
            // - 「还有没有下一页」用**服务端声明总数** + 已翻页覆盖的位置
            val rawCount = pageData?.rawCount ?: more.size
            val total = if (serverTotal > 0) serverTotal else declaredCount
            hasMore = hasMoreAfterPage(
                pageNo = next,
                pageSize = ALL_AT_ONCE_PAGE_SIZE,
                rawCount = rawCount,
                serverTotal = total,
            )
            loadingMore = false
            Diag.info("[detail] 加载第 $next 页：${more.size} 首（累计 ${allSongs.size}，总数 $total，还有更多=$hasMore）")
            // 一次拉全：还有下一页就自动接着拉（用户明确要求「一下子全部加载出来」）
            if (hasMore && next < ALL_AT_ONCE_MAX_PAGES) {
                requestNextPage()
            }
        }) {
            if (type == "album") {
                KugouApi.albumSongPage(albumId, page = next, pageSize = ALL_AT_ONCE_PAGE_SIZE)
            } else {
                KugouApi.playlistSongPage(
                    globalCollectionId = playlistId,
                    page = next,
                    pageSize = ALL_AT_ONCE_PAGE_SIZE,
                    listId = PageNav.numericListId,
                )
            }
        }
    }

    // ⚠️ 这里**曾经**有「后台主动探测无版权」的逻辑，现已移除（实测教训）。
    //
    // 原因：探测要逐首发取流请求，连发 20+ 次会触发酷狗频控，
    // 全部返回 status=3；插件把这些「假失败」当成无版权标注，
    // 反而把本来能播的歌标成「无版权」。日志里 134 次「取流无地址」
    // 集中在几秒内，就是主动探测自己制造的。
    //
    // 现在的策略：**只按需判定** —— 用户点击播放时真的取流一次，
    // 失败且原因是版权类才标「无版权」并提示（见下面 onRowClick 与
    // BrowsePages.playSongsFromQueue 的 onUnplayable 回调）。
    // 这样零额外请求、不会频控、也不会误标。

    // 首屏拉完后，如果还有剩余页就自动接着拉（用户要求一次全量加载）
    LaunchedEffect(hasMore, allSongs.size) {
        if (hasMore && allSongs.isNotEmpty() && !loadingMore &&
            // 榜单也在首屏后自动续拉：TOP500 首屏只有 50 首，其余靠这里补齐。
            // 追加只在尾部，滚动位置由宿主容器保持（用户正在看第 1 页时不会被拽走）。
            (type == "playlist" || type == "square" || type == "album" || type == "rank")
        ) {
            requestNextPage()
        }
    }

    val c = KugouTheme.colors
    SaltScreen(title = title, onBackClick = { PageNav.backHome() }) {
        ResponsivePageContainer(maxContentWidth = 1180.dp) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val showAlbum = maxWidth.value >= TABLE_ALBUM_MIN_WIDTH_DP
            val albumCols = if (maxWidth >= 740.dp) 4 else DETAIL_GRID_COLUMNS
            val compactHero = maxWidth < 540.dp

            Column(
                modifier = Modifier.fillMaxWidth().padding(bottom = 88.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // ---------------------------------------------- 头部沉浸式 Hero
                // ⚠️ 展示必须用 allSongs，不能用 songs.value（用户反馈「还是显示 100 首」）。
                val list = allSongs.ifEmpty { (songs.value as? Async.Success)?.value.orEmpty() }
                val albumList = (albums.value as? Async.Success)?.value.orEmpty()
                val isNewAlbums = type == "discover" && sectionId == "newAlbums"
                val heroCover = passedCoverUrl.ifBlank { null }
                    ?: list.firstOrNull()?.coverUrl(480)
                    ?: albumList.firstOrNull()?.coverAt(480)
                val heroImages = rememberRecognizeCardImages(heroCover)
                val totalMinutes = remember(list) {
                    val sec = list.sumOf { it.durationSec.coerceAtLeast(0) }
                    if (sec >= 60) sec / 60 else 0
                }
                val metaLine = buildString {
                    append(
                        heroMeta(
                            type = type,
                            songCount = list.size,
                            albumCount = albumList.size,
                            declared = declaredCount,
                            dropped = droppedTotal,
                            rankCap = rankCap,
                            rankLoading = loadingMore,
                        ),
                    )
                    if (totalMinutes > 0 && !isNewAlbums) {
                        append(" · 约 $totalMinutes 分钟")
                    }
                }

                fun recordPlaylistPlayIfApplicable() {
                    if ((type == "playlist" || type == "square") && playlistId.isNotBlank()) {
                        cn.spw.kugou.lite.sidecar.RecentPlaylistStore.record(
                            playlistId = playlistId,
                            title = title,
                            coverUrl = passedCoverUrl.ifBlank { list.firstOrNull()?.coverUrl(240).orEmpty() },
                            declaredCount = maxOf(declaredCount, list.size),
                            numericListId = numericListId,
                        )
                    }
                }

                fun launchPlay(shuffled: Boolean) {
                    val playable = list.filter { noCopyright[it.hash] != true }
                    val extend: (() -> Unit)? = if (supportsAutoExtend(type) && !shuffled) {
                        { requestNextPage() }
                    } else {
                        null
                    }
                    when {
                        playable.isEmpty() -> {
                            cn.spw.kugou.lite.host.PlaybackNoticeBar.show("该列表所有歌曲都暂无版权")
                        }
                        else -> {
                            recordPlaylistPlayIfApplicable()
                            if (playable.size < list.size) {
                                cn.spw.kugou.lite.host.PlaybackNoticeBar.show("已跳过 ${list.size - playable.size} 首无版权歌曲")
                            }
                            val queue = if (shuffled) playable.shuffled() else playable
                            val detailJump: (() -> Unit)? = when (type) {
                                "playlist", "square" -> if (playlistId.isNotBlank()) {
                                    { PageNav.openPlaylist(playlistId, title, declaredCount, numericListId, passedCoverUrl) }
                                } else null
                                "rank" -> if (rankId.isNotBlank()) {
                                    { PageNav.openRank(rankId, title) }
                                } else null
                                "daily" -> ({ PageNav.openDaily() })
                                "discover" -> if (sectionId.isNotBlank()) {
                                    { PageNav.openDiscoverDetail(sectionId, title, list) }
                                } else null
                                "album" -> if (albumId.isNotBlank()) {
                                    { PageNav.openAlbum(albumId, title) }
                                } else null
                                else -> null
                            }
                            playSongsFromQueue(queue, 0, extend, sourceLabel = title, sourceAction = detailJump)
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 6.dp)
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

                    val coverSize = if (compactHero) 128.dp else 172.dp
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = if (compactHero) 16.dp else 24.dp, vertical = 22.dp),
                        horizontalArrangement = Arrangement.spacedBy(if (compactHero) 16.dp else 24.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        // 大尺寸圆角封面
                        Box(
                            modifier = Modifier
                                .size(coverSize)
                                .clip(RoundedCornerShape(14.dp))
                                .background(c.coverPlaceholder)
                                .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(14.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (heroImages != null) {
                                Image(
                                    bitmap = heroImages.sharp,
                                    contentDescription = title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                KugouIcon(GameIcons.Music, size = 40.dp, tint = c.faint)
                            }
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            // 类型胶囊徽标
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (heroImages != null) Color.White.copy(alpha = 0.16f) else c.subtle)
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            ) {
                                BasicText(
                                    text = defaultTitle(type),
                                    style = TextStyle(
                                        color = if (heroImages != null) Color.White.copy(alpha = 0.90f) else c.muted,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = 0.4.sp,
                                    ),
                                )
                            }

                            BasicText(
                                text = title,
                                style = TextStyle(
                                    color = if (heroImages != null) Color.White else c.text,
                                    fontSize = if (compactHero) 21.sp else 26.sp,
                                    fontWeight = FontWeight.Bold,
                                    lineHeight = if (compactHero) 26.sp else 32.sp,
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )

                            if (metaLine.isNotBlank()) {
                                BasicText(
                                    text = metaLine,
                                    style = TextStyle(
                                        color = if (heroImages != null) Color.White.copy(alpha = 0.74f) else c.muted,
                                        fontSize = 13.sp,
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            Spacer(Modifier.height(4.dp))

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (list.isNotEmpty()) {
                                    AppleHeroActionButton(
                                        text = "播放全部",
                                        icon = GameIcons.Play,
                                        primary = true,
                                        onDark = heroImages != null,
                                        onClick = { launchPlay(shuffled = false) },
                                    )
                                    AppleHeroActionButton(
                                        text = "随机播放",
                                        icon = GameIcons.Sort,
                                        primary = false,
                                        onDark = heroImages != null,
                                        onClick = { launchPlay(shuffled = true) },
                                    )
                                }
                                if ((type == "playlist" || type == "square") && playlistId.isNotBlank() && !isOwnPlaylist) {
                                    AppleHeroActionButton(
                                        text = when {
                                            collectBusy -> if (isCollectedPlaylist) "取消中…" else "收藏中…"
                                            isCollectedPlaylist -> "已收藏"
                                            else -> "收藏"
                                        },
                                        icon = GameIcons.Like,
                                        primary = isCollectedPlaylist,
                                        onDark = heroImages != null,
                                        onClick = {
                                            if (!collectBusy) {
                                                if (!cn.spw.kugou.lite.sidecar.AuthStore.isLoggedIn) {
                                                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                                                        text = "请先登录后再收藏歌单",
                                                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                                                    )
                                                } else {
                                                    collectBusy = true
                                                    val wantUncollect = isCollectedPlaylist
                                                    val targetListId = collectedListId
                                                    collectScope.launch {
                                                        try {
                                                            val outcome = withTimeoutOrNull(12_000L) {
                                                                withContext(Dispatchers.IO) {
                                                                    runCatching {
                                                                        if (wantUncollect) {
                                                                            val delId = targetListId.ifBlank {
                                                                                KugouApi.userPlaylists(fresh = true).firstOrNull { p ->
                                                                                    !p.isOwn && (p.id == playlistId || p.listCreateGid == playlistId || p.fetchGid == playlistId)
                                                                                }?.listId.orEmpty()
                                                                            }
                                                                            if (delId.isNotBlank() && cn.spw.kugou.lite.sidecar.PlaylistManage.delete(delId, type = 1)) "OK" else null
                                                                        } else {
                                                                            cn.spw.kugou.lite.sidecar.PlaylistManage.collect(name = title, gid = playlistId)
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                            if (outcome == null) {
                                                                cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                                                                    text = if (wantUncollect) "取消收藏超时，请稍后重试" else "收藏歌单超时，请稍后重试",
                                                                    tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                                                                )
                                                            } else if (wantUncollect) {
                                                                if (outcome.getOrNull() == "OK") {
                                                                    isCollectedPlaylist = false
                                                                    collectedListId = ""
                                                                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                                                                        text = "已取消收藏歌单「$title」",
                                                                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                                                                    )
                                                                } else {
                                                                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                                                                        text = "取消收藏失败，请稍后重试",
                                                                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                                                                    )
                                                                }
                                                            } else {
                                                                val newListId = outcome.getOrNull()
                                                                if (newListId != null) {
                                                                    isCollectedPlaylist = true
                                                                    collectedListId = newListId
                                                                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                                                                        text = "已收藏歌单「$title」",
                                                                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                                                                    )
                                                                } else {
                                                                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                                                                        text = "收藏歌单失败，请稍后重试",
                                                                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                                                                    )
                                                                }
                                                            }
                                                        } finally {
                                                            collectBusy = false
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                    )
                                }
                                if (type == "playlist" && playlistId.isNotBlank()) {
                                    AppleHeroActionButton(
                                        text = "评论",
                                        icon = GameIcons.Comment,
                                        primary = false,
                                        onDark = heroImages != null,
                                        onClick = { showPlaylistComments = true },
                                    )
                                }
                                if (type == "album" && albumId.isNotBlank()) {
                                    AppleHeroActionButton(
                                        text = "评论",
                                        icon = GameIcons.Comment,
                                        primary = false,
                                        onDark = heroImages != null,
                                        onClick = { showAlbumComments = true },
                                    )
                                }
                            }
                        }
                    }
                }

                // 播放异常提示已统一迁移至底部播放栏上方毛玻璃悬浮胶囊（PlaybackNoticeBar）

                // ---------------------------------------------- 列表工具栏（标题 + 实时搜索框）
                val trimmedQuery = searchQuery.trim()
                if ((isNewAlbums && albumList.isNotEmpty()) || (!isNewAlbums && list.isNotEmpty())) {
                    val matchCount = remember(isNewAlbums, list, albumList, trimmedQuery) {
                        if (trimmedQuery.isEmpty()) {
                            if (isNewAlbums) albumList.size else list.size
                        } else {
                            val q = trimmedQuery.lowercase(Locale.ROOT)
                            if (isNewAlbums) {
                                albumList.count {
                                    it.name.lowercase(Locale.ROOT).contains(q) ||
                                        it.artist.lowercase(Locale.ROOT).contains(q)
                                }
                            } else {
                                list.count {
                                    it.title.lowercase(Locale.ROOT).contains(q) ||
                                        it.singer.lowercase(Locale.ROOT).contains(q) ||
                                        (it.albumName?.lowercase(Locale.ROOT)?.contains(q) == true)
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 16.dp, top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = when {
                                isNewAlbums && trimmedQuery.isEmpty() -> "新碟列表 · ${albumList.size} 张"
                                isNewAlbums -> "匹配 $matchCount / ${albumList.size} 张"
                                trimmedQuery.isEmpty() -> "曲目列表 · ${list.size} 首"
                                else -> "匹配 $matchCount / ${list.size} 首"
                            },
                            style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                        )
                        AppleInlineSearchBox(
                            query = searchQuery,
                            onQueryChange = { searchQuery = it },
                            placeholder = if (isNewAlbums) "搜索专辑名 / 歌手" else "搜索歌单内曲目",
                            modifier = Modifier.widthIn(min = 160.dp, max = 240.dp),
                        )
                    }
                }

                // ---------------------------------------------- 内容
                when {
                    isNewAlbums -> AlbumGridBlock(
                        state = albums.value,
                        cols = albumCols,
                        searchQuery = trimmedQuery,
                    )
                    else -> {
                        SongTableBlock(
                            state = songs.value,
                            allSongs = allSongs,
                            showAlbum = showAlbum,
                            searchQuery = trimmedQuery,
                            sourceLabel = title,
                            sourceAction = when (type) {
                                "playlist", "square" -> if (playlistId.isNotBlank()) {
                                    { PageNav.openPlaylist(playlistId, title, declaredCount, numericListId, passedCoverUrl) }
                                } else null
                                "rank" -> if (rankId.isNotBlank()) {
                                    { PageNav.openRank(rankId, title) }
                                } else null
                                "daily" -> ({ PageNav.openDaily() })
                                "discover" -> if (sectionId.isNotBlank()) {
                                    { PageNav.openDiscoverDetail(sectionId, title, allSongs) }
                                } else null
                                "album" -> if (albumId.isNotBlank()) {
                                    { PageNav.openAlbum(albumId, title) }
                                } else null
                                else -> null
                            },
                            // 播放时把「自动续拉」能力交给监听器（用户反馈 #2）：
                            // 队列快播完时它会回调这里拉下一页并追加，无需用户手动点。
                            needMore = if (supportsAutoExtend(type)) {
                                { requestNextPage() }
                            } else {
                                null
                            },
                            noCopyrightHashes = noCopyright,
                            noCopyrightHashesCallback = { h ->
                                noCopyright = noCopyright + (h to true)
                            },
                            // T6b：行内「榜」点击接到弹层状态（开关规则见 DetailRankingSheetState）
                            onRanking = { showRankingFor.open(it) },
                            // T-E：右键「查看评论」→ 评论弹层
                            onComments = { showCommentsFor.open(it) },
                            onBeforePlay = { recordPlaylistPlayIfApplicable() },
                        )
                        // 手动「加载更多」（与自动续拉共用同一个 requestNextPage）
                        if (hasMore && (type == "playlist" || type == "square" || type == "album" || type == "rank")) {
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .height(36.dp)
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(Color.White.copy(alpha = 0.08f))
                                        .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(18.dp))
                                        .clickable(enabled = !loadingMore) { requestNextPage() }
                                        .padding(horizontal = 24.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    BasicText(
                                        text = when {
                                            loadingMore -> "正在加载更多…"
                                            moreLoadFailed -> "第 ${page + 1} 页加载失败，点击重试"
                                            else -> "加载更多曲目"
                                        },
                                        style = TextStyle(
                                            color = if (loadingMore) c.faint else c.text,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                    )
                                }
                            }
                        }
                        // ---------------------------------------------- G17：刷歌推荐持续加载
                        if (type == "discover" && sectionId == "discover" && allSongs.isNotEmpty() && trimmedQuery.isEmpty()) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .onGloballyPositioned { coord ->
                                        autoloadFooterY = coord.positionInRoot().y
                                    },
                            )
                            DiscoverAutoloadFooter { autoloadRetryTick++ }
                            DiscoverAutoloadTrigger(
                                enabled = true,
                                footerY = autoloadFooterY,
                                rootHeightPx = windowHeightPx,
                                retryTick = autoloadRetryTick,
                            )
                        }
                    }
                }
                // ---------------------------------------------- T6b：成绩单弹层
                showRankingFor.current?.let { rankingId ->
                    SongRankingSheet(
                        visible = true,
                        albumAudioId = rankingId,
                        onDismiss = { showRankingFor.close() },
                    )
                }

                // T-E 评论弹层：与成绩单弹层同一挂载点（页面内容末尾）。
                showCommentsFor.current?.let { song ->
                    CommentsSheet(song = song, onClose = { showCommentsFor.close() })
                }
                if (showPlaylistComments) {
                    CommentsSheetForPlaylist(
                        playlistId = playlistId,
                        title = title,
                        onClose = { showPlaylistComments = false },
                    )
                }
                if (showAlbumComments) {
                    CommentsSheetForAlbum(
                        albumId = albumId,
                        title = title,
                        onClose = { showAlbumComments = false },
                    )
                }
            }
        }
        }
    }
}

/**
 * 当前正在播放的曲目 id（供追加队列时定位下标）。
 *
 * 读不到时返回空串 —— [cn.spw.kugou.lite.host.PlaybackBridge.appendToQueue]
 * 会把空 id 当成「找不到」从而退化为从第 1 首重建，不会崩。
 */
private fun currentPlayingTrackId(): String = runCatching {
    cn.spw.kugou.lite.host.TrackWatcher.currentTrackId()
}.getOrDefault("")

/** 标题兜底（PageNav 没给 title 时按类型给默认名）。 */
private fun defaultTitle(type: String): String = when (type) {
    "rank" -> "榜单"
    "square" -> "歌单"
    "daily" -> "每日推荐"
    "album" -> "专辑"
    "discover" -> "发现"
    else -> "歌单"
}

/**
 * 头部元信息文案。
 *
 * @param declared 列表页声明的曲目数（0 = 未知）
 * @param dropped 已被丢弃的条目数（版权屏蔽占位 `{"fileid":x,"shield":1}`，
 *        只有 fileid 没有任何歌曲信息，无法显示成有效行）
 */
private fun heroMeta(
    type: String,
    songCount: Int,
    albumCount: Int,
    declared: Int = 0,
    dropped: Int = 0,
    rankCap: Int = 0,
    rankLoading: Boolean = false,
): String {
    val base = when (type) {
        "album" -> if (songCount > 0) "专辑 · $songCount 首" else "专辑"
        // 榜单要显示「已加载 N/M 首」：TOP500 首屏只有 50 首，
        // 只写「榜单 · 50 首」会让人以为榜单被截断了。上限已知时给进度，
        // 还在后台续拉时补一句「加载中」，用户才知道列表还会继续变长。
        "rank" -> if (songCount > 0) {
            val progress = rankProgressText(songCount, rankCap)
            if (rankLoading) "榜单 · $progress（加载中…）" else "榜单 · $progress"
        } else {
            "榜单"
        }
        "daily" -> if (songCount > 0) "每日推荐 · $songCount 首" else "每日推荐"
        "discover" -> if (albumCount > 0) "新碟 · $albumCount 张" else if (songCount > 0) "$songCount 首" else "发现"
        else -> if (songCount > 0) "歌单 · $songCount 首" else "歌单"
    }
    // 有版权受限曲目就如实说明，避免用户以为「歌单少了歌」
    return if (dropped > 0) {
        "$base（另有 $dropped 首因版权限制不可播放）"
    } else if (declared > songCount && songCount > 0) {
        "$base（声明 $declared 首，${declared - songCount} 首暂不可用）"
    } else {
        base
    }
}

/** 操作组小胶囊（中性底色，不用 accent）。 */
@Composable
private fun ActionChip(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text3(text = label, color = KugouTheme.colors.text, maxLines = 1)
    }
}

/** 歌曲表格块：状态 + 行。
 *
 * @param allSongs 累计已加载（含分页追加），用于建播放队列
 * @param needMore 播放时的续拉回调，透传给 [playSongsFromQueue]
 */
@Composable
private fun SongTableBlock(
    state: Async<List<Song>>,
    allSongs: List<Song>,
    showAlbum: Boolean,
    searchQuery: String = "",
    sourceLabel: String? = null,
    sourceAction: (() -> Unit)? = null,
    needMore: (() -> Unit)? = null,
    // 播放异常提示统一走 PlaybackNoticeBar（底部播放栏上方）
    noCopyrightHashes: Map<String, Boolean> = emptyMap(),
    /** 取流失败确认无版权时回调（把 hash 记进 map）。 */
    noCopyrightHashesCallback: (String) -> Unit = {},
    /**
     * T6b：某行「榜」被点击，参数是该行的 album_audio_id。
     * DetailPage 接到 [DetailRankingSheetState] 开弹层；入口是否挂由
     * [rankingEntryFor] 判定（album_audio_id 非空才有），这里只管上抛。
     */
    onRanking: (String) -> Unit = {},
    /** T-E：右键「查看评论」，参数是该行的歌；DetailPage 接到 [DetailCommentsSheetState] 开弹层。 */
    onComments: (Song) -> Unit = {},
    onBeforePlay: (() -> Unit)? = null,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> DetailStatus("正在加载…")
        is Async.Failure -> DetailStatus("加载失败：${s.message}")
        is Async.Success -> {
            val display = allSongs.ifEmpty { s.value }
            val filteredIndexed = remember(display, searchQuery) {
                if (searchQuery.isEmpty()) {
                    display.mapIndexed { idx, song -> idx to song }
                } else {
                    val q = searchQuery.lowercase(Locale.ROOT)
                    display.mapIndexedNotNull { idx, song ->
                        val hit = song.title.lowercase(Locale.ROOT).contains(q) ||
                            song.singer.lowercase(Locale.ROOT).contains(q) ||
                            (song.albumName?.lowercase(Locale.ROOT)?.contains(q) == true)
                        if (hit) idx to song else null
                    }
                }
            }
            when {
                display.isEmpty() -> DetailStatus(
                    if (KugouApi.lastNeedsLogin) "需要登录酷狗账号" else "该列表暂无歌曲",
                )
                filteredIndexed.isEmpty() -> DetailStatus("未找到与「$searchQuery」匹配的歌曲")
                else -> Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    filteredIndexed.forEach { (origIndex, song) ->
                        val noCopyright = noCopyrightHashes[song.hash] == true
                        DataTableRow(
                            index = String.format(Locale.ROOT, "%02d", origIndex + 1),
                            coverUrl = song.coverUrl(120),
                            title = song.title,
                            subtitle = song.singer,
                            album = song.albumName,
                            duration = song.durationText,
                            showAlbum = showAlbum,
                            onRowClick = {
                                if (noCopyright) {
                                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show("「${song.title}」暂无版权，无法播放")
                                } else {
                                    onBeforePlay?.invoke()
                                    playSongsFromQueue(
                                        queue = display,
                                        index = origIndex,
                                        needMore = needMore,
                                        onUnplayable = { bad, reason ->
                                            if (classifyPlayFailure(reason) == PlayFailureKind.NoCopyright) {
                                                noCopyrightHashesCallback(bad.hash)
                                            }
                                        },
                                        sourceLabel = sourceLabel,
                                        sourceAction = sourceAction,
                                    )
                                }
                            },
                            badge = if (noCopyright) "无版权" else null,
                            cells = DataTableCells(
                                onArtist = if (song.artists.firstOrNull()?.id?.isNotBlank() == true) {
                                    { PageNav.openArtist(song.artists.first().id, song.artists.first().name) }
                                } else null,
                                onAlbum = if (!song.albumId.isBlank()) {
                                    { PageNav.openAlbum(song.albumId, song.albumName ?: "专辑") }
                                } else null,
                                artists = song.artists,
                                onArtistRef = { ref -> PageNav.openArtist(ref.id, ref.name) },
                            ),
                            favorite = song,
                            onRanking = rankingEntryFor(song)?.let { id -> { onRanking(id) } },
                            onComments = { onComments(song) },
                            onMv = { requestMv(song) },
                        )
                    }
                }
            }
        }
    }
}

/** 专辑网格块（发现页「新碟上架」详情）。 */
@Composable
private fun AlbumGridBlock(
    state: Async<List<AlbumBrief>>,
    cols: Int = DETAIL_GRID_COLUMNS,
    searchQuery: String = "",
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> DetailStatus("正在加载…")
        is Async.Failure -> DetailStatus("加载失败：${s.message}")
        is Async.Success -> {
            val list = s.value
            val filtered = remember(list, searchQuery) {
                if (searchQuery.isEmpty()) list
                else {
                    val q = searchQuery.lowercase(Locale.ROOT)
                    list.filter {
                        it.name.lowercase(Locale.ROOT).contains(q) ||
                            it.artist.lowercase(Locale.ROOT).contains(q)
                    }
                }
            }
            when {
                list.isEmpty() -> DetailStatus("暂无专辑")
                filtered.isEmpty() -> DetailStatus("未找到与「$searchQuery」匹配的专辑")
                else -> SaltCardBlock {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        gridRows(filtered, cols).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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

/** 详情页专辑网格列数（内容区宽度稳定，固定三列）。 */
/**
 * 接口失败时的用户可见文案。
 *
 * **为什么不能沿用「该列表暂无歌曲」**：`KugouApi.get()` 网络失败返回 null，
 * 早期被折成空页，于是网络一抖用户就看到「该列表暂无歌曲」——
 * 会以为歌单被删了，而且没有任何重试提示（BUG-03）。
 *
 * 现在数据层用 `SongPage.failed` 把它区分开，UI 显示「加载失败」。
 */
private const val LOAD_FAILED_MESSAGE = "接口无响应，请检查网络后重试"

private const val DETAIL_GRID_COLUMNS = 3

/** 统一的外层卡片（保持 16dp 水平留白）。 */
@Composable
private fun SaltCardBlock(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), content = content)
    }
}

/** 状态提示。 */
@Composable
private fun DetailStatus(text: String) {
    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 22.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text3(text, color = KugouTheme.colors.muted)
        }
    }
}

/**
 * 该行是否挂成绩单入口（SDD T6b）：album_audio_id 非空白返回它，否则 null 不挂。
 *
 * ## 为什么不所有行都挂
 *
 * 成绩单接口（SongRankingApi，/song/ranking）只认 album_audio_id。榜单接口的
 * 歌曲只有 album_audio_id 没有 hash，而部分搜索/歌单歌曲两者都可能缺 ——
 * 缺 id 的行挂上入口，点开只会得到一次注定失败的请求与「加载失败」弹层，
 * 宁可不给入口（与 favorite=null 隐藏收藏按钮是同一模式）。
 */
internal fun rankingEntryFor(song: Song): String? =
    song.albumAudioId.trim().takeIf { it.isNotEmpty() }

/**
 * 评论弹层状态：[current] = 要看评论的那首歌；null = 关闭。
 * 开关规则与 [DetailRankingSheetState] 同款——打开覆盖旧值、关闭归 null、null 入参忽略。
 */
class DetailCommentsSheetState {
    var current: Song? by mutableStateOf<Song?>(null)
        private set

    fun open(song: Song?) {
        if (song != null) current = song
    }

    fun close() {
        current = null
    }
}

/**
 * 成绩单弹层开关状态机（SDD T6b）。
 *
 * ## 为什么抽成类而不是组合体里裸 var String?
 *
 * 「null → albumAudioId → null」看似一行状态，但有三条规则要锁：打开新的一行
 * 要**覆盖**旧的（连点两行的「榜」显示最后点的歌）、关闭必须归 null（否则弹层
 * 常驻）、空白 id 不能打开（缺 album_audio_id 的行查不到成绩单）。把规则收进
 * 无 UI 依赖的类，DetailRankingEntryTest 才能在没有 Compose 运行时的单元测试
 * 里锁定行为；内部用 SnapshotState（mutableStateOf）桥接重组，读 [current] 的
 * 组合体会在 open/close 时自动重渲染。
 */
internal class DetailRankingSheetState {

    /** 当前弹层展示的歌曲 album_audio_id；null = 弹层关闭。 */
    var current: String? by mutableStateOf<String?>(null)
        private set

    /** 点某行的「榜」：id 非空白才打开，换行点击覆盖旧值。 */
    fun open(albumAudioId: String?) {
        val id = albumAudioId?.trim().orEmpty()
        if (id.isEmpty()) return
        current = id
    }

    /** 弹层关闭（点「关闭」/点弹层外），回到关闭态。 */
    fun close() {
        current = null
    }
}
