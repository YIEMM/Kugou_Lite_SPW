@file:OptIn(com.moriafly.salt.ui.UnstableSaltUiApi::class)

package cn.spw.kugou.lite.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import cn.spw.kugou.lite.sidecar.DiscoverConfig
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.material.GlassSource
import com.moriafly.salt.ui.material.glass

/**
 * 发现页就地编辑状态与悬浮抽屉组件：
 * - 点击发现页右侧悬浮栏「编辑」直接进入页面内编辑态；
 * - 每张可见卡片左上角显示「×」隐藏按钮，长按卡片可拖拽与其他卡片交换位置；
 * - 右侧悬浮栏切换为「展开/收起隐藏组件」与「完成」按钮；
 * - 隐藏的组件收纳在右侧毛玻璃浮层中，点击即可一键添加回发现页。
 */

/** 区块 id → 中文名。 */
internal val DISCOVER_SECTION_LABELS = mapOf(
    "fm" to "私人 FM",
    "daily" to "每日推荐",
    "discover" to "刷歌推荐",
    "newSongs" to "新歌速递",
    "newAlbums" to "新碟上架",
    "recentHistory" to "最近播放",
    "listenTop" to "本周听歌榜",
    "squarePlaylists" to "精选歌单",
    "ranks" to "热门榜单",
    "audiobooks" to "有声书推荐",
    "quickShortcuts" to "快捷入口",
    "recentPlaylists" to "历史播放歌单",
    "myPlaylists" to "我的歌单",
    "cacheStatus" to "缓存与音质",
)

/** 区块 id → 简短说明（用于隐藏组件抽屉展示）。 */
private val DISCOVER_SECTION_DESCS = mapOf(
    "fm" to "动态声波随心听与电台切档",
    "daily" to "按听歌口味每日更新的推荐歌单",
    "discover" to "无限换一批的猜你喜欢歌曲流",
    "newSongs" to "近期发行的新歌速递精选",
    "newAlbums" to "近期上架的热门数字专辑",
    "recentHistory" to "快速续播最近听过的歌曲记录",
    "listenTop" to "近一周循环最多的个人听歌排行",
    "squarePlaylists" to "歌单广场精选的热门主题歌单",
    "ranks" to "酷狗全站飙升榜与热门风向标",
    "audiobooks" to "每日精选有声书与长音频电台",
    "quickShortcuts" to "听歌识曲、拼接墙、签到等一键直达",
    "recentPlaylists" to "快速回到最近播放过的歌单（支持悬停一键播）",
    "myPlaylists" to "把自己的歌单与我喜欢摆上发现页桌面",
    "cacheStatus" to "查看本地音频缓存占用、音质档位与快捷清理",
)

/** 发现页内联编辑共享状态（跨发现页正文与外层悬浮抽屉同步）。 */
object DiscoverEditState {
    var editing by mutableStateOf(false)
    var drawerExpanded by mutableStateOf(false)
    var config by mutableStateOf(DiscoverConfig.load())

    fun reloadFromDisk() {
        config = DiscoverConfig.load()
    }

    fun apply(next: DiscoverConfig.Config) {
        config = next
        DiscoverConfig.save(next)
    }

    fun enter(expandDrawer: Boolean = false) {
        reloadFromDisk()
        editing = true
        drawerExpanded = expandDrawer
    }

    fun exit() {
        editing = false
        drawerExpanded = false
    }

    fun toggleDrawer() {
        drawerExpanded = !drawerExpanded
    }

    fun hideSection(id: String) {
        apply(config.copy(hidden = config.hidden + id))
    }

    fun showSection(id: String) {
        apply(config.copy(hidden = config.hidden - id))
    }

    /** 拖拽落位后交换两张卡片在配置中的顺序。 */
    fun swapSections(fromId: String, toId: String) {
        if (fromId == toId) return
        val next = config.order.toMutableList()
        val fromIdx = next.indexOf(fromId)
        val toIdx = next.indexOf(toId)
        if (fromIdx < 0 || toIdx < 0) return
        next[fromIdx] = toId
        next[toIdx] = fromId
        apply(config.copy(order = next))
    }

    /** 将指定卡片直接插入到目标卡片之后（用于拖进多栏行右侧空位补洞）。 */
    fun moveSectionAfter(fromId: String, afterId: String) {
        if (fromId == afterId) return
        val next = config.order.toMutableList()
        if (!next.remove(fromId)) return
        val afterIdx = next.indexOf(afterId)
        if (afterIdx < 0) return
        next.add(afterIdx + 1, fromId)
        apply(config.copy(order = next))
    }

    /** 将指定卡片移动到二维 Bento 网格的任意 `(targetCol, targetRow)` 格子并按栏数持久化。 */
    fun moveGridItem(
        id: String,
        targetCol: Int,
        targetRow: Int,
        pageColumns: Int,
    ) {
        val packed = bentoAutoPack(
            ids = config.visible,
            pageColumns = pageColumns,
            existing = config.gridLayoutFor(pageColumns),
            sizeOf = { config.sizeOf(it) },
        )
        val gridCols = bentoGridColumns(pageColumns)
        val resolved = bentoResolveMove(packed, id, targetCol, targetRow, gridCols)
        apply(config.withGridLayout(pageColumns, resolved))
    }

    /** 调整指定卡片在二维 Bento 网格中的占用格数 `(newW, newH)` 并自动避让冲突。 */
    fun resizeGridItem(
        id: String,
        newW: Int,
        newH: Int,
        pageColumns: Int,
    ) {
        val packed = bentoAutoPack(
            ids = config.visible,
            pageColumns = pageColumns,
            existing = config.gridLayoutFor(pageColumns),
            sizeOf = { config.sizeOf(it) },
        )
        val gridCols = bentoGridColumns(pageColumns)
        val resolved = bentoResolveResize(packed, id, newW, newH, gridCols)
        apply(config.withGridLayout(pageColumns, resolved))
    }

    fun setCardSize(id: String, size: DiscoverConfig.CardSize) {
        apply(config.withSize(id, size))
    }

    fun setColumns(columns: Int) {
        apply(config.copy(columns = columns.coerceIn(0, 4)))
    }

    fun setCardCornerDp(cornerDp: Int) {
        apply(
            config.copy(
                cardCornerDp = cornerDp.coerceIn(
                    DiscoverConfig.MIN_CARD_CORNER_DP,
                    DiscoverConfig.MAX_CARD_CORNER_DP,
                ),
            ),
        )
    }

    /** 热重载本地 `widgets/` 目录下的自定义小组件并同步进当前布局配置。 */
    fun reloadCustomWidgets(): Int {
        val count = cn.spw.kugou.lite.sidecar.CustomWidgetStore.reload()
        apply(DiscoverConfig.syncCustomWidgets(config))
        return count
    }

    fun resetDefault() {
        apply(DiscoverConfig.firstRunDefault())
    }
}

/** 右侧悬浮栏：展开/收起隐藏组件面板图标（两层堆叠组件卡片）。 */
internal val DiscoverDrawerToggleIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "DiscoverDrawerToggle",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser().parsePathString("M4 6a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v4a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6z").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 1.9f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).addPath(
        pathData = PathParser().parsePathString("M14 6a2 2 0 0 1 2-2h2a2 2 0 0 1 2 2v4a2 2 0 0 1-2 2h-2a2 2 0 0 1-2-2V6z").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 1.9f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).addPath(
        pathData = PathParser().parsePathString("M4 16a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-2z").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 1.9f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).addPath(
        pathData = PathParser().parsePathString("M17 14v6M14 17h6").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 2.0f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
}

private val CloseBadgeIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "DiscoverCloseBadge",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser().parsePathString("M7 7l10 10M17 7L7 17").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 2.4f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
}

private val PlusIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "DiscoverAddPlus",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser().parsePathString("M12 5v14M5 12h14").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 2.2f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
}

private val ChevronUpIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "DiscoverChevronUp",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser().parsePathString("M6 15l6-6 6 6").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 2.0f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
}

private val ChevronDownIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "DiscoverChevronDown",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser().parsePathString("M6 9l6 6 6-6").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 2.0f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
}

/**
 * 发现页卡片编辑包装层：
 * - 非编辑态完全透明透传；
 * - 编辑态下拦截卡片内部点击、显示左上角「×」隐藏角标，支持长按拖拽与其他卡片换位。
 */
@Composable
internal fun EditableDiscoverCard(
    id: String,
    editing: Boolean,
    isDragging: Boolean,
    isResizing: Boolean,
    dragOffset: Offset,
    horizontalInset: Dp = 0.dp,
    cornerRadius: Dp = 8.dp,
    cardSize: DiscoverConfig.CardSize = DiscoverConfig.CardSize.Standard,
    resizable: Boolean = false,
    onCoordsChanged: (LayoutCoordinates) -> Unit,
    onCloseCoordsChanged: (LayoutCoordinates) -> Unit,
    onHandleCoordsChanged: (LayoutCoordinates) -> Unit,
    onHide: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (!editing) {
        content()
        return
    }

    val c = KugouTheme.colors
    val cardShape = RoundedCornerShape(cornerRadius)
    val scale by animateFloatAsState(
        targetValue = if (isDragging) 1.02f else 1f,
        animationSpec = tween(130),
        label = "discoverCardScale",
    )
    // 拖拽中给卡片垫一层不透明深/浅实底，完全遮挡下方卡片文字，杜绝半透明文字透底重影
    val opaqueDragBg = if (c.isDark) Color(0xFF20242C) else Color(0xFFF5F6FA)

    // 外层槽位 Box 只负责测量真实布局坐标（不含 translation），供外层统一手势做容器内局部坐标换算
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .zIndex(
                when {
                    isDragging -> 30f
                    isResizing -> 25f
                    else -> 1f
                },
            )
            .onGloballyPositioned { coords -> onCoordsChanged(coords) },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    clip = false
                    if (isDragging) {
                        translationX = dragOffset.x
                        translationY = dragOffset.y
                    }
                    scaleX = scale
                    scaleY = scale
                },
        ) {
            if (isDragging) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .padding(horizontal = horizontalInset)
                        .clip(cardShape)
                        .background(opaqueDragBg),
                )
            }

            content()

            // 编辑态覆盖层：拦截卡片内误触（手势由外层容器统一接管，实时跨列换位/缩放不中断）
            val showBorder = isDragging || isResizing
            val borderColor = if (showBorder) c.accent.copy(alpha = 0.90f) else Color.Transparent
            val overlayTint = if (isResizing) c.accent.copy(alpha = 0.08f) else Color.Transparent

            Box(
                modifier = Modifier
                    .matchParentSize()
                    .padding(horizontal = horizontalInset)
                    .clip(cardShape)
                    .background(overlayTint)
                    .then(
                        if (showBorder) Modifier.border(2.dp, borderColor, cardShape) else Modifier,
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            ) {
                if (isDragging || isResizing) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 8.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(c.accent.copy(alpha = 0.92f))
                            .padding(horizontal = 10.dp, vertical = 3.dp),
                    ) {
                        BasicText(
                            text = if (isResizing) cardSize.label else "拖动排序中",
                            style = TextStyle(
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            maxLines = 1,
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 8.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.Black.copy(alpha = 0.42f))
                            .border(0.8.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 9.dp, vertical = 2.dp),
                    ) {
                        BasicText(
                            text = "长按可拖拽",
                            style = TextStyle(
                                color = Color.White.copy(alpha = 0.86f),
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }

            // 左上角「×」隐藏按钮：拖拽或缩放中自动隐藏，松手后完整显示
            if (!isDragging && !isResizing) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .offset(x = horizontalInset - 7.dp, y = (-7).dp)
                        .size(24.dp)
                        .onGloballyPositioned { coords -> onCloseCoordsChanged(coords) }
                        .clip(CircleShape)
                        .background(Color(0xE6D9383A))
                        .border(1.2.dp, Color.White.copy(alpha = 0.72f), CircleShape)
                        .clickable(onClick = onHide),
                    contentAlignment = Alignment.Center,
                ) {
                    KugouIcon(CloseBadgeIcon, size = 12.dp, tint = Color.White)
                }
            }

            // 右下角 iOS 风格圆弧缩放手柄（手势由外层统一接管，跨列缩放时手势不断、实时预览）
            if (resizable && !isDragging) {
                val handleColor = if (isResizing) c.accent else Color.White.copy(alpha = if (c.isDark) 0.78f else 0.65f)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = 3.dp - horizontalInset, y = 3.dp)
                        .size(28.dp)
                        .onGloballyPositioned { coords -> onHandleCoordsChanged(coords) },
                ) {
                    Canvas(Modifier.matchParentSize()) {
                        val strokePx = 3.2.dp.toPx()
                        drawArc(
                            color = handleColor,
                            startAngle = 0f,
                            sweepAngle = 90f,
                            useCenter = false,
                            topLeft = Offset(strokePx, strokePx),
                            size = Size(size.width - strokePx * 2f, size.height - strokePx * 2f),
                            style = Stroke(width = strokePx, cap = StrokeCap.Round),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 右侧毛玻璃「隐藏的组件」浮层（停靠在 FloatingRightRail 左侧，不随主页面滚动）。
 */
@Composable
internal fun DiscoverHiddenComponentsDrawer(
    glassSource: GlassSource?,
    modifier: Modifier = Modifier,
) {
    val show = DiscoverEditState.editing && DiscoverEditState.drawerExpanded
    AnimatedVisibility(
        visible = show,
        enter = fadeIn(tween(180)) + slideInHorizontally(tween(220)) { it / 2 + 24 },
        exit = fadeOut(tween(150)) + slideOutHorizontally(tween(180)) { it / 2 + 24 },
        modifier = modifier,
    ) {
        val c = KugouTheme.colors
        val config = DiscoverEditState.config
        val customCount = cn.spw.kugou.lite.sidecar.CustomWidgetStore.widgets.size
        val hiddenIds = DiscoverConfig.allKnownSectionIds().filter { it in config.hidden }
        val drawerShape = RoundedCornerShape(18.dp)
        val panelMod = if (glassSource != null) {
            Modifier
                .width(276.dp)
                .heightIn(max = 520.dp)
                .glass(source = glassSource, shape = drawerShape, effect = SaltTheme.glassEffect)
                .clip(drawerShape)
                .background(if (c.isDark) Color(0x88161920) else Color(0xB8F6F7FA))
                .border(1.dp, Color.White.copy(alpha = if (c.isDark) 0.16f else 0.38f), drawerShape)
        } else {
            Modifier
                .width(276.dp)
                .heightIn(max = 520.dp)
                .clip(drawerShape)
                .background(if (c.isDark) Color(0xEE181B22) else Color(0xF2F7F8FA))
                .border(1.dp, c.line, drawerShape)
        }

        Column(
            modifier = panelMod.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 1. 网格列数自由调节 + 右侧圆角弧度自定义（步进 2dp，点击数值恢复默认 14dp）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = "网格列数",
                        style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Bold),
                    )
                    val cornerDp = config.cardCornerDp.coerceIn(
                        DiscoverConfig.MIN_CARD_CORNER_DP,
                        DiscoverConfig.MAX_CARD_CORNER_DP,
                    )
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(0.8.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        BasicText(
                            text = "圆角",
                            style = TextStyle(color = c.muted, fontSize = 11.sp, fontWeight = FontWeight.Medium),
                        )
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(Color.White.copy(alpha = if (cornerDp > DiscoverConfig.MIN_CARD_CORNER_DP) 0.10f else 0.03f))
                                .clickable(enabled = cornerDp > DiscoverConfig.MIN_CARD_CORNER_DP) {
                                    DiscoverEditState.setCardCornerDp(cornerDp - 2)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = "−",
                                style = TextStyle(
                                    color = if (cornerDp > DiscoverConfig.MIN_CARD_CORNER_DP) c.text else c.faint,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .clickable { DiscoverEditState.setCardCornerDp(DiscoverConfig.DEFAULT_CARD_CORNER_DP) }
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = "${cornerDp}dp",
                                style = TextStyle(
                                    color = if (cornerDp == DiscoverConfig.DEFAULT_CARD_CORNER_DP) c.text else c.accent,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(Color.White.copy(alpha = if (cornerDp < DiscoverConfig.MAX_CARD_CORNER_DP) 0.10f else 0.03f))
                                .clickable(enabled = cornerDp < DiscoverConfig.MAX_CARD_CORNER_DP) {
                                    DiscoverEditState.setCardCornerDp(cornerDp + 2)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = "+",
                                style = TextStyle(
                                    color = if (cornerDp < DiscoverConfig.MAX_CARD_CORNER_DP) c.text else c.faint,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    val colOptions = listOf(0 to "自动", 1 to "1栏", 2 to "2栏", 3 to "3栏", 4 to "4栏")
                    colOptions.forEach { (value, label) ->
                        val active = config.columns == value
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (active) c.accent.copy(alpha = 0.24f)
                                    else Color.White.copy(alpha = 0.06f),
                                )
                                .border(
                                    width = 0.8.dp,
                                    color = if (active) c.accent.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.10f),
                                    shape = RoundedCornerShape(8.dp),
                                )
                                .clickable { DiscoverEditState.setColumns(value) }
                                .padding(vertical = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = label,
                                style = TextStyle(
                                    color = if (active) c.accent else c.text,
                                    fontSize = 11.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // 2. 自定义小组件热插拔区（打开 widgets 目录 / 热重载）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.White.copy(alpha = 0.05f))
                    .border(0.8.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = "自定义小组件 ($customCount)",
                    style = TextStyle(color = c.text, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(Color.White.copy(alpha = 0.09f))
                            .clickable { cn.spw.kugou.lite.sidecar.CustomWidgetStore.openWidgetsDir() }
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    ) {
                        BasicText(
                            text = "目录",
                            style = TextStyle(color = c.muted, fontSize = 11.sp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(c.accent.copy(alpha = 0.20f))
                            .clickable { DiscoverEditState.reloadCustomWidgets() }
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    ) {
                        BasicText(
                            text = "重载",
                            style = TextStyle(color = c.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            }

            // 3. 标题栏 + 恢复默认按钮
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = "隐藏的组件",
                        style = TextStyle(
                            color = c.text,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.White.copy(alpha = 0.10f))
                            .padding(horizontal = 7.dp, vertical = 1.dp),
                    ) {
                        BasicText(
                            text = hiddenIds.size.toString(),
                            style = TextStyle(
                                color = c.muted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }

                var confirmingReset by remember { mutableStateOf(false) }
                if (confirmingReset) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(c.danger.copy(alpha = 0.18f))
                                .border(0.8.dp, c.danger.copy(alpha = 0.35f), RoundedCornerShape(999.dp))
                                .clickable {
                                    confirmingReset = false
                                    DiscoverEditState.resetDefault()
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            BasicText(
                                text = "确认重置",
                                style = TextStyle(color = c.danger, fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color.White.copy(alpha = 0.08f))
                                .clickable { confirmingReset = false }
                                .padding(horizontal = 7.dp, vertical = 4.dp),
                        ) {
                            BasicText(
                                text = "保留",
                                style = TextStyle(color = c.muted, fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.White.copy(alpha = 0.08f))
                            .border(0.8.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(999.dp))
                            .clickable { confirmingReset = true }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KugouIcon(GameIcons.Refresh, size = 11.dp, tint = c.muted)
                        BasicText(
                            text = "重置",
                            style = TextStyle(color = c.muted, fontSize = 11.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }

            if (hiddenIds.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.04f))
                        .border(0.8.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "所有组件均已显示\n点击卡片左上角 × 可隐藏到这里",
                        style = TextStyle(
                            color = c.muted,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            textAlign = TextAlign.Center,
                        ),
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    hiddenIds.forEach { id ->
                        val customSpec = cn.spw.kugou.lite.sidecar.CustomWidgetStore.find(id)
                        val label = customSpec?.title ?: (DISCOVER_SECTION_LABELS[id] ?: id)
                        val desc = customSpec?.description ?: DISCOVER_SECTION_DESCS[id].orEmpty()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White.copy(alpha = 0.07f))
                                .border(0.8.dp, Color.White.copy(alpha = 0.11f), RoundedCornerShape(12.dp))
                                .clickable { DiscoverEditState.showSection(id) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                BasicText(
                                    text = label,
                                    style = TextStyle(
                                        color = c.text,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    maxLines = 1,
                                )
                                if (desc.isNotBlank()) {
                                    BasicText(
                                        text = desc,
                                        style = TextStyle(color = c.muted, fontSize = 11.sp),
                                        maxLines = 2,
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(CircleShape)
                                    .background(c.accent.copy(alpha = 0.24f))
                                    .border(1.dp, c.accent.copy(alpha = 0.50f), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                KugouIcon(PlusIcon, size = 13.dp, tint = c.text)
                            }
                        }
                    }
                }
            }

            BasicText(
                text = "长按卡片拖拽排序，拖拽右下角缩放，点右侧 ✓ 完成",
                style = TextStyle(color = c.faint, fontSize = 11.sp, lineHeight = 15.sp),
            )
        }
    }
}

/**
 * 独立编辑页（保留以兼容路由枚举与既有单测；主流程已升级为发现页就地编辑）。
 */
@Composable
fun DiscoverEditorPage() {
    val c = KugouTheme.colors
    var config by remember { mutableStateOf(DiscoverConfig.load()) }

    fun apply(next: DiscoverConfig.Config) {
        config = next
        DiscoverConfig.save(next)
        DiscoverEditState.config = next
    }

    SaltScreen(title = "编辑发现页", onBackClick = { PageNav.backHome() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                BasicText(
                    text = "区块顺序与显示",
                    style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                )
                BasicText(
                    text = "点击上下箭头调整顺序，右侧开关控制是否在发现页展示",
                    style = TextStyle(color = c.muted, fontSize = 12.5.sp),
                )
            }

            SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Column(Modifier.fillMaxWidth()) {
                    config.order.forEachIndexed { index, id ->
                        val visible = id !in config.hidden
                        val label = DISCOVER_SECTION_LABELS[id] ?: id
                        val canUp = index > 0
                        val canDown = index < config.order.lastIndex

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (canUp) Color.White.copy(alpha = 0.08f) else Color.White.copy(alpha = 0.03f))
                                        .border(
                                            1.dp,
                                            if (canUp) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.05f),
                                            RoundedCornerShape(8.dp),
                                        )
                                        .clickable(enabled = canUp) { apply(config.move(id, -1)) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    KugouIcon(
                                        ChevronUpIcon,
                                        size = 14.dp,
                                        tint = if (canUp) c.text else c.faint.copy(alpha = 0.4f),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (canDown) Color.White.copy(alpha = 0.08f) else Color.White.copy(alpha = 0.03f))
                                        .border(
                                            1.dp,
                                            if (canDown) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.05f),
                                            RoundedCornerShape(8.dp),
                                        )
                                        .clickable(enabled = canDown) { apply(config.move(id, 1)) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    KugouIcon(
                                        ChevronDownIcon,
                                        size = 14.dp,
                                        tint = if (canDown) c.text else c.faint.copy(alpha = 0.4f),
                                    )
                                }
                            }

                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                BasicText(
                                    text = label,
                                    style = TextStyle(
                                        color = if (visible) c.text else c.muted,
                                        fontSize = 14.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                )
                                BasicText(
                                    text = if (visible) "显示在发现页" else "已隐藏",
                                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                                )
                            }

                            SaltSwitch(
                                checked = visible,
                                onCheckedChange = { nextVisible ->
                                    val nextHidden = if (nextVisible) config.hidden - id else config.hidden + id
                                    apply(config.copy(hidden = nextHidden))
                                },
                            )
                        }

                        if (index < config.order.lastIndex) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp)
                                    .height(1.dp)
                                    .background(Color.White.copy(alpha = 0.07f)),
                            )
                        }
                    }
                }
            }

            var confirmingPageReset by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (confirmingPageReset) {
                    Row(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(c.danger.copy(alpha = 0.18f))
                            .border(1.dp, c.danger.copy(alpha = 0.40f), RoundedCornerShape(18.dp))
                            .clickable {
                                confirmingPageReset = false
                                apply(DiscoverConfig.firstRunDefault())
                            }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = "确认恢复默认",
                            style = TextStyle(color = c.danger, fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color.White.copy(alpha = 0.08f))
                            .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(18.dp))
                            .clickable { confirmingPageReset = false }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = "保留当前",
                            style = TextStyle(color = c.muted, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color.White.copy(alpha = 0.08f))
                            .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(18.dp))
                            .clickable { confirmingPageReset = true }
                            .padding(horizontal = 18.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KugouIcon(GameIcons.Refresh, size = 14.dp, tint = c.text)
                        BasicText(
                            text = "恢复默认排序与显示",
                            style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }
        }
    }
}
