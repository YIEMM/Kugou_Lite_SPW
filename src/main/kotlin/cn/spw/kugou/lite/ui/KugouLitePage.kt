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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
    // 主页永远是根；子页用宿主原生返回按钮回上一级。
    when (PageNav.tab) {
        KugouLiteTab.Home -> DiscoverPage()

        // 发现页编辑面板
        KugouLiteTab.DiscoverEditor -> DiscoverEditorPage()

        KugouLiteTab.Search -> SubPage(title = "搜索", onBack = { PageNav.backHome() }) {
            // 搜索页点歌走统一的播放流程（与歌单/榜单/歌手页一致）
            SearchPage(onPick = { _, queue, index -> playSongsFromQueue(queue, index) })
        }

        KugouLiteTab.Playlists -> SubPage(title = "我的音乐", onBack = { PageNav.backHome() }) {
            PlaylistPage()
        }

        KugouLiteTab.Ranks -> SubPage(title = "排行榜", onBack = { PageNav.backHome() }) {
            RankPage()
        }

        KugouLiteTab.Daily -> SubPage(title = "每日推荐", onBack = { PageNav.backHome() }) {
            DailyPage()
        }

        // 统一详情页：歌单/榜单/广场/每日推荐/发现区块/专辑 共用
        KugouLiteTab.SongList -> DetailPage()

        KugouLiteTab.DiscoverDetail -> DetailPage()

        KugouLiteTab.Login -> SubPage(title = "登录", onBack = { PageNav.backHome() }) {
            LoginPage()
        }

        KugouLiteTab.Settings -> SubPage(title = "设置", onBack = { PageNav.backHome() }) {
            SettingsPage()
        }

        // 缓存管理：从设置页 push 进入，back 回设置（B1）
        KugouLiteTab.CacheManage -> SubPage(title = "缓存管理", onBack = { PageNav.backHome() }) {
            CacheManagePage()
        }

        KugouLiteTab.Square -> SubPage(title = "歌单广场", onBack = { PageNav.backHome() }) {
            SquarePage()
        }

        KugouLiteTab.History -> SubPage(title = "播放历史", onBack = { PageNav.backHome() }) {
            HistoryPage()
        }

        KugouLiteTab.Welfare -> SubPage(title = "签到日历", onBack = { PageNav.backHome() }) {
            WelfarePage()
        }

        KugouLiteTab.Artist -> SubPage(
            title = PageNav.detailTitle.ifBlank { "歌手" },
            onBack = { PageNav.backHome() },
        ) {
            ArtistPage()
        }

        KugouLiteTab.Album -> SubPage(
            title = PageNav.detailTitle.ifBlank { "专辑" },
            onBack = { PageNav.backHome() },
        ) {
            AlbumPage()
        }

        // 听歌数据（T-G）：等级/排行/偏好/月度 VIP 记录/已购/动态；未登录时整页提示登录。
        KugouLiteTab.UserStats -> SubPage(title = "听歌数据", onBack = { PageNav.backHome() }) {
            UserStatsPage()
        }

        // 有声书首页（T-H）：标签筛选 + 四个推荐区块 + 免费库；点专辑进详情页。
        KugouLiteTab.Audiobook -> SubPage(title = "有声书", onBack = { PageNav.backHome() }) {
            AudiobookPage(
                onOpenAlbum = { PageNav.openAudiobookAlbum(it) },
                onSearch = { PageNav.go(KugouLiteTab.Search) },
            )
        }

        // 听书专辑详情：albumId / albumCover 随帧带来；详情接口返回后由页面自己覆盖封面占位。
        KugouLiteTab.AudiobookAlbum -> SubPage(
            title = PageNav.detailTitle.ifBlank { "有声书" },
            onBack = { PageNav.backHome() },
        ) {
            AudiobookAlbumPage(albumId = PageNav.albumId, albumHint = PageNav.audiobookAlbum)
        }

        // MV 页：帧里带着歌；万一帧丢了（理论上不会）也不崩，给一句提示。
        KugouLiteTab.Mv -> SubPage(
            title = PageNav.detailTitle.ifBlank { "MV" },
            onBack = { PageNav.backHome() },
        ) {
            val song = PageNav.mvSong
            if (song == null) {
                Text3("没有要播放的 MV", color = KugouTheme.colors.muted)
            } else {
                MvPlayerPage(song)
            }
        }
    }
}

/** 子页外壳：宿主原生页框 + 返回按钮。 */
@Composable
private fun SubPage(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    SaltScreen(title = title, onBackClick = onBack) {
        content()
    }
}
