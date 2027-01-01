package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.PlaybackBridge
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.ArtistRef
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.ExploreApi
import cn.spw.kugou.lite.sidecar.Id3CoverWriter
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.MutableAsyncState
import cn.spw.kugou.lite.sidecar.Playlist
import cn.spw.kugou.lite.sidecar.PlaylistManage
import cn.spw.kugou.lite.sidecar.Rank
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.rememberAsyncState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 我的歌单。
 *
 * ## 三段式分组
 *
 * 酷狗把「我喜欢」「默认收藏」都实现为**自建歌单**（`type=0`），
 * 和真正的用户自建歌单混在一起。如果平铺展示，用户很难一眼找到
 * 「我喜欢」—— 而这个恰恰是最常用的入口。
 *
 * 所以按重要度分段：
 * 1. **我的收藏夹** —— 系统歌单（我喜欢 / 默认收藏），置顶带 ♥
 * 2. **我的歌单** —— `type=0` 的用户自建
 * 3. **收藏的歌单** —— `type=1`，别人创建、我收藏的
 *
 * 需要登录（`/user/playlist` 走账号态）。未登录或 token 过期时显示
 * 引导文案而不是空列表 —— 否则用户会以为「没有歌单」而不是「需要重新登录」。
 */
/**
 * 我的音乐（原「我的歌单」）。
 *
 * ## 2026-11 改版
 *
 * 三段式分组升级为：**顶部统计卡**（我喜欢/自建/收藏 计数）+ **过滤 Tab**
 * （全部/我喜欢/自建/收藏）+ **封面网格**（每项真实封面 + 名称 + 曲目数）。
 * 工具栏右侧「＋」新建歌单（[PlaylistManage.create]），自建歌单行尾「…」
 * 弹菜单（删除；重命名因上游 30203 暂不提供，见裁决 R1）。
 *
 * ## 为什么仍按 listid 识别系统歌单
 *
 * 酷狗把「我喜欢」「默认收藏」都实现为自建歌单（`type=0`），只有 listid
 * 固定（我喜欢=2 / 默认收藏=1）。按名字识别会被用户改名破坏。
 *
 * ## 为什么删除后不回读
 *
 * `/playlist/del` 成功后读缓存有 3–8 秒延迟（实测），立即回读会看到旧数据。
 * UI 先本地剔除再后台 [PlaylistManage.verifyGone] 轮询确认，失败才回滚提示。
 *
 * ## 2026-12-12 修订：失败 ≠ 空、删除后真的消失
 *
 * - 「我的歌单」第 1 页失败时改成 [KugouApi.userPlaylistsResult] 的 `failed` 分支：
 *   给出「加载失败，点击重试」/ 登录引导。此前失败也是空列表，界面显示「暂无歌单」，
 *   用户会以为账号里的歌单没了。
 * - 删除成功后立刻从界面上剔除这一项（见 `locallyRemoved`）。旧实现在删除成功后
 *   马上 `reload`：服务端读缓存延迟 3–8 秒、边车又把 2 分钟前的列表缓存着，
 *   于是刚删的歌单原样回到网格里。现在回读确认之后再重拉一次对齐服务端。
 */
@Composable
fun PlaylistPage() {
    val c = KugouTheme.colors
    val state = rememberAsyncState<KugouApi.UserPlaylistsResult>()
    var reload by remember { mutableStateOf(0) }
    // 主分类（右侧上栏）：0收藏单曲（我喜欢） 1收藏歌单/自建歌单 2收藏专辑 3收藏歌手 4云盘
    var mainSection by remember { mutableStateOf(0) }
    // 歌单子筛选（右侧下栏，主分类=1 时生效）：0全部 1自建 2收藏
    var playlistSubFilter by remember { mutableStateOf(0) }
    var favReverse by remember { mutableStateOf(false) }
    var albumReverse by remember { mutableStateOf(false) }
    var artistReverse by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    val favSongsState = rememberAsyncState<List<Song>?>()
    var favReload by remember { mutableStateOf(0) }
    val favCommentsFor = remember { DetailCommentsSheetState() }
    val favRankingFor = remember { DetailRankingSheetState() }

    val followedArtistsState = rememberAsyncState<ExploreApi.FollowedArtistsResult>()
    var artistReload by remember { mutableStateOf(0) }

    if (importing) {
        ImportPlaylistSheet(
            onClose = { importing = false },
            onRefreshPlaylists = { reload++ },
        )
    }
    /** 等待二次确认删除/取消收藏的歌单或专辑 listid（null = 无待确认）。 */
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    val locallyRemoved = PlaylistLocalRemovalStore.locallyRemoved
    var lastGood by remember { mutableStateOf<KugouApi.UserPlaylistsResult?>(null) }

    LaunchedEffect(state.value) {
        val fresh = (state.value as? Async.Success)?.value ?: return@LaunchedEffect
        lastGood = fresh
        PlaylistLocalRemovalStore.onFreshResult()
    }
    LaunchedEffect(reload) { state.load { KugouApi.userPlaylistsResult() } }
    LaunchedEffect(artistReload) {
        if (AuthStore.isLoggedIn) {
            followedArtistsState.load { ExploreApi.userFollowedArtists() }
        }
    }

    val railEndPad by animateDpAsState(
        targetValue = if (mainSection != 4) 56.dp else 0.dp,
        animationSpec = tween(180),
        label = "playlistRailEndPad",
    )
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gridCols = coverGridColumns((maxWidth - railEndPad - 56.dp).value.coerceAtLeast(320f))
        val twoColShortcuts = (maxWidth - railEndPad) >= 580.dp

        Column(
            modifier = Modifier.fillMaxWidth().padding(end = railEndPad, bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val s = state.value
            val result = (s as? Async.Success)?.value ?: lastGood
            when (result) {
                null -> when (s) {
                    is Async.Failure -> StatusBlock("加载失败：${s.message}，点击重试", onRetry = { reload++ })
                    else -> StatusBlock("正在加载我的音乐…")
                }
                else -> {
                    val list = result.playlists.filterNot { it.listId in locallyRemoved }
                    when {
                        result.failed && list.isEmpty() -> StatusBlock(
                            if (KugouApi.lastNeedsLogin) "登录已失效，请重新登录酷狗账号后重试"
                            else KugouApi.lastError?.takeIf { it.isNotBlank() }?.let { "加载失败：$it，点击重试" } ?: "加载失败，点击重试",
                            onRetry = { reload++ },
                        )
                        else -> {
                            // 拆分：我喜欢（收藏单曲）、常规歌单（排除我喜欢与收藏专辑）、收藏专辑（source=2）
                            val favPlaylist = list.firstOrNull { it.isFavorites }
                            val collectedAlbumsBase = list.filter { !it.isOwn && it.source == 2 }
                            val regularPlaylists = list.filter { !it.isFavorites && it.source != 2 }
                            val ownPlaylists = regularPlaylists.filter { it.isOwn }
                            val collectedPlaylists = regularPlaylists.filter { !it.isOwn }

                            val followedArtistsResult = (followedArtistsState.value as? Async.Success)?.value
                            val followedArtistsBase = followedArtistsResult?.artists.orEmpty()

                            // 进入「收藏单曲（我喜欢）」时按需拉全我喜欢曲目
                            LaunchedEffect(mainSection, favPlaylist?.id, favReload) {
                                val fav = favPlaylist ?: return@LaunchedEffect
                                if (mainSection != 0) return@LaunchedEffect
                                if (favSongsState.value is Async.Success && favReload == 0) return@LaunchedEffect
                                favSongsState.load {
                                    val first = KugouApi.playlistSongPage(fav.id, page = 1, pageSize = PLAYLIST_ALL_AT_ONCE_PAGE_SIZE)
                                    if (first.failed) error(LOAD_FAILED_MESSAGE)
                                    val merged = ArrayList<Song>(first.songs)
                                    val seen = merged.map { song -> song.hash.ifBlank { song.albumAudioId } }.toHashSet()
                                    var pageNo = 1
                                    var lastRaw = first.rawCount
                                    val serverTotal = first.total
                                    while (pageNo < ALL_AT_ONCE_MAX_PAGES && lastRaw > 0 && hasMorePages(merged.size, serverTotal)) {
                                        pageNo += 1
                                        val next = KugouApi.playlistSongPage(fav.id, page = pageNo, pageSize = PLAYLIST_ALL_AT_ONCE_PAGE_SIZE)
                                        if (next.failed || next.songs.isEmpty()) break
                                        lastRaw = next.rawCount
                                        var added = 0
                                        for (song in next.songs) {
                                            val key = song.hash.ifBlank { song.albumAudioId }
                                            if (key.isNotBlank() && seen.add(key)) {
                                                merged.add(song)
                                                added++
                                            }
                                        }
                                        if (added == 0) break
                                    }
                                    merged
                                }
                            }

                            val rawFavSongs = (favSongsState.value as? Async.Success)?.value.orEmpty()
                            val orderedFavSongs = remember(rawFavSongs, favReverse) {
                                if (favReverse) rawFavSongs.asReversed() else rawFavSongs
                            }
                            val orderedAlbums = remember(collectedAlbumsBase, albumReverse) {
                                if (albumReverse) collectedAlbumsBase.asReversed() else collectedAlbumsBase
                            }
                            val orderedArtists = remember(followedArtistsBase, artistReverse) {
                                if (artistReverse) followedArtistsBase.asReversed() else followedArtistsBase
                            }

                            val trimmedQuery = searchQuery.trim()
                            val shownPlaylistsBase: List<Playlist> = when (playlistSubFilter) {
                                1 -> ownPlaylists
                                2 -> collectedPlaylists
                                else -> regularPlaylists
                            }
                            val shownPlaylists: List<Playlist> = remember(shownPlaylistsBase, trimmedQuery) {
                                if (trimmedQuery.isEmpty()) shownPlaylistsBase
                                else {
                                    val q = trimmedQuery.lowercase(Locale.ROOT)
                                    shownPlaylistsBase.filter { it.name.lowercase(Locale.ROOT).contains(q) }
                                }
                            }
                            val shownAlbums: List<Playlist> = remember(orderedAlbums, trimmedQuery) {
                                if (trimmedQuery.isEmpty()) orderedAlbums
                                else {
                                    val q = trimmedQuery.lowercase(Locale.ROOT)
                                    orderedAlbums.filter { it.name.lowercase(Locale.ROOT).contains(q) }
                                }
                            }
                            val shownArtists: List<ExploreApi.FollowedArtist> = remember(orderedArtists, trimmedQuery) {
                                if (trimmedQuery.isEmpty()) orderedArtists
                                else {
                                    val q = trimmedQuery.lowercase(Locale.ROOT)
                                    orderedArtists.filter { it.name.lowercase(Locale.ROOT).contains(q) }
                                }
                            }
                            val shownFavIndexed: List<Pair<Int, Song>> = remember(orderedFavSongs, trimmedQuery) {
                                if (trimmedQuery.isEmpty()) {
                                    orderedFavSongs.mapIndexed { idx, song -> idx to song }
                                } else {
                                    val q = trimmedQuery.lowercase(Locale.ROOT)
                                    orderedFavSongs.mapIndexedNotNull { idx, song ->
                                        val hit = song.title.lowercase(Locale.ROOT).contains(q) ||
                                            song.singer.lowercase(Locale.ROOT).contains(q) ||
                                            song.albumName.orEmpty().lowercase(Locale.ROOT).contains(q)
                                        if (hit) idx to song else null
                                    }
                                }
                            }

                            // 方案 C：右侧仅保留单条短自适应胶囊（子筛选与快捷操作），内容区右侧留安全槽位零遮挡
                            LaunchedEffect(
                                mainSection,
                                playlistSubFilter,
                                favReverse,
                                albumReverse,
                                artistReverse,
                                regularPlaylists.size,
                                ownPlaylists.size,
                                collectedPlaylists.size,
                                orderedFavSongs.size,
                            ) {
                                val adaptiveRail = when (mainSection) {
                                    0 -> listOf(
                                        HubRailItem(
                                            label = "默认",
                                            selected = !favReverse,
                                            onClick = { favReverse = false },
                                        ),
                                        HubRailItem(
                                            label = "倒序",
                                            selected = favReverse,
                                            onClick = { favReverse = true },
                                        ),
                                        HubRailItem(
                                            label = "播放",
                                            icon = GameIcons.Play,
                                            isAction = true,
                                            onClick = {
                                                if (orderedFavSongs.isNotEmpty()) {
                                                    playSongsFromQueue(orderedFavSongs, 0, sourceLabel = "我喜欢")
                                                }
                                            },
                                        ),
                                        HubRailItem(
                                            label = "随机",
                                            icon = GameIcons.Sort,
                                            isAction = true,
                                            onClick = {
                                                if (orderedFavSongs.isNotEmpty()) {
                                                    playSongsFromQueue(orderedFavSongs.shuffled(), 0, sourceLabel = "我喜欢")
                                                }
                                            },
                                        ),
                                    )
                                    1 -> listOf(
                                        HubRailItem(
                                            label = "全部",
                                            count = regularPlaylists.size,
                                            selected = playlistSubFilter == 0,
                                            onClick = { playlistSubFilter = 0 },
                                        ),
                                        HubRailItem(
                                            label = "自建",
                                            count = ownPlaylists.size,
                                            selected = playlistSubFilter == 1,
                                            onClick = { playlistSubFilter = 1 },
                                        ),
                                        HubRailItem(
                                            label = "收藏",
                                            count = collectedPlaylists.size,
                                            selected = playlistSubFilter == 2,
                                            onClick = { playlistSubFilter = 2 },
                                        ),
                                        HubRailItem(
                                            label = "新建",
                                            icon = HubAddIcon,
                                            isAction = true,
                                            onClick = {
                                                creating = !creating
                                                newName = ""
                                                notice = null
                                            },
                                        ),
                                    )
                                    2 -> listOf(
                                        HubRailItem(
                                            label = "默认",
                                            selected = !albumReverse,
                                            onClick = { albumReverse = false },
                                        ),
                                        HubRailItem(
                                            label = "倒序",
                                            selected = albumReverse,
                                            onClick = { albumReverse = true },
                                        ),
                                    )
                                    3 -> listOf(
                                        HubRailItem(
                                            label = "默认",
                                            selected = !artistReverse,
                                            onClick = { artistReverse = false },
                                        ),
                                        HubRailItem(
                                            label = "倒序",
                                            selected = artistReverse,
                                            onClick = { artistReverse = true },
                                        ),
                                    )
                                    else -> emptyList()
                                }
                                HubRailState.update(
                                    ownerKey = "playlists",
                                    newItems = adaptiveRail,
                                    newSecondaryItems = emptyList(),
                                )
                            }

                            val favCount = orderedFavSongs.size.takeIf { it > 0 } ?: (favPlaylist?.songCount ?: 0)
                            val primaryTabs = listOf(
                                Triple(0, "单曲", favCount.takeIf { it > 0 }),
                                Triple(1, "歌单", regularPlaylists.size.takeIf { it > 0 }),
                                Triple(2, "专辑", collectedAlbumsBase.size.takeIf { it > 0 }),
                                Triple(3, "歌手", followedArtistsBase.size.takeIf { followedArtistsResult != null && it > 0 }),
                                Triple(4, "云盘", null),
                            )
                            val searchPlaceholder = when (mainSection) {
                                0 -> "搜索收藏单曲"
                                1 -> "搜索我的歌单"
                                2 -> "搜索收藏专辑"
                                3 -> "搜索收藏歌手"
                                else -> "搜索云盘歌曲"
                            }

                            // 顶部横向 5 大主分类栏 + 快捷按钮 + 页内搜索框
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, top = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(17.dp))
                                            .background(Color.White.copy(alpha = 0.06f))
                                            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(17.dp))
                                            .padding(3.dp),
                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        primaryTabs.forEach { (secId, label, cnt) ->
                                            val active = mainSection == secId
                                            Row(
                                                modifier = Modifier
                                                    .height(28.dp)
                                                    .clip(RoundedCornerShape(14.dp))
                                                    .background(if (active) c.accent.copy(alpha = 0.28f) else Color.Transparent)
                                                    .border(
                                                        1.dp,
                                                        if (active) c.accent.copy(alpha = 0.52f) else Color.Transparent,
                                                        RoundedCornerShape(14.dp),
                                                    )
                                                    .clickable {
                                                        mainSection = secId
                                                        if (secId != 1) creating = false
                                                    }
                                                    .padding(horizontal = 11.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                BasicText(
                                                    text = label,
                                                    style = TextStyle(
                                                        color = if (active) Color.White else c.text.copy(alpha = 0.82f),
                                                        fontSize = 12.5.sp,
                                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                                    ),
                                                )
                                                if (cnt != null) {
                                                    BasicText(
                                                        text = cnt.toString(),
                                                        style = TextStyle(
                                                            color = if (active) Color.White.copy(alpha = 0.88f) else c.faint,
                                                            fontSize = 11.sp,
                                                            fontWeight = FontWeight.Medium,
                                                        ),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    if (mainSection == 1) {
                                        Row(
                                            modifier = Modifier
                                                .height(30.dp)
                                                .clip(RoundedCornerShape(15.dp))
                                                .background(if (creating) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.07f))
                                                .border(
                                                    1.dp,
                                                    if (creating) c.accent.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.10f),
                                                    RoundedCornerShape(15.dp),
                                                )
                                                .clickable {
                                                    creating = !creating
                                                    newName = ""
                                                    notice = null
                                                }
                                                .padding(horizontal = 11.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            KugouIcon(HubAddIcon, size = 13.dp, tint = c.text)
                                            BasicText(
                                                text = "新建",
                                                style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                            )
                                        }
                                        Row(
                                            modifier = Modifier
                                                .height(30.dp)
                                                .clip(RoundedCornerShape(15.dp))
                                                .background(if (importing) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.07f))
                                                .border(
                                                    1.dp,
                                                    if (importing) c.accent.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.10f),
                                                    RoundedCornerShape(15.dp),
                                                )
                                                .clickable { importing = true }
                                                .padding(horizontal = 11.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            BasicText(
                                                text = "导入",
                                                style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                            )
                                        }
                                    }
                                    if (mainSection == 0 && orderedFavSongs.isNotEmpty()) {
                                        Row(
                                            modifier = Modifier
                                                .height(30.dp)
                                                .clip(RoundedCornerShape(15.dp))
                                                .background(c.accent.copy(alpha = 0.22f))
                                                .border(1.dp, c.accent.copy(alpha = 0.45f), RoundedCornerShape(15.dp))
                                                .clickable {
                                                    playSongsFromQueue(orderedFavSongs, 0, sourceLabel = "我喜欢")
                                                }
                                                .padding(horizontal = 11.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            KugouIcon(GameIcons.Play, size = 12.dp, tint = c.text)
                                            BasicText(
                                                text = "播放全部",
                                                style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                            )
                                        }
                                    }
                                }
                                AppleInlineSearchBox(
                                    query = searchQuery,
                                    onQueryChange = { searchQuery = it },
                                    placeholder = searchPlaceholder,
                                    modifier = Modifier.widthIn(min = 160.dp, max = 230.dp),
                                )
                            }

                            // 新建歌单输入卡片
                            if (creating && mainSection == 1) {
                                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(36.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(Color.White.copy(alpha = 0.06f))
                                                .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                                                .padding(horizontal = 12.dp),
                                            contentAlignment = Alignment.CenterStart,
                                        ) {
                                            InlineField(
                                                value = newName,
                                                placeholder = "输入新歌单名称",
                                                onValueChange = { newName = it },
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .height(34.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(Color.White.copy(alpha = 0.07f))
                                                .clickable {
                                                    creating = false
                                                    newName = ""
                                                }
                                                .padding(horizontal = 14.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            BasicText(
                                                text = "取消",
                                                style = TextStyle(color = c.muted, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                            )
                                        }
                                        val canSubmit = !busy && newName.isNotBlank()
                                        Box(
                                            modifier = Modifier
                                                .height(34.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(if (canSubmit) c.accent else Color.White.copy(alpha = 0.06f))
                                                .clickable(enabled = canSubmit) {
                                                    busy = true
                                                    val name = newName.trim()
                                                    ApiExec.runInteractive(scope = "user:playlist", onResult = {
                                                        busy = false
                                                        if (it.getOrNull() == null) {
                                                            notice = if (KugouApi.lastNeedsLogin) "请先登录酷狗账号" else "创建歌单失败，请稍后重试"
                                                        } else {
                                                            creating = false
                                                            newName = ""
                                                            reload++
                                                        }
                                                    }) { PlaylistManage.create(name) }
                                                }
                                                .padding(horizontal = 16.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            BasicText(
                                                text = if (busy) "创建中…" else "创建",
                                                style = TextStyle(
                                                    color = if (canSubmit) Color.White else c.faint,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }

                            notice?.let { msg ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.White.copy(alpha = 0.07f))
                                        .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                                        .clickable { notice = null }
                                        .padding(horizontal = 14.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    BasicText(
                                        text = msg,
                                        style = TextStyle(color = c.text, fontSize = 13.sp),
                                        modifier = Modifier.weight(1f),
                                    )
                                    BasicText(
                                        text = "×",
                                        style = TextStyle(color = c.muted, fontSize = 14.sp),
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                            }

                            if (result.failed) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.White.copy(alpha = 0.07f))
                                        .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                                        .clickable { reload++ }
                                        .padding(horizontal = 14.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    BasicText(
                                        text = "列表刷新失败（${KugouApi.lastError ?: "网络异常"}），显示的是上一次的结果，点击重试",
                                        style = TextStyle(color = c.muted, fontSize = 12.5.sp),
                                    )
                                }
                            }

                            // 主内容区：按右侧上栏主分类切换
                            when (mainSection) {
                                0 -> {
                                    // 收藏单曲（我喜欢）
                                    if (favPlaylist == null) {
                                        StatusBlock("未找到「我喜欢」列表，请确认已登录酷狗账号")
                                    } else {
                                        when (val fs = favSongsState.value) {
                                            is Async.Idle, is Async.Loading -> StatusBlock("正在加载我喜欢的单曲…")
                                            is Async.Failure -> StatusBlock(
                                                "加载失败：${fs.message}，点击重试",
                                                onRetry = { favReload++ },
                                            )
                                            is Async.Success -> {
                                                if (orderedFavSongs.isEmpty()) {
                                                    StatusBlock("还没有收藏的单曲")
                                                } else if (shownFavIndexed.isEmpty()) {
                                                    StatusBlock("未找到与「$trimmedQuery」匹配的收藏单曲")
                                                } else {
                                                    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                                        Column(
                                                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 6.dp),
                                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                                        ) {
                                                            shownFavIndexed.forEach { (origIdx, song) ->
                                                                DataTableRow(
                                                                    index = (origIdx + 1).toString().padStart(2, '0'),
                                                                    coverUrl = song.coverUrl(120),
                                                                    title = song.title,
                                                                    subtitle = song.singer,
                                                                    album = song.albumName,
                                                                    duration = song.durationText,
                                                                    onRowClick = {
                                                                        playSongsFromQueue(orderedFavSongs, origIdx, sourceLabel = "我喜欢")
                                                                    },
                                                                    cells = DataTableCells(
                                                                        onArtist = if (song.artists.firstOrNull()?.id?.isNotBlank() == true) {
                                                                            { PageNav.openArtist(song.artists.first().id, song.artists.first().name) }
                                                                        } else null,
                                                                        artists = song.artists,
                                                                        onArtistRef = { ref -> PageNav.openArtist(ref.id, ref.name) },
                                                                        onAlbum = if (song.albumId.isNotBlank()) {
                                                                            { PageNav.openAlbum(song.albumId, song.albumName.orEmpty()) }
                                                                        } else null,
                                                                    ),
                                                                    favorite = song,
                                                                    onRanking = rankingEntryFor(song)?.let { id -> { favRankingFor.open(id) } },
                                                                    onComments = { favCommentsFor.open(song) },
                                                                    onMv = { requestMv(song) },
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    favRankingFor.current?.let { rankingId ->
                                        SongRankingSheet(
                                            visible = true,
                                            albumAudioId = rankingId,
                                            onDismiss = { favRankingFor.close() },
                                        )
                                    }
                                    favCommentsFor.current?.let { commentSong ->
                                        CommentsSheet(
                                            song = commentSong,
                                            onClose = { favCommentsFor.close() },
                                        )
                                    }
                                }
                                4 -> {
                                    CloudDrivePanel(searchQuery = searchQuery)
                                }
                                2 -> {
                                    // 收藏专辑网格
                                    if (shownAlbums.isEmpty()) {
                                        StatusBlock(
                                            if (trimmedQuery.isNotEmpty()) "未找到与「$trimmedQuery」匹配的收藏专辑"
                                            else "还没有收藏的专辑",
                                        )
                                    } else {
                                        SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                            Column(
                                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                gridRows(shownAlbums, gridCols).forEach { row ->
                                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                        row.forEach { pl ->
                                                            Box(Modifier.weight(1f)) {
                                                                val targetAlbumId = pl.listCreateListId.takeIf { it.isNotBlank() && it != "0" }
                                                                CoverGridCard(
                                                                    coverUrl = pl.coverAt(300),
                                                                    title = pl.name,
                                                                    subtitle = if (pl.songCount > 0) "专辑 · ${pl.songCount} 首" else "收藏专辑",
                                                                    modifier = Modifier.fillMaxWidth(),
                                                                ) {
                                                                    if (targetAlbumId != null) {
                                                                        PageNav.openAlbum(targetAlbumId, pl.name)
                                                                    } else {
                                                                        PageNav.openPlaylist(pl.id, pl.name, pl.songCount, pl.listId, pl.coverAt(480).orEmpty())
                                                                    }
                                                                }
                                                                if (pendingDeleteId == pl.listId) {
                                                                    Row(
                                                                        modifier = Modifier
                                                                            .matchParentSize()
                                                                            .clip(RoundedCornerShape(10.dp))
                                                                            .background(Color.Black.copy(alpha = 0.68f))
                                                                            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(10.dp)),
                                                                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                                                        verticalAlignment = Alignment.CenterVertically,
                                                                    ) {
                                                                        Box(
                                                                            modifier = Modifier
                                                                                .clip(RoundedCornerShape(8.dp))
                                                                                .background(Color.White.copy(alpha = 0.14f))
                                                                                .clickable { pendingDeleteId = null }
                                                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                                                        ) {
                                                                            BasicText(
                                                                                text = "保留",
                                                                                style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                                            )
                                                                        }
                                                                        Box(
                                                                            modifier = Modifier
                                                                                .clip(RoundedCornerShape(8.dp))
                                                                                .background(c.danger.copy(alpha = 0.88f))
                                                                                .clickable(enabled = !busy) {
                                                                                    busy = true
                                                                                    val id = pl.listId
                                                                                    val nm = pl.name
                                                                                    ApiExec.runInteractive(scope = "user:playlist", onResult = { res ->
                                                                                        val ok = res.getOrDefault(false)
                                                                                        busy = false
                                                                                        pendingDeleteId = null
                                                                                        notice = when {
                                                                                            !ok && KugouApi.lastNeedsLogin -> "请先登录酷狗账号"
                                                                                            !ok -> KugouApi.lastError?.takeIf { it.isNotBlank() }?.let { "取消收藏失败：$it" } ?: "取消收藏失败，请稍后重试"
                                                                                            else -> "已取消收藏专辑「$nm」"
                                                                                        }
                                                                                        if (ok) {
                                                                                            PlaylistLocalRemovalStore.markRemoved(id)
                                                                                            reload++
                                                                                        }
                                                                                    }) {
                                                                                        PlaylistManage.delete(id, type = 1)
                                                                                    }
                                                                                }
                                                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                                                        ) {
                                                                            BasicText(
                                                                                text = if (busy) "处理中…" else "取消收藏",
                                                                                style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                                            )
                                                                        }
                                                                    }
                                                                } else {
                                                                    Box(
                                                                        modifier = Modifier
                                                                            .align(Alignment.TopEnd)
                                                                            .padding(6.dp)
                                                                            .size(26.dp)
                                                                            .clip(RoundedCornerShape(8.dp))
                                                                            .background(Color.Black.copy(alpha = 0.45f))
                                                                            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(8.dp))
                                                                            .clickable { pendingDeleteId = pl.listId },
                                                                        contentAlignment = Alignment.Center,
                                                                    ) {
                                                                        KugouIcon(GameIcons.Trash, size = 13.dp, tint = Color.White.copy(alpha = 0.88f))
                                                                    }
                                                                }
                                                            }
                                                        }
                                                        repeat(gridCols - row.size) { Spacer(Modifier.weight(1f)) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                3 -> {
                                    // 收藏歌手（已关注歌手）网格
                                    when (val fs = followedArtistsState.value) {
                                        is Async.Idle, is Async.Loading -> StatusBlock("正在加载收藏的歌手…")
                                        is Async.Failure -> StatusBlock(
                                            "加载失败：${fs.message}，点击重试",
                                            onRetry = { artistReload++ },
                                        )
                                        is Async.Success -> {
                                            if (fs.value.failed && followedArtistsBase.isEmpty()) {
                                                StatusBlock("加载关注歌手失败，点击重试", onRetry = { artistReload++ })
                                            } else if (shownArtists.isEmpty()) {
                                                StatusBlock(
                                                    if (trimmedQuery.isNotEmpty()) "未找到与「$trimmedQuery」匹配的收藏歌手"
                                                    else "还没有关注的歌手",
                                                )
                                            } else {
                                                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                                    Column(
                                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                                    ) {
                                                        gridRows(shownArtists, gridCols).forEach { row ->
                                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                                row.forEach { artist ->
                                                                    Box(Modifier.weight(1f)) {
                                                                        CoverGridCard(
                                                                            coverUrl = artist.avatarUrl(300),
                                                                            title = artist.name,
                                                                            subtitle = if (artist.fansCount > 0L) "${artist.fansCount} 粉丝" else "已关注歌手",
                                                                            modifier = Modifier.fillMaxWidth(),
                                                                        ) { PageNav.openArtist(artist.id, artist.name) }
                                                                    }
                                                                }
                                                                repeat(gridCols - row.size) { Spacer(Modifier.weight(1f)) }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                else -> {
                                    // 歌单网格（不含「我喜欢」与收藏专辑）
                                    if (shownPlaylists.isEmpty()) {
                                        StatusBlock(
                                            if (trimmedQuery.isNotEmpty()) "未找到与「$trimmedQuery」匹配的歌单"
                                            else "这里还没有歌单",
                                        )
                                    } else {
                                        SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                            Column(
                                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                gridRows(shownPlaylists, gridCols).forEach { row ->
                                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                        row.forEach { pl ->
                                                            Box(Modifier.weight(1f)) {
                                                                CoverGridCard(
                                                                    coverUrl = pl.coverAt(300),
                                                                    title = pl.name,
                                                                    subtitle = "${pl.songCount} 首",
                                                                    modifier = Modifier.fillMaxWidth(),
                                                                ) { PageNav.openPlaylist(pl.id, pl.name, pl.songCount, pl.listId, pl.coverAt(480).orEmpty()) }

                                                                if (pl.isOwn && pl.listId != "1") {
                                                                    if (pendingDeleteId == pl.listId) {
                                                                        Row(
                                                                            modifier = Modifier
                                                                                .matchParentSize()
                                                                                .clip(RoundedCornerShape(10.dp))
                                                                                .background(Color.Black.copy(alpha = 0.68f))
                                                                                .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(10.dp)),
                                                                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                                                            verticalAlignment = Alignment.CenterVertically,
                                                                        ) {
                                                                            Box(
                                                                                modifier = Modifier
                                                                                    .clip(RoundedCornerShape(8.dp))
                                                                                    .background(Color.White.copy(alpha = 0.14f))
                                                                                    .clickable { pendingDeleteId = null }
                                                                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                                                            ) {
                                                                                BasicText(
                                                                                    text = "保留",
                                                                                    style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                                                )
                                                                            }
                                                                            Box(
                                                                                modifier = Modifier
                                                                                    .clip(RoundedCornerShape(8.dp))
                                                                                    .background(c.danger.copy(alpha = 0.88f))
                                                                                    .clickable(enabled = !busy) {
                                                                                        busy = true
                                                                                        val id = pl.listId
                                                                                        val nm = pl.name
                                                                                        ApiExec.runInteractive(scope = "user:playlist", onResult = { res ->
                                                                                            val ok = res.getOrDefault(false)
                                                                                            busy = false
                                                                                            pendingDeleteId = null
                                                                                            notice = when {
                                                                                                !ok && KugouApi.lastNeedsLogin -> "请先登录酷狗账号"
                                                                                                !ok -> KugouApi.lastError?.takeIf { it.isNotBlank() }?.let { "删除失败：$it" } ?: "删除失败，请稍后重试"
                                                                                                else -> "已删除「$nm」"
                                                                                            }
                                                                                            if (ok) {
                                                                                                PlaylistLocalRemovalStore.markRemoved(id)
                                                                                                Thread {
                                                                                                    try {
                                                                                                        val gone = PlaylistManage.verifyGone(id)
                                                                                                        if (!gone) {
                                                                                                            notice = "「$nm」删除同步稍有延迟，请稍后刷新查看"
                                                                                                        }
                                                                                                    } finally {
                                                                                                        PlaylistLocalRemovalStore.finishVerify(id)
                                                                                                    }
                                                                                                    PlaylistLocalRemovalStore.requestUnhideOnFresh()
                                                                                                    reload++
                                                                                                }.apply { isDaemon = true }.start()
                                                                                            }
                                                                                        }) {
                                                                                            PlaylistManage.delete(id, pl.type)
                                                                                        }
                                                                                    }
                                                                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                                                            ) {
                                                                                BasicText(
                                                                                    text = if (busy) "删除中…" else "删除歌单",
                                                                                    style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                                                )
                                                                            }
                                                                        }
                                                                    } else {
                                                                        Box(
                                                                            modifier = Modifier
                                                                                .align(Alignment.TopEnd)
                                                                                .padding(6.dp)
                                                                                .size(26.dp)
                                                                                .clip(RoundedCornerShape(8.dp))
                                                                                .background(Color.Black.copy(alpha = 0.45f))
                                                                                .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(8.dp))
                                                                                .clickable { pendingDeleteId = pl.listId },
                                                                            contentAlignment = Alignment.Center,
                                                                        ) {
                                                                            KugouIcon(GameIcons.Trash, size = 13.dp, tint = Color.White.copy(alpha = 0.88f))
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                        repeat(gridCols - row.size) { Spacer(Modifier.weight(1f)) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 账号快捷入口：签到日历 + 听歌数据（宽屏双列并排，窄屏纵向堆叠）
                    val monthPrefix = java.time.LocalDate.now().let {
                        "${it.year}-${it.monthValue.toString().padStart(2, '0')}"
                    }
                    val signedCount = cn.spw.kugou.lite.sidecar.WelfareApi
                        .signedDays(AuthStore.userId.orEmpty())
                        .count { it.startsWith(monthPrefix) }

                    if (twoColShortcuts) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AccountShortcutCard(
                                icon = GameIcons.Daily,
                                title = "签到日历",
                                subtitle = "本月已打卡 $signedCount 天 · 领畅听/概念版 VIP",
                                onClick = { PageNav.go(KugouLiteTab.Welfare) },
                                modifier = Modifier.weight(1f),
                            )
                            AccountShortcutCard(
                                icon = GameIcons.Chart,
                                title = "听歌数据",
                                subtitle = "听歌等级 · 排行 · 音乐偏好 · 已购 · 动态",
                                onClick = { PageNav.openUserStats() },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            AccountShortcutCard(
                                icon = GameIcons.Daily,
                                title = "签到日历",
                                subtitle = "本月已打卡 $signedCount 天 · 领畅听/概念版 VIP",
                                onClick = { PageNav.go(KugouLiteTab.Welfare) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            AccountShortcutCard(
                                icon = GameIcons.Chart,
                                title = "听歌数据",
                                subtitle = "听歌等级 · 排行 · 音乐偏好 · 已购 · 动态",
                                onClick = { PageNav.openUserStats() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 我的音乐页快捷入口玻璃卡（签到日历 / 听歌数据）。 */
@Composable
private fun AccountShortcutCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    SaltCard(modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.accent.copy(alpha = 0.14f))
                    .border(1.dp, c.accent.copy(alpha = 0.24f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                KugouIcon(icon, size = 18.dp, tint = c.accent)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(
                    text = title,
                    style = TextStyle(color = c.text, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = subtitle,
                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            KugouIcon(GameIcons.ChevronRight, size = 16.dp, tint = c.faint)
        }
    }
}

/** 行内单行输入框（新建歌单名；失焦/回车不额外处理，由「确定」提交）。 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun InlineField(
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    androidx.compose.foundation.text.BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(
            color = KugouTheme.colors.text,
            fontSize = 14.sp,
        ),
        cursorBrush = androidx.compose.ui.graphics.SolidColor(KugouTheme.colors.accent),
        modifier = modifier,
        decorationBox = { inner ->
            if (value.isEmpty()) {
                Text3(text = placeholder, color = KugouTheme.colors.faint)
            }
            inner()
        },
    )
}

/**
 * 一段状态提示（加载中/失败/空）。给了 [onRetry] 时整张卡可点，文案应自带「点击重试」。
 *
 * 失败态必须有重试入口：以前只显示一行「加载失败」，用户只能退出页面再进来。
 */
@Composable
internal fun StatusBlock(text: String, onRetry: (() -> Unit)? = null) {
    SaltCard(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .let { if (onRetry != null) it.clickable { onRetry() } else it },
    ) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text3(text, color = KugouTheme.colors.muted)
        }
    }
}
