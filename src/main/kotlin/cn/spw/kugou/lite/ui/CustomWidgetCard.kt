@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.CustomWidgetStore
import cn.spw.kugou.lite.sidecar.DiscoverConfig
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.RecentPlaylistStore
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.rememberAsyncState
import cn.spw.kugou.lite.widget.KugouWidgetContext
import cn.spw.kugou.lite.widget.KugouWidgetLayout
import cn.spw.kugou.lite.widget.KugouWidgetView
import cn.spw.kugou.lite.widget.LocalKugouWidgetLayout
import java.awt.Desktop
import java.net.URI

/**
 * 用户自定义发现页小组件渲染器（对应 `widgets/` 目录下的 `.json` 与 `.zip` 小组件）。
 *
 * 支持 5 种声明式积木：
 * - `shortcuts`：自定义快捷瓷贴网格
 * - `playlist`：指定歌单曲目卡片
 * - `rank`：指定榜单曲目卡片
 * - `search`：指定关键词动态歌曲流卡片
 * - `note`：自定义备忘/公告/导航卡片
 */
@Composable
internal fun CustomWidgetSection(
    widgetId: String,
    cardSize: DiscoverConfig.CardSize,
) {
    val spec = CustomWidgetStore.find(widgetId)
    if (spec == null) {
        SaltCard(Modifier.fillMaxWidth()) {
            StateHint("自定义小组件已移除：$widgetId")
        }
        return
    }
    when (spec.type) {
        "shortcuts" -> CustomShortcutsWidgetCard(spec, cardSize)
        "playlist" -> CustomPlaylistWidgetCard(spec, cardSize)
        "rank" -> CustomRankWidgetCard(spec, cardSize)
        "search" -> CustomSearchWidgetCard(spec, cardSize)
        "note" -> CustomNoteWidgetCard(spec, cardSize)
        "kotlin", "code" -> CustomKotlinWidgetCard(spec, cardSize)
        else -> SaltCard(Modifier.fillMaxWidth()) {
            StateHint("不支持的自定义小组件类型：${spec.type}")
        }
    }
}

/** 解析并执行自定义小组件的动作 URI。 */
internal fun executeCustomWidgetAction(action: String, fallbackTitle: String = "") {
    val raw = action.trim()
    if (raw.isEmpty()) return
    val sep = raw.indexOf(':')
    if (sep <= 0) return
    val scheme = raw.substring(0, sep).trim().lowercase()
    val arg = raw.substring(sep + 1).trim()
    if (arg.isEmpty()) return

    when (scheme) {
        "playlist" -> PageNav.openPlaylist(arg, fallbackTitle.ifBlank { "歌单" })
        "rank" -> PageNav.openRank(arg, fallbackTitle.ifBlank { "榜单" })
        "artist" -> PageNav.openArtist(arg, fallbackTitle.ifBlank { "歌手" })
        "album" -> PageNav.openAlbum(arg, fallbackTitle.ifBlank { "专辑" })
        "search" -> {
            SearchPrefill.keyword = arg
            PageNav.go(KugouLiteTab.Search)
        }
        "tab" -> {
            when (arg.lowercase()) {
                "home", "discover" -> PageNav.go(KugouLiteTab.Home)
                "search" -> PageNav.go(KugouLiteTab.Search)
                "playlists" -> PageNav.go(KugouLiteTab.Playlists)
                "ranks" -> PageNav.go(KugouLiteTab.Ranks)
                "daily" -> PageNav.openDaily()
                "square" -> PageNav.openSquare()
                "history" -> PageNav.openHistory()
                "recentplaylists" -> PageNav.openRecentPlaylists()
                "welfare" -> PageNav.go(KugouLiteTab.Welfare)
                "userstats", "stats" -> PageNav.openUserStats()
                "audiobook" -> PageNav.openAudiobook()
                "recognize" -> PageNav.openRecognize()
                "queuelattice", "lattice" -> PageNav.openQueueLattice()
                "cachemanage", "cache" -> PageNav.go(KugouLiteTab.CacheManage)
                "settings" -> PageNav.go(KugouLiteTab.Settings)
                "login" -> PageNav.go(KugouLiteTab.Login)
            }
        }
        "url" -> {
            if (arg.startsWith("http://", ignoreCase = true) || arg.startsWith("https://", ignoreCase = true)) {
                CustomWidgetExternalUrlGuard.request(arg, fallbackTitle.ifBlank { "自定义小组件" })
            }
        }
    }
}

/** 自定义小组件外链二次确认状态（阻止第三方小组件静默唤起系统浏览器）。 */
internal object CustomWidgetExternalUrlGuard {
    data class PendingRequest(val url: String, val sourceTitle: String)

    var pending by mutableStateOf<PendingRequest?>(null)
        private set

    fun request(url: String, sourceTitle: String) {
        pending = PendingRequest(url = url, sourceTitle = sourceTitle)
    }

    fun dismiss() {
        pending = null
    }

    fun confirmAndOpen() {
        val req = pending ?: return
        pending = null
        runCatching {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(URI(req.url))
            }
        }.onFailure {
            Diag.warn("custom-widgets", "打开外部链接失败：${it.message}")
        }
    }
}

/** 当自定义小组件请求打开外部链接时，在页面顶部展示的二次确认条。 */
@Composable
internal fun CustomWidgetExternalUrlConfirmBar(modifier: Modifier = Modifier) {
    val req = CustomWidgetExternalUrlGuard.pending ?: return
    val c = KugouTheme.colors
    SaltCard(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(
                    text = "小组件「${req.sourceTitle}」请求打开外部链接",
                    style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = req.url,
                    style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.subtle)
                    .clickable { CustomWidgetExternalUrlGuard.dismiss() }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                BasicText("留在本页", style = TextStyle(color = c.muted, fontSize = 12.sp))
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.accent)
                    .clickable { CustomWidgetExternalUrlGuard.confirmAndOpen() }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                BasicText("打开链接", style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold))
            }
        }
    }
}

@Composable
private fun CustomShortcutsWidgetCard(
    spec: CustomWidgetStore.WidgetSpec,
    cardSize: DiscoverConfig.CardSize,
) {
    val c = KugouTheme.colors
    val layout = LocalKugouWidgetLayout.current
    if (spec.items.isEmpty()) {
        SaltCard(Modifier.fillMaxWidth()) {
            StateHint("「${spec.title}」还没有配置任何 items")
        }
        return
    }
    val cols = layout.recommendedGridColumns.coerceIn(1, 6)
    val rows = when {
        layout.availableHeightDp in 1f..210f -> 2
        cardSize.tall || layout.gridH >= 4 -> 4
        else -> 3
    }
    val limit = (cols * rows).coerceAtMost(16)
    val tiles = spec.items.take(limit)
    val showSub = layout.spanColumns >= 2 || layout.availableWidthDp >= 360f || cardSize.tall

    SaltCard(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text3(spec.title, color = c.text)
            if (spec.action.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { executeCustomWidgetAction(spec.action, spec.title) }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    KugouIcon(GameIcons.ChevronRight, size = 14.dp, tint = c.muted)
                }
            }
        }
        val fillHeight = LocalSaltCardFillHeight.current
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .let { if (fillHeight) it.weight(1f) else it }
                .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp),
            verticalArrangement = if (fillHeight) Arrangement.SpaceEvenly else Arrangement.spacedBy(8.dp),
        ) {
            tiles.chunked(cols).forEach { rowTiles ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowTiles.forEach { item ->
                        var hovered by remember { mutableStateOf(false) }
                        val shape = RoundedCornerShape(10.dp)
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(shape)
                                .background(
                                    when {
                                        hovered -> c.hover
                                        item.accent -> c.accent.copy(alpha = if (c.isDark) 0.14f else 0.09f)
                                        else -> c.subtle
                                    },
                                )
                                .border(
                                    width = 0.8.dp,
                                    color = if (item.accent) c.accent.copy(alpha = 0.28f) else c.line.copy(alpha = 0.55f),
                                    shape = shape,
                                )
                                .clickable { executeCustomWidgetAction(item.action, item.title) }
                                .onPointerEvent(PointerEventType.Enter) { hovered = true }
                                .onPointerEvent(PointerEventType.Exit) { hovered = false }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(
                                        if (item.accent) c.accent.copy(alpha = 0.22f)
                                        else c.text.copy(alpha = 0.07f),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                KugouIcon(
                                    vector = iconForAction(item.action),
                                    size = 14.dp,
                                    tint = if (item.accent) c.accent else c.text,
                                )
                            }
                            Column(Modifier.weight(1f)) {
                                BasicText(
                                    text = item.title,
                                    style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (showSub && item.subtitle.isNotBlank()) {
                                    BasicText(
                                        text = item.subtitle,
                                        style = TextStyle(color = c.muted, fontSize = 11.sp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 1.dp),
                                    )
                                }
                            }
                        }
                    }
                    repeat(cols - rowTiles.size) {
                        Box(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun CustomPlaylistWidgetCard(
    spec: CustomWidgetStore.WidgetSpec,
    cardSize: DiscoverConfig.CardSize,
) {
    val state = rememberAsyncState<List<Song>>()
    val reloadVer = CustomWidgetStore.reloadVersion
    LaunchedEffect(spec.playlistId, spec.listId, reloadVer) {
        if (spec.playlistId.isNotBlank() || spec.listId.isNotBlank()) {
            state.load {
                val p = KugouApi.playlistSongPage(spec.playlistId, page = 1, pageSize = 30, listId = spec.listId)
                if (p.failed) throw IllegalStateException(KugouApi.lastError ?: "加载歌单失败")
                p.songs
            }
        }
    }
    CustomSongListWidgetBody(
        title = spec.title,
        state = state.value,
        cardSize = cardSize,
        onMore = { PageNav.openPlaylist(spec.playlistId, spec.title, 0, spec.listId) },
        onRefresh = {
            state.load {
                val p = KugouApi.playlistSongPage(spec.playlistId, page = 1, pageSize = 30, listId = spec.listId, noCache = true)
                if (p.failed) throw IllegalStateException(KugouApi.lastError ?: "加载歌单失败")
                p.songs
            }
        },
    )
}

@Composable
private fun CustomRankWidgetCard(
    spec: CustomWidgetStore.WidgetSpec,
    cardSize: DiscoverConfig.CardSize,
) {
    val state = rememberAsyncState<List<Song>>()
    val reloadVer = CustomWidgetStore.reloadVersion
    LaunchedEffect(spec.rankId, reloadVer) {
        if (spec.rankId.isNotBlank()) {
            state.load {
                val p = KugouApi.rankSongPage(spec.rankId, page = 1, pageSize = 30)
                if (p.failed) throw IllegalStateException(KugouApi.lastError ?: "加载榜单失败")
                p.songs
            }
        }
    }
    CustomSongListWidgetBody(
        title = spec.title,
        state = state.value,
        cardSize = cardSize,
        onMore = { PageNav.openRank(spec.rankId, spec.title) },
        onRefresh = {
            state.load {
                val p = KugouApi.rankSongPage(spec.rankId, page = 1, pageSize = 30)
                if (p.failed) throw IllegalStateException(KugouApi.lastError ?: "加载榜单失败")
                p.songs
            }
        },
    )
}

@Composable
private fun CustomSearchWidgetCard(
    spec: CustomWidgetStore.WidgetSpec,
    cardSize: DiscoverConfig.CardSize,
) {
    val state = rememberAsyncState<List<Song>>()
    val reloadVer = CustomWidgetStore.reloadVersion
    LaunchedEffect(spec.keyword, reloadVer) {
        if (spec.keyword.isNotBlank()) {
            state.load {
                val r = KugouApi.search(spec.keyword, page = 1)
                    ?: throw IllegalStateException(KugouApi.lastError ?: "搜索失败")
                if (r.songs.isEmpty() && KugouApi.lastError != null) {
                    throw IllegalStateException(KugouApi.lastError ?: "搜索失败")
                }
                r.songs
            }
        }
    }
    CustomSongListWidgetBody(
        title = spec.title,
        state = state.value,
        cardSize = cardSize,
        onMore = {
            SearchPrefill.keyword = spec.keyword
            PageNav.go(KugouLiteTab.Search)
        },
        onRefresh = {
            state.load {
                val r = KugouApi.search(spec.keyword, page = 1)
                    ?: throw IllegalStateException(KugouApi.lastError ?: "搜索失败")
                r.songs
            }
        },
    )
}

@Composable
private fun CustomSongListWidgetBody(
    title: String,
    state: Async<List<Song>>,
    cardSize: DiscoverConfig.CardSize,
    onMore: () -> Unit,
    onRefresh: () -> Unit,
) {
    when (state) {
        is Async.Idle, is Async.Loading -> SaltCard(Modifier.fillMaxWidth()) { StateHint("正在加载「$title」…") }
        is Async.Failure -> SaltCard(Modifier.fillMaxWidth()) {
            StateHint("加载失败：${state.message}") {
                Text3("点击重试", color = KugouTheme.colors.text, modifier = Modifier.clickable { onRefresh() })
            }
        }
        is Async.Success -> {
            val layout = LocalKugouWidgetLayout.current
            val all = state.value
            if (all.isEmpty()) {
                SaltCard(Modifier.fillMaxWidth()) { StateHint("「$title」暂无歌曲") }
            } else {
                DiscoverSectionCard(
                    title = title,
                    songs = all.take(layout.recommendedSongCount),
                    allSongs = all,
                    onMore = onMore,
                    onPick = { list, index -> playSongsFromQueue(list, index, sourceLabel = title, sourceAction = onMore) },
                    onRefresh = onRefresh,
                    columns = layout.recommendedSongColumns,
                )
            }
        }
    }
}

@Composable
private fun CustomNoteWidgetCard(
    spec: CustomWidgetStore.WidgetSpec,
    cardSize: DiscoverConfig.CardSize,
) {
    val c = KugouTheme.colors
    val layout = LocalKugouWidgetLayout.current
    val maxLines = if (cardSize.tall) 12 else if (layout.spanColumns >= 2) 6 else 5
    SaltCard(
        modifier = Modifier
            .fillMaxWidth()
            .let { mod ->
                if (spec.action.isNotBlank()) mod.clickable { executeCustomWidgetAction(spec.action, spec.title) }
                else mod
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text3(spec.title, color = c.text)
                if (spec.action.isNotBlank()) {
                    KugouIcon(GameIcons.ChevronRight, size = 14.dp, tint = c.muted)
                }
            }
            if (spec.lines.isEmpty()) {
                BasicText(
                    text = spec.description.ifBlank { "在 JSON 的 lines 数组中写入内容即可展示" },
                    style = TextStyle(color = c.muted, fontSize = 12.5.sp, lineHeight = 18.sp),
                )
            } else {
                spec.lines.take(maxLines).forEach { line ->
                    BasicText(
                        text = line,
                        style = TextStyle(color = c.muted, fontSize = 12.5.sp, lineHeight = 18.sp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 自定义 Kotlin 代码小组件渲染器（支持完整 Compose UI 与纯 Kotlin 数据视图两种模式）。 */
@Composable
private fun CustomKotlinWidgetCard(
    spec: CustomWidgetStore.WidgetSpec,
    cardSize: DiscoverConfig.CardSize,
) {
    val colors = KugouTheme.colors
    val layout = LocalKugouWidgetLayout.current
    val reloadVer = CustomWidgetStore.reloadVersion
    if (spec.requiresTrust) {
        var confirmingTrust by remember(spec.id, spec.codeSha256) { mutableStateOf(false) }
        SaltCard(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text3("「${spec.title}」包含可执行代码", color = colors.text)
                BasicText(
                    text = "来源：${spec.fileName} · 入口：${spec.entryClass.ifBlank { "未声明" }}",
                    style = TextStyle(color = colors.muted, fontSize = 11.5.sp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = "第三方代码小组件可访问本地文件与网络，仅在信任来源时运行（指纹 ${spec.codeSha256.take(12)}）",
                    style = TextStyle(color = colors.danger.copy(alpha = 0.9f), fontSize = 11.5.sp, lineHeight = 16.sp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (confirmingTrust) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.danger)
                                .clickable {
                                    confirmingTrust = false
                                    CustomWidgetStore.trustCodeWidget(spec.id, spec.codeSha256)
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            BasicText("确认信任并运行", style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold))
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.subtle)
                                .clickable { confirmingTrust = false }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            BasicText("暂不运行", style = TextStyle(color = colors.muted, fontSize = 12.sp))
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.danger.copy(alpha = 0.14f))
                                .border(0.8.dp, colors.danger.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                                .clickable { confirmingTrust = true }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            BasicText("信任并运行", style = TextStyle(color = colors.danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold))
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.subtle)
                                .clickable { DiscoverEditState.hideSection(spec.id) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            BasicText("隐藏组件", style = TextStyle(color = colors.muted, fontSize = 12.sp))
                        }
                    }
                }
            }
        }
        return
    }
    if (spec.loadError != null) {
        SaltCard(Modifier.fillMaxWidth()) {
            StateHint("「${spec.title}」${spec.loadError}") {
                Text3(
                    "重新加载",
                    color = colors.accent,
                    modifier = Modifier.clickable {
                        DiscoverEditState.reloadCustomWidgets()
                    },
                )
            }
        }
        return
    }

    val ctx = remember(spec.id, reloadVer, cardSize, layout, colors) {
        PluginWidgetContextImpl(spec = spec, layout = layout, colors = colors, reloadVersion = reloadVer)
    }

    val composeWidget = spec.kotlinWidget
    if (composeWidget != null) {
        composeWidget.Content(ctx)
        return
    }

    val dataWidget = spec.dataWidget
    if (dataWidget != null) {
        val state = rememberAsyncState<KugouWidgetView>()
        LaunchedEffect(spec.id, reloadVer, cardSize, layout.pageColumns, layout.spanColumns) {
            state.load { dataWidget.render(ctx) }
        }
        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> SaltCard(Modifier.fillMaxWidth()) {
                StateHint("正在运行「${spec.title}」…")
            }
            is Async.Failure -> SaltCard(Modifier.fillMaxWidth()) {
                StateHint("「${spec.title}」运行异常：${s.message}") {
                    Text3(
                        "重试",
                        color = colors.accent,
                        modifier = Modifier.clickable { state.load { dataWidget.render(ctx) } },
                    )
                }
            }
            is Async.Success -> {
                CustomDataWidgetViewCard(
                    spec = spec,
                    view = s.value,
                    cardSize = cardSize,
                    onRefresh = { state.load { dataWidget.render(ctx) } },
                )
            }
        }
        return
    }

    SaltCard(Modifier.fillMaxWidth()) {
        StateHint("「${spec.title}」未找到可执行入口")
    }
}

@Composable
private fun CustomDataWidgetViewCard(
    spec: CustomWidgetStore.WidgetSpec,
    view: KugouWidgetView,
    cardSize: DiscoverConfig.CardSize,
    onRefresh: () -> Unit,
) {
    val c = KugouTheme.colors
    val layout = LocalKugouWidgetLayout.current
    val displayTitle = view.title?.trim().orEmpty().ifEmpty { spec.title }
    val effectiveAction = view.action.ifBlank { spec.action }

    // 若返回了歌曲列表且没有自定义 lines/tiles，直接复用发现页标准歌曲卡片（含一键播放与律动高亮）
    if (view.songs.isNotEmpty() && view.lines.isEmpty() && view.tiles.isEmpty()) {
        DiscoverSectionCard(
            title = displayTitle,
            songs = view.songs.take(layout.recommendedSongCount),
            allSongs = view.songs,
            onMore = { if (effectiveAction.isNotBlank()) executeCustomWidgetAction(effectiveAction, displayTitle) },
            onPick = { list, idx -> playSongsFromQueue(list, idx, sourceLabel = displayTitle) },
            onRefresh = onRefresh,
            columns = layout.recommendedSongColumns,
        )
        return
    }

    SaltCard(
        modifier = Modifier
            .fillMaxWidth()
            .let { mod ->
                if (effectiveAction.isNotBlank() && view.tiles.isEmpty() && view.songs.isEmpty()) {
                    mod.clickable { executeCustomWidgetAction(effectiveAction, displayTitle) }
                } else {
                    mod
                }
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text3(displayTitle, color = c.text)
                    if (view.badge.isNotBlank()) {
                        BasicText(
                            text = view.badge,
                            style = TextStyle(color = c.accent, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(c.accent.copy(alpha = if (c.isDark) 0.2f else 0.12f))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onRefresh() }
                            .padding(4.dp),
                    ) {
                        KugouIcon(GameIcons.Refresh, size = 13.dp, tint = c.muted)
                    }
                    if (effectiveAction.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { executeCustomWidgetAction(effectiveAction, displayTitle) }
                                .padding(4.dp),
                        ) {
                            KugouIcon(GameIcons.ChevronRight, size = 14.dp, tint = c.muted)
                        }
                    }
                }
            }
            if (view.subtitle.isNotBlank()) {
                BasicText(
                    text = view.subtitle,
                    style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (view.lines.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    view.lines.take(if (cardSize.tall) 12 else 6).forEach { line ->
                        BasicText(
                            text = line,
                            style = TextStyle(color = c.text.copy(alpha = 0.86f), fontSize = 12.5.sp, lineHeight = 18.sp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (view.tiles.isNotEmpty()) {
                val cols = layout.recommendedGridColumns.coerceIn(1, 6)
                val tiles = view.tiles.take(if (cardSize.tall) (cols * 4).coerceAtMost(16) else (cols * 2).coerceAtMost(12))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    tiles.chunked(cols).forEach { rowTiles ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowTiles.forEach { item ->
                                val shape = RoundedCornerShape(10.dp)
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(shape)
                                        .background(
                                            if (item.accent) c.accent.copy(alpha = if (c.isDark) 0.16f else 0.10f)
                                            else c.subtle,
                                        )
                                        .border(
                                            width = 0.8.dp,
                                            color = if (item.accent) c.accent.copy(alpha = 0.28f) else c.line.copy(alpha = 0.55f),
                                            shape = shape,
                                        )
                                        .clickable { executeCustomWidgetAction(item.action, item.title) }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                ) {
                                    BasicText(
                                        text = item.title,
                                        style = TextStyle(color = if (item.accent) c.accent else c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (item.subtitle.isNotBlank()) {
                                        BasicText(
                                            text = item.subtitle,
                                            style = TextStyle(color = c.muted, fontSize = 11.sp),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 2.dp),
                                        )
                                    }
                                }
                            }
                            repeat(cols - rowTiles.size) {
                                Box(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
            if (view.songs.isNotEmpty()) {
                val songCols = layout.recommendedSongColumns.coerceIn(1, 3)
                val shownSongs = view.songs.take(layout.recommendedSongCount)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    shownSongs.withIndex().toList().chunked(songCols).forEach { rowSongs ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowSongs.forEach { (idx, song) ->
                                val playing = NowPlayingUiState.matches(song)
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (playing) c.accent.copy(alpha = if (c.isDark) 0.14f else 0.08f) else c.subtle.copy(alpha = 0.55f))
                                        .clickable { playSongsFromQueue(view.songs, idx, sourceLabel = displayTitle) }
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        BasicText(
                                            text = song.title,
                                            style = TextStyle(color = if (playing) c.accent else c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (song.singer.isNotBlank()) {
                                            BasicText(
                                                text = song.singer,
                                                style = TextStyle(color = c.muted, fontSize = 11.sp),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                            repeat(songCols - rowSongs.size) {
                                Box(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

private class PluginWidgetContextImpl(
    private val spec: CustomWidgetStore.WidgetSpec,
    override val layout: KugouWidgetLayout,
    override val colors: KugouColors,
    override val reloadVersion: Int,
) : KugouWidgetContext {
    override val widgetId: String get() = spec.id
    override val title: String get() = spec.title
    override val description: String get() = spec.description
    override val config: Map<String, Any?> get() = spec.config

    override fun executeAction(action: String, fallbackTitle: String) {
        runCatching { executeCustomWidgetAction(action, fallbackTitle) }
            .onFailure { Diag.info("widget:${spec.id}", "executeAction failed: ${it.message}") }
    }

    override fun playSongs(songs: List<Song>, startIndex: Int, sourceLabel: String) {
        if (songs.isEmpty()) return
        runCatching {
            playSongsFromQueue(songs, startIndex.coerceIn(0, songs.lastIndex), sourceLabel = sourceLabel)
        }.onFailure { Diag.info("widget:${spec.id}", "playSongs failed: ${it.message}") }
    }

    override fun searchSongs(keyword: String, page: Int): List<Song> =
        runCatching { KugouApi.search(keyword, page = page)?.songs.orEmpty() }
            .onFailure { Diag.info("widget:${spec.id}", "searchSongs failed: ${it.message}") }
            .getOrDefault(emptyList())

    override fun loadPlaylistSongs(playlistId: String, listId: String, pageSize: Int): List<Song> =
        runCatching { KugouApi.playlistSongPage(playlistId, page = 1, pageSize = pageSize, listId = listId).songs }
            .onFailure { Diag.info("widget:${spec.id}", "loadPlaylistSongs failed: ${it.message}") }
            .getOrDefault(emptyList())

    override fun loadRankSongs(rankId: String, pageSize: Int): List<Song> =
        runCatching { KugouApi.rankSongPage(rankId, page = 1, pageSize = pageSize).songs }
            .onFailure { Diag.info("widget:${spec.id}", "loadRankSongs failed: ${it.message}") }
            .getOrDefault(emptyList())

    override fun recentPlaylists(): List<RecentPlaylistStore.Entry> = RecentPlaylistStore.entries

    override fun currentTrackId(): String = NowPlayingUiState.currentTrackId

    override fun isPlaying(song: Song): Boolean = NowPlayingUiState.matches(song)

    override fun log(message: String) {
        Diag.info("widget:${spec.id}", message)
    }
}

private fun iconForAction(action: String) = when (action.substringBefore(':').trim().lowercase()) {
    "playlist" -> GameIcons.Music
    "rank" -> GameIcons.Ranks
    "artist" -> GameIcons.User
    "album" -> GameIcons.Square
    "search" -> GameIcons.Search
    else -> GameIcons.Daily
}
