package cn.spw.kugou.lite.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.sidecar.ArtistRef
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.BadgePolicy
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.MvApi
import cn.spw.kugou.lite.sidecar.Settings
import androidx.compose.ui.input.pointer.onPointerEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.hypot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.onSizeChanged

/**
 * 全页面改版的公共组件层。
 *
 * ## 组件
 *
 * - [PageHero] —— 详情/歌手页的头部横幅（大封面 + 标题 + 元信息 + 操作组）
 * - [SlidingTabBar] —— 顶部 Tab 分段，滑动下划线（LS StatsWindow.kt:648-686 同款思路）
 * - [DataTableRow] —— 密集表格行（#/封面/标题歌手/专辑/时长），悬停高亮
 * - [EntryTile] —— 快捷入口磁贴
 *
 * ## 设计约定
 *
 * - 全部取色 `KugouTheme.colors`；accent 只允许出现在 [SlidingTabBar] 的下划线
 * - 悬停高亮用 `drawBehind`（状态变化只重画不重建背景链；库内无 `Modifier.drawWith`，
 *   `drawBehind` 是其等价写法 —— 对应 LS `drawWith { drawRect }` 的意图）
 * - 断点常量与 LS 对齐：表格行高 65dp、大封面 48dp/圆角 4dp、<440dp 隐藏专辑列
 */

/** 专辑列显示的最小内容宽度（dp）。低于此宽度表格行隐藏专辑列。 */
internal const val TABLE_ALBUM_MIN_WIDTH_DP = 440f

/** 表格行高（dp）。 */
internal const val TABLE_ROW_HEIGHT_DP = 64

/** 表格行大封面尺寸（dp）。 */
internal const val TABLE_COVER_DP = 48

/**
 * 全局共享的当前播放曲目 ID（由顶层 KugouLitePage 单一协程每 700ms 同步一次），
 * 供所有列表行零开销高亮当前播放曲目，无需每行各自开协程。
 */
internal object NowPlayingUiState {
    var currentTrackId by mutableStateOf("")
    var lastPlayedTrackId by mutableStateOf("")
    var lastPlayedAlbumAudioId by mutableStateOf("")
    var lastPlayedSinger by mutableStateOf("")

    fun rememberPlayed(song: Song?) {
        if (song == null || song.hash.isBlank()) return
        lastPlayedTrackId = "kugou-${song.hash}"
        lastPlayedAlbumAudioId = song.albumAudioId
        lastPlayedSinger = song.singer
    }

    fun matches(song: Song?): Boolean {
        if (song == null || song.hash.isBlank()) return false
        val tid = currentTrackId
        if (tid.isBlank()) return false
        val hashMatched = tid.equals("kugou-${song.hash}", ignoreCase = true) ||
            tid.endsWith(song.hash, ignoreCase = true)
        if (!hashMatched) return false
        // 同一音频 hash 在搜索结果里可能对应多条不同歌手/album_audio_id 的记录，
        // 若与最近点播的曲目同 hash，则优先按 albumAudioId / 歌手精确区分，避免同时高亮多行。
        if (lastPlayedTrackId.equals(tid, ignoreCase = true)) {
            if (lastPlayedAlbumAudioId.isNotBlank() && song.albumAudioId.isNotBlank()) {
                return song.albumAudioId == lastPlayedAlbumAudioId
            }
            if (lastPlayedSinger.isNotBlank() && song.singer.isNotBlank()) {
                return song.singer.equals(lastPlayedSinger, ignoreCase = true)
            }
        }
        return true
    }
}

/** 当前播放行的三柱动态律动条（Apple Music / Salt Player 风格）。 */
@Composable
private fun MiniPlayingEq(color: Color, modifier: Modifier = Modifier) {
    val tr = rememberInfiniteTransition(label = "mini-eq")
    val b1 by tr.animateFloat(
        initialValue = 0.28f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(420, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "eq1",
    )
    val b2 by tr.animateFloat(
        initialValue = 0.95f,
        targetValue = 0.32f,
        animationSpec = infiniteRepeatable(tween(520, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "eq2",
    )
    val b3 by tr.animateFloat(
        initialValue = 0.42f,
        targetValue = 0.88f,
        animationSpec = infiniteRepeatable(tween(370, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "eq3",
    )
    Row(
        modifier = modifier.height(14.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        listOf(b1, b2, b3).forEach { frac ->
            Box(
                modifier = Modifier
                    .width(2.5.dp)
                    .height((14f * frac).dp)
                    .clip(RoundedCornerShape(1.5.dp))
                    .background(color),
            )
        }
    }
}

/** 表格行的可点单元（歌手名/专辑名单独可跳转时由页面传入；支持多歌手逐个拆分点击）。 */
internal data class DataTableCells(
    val onArtist: ((String) -> Unit)? = null,
    val onAlbum: ((String) -> Unit)? = null,
    val artists: List<ArtistRef> = emptyList(),
    val onArtistRef: ((ArtistRef) -> Unit)? = null,
)

/**
 * 多歌手可点行：将「歌手A、歌手B」按结构化 [ArtistRef] 逐个拆分渲染，
 * 每个歌手独立悬停高亮与下划线、点击直达对应歌手页；若无结构化列表则回退为整体文本。
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun ArtistLinksText(
    artists: List<ArtistRef>,
    fallbackText: String,
    color: Color,
    hoverColor: Color,
    fontSize: TextUnit = 12.sp,
    modifier: Modifier = Modifier,
    onArtistClick: ((ArtistRef) -> Unit)? = null,
    fallbackClick: ((String) -> Unit)? = null,
) {
    val namedArtists = remember(artists) { artists.filter { it.name.isNotBlank() } }
    if (namedArtists.isNotEmpty() && onArtistClick != null && namedArtists.any { it.id.isNotBlank() }) {
        Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            namedArtists.forEachIndexed { idx, ref ->
                if (idx > 0) {
                    BasicText(
                        text = "、",
                        style = TextStyle(color = color, fontSize = fontSize),
                        maxLines = 1,
                    )
                }
                var itemHovered by remember(ref.id, ref.name) { mutableStateOf(false) }
                val clickable = ref.id.isNotBlank()
                BasicText(
                    text = ref.name,
                    style = TextStyle(
                        color = if (clickable && itemHovered) hoverColor else color,
                        fontSize = fontSize,
                        textDecoration = if (clickable && itemHovered) TextDecoration.Underline else TextDecoration.None,
                    ),
                    modifier = Modifier
                        .then(
                            if (idx == namedArtists.lastIndex) Modifier.weight(1f, fill = false)
                            else Modifier,
                        )
                        .then(
                            if (clickable) {
                                Modifier
                                    .onPointerEvent(PointerEventType.Enter) { itemHovered = true }
                                    .onPointerEvent(PointerEventType.Exit) { itemHovered = false }
                                    .clickable { onArtistClick(ref) }
                            } else {
                                Modifier
                            },
                        ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    } else {
        var textHovered by remember(fallbackText) { mutableStateOf(false) }
        BasicText(
            text = fallbackText,
            style = TextStyle(
                color = if (fallbackClick != null && textHovered) hoverColor else color,
                fontSize = fontSize,
                textDecoration = if (fallbackClick != null && textHovered) TextDecoration.Underline else TextDecoration.None,
            ),
            modifier = modifier.then(
                if (fallbackClick != null) {
                    Modifier
                        .onPointerEvent(PointerEventType.Enter) { textHovered = true }
                        .onPointerEvent(PointerEventType.Exit) { textHovered = false }
                        .clickable { fallbackClick(fallbackText) }
                } else {
                    Modifier
                },
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 懒加载判定：这个 Tab 现在**是否需要发请求**。
 *
 * ## 为什么单独抽成函数
 *
 * 曾写成 `if (state.value == null) load()` —— `MutableAsyncState.value`
 * 的静态类型是非空 `Async<T>`（初值 `Async.Idle`），该条件**恒为 false**，
 * 搜索页四个 Tab 因此永不发请求、永久停在「正在搜索…」。
 * 编译能过，既有测试也全绿（这是判空写错，不是逻辑缺失）。
 *
 * 规则：Idle（从未加载）与 Failure（失败可重试）要发；
 * Loading（在飞）与 Success（已有数据）不发。
 */
internal fun <T> shouldLoadForTab(state: cn.spw.kugou.lite.sidecar.Async<T>): Boolean =
    when (state) {
        is cn.spw.kugou.lite.sidecar.Async.Idle -> true
        is cn.spw.kugou.lite.sidecar.Async.Failure -> true
        is cn.spw.kugou.lite.sidecar.Async.Loading -> false
        is cn.spw.kugou.lite.sidecar.Async.Success -> false
    }

/**
 * 封面网格的列数（按内容宽度）。
 *
 * ## 为什么是 160dp（用户反馈 #3）
 *
 * 最初用 240dp 一档，884px 窗口（内容宽约 660dp）只出 2 列，
 * 每张封面接近 300dp —— 用户反馈「我的音乐这里的图标都太大了」。
 *
 * 降到 160dp 后同一宽度出 4 列，封面约 150dp，与音乐 App 的网格密度一致：
 *
 * | 内容宽度 | 列数 |
 * |---|---|
 * | 660dp（884px 窗口） | 4 |
 * | 900dp | 5（封顶 4） |
 * | <320dp | 1 |
 *
 * 上限 4 列：再多封面就小于可读缩略图尺寸。
 */
internal fun coverGridColumns(availableWidthDp: Float): Int {
    if (availableWidthDp <= 0f) return 1
    return (availableWidthDp / 160f).toInt().coerceIn(1, 4)
}

/** 把列表按列数切行（供 `Column + Row` 手写网格用，避免 LazyVerticalGrid 的嵌套滚动问题）。 */
internal fun <T> gridRows(items: List<T>, columns: Int): List<List<T>> =
    items.chunked(columns.coerceAtLeast(1))

/**
 * 页头横幅：大封面 + 标题 + 元信息 + 操作组。
 *
 * 自带 `padding(horizontal = 16.dp)`（布局铁律：外层 Column 不加水平 padding，
 * 每个组件自己负责水平留白）。
 */
@Composable
internal fun PageHero(
    coverUrl: String?,
    title: String,
    meta: String,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val c = KugouTheme.colors
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CoverBox(coverUrl, 86, 8, label = title)
        Column(Modifier.weight(1f)) {
            Text3(
                text = title,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text3(
                text = meta,
                color = c.muted,
                modifier = Modifier.padding(top = 3.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                Modifier.padding(top = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = actions,
            )
        }
    }
}

/**
 * 顶部 Tab 分段 + 滑动下划线。
 *
 * 下划线是一条 2dp 的 accent 横条，`animateFloatAsState` 同时插值
 * left 与 width（LS 的做法）；未选中项 muted，选中项 text。
 */
@Composable
internal fun SlidingTabBar(
    tabs: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: androidx.compose.ui.unit.Dp = 16.dp,
) {
    val c = KugouTheme.colors
    val gap = 16.dp
    val density = LocalDensity.current
    val gapPx = with(density) { gap.toPx() }
    var widths by remember(tabs) { mutableStateOf(List(tabs.size) { 0f }) }

    val safeSelected = selected.coerceIn(0, (tabs.size - 1).coerceAtLeast(0))
    fun targetLeft(): Float {
        var x = 0f
        for (i in 0 until safeSelected) x += widths.getOrElse(i) { 0f } + gapPx
        return x
    }
    val left by animateFloatAsState(
        targetValue = targetLeft(),
        animationSpec = tween(180),
        label = "tabLeft",
    )
    val width by animateFloatAsState(
        targetValue = widths.getOrElse(safeSelected) { 0f },
        animationSpec = tween(180),
        label = "tabWidth",
    )

    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding)
            .drawBehind {
                if (width > 1f) {
                    drawRect(
                        color = c.accent,
                        topLeft = Offset(left, size.height - 2.dp.toPx()),
                        size = Size(width, 2.dp.toPx()),
                    )
                }
            },
        horizontalArrangement = Arrangement.spacedBy(gap),
    ) {
        tabs.forEachIndexed { i, label ->
            // ⚠️ 两个真机踩过的坑，改之前先看注释：
            // 1. clickable 必须在 padding **之后**，否则点击区只有文字那 ~18px
            // 2. 外层**不能**加 horizontalScroll —— 滚动手势会拦掉点击，
            //    Tab 一个都点不动（日志证实 onSelect 从不触发）。
            //    Tab 数量本来就不多（≤6），用 weight 平分即可，不需要滚动。
            Text3(
                text = label,
                color = if (i == safeSelected) c.text else c.muted,
                modifier = Modifier
                    .weight(1f)
                    .onSizeChanged { sz ->
                        widths = widths.toMutableList().also { it[i] = sz.width.toFloat() }
                    }
                    .padding(horizontal = 4.dp, vertical = 9.dp)
                    .clickable { onSelect(i) },
                maxLines = 1,
            )
        }
    }
}

/**
 * 密集表格行：# / 封面 / 标题+歌手 / 专辑 / 时长。
 *
 * - [showAlbum]：页面按内容宽度传入（`maxWidth >= TABLE_ALBUM_MIN_WIDTH_DP`）
 * - 悬停：指针进入铺 `colors.hover`，离开恢复
 * - 歌手名/专辑名可通过 [cells] 单独可点（下划线语义用 text 色，不用 accent）
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun DataTableRow(
    index: String,
    coverUrl: String?,
    title: String,
    subtitle: String,
    album: String?,
    duration: String,
    showAlbum: Boolean = true,
    onRowClick: () -> Unit,
    modifier: Modifier = Modifier,
    cells: DataTableCells = DataTableCells(),
    /** 行尾小标签，如「无版权」；null 表示不显示。 */
    badge: String? = null,
    /**
     * 传入时在行尾显示收藏按钮（N11）。
     *
     * 早期收藏按钮只存在于 `SongRow`，而 `SongRow` **全项目没有调用点** ——
     * 等于「收藏」这个功能在界面上完全不可达（旧状态表却把它记为已修）。
     * 现在挂到实际在用的 [DataTableRow] 上。
     *
     * 查询走 [KugouApi.isFavorite] 的缓存，不会每行拉一遍整张「我喜欢」。
     */
    favorite: Song? = null,
    /**
     * 传入时在行尾显示「榜」入口，点击打开歌曲成绩单弹层（SDD T6，/song/ranking）。
     * 默认 null：与 [favorite] 同款可选参数模式，所有现有调用点零改动。
     * 弹层本体见 [SongRankingSheet]；DetailPage 的接线由 lead 统一提交。
     */
    onRanking: (() -> Unit)? = null,
    /**
     * 传入时该行支持右键 →「播放 MV」。
     *
     * 与 [favorite] / [onRanking] 同为可选参数，现有调用点零改动。
     * 菜单项**只在调用方确认这首歌有 MV 时**才传（由调用方负责查询），
     * 所以这里不做「有没有 MV」的判断 —— 那是 [MvApi] 的职责，且要触网，
     * 不能在每行组合时同步查。
     */
    onMv: (() -> Unit)? = null,
    /** 传入时该行右键菜单多一项「查看评论」（T-E，MD3 适配）。默认 null，现有调用点零改动。 */
    onComments: (() -> Unit)? = null,
) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    // G16：列表自动标注——显式 badge（如 DetailPage 的点击探测回填）优先；
    // 否则按声明字段（payType/mediaPrivilege/displayFlag）+ 已知探测结果合成，
    // 零网络请求。media_privilege 与实际可播性无相关性（Models.playabilityOf
    // 反证），所以声明受限只标弱提示「受限」，不标死「无版权」；点击后
    // probePlayability 回写 probed，effectiveBadge 自动升级/降级修正。
    // 右键菜单是否展开（只有传了 onMv / onComments 的行才会用到）
    var menuOpen by remember { mutableStateOf(false) }
    // MV 可用性：列表项自带 mvHash 时立即可用；悬停 120ms 静默预取，右键展开时即时显示「播放 MV」
    var mvAvailable by remember(favorite?.albumAudioId, favorite?.mvHash, favorite?.hash) {
        mutableStateOf(favorite?.let { MvApi.hasCachedMv(it) } == true)
    }
    LaunchedEffect(hovered, favorite?.albumAudioId, favorite?.mvHash, favorite?.hash) {
        if (hovered && onMv != null && favorite != null && !mvAvailable && MvApi.hasCachedMv(favorite) == null) {
            kotlinx.coroutines.delay(120)
            MvApi.prefetchInfo(favorite) { info ->
                mvAvailable = info != null
            }
        }
    }
    LaunchedEffect(menuOpen, favorite?.albumAudioId, favorite?.mvHash, favorite?.hash) {
        if (menuOpen && onMv != null && favorite != null) {
            val cached = MvApi.hasCachedMv(favorite)
            if (cached != null) {
                mvAvailable = cached
            } else {
                MvApi.prefetchInfo(favorite) { info ->
                    mvAvailable = info != null
                }
            }
        }
    }

    val resolvedBadge = badge ?: favorite?.let { song ->
        BadgePolicy.badgeText(
            BadgePolicy.effectiveBadge(
                BadgePolicy.badgeOf(song.payType, song.mediaPrivilege, song.displayFlag),
                song.probed,
            ),
        )
    }
    val isPlayingRow = NowPlayingUiState.matches(favorite)
    val rowShape = RoundedCornerShape(12.dp)
    val rowBg = when {
        isPlayingRow -> c.accent.copy(alpha = if (c.isDark) 0.14f else 0.10f)
        hovered -> if (c.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.045f)
        else -> Color.Transparent
    }
    val rowBorder = if (isPlayingRow) c.accent.copy(alpha = 0.30f) else Color.Transparent
    val coverBorder = if (c.isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.07f)

    Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 1.dp)) {
    Row(
        modifier
            .fillMaxWidth()
            .height(TABLE_ROW_HEIGHT_DP.dp)
            .clip(rowShape)
            .background(rowBg)
            .border(if (isPlayingRow) 0.8.dp else 0.dp, rowBorder, rowShape)
            .songRowGestures(
                song = favorite,
                onPlayList = onRowClick,
                onOpenMenu = { menuOpen = true },
                onMv = onMv,
                onHoverChanged = { hovered = it },
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 左侧序号槽：正在播放显示动态律动条，悬停切播放三角，静息居中显示序号
        Box(
            modifier = Modifier.width(26.dp),
            contentAlignment = Alignment.Center,
        ) {
            when {
                isPlayingRow -> MiniPlayingEq(c.accent)
                hovered -> KugouIcon(GameIcons.Play, size = 13.dp, tint = c.accent)
                else -> BasicText(
                    text = index,
                    style = TextStyle(
                        color = c.faint,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 1,
                )
            }
        }

        // 封面：8dp 圆角 + 极细描边 + 悬停半透明播放浮层
        Box(
            modifier = Modifier
                .size(TABLE_COVER_DP.dp)
                .clip(RoundedCornerShape(8.dp))
                .border(0.6.dp, coverBorder, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            CoverBox(coverUrl, TABLE_COVER_DP, 8, label = "$title - $subtitle")
            if (hovered) {
                Box(
                    modifier = Modifier
                        .size(TABLE_COVER_DP.dp)
                        .background(Color.Black.copy(alpha = 0.42f)),
                    contentAlignment = Alignment.Center,
                ) {
                    KugouIcon(GameIcons.Play, size = 17.dp, tint = Color.White)
                }
            }
        }

        // 标题 + 歌手：宽屏按 1.55 : 1 与专辑列自适应分配，不再中间大片留白
        Column(
            modifier = Modifier.weight(1.55f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BasicText(
                    text = title,
                    style = TextStyle(
                        color = if (isPlayingRow) c.accent else c.text,
                        fontSize = 14.sp,
                        fontWeight = if (isPlayingRow) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // 无版权 / 受限小标签紧贴标题右侧，不挤占专辑列与收藏按钮的垂直对齐
                if (resolvedBadge != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (c.isDark) Color.White.copy(alpha = 0.09f) else Color.Black.copy(alpha = 0.06f))
                            .border(0.6.dp, if (c.isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.10f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = resolvedBadge,
                            style = TextStyle(
                                color = c.muted,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }
            val resolvedArtists = cells.artists.ifEmpty { favorite?.artists.orEmpty() }
            val resolvedArtistClick: ((ArtistRef) -> Unit)? = cells.onArtistRef
                ?: if (resolvedArtists.any { it.id.isNotBlank() }) {
                    { ref -> PageNav.openArtist(ref.id, ref.name) }
                } else null
            ArtistLinksText(
                artists = resolvedArtists,
                fallbackText = subtitle,
                color = c.muted,
                hoverColor = c.text,
                fontSize = 12.sp,
                onArtistClick = resolvedArtistClick,
                fallbackClick = cells.onArtist,
            )
        }

        // 专辑列：自适应比例，宽屏完整展示专辑名不再被 110dp 截断
        if (showAlbum) {
            BasicText(
                text = album.orEmpty(),
                style = TextStyle(
                    color = if (hovered && cells.onAlbum != null) c.text.copy(alpha = 0.82f) else c.muted,
                    fontSize = 12.5.sp,
                ),
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp)
                    .then(
                        if (cells.onAlbum != null) {
                            Modifier.clickable { cells.onAlbum.invoke(album.orEmpty()) }
                        } else {
                            Modifier
                        },
                    ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // 右侧操作区：收藏 + 成绩单 + 悬停更多「•••」按钮 + 右对齐时长
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (favorite != null) FavoriteButton(favorite)
            if (onRanking != null) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable { onRanking.invoke() },
                    contentAlignment = Alignment.Center,
                ) {
                    KugouIcon(GameIcons.Chart, size = 14.dp, tint = if (hovered) c.text else c.faint)
                }
            }
            // 悬停显示的「•••」快捷入口，左键直接打开与右键一致的功能菜单（MV / 评论 / 歌手 / 专辑）
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(if (hovered || menuOpen) (if (c.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f)) else Color.Transparent)
                    .clickable { menuOpen = true },
                contentAlignment = Alignment.Center,
            ) {
                if (hovered || menuOpen) {
                    BasicText(
                        text = "•••",
                        style = TextStyle(
                            color = c.muted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                        ),
                    )
                }
            }
            BasicText(
                text = duration,
                style = TextStyle(
                    color = if (isPlayingRow) c.accent else c.muted,
                    fontSize = 12.5.sp,
                    textAlign = TextAlign.End,
                ),
                modifier = Modifier.width(42.dp),
                maxLines = 1,
            )
        }
    }

    // 原生 SaltUI 3.1.0 右键菜单（材质、圆角、阴影、动画与宿主一致）。
    SaltPopupMenu(
        expanded = menuOpen,
        onDismissRequest = { menuOpen = false },
    ) {
        SaltPopupMenuItem(
            text = "立即播放",
            icon = GameIcons.Play,
            onClick = {
                menuOpen = false
                onRowClick()
            },
        )
        if (favorite != null) {
            SaltPopupMenuItem(
                text = "下一首播放",
                icon = GameIcons.Next,
                onClick = {
                    menuOpen = false
                    enqueueRowSong(favorite, RowEnqueueMode.NextOnly)
                },
            )
            SaltPopupMenuItem(
                text = "插入下一首并切换",
                icon = GameIcons.Play,
                onClick = {
                    menuOpen = false
                    enqueueRowSong(favorite, RowEnqueueMode.NextAndPlay)
                },
            )
        }
        if (onMv != null && mvAvailable) {
            SaltPopupMenuItem(
                text = "播放 MV",
                icon = GameIcons.Mv,
                onClick = {
                    menuOpen = false
                    onMv.invoke()
                },
            )
        }
        if (onComments != null) {
            SaltPopupMenuItem(
                text = "查看评论",
                icon = GameIcons.Comment,
                onClick = {
                    menuOpen = false
                    onComments.invoke()
                },
            )
        }
        if (onRanking != null) {
            SaltPopupMenuItem(
                text = "查看成绩单",
                icon = GameIcons.Chart,
                onClick = {
                    menuOpen = false
                    onRanking.invoke()
                },
            )
        }
        if (cells.onArtist != null && subtitle.isNotBlank()) {
            SaltPopupMenuItem(
                text = "前往歌手",
                sub = subtitle,
                icon = GameIcons.User,
                onClick = {
                    menuOpen = false
                    cells.onArtist.invoke(subtitle)
                },
            )
        }
        if (cells.onAlbum != null && !album.isNullOrBlank()) {
            SaltPopupMenuItem(
                text = "前往专辑",
                sub = album,
                icon = GameIcons.Song,
                onClick = {
                    menuOpen = false
                    cells.onAlbum.invoke(album)
                },
            )
        }
        if (favorite != null && favorite.hash.isNotBlank()) {
            SaltPopupMenuItem(
                text = "屏蔽这首歌",
                icon = GameIcons.Trash,
                onClick = {
                    menuOpen = false
                    cn.spw.kugou.lite.sidecar.ApiExec.runInteractive(scope = "user:blacklist", onResult = { r ->
                        val res = r.getOrNull()
                        if (res != null && res.ok) {
                            cn.spw.kugou.lite.diag.Diag.info("[blacklist] 已屏蔽歌曲：${favorite.title}")
                            cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                                text = "已屏蔽「${favorite.title}」",
                                tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                            )
                        } else {
                            cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                                text = res?.message?.ifBlank { null } ?: "屏蔽失败，请稍后重试",
                                tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                            )
                        }
                    }) { cn.spw.kugou.lite.sidecar.BlacklistApi.addSong(favorite) }
                },
            )
        }
    }
    }
}

/**
 * 歌曲行右键「播放 MV」的接线助手。
 *
 * ## 为什么要有这个函数
 *
 * 「这一行要不要右键菜单」取决于**这首歌有没有 MV**，而那是一次网络查询。
 * 如果在每行组合时同步查，列表滚动会把边车打爆；而完全不查、一律给菜单，
 * 用户点开就会发现一半的歌没有 MV —— 与确认过的「没有就静默隐藏」相悖。
 *
 * 折中做法：
 *
 * 1. 组合时不查（[onMv] 直接给回调，菜单项永远存在）；
 * 2. 用户真的右键下去时，在执行动作前查一次，查不到就打一句日志、不跳页。
 *
 * 这样既没有预查询的性能问题，也不会把用户送进一个空页面。
 * 查询结果由 [MvApi] 自己缓存 10 分钟，同一首歌重复右键不会再打接口。
 */
internal fun requestMv(song: Song) {
    MvPromptState.request(song)
}

/**
 * 快捷入口磁贴：矢量图标 + 文字，悬停高亮。
 *
 * 在父 Row 里用 `Modifier.weight(1f)` 平分宽度（调用方负责）。
 *
 * @param icon 矢量图标（见 [KugouIcons]）；之前用 Unicode 字形（`♪ ☰ ☀ ▦ ↻ ⚙`），
 *             真机发现 `☀` 会被渲染成彩色 emoji、各字形粗细也不一致，故改为矢量。
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun EntryTile(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    Column(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .drawBehind { if (hovered) drawRect(c.hover) }
            .clickable { onClick() }
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        KugouIcon(vector = icon, size = 20.dp, tint = if (hovered) c.text else c.muted)
        Text3(
            text = label,
            color = if (hovered) c.text else c.muted,
            modifier = Modifier.padding(top = 4.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 封面网格卡：填满单元格宽度的方形封面 + 标题 + 副标题。
 *
 * 与 [CoverBox] 的区别：封面宽度跟随单元格（`fillMaxWidth().aspectRatio(1f)`），
 * 加载中/失败显示音符占位。供搜索页/歌单广场/我的音乐等封面网格共用。
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun CoverGridCard(
    coverUrl: String?,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    // 磁盘缓存按标题命名（歌单 / 专辑 / 歌手卡片；副标题一起带上便于区分）
    val bitmap = rememberCover(
        coverUrl?.replace("{size}", "300"),
        label = if (subtitle.isBlank()) title else "$title - $subtitle",
    )
    Column(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .drawBehind { if (hovered) drawRect(c.hover) }
            .clickable { onClick() }
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .padding(9.dp),
    ) {
        val shape = RoundedCornerShape(6.dp)
        androidx.compose.foundation.layout.Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .background(c.coverPlaceholder, shape),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                androidx.compose.foundation.Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(shape),
                )
            } else {
                Text3(text = "♪", color = c.faint)
            }
        }
        Text3(
            text = title,
            color = c.text,
            modifier = Modifier.padding(top = 7.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text3(
            text = subtitle,
            color = c.muted,
            modifier = Modifier.padding(top = 1.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 跨组件同步红心收藏状态（手势快捷收藏后让同行 FavoriteButton 立即刷新）。 */
internal object FavoriteUiSync {
    var version by mutableStateOf(0)
}

/** 曲目行手势识别的轻量状态容器（单行独立持有，避免高频重组分配）。 */
private class RowGestureTracker {
    var longPressJob: Job? = null
    var clickFlushJob: Job? = null
    var primaryPressed: Boolean = false
    var longPressFired: Boolean = false
    var pendingCount: Int = 0
    var pendingCtrl: Boolean = false
    var pressPos: Offset? = null

    fun cancelLongPress() {
        longPressJob?.cancel()
        longPressJob = null
    }

    fun resetClicks() {
        clickFlushJob?.cancel()
        clickFlushJob = null
        pendingCount = 0
    }

    fun cancelAll() {
        cancelLongPress()
        resetClicks()
        primaryPressed = false
        longPressFired = false
        pressPos = null
    }
}

/**
 * 统一曲目交互手势修饰符：供 [DataTableRow] 与主页小组件歌曲行（`SectionSongRow` / `RankedSongRow`）共用，
 * 让全站所有歌曲行一致遵守「设置 → 播放 → 曲目交互」中的键鼠自定义配置。
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.songRowGestures(
    song: Song?,
    onPlayList: () -> Unit,
    onOpenMenu: (() -> Unit)? = null,
    onMv: (() -> Unit)? = null,
    onHoverChanged: ((Boolean) -> Unit)? = null,
): Modifier {
    val gestureScope = rememberCoroutineScope()
    val gestureState = remember { RowGestureTracker() }
    DisposableEffect(Unit) {
        onDispose { gestureState.cancelAll() }
    }
    fun dispatch(action: Settings.RowAction) {
        when (action) {
            Settings.RowAction.NONE -> Unit
            Settings.RowAction.PLAY_LIST -> onPlayList()
            Settings.RowAction.INSERT_NEXT -> {
                if (song != null) enqueueRowSong(song, RowEnqueueMode.NextOnly) else onPlayList()
            }
            Settings.RowAction.INSERT_NEXT_AND_PLAY -> {
                if (song != null) enqueueRowSong(song, RowEnqueueMode.NextAndPlay) else onPlayList()
            }
            Settings.RowAction.APPEND_QUEUE -> {
                if (song != null) enqueueRowSong(song, RowEnqueueMode.QueueEnd) else onPlayList()
            }
            Settings.RowAction.TOGGLE_FAVORITE -> {
                if (song != null) toggleRowFavorite(song)
            }
            Settings.RowAction.OPEN_MENU -> onOpenMenu?.invoke()
            Settings.RowAction.PLAY_MV -> {
                if (onMv != null) {
                    onMv.invoke()
                } else {
                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                        text = "当前列表项不支持直接播放 MV",
                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                        autoDismissMs = 2000L,
                    )
                }
            }
        }
    }
    return this
        .pointerHoverIcon(PointerIcon.Hand)
        .onPointerEvent(PointerEventType.Enter) { onHoverChanged?.invoke(true) }
        .onPointerEvent(PointerEventType.Exit) {
            onHoverChanged?.invoke(false)
            gestureState.primaryPressed = false
            gestureState.pressPos = null
            gestureState.cancelLongPress()
        }
        .onPointerEvent(PointerEventType.Move) { event ->
            if (!gestureState.primaryPressed) return@onPointerEvent
            val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
            val start = gestureState.pressPos ?: return@onPointerEvent
            if (hypot((pos.x - start.x).toDouble(), (pos.y - start.y).toDouble()) > 10.0) {
                gestureState.primaryPressed = false
                gestureState.pressPos = null
                gestureState.cancelLongPress()
            }
        }
        .onPointerEvent(PointerEventType.Press) { event ->
            if (event.button == PointerButton.Secondary) {
                gestureState.cancelAll()
                onOpenMenu?.invoke()
                return@onPointerEvent
            }
            if (event.changes.any { it.isConsumed }) return@onPointerEvent
            if (event.button == PointerButton.Tertiary) {
                gestureState.cancelAll()
                dispatch(Settings.rowGestureAction(Settings.RowGesture.MIDDLE_CLICK))
                return@onPointerEvent
            }
            if (event.button == PointerButton.Primary) {
                val ctrl = event.keyboardModifiers.isCtrlPressed
                val shift = event.keyboardModifiers.isShiftPressed
                gestureState.primaryPressed = true
                gestureState.longPressFired = false
                gestureState.pressPos = event.changes.firstOrNull()?.position
                gestureState.cancelLongPress()
                if (!ctrl && !shift && Settings.rowGestureAction(Settings.RowGesture.LONG_PRESS) != Settings.RowAction.NONE) {
                    gestureState.longPressJob = gestureScope.launch {
                        delay(480L)
                        gestureState.primaryPressed = false
                        gestureState.longPressFired = true
                        gestureState.resetClicks()
                        dispatch(Settings.rowGestureAction(Settings.RowGesture.LONG_PRESS))
                    }
                }
            }
        }
        .onPointerEvent(PointerEventType.Release) { event ->
            gestureState.cancelLongPress()
            if (event.button != PointerButton.Primary) return@onPointerEvent
            val wasPressedHere = gestureState.primaryPressed
            gestureState.primaryPressed = false
            gestureState.pressPos = null
            if (gestureState.longPressFired) {
                gestureState.longPressFired = false
                return@onPointerEvent
            }
            if (!wasPressedHere) return@onPointerEvent
            if (event.changes.any { it.isConsumed }) return@onPointerEvent
            val ctrl = event.keyboardModifiers.isCtrlPressed
            val shift = event.keyboardModifiers.isShiftPressed
            if (shift && !ctrl) {
                gestureState.resetClicks()
                dispatch(Settings.rowGestureAction(Settings.RowGesture.SHIFT_CLICK))
                return@onPointerEvent
            }
            if (ctrl != gestureState.pendingCtrl) {
                gestureState.resetClicks()
            }
            gestureState.pendingCtrl = ctrl
            gestureState.pendingCount += 1
            gestureState.clickFlushJob?.cancel()
            if (ctrl) {
                val hasDouble = Settings.rowGestureAction(Settings.RowGesture.CTRL_DOUBLE_CLICK) != Settings.RowAction.NONE
                if (!hasDouble) {
                    gestureState.resetClicks()
                    dispatch(Settings.rowGestureAction(Settings.RowGesture.CTRL_CLICK))
                } else if (gestureState.pendingCount >= 2) {
                    gestureState.resetClicks()
                    dispatch(Settings.rowGestureAction(Settings.RowGesture.CTRL_DOUBLE_CLICK))
                } else {
                    gestureState.clickFlushJob = gestureScope.launch {
                        delay(240L)
                        gestureState.resetClicks()
                        dispatch(Settings.rowGestureAction(Settings.RowGesture.CTRL_CLICK))
                    }
                }
            } else {
                val hasDouble = Settings.rowGestureAction(Settings.RowGesture.DOUBLE_CLICK) != Settings.RowAction.NONE
                val hasTriple = Settings.rowGestureAction(Settings.RowGesture.TRIPLE_CLICK) != Settings.RowAction.NONE
                when {
                    gestureState.pendingCount == 1 && !hasDouble && !hasTriple -> {
                        gestureState.resetClicks()
                        dispatch(Settings.rowGestureAction(Settings.RowGesture.SINGLE_CLICK))
                    }
                    gestureState.pendingCount == 2 && !hasTriple -> {
                        gestureState.resetClicks()
                        dispatch(Settings.rowGestureAction(Settings.RowGesture.DOUBLE_CLICK))
                    }
                    gestureState.pendingCount >= 3 -> {
                        gestureState.resetClicks()
                        dispatch(Settings.rowGestureAction(Settings.RowGesture.TRIPLE_CLICK))
                    }
                    else -> {
                        val snap = gestureState.pendingCount
                        gestureState.clickFlushJob = gestureScope.launch {
                            delay(240L)
                            gestureState.resetClicks()
                            val g = if (snap == 1) Settings.RowGesture.SINGLE_CLICK else Settings.RowGesture.DOUBLE_CLICK
                            dispatch(Settings.rowGestureAction(g))
                        }
                    }
                }
            }
        }
}

internal enum class RowEnqueueMode { NextOnly, NextAndPlay, QueueEnd }

/**
 * 统一处理「仅插入下一首 / 插入下一首并切换 / 添加到队尾」及 20028 风控浮层反馈。
 *
 * 成功时不重复弹出插件浮层（宿主自身已弹出绿色「当前播放后 / 播放列表末尾」提示），
 * 避免双弹窗叠压；仅在失败/风控/登录失效时弹出插件浮层。
 */
internal fun enqueueRowSong(target: Song, mode: RowEnqueueMode) {
    val failPrefix = when (mode) {
        RowEnqueueMode.NextOnly -> "无法加入下一首"
        RowEnqueueMode.NextAndPlay -> "无法插播切换"
        RowEnqueueMode.QueueEnd -> "无法添加到队尾"
    }
    cn.spw.kugou.lite.sidecar.ApiExec.runInteractive(
        scope = "play:enqueue",
        interruptBackground = (mode == RowEnqueueMode.NextAndPlay),
        onResult = { res ->
        val ok = res.getOrDefault(false)
        if (ok) {
            cn.spw.kugou.lite.host.PlaybackNoticeBar.clear()
        } else {
            val reason = cn.spw.kugou.lite.sidecar.KugouApi.lastError ?: "队列不可用或无播放地址"
            when (classifyPlayFailure(reason)) {
                PlayFailureKind.RiskControl -> {
                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                        text = "触发酷狗安全验证（20028），验证后可操作「${target.title}」",
                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                        actionLabel = "立即验证",
                        onAction = {
                            SecurityVerifyState.open(
                                eventId = cn.spw.kugou.lite.sidecar.KugouApi.lastRiskEventId,
                                songTitle = target.title,
                            )
                        },
                    )
                }
                PlayFailureKind.LoginExpired -> {
                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                        text = "登录已失效，请重新登录",
                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Accent,
                        actionLabel = "去登录",
                        onAction = { PageNav.go(KugouLiteTab.Login) },
                    )
                }
                else -> {
                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                        text = "$failPrefix「${target.title}」：$reason",
                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                    )
                }
            }
        }
    }) {
        when (mode) {
            RowEnqueueMode.NextOnly -> cn.spw.kugou.lite.host.PlaybackBridge.enqueuePlayNext(target) { s ->
                cn.spw.kugou.lite.sidecar.KugouApi.streamUrl(s)
            }
            RowEnqueueMode.NextAndPlay -> cn.spw.kugou.lite.host.PlaybackBridge.enqueuePlayNextAndPlay(target) { s ->
                cn.spw.kugou.lite.sidecar.KugouApi.streamUrl(s)
            }
            RowEnqueueMode.QueueEnd -> cn.spw.kugou.lite.host.PlaybackBridge.enqueueToQueueEnd(target) { s ->
                cn.spw.kugou.lite.sidecar.KugouApi.streamUrl(s)
            }
        }
    }
}

/** 曲目交互触发的「收藏 / 取消收藏」快捷动作。 */
private fun toggleRowFavorite(target: Song) {
    if (!cn.spw.kugou.lite.sidecar.AuthStore.isLoggedIn) {
        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
            text = "收藏歌曲需要先登录酷狗账号",
            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Accent,
            actionLabel = "去登录",
            onAction = { PageNav.go(KugouLiteTab.Login) },
        )
        return
    }
    cn.spw.kugou.lite.sidecar.ApiExec.runInteractive(scope = "user:favorite", onResult = { res ->
        val nextFav = res.getOrNull()
        if (nextFav != null) {
            FavoriteUiSync.version += 1
            cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                text = if (nextFav) "已收藏到「我喜欢」：${target.title}" else "已取消收藏：${target.title}",
                tone = cn.spw.kugou.lite.host.MiniNoticeTone.Accent,
                autoDismissMs = 2400L,
            )
        } else {
            val reason = cn.spw.kugou.lite.sidecar.KugouApi.lastError ?: "操作失败"
            cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                text = "收藏操作失败：$reason",
                tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
            )
        }
    }) {
        val currentlyFav = runCatching { cn.spw.kugou.lite.sidecar.KugouApi.isFavorite(target) }.getOrDefault(false)
        val ok = if (currentlyFav) {
            cn.spw.kugou.lite.sidecar.KugouApi.removeFromFavorites(target)
        } else {
            cn.spw.kugou.lite.sidecar.KugouApi.addToFavorites(target)
        }
        if (ok) !currentlyFav else null
    }
}

/**
 * 专辑 / 歌单详情页共用的「收藏 / 取消收藏」异步流。
 *
 * 统一登录校验、12 秒超时、结果提示条与 busy 状态收尾，避免详情页各复制一份 70 行样板。
 */
internal fun launchToggleCollection(
    scope: kotlinx.coroutines.CoroutineScope,
    kindLabel: String,
    itemTitle: String,
    wantUncollect: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onUncollect: () -> Boolean,
    onCollect: () -> String?,
    onStateChange: (collected: Boolean, listId: String) -> Unit,
) {
    if (!cn.spw.kugou.lite.sidecar.AuthStore.isLoggedIn) {
        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
            text = "请先登录后再收藏$kindLabel",
            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
        )
        return
    }
    onBusyChange(true)
    scope.launch {
        try {
            val outcome = kotlinx.coroutines.withTimeoutOrNull(12_000L) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        if (wantUncollect) {
                            if (onUncollect()) "OK" else null
                        } else {
                            onCollect()
                        }
                    }
                }
            }
            when {
                outcome == null -> cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                    text = if (wantUncollect) "取消收藏超时，请稍后重试" else "收藏${kindLabel}超时，请稍后重试",
                    tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                )
                wantUncollect -> if (outcome.getOrNull() == "OK") {
                    onStateChange(false, "")
                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                        text = "已取消收藏${kindLabel}「$itemTitle」",
                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                    )
                } else {
                    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                        text = "取消收藏失败，请稍后重试",
                        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                    )
                }
                else -> {
                    val newListId = outcome.getOrNull()
                    if (newListId != null) {
                        onStateChange(true, newListId)
                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                            text = "已收藏${kindLabel}「$itemTitle」",
                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                        )
                    } else {
                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                            text = "收藏${kindLabel}失败，请稍后重试",
                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                        )
                    }
                }
            }
        } finally {
            onBusyChange(false)
        }
    }
}



