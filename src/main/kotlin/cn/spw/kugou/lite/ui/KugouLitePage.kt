@file:OptIn(com.moriafly.salt.ui.UnstableSaltUiApi::class)

package cn.spw.kugou.lite.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.material.glassSource
import com.moriafly.salt.ui.material.rememberGlassSource
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.PlaybackBridge
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.Id3CoverWriter
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Settings

/**
 * 酷狗 Lite 页面 —— 渲染在**宿主导航内部**，不是浮层。
 *
 * 结构完全由宿主原生 Salt 组件组成，外观与宿主二级页面一致。
 *
 * ## P3 结构
 *
 * ```
 * SaltScreen
 *   ├ Home       → 分组入口（搜索 / 歌单 / 榜单 / 每日推荐 / 账户 / 关于）
 *   ├ Search     → [SearchPage]
 *   └ 其他子页   → 占位（P3 后续补）
 * ```
 *
 * ## 布局硬约束（都是真机踩坑换来的，改之前先看 docs/verify-P2.md）
 *
 * 1. **不要 `fillMaxSize()`** —— 外框自带滚动容器，撑满视口会让滚动范围归零。
 * 2. **外层不加水平 padding** —— `ItemOuterTitle` 自带 16dp、`Card` 不带，
 *    外层统一加会让分组标题比卡片文字多缩进 16px。水平留白下放到 `Card`。
 * 3. **底部留 16dp** —— 否则滚到底时最后一张卡片紧贴播放栏。
 */
@Composable
fun KugouLitePage() {
    // 启动页：页面（重新）组合时进入设置指定的子页（用户需求 startupTab）。
    // remember 只在组合创建时执行一次 —— 页内返回 Home 不会再次跳转；
    // 路由切走组合销毁，再进插件页面时重新应用。
    remember { applyStartupTab() }
    // 单一全局协程同步当前播放曲目 ID，供全站 DataTableRow 零开销高亮当前播放曲目
    LaunchedEffect(Unit) {
        while (true) {
            NowPlayingUiState.currentTrackId =
                runCatching { cn.spw.kugou.lite.host.TrackWatcher.currentTrackId() }.getOrDefault("")
            kotlinx.coroutines.delay(700L)
        }
    }
    // 主题：跟随宿主的深色设置（含「跟随系统」的情形），每秒刷新一次。
    // 所有子页面从 LocalKugouColors 取色，不再硬编码。
    val dark = rememberHostDark()
    KugouLiteTheme(dark) {
        KugouLiteBody()
    }
}

/**
 * 设置存储的启动页字符串 → 导航枚举。
 *
 * 与 [Settings][cn.spw.kugou.lite.sidecar.Settings] 的合法集合是两处手写清单
 * （sidecar 禁止反向 import ui，只能镜像枚举名），**新增/改名 KugouLiteTab
 * 枚举值时两边必须同步**——StartupTabTest 的穷举守护测试会先红。
 *
 * `discover` 是历史别名：Home 渲染的就是发现页（DiscoverPage），等同处理；
 * 未知值兜底回 Home（存储层已归一化，这里是第二道防线）。
 */
internal fun startupTabFromRaw(raw: String): KugouLiteTab = when (raw.trim().lowercase()) {
    "search" -> KugouLiteTab.Search
    "playlists" -> KugouLiteTab.Playlists
    "ranks" -> KugouLiteTab.Ranks
    "daily" -> KugouLiteTab.Daily
    "songlist" -> KugouLiteTab.SongList
    "login" -> KugouLiteTab.Login
    "artist" -> KugouLiteTab.Artist
    "album" -> KugouLiteTab.Album
    "settings" -> KugouLiteTab.Settings
    "cachemanage" -> KugouLiteTab.CacheManage
    "square" -> KugouLiteTab.Square
    "history" -> KugouLiteTab.History
    "welfare" -> KugouLiteTab.Welfare
    "discoverdetail" -> KugouLiteTab.DiscoverDetail
    "discovereditor" -> KugouLiteTab.DiscoverEditor
    "mv" -> KugouLiteTab.Mv
    "audiobook" -> KugouLiteTab.Audiobook
    "audiobookalbum" -> KugouLiteTab.AudiobookAlbum
    "userstats" -> KugouLiteTab.UserStats
    "recognize" -> KugouLiteTab.Recognize
    "queuelattice" -> KugouLiteTab.QueueLattice
    "recentplaylists" -> KugouLiteTab.RecentPlaylists
    else -> KugouLiteTab.Home // home / discover 别名 / 未知值
}

/**
 * 应用启动页：非 Home 时 [PageNav.go] 直达目标子页（清栈），返回是否跳转。
 * 独立成非 composable 函数是为了可单测（StartupTabTest）。
 */
internal fun applyStartupTab(): Boolean {
    val target = startupTabFromRaw(Settings.startupTab)
    if (target == KugouLiteTab.Home) return false
    Diag.info("启动页：进入 $target（设置 startupTab=${Settings.startupTab}）")
    PageNav.go(target)
    return true
}

/** 主题包装（供宿主注入点直接调用时保持一层）。 */
@Composable
private fun KugouLiteTheme(dark: Boolean, content: @Composable () -> Unit) {
    KugouThemeProvider(dark, content)
}

@Composable
private fun KugouLiteBody() {
    val tab = PageNav.tab
    // 切换页面时自动清理上一页登记的右侧悬浮栏条目与发现页编辑态，防止残留。
    DisposableEffect(tab) {
        onDispose {
            HubRailState.clear()
            if (tab == KugouLiteTab.Home) DiscoverEditState.exit()
        }
    }

    if (isHubTab(tab)) {
        val title = when (tab) {
            KugouLiteTab.Home -> "发现"
            KugouLiteTab.Playlists -> "我的音乐"
            KugouLiteTab.Ranks -> "排行榜"
            KugouLiteTab.Daily -> "每日推荐"
            KugouLiteTab.Square -> "歌单广场"
            KugouLiteTab.History -> "播放历史"
            KugouLiteTab.Audiobook -> "有声书"
            KugouLiteTab.Recognize -> "听歌识曲"
            KugouLiteTab.Settings -> "设置"
            KugouLiteTab.Search -> "搜索"
            else -> "酷狗音乐"
        }
        val onBack: (() -> Unit)? = if (tab == KugouLiteTab.Home) null else ({ PageNav.backHome() })
        // 本地 GlassSource 包裹滚动页面内容，供右侧悬浮栏做实时 GPU 毛玻璃模糊（与底部播放栏同机制）
        val railGlass = rememberGlassSource()

        val maxContentWidth = pageMaxWidthFor(tab)

        // 外层 Box 位于 SaltScreen 之外：悬浮栏真正浮在内容右侧边缘之上，不挤压/影响主布局宽度，也不随页面滚动。
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().glassSource(railGlass)) {
                SaltScreen(title = title, onBackClick = onBack) {
                    Column(
                        Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        // 顶栏始终固定在统一的 1320dp 居中轨道上，切换任意页面（设置/搜索/听歌识曲等）都不再僵硬跳宽
                        ResponsivePageContainer(maxContentWidth = 1320.dp) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                BoxWithConstraints(Modifier.fillMaxWidth()) {
                                    val compactNav = maxWidth.value < 740f
                                    KugouHubTopBar(activeTab = tab, compact = compactNav)
                                }
                                CustomWidgetExternalUrlConfirmBar(modifier = Modifier.padding(horizontal = 24.dp))
                            }
                        }
                        ResponsivePageContainer(maxContentWidth = maxContentWidth) {
                            when (tab) {
                                KugouLiteTab.Home -> DiscoverContent()
                                KugouLiteTab.Playlists -> PlaylistPage()
                                KugouLiteTab.Ranks -> RankPage()
                                KugouLiteTab.Daily -> DailyPage()
                                KugouLiteTab.Square -> SquarePage()
                                KugouLiteTab.History -> HistoryPage()
                                KugouLiteTab.Recognize -> RecognizePage()
                                KugouLiteTab.Settings -> SettingsPage()
                                KugouLiteTab.Search -> SearchPage(
                                    onPick = { _, queue, index ->
                                        playSongsFromQueue(
                                            queue,
                                            index,
                                            sourceLabel = "搜索结果",
                                            sourceAction = { PageNav.go(KugouLiteTab.Search) },
                                        )
                                    },
                                )
                                KugouLiteTab.Audiobook -> AudiobookPage(
                                    onOpenAlbum = { PageNav.openAudiobookAlbum(it) },
                                    onSearch = { PageNav.go(KugouLiteTab.Search) },
                                )
                                else -> Unit
                            }
                        }
                    }
                }
            }

            if (tab == KugouLiteTab.Home) {
                DiscoverHiddenComponentsDrawer(
                    glassSource = railGlass,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 62.dp, top = 76.dp, bottom = 92.dp),
                )
            }

            FloatingRightRail(
                items = HubRailState.items,
                secondaryItems = HubRailState.secondaryItems,
                ownerKey = HubRailState.key,
                glassSource = railGlass,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 12.dp),
            )
        }
    } else {
        // 独立详情/弹层子页：使用宿主原生页框与返回按钮。
        when (tab) {
        // 发现页编辑面板
        KugouLiteTab.DiscoverEditor -> DiscoverEditorPage()

        // 满屏无限队列拼接墙（独立视口，不包裹 SaltScreen 滚动容器以免冲突二维拖拽漫游）
        KugouLiteTab.QueueLattice -> QueueLatticePage(onBack = { PageNav.backHome() })

        // 统一详情页：歌单/榜单/广场/每日推荐/发现区块/专辑 共用
        KugouLiteTab.SongList -> DetailPage()

        KugouLiteTab.DiscoverDetail -> DetailPage()

        KugouLiteTab.Login -> SubPage(title = "登录", maxContentWidth = 980.dp, onBack = { PageNav.backHome() }) {
            LoginPage(onLoginSuccess = { PageNav.backHome() })
        }

        // 缓存管理：独立 LazyColumn 虚拟化视口，全量秒开不卡顿（B1）
        KugouLiteTab.CacheManage -> CacheManagePage(onBack = { PageNav.backHome() })

        KugouLiteTab.Welfare -> SubPage(title = "签到日历", maxContentWidth = 980.dp, onBack = { PageNav.backHome() }) {
            WelfarePage()
        }

        KugouLiteTab.Artist -> SubPage(
            title = PageNav.detailTitle.ifBlank { "歌手" },
            maxContentWidth = 1180.dp,
            onBack = { PageNav.backHome() },
        ) {
            ArtistPage()
        }

        KugouLiteTab.Album -> SubPage(
            title = PageNav.detailTitle.ifBlank { "专辑" },
            maxContentWidth = 1180.dp,
            onBack = { PageNav.backHome() },
        ) {
            AlbumPage()
        }

        // 听歌数据（T-G）：等级/排行/偏好/月度 VIP 记录/已购/动态；未登录时整页提示登录。
        KugouLiteTab.UserStats -> SubPage(title = "听歌数据", maxContentWidth = 1180.dp, onBack = { PageNav.backHome() }) {
            UserStatsPage()
        }

        KugouLiteTab.RecentPlaylists -> SubPage(title = "历史播放歌单", maxContentWidth = 1180.dp, onBack = { PageNav.backHome() }) {
            RecentPlaylistsPage()
        }

        // 听书专辑详情：albumId / albumCover 随帧带来；详情接口返回后由页面自己覆盖封面占位。
        KugouLiteTab.AudiobookAlbum -> SubPage(
            title = PageNav.detailTitle.ifBlank { "有声书" },
            maxContentWidth = 1180.dp,
            onBack = { PageNav.backHome() },
        ) {
            AudiobookAlbumPage(albumId = PageNav.albumId, albumHint = PageNav.audiobookAlbum)
        }

        // MV 页：帧里带着歌；万一帧丢了（理论上不会）也不崩，给一句提示。
        KugouLiteTab.Mv -> SubPage(
            title = PageNav.detailTitle.ifBlank { "MV" },
            maxContentWidth = 1320.dp,
            onBack = { PageNav.backHome() },
        ) {
            val song = PageNav.mvSong
            if (song == null) {
                Text3("没有要播放的 MV", color = KugouTheme.colors.muted)
            } else {
                MvPlayerPage(song)
            }
        }

            else -> Unit
        }
    }
    // 全局 UGC MV 确认弹窗 + 全局 20028 安全验证弹窗：无论在 Hub 顶层页还是详情子页都必须挂载
    MvConfirmDialogHost()
    SecurityVerifyDialogHost()
}

/** 按页面类型分配最大化时的内容最大宽度：阅读/表单页更聚拢，画廊页更舒展，沉浸页保持满屏。 */
private fun pageMaxWidthFor(tab: KugouLiteTab): androidx.compose.ui.unit.Dp? = when (tab) {
    KugouLiteTab.Settings,
    KugouLiteTab.Welfare,
    KugouLiteTab.CacheManage,
    KugouLiteTab.Login,
    -> 980.dp

    KugouLiteTab.Search,
    KugouLiteTab.Daily,
    KugouLiteTab.History,
    KugouLiteTab.RecentPlaylists,
    KugouLiteTab.UserStats,
    KugouLiteTab.Artist,
    KugouLiteTab.Album,
    KugouLiteTab.AudiobookAlbum,
    KugouLiteTab.SongList,
    KugouLiteTab.DiscoverDetail,
    -> 1180.dp

    KugouLiteTab.Home,
    KugouLiteTab.Playlists,
    KugouLiteTab.Ranks,
    KugouLiteTab.Square,
    KugouLiteTab.Audiobook,
    -> 1320.dp

    KugouLiteTab.Recognize,
    KugouLiteTab.QueueLattice,
    KugouLiteTab.Mv,
    -> null

    else -> 1180.dp
}

/**
 * 响应式居中留白容器：
 * - 普通窗口（< 1000dp）零额外边距，保持原汁原味的紧凑利用；
 * - 宽屏 / 最大化时自动追加左右呼吸留白并按 [maxContentWidth] 居中限宽，避免卡片在超宽屏上被拉成细长条，
 *   同时也给右侧悬浮栏留出自然空间。
 */
@Composable
internal fun ResponsivePageContainer(
    maxContentWidth: androidx.compose.ui.unit.Dp?,
    content: @Composable () -> Unit,
) {
    if (maxContentWidth == null) {
        content()
        return
    }
    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val sidePadding = when {
            maxWidth >= 1440.dp -> 48.dp
            maxWidth >= 1160.dp -> 28.dp
            maxWidth >= 960.dp -> 12.dp
            else -> 0.dp
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = sidePadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = maxContentWidth)
                    .fillMaxWidth(),
            ) {
                content()
            }
        }
    }
}

/** 子页外壳：宿主原生页框 + 返回按钮 + 响应式居中留白。 */
@Composable
private fun SubPage(
    title: String,
    maxContentWidth: androidx.compose.ui.unit.Dp? = 1180.dp,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    SaltScreen(title = title, onBackClick = onBack) {
        ResponsivePageContainer(maxContentWidth = maxContentWidth) {
            content()
        }
    }
}
