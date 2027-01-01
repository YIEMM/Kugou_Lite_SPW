@file:OptIn(com.moriafly.salt.ui.UnstableSaltUiApi::class)

package cn.spw.kugou.lite.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import cn.spw.kugou.lite.host.miniPlayerGlassSource
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.SearchApi
import cn.spw.kugou.lite.sidecar.rememberAsyncState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.material.GlassSource
import com.moriafly.salt.ui.material.glass

/**
 * 右侧悬浮竖向导航栏条目。
 *
 * 用于承载当前页面的子 Tab（如「我的音乐」的全部/我喜欢/自建/收藏）或快捷操作
 * （如「新建歌单」「编辑发现页」），避免把二级筛选横塞在内容顶部打断视觉流。
 */
data class HubRailItem(
    val label: String,
    val count: Int? = null,
    val icon: ImageVector? = null,
    val selected: Boolean = false,
    val isAction: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * 统一工作台（Hub）的右侧悬浮栏状态容器。
 *
 * 哪个子页需要右侧悬浮 Tab 或操作，就在自己的组合期更新 [items]（并在 `DisposableEffect`
 * 退出时清空）；没有子 Tab 的页面自动隐藏悬浮栏，不留空条。
 */
object HubRailState {
    var items: List<HubRailItem> by mutableStateOf(emptyList())
    /** 第二栏（自适应子栏）：随主栏当前分类动态变化，为空时自动隐藏不留空框。 */
    var secondaryItems: List<HubRailItem> by mutableStateOf(emptyList())
    /** 区分不同页面的悬浮栏集合：同页切换选中项保持稳定，跨页切换触发新旧滑入滑出动画。 */
    var key: String by mutableStateOf("")
    val visible: Boolean get() = items.isNotEmpty() || secondaryItems.isNotEmpty()
    fun update(
        ownerKey: String,
        newItems: List<HubRailItem>,
        newSecondaryItems: List<HubRailItem> = emptyList(),
    ) {
        key = ownerKey
        items = newItems
        secondaryItems = newSecondaryItems
    }
    fun clear() {
        key = ""
        items = emptyList()
        secondaryItems = emptyList()
    }
}

/** 通用矢量加号图标（比全角 `＋` 字符垂直居中更精准）。 */
val HubAddIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "HubAdd",
        defaultWidth = 16.dp,
        defaultHeight = 16.dp,
        viewportWidth = 16f,
        viewportHeight = 16f,
    ).addPath(
        pathData = PathParser().parsePathString("M8 3.25V12.75M3.25 8H12.75").toNodes(),
        stroke = SolidColor(Color.White),
        strokeLineWidth = 1.6f,
        strokeLineCap = StrokeCap.Round,
    ).build()
}

/** 判断某个 Tab 是否属于统一单页工作台（保留顶部单行导航栏）。 */
internal fun isHubTab(tab: KugouLiteTab): Boolean = when (tab) {
    KugouLiteTab.Home,
    KugouLiteTab.Playlists,
    KugouLiteTab.Ranks,
    KugouLiteTab.Daily,
    KugouLiteTab.Square,
    KugouLiteTab.History,
    KugouLiteTab.Audiobook,
    KugouLiteTab.Recognize,
    KugouLiteTab.Settings,
    KugouLiteTab.Search,
    -> true
    else -> false
}

/** 当前登录账号头像缓存（进程级，避免每次切页重复请求 `/user/detail`）。 */
internal object UserAvatarCache {
    @Volatile var loadedForUserId: String? = null
    @Volatile var url: String? = null

    fun fetchIfNeeded(userId: String): String? {
        if (loadedForUserId == userId) return url
        val found = runCatching {
            val root = KugouApi.getRaw("/user/detail", emptyMap()) as? Map<*, *> ?: return@runCatching null
            val data = root["data"] as? Map<*, *>
            val candidates = listOf(
                data?.get("pic"),
                data?.get("avatar"),
                data?.get("user_pic"),
                root["pic"],
                root["avatar"],
            )
            candidates.firstNotNullOfOrNull { v ->
                (v as? String)?.trim()?.takeIf { it.startsWith("http") }
            }
        }.getOrNull()
        loadedForUserId = userId
        url = found
        return found
    }
}

/**
 * 统一单页工作台顶部单行导航栏。
 *
 * 左侧「主页 / 我的音乐 / 排行榜 / 更多 ▾」+ 中间胶囊搜索框（右侧内嵌「听歌识别」图标）+ 右侧「头像 / 设置」。
 * 所有主页面在同一个壳内原位切换，不再来回跳出导航栏。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun KugouHubTopBar(
    activeTab: KugouLiteTab,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    var moreExpanded by remember { mutableStateOf(false) }
    val moreActive = moreExpanded || activeTab in setOf(
        KugouLiteTab.Daily,
        KugouLiteTab.Square,
        KugouLiteTab.History,
        KugouLiteTab.Audiobook,
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
    ) {
        // 左侧主导航
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            HubNavPill(
                label = "主页",
                active = activeTab == KugouLiteTab.Home,
                onClick = { if (activeTab != KugouLiteTab.Home) PageNav.go(KugouLiteTab.Home) },
            )
            HubNavPill(
                label = "我的音乐",
                active = activeTab == KugouLiteTab.Playlists,
                onClick = { if (activeTab != KugouLiteTab.Playlists) PageNav.go(KugouLiteTab.Playlists) },
            )
            HubNavPill(
                label = "排行榜",
                active = activeTab == KugouLiteTab.Ranks,
                onClick = { if (activeTab != KugouLiteTab.Ranks) PageNav.go(KugouLiteTab.Ranks) },
            )
            Box {
                HubNavPill(
                    label = when (activeTab) {
                        KugouLiteTab.Daily -> "每日推荐 ▾"
                        KugouLiteTab.Square -> "歌单广场 ▾"
                        KugouLiteTab.History -> "播放历史 ▾"
                        KugouLiteTab.Audiobook -> "有声书 ▾"
                        else -> "更多 ▾"
                    },
                    active = moreActive,
                    onClick = { moreExpanded = true },
                )
                SaltPopupMenu(
                    expanded = moreExpanded,
                    onDismissRequest = { moreExpanded = false },
                ) {
                    SaltPopupMenuItem(
                        text = "搜索",
                        icon = GameIcons.Search,
                        selected = activeTab == KugouLiteTab.Search,
                        onClick = { moreExpanded = false; PageNav.go(KugouLiteTab.Search) },
                    )
                    SaltPopupMenuItem(
                        text = "每日推荐",
                        icon = KugouIcons.Daily,
                        selected = activeTab == KugouLiteTab.Daily,
                        onClick = { moreExpanded = false; PageNav.openDaily() },
                    )
                    SaltPopupMenuItem(
                        text = "歌单广场",
                        icon = KugouIcons.Square,
                        selected = activeTab == KugouLiteTab.Square,
                        onClick = { moreExpanded = false; PageNav.openSquare() },
                    )
                    SaltPopupMenuItem(
                        text = "播放历史",
                        icon = GameIcons.History,
                        selected = activeTab == KugouLiteTab.History,
                        onClick = { moreExpanded = false; PageNav.openHistory() },
                    )
                    SaltPopupMenuItem(
                        text = "有声书",
                        icon = GameIcons.Audiobook,
                        selected = activeTab == KugouLiteTab.Audiobook,
                        onClick = { moreExpanded = false; PageNav.openAudiobook() },
                    )
                    SaltPopupMenuItem(
                        text = "拼接墙",
                        icon = GameIcons.Square,
                        selected = activeTab == KugouLiteTab.QueueLattice,
                        onClick = { moreExpanded = false; PageNav.openQueueLattice() },
                    )
                }
            }
        }

        // 中间真·胶囊搜索框 + 下拉迷你浮窗（聚焦/输入时不跳页，直接在下方弹出热搜与联想；回车或点词才跳搜索结果）
        val searchActive = activeTab == KugouLiteTab.Search
        val recActive = activeTab == KugouLiteTab.Recognize
        val queryText = HubSearchState.keyword
        var dropdownOpen by remember { mutableStateOf(false) }
        var anchorWidthPx by remember { mutableStateOf(0) }
        val hotWordsState = rememberAsyncState<List<String>>()
        val suggestState = rememberAsyncState<List<String>>()
        val density = LocalDensity.current

        LaunchedEffect(dropdownOpen) {
            if (dropdownOpen && hotWordsState.value is Async.Idle) {
                hotWordsState.load { SearchApi.hotWords() }
            }
        }
        LaunchedEffect(queryText, dropdownOpen) {
            if (!dropdownOpen) return@LaunchedEffect
            suggestState.reset()
            val q = queryText.trim()
            if (q.isNotEmpty()) {
                kotlinx.coroutines.delay(260)
                suggestState.load { SearchApi.suggest(q) }
            }
        }

        fun commitSearch(word: String) {
            val q = word.trim()
            if (q.isEmpty()) return
            dropdownOpen = false
            HubSearchState.submit(q)
            if (activeTab != KugouLiteTab.Search) PageNav.go(KugouLiteTab.Search)
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .widthIn(min = 120.dp, max = 410.dp)
                .onGloballyPositioned { anchorWidthPx = it.size.width },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (searchActive || dropdownOpen) Color.White.copy(alpha = 0.11f) else Color.White.copy(alpha = 0.06f))
                    .border(
                        width = 1.dp,
                        color = if (searchActive || dropdownOpen) c.accent.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.10f),
                        shape = RoundedCornerShape(18.dp),
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 搜索图标（有词时点击即提交，空词时展开热搜下拉）
                Box(
                    modifier = Modifier
                        .padding(start = 10.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .clickable {
                            if (queryText.isNotBlank()) commitSearch(queryText)
                            else dropdownOpen = !dropdownOpen
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    KugouIcon(GameIcons.Search, size = 14.dp, tint = if (searchActive || dropdownOpen) c.text else c.muted)
                }

                // 真·输入框：聚焦/输入仅展开下方小型浮窗，不强行跳页；回车才跳结果页
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .padding(start = 4.dp, end = 6.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (queryText.isEmpty()) {
                        BasicText(
                            text = if (compact) "搜索…" else "搜索歌曲、歌手、专辑…",
                            style = TextStyle(color = c.faint, fontSize = 13.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = queryText,
                        onValueChange = { next ->
                            HubSearchState.keyword = next
                            dropdownOpen = true
                        },
                        singleLine = true,
                        textStyle = TextStyle(color = c.text, fontSize = 13.sp),
                        cursorBrush = SolidColor(c.accent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { f ->
                                dropdownOpen = f.isFocused
                            }
                            .onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown) {
                                    when (event.key) {
                                        Key.Enter, Key.NumPadEnter -> {
                                            commitSearch(queryText)
                                            true
                                        }
                                        Key.Escape -> {
                                            dropdownOpen = false
                                            true
                                        }
                                        else -> false
                                    }
                                } else {
                                    false
                                }
                            },
                    )
                }

                // 一键清空按钮
                if (queryText.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.14f))
                            .clickable {
                                HubSearchState.clear()
                                dropdownOpen = true
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "×",
                            style = TextStyle(color = c.text, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                }

                // 细分隔线
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(16.dp)
                        .background(Color.White.copy(alpha = 0.10f)),
                )
                // 拼接在搜索框右端的「听歌识别」图标按钮
                Box(
                    modifier = Modifier
                        .width(38.dp)
                        .height(36.dp)
                        .background(if (recActive) Color.White.copy(alpha = 0.12f) else Color.Transparent)
                        .clickable {
                            dropdownOpen = false
                            if (!recActive) PageNav.go(KugouLiteTab.Recognize)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    KugouIcon(
                        vector = GameIcons.Recognize,
                        size = 15.dp,
                        tint = if (recActive) c.accent else c.muted,
                    )
                }
            }

            // 下拉迷你浮窗：紧贴胶囊下方弹出，不抢输入框焦点
            if (dropdownOpen) {
                val popupWidthDp = with(density) { anchorWidthPx.toDp() }.coerceIn(280.dp, 380.dp)
                val offsetY = with(density) { 42.dp.roundToPx() }
                Popup(
                    alignment = Alignment.TopStart,
                    offset = IntOffset(0, offsetY),
                    onDismissRequest = { dropdownOpen = false },
                    properties = PopupProperties(focusable = false),
                ) {
                    Column(
                        modifier = Modifier
                            .width(popupWidthDp)
                            .heightIn(max = 360.dp)
                            .shadow(16.dp, RoundedCornerShape(16.dp))
                            .clip(RoundedCornerShape(16.dp))
                            .background(c.cardBackground.copy(alpha = 0.96f))
                            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(16.dp))
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val trimmed = queryText.trim()
                        if (trimmed.isEmpty()) {
                            BasicText(
                                text = "大家都在搜",
                                style = TextStyle(color = c.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                            )
                            when (val h = hotWordsState.value) {
                                is Async.Success -> if (h.value.isNotEmpty()) {
                                    FlowRow(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                                        verticalArrangement = Arrangement.spacedBy(7.dp),
                                    ) {
                                        h.value.take(15).forEachIndexed { idx, word ->
                                            Row(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(Color.White.copy(alpha = 0.07f))
                                                    .border(1.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(999.dp))
                                                    .clickable { commitSearch(word) }
                                                    .padding(horizontal = 11.dp, vertical = 5.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                            ) {
                                                if (idx < 3) {
                                                    BasicText(
                                                        text = "${idx + 1}",
                                                        style = TextStyle(
                                                            color = c.accent,
                                                            fontSize = 11.5.sp,
                                                            fontWeight = FontWeight.Bold,
                                                        ),
                                                    )
                                                }
                                                BasicText(
                                                    text = word,
                                                    style = TextStyle(color = c.text, fontSize = 12.5.sp),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                } else {
                                    BasicText(
                                        text = "暂无热搜词",
                                        style = TextStyle(color = c.faint, fontSize = 12.5.sp),
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                    )
                                }
                                else -> BasicText(
                                    text = "正在加载热搜…",
                                    style = TextStyle(color = c.faint, fontSize = 12.5.sp),
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                )
                            }
                        } else {
                            // 顶部直达行：搜索「当前输入词」
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { commitSearch(trimmed) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                            ) {
                                KugouIcon(GameIcons.Search, size = 14.dp, tint = c.accent)
                                BasicText(
                                    text = "搜索「$trimmed」",
                                    style = TextStyle(color = c.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            when (val s = suggestState.value) {
                                is Async.Success -> s.value.take(8).forEach { hint ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { commitSearch(hint) }
                                            .padding(horizontal = 14.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                                    ) {
                                        KugouIcon(GameIcons.Search, size = 13.dp, tint = c.muted)
                                        BasicText(
                                            text = hint,
                                            style = TextStyle(color = c.text, fontSize = 13.sp),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                is Async.Loading -> BasicText(
                                    text = "正在匹配联想词…",
                                    style = TextStyle(color = c.faint, fontSize = 12.sp),
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                )
                                else -> Unit
                            }
                        }
                    }
                }
            }
        }

        // 右侧快捷操作（真实用户头像 + 设置）
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp),
        ) {
            val loggedIn = AuthStore.isLoggedIn
            val userId = AuthStore.userId.orEmpty()
            val initial = AuthStore.nickname?.trim()?.take(1)?.uppercase()
            var avatarUrl by remember(userId) { mutableStateOf(if (loggedIn) UserAvatarCache.url else null) }
            LaunchedEffect(loggedIn, userId) {
                if (loggedIn && userId.isNotBlank() && avatarUrl.isNullOrBlank()) {
                    avatarUrl = withContext(Dispatchers.IO) { UserAvatarCache.fetchIfNeeded(userId) }
                }
            }

            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(if (loggedIn) c.accent.copy(alpha = 0.20f) else c.subtle)
                    .border(
                        width = 1.dp,
                        color = if (loggedIn) c.line else c.line,
                        shape = CircleShape,
                    )
                    .clickable {
                        if (loggedIn) PageNav.openUserStats() else PageNav.go(KugouLiteTab.Login)
                    },
                contentAlignment = Alignment.Center,
            ) {
                val url = avatarUrl
                if (loggedIn && !url.isNullOrBlank()) {
                    CoverBox(url, 30, 15, label = AuthStore.nickname)
                } else if (loggedIn && !initial.isNullOrEmpty()) {
                    BasicText(
                        text = initial,
                        style = TextStyle(
                            color = c.text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                } else {
                    KugouIcon(GameIcons.User, size = 15.dp, tint = c.muted)
                }
            }

            HubNavPill(
                label = "设置",
                active = activeTab == KugouLiteTab.Settings,
                onClick = { if (activeTab != KugouLiteTab.Settings) PageNav.go(KugouLiteTab.Settings) },
            )
        }
    }
}

@Composable
private fun HubNavPill(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val c = KugouTheme.colors
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (active) c.selectedBackground else Color.Transparent)
            .border(
                width = if (active) 1.dp else 0.dp,
                color = if (active) c.accent.copy(alpha = 0.45f) else Color.Transparent,
                shape = shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                color = if (active) c.text else c.muted,
                fontSize = 13.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            ),
            maxLines = 1,
        )
    }
}

/**
 * 右侧悬浮竖向导航栏（宿主实时玻璃材质 `Modifier.glass`，真正悬浮于内容之上不挤压主布局）。
 *
 * - 有图标的条目仅显示居中图标（简洁不占宽，适合「刷新 / 编辑 / 新建」等操作）
 * - 无图标的条目使用紧凑竖排文字 + 小号计数角标（适合「全部 / 我喜欢 / 自建 / 收藏」等子 Tab）
 */
@Composable
fun FloatingRightRail(
    items: List<HubRailItem>,
    secondaryItems: List<HubRailItem> = emptyList(),
    ownerKey: String = "",
    glassSource: GlassSource? = null,
    modifier: Modifier = Modifier,
) {
    // 保留最后一次非空快照：退出动画期间内容保持完整滑出，不会先塌缩成空框。
    var cachedItems by remember { mutableStateOf(items) }
    var cachedSecondary by remember { mutableStateOf(secondaryItems) }
    var cachedKey by remember { mutableStateOf(ownerKey) }
    val show = items.isNotEmpty() || secondaryItems.isNotEmpty()
    if (show) {
        cachedItems = items
        cachedSecondary = secondaryItems
        cachedKey = ownerKey.ifEmpty { items.joinToString("|") { it.label } }
    }

    // 同一页面仅更新选中态时不重新弹入；跨页面更换栏位时让旧栏滑出、新栏在旁重新弹出。
    val targetKey = if (show) cachedKey else ""

    AnimatedContent(
        targetState = targetKey,
        transitionSpec = {
            (fadeIn(tween(180)) + slideInHorizontally(tween(220)) { it / 2 + 12 }) togetherWith
                (fadeOut(tween(150)) + slideOutHorizontally(tween(200)) { it / 2 + 12 })
        },
        modifier = modifier,
        label = "floatingRightRail",
    ) { activeKey ->
        if (activeKey.isEmpty()) {
            // 空态占位不绘制任何背景/边框，杜绝空胶囊残影
            return@AnimatedContent
        }
        val displayItems = if (activeKey == ownerKey && items.isNotEmpty()) items else cachedItems
        val displaySecondary = if (activeKey == ownerKey) secondaryItems else cachedSecondary
        if (displayItems.isEmpty() && displaySecondary.isEmpty()) return@AnimatedContent

        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (displayItems.isNotEmpty()) {
                FloatingRailCapsule(items = displayItems, glassSource = glassSource)
            }
            if (displaySecondary.isNotEmpty()) {
                FloatingRailCapsule(items = displaySecondary, glassSource = glassSource)
            }
        }
    }
}

@Composable
private fun FloatingRailCapsule(
    items: List<HubRailItem>,
    glassSource: GlassSource?,
) {
    val c = KugouTheme.colors
    val tabs = items.filterNot { it.isAction }
    val actions = items.filter { it.isAction }
    val railShape = RoundedCornerShape(21.dp)
    val resolvedGlass = glassSource ?: miniPlayerGlassSource()
    val glassMod = if (resolvedGlass != null) {
        Modifier
            .width(42.dp)
            .glass(source = resolvedGlass, shape = railShape, effect = SaltTheme.glassEffect)
            .clip(railShape)
            .border(1.dp, Color.White.copy(alpha = if (c.isDark) 0.16f else 0.36f), railShape)
    } else {
        val fallbackBg = if (c.isDark) Color(0x991A1C22) else Color(0xCCF6F7F9)
        Modifier
            .width(42.dp)
            .clip(railShape)
            .background(fallbackBg)
            .border(1.dp, c.line, railShape)
    }

    Column(
        modifier = glassMod.padding(vertical = 6.dp, horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        tabs.forEach { item ->
            RailEntry(item = item)
        }
        if (tabs.isNotEmpty() && actions.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .width(20.dp)
                    .padding(vertical = 2.dp)
                    .height(1.dp)
                    .background(Color.White.copy(alpha = if (c.isDark) 0.16f else 0.25f)),
            )
        }
        actions.forEach { item ->
            RailEntry(item = item)
        }
    }
}

@Composable
private fun RailEntry(item: HubRailItem) {
    val c = KugouTheme.colors
    val shape = RoundedCornerShape(16.dp)
    val bg = when {
        item.selected -> c.accent.copy(alpha = if (c.isDark) 0.28f else 0.18f)
        else -> Color.Transparent
    }
    val borderColor = when {
        item.selected -> c.accent.copy(alpha = 0.58f)
        else -> Color.Transparent
    }

    if (item.icon != null) {
        // 纯图标按钮：34x34 紧凑圆角点击区
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(bg)
                .border(1.dp, borderColor, CircleShape)
                .clickable { item.onClick() },
            contentAlignment = Alignment.Center,
        ) {
            KugouIcon(
                vector = item.icon,
                size = 16.dp,
                tint = if (item.selected) c.accent else c.text.copy(alpha = 0.88f),
            )
        }
    } else {
        // 竖排文字 Tab（单字纵排，极窄不遮挡主内容）
        val verticalText = item.label.toCharArray().joinToString("\n")
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(bg)
                .border(1.dp, borderColor, shape)
                .clickable { item.onClick() }
                .padding(vertical = 7.dp, horizontal = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            BasicText(
                text = verticalText,
                style = TextStyle(
                    color = if (item.selected) c.text else c.muted,
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    fontWeight = if (item.selected) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                ),
            )
            if (item.count != null) {
                BasicText(
                    text = item.count.toString(),
                    style = TextStyle(
                        color = if (item.selected) c.accent else c.faint,
                        fontSize = 9.sp,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}
