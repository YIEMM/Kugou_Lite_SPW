package cn.spw.kugou.lite.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.spw.kugou.lite.sidecar.LongaudioApi.LongaudioAlbum
import cn.spw.kugou.lite.sidecar.Song

/**
 * 页面内部的子页导航 —— 栈式。
 *
 * ## 为什么不走宿主导航
 *
 * 宿主的 `Navigator.navigate(ScreenRoute)` 需要构造宿主自己的 `ScreenRoute`
 * 子类，而每个子页都得有一个 route —— 那要把插件内部状态序列化进宿主路由栈，
 * 复杂度高且容易与宿主返回逻辑打架。这里用页面内状态栈：`KugouLitePage`
 * 根据 [tab]（栈顶帧）渲染不同子页，宿主返回键走 [PageState] → [backHome]。
 *
 * ## 栈式导航（v0.3 起）
 *
 * 旧实现是「单层 tab + returnTo」，无法支撑「广场 → 详情 → 歌手 → 专辑」
 * 这类嵌套流（返回会丢中间页）。现在：
 *
 * - `go(t)`：直达顶层页（Home/Search/Playlists/…），**清栈**
 * - `push(tab)`：当前帧入栈，换上带 detail 状态的新帧
 * - `pop()`：弹栈恢复上一帧（detail 状态随帧恢复，不残留）
 * - `openXxx(...)`：填帧字段后 push，老调用点签名不变
 *
 * detail 状态（title/rankId/playlistId/…）是**栈顶帧的投影属性**：
 * getter 读栈顶、setter 写栈顶，外部调用点零改动。
 */
object PageNav {

    /** 一帧 = 一层导航现场。 */
    data class Frame(
        val tab: KugouLiteTab,
        val title: String = "",
        val rankId: String = "",
        val playlistId: String = "",
        val artistId: String = "",
        val albumId: String = "",
        val sectionId: String = "",
        val detailType: String = "",
        /** 服务端声明的曲目数（歌单/榜单的 count），0 = 未知 */
        val declaredCount: Int = 0,
        /** 数字 listid：有它才能走 /playlist/track/all/new 拿到完整曲目（含版权屏蔽的） */
        val numericListId: String = "",
        /** 歌单/榜单/专辑自身封面 URL（空时详情页再回退第一首歌封面） */
        val coverUrl: String = "",
        /**
         * 刷歌推荐区块的当前批次（换一批游标下的列表）。详情页**复用**它而非
         * 重新拉取——上游同游标才倾向同批，重拉 todayPlayNum=0 会拿到新一批，
         * 表现为「打开歌曲列表直接刷新替代了原来的歌」（用户报告 2026-11-28）。
         */
        val discoverBatch: List<Song> = emptyList(),

        /**
         * MV 页要播放的那首歌。
         *
         * 直接放 Song 对象而不是 id：MV 页要标题/歌手/album_audio_id 三样，
         * 按 id 反查要么再打一次接口、要么依赖某个列表驻留，都不如随帧带走。
         */
        val mvSong: Song? = null,

        /**
         * 听书专辑页要展示的专辑（T-H）。与 [mvSong] 同理：直接放对象而不是只放 id——
         * 详情页首屏用它占位封面/作者/简介，等详情接口返回再覆盖；按 id 反查要么再打
         * 一次接口、要么依赖某个列表驻留。
         */
        val audiobookAlbum: LongaudioAlbum? = null,
    )

    /** 导航栈：`stack[0]` 是 Home 帧之下被压住的帧，最后一个元素是当前帧之下的一层。 */
    private val backStack = mutableStateListOf<Frame>()

    /** 当前帧。 */
    private var current by mutableStateOf(Frame(KugouLiteTab.Home))

    /** 发现页配置变更计数：离开编辑面板时递增，触发发现页重新读取配置。 */
    var discoverRefresh: Int by mutableStateOf(0)
        private set

    // ------------------------------------------------------------ 栈顶投影（兼容旧调用点）

    /** 当前子页（栈顶帧的 tab）。 */
    var tab: KugouLiteTab
        get() = current.tab
        internal set(value) { current = current.copy(tab = value) }

    /** 二级页标题（如榜单名/歌单名）。 */
    var detailTitle: String
        get() = current.title
        internal set(value) { current = current.copy(title = value) }

    /** 二级页要加载的榜单 id。 */
    var detailRankId: String
        get() = current.rankId
        internal set(value) { current = current.copy(rankId = value) }

    /** 二级页要加载的歌单 id。 */
    var detailPlaylistId: String
        get() = current.playlistId
        internal set(value) { current = current.copy(playlistId = value) }

    /** 二级页的歌手 id。 */
    var artistId: String
        get() = current.artistId
        internal set(value) { current = current.copy(artistId = value) }

    /** 二级页的专辑 id。 */
    var albumId: String
        get() = current.albumId
        internal set(value) { current = current.copy(albumId = value) }

    /** 发现页区块详情的区块 id。 */
    var detailSectionId: String
        get() = current.sectionId
        internal set(value) { current = current.copy(sectionId = value) }

    /** 服务端声明的曲目数（用于提示「声明 N 首、M 首已失效」）。 */
    var declaredCount: Int
        get() = current.declaredCount
        internal set(value) { current = current.copy(declaredCount = value) }

    /** 二级页自带的封面 URL（如歌单自身封面，空时回退首曲封面）。 */
    var detailCoverUrl: String
        get() = current.coverUrl
        internal set(value) { current = current.copy(coverUrl = value) }

    /** MV 页要播放的歌（栈顶帧投影）。 */
    var mvSong: Song?
        get() = current.mvSong
        internal set(value) { current = current.copy(mvSong = value) }

    /** 数字 listid（走 ownList 接口用）。 */
    var numericListId: String
        get() = current.numericListId
        internal set(value) { current = current.copy(numericListId = value) }

    /** 详情类型（playlist/rank/square/daily/discoverSong/…），任务 10 起使用。 */
    var detailType: String
        get() = current.detailType
        internal set(value) { current = current.copy(detailType = value) }

    /**
     * 刷歌推荐区块的当前批次（只读栈顶投影）。
     *
     * **刻意没有 setter**：批次唯一写路径是 [openDiscoverDetail] 的帧构造。
     * 若允许外部写当前帧（Home），push 时带批次的 Home 帧会被压栈，pop 恢复后
     * 批次残留——下次两参 openDiscoverDetail 会错误复用旧批次（PageNavTest 抓到）。
     */
    val discoverBatch: List<Song>
        get() = current.discoverBatch

    // ------------------------------------------------------------ 栈操作

    /** 栈深度（不含当前帧）。 */
    fun stackDepth(): Int = backStack.size

    /** 切页时打断旧页面遗留的翻页与后台预拉任务，避免离开页面后继续占死线程。 */
    private fun interruptLeavingPageTasks() {
        cn.spw.kugou.lite.sidecar.ApiExec.cancelScopePrefix("page:", interrupt = true)
        cn.spw.kugou.lite.sidecar.ApiExec.cancelScope("discover:autoload", interrupt = true)
    }

    /** 直达顶层页：清栈、清 detail、换帧。 */
    fun go(target: KugouLiteTab) {
        if (current.tab != target || backStack.isNotEmpty()) {
            interruptLeavingPageTasks()
        }
        backStack.clear()
        current = Frame(target)
    }

    /** 当前帧入栈，切换到新帧。 */
    fun push(target: KugouLiteTab) {
        interruptLeavingPageTasks()
        backStack.add(current)
        current = Frame(target)
    }

    /** 弹栈恢复上一帧；栈空时停在 Home 不崩。@return true 表示消费了这次返回。 */
    fun pop(): Boolean {
        val from = current.tab
        interruptLeavingPageTasks()
        val prev = backStack.removeLastOrNull()
        current = prev ?: Frame(KugouLiteTab.Home)
        // 从编辑面板回来时，让发现页重新读取（可能改了布局/排序/开关）
        if (from == KugouLiteTab.DiscoverEditor) discoverRefresh++
        return true
    }

    /**
     * 兼容旧语义的返回入口：Home 返回 false（不消费，交给宿主），
     * 顶层页回 Home，详情帧逐层 pop。
     */
    fun backHome(): Boolean {
        if (current.tab == KugouLiteTab.Home) {
            cn.spw.kugou.lite.diag.Diag.info("[nav] backHome: 已在 Home，交给宿主")
            return false
        }
        cn.spw.kugou.lite.diag.Diag.info("[nav] backHome: 当前=${current.tab} 栈深=${backStack.size}")
        if (backStack.isEmpty()) {
            val wasEditor = current.tab == KugouLiteTab.DiscoverEditor
            interruptLeavingPageTasks()
            current = Frame(KugouLiteTab.Home)
            if (wasEditor) discoverRefresh++
            return true
        }
        return pop()
    }

    // ------------------------------------------------------------ open 系列（填帧后 push）

    /** 打开榜单详情。 */
    fun openRank(rankId: String, title: String) {
        pushDetail(Frame(KugouLiteTab.SongList, title = title, rankId = rankId, detailType = "rank"))
    }

    /**
     * 打开歌单详情。
     *
     * @param declaredCount 服务端声明的曲目数（listid 列表里的 count）。
     *        用来提示「声明 18 首、2 首已失效」——接口实际返回可能更少。
     */
    fun openPlaylist(
        playlistId: String,
        title: String,
        declaredCount: Int = 0,
        numericListId: String = "",
        coverUrl: String = "",
    ) {
        pushDetail(
            Frame(
                KugouLiteTab.SongList,
                title = title,
                playlistId = playlistId,
                detailType = "playlist",
                declaredCount = declaredCount,
                numericListId = numericListId,
                coverUrl = coverUrl,
            ),
        )
    }

    /** 打开歌手页。 */
    fun openArtist(artistId: String, title: String) {
        pushDetail(Frame(KugouLiteTab.Artist, title = title, artistId = artistId, detailType = "artist"))
    }

    /** 打开专辑页。 */
    fun openAlbum(albumId: String, title: String) {
        pushDetail(Frame(KugouLiteTab.Album, title = title, albumId = albumId, detailType = "album"))
    }

    /** 打开发现页某个区块的详情页（完整列表）。[batch] 非空时详情页直接复用该批次。 */
    fun openDiscoverDetail(sectionId: String, title: String, batch: List<Song> = emptyList()) {
        pushDetail(
            Frame(
                KugouLiteTab.DiscoverDetail,
                title = title,
                sectionId = sectionId,
                detailType = "discover",
                discoverBatch = batch,
            ),
        )
    }

    /** 打开每日推荐（顶层页）。 */
    fun openDaily() {
        go(KugouLiteTab.Daily)
    }

    /** 打开歌单广场。 */
    fun openSquare() {
        go(KugouLiteTab.Square)
    }

    /** 打开播放历史。 */
    fun openHistory() {
        go(KugouLiteTab.History)
    }

    /** 打开历史播放歌单独立页面（支持站内搜索筛选）。 */
    fun openRecentPlaylists() {
        pushDetail(Frame(KugouLiteTab.RecentPlaylists, title = "历史播放歌单"))
    }

    /**
     * 打开 MV 播放页。
     *
     * 用 pushDetail 而不是 go：MV 是从「当前列表」里点开的，返回必须回到那个列表，
     * 而不是回到首页。帧里带上整首 Song，页面不再反查。
     */
    fun openMv(song: Song) {
        pushDetail(Frame(KugouLiteTab.Mv, title = "${song.title} MV", mvSong = song))
    }

    /** 听书专辑页要展示的专辑（随帧走；帧里没有则为 null，页面只按 albumId 拉详情）。 */
    var audiobookAlbum: LongaudioAlbum?
        get() = current.audiobookAlbum
        internal set(value) { current = current.copy(audiobookAlbum = value) }

    /** 打开听歌数据页。 */
    fun openUserStats() = go(KugouLiteTab.UserStats)

    /** 打开有声书（长音频）首页。 */
    fun openAudiobook() = go(KugouLiteTab.Audiobook)

    /**
     * 打开听书专辑详情。专辑 id 复用 [albumId]、标题复用帧 title；封面模板单独走
     * [albumCover]——详情请求返回前页面先用它占位，避免首屏空白。
     */
    fun openAudiobookAlbum(album: LongaudioAlbum) {
        pushDetail(
            Frame(
                KugouLiteTab.AudiobookAlbum,
                title = album.name,
                albumId = album.id,
                audiobookAlbum = album,
                detailType = "audiobook",
            ),
        )
    }

    /** 打开发现页编辑面板。 */
    fun openDiscoverEditor() {
        pushDetail(Frame(KugouLiteTab.DiscoverEditor))
    }

    /** 打开听歌识曲页。 */
    fun openRecognize() {
        pushDetail(Frame(KugouLiteTab.Recognize))
    }

    /** 打开 Folia Lattice 无限队列拼接墙（满屏二维无限漫游海报墙）。 */
    fun openQueueLattice() {
        pushDetail(Frame(KugouLiteTab.QueueLattice))
    }

    /** push 并保留来源帧（与 push 等价；帧字段由调用方填好）。 */
    private fun pushDetail(frame: Frame) {
        push(frame.tab)
        // push 已把旧帧入栈；把新帧的字段填上（detail 状态属于新帧）
        current = frame
    }

    fun reset() {
        backStack.clear()
        current = Frame(KugouLiteTab.Home)
    }
}

/** 插件内部子页。 */
enum class KugouLiteTab {
    /** 主页（发现页）。 */
    Home,

    /** 搜索页。 */
    Search,

    /** 我的歌单列表。 */
    Playlists,

    /** 榜单列表。 */
    Ranks,

    /** 每日推荐。 */
    Daily,

    /** 歌曲列表（歌单详情 / 榜单详情共用一个页面）。 */
    SongList,

    /** 扫码登录。 */
    Login,

    /** 歌手页。 */
    Artist,

    /** 专辑页。 */
    Album,

    /** 设置。 */
    Settings,

    /** 缓存管理（设置页进入，B1）。 */
    CacheManage,

    /** 歌单广场。 */
    Square,

    /** 播放历史。 */
    History,

    /** 签到日历（福利，参考 md3Music）。 */
    Welfare,

    /** 发现页区块详情（完整列表）。 */
    DiscoverDetail,

    /** 发现页编辑面板。 */
    DiscoverEditor,

    /** MV 播放页（歌曲行右键进入）。 */
    Mv,

    /** 有声书（长音频）首页。MD3 适配 T-H。 */
    Audiobook,

    /** 听书专辑详情（AudiobookPage 进入；专辑 id 复用 albumId）。 */
    AudiobookAlbum,

    /** 听歌数据（等级/排行/偏好/月度 VIP 记录/已购/动态）。MD3 适配 T-G。 */
    UserStats,

    /** 听歌识曲（PCM 指纹匹配，纯 JVM 麦克风采集）。 */
    Recognize,

    /** Folia Lattice 无限队列拼接墙（二维无限漫游 + 块内 6×6 原地展开）。 */
    QueueLattice,

    /** 历史播放歌单（长期持久化 + 本地实时搜索筛选）。 */
    RecentPlaylists,
}
