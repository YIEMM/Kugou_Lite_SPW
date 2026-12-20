package cn.spw.kugou.lite.ui

import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.MvApi
import androidx.compose.ui.input.pointer.onPointerEvent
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
internal const val TABLE_ROW_HEIGHT_DP = 65

/** 表格行大封面尺寸（dp）。 */
internal const val TABLE_COVER_DP = 48

/** 表格行的可点单元（歌手名/专辑名单独可跳转时由页面传入）。 */
internal data class DataTableCells(
    val onArtist: ((String) -> Unit)? = null,
    val onAlbum: ((String) -> Unit)? = null,
)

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
            .padding(horizontal = 16.dp)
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

    val resolvedBadge = badge ?: favorite?.let { song ->
        BadgePolicy.badgeText(
            BadgePolicy.effectiveBadge(
                BadgePolicy.badgeOf(song.payType, song.mediaPrivilege, song.displayFlag),
                song.probed,
            ),
        )
    }
    Box {
    Row(
        modifier
            .fillMaxWidth()
            .height(TABLE_ROW_HEIGHT_DP.dp)
            .drawBehind { if (hovered) drawRect(c.hover) }
            .clickable { onRowClick() }
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            // 右键：只有调用方声明了 onMv 或 onComments 才拦截。
            //
            // 宿主没有 ContextMenu 扩展点（SaltUi 未暴露右键菜单包装），
            // 所以插件自绘 Popup。这里只负责「识别右键并打开菜单」，
            // 菜单内容由本组件在下方 Popup 里渲染。
            .onPointerEvent(PointerEventType.Press) { event ->
                if ((onMv != null || onComments != null) && event.button == PointerButton.Secondary) {
                    menuOpen = true
                }
            }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text3(text = index, color = c.faint, modifier = Modifier.width(24.dp), maxLines = 1)
        CoverBox(coverUrl, TABLE_COVER_DP, 4, label = "$title - $subtitle")
        Column(Modifier.weight(1f)) {
            Text3(
                text = title,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text3(
                text = subtitle,
                color = c.muted,
                modifier = Modifier
                    .padding(top = 1.dp)
                    // 行内可点单元（歌手名）：Compose 中子级 pointerInput 先于
                    // 父级 clickable 取得事件，所以点歌手名会进歌手页、点别处才播放。
                    // 注意点击区域只有这一行文字（约 14px 高），要点准。
                    .then(
                        if (cells.onArtist != null) {
                            Modifier.clickable { cells.onArtist.invoke(subtitle) }
                        } else {
                            Modifier
                        },
                    ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (showAlbum) {
            Text3(
                text = album.orEmpty(),
                color = c.muted,
                modifier = Modifier
                    .width(110.dp)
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
        // 无版权小标签（用户需求：无版权歌曲后面标注出来）
        if (resolvedBadge != null) {
            Box(
                Modifier
                    .padding(end = 6.dp)
                    .background(c.subtle, androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text3(text = resolvedBadge, color = c.faint, maxLines = 1)
            }
        }
        // 收藏按钮（N11）：只有传了 favorite 的行才显示
        if (favorite != null) FavoriteButton(favorite)
        // 成绩单入口（T6）：只有传了 onRanking 的行才显示
        if (onRanking != null) {
            Text3(
                text = "榜",
                color = c.faint,
                modifier = Modifier
                    .padding(end = 6.dp)
                    .clickable { onRanking.invoke() },
                maxLines = 1,
            )
        }
        Text3(
            text = duration,
            color = c.muted,
            modifier = Modifier.width(44.dp),
            maxLines = 1,
        )
    }

    // 右键菜单（只有传了 onMv 的行才有）
    //
    // 为什么不用 Material3 的 DropdownMenu：本插件**没有** material3 依赖
    // （只用 compose foundation + 宿主 SaltUI），引入它会在宿主类路径上
    // 多一份 Material 主题，与宿主外观冲突。所以用基础 Popup 自绘，
    // 配色全部走 [KugouColors]，与菜单外的界面同一套色。
    if ((onMv != null || onComments != null) && menuOpen) {
        Popup(
            popupPositionProvider = remember {
                object : PopupPositionProvider {
                    override fun calculatePosition(
                        anchorBounds: IntRect,
                        windowSize: IntSize,
                        layoutDirection: LayoutDirection,
                        popupContentSize: IntSize,
                    ): IntOffset {
                        // 贴在行左下方；下方放不下时翻到上方
                        val below = anchorBounds.bottom + 4
                        val top = if (below + popupContentSize.height <= windowSize.height) {
                            below
                        } else {
                            (anchorBounds.top - popupContentSize.height - 4).coerceAtLeast(0)
                        }
                        return IntOffset(anchorBounds.left + 48, top)
                    }
                }
            },
            onDismissRequest = { menuOpen = false },
            properties = PopupProperties(focusable = true),
        ) {
            Column(
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.cardBackground)
                    .width(120.dp)
                    .padding(vertical = 4.dp),
            ) {
                if (onMv != null) {
                    Text3(
                        text = "播放 MV",
                        color = c.text,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                menuOpen = false
                                onMv.invoke()
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
                // 「查看评论」：菜单项恒显示（任何歌都有评论区），弹层内自带加载失败/空态。
                if (onComments != null) {
                    Text3(
                        text = "查看评论",
                        color = c.text,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                menuOpen = false
                                onComments.invoke()
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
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
    if (!MvApi.hasMvFor(song)) {
        Diag.info("[mv] 「${song.title}」没有可播放的 MV，静默忽略（确认卡：无 MV 不显示、不跳转）")
        return
    }
    PageNav.openMv(song)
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

