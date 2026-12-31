package cn.spw.kugou.lite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.withTimeoutOrNull
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.widget.KugouWidgetLayout
import cn.spw.kugou.lite.widget.LocalKugouWidgetLayout
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.DiscoverApi
import cn.spw.kugou.lite.sidecar.DiscoverConfig
import cn.spw.kugou.lite.sidecar.ExploreApi
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.ListenStatsApi
import cn.spw.kugou.lite.sidecar.LongaudioApi
import cn.spw.kugou.lite.sidecar.PersonalFm
import cn.spw.kugou.lite.sidecar.Rank
import cn.spw.kugou.lite.sidecar.SidecarManager
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.SquareApi
import cn.spw.kugou.lite.sidecar.SquarePlaylist
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/**
 * 发现页主体 —— 1:1 复刻 MD3Music 的区块式内容流。
 *
 * ## 五个区块
 *
 * 私人 FM / 每日推荐 / 刷歌推荐 / 新歌速递 / 新碟上架。
 * 每个区块独立加载、独立失败，隐藏的区块不发请求。
 *
 * ## 布局（自动适配 + 瀑布流）
 *
 * - 列数按页面可用宽度自动适配：每列至少 300dp，1–3 列（规则见 [discoverColumnCount]）
 * - 内容区块按「轮转」分进各列，**每列独立往下排**：矮卡片下方立刻排入下一个区块，
 *   不会出现等高行布局在卡底撑出的空洞（规则见 [discoverFlowColumns]）
 * - 私人 FM 无论几列都独占整行
 *
 * 区块顺序与显示开关由 [DiscoverConfig] 提供，在「编辑」面板里改。
 *
 * ## 组合期安全
 *
 * 所有网络请求都在 [ApiExec] 后台线程（经 `MutableAsyncState.load`），
 * `load` 块内一律 `runCatching`，绝不把异常抛进组合树 —— 宿主对插件
 * 组合异常的处理是 `PLUGIN_FATAL`，会直接终止进程。
 */

/** 专辑列表项（避免在 UI 层重复声明类型）。 */
private typealias AlbumBriefState = cn.spw.kugou.lite.sidecar.AlbumBrief

/**
 * 取一批 FM 歌曲，并把游标与去重接上。
 *
 * ## 为什么需要这个函数
 *
 * 早期实现把 `cur_mark` 当分页游标，但上游每次都回同一个 `99999998`，
 * 于是每轮拿到同一批歌，第二次就被去重全挡 ——「无限续播」只能成功一次。
 *
 * 现在（对照 MD3Music 参考实现）：
 * 1. 用**上一首**的 hash + songid 作为续流游标
 * 2. 带游标要不到新歌时，退回不带游标再要一次
 * 3. 用 [PersonalFm.Session.filterFresh] 按 hash 去重，过滤已听过的
 *
 * 整批都听过时 `filterFresh` 返回空列表 —— 这是**正常成功**，不是失败，
 * 调用方不该据此报错（对应规格的审查重点 5）。
 *
 * @return 本批可播的新歌（可能为空）
 */
internal fun loadFmBatch(session: PersonalFm.Session): List<Song> {
    // 续流游标 = **上一首**的 hash/songid（不是 cur_mark 分页，见 buildFmParams）。
    val cursor = session.lastSong

    fun fetch(h: String?, sid: String?): List<Song>? = runCatching {
        DiscoverApi.personalFm(session.stationIndex, cursorHash = h, cursorSongId = sid).songs
    }.getOrElse {
        Diag.warn("[discover] 私人 FM 请求失败：${it.message}")
        null
    }

    // 带游标要不到新歌就**退回不带游标再要一次**（参考实现 _append 的同款处理）：
    // 上游偶尔会因为没有更多推荐而返回空，此时从无游标重开才能继续。
    // 续播问题的关键线索：没有 songId 时上游只能按 hash 粗粒度续流，命中率下降。
    Diag.info("[discover] FM 续流游标 hash=${cursor?.hash?.take(8) ?: "-"} songId=${cursor?.songId ?: "-"}")
    var songs = fetch(cursor?.hash, cursor?.songId)
    if (songs.isNullOrEmpty() && cursor != null) {
        Diag.info("[discover] 带游标续流为空，退回无游标重取")
        songs = fetch(null, null)
    }
    val fresh = session.filterFresh(songs.orEmpty())
    // 记录本批最后一首作为下一次的游标
    if (fresh.isNotEmpty()) session.lastSong = fresh.last()
    return fresh
}

/**
 * 刷歌推荐会话（跨路由保留）。
 *
 * ## 为什么存在
 *
 * DiscoverPage 的组合随宿主导航切换销毁重建：详情页往返后 `remember` 的区块
 * 批次与换一批游标全部归零，LaunchedEffect 重拉 homeDiscover(0)——区块被刷新成
 * 新一批（用户报告 2026-11-28「从列表返回到首页」）。state 与游标提升为全局
 * 单例后，组合销毁不再丢失；配置变更（编辑面板）不影响批次内容，无需失效。
 */
object DiscoverSession {
    /** 每日推荐 state（全局单例，跨路由保留，避免从子页返回主页时强制刷新）。 */
    val daily: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<Song>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 刷歌推荐当前批次 state（全局单例，跨路由保留）。 */
    val discover: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<Song>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 新歌速递 state（全局单例，跨路由保留）。 */
    val newSongs: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<Song>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 新碟上架 state（全局单例，跨路由保留）。 */
    val newAlbums: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<AlbumBriefState>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 私人 FM state（全局单例，跨路由保留）。 */
    val fm: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<Song>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 最近播放小组件 state（全局单例，跨路由保留）。 */
    val recentHistory: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<Song>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 本周听歌榜小组件 state（全局单例，跨路由保留）。 */
    val listenTop: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<ListenStatsApi.RankedSong>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 精选歌单小组件 state（全局单例，跨路由保留）。 */
    val squarePlaylists: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<SquarePlaylist>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 热门榜单小组件 state（全局单例，跨路由保留）。 */
    val ranks: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<Rank>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 有声书推荐小组件 state（全局单例，跨路由保留）。 */
    val audiobooks: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<LongaudioApi.LongaudioAlbum>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 我的歌单小组件 state（全局单例，跨路由保留）。 */
    val myPlaylists: cn.spw.kugou.lite.sidecar.MutableAsyncState<List<cn.spw.kugou.lite.sidecar.Playlist>> =
        cn.spw.kugou.lite.sidecar.MutableAsyncState()

    /** 私人 FM 会话（游标 + 已听去重集合，跨路由保留）。 */
    var fmSession: PersonalFm.Session? = null

    /** 当前宿主播放队列的来源（PersonalFm / Discover / Other），用于拼接墙严格跟随来源补充新歌。 */
    internal var activeQueueSource: ActiveQueueSource by mutableStateOf(ActiveQueueSource.Other)

    /** 当前宿主播放队列的来源展示名（如歌单名、榜单名、每日推荐、私人 FM 等），用于「正在播放」卡片来源徽标。 */
    internal var activeQueueSourceLabel: String by mutableStateOf("")

    /** 点击「正在播放」卡片来源徽标时的跳转回调（如打开对应歌单/榜单/专辑/歌手/每日推荐等）；null = 不可跳转。 */
    internal var activeQueueSourceAction: (() -> Unit)? by mutableStateOf(null)

    /** 拼接墙展开卡片：是否对封面背景启用高斯模糊（默认开启，提升歌词可读性）。 */
    internal var latticeBlurCoverBg: Boolean by mutableStateOf(true)

    /** 拼接墙展开卡片：是否在有官方 MV 时将官方 MV 静音同步作为背景播放。 */
    internal var latticeMvBgEnabled: Boolean by mutableStateOf(false)

    /** 拼接墙展开卡片：官方 MV 背景生效时是否隐藏中央同步歌词（默认开启）。 */
    internal var latticeHideLyricsOnMv: Boolean by mutableStateOf(true)

    /** 拼接墙展开卡片：播放官方 MV 时是否自动按 MV 画面比例调整磁贴尺寸（默认开启）。 */
    internal var latticeAdaptTileToMv: Boolean by mutableStateOf(true)

    /** 拼接墙展开卡片：是否隐藏底部的播放操控栏（默认关闭）。 */
    internal var latticeHideControls: Boolean by mutableStateOf(false)

    /** 拼接墙展开卡片：隐藏播放操控栏时是否仅在显示官方 MV 时生效（默认开启）。 */
    internal var latticeHideControlsOnlyOnMv: Boolean by mutableStateOf(true)

    /** 拼接墙展开卡片：仅 MV 发声（MV 接管播放，暂停宿主音频并在 MV 播完后自动下一首）。 */
    internal var latticeMvAudioTakeover: Boolean by mutableStateOf(false)

    /** 拼接墙展开卡片：官方 MV 音量平衡倍率（0.0..1.5，乘以宿主当前音量，默认 0.85 避免炸耳）。 */
    internal var latticeMvVolumeBalance: Float by mutableStateOf(0.85f)

    /** 私人 FM 统一续播器（单实例，供 DiscoverPage / TrackWatcher / QueueLatticePage 共用）。 */
    internal var fmContinuation: FmContinuation? = null

    internal fun ensureFmContinuation(session: PersonalFm.Session): FmContinuation {
        val existing = fmContinuation
        if (existing != null && fmSession === session) return existing
        fmSession = session
        return FmContinuation(
            loadBatch = { loadFmBatch(session) },
            onAppended = { fresh -> FmContinuation.mergeIntoDiscoverSession(fresh) },
        ).also { fmContinuation = it }
    }

    /** 换一批消费游标（today_play_num），与 [discover] 同生命周期。 */
    var playNum: Int = 0

    /** G17 持续加载：在途标记（详情页 footer 显示「正在获取更多推荐…」）。 */
    var autoloadLoading: Boolean by mutableStateOf(false)

    /** G17 持续加载最近一次失败的文案；null = 无错误（footer 显示「点击重试」）。 */
    var autoloadError: String? by mutableStateOf(null)

    /**
     * G17 持续加载的连续无新增轮次。
     *
     * 触发器的请求回调跑在 ApiExec 后台线程，捕获发起时刻的轮次快照并写回；
     * 控制器内部的 staleRounds 只在回调线程自增。会话字段让「上一轮结束值」
     * 对下一次触发可见（跨线程），与 [playNum] 同生命周期：重进详情页由 DetailPage 清零。
     */
    var autoloadStaleRounds: Int = 0

    /**
     * G17 持续加载控制器（在途节流 + 流干涸标记）。
     * 与 [discover] 批次同生命周期：跨路由保留，重进详情页时由 DetailPage reset。
     */
    val autoload = DiscoverAutoloadController()
}

@Composable
fun DiscoverPage() {
    SaltScreen(title = "发现") {
        DiscoverContent()
    }
}

/** 发现页正文内容（供统一工作台 shell 内嵌调用，不再重复包裹 [SaltScreen] 与顶部导航栏）。 */
@Composable
fun DiscoverContent() {
    // 共享内联编辑状态：配置改动即时同步到发现页与右侧隐藏组件抽屉
    LaunchedEffect(PageNav.discoverRefresh) {
        DiscoverEditState.reloadFromDisk()
    }
    val config = DiscoverEditState.config
    val editing = DiscoverEditState.editing
    val drawerExpanded = DiscoverEditState.drawerExpanded
    var fmStation by remember { mutableStateOf(config.fmStationIndex) }
    var reloadTick by remember { mutableStateOf(0) }

    // 外层统一接管编辑态拖拽排序与缩放手势：所有坐标统一换算到发现页容器局部坐标系，
    // 杜绝滚动/窗口偏移导致的「乱飞」，且跨列换位或切换通栏时手势永不中断！
    val slotBounds = remember { mutableStateMapOf<String, Rect>() }
    val emptySlotBounds = remember { mutableStateMapOf<String, Pair<Rect, Int>>() }
    val closeBounds = remember { mutableStateMapOf<String, Rect>() }
    val handleBounds = remember { mutableStateMapOf<String, Rect>() }
    var containerCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragPointerLocal by remember { mutableStateOf<Offset?>(null) }
    var grabOffsetFromTopLeft by remember { mutableStateOf(Offset.Zero) }
    var resizingId by remember { mutableStateOf<String?>(null) }
    val density = LocalDensity.current

    fun toLocalRect(child: LayoutCoordinates): Rect? {
        val parent = containerCoords ?: return null
        if (!parent.isAttached || !child.isAttached) return null
        return runCatching { parent.localBoundingBoxOf(child, clipBounds = false) }.getOrNull()
    }

    // 退出编辑态时自动复位拖拽/缩放状态
    LaunchedEffect(editing) {
        if (!editing) {
            draggingId = null
            dragPointerLocal = null
            grabOffsetFromTopLeft = Offset.Zero
            resizingId = null
        }
    }

    // 游标在 DiscoverSession.playNum（跨路由保留），本页读写它

    // 5 个区块全部使用全局会话：从有声书/详情等子页返回主页时，组合重建不丢失已加载内容，
    // 也不会触发强制刷新（只有显式点重试 reloadTick > 0 或切档/换一批才会重拉）。
    val daily = DiscoverSession.daily
    val discover = DiscoverSession.discover
    val newSongs = DiscoverSession.newSongs
    val newAlbums = DiscoverSession.newAlbums
    val fm = DiscoverSession.fm
    /**
     * FM 会话：记住续流游标（上一首）与已听 hash。
     *
     * 用 `mutableStateOf` 持有（并同步写回 [DiscoverSession.fmSession]）：
     * 切档时在事件回调里同步换新 Session，同时子页往返后仍保留原有游标与去重集合。
     */
    var fmSession by remember {
        mutableStateOf(
            DiscoverSession.fmSession?.takeIf { it.stationIndex == fmStation }
                ?: PersonalFm.Session(fmStation).also { DiscoverSession.fmSession = it },
        )
    }

    // 一次性加载 + 恢复隐藏组件时按需补拉：先确保边车就绪，再按 visible 顺序请求。
    // reloadTick == 0（首次进入或从子页返回）时跳过已有 Success 数据的区块，避免强制刷新。
    LaunchedEffect(reloadTick, config.visible) {
        if (!SidecarManager.isRunning()) {
            runCatching { SidecarManager.ensureStarted() }
        }
        if (reloadTick > 0) { DiscoverEditState.reloadFromDisk() }
        val activeCfg = DiscoverEditState.config
        fmStation = activeCfg.fmStationIndex
        val forceReload = reloadTick > 0

        val visible = activeCfg.visible
        if ("daily" in visible && (forceReload || daily.value !is Async.Success)) {
            // 接口失败 ≠ 确实没有（2026-12-13，见 discoverSectionList）：失败进 Failure 分支，显示「加载失败 + 点击重试」。
            daily.load { discoverSectionList(DiscoverApi.dailyRecommend()) }
        }
        if ("discover" in visible) {
            if (discover.value is Async.Success) {
                // 路由往返（子页进出）/配置重读：批次已在会话里，直接保留，不重拉——
                // 重拉 homeDiscover 会拿新一批，区块被刷新替代（用户报告的回归）
            } else {
                val playNum = DiscoverSession.playNum
                discover.load { runCatching { DiscoverApi.homeDiscover(playNum) }.getOrDefault(emptyList()) }
            }
        }
        if ("newSongs" in visible && (forceReload || newSongs.value !is Async.Success)) {
            newSongs.load { discoverSectionList(DiscoverApi.newSongs()) }
        }
        if ("newAlbums" in visible && (forceReload || newAlbums.value !is Async.Success)) {
            newAlbums.load { discoverSectionList(DiscoverApi.newAlbums()) }
        }
        if ("fm" in visible && (forceReload || fm.value !is Async.Success)) {
            // 捕获成局部变量：load 的 block 跑在后台线程，不读 Compose 状态
            val session = fmSession
            fm.load { loadFmBatch(session) }
        }
        if ("recentHistory" in visible && (forceReload || DiscoverSession.recentHistory.value !is Async.Success)) {
            DiscoverSession.recentHistory.load {
                val page = ExploreApi.historyPage(null)
                if (page.failed) throw IllegalStateException(KugouApi.lastError ?: "加载播放历史失败")
                page.entries.map { it.song }.distinctBy {
                    it.hash.ifBlank { it.albumAudioId.ifBlank { "${it.title}-${it.singer}" } }
                }
            }
        }
        if ("listenTop" in visible && (forceReload || DiscoverSession.listenTop.value !is Async.Success)) {
            DiscoverSession.listenTop.load {
                val r = ListenStatsApi.fetchListenRanking(0)
                if (r.failed) throw IllegalStateException(KugouApi.lastError ?: "加载本周听歌榜失败")
                r.songs
            }
        }
        if ("squarePlaylists" in visible && (forceReload || DiscoverSession.squarePlaylists.value !is Async.Success)) {
            DiscoverSession.squarePlaylists.load {
                val p = SquareApi.playlists(categoryId = "0", page = 1, pageSize = 12)
                if (p.failed) throw IllegalStateException(KugouApi.lastError ?: "加载精选歌单失败")
                p.items
            }
        }
        if ("ranks" in visible && (forceReload || DiscoverSession.ranks.value !is Async.Success)) {
            DiscoverSession.ranks.load { KugouApi.ranks() }
        }
        if ("audiobooks" in visible && (forceReload || DiscoverSession.audiobooks.value !is Async.Success)) {
            DiscoverSession.audiobooks.load {
                val r = LongaudioApi.fetchDaily()
                if (r.failed) throw IllegalStateException(r.error ?: "加载有声书推荐失败")
                r.items
            }
        }
        if ("myPlaylists" in visible && (forceReload || DiscoverSession.myPlaylists.value !is Async.Success)) {
            DiscoverSession.myPlaylists.load {
                if (!AuthStore.isLoggedIn) emptyList()
                else KugouApi.userPlaylists()
            }
        }
    }

    fun liveDragOffsetFor(id: String): Offset {
        if (draggingId != id) return Offset.Zero
        val ptr = dragPointerLocal ?: return Offset.Zero
        val slotTopLeft = slotBounds[id]?.topLeft ?: return Offset.Zero
        return (ptr - grabOffsetFromTopLeft) - slotTopLeft
    }

    val onRefreshDiscover: () -> Unit = {
        val consumed = (discover.value as? Async.Success)?.value?.size ?: 0
        val playNum = DiscoverSession.playNum + consumed
        DiscoverSession.playNum = playNum
        discover.load { runCatching { DiscoverApi.homeDiscover(playNum) }.getOrDefault(emptyList()) }
    }

    // 记录当前生效总栏数与二维网格单元格度量，供拖拽任意格落位与缩放吸附复用
    var activePageColumns by remember { mutableStateOf(2) }
    var activeGridCols by remember { mutableStateOf(8) }
    var activeCellWPx by remember { mutableStateOf(120f) }
    var activeCellHPx by remember { mutableStateOf(with(density) { 72.dp.toPx() }) }
    var activeGapPx by remember { mutableStateOf(with(density) { 12.dp.toPx() }) }
    var activeInsetPx by remember { mutableStateOf(with(density) { 24.dp.toPx() }) }
    var dragPreviewPlacement by remember { mutableStateOf<DiscoverConfig.GridPlacement?>(null) }

    val editGestureMod = if (editing) {
        Modifier
            .onGloballyPositioned { containerCoords = it }
            .pointerInput(editing) {
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downLocal = down.position
                    val visibleIds = DiscoverEditState.config.visible

                    // 点在左上角「×」上时放行给按钮自己的 clickable
                    if (closeBounds.any { (cid, rect) -> cid in visibleIds && rect.contains(downLocal) }) {
                        return@awaitEachGesture
                    }

                    // 1. 命中右下角圆弧缩放手柄：按二维网格步进吸附（1x1 / 2x2 / 2x4 / 4x2 / 4x4 / 8x2 / 8x4，3栏自动夹紧为 6）
                    val resizeHitId = handleBounds.entries.firstOrNull { (hid, rect) ->
                        hid in visibleIds && rect.inflate(8f).contains(downLocal)
                    }?.key
                    if (resizeHitId != null) {
                        down.consume()
                        resizingId = resizeHitId
                        val pageCols = activePageColumns.coerceIn(1, 4)
                        val gridCols = activeGridCols.coerceAtLeast(1)
                        val curMap = bentoAutoPack(
                            ids = visibleIds,
                            pageColumns = pageCols,
                            existing = DiscoverEditState.config.gridLayoutFor(pageCols),
                            sizeOf = { DiscoverEditState.config.sizeOf(it) },
                        )
                        val startP = curMap[resizeHitId] ?: DiscoverConfig.GridPlacement(0, 0, 2, 2)
                        var moved = false
                        var lastW = startP.w
                        var lastH = startP.h
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val curLocal = change.position
                                if (!moved && (curLocal - downLocal).getDistance() > slop) moved = true
                                if (moved) {
                                    change.consume()
                                    val curRect = slotBounds[resizeHitId] ?: continue
                                    val pitchX = (activeCellWPx + activeGapPx).coerceAtLeast(16f)
                                    val pitchY = (activeCellHPx + activeGapPx).coerceAtLeast(16f)
                                    val rawW = ((curLocal.x - curRect.left + activeGapPx * 0.5f) / pitchX).toInt()
                                    val rawH = ((curLocal.y - curRect.top + activeGapPx * 0.5f) / pitchY).toInt()
                                    val nextW = when {
                                        rawW <= 1 -> 1
                                        rawW <= 3 -> 2.coerceAtMost(gridCols)
                                        rawW <= 5 -> 4.coerceAtMost(gridCols)
                                        else -> gridCols
                                    }
                                    val nextH = when {
                                        rawH <= 1 && nextW == 1 -> 1
                                        rawH <= 3 -> 2
                                        else -> 4
                                    }
                                    if (nextW != lastW || nextH != lastH) {
                                        lastW = nextW
                                        lastH = nextH
                                        DiscoverEditState.resizeGridItem(resizeHitId, nextW, nextH, pageCols)
                                    }
                                }
                            }
                            if (!moved) {
                                val cycle = listOf(
                                    1 to 1,
                                    2 to 2,
                                    2 to 4,
                                    4 to 2,
                                    4 to 4,
                                    gridCols to 2,
                                    gridCols to 4,
                                ).distinct()
                                val idx = cycle.indexOf(startP.w to startP.h)
                                val (nw, nh) = cycle[(idx + 1) % cycle.size]
                                DiscoverEditState.resizeGridItem(resizeHitId, nw, nh, pageCols)
                            }
                        } finally {
                            resizingId = null
                        }
                        return@awaitEachGesture
                    }

                    // 2. 命中卡片主体：长按 220ms 浮起拖拽，任意空白格子实时高亮落点框，松手直接落位
                    val cardHitId = slotBounds.entries.firstOrNull { (cid, rect) ->
                        cid in visibleIds && rect.contains(downLocal)
                    }?.key ?: return@awaitEachGesture

                    var cancelledBeforeLongPress = false
                    withTimeoutOrNull(220L) {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null || !change.pressed) {
                                cancelledBeforeLongPress = true
                                break
                            }
                            if ((change.position - downLocal).getDistance() > slop * 1.4f) {
                                cancelledBeforeLongPress = true
                                break
                            }
                        }
                    }
                    if (cancelledBeforeLongPress) return@awaitEachGesture

                    val pageCols = activePageColumns.coerceIn(1, 4)
                    val gridCols = activeGridCols.coerceAtLeast(1)
                    val curMap = bentoAutoPack(
                        ids = visibleIds,
                        pageColumns = pageCols,
                        existing = DiscoverEditState.config.gridLayoutFor(pageCols),
                        sizeOf = { DiscoverEditState.config.sizeOf(it) },
                    )
                    val startP = curMap[cardHitId] ?: DiscoverConfig.GridPlacement(0, 0, 2, 2)
                    val initialTopLeft = slotBounds[cardHitId]?.topLeft ?: downLocal
                    draggingId = cardHitId
                    grabOffsetFromTopLeft = downLocal - initialTopLeft
                    dragPointerLocal = downLocal
                    dragPreviewPlacement = startP
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            change.consume()
                            val curLocal = change.position
                            dragPointerLocal = curLocal
                            val topLeft = curLocal - grabOffsetFromTopLeft
                            val pitchX = (activeCellWPx + activeGapPx).coerceAtLeast(16f)
                            val pitchY = (activeCellHPx + activeGapPx).coerceAtLeast(16f)
                            val col = ((topLeft.x - activeInsetPx + pitchX * 0.5f) / pitchX)
                                .toInt()
                                .coerceIn(0, (gridCols - startP.w).coerceAtLeast(0))
                            val row = ((topLeft.y + pitchY * 0.5f) / pitchY)
                                .toInt()
                                .coerceAtLeast(0)
                            dragPreviewPlacement = startP.copy(col = col, row = row)
                        }
                        dragPreviewPlacement?.let { target ->
                            DiscoverEditState.moveGridItem(cardHitId, target.col, target.row, pageCols)
                        }
                    } finally {
                        draggingId = null
                        dragPointerLocal = null
                        dragPreviewPlacement = null
                        grabOffsetFromTopLeft = Offset.Zero
                    }
                }
            }
    } else {
        Modifier
    }

    // BoxWithConstraints 算出二维 Bento 网格单元格尺寸与每张卡片坐标，并向下透传 KugouWidgetLayout
    BoxWithConstraints(Modifier.fillMaxWidth().then(editGestureMod)) {
        val columns = discoverEffectiveColumnCount(maxWidth.value, config.columns)
        val gridCols = bentoGridColumns(columns)
        val gapDp = 12f
        val insetDp = 24f
        val contentWidthDp = (maxWidth.value - insetDp * 2f).coerceAtLeast(240f)
        val cellWDp = ((contentWidthDp - gapDp * (gridCols - 1)) / gridCols.toFloat()).coerceAtLeast(28f)
        val cellHDp = 74f

        activePageColumns = columns
        activeGridCols = gridCols
        activeCellWPx = with(density) { cellWDp.dp.toPx() }
        activeCellHPx = with(density) { cellHDp.dp.toPx() }
        activeGapPx = with(density) { gapDp.dp.toPx() }
        activeInsetPx = with(density) { insetDp.dp.toPx() }

        val placements = remember(config.visible, config.cardSizes, config.gridLayouts, columns) {
            bentoAutoPack(
                ids = config.visible,
                pageColumns = columns,
                existing = config.gridLayoutFor(columns),
                sizeOf = { config.sizeOf(it) },
            )
        }
        val contentRows = placements.values.maxOfOrNull { it.row + it.h } ?: 2
        val totalRows = if (editing) contentRows + 2 else contentRows
        val canvasHeightDp = (totalRows * cellHDp + (totalRows - 1).coerceAtLeast(0) * gapDp).coerceAtLeast(cellHDp * 2f)
        val cardCornerDp = config.cardCornerDp.coerceIn(
            DiscoverConfig.MIN_CARD_CORNER_DP,
            DiscoverConfig.MAX_CARD_CORNER_DP,
        )
        val accentColor = KugouTheme.colors.accent
        val gridLineColor = KugouTheme.colors.line.copy(alpha = if (KugouTheme.colors.isDark) 0.45f else 0.65f)

        Box(
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 96.dp)
                .padding(horizontal = insetDp.dp)
                .height(canvasHeightDp.dp),
        ) {
            // 编辑态：绘制虚线网格底纹与实时落点高亮框
            if (editing) {
                Canvas(Modifier.fillMaxWidth().height(canvasHeightDp.dp)) {
                    val cW = activeCellWPx
                    val cH = activeCellHPx
                    val gap = activeGapPx
                    val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)
                    val corner = CornerRadius(cardCornerDp.dp.toPx(), cardCornerDp.dp.toPx())
                    for (r in 0 until totalRows) {
                        for (c in 0 until gridCols) {
                            drawRoundRect(
                                color = gridLineColor,
                                topLeft = Offset(c * (cW + gap), r * (cH + gap)),
                                size = Size(cW, cH),
                                cornerRadius = corner,
                                style = Stroke(width = 1.dp.toPx(), pathEffect = dash),
                            )
                        }
                    }
                    dragPreviewPlacement?.let { p ->
                        val px = p.col * (cW + gap)
                        val py = p.row * (cH + gap)
                        val pw = p.w * cW + (p.w - 1) * gap
                        val ph = p.h * cH + (p.h - 1) * gap
                        drawRoundRect(
                            color = accentColor.copy(alpha = 0.16f),
                            topLeft = Offset(px, py),
                            size = Size(pw, ph),
                            cornerRadius = corner,
                        )
                        drawRoundRect(
                            color = accentColor.copy(alpha = 0.85f),
                            topLeft = Offset(px, py),
                            size = Size(pw, ph),
                            cornerRadius = corner,
                            style = Stroke(width = 1.8.dp.toPx()),
                        )
                    }
                }
            }

            // 按二维网格坐标 (col, row, w, h) 精准摆放每一张卡片
            config.visible.forEach { id ->
                val p = placements[id] ?: return@forEach
                val xDp = p.col * (cellWDp + gapDp)
                val yDp = p.row * (cellHDp + gapDp)
                val wDp = p.w * cellWDp + (p.w - 1) * gapDp
                val hDp = p.h * cellHDp + (p.h - 1) * gapDp
                val isFm = id == "fm"
                val spanApprox = ((p.w.toFloat() / gridCols.toFloat()) * columns).toInt().coerceIn(1, columns)
                val derivedSize = DiscoverConfig.CardSize.ofSpan(
                    spanCols = spanApprox,
                    tall = p.h >= 4,
                    pageColumns = columns,
                )
                val cardLayout = KugouWidgetLayout(
                    pageColumns = columns,
                    spanColumns = spanApprox,
                    availableWidthDp = wDp,
                    cardSize = derivedSize,
                    gridColumns = gridCols,
                    gridW = p.w,
                    gridH = p.h,
                    availableHeightDp = hDp,
                )

                Box(
                    Modifier
                        .offset(x = xDp.dp, y = yDp.dp)
                        .width(wDp.dp)
                        .heightIn(min = hDp.dp, max = hDp.dp)
                        .zIndex(if (draggingId == id || resizingId == id) 30f else 1f),
                ) {
                    EditableDiscoverCard(
                        id = id,
                        editing = editing,
                        isDragging = draggingId == id,
                        isResizing = resizingId == id,
                        dragOffset = liveDragOffsetFor(id),
                        horizontalInset = 0.dp,
                        cornerRadius = cardCornerDp.dp,
                        cardSize = derivedSize,
                        resizable = !isFm,
                        onCoordsChanged = { toLocalRect(it)?.let { r -> slotBounds[id] = r } },
                        onCloseCoordsChanged = { toLocalRect(it)?.let { r -> closeBounds[id] = r } },
                        onHandleCoordsChanged = { toLocalRect(it)?.let { r -> handleBounds[id] = r } },
                        onHide = {
                            slotBounds.remove(id)
                            closeBounds.remove(id)
                            handleBounds.remove(id)
                            DiscoverEditState.hideSection(id)
                        },
                    ) {
                        CompositionLocalProvider(
                            LocalSaltCardCornerDp provides cardCornerDp,
                        ) {
                            if (isFm) {
                                FmHeroWaveCard(
                                    state = fm.value,
                                    stationIndex = fmStation,
                                    onPlay = { songs, startIdx ->
                                        fmSession.markPlayed(songs)
                                        val continuation = DiscoverSession.ensureFmContinuation(fmSession)
                                        playSongsFromQueue(
                                            queue = songs,
                                            index = startIdx,
                                            needMore = { continuation.extend(syncHostQueue = true) },
                                            queueSource = ActiveQueueSource.PersonalFm,
                                        )
                                    },
                                    onSwitchStation = { next ->
                                        fmStation = next
                                        val nextCfg = config.copy(fmStationIndex = next)
                                        DiscoverEditState.apply(nextCfg)
                                        val fresh = PersonalFm.Session(next)
                                        fmSession = fresh
                                        DiscoverSession.fmSession = fresh
                                        DiscoverSession.fmContinuation = null
                                        fm.load { loadFmBatch(fresh) }
                                    },
                                    onRetry = { reloadTick++ },
                                    onLoadMore = {
                                        val continuation = DiscoverSession.ensureFmContinuation(fmSession)
                                        cn.spw.kugou.lite.sidecar.ApiExec.run {
                                            continuation.extend(syncHostQueue = false)
                                        }
                                    },
                                )
                            } else {
                                CompositionLocalProvider(
                                    LocalKugouWidgetLayout provides cardLayout,
                                    LocalSaltCardFillHeight provides true,
                                ) {
                                    SectionContent(
                                        id = id,
                                        cardSize = derivedSize,
                                        daily = daily.value,
                                        discover = discover.value,
                                        newSongs = newSongs.value,
                                        newAlbums = newAlbums.value,
                                        onRetry = { reloadTick++ },
                                        onRefreshDiscover = onRefreshDiscover,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    // 登记发现页快捷操作到右侧悬浮栏：常态为「刷新 / 编辑」，编辑态切换为「展开隐藏组件 / 完成」
    LaunchedEffect(editing, drawerExpanded) {
        HubRailState.update(
            ownerKey = if (editing) "discover-edit" else "discover",
            newItems = if (editing) {
                listOf(
                    HubRailItem(
                        label = "组件",
                        icon = DiscoverDrawerToggleIcon,
                        selected = drawerExpanded,
                        isAction = true,
                        onClick = { DiscoverEditState.toggleDrawer() },
                    ),
                    HubRailItem(
                        label = "完成",
                        icon = GameIcons.Check,
                        selected = false,
                        isAction = true,
                        onClick = { DiscoverEditState.exit() },
                    ),
                )
            } else {
                listOf(
                    HubRailItem(
                        label = "刷新",
                        icon = GameIcons.Refresh,
                        isAction = true,
                        onClick = { reloadTick++ },
                    ),
                    HubRailItem(
                        label = "编辑",
                        icon = GameIcons.Edit,
                        isAction = true,
                        onClick = { DiscoverEditState.enter(expandDrawer = false) },
                    ),
                )
            },
        )
    }
}

/** 发现页瀑布流分组渲染（支持内联编辑态的实时拖拽换位、单卡隐藏与实时圆弧缩放）。 */
@Composable
private fun DiscoverMasonryGroup(
    ids: List<String>,
    columns: Int,
    contentWidthDp: Float,
    config: DiscoverConfig.Config,
    editing: Boolean,
    draggingId: String?,
    resizingId: String?,
    dragOffsetFor: (String) -> Offset,
    daily: Async<List<Song>>,
    discover: Async<List<Song>>,
    newSongs: Async<List<Song>>,
    newAlbums: Async<List<AlbumBriefState>>,
    onCoordsChanged: (String, LayoutCoordinates) -> Unit,
    onCloseCoordsChanged: (String, LayoutCoordinates) -> Unit,
    onHandleCoordsChanged: (String, LayoutCoordinates) -> Unit,
    onHide: (String) -> Unit,
    onRetry: () -> Unit,
    onRefreshDiscover: () -> Unit,
) {
    if (ids.isEmpty()) return
    val effectiveCols = if (config.columns == 0 && ids.size == 4 && columns == 3) 2 else columns
    val flowColumns = discoverBalancedFlowColumns(ids, effectiveCols) { id ->
        estimateDiscoverWidgetHeightWeight(id, config.sizeOf(id))
    }
    val groupElevated = (draggingId != null && draggingId in ids) || (resizingId != null && resizingId in ids)
    Row(
        Modifier
            .fillMaxWidth()
            .zIndex(if (groupElevated) 30f else 1f)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        flowColumns.forEach { column ->
            val colElevated = (draggingId != null && draggingId in column) || (resizingId != null && resizingId in column)
            Column(
                Modifier
                    .weight(1f)
                    .zIndex(if (colElevated) 30f else 1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                column.forEach { id ->
                    val size = config.sizeOf(id)
                    EditableDiscoverCard(
                        id = id,
                        editing = editing,
                        isDragging = draggingId == id,
                        isResizing = resizingId == id,
                        dragOffset = dragOffsetFor(id),
                        horizontalInset = 0.dp,
                        cornerRadius = 8.dp,
                        cardSize = size,
                        resizable = true,
                        onCoordsChanged = { onCoordsChanged(id, it) },
                        onCloseCoordsChanged = { onCloseCoordsChanged(id, it) },
                        onHandleCoordsChanged = { onHandleCoordsChanged(id, it) },
                        onHide = { onHide(id) },
                    ) {
                        val colW = ((contentWidthDp - 10f * (effectiveCols - 1)) / effectiveCols.toFloat()).coerceAtLeast(180f)
                        val masonryLayout = KugouWidgetLayout(
                            pageColumns = effectiveCols,
                            spanColumns = 1,
                            availableWidthDp = colW,
                            cardSize = size,
                        )
                        CompositionLocalProvider(LocalKugouWidgetLayout provides masonryLayout) {
                            SectionContent(
                                id = id,
                                cardSize = size,
                                daily = daily,
                                discover = discover,
                                newSongs = newSongs,
                                newAlbums = newAlbums,
                                onRetry = onRetry,
                                onRefreshDiscover = onRefreshDiscover,
                            )
                        }
                    }
                }
            }
        }
        // 当单张 1 列卡片夹在两张通栏卡片之间时，右侧补齐空列占位，避免「标准·1列」被错误拉宽成通栏
        if (effectiveCols > flowColumns.size) {
            repeat(effectiveCols - flowColumns.size) {
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

/**
 * 主页顶部单行导航栏（结构参考桌面音乐端）：
 * 左侧「主页 / 我的音乐 / 排行榜 / 更多 ▾」+ 中间胶囊搜索框 + 右侧「听歌识别 / 头像 / 设置」。
 * 配色完全沿用 Salt Player 宿主主题（[KugouTheme.colors]）。
 */
@Composable
private fun DiscoverTopBar(compact: Boolean) {
    val c = KugouTheme.colors
    var moreExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
    ) {
        // 左侧主导航
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            NavPillItem(label = "主页", active = true, onClick = {})
            NavPillItem(label = "我的音乐", active = false, onClick = { PageNav.go(KugouLiteTab.Playlists) })
            NavPillItem(label = "排行榜", active = false, onClick = { PageNav.go(KugouLiteTab.Ranks) })
            Box {
                NavPillItem(
                    label = "更多 ▾",
                    active = moreExpanded,
                    onClick = { moreExpanded = true },
                )
                SaltPopupMenu(
                    expanded = moreExpanded,
                    onDismissRequest = { moreExpanded = false },
                ) {
                    SaltPopupMenuItem(
                        text = "搜索",
                        icon = GameIcons.Search,
                        onClick = { moreExpanded = false; PageNav.go(KugouLiteTab.Search) },
                    )
                    SaltPopupMenuItem(
                        text = "每日推荐",
                        icon = KugouIcons.Daily,
                        onClick = { moreExpanded = false; PageNav.openDaily() },
                    )
                    SaltPopupMenuItem(
                        text = "歌单广场",
                        icon = KugouIcons.Square,
                        onClick = { moreExpanded = false; PageNav.openSquare() },
                    )
                    SaltPopupMenuItem(
                        text = "播放历史",
                        icon = GameIcons.History,
                        onClick = { moreExpanded = false; PageNav.openHistory() },
                    )
                    SaltPopupMenuItem(
                        text = "有声书",
                        icon = GameIcons.Audiobook,
                        onClick = { moreExpanded = false; PageNav.openAudiobook() },
                    )
                }
            }
        }

        // 中间胶囊搜索框（自适应伸缩）
        Row(
            modifier = Modifier
                .weight(1f)
                .widthIn(min = 36.dp, max = 380.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(c.subtle)
                .border(1.dp, c.line, RoundedCornerShape(20.dp))
                .clickable { PageNav.go(KugouLiteTab.Search) }
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            KugouIcon(GameIcons.Search, size = 14.dp, tint = c.muted)
            if (!compact) {
                BasicText(
                    text = "搜索歌曲、歌手、专辑…",
                    style = TextStyle(color = c.faint, fontSize = 13.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 右侧快捷操作
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp),
        ) {
            if (!compact) {
                NavPillItem(
                    label = "听歌识别",
                    active = false,
                    onClick = { PageNav.openRecognize() },
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(c.subtle)
                        .clickable { PageNav.openRecognize() },
                    contentAlignment = Alignment.Center,
                ) {
                    KugouIcon(GameIcons.Recognize, size = 15.dp, tint = c.muted)
                }
            }

            // 圆形用户头像（已登录显示昵称首字 → 听歌数据，未登录显示图标 → 登录页）
            val loggedIn = AuthStore.isLoggedIn
            val initial = AuthStore.nickname?.trim()?.take(1)?.uppercase()
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(if (loggedIn) c.accent.copy(alpha = 0.22f) else c.subtle)
                    .border(
                        width = 1.dp,
                        color = if (loggedIn) c.accent.copy(alpha = 0.50f) else c.line,
                        shape = CircleShape,
                    )
                    .clickable {
                        if (loggedIn) PageNav.openUserStats() else PageNav.go(KugouLiteTab.Login)
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (loggedIn && !initial.isNullOrEmpty()) {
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

            NavPillItem(
                label = "设置",
                active = false,
                onClick = { PageNav.go(KugouLiteTab.Settings) },
            )
        }
    }
}

/** 顶部导航项：选中态为柔和圆角胶囊，未选中为克制的次级文字。 */
@Composable
private fun NavPillItem(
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

/** 私人 FM Hero 横幅（独占整行，沿用宿主配色，右侧唱片盘视觉）。 */
@Composable
private fun FmCard(
    state: Async<List<Song>>,
    stationIndex: Int,
    onPlay: (List<Song>) -> Unit,
    onSwitchStation: (Int) -> Unit,
    onRetry: () -> Unit,
) {
    val c = KugouTheme.colors
    val stationLabel = PersonalFm.stations.getOrElse(stationIndex) { PersonalFm.stations[0] }.label
    val heroBrush = Brush.horizontalGradient(
        colors = listOf(
            c.accent.copy(alpha = if (c.isDark) 0.14f else 0.08f),
            Color.Transparent,
            c.accent.copy(alpha = if (c.isDark) 0.06f else 0.03f),
        ),
    )

    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(heroBrush)
                .padding(horizontal = 24.dp, vertical = 20.dp),
        ) {
            when (val s = state) {
                is Async.Idle, is Async.Loading -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FmHeaderBadges(stationLabel) {
                            onSwitchStation((stationIndex + 1) % PersonalFm.stations.size)
                        }
                        BasicText(
                            text = "你的无限电台",
                            style = TextStyle(color = c.text, fontSize = 22.sp, fontWeight = FontWeight.Bold),
                        )
                        BasicText(
                            text = "正在获取私人 FM…",
                            style = TextStyle(color = c.muted, fontSize = 13.sp),
                        )
                    }
                }
                is Async.Failure -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FmHeaderBadges(stationLabel) {
                            onSwitchStation((stationIndex + 1) % PersonalFm.stations.size)
                        }
                        BasicText(
                            text = "你的无限电台",
                            style = TextStyle(color = c.text, fontSize = 22.sp, fontWeight = FontWeight.Bold),
                        )
                        BasicText(
                            text = "加载失败：${s.message}",
                            style = TextStyle(color = c.muted, fontSize = 13.sp),
                        )
                        SaltButton(text = "重新加载", icon = GameIcons.Refresh, onClick = onRetry)
                    }
                }
                is Async.Success -> {
                    val songs = s.value
                    if (songs.isEmpty() && KugouApi.lastNeedsLogin) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            FmHeaderBadges(stationLabel) {
                                onSwitchStation((stationIndex + 1) % PersonalFm.stations.size)
                            }
                            LoginHint()
                        }
                    } else if (songs.isEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            FmHeaderBadges(stationLabel) {
                                onSwitchStation((stationIndex + 1) % PersonalFm.stations.size)
                            }
                            StateHint("暂无推荐")
                        }
                    } else {
                        val first = songs.first()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f).padding(end = 20.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FmHeaderBadges(stationLabel) {
                                    onSwitchStation((stationIndex + 1) % PersonalFm.stations.size)
                                }
                                BasicText(
                                    text = "你的无限电台",
                                    style = TextStyle(
                                        color = c.text,
                                        fontSize = 22.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    maxLines = 1,
                                )
                                BasicText(
                                    text = "${first.title} · ${first.singer} · ${songs.size} 首待播",
                                    style = TextStyle(color = c.muted, fontSize = 13.sp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(4.dp))
                                SaltButton(
                                    text = "开始播放",
                                    icon = GameIcons.Play,
                                    primary = true,
                                    onClick = { onPlay(songs) },
                                )
                            }

                            // 右侧圆形唱片视觉（复用真实首曲封面）
                            Box(
                                modifier = Modifier
                                    .size(104.dp)
                                    .clip(CircleShape)
                                    .background(c.subtle)
                                    .border(2.dp, c.accent.copy(alpha = 0.28f), CircleShape)
                                    .clickable { onPlay(songs) },
                                contentAlignment = Alignment.Center,
                            ) {
                                CoverBox(
                                    first.coverUrl(240),
                                    100,
                                    50,
                                    label = "${first.title} - ${first.singer}",
                                )
                                // 唱片中心孔
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .background(if (c.isDark) Color(0xFF141519) else Color(0xFFF3F4F6))
                                        .border(1.dp, c.line, CircleShape),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 私人 FM 顶部标签行：小胶囊徽标 + 可点击切档。 */
@Composable
private fun FmHeaderBadges(
    stationLabel: String,
    onSwitchStation: () -> Unit,
) {
    val c = KugouTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(c.accent.copy(alpha = 0.16f))
                .padding(horizontal = 8.dp, vertical = 2.dp),
        ) {
            BasicText(
                text = "私人 FM",
                style = TextStyle(
                    color = c.accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
        BasicText(
            text = "$stationLabel ⇄",
            style = TextStyle(color = c.muted, fontSize = 12.sp),
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onSwitchStation)
                .padding(horizontal = 4.dp, vertical = 2.dp),
        )
    }
}

/** 单个歌曲类区块（按 id 分发）。 */
@Composable
private fun SectionContent(
    id: String,
    cardSize: DiscoverConfig.CardSize = DiscoverConfig.CardSize.Standard,
    daily: Async<List<Song>>,
    discover: Async<List<Song>>,
    newSongs: Async<List<Song>>,
    newAlbums: Async<List<AlbumBriefState>>,
    onRetry: () -> Unit,
    /** 刷歌推荐的手动刷新（换一批）；其它区块为 null。 */
    onRefreshDiscover: () -> Unit = {},
) {
    when (id) {
        "daily" -> SongSection("每日推荐", id, daily, onRetry, cardSize = cardSize)
        "discover" -> SongSection("刷歌推荐", id, discover, onRetry, onRefresh = onRefreshDiscover, cardSize = cardSize)
        "newSongs" -> SongSection("新歌速递", id, newSongs, onRetry, cardSize = cardSize)
        "newAlbums" -> AlbumSection("新碟上架", id, newAlbums, onRetry, cardSize = cardSize)
        "recentHistory" -> RecentHistorySection(DiscoverSession.recentHistory.value, onRetry, cardSize = cardSize)
        "listenTop" -> ListenTopSection(DiscoverSession.listenTop.value, onRetry, cardSize = cardSize)
        "squarePlaylists" -> SquarePlaylistsSection(DiscoverSession.squarePlaylists.value, onRetry, cardSize = cardSize)
        "ranks" -> RanksWidgetSection(DiscoverSession.ranks.value, onRetry, cardSize = cardSize)
        "audiobooks" -> AudiobooksWidgetSection(DiscoverSession.audiobooks.value, onRetry, cardSize = cardSize)
        "quickShortcuts" -> QuickShortcutsWidgetCard(cardSize = cardSize)
        "recentPlaylists" -> RecentPlaylistsSection(cardSize = cardSize)
        "myPlaylists" -> MyPlaylistsWidgetSection(DiscoverSession.myPlaylists.value, onRetry, cardSize = cardSize)
        "cacheStatus" -> CacheStatusWidgetCard(cardSize = cardSize)
        else -> if (cn.spw.kugou.lite.sidecar.CustomWidgetStore.isCustomId(id)) {
            CustomWidgetSection(id, cardSize = cardSize)
        }
    }
}

/** 预估发现页卡片在瀑布流中的相对高度权重，用于最短列优先均衡分配。 */
private fun estimateDiscoverWidgetHeightWeight(id: String, size: DiscoverConfig.CardSize): Int {
    val tall = size.tall
    return when (id) {
        "quickShortcuts" -> if (tall) 4 else 3
        "cacheStatus" -> if (tall) 4 else 3
        "recentPlaylists" -> if (cn.spw.kugou.lite.sidecar.RecentPlaylistStore.entries.isEmpty()) 2 else if (tall) 6 else 4
        "myPlaylists", "squarePlaylists", "ranks", "audiobooks", "newAlbums" -> if (tall) 7 else 5
        "daily", "discover", "newSongs", "recentHistory", "listenTop" -> if (tall) 8 else 5
        else -> {
            val spec = cn.spw.kugou.lite.sidecar.CustomWidgetStore.find(id)
            when (spec?.type) {
                "shortcuts", "note" -> if (tall) 5 else 3
                "playlist", "rank", "search" -> if (tall) 8 else 5
                "kotlin", "code" -> if (tall) 7 else 4
                else -> if (tall) 6 else 4
            }
        }
    }
}

/** 歌曲类区块：加载/失败/空态 + 自适应尺寸卡片（标准 4 首 / 加长 7 首 / 宽幅 2×2 / 大号 2×4）。 */
@Composable
private fun SongSection(
    title: String,
    id: String,
    state: Async<List<Song>>,
    onRetry: () -> Unit,
    /** 非空时成功态标题栏显示「换一批」。 */
    onRefresh: (() -> Unit)? = null,
    cardSize: DiscoverConfig.CardSize = DiscoverConfig.CardSize.Standard,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> {
            SaltCard(Modifier.fillMaxWidth()) {
                StateHint("正在加载…")
            }
        }
        is Async.Failure -> {
            SaltCard(Modifier.fillMaxWidth()) {
                StateHint("加载失败：${s.message}") {
                    Text3("点击重试", color = KugouTheme.colors.text, modifier = Modifier.clickable { onRetry() })
                }
            }
        }
        is Async.Success -> {
            val all = s.value
            when {
                all.isEmpty() && KugouApi.lastNeedsLogin -> {
                    SaltCard(Modifier.fillMaxWidth()) { LoginHint() }
                }
                all.isEmpty() -> Unit // 折叠，不占高度
                else -> {
                    val layout = LocalKugouWidgetLayout.current
                    DiscoverSectionCard(
                        title = title,
                        songs = all.take(layout.recommendedSongCount),
                        allSongs = all,
                        // 「每日推荐」区块进每日推荐页（含风格/历史）；其余区块进统一详情页
                        onMore = {
                            if (id == "daily") PageNav.openDaily()
                            // 刷歌推荐：批次随帧传给详情页复用（重拉会拿到新一批，见 PageNav.Frame.discoverBatch）
                            else PageNav.openDiscoverDetail(id, title, all)
                        },
                        onPick = { list, index ->
                            val src = if (id == "discover") ActiveQueueSource.Discover else ActiveQueueSource.Other
                            val jump: () -> Unit = if (id == "daily") {
                                { PageNav.openDaily() }
                            } else {
                                { PageNav.openDiscoverDetail(id, title, all) }
                            }
                            playSongsFromQueue(list, index, queueSource = src, sourceLabel = title, sourceAction = jump)
                        },
                        onRefresh = onRefresh,
                        columns = layout.recommendedSongColumns,
                    )
                }
            }
        }
    }
}

/**
 * N12：解析专辑卡片的导航目标。
 *
 * 为什么抽纯函数：组合树无法单测，导航解析（下标越界 / id 为空 → 不导航）
 * 是点击行为里唯一值得钉住的逻辑；AlbumPickNavigationTest 锁定它。
 *
 * @return (albumId, 专辑名)；条目不存在或 albumId 为空返回 null（不导航）。
 */
internal fun albumNavigationTarget(albums: List<AlbumBriefState>, index: Int): Pair<String, String>? {
    val a = albums.getOrNull(index) ?: return null
    if (a.id.isBlank()) return null
    return a.id to a.name
}

/** 专辑类区块：自适应尺寸封面网格（标准 3 张 / 加长 6 张 / 宽幅 6 张通栏 / 大号 12 张通栏）。 */
@Composable
private fun AlbumSection(
    title: String,
    id: String,
    state: Async<List<AlbumBriefState>>,
    onRetry: () -> Unit,
    cardSize: DiscoverConfig.CardSize = DiscoverConfig.CardSize.Standard,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> {
            SaltCard(Modifier.fillMaxWidth()) { StateHint("正在加载…") }
        }
        is Async.Failure -> {
            SaltCard(Modifier.fillMaxWidth()) {
                StateHint("加载失败：${s.message}") {
                    Text3("点击重试", color = KugouTheme.colors.text, modifier = Modifier.clickable { onRetry() })
                }
            }
        }
        is Async.Success -> {
            val all = s.value
            when {
                all.isEmpty() && KugouApi.lastNeedsLogin -> {
                    SaltCard(Modifier.fillMaxWidth()) { LoginHint() }
                }
                all.isEmpty() -> Unit
                else -> AlbumSectionCard(
                    title = title,
                    albums = all.take(cardSize.albumCount),
                    allAlbums = all,
                    onMore = { PageNav.openDiscoverDetail(id, title) },
                    columnsPerRow = cardSize.albumColumns,
                    // N12：点击专辑卡片进专辑详情页（复用 PageNav.openAlbum 路由，
                    // 与歌手卡 openArtist / 歌单卡 openPlaylist 行为一致）。
                    // 此前只有 Diag.info 日志 —— 等于点了没反应。
                    onPick = { list, index ->
                        val target = albumNavigationTarget(list, index)
                        if (target != null) {
                            Diag.info("[discover] 点击专辑 ${target.second} → 专辑页")
                            PageNav.openAlbum(target.first, target.second)
                        } else {
                            Diag.warn("[discover] 点击专辑但无有效 id，不导航")
                        }
                    },
                )
            }
        }
    }
}

/** 最近播放小组件：点击直接从历史列表续播，右侧箭头进入完整播放历史。 */
@Composable
private fun RecentHistorySection(
    state: Async<List<Song>>,
    onRetry: () -> Unit,
    cardSize: DiscoverConfig.CardSize,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> SaltCard(Modifier.fillMaxWidth()) { StateHint("正在加载最近播放…") }
        is Async.Failure -> SaltCard(Modifier.fillMaxWidth()) {
            StateHint("加载失败：${s.message}") {
                Text3("点击重试", color = KugouTheme.colors.text, modifier = Modifier.clickable { onRetry() })
            }
        }
        is Async.Success -> {
            val all = s.value
            val layout = LocalKugouWidgetLayout.current
            when {
                all.isEmpty() && !AuthStore.isLoggedIn -> SaltCard(Modifier.fillMaxWidth()) { LoginHint() }
                all.isEmpty() -> SaltCard(Modifier.fillMaxWidth()) { StateHint("暂无播放记录") }
                else -> DiscoverSectionCard(
                    title = "最近播放",
                    songs = all.take(layout.recommendedSongCount),
                    allSongs = all,
                    onMore = { PageNav.openHistory() },
                    onPick = { list, index -> playSongsFromQueue(list, index, sourceLabel = "最近播放", sourceAction = { PageNav.openHistory() }) },
                    onRefresh = onRetry,
                    columns = layout.recommendedSongColumns,
                )
            }
        }
    }
}

/** 本周听歌榜小组件：展示近 7 天高频循环曲目，右侧箭头进入听歌数据页。 */
@Composable
private fun ListenTopSection(
    state: Async<List<ListenStatsApi.RankedSong>>,
    onRetry: () -> Unit,
    cardSize: DiscoverConfig.CardSize,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> SaltCard(Modifier.fillMaxWidth()) { StateHint("正在加载本周听歌榜…") }
        is Async.Failure -> SaltCard(Modifier.fillMaxWidth()) {
            StateHint("加载失败：${s.message}") {
                Text3("点击重试", color = KugouTheme.colors.text, modifier = Modifier.clickable { onRetry() })
            }
        }
        is Async.Success -> {
            val all = s.value
            val layout = LocalKugouWidgetLayout.current
            when {
                all.isEmpty() && !AuthStore.isLoggedIn -> SaltCard(Modifier.fillMaxWidth()) { LoginHint() }
                all.isEmpty() -> SaltCard(Modifier.fillMaxWidth()) { StateHint("本周暂无听歌排行") }
                else -> ListenTopWidgetCard(
                    title = "本周听歌榜",
                    items = all.take(layout.recommendedSongCount),
                    allSongs = all.map { it.song },
                    onMore = { PageNav.openUserStats() },
                    onPick = { list, index -> playSongsFromQueue(list, index, sourceLabel = "本周听歌榜", sourceAction = { PageNav.openUserStats() }) },
                    columns = layout.recommendedSongColumns,
                )
            }
        }
    }
}

/** 精选歌单小组件：展示歌单广场精选封面网格，点击直达歌单详情。 */
@Composable
private fun SquarePlaylistsSection(
    state: Async<List<SquarePlaylist>>,
    onRetry: () -> Unit,
    cardSize: DiscoverConfig.CardSize,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> SaltCard(Modifier.fillMaxWidth()) { StateHint("正在加载精选歌单…") }
        is Async.Failure -> SaltCard(Modifier.fillMaxWidth()) {
            StateHint("加载失败：${s.message}") {
                Text3("点击重试", color = KugouTheme.colors.text, modifier = Modifier.clickable { onRetry() })
            }
        }
        is Async.Success -> {
            val all = s.value
            if (all.isEmpty()) {
                SaltCard(Modifier.fillMaxWidth()) { StateHint("暂无精选歌单") }
            } else {
                CoverGridWidgetCard(
                    title = "精选歌单",
                    items = all.take(cardSize.albumCount).map { pl ->
                        val cover = pl.coverUrl?.replace("{size}", "240")
                        CoverGridItem(
                            id = pl.collectionId,
                            title = pl.name,
                            subtitle = if (pl.playCount > 0) "${SquareApi.playCountText(pl.playCount)}播放" else "",
                            coverUrl = cover,
                            onClick = { PageNav.openPlaylist(pl.collectionId, pl.name, coverUrl = pl.coverUrl?.replace("{size}", "480").orEmpty()) },
                            onPlay = {
                                quickPlayPlaylist(
                                    playlistId = pl.collectionId,
                                    title = pl.name,
                                    coverUrl = cover.orEmpty(),
                                )
                            },
                        )
                    },
                    onMore = { PageNav.openSquare() },
                    onRefresh = onRetry,
                    columnsPerRow = cardSize.albumColumns,
                )
            }
        }
    }
}

/** 发现页小组件与历史歌单页复用的一键播歌单：走高优快车道免进详情页直接开播，并同步记入历史播放歌单。 */
internal fun quickPlayPlaylist(
    playlistId: String,
    title: String,
    coverUrl: String = "",
    declaredCount: Int = 0,
    numericListId: String = "",
) {
    if (playlistId.isBlank()) return
    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
        text = "正在加载「$title」…",
        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
        autoDismissMs = 2000L,
    )
    cn.spw.kugou.lite.sidecar.ApiExec.runInteractive(
        scope = "play:widget",
        cancelPreviousInScope = true,
        interruptBackground = true,
        onResult = { res ->
            val page = res.getOrNull()
            val songs = page?.songs.orEmpty()
            if (songs.isEmpty()) {
                cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                    text = "无法播放「$title」：${KugouApi.lastError ?: "暂无可播曲目"}",
                    tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                )
            } else {
                cn.spw.kugou.lite.sidecar.RecentPlaylistStore.record(
                    playlistId = playlistId,
                    title = title,
                    coverUrl = coverUrl.ifBlank { songs.firstOrNull()?.coverUrl(240).orEmpty() },
                    declaredCount = maxOf(declaredCount, page?.total ?: songs.size),
                    numericListId = numericListId,
                )
                playSongsFromQueue(
                    queue = songs,
                    index = 0,
                    sourceLabel = title,
                    sourceAction = { PageNav.openPlaylist(playlistId, title, declaredCount, numericListId, coverUrl) },
                )
            }
        },
    ) {
        KugouApi.playlistSongPage(playlistId, page = 1, pageSize = 50, listId = numericListId)
    }
}

/** 发现页小组件悬停一键播榜单：走高优快车道免进详情页直接开播。 */
private fun quickPlayRank(rankId: String, title: String) {
    if (rankId.isBlank()) return
    cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
        text = "正在加载「$title」…",
        tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
        autoDismissMs = 2000L,
    )
    cn.spw.kugou.lite.sidecar.ApiExec.runInteractive(
        scope = "play:widget",
        cancelPreviousInScope = true,
        interruptBackground = true,
        onResult = { res ->
            val songs = res.getOrNull()?.songs.orEmpty()
            if (songs.isEmpty()) {
                cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                    text = "无法播放「$title」：${KugouApi.lastError ?: "暂无可播曲目"}",
                    tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                )
            } else {
                playSongsFromQueue(
                    queue = songs,
                    index = 0,
                    sourceLabel = title,
                    sourceAction = { PageNav.openRank(rankId, title) },
                )
            }
        },
    ) {
        KugouApi.rankSongPage(rankId, page = 1, pageSize = 50)
    }
}

/** 历史播放歌单小组件：本地实时记录，支持悬停一键续播、右键单条移除与一键清空。 */
@Composable
private fun RecentPlaylistsSection(
    cardSize: DiscoverConfig.CardSize,
) {
    val items = cn.spw.kugou.lite.sidecar.RecentPlaylistStore.entries
    if (items.isEmpty()) {
        SaltCard(Modifier.fillMaxWidth()) {
            StateHint("还没有历史播放歌单，去歌单里点一首歌试试")
        }
        return
    }
    CoverGridWidgetCard(
        title = "历史播放歌单",
        items = items.take(cardSize.albumCount).map { pl ->
            val age = formatRecentPlaylistAge(pl.lastPlayedAtMs)
            CoverGridItem(
                id = pl.playlistId,
                title = pl.title,
                subtitle = age,
                coverUrl = pl.coverUrl.takeIf { it.isNotBlank() },
                badge = if (pl.declaredCount > 0) "${pl.declaredCount}首" else null,
                onClick = { PageNav.openPlaylist(pl.playlistId, pl.title, pl.declaredCount, pl.numericListId, pl.coverUrl) },
                onPlay = {
                    quickPlayPlaylist(
                        playlistId = pl.playlistId,
                        title = pl.title,
                        coverUrl = pl.coverUrl,
                        declaredCount = pl.declaredCount,
                        numericListId = pl.numericListId,
                    )
                },
                onRemove = { cn.spw.kugou.lite.sidecar.RecentPlaylistStore.remove(pl.playlistId) },
            )
        },
        onMore = { PageNav.openRecentPlaylists() },
        onClear = { cn.spw.kugou.lite.sidecar.RecentPlaylistStore.clear() },
        columnsPerRow = cardSize.albumColumns,
    )
}

/** 我的歌单小组件：把自己的歌单与「我喜欢」摆上发现页，支持悬停一键播。 */
@Composable
private fun MyPlaylistsWidgetSection(
    state: Async<List<cn.spw.kugou.lite.sidecar.Playlist>>,
    onRetry: () -> Unit,
    cardSize: DiscoverConfig.CardSize,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> SaltCard(Modifier.fillMaxWidth()) { StateHint("正在加载我的歌单…") }
        is Async.Failure -> SaltCard(Modifier.fillMaxWidth()) {
            StateHint("加载失败：${s.message}") {
                Text3("点击重试", color = KugouTheme.colors.text, modifier = Modifier.clickable { onRetry() })
            }
        }
        is Async.Success -> {
            val all = s.value
            when {
                all.isEmpty() && !AuthStore.isLoggedIn -> SaltCard(Modifier.fillMaxWidth()) { LoginHint() }
                all.isEmpty() -> SaltCard(Modifier.fillMaxWidth()) { StateHint("还没有歌单") }
                else -> CoverGridWidgetCard(
                    title = "我的歌单",
                    items = all.take(cardSize.albumCount).map { pl ->
                        val cover = pl.coverAt(240)
                        CoverGridItem(
                            id = pl.id,
                            title = pl.name,
                            subtitle = if (pl.isFavorites) "我喜欢 · ${pl.songCount} 首" else "${pl.songCount} 首",
                            coverUrl = cover,
                            badge = if (pl.isFavorites) "喜欢" else null,
                            onClick = { PageNav.openPlaylist(pl.id, pl.name, pl.songCount, pl.listId, pl.coverAt(480).orEmpty()) },
                            onPlay = {
                                quickPlayPlaylist(
                                    playlistId = pl.id,
                                    title = pl.name,
                                    coverUrl = cover.orEmpty(),
                                    declaredCount = pl.songCount,
                                    numericListId = pl.listId,
                                )
                            },
                        )
                    },
                    onMore = { PageNav.go(KugouLiteTab.Playlists) },
                    onRefresh = onRetry,
                    columnsPerRow = cardSize.albumColumns,
                )
            }
        }
    }
}

private fun formatRecentPlaylistAge(tsMs: Long): String {
    if (tsMs <= 0L) return ""
    val diffSec = ((System.currentTimeMillis() - tsMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "刚刚"
        diffSec < 3600L -> "${diffSec / 60L} 分钟前"
        diffSec < 86_400L -> "${diffSec / 3600L} 小时前"
        diffSec < 86_400L * 30L -> "${diffSec / 86_400L} 天前"
        else -> "${diffSec / (86_400L * 30L)} 个月前"
    }
}

/** 热门榜单小组件：展示酷狗全站热门榜单，支持悬停一键播与点击直达详情。 */
@Composable
private fun RanksWidgetSection(
    state: Async<List<Rank>>,
    onRetry: () -> Unit,
    cardSize: DiscoverConfig.CardSize,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> SaltCard(Modifier.fillMaxWidth()) { StateHint("正在加载热门榜单…") }
        is Async.Failure -> SaltCard(Modifier.fillMaxWidth()) {
            StateHint("加载失败：${s.message}") {
                Text3("点击重试", color = KugouTheme.colors.text, modifier = Modifier.clickable { onRetry() })
            }
        }
        is Async.Success -> {
            val all = s.value
            if (all.isEmpty()) {
                SaltCard(Modifier.fillMaxWidth()) { StateHint("暂无榜单数据") }
            } else {
                CoverGridWidgetCard(
                    title = "热门榜单",
                    items = all.take(cardSize.albumCount).map { rank ->
                        CoverGridItem(
                            id = rank.id,
                            title = rank.name,
                            subtitle = if (rank.songCount > 0) "${rank.songCount} 首" else "热门榜单",
                            coverUrl = rank.coverUrl?.replace("{size}", "240"),
                            onClick = { PageNav.openRank(rank.id, rank.name) },
                            onPlay = { quickPlayRank(rank.id, rank.name) },
                        )
                    },
                    onMore = { PageNav.go(KugouLiteTab.Ranks) },
                    onRefresh = onRetry,
                    columnsPerRow = cardSize.albumColumns,
                )
            }
        }
    }
}

/** 有声书推荐小组件：展示每日精选长音频专辑，点击直达有声书专辑页。 */
@Composable
private fun AudiobooksWidgetSection(
    state: Async<List<LongaudioApi.LongaudioAlbum>>,
    onRetry: () -> Unit,
    cardSize: DiscoverConfig.CardSize,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> SaltCard(Modifier.fillMaxWidth()) { StateHint("正在加载有声书推荐…") }
        is Async.Failure -> SaltCard(Modifier.fillMaxWidth()) {
            StateHint("加载失败：${s.message}") {
                Text3("点击重试", color = KugouTheme.colors.text, modifier = Modifier.clickable { onRetry() })
            }
        }
        is Async.Success -> {
            val all = s.value
            if (all.isEmpty()) {
                SaltCard(Modifier.fillMaxWidth()) { StateHint("暂无有声书推荐") }
            } else {
                CoverGridWidgetCard(
                    title = "有声书推荐",
                    items = all.take(cardSize.albumCount).map { book ->
                        CoverGridItem(
                            id = book.id,
                            title = book.name,
                            subtitle = book.author?.takeIf { it.isNotBlank() }
                                ?: if (book.audioCount > 0) "${book.audioCount} 集" else "",
                            coverUrl = book.coverTemplate?.replace("{size}", "240"),
                            onClick = { PageNav.openAudiobookAlbum(book) },
                        )
                    },
                    onMore = { PageNav.openAudiobook() },
                    columnsPerRow = cardSize.albumColumns,
                )
            }
        }
    }
}

/** 未登录引导（不阻断其他区块）。 */
@Composable
internal fun LoginHint() {
    StateHint("登录后查看推荐") {
        Text3(
            text = "去登录",
            color = KugouTheme.colors.text,
            modifier = Modifier.clickable { PageNav.go(KugouLiteTab.Login) },
        )
    }
}
