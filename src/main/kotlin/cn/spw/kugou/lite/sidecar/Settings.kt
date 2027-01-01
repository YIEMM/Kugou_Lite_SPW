package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.File
import java.util.Properties

/**
 * 插件设置（持久化到插件数据目录）。
 *
 * ## 为什么不用 `preference_config.json`
 *
 * 那个文件是**宿主设置页**的声明式配置，适合放「按钮」这类一次性动作，
 * 不适合放「音质档位」这种需要实时读写、且插件页面自己也要改的状态。
 *
 * 所以设置存在插件私有目录的 `settings.properties` 里：
 * - 宿主设置页的按钮只负责触发动作（清缓存等）
 * - 插件页面内的选择器直接读写这里
 *
 * ## 音质档位的现实约束
 *
 * 酷狗的音质与**账号会员等级**绑定。非会员请求 `flac` 时，服务端通常：
 * - 返回 128k 音源（静默降级），或
 * - 返回错误/无地址
 *
 * 所以 UI 上必须如实显示**实际拿到的音质**，不能按请求值虚标。
 * 这部分逻辑在 [StreamInfo.qualityText] 与调用方处理。
 */
object Settings {

    private const val TAG = "settings"
    private const val FILE_NAME = "settings.properties"

    private const val KEY_QUALITY = "quality"
    private const val KEY_CACHE_LIMIT_GB = "cacheLimitGb"
    private const val KEY_CACHE_DIR_OVERRIDE = "cacheDirOverride"
    private const val KEY_COVER_RATE_VISIBLE = "coverRateVisible"
    private const val KEY_COVER_RATE_INVISIBLE = "coverRateInvisible"
    private const val KEY_STARTUP_TAB = "startupTab"
    private const val KEY_LOG_DEBUG = "logDebug"
    private const val KEY_AMLL_BRIDGE = "amllBridge"
    private const val KEY_PRELOAD_AHEAD = "preloadAhead"
    private const val KEY_PRELOAD_AHEAD_COUNT = "preloadAheadCount"
    private const val KEY_LISTEN_REPORT_ENABLED = "listenReportEnabled"
    private const val KEY_LISTEN_REPORT_THRESHOLD = "listenReportThresholdSec"
    private const val KEY_DANMAKU_ENABLED = "danmakuEnabled"
    private const val KEY_DIRECT_KRC_LYRICS = "directKrcLyrics"
    private const val KEY_ROW_GESTURE_PREFIX = "rowGesture."

    /** 标题栏按钮开关的键名。**已发布，不可更改**（用户配置文件里已有此键）。 */
    internal const val KEY_TITLE_BUTTON = "titleButton"

    /**
     * 封面请求限流（次/秒，用户需求 2026-11-21：视图内 5~8、视图外 2）。
     * 视图内默认 6（范围中段），可在设置页调整；视图外固定 2 也开放调整。
     */
    @Volatile
    var coverRateVisible: Int = 6
        private set

    @Volatile
    var coverRateInvisible: Int = 2
        private set

    /**
     * 合法启动页取值 = `cn.spw.kugou.lite.ui.KugouLiteTab` 枚举名的小写。
     *
     * 为什么存字符串集合而不是直接引用枚举：依赖方向是 ui → sidecar，
     * 存储层（sidecar）禁止反向 import ui 包，所以只能在此镜像枚举名。
     * 新增/改名 KugouLiteTab 枚举值时必须同步维护这个集合（UI 层的映射在
     * KugouLitePage.kt 的启动页接入处）。
     *
     * 另接受 "discover" 别名：Home 页渲染的就是发现页（DiscoverPage），
     * 配置里允许写 discover，由 ui 层把它等同 Home 处理。
     */
    private val LEGAL_STARTUP_TABS: Set<String> = setOf(
        "home", "search", "playlists", "ranks", "daily", "songlist",
        "login", "artist", "album", "settings", "cachemanage",
        "square", "history", "welfare", "discoverdetail", "discovereditor",
        "audiobook", "audiobookalbum", "userstats", "recognize", "queuelattice",
        "recentplaylists", "discover",
    )

    private const val DEFAULT_STARTUP_TAB = "home"

    /** 启动页（打开插件页面时默认进入的子页），键 startupTab，默认 home，非法值回退 home。 */
    @Volatile
    var startupTab: String = DEFAULT_STARTUP_TAB
        private set

    /** 调试日志开关，键 logDebug，默认 false；非法值回退 false。 */
    @Volatile
    var logDebug: Boolean = false
        private set

    /**
     * 用户可见名「**AMLL适配**」的总开关，键沿用 amllBridge，**默认 false（关闭）**。
     *
     * 一个开关管住本插件与 AMLL 插件的**全部**互通：
     *
     * 1. TTML 歌词投喂（[cn.spw.kugou.lite.host.AmllBridge]）；
     * 2. 底栏信息；
     * 3. 外部播放源（[cn.spw.kugou.lite.host.AmllExternalPlayback]）。
     *
     * ## 为什么默认关（用户要求 2026-11-28：「默认情况下有关 AMLL 兼容有关的全部关闭」）
     *
     * 早期默认开，理由是「装上就好用」。真机反馈说明这个代价太大：外部播放源一旦
     * 注册 MBean，AMLL 就整体进入「外部播放」模式，界面全由插件驱动 ——
     * 歌词能显示了，但封面 / 进度 / 播放控制 / 播放列表都异常。对没装 AMLL
     * 或只想用原生界面的用户，这属于「默认改变了别人的播放器行为」。
     * 所以改成默认关：想要增强的用户主动打开，出问题也知道是这里。
     *
     * ## 关闭时做什么
     *
     * [cn.spw.kugou.lite.KugouLitePlugin.start] 不再给桥接线身份来源（桥空转，
     * 一字节 TTML 都不投喂），并连带注销 ExternalPlayback MBean，
     * 让 AMLL 立刻退回原生界面。
     *
     * 非法值 / 缺失一律回退 false（见 [amllBridgeFrom]）：与出厂默认一致。
     */
    @Volatile
    var amllBridge: Boolean = false
        private set

    /**
     * 实验功能：直接向宿主（Salt Player 1.21.0+）传输原始 KRC 歌词，不再转为增强 LRC。
     * 默认 true（直传原始 KRC；关闭即回退增强 LRC 兼容模式）。
     */
    @Volatile
    var directKrcLyrics: Boolean = true
        private set

    /**
     * 标题栏 caption 按钮是否显示，键 `titleButton`，**默认 false（隐藏）**。
     *
     * 用户要求（2026-12-05）：标题栏按钮默认藏起来。
     *
     * 插件本来有两个入口：左侧栏「酷狗音乐」（主入口，与音乐库/设置平级）与
     * 标题栏 caption 按钮（早期备用入口）。侧栏已经足够显眼，标题栏再放一个图标
     * 属于重复入口；而且标题栏是宿主自己的 chrome，第三方图标挤进去容易被误认成
     * 播放器自带功能。
     *
     * 隐藏只是「不绘制」，[cn.spw.kugou.lite.host.PageInjection] 仍然注册 hook ——
     * 这样用户改开关后无需重装插件，且宿主那行 Row 不会因缺少子项而塌陷。
     */
    @Volatile
    var titleButton: Boolean = false
        private set

    /** G10：切歌自动预载开关（默认开——用户主动要求的功能）。 */
    var preloadAhead: Boolean = true

    /** G10：向后预载数（0..20，默认 7；0 = 等效关闭）。变更走 [setPreload]。 */
    var preloadAheadCount: Int = 7

    /** G15 播放历史上报开关。 */
    var listenReportEnabled: Boolean = true
        private set

    /** G15 上报阈值（秒），0=禁用；合法域 10..300，默认 60。 */
    var listenReportThresholdSec: Int = 60
        private set

    /**
     * 弹幕开关，键 `danmakuEnabled`，**默认 false（关闭）**。
     *
     * 对齐 R23 的保守默认：弹幕要叠在全屏歌词 / 播放页上，属于「改变宿主界面观感」的增强，
     * 不该装上就开。用户主动打开才显示，出问题也知道是在这里关。
     * 解析走 [danmakuEnabledFrom] 的「严格 true」语义：老配置文件里没有这一项、
     * 空串、手改乱的值一律回退 false。
     */
    @Volatile
    var danmakuEnabled: Boolean = false
        private set

    // ------------------------------------------------ 纯函数解析（供测试与 load 复用）

    /**
     * 解析启动页原始值：null / 空白 / 非法值一律回退 "home"。
     * 大小写不敏感（容忍手改配置文件写成 "Home"）。
     */
    fun startupTabFrom(raw: String?): String =
        raw?.trim()?.lowercase()?.takeIf { it in LEGAL_STARTUP_TABS } ?: DEFAULT_STARTUP_TAB

    /**
     * 解析调试日志开关：仅 "true"（忽略大小写）为 true，null / 其他一律 false。
     */
    /**
     * 解析标题栏按钮开关：仅 "true"（忽略大小写与首尾空白）为 true，
     * null / 缺失 / 其他值一律 false。
     *
     * 与 [logDebugFrom] 同样的「严格 true」语义：手改配置文件写成 "1"/"yes"
     * 不算数，避免歧义值带来「以为开了其实没开」的困惑。
     */
    fun titleButtonFrom(raw: String?): Boolean = raw?.trim()?.equals("true", ignoreCase = true) == true

    fun logDebugFrom(raw: String?): Boolean =
        raw?.trim()?.equals("true", ignoreCase = true) == true

    /**
     * 解析「AMLL适配」总开关：仅明确写了 true 才算开。
     *
     * 与 [logDebugFrom] 同向（默认关）：null（老配置文件里没有这一项）、空串、
     * 手改乱的值一律回退 **false**，与出厂默认保持一致。
     *
     * 为什么反着改回「解析不了 = 关」：本能力默认关闭，且开着会接管 AMLL 的
     * 整个界面。解析失败时宁可少开一个增强，也不要替用户把播放器界面改掉。
     * 用户主动打开会写入 true，不受这条回退影响。
     */
    fun amllBridgeFrom(raw: String?): Boolean =
        raw?.trim()?.equals("true", ignoreCase = true) == true
    /** G10：预载开关解析，缺省/非法回退开。 */
    fun preloadAheadFrom(raw: String?): Boolean = raw?.toBooleanStrictOrNull() ?: true

    /** G10：预载数解析，夹在 0..20，缺省/非法回退 7。 */
    fun preloadAheadCountFrom(raw: String?): Int =
        raw?.toIntOrNull()?.coerceIn(0, 20) ?: 7

    /**
     * 缓存容量上限（GB，用户需求：默认 1 GB）。
     * 音频缓存与封面缓存共用同一个上限（按目录分别 enforce，配额相同）。
     */
    @Volatile
    var cacheLimitGb: Int = 1
        private set

    /** 缓存根目录覆盖（空 = 用默认插件数据目录）。变更时 UI 必须提示迁移或删除。 */
    @Volatile
    var cacheDirOverride: String = ""
        private set

    /**
     * 可选音质档位。
     *
     * 取值与酷狗接口的 `quality` 参数一致。
     */
    enum class Quality(val value: String, val label: String, val hint: String) {
        AUTO("auto", "自动", "优先高音质，失败自动降级"),
        STANDARD("128", "标准 128k", "所有账号都可用"),
        HIGH("320", "高品 320k", "通常需要会员"),
        LOSSLESS("flac", "无损 FLAC", "需要会员"),
        ;

        companion object {
            fun from(value: String?): Quality =
                entries.firstOrNull { it.value == value } ?: AUTO
        }
    }

    /**
     * 曲目列表行的交互触发方式（桌面端鼠标与组合键）。
     */
    enum class RowGesture(val key: String, val label: String, val hint: String) {
        SINGLE_CLICK("singleClick", "左键单击", "轻点歌曲行"),
        DOUBLE_CLICK("doubleClick", "左键双击", "快速连点两次"),
        TRIPLE_CLICK("tripleClick", "左键三击", "快速连点三次"),
        LONG_PRESS("longPress", "左键长按", "按住约 0.5 秒"),
        CTRL_CLICK("ctrlClick", "Ctrl + 左键单击", "按住 Ctrl 轻点"),
        CTRL_DOUBLE_CLICK("ctrlDoubleClick", "Ctrl + 左键双击", "按住 Ctrl 双击"),
        SHIFT_CLICK("shiftClick", "Shift + 左键单击", "按住 Shift 轻点"),
        MIDDLE_CLICK("middleClick", "中键点击", "按下鼠标滚轮"),
    }

    /**
     * 曲目交互可绑定的执行动作。
     */
    enum class RowAction(val value: String, val label: String, val shortLabel: String) {
        PLAY_LIST("play_list", "播放整个列表", "播放列表"),
        INSERT_NEXT("insert_next", "仅插入到下一首", "下一首"),
        INSERT_NEXT_AND_PLAY("insert_next_and_play", "插入下一首并切换播放", "插播切换"),
        APPEND_QUEUE("append_queue", "添加到队列末尾", "加到队尾"),
        TOGGLE_FAVORITE("toggle_favorite", "收藏 / 取消收藏", "收藏"),
        OPEN_MENU("open_menu", "打开操作菜单", "操作菜单"),
        PLAY_MV("play_mv", "播放 MV（有则播）", "播放 MV"),
        NONE("none", "无操作", "无"),
        ;

        companion object {
            fun from(value: String?, fallback: RowAction): RowAction =
                entries.firstOrNull { it.value == value?.trim() } ?: fallback
        }
    }

    private val DEFAULT_ROW_GESTURES: Map<RowGesture, RowAction> = mapOf(
        RowGesture.SINGLE_CLICK to RowAction.PLAY_LIST,
        RowGesture.DOUBLE_CLICK to RowAction.NONE,
        RowGesture.TRIPLE_CLICK to RowAction.NONE,
        RowGesture.LONG_PRESS to RowAction.OPEN_MENU,
        RowGesture.CTRL_CLICK to RowAction.INSERT_NEXT,
        RowGesture.CTRL_DOUBLE_CLICK to RowAction.INSERT_NEXT_AND_PLAY,
        RowGesture.SHIFT_CLICK to RowAction.APPEND_QUEUE,
        RowGesture.MIDDLE_CLICK to RowAction.INSERT_NEXT,
    )

    private val rowGestures = java.util.concurrent.ConcurrentHashMap<RowGesture, RowAction>(DEFAULT_ROW_GESTURES)

    fun rowGestureAction(gesture: RowGesture): RowAction =
        rowGestures[gesture] ?: DEFAULT_ROW_GESTURES[gesture] ?: RowAction.NONE

    fun setRowGestureAction(gesture: RowGesture, action: RowAction) {
        rowGestures[gesture] = action
        save()
        Diag.info(TAG, "曲目交互已更新：${gesture.label} -> ${action.label}")
    }

    fun resetRowGestures() {
        rowGestures.clear()
        rowGestures.putAll(DEFAULT_ROW_GESTURES)
        save()
        Diag.info(TAG, "曲目交互已恢复默认")
    }

    @Volatile
    var quality: Quality = Quality.AUTO
        private set

    private var file: File? = null

    fun configure(dataDir: File) {
        file = File(dataDir, FILE_NAME)
        load()
    }

    /**
     * 仅供测试：把单例恢复到「未 configure」的出厂状态，禁止生产代码调用。
     *
     * ## 为什么生产文件里要有测试辅助
     *
     * Settings 是进程级单例，而 JVM 测试进程共用同一份实例。某个测试 configure
     * 到 %TEMP% 临时目录后，file 会永久指向该目录——目录测试结束被删除，之后
     * 任何测试调用 set* 触发的 save() 都会 mkdirs 复活那个已删除的目录并把设置
     * 真实写进去（测试顺序依赖 + 意外落盘）。所以动过 Settings 的测试类必须在
     * @AfterTest 里调用本方法归还干净状态：reset 后 file=null，测试里的 set*
     * 只是内存态，既不写盘也不复活死目录。与 ui 包 CoverRateLimiter.resetForTest、
     * host 包 ObfClassResolver.clearCacheForTest 等既有 ForTest 先例同风格。
     */
    fun resetForTest() {
        // 字段默认值必须与上方各属性声明的初始值保持一致，新增设置字段时同步维护
        file = null
        quality = Quality.AUTO
        cacheLimitGb = 1
        cacheDirOverride = ""
        coverRateVisible = 6
        coverRateInvisible = 2
        startupTab = DEFAULT_STARTUP_TAB
        logDebug = false
        amllBridge = false
        directKrcLyrics = true
        preloadAhead = true
        preloadAheadCount = 7
        listenReportEnabled = true
        listenReportThresholdSec = 60
        danmakuEnabled = false
        rowGestures.clear()
        rowGestures.putAll(DEFAULT_ROW_GESTURES)
        // 同 load/setLogDebug 的推送行为，避免残留的调试开关漏到后续测试
        Diag.debugEnabled = false
    }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) {
            Diag.info(TAG, "无已保存设置，使用默认值")
            return
        }
        try {
            val props = Properties()
            // 必须显式 UTF-8 读：Properties.load(InputStream) 规范固定 ISO-8859-1，
            // 用户手填的中文缓存路径会变 mojibake，缓存静默写到错误位置（F36 审计 R2）。
            // 插件自写的 Properties.store Unicode 转义由 load(Reader) 原生解析，往返不受影响。
            f.reader(Charsets.UTF_8).use { props.load(it) }
            quality = Quality.from(props.getProperty(KEY_QUALITY))
            cacheLimitGb = props.getProperty(KEY_CACHE_LIMIT_GB)?.toIntOrNull()?.coerceIn(1, 100) ?: 1
            cacheDirOverride = props.getProperty(KEY_CACHE_DIR_OVERRIDE).orEmpty()
            coverRateVisible = props.getProperty(KEY_COVER_RATE_VISIBLE)?.toIntOrNull()?.coerceIn(1, 20) ?: 6
            coverRateInvisible = props.getProperty(KEY_COVER_RATE_INVISIBLE)?.toIntOrNull()?.coerceIn(1, 20) ?: 2
            startupTab = startupTabFrom(props.getProperty(KEY_STARTUP_TAB))
            logDebug = logDebugFrom(props.getProperty(KEY_LOG_DEBUG))
            amllBridge = amllBridgeFrom(props.getProperty(KEY_AMLL_BRIDGE))
            directKrcLyrics = directKrcLyricsFrom(props.getProperty(KEY_DIRECT_KRC_LYRICS))
        titleButton = titleButtonFrom(props.getProperty(KEY_TITLE_BUTTON))
            preloadAhead = preloadAheadFrom(props.getProperty(KEY_PRELOAD_AHEAD))
            preloadAheadCount = preloadAheadCountFrom(props.getProperty(KEY_PRELOAD_AHEAD_COUNT))
            listenReportEnabled = listenReportEnabledFrom(props.getProperty(KEY_LISTEN_REPORT_ENABLED))
            listenReportThresholdSec = listenReportThresholdFrom(props.getProperty(KEY_LISTEN_REPORT_THRESHOLD))
            danmakuEnabled = danmakuEnabledFrom(props.getProperty(KEY_DANMAKU_ENABLED))
            for (g in RowGesture.entries) {
                val def = DEFAULT_ROW_GESTURES[g] ?: RowAction.NONE
                rowGestures[g] = RowAction.from(props.getProperty(KEY_ROW_GESTURE_PREFIX + g.key), def)
            }
            // 推送调试日志开关（Diag 不反向读 Settings，依赖方向 sidecar → diag）
            Diag.debugEnabled = logDebug
            Diag.info(
                TAG,
                "已载入设置：音质=${quality.label} 启动页=$startupTab 调试日志=$logDebug AMLL适配=$amllBridge",
            )
        } catch (e: Exception) {
            Diag.warn(TAG, "读取设置失败：${e.message}")
        }
    }

    fun setQuality(q: Quality) {
        quality = q
        save()
        Diag.info(TAG, "音质已设为 ${q.label}")
    }

    /** 设置缓存容量上限（GB）；生效需重启（目录配额在 configure 时应用）。 */
    fun setCacheLimitGb(gb: Int) {
        cacheLimitGb = gb.coerceIn(1, 100)
        save()
        Diag.info(TAG, "缓存上限已设为 $cacheLimitGb GB")
    }

    /**
     * 变更缓存根目录。调用前 UI 必须让用户明确选择「迁移」或「删除」：
     * 迁移用 [StorageMover.move]，删除用 [StorageMover.deleteAll]，两者都在
     * 变更前对旧目录执行。本方法只记录新位置。
     */
    fun setCacheDirOverride(path: String) {
        cacheDirOverride = path.trim()
        save()
        Diag.info(TAG, "缓存目录已变更：${cacheDirOverride.ifBlank { "(默认)" }}")
    }

    /** 设置封面限流（次/秒）；立即生效（CoverRateLimiter.DEFAULT 引用可变字段）。 */
    fun setCoverRate(visible: Int, invisible: Int) {
        coverRateVisible = visible.coerceIn(1, 20)
        coverRateInvisible = invisible.coerceIn(1, 20)
        save()
        Diag.info(TAG, "封面限流已设为 $coverRateVisible/$coverRateInvisible 每秒")
    }

    /**
     * 设置启动页；只接受合法值（KugouLiteTab 枚举名小写或 discover 别名），
     * 非法值经 [startupTabFrom] 回退 home，不抛异常。
     */
    fun setStartupTab(tab: String) {
        startupTab = startupTabFrom(tab)
        save()
        Diag.info(TAG, "启动页已设为 $startupTab")
    }

    /** 设置调试日志开关；立即生效并持久化。 */
    fun setLogDebug(v: Boolean) {
        logDebug = v
        // 立即推送（同 load），保证开关切换即时生效
        Diag.debugEnabled = v
        save()
        Diag.info(TAG, "调试日志已${if (v) "开启" else "关闭"}")
    }
    /**
     * 保存标题栏按钮开关。
     *
     * 无需重启：`TitleButtonHook.Content` 每次组合都读 [titleButton]，
     * 改完下一次重组就生效（hook 一直注册着，只是画或不画）。
     */
    fun setTitleButton(v: Boolean) {
        titleButton = v
        save()
        Diag.info(TAG, "标题栏按钮已${if (v) "显示" else "隐藏"}")
    }

    /**
     * 保存「AMLL适配」总开关。
     *
     * ## 生效时机（两半，不要混）
     *
     * - **外部播放源**：调用方（设置页）紧接着调
     *   [cn.spw.kugou.lite.host.AmllExternalPlayback.setEnabled] —— 关闭即刻注销
     *   MBean，AMLL 立刻退回原生界面，**不用重启**。这是用户最在意的副作用，
     *   必须立刻生效。
     * - **TTML 投喂 / 底栏**：[cn.spw.kugou.lite.KugouLitePlugin.start] 一次性把
     *   身份来源 configure 给桥，运行中拆线只能 close()，那会连带撤回已投喂的
     *   TTML 与底栏 —— 用户看起来就是「歌词突然全没了」。所以这一半留给下次
     *   启动按新值接线（日志里明确写「重启后生效」）。
     *
     * ## 为什么本方法不直接调 setEnabled
     *
     * 依赖方向是 host → sidecar，sidecar 不得反向 import host 包（同本文件
     * LEGAL_STARTUP_TABS 不回引 ui 枚举的理由）。让 UI 层同时调两处，边界干净。
     */
    fun setAmllBridge(v: Boolean) {
        amllBridge = v
        save()
        Diag.info(TAG, "AMLL适配已${if (v) "开启" else "关闭"}（歌词/底栏重启插件后生效，外部播放源即时生效）")
    }
    /** G10：预载设置一并落盘（开关与数量同改一次 IO）。 */
    /** G15：开关与阈值（coerce 10..300；0 由调用方表达禁用）。必须 save()——
     * 二轮审查：这是隐私开关，不落盘的话用户关掉后插件重启会被静默重开。 */
    fun setListenReport(enabled: Boolean, thresholdSec: Int) {
        listenReportEnabled = enabled
        listenReportThresholdSec = if (thresholdSec == 0) 0 else thresholdSec.coerceIn(10, 300)
        save()
    }

    /** G15 开关解析：null/非法回退默认开（正向功能，用户可显式关）。 */
    fun listenReportEnabledFrom(raw: String?): Boolean = raw?.toBooleanStrictOrNull() ?: true

    /** G15 阈值解析：0=禁用放行，其余夹 10..300，默认 60。 */
    fun listenReportThresholdFrom(raw: String?): Int =
        raw?.toIntOrNull()?.let { if (it == 0) 0 else it.coerceIn(10, 300) } ?: 60

    /** 弹幕开关解析：仅明确写了 true 才算开（与 [amllBridgeFrom] 同向，默认关）。 */
    fun danmakuEnabledFrom(raw: String?): Boolean =
        raw?.trim()?.equals("true", ignoreCase = true) == true

    /** 保存弹幕开关并落盘；下次组合即生效（overlay 每次重组都读 [danmakuEnabled]）。 */
    fun setDanmakuEnabled(v: Boolean) {
        danmakuEnabled = v
        save()
        Diag.info(TAG, "弹幕已${if (v) "开启" else "关闭"}")
    }

    /** 直接传输原始 KRC 开关解析：null/非法回退默认开，显式写 false 才关闭。 */
    fun directKrcLyricsFrom(raw: String?): Boolean =
        raw?.trim()?.lowercase()?.toBooleanStrictOrNull() ?: true

    /** 保存实验功能「直接传输 KRC 歌词」开关并落盘，下次切歌立即生效。 */
    fun setDirectKrcLyrics(v: Boolean) {
        directKrcLyrics = v
        save()
        Diag.info(TAG, "直接传输 KRC 歌词（实验）已${if (v) "开启" else "关闭"}")
    }

    fun setPreload(ahead: Boolean, count: Int) {
        preloadAhead = ahead
        preloadAheadCount = count.coerceIn(0, 20)
        save()
    }

    private fun save() {
        val f = file ?: run {
            Diag.warn(TAG, "未配置数据目录，设置仅保存在内存")
            return
        }
        try {
            f.parentFile?.mkdirs()
            val props = Properties().apply {
                setProperty(KEY_QUALITY, quality.value)
                setProperty(KEY_CACHE_LIMIT_GB, cacheLimitGb.toString())
                setProperty(KEY_CACHE_DIR_OVERRIDE, cacheDirOverride)
                setProperty(KEY_COVER_RATE_VISIBLE, coverRateVisible.toString())
                setProperty(KEY_COVER_RATE_INVISIBLE, coverRateInvisible.toString())
                setProperty(KEY_STARTUP_TAB, startupTab)
                setProperty(KEY_LOG_DEBUG, logDebug.toString())
                setProperty(KEY_AMLL_BRIDGE, amllBridge.toString())
                setProperty(KEY_DIRECT_KRC_LYRICS, directKrcLyrics.toString())
                setProperty(KEY_TITLE_BUTTON, titleButton.toString())
            setProperty(KEY_PRELOAD_AHEAD, preloadAhead.toString())
            setProperty(KEY_PRELOAD_AHEAD_COUNT, preloadAheadCount.toString())
                setProperty(KEY_LISTEN_REPORT_ENABLED, listenReportEnabled.toString())
                setProperty(KEY_LISTEN_REPORT_THRESHOLD, listenReportThresholdSec.toString())
                setProperty(KEY_DANMAKU_ENABLED, danmakuEnabled.toString())
                for (g in RowGesture.entries) {
                    setProperty(KEY_ROW_GESTURE_PREFIX + g.key, rowGestureAction(g).value)
                }
            }
            // 2026-12-13 起经 NAtomicProps 落盘（先写临时文件再整体替换）：直接写目标文件的话，
            // 写到一半被打断，磁盘上就是个空文件或半截文件，下次启动设置全丢或读到一半。
            if (!NAtomicProps.store(f, props, "Kugou Lite settings")) {
                Diag.warn(TAG, "保存设置失败，磁盘上仍是之前的那一份")
            }
        } catch (e: Exception) {
            Diag.warn(TAG, "保存设置失败：${e.message}")
        }
    }

    /**
     * 把设置里的音质档位转成接口参数。
     *
     * `AUTO` 走 128（最稳），实际能否取到更高音质由 [resolveQualityChain] 决定。
     */
    fun requestQuality(): String = when (quality) {
        Quality.AUTO, Quality.STANDARD -> "128"
        Quality.HIGH -> "320"
        Quality.LOSSLESS -> "flac"
    }

    /**
     * 音质降级链：按用户偏好从高到低。
     *
     * 非会员请求 flac 失败时，会依次退到 320 → 128，
     * 而不是直接失败。
     */
    fun resolveQualityChain(): List<String> = when (quality) {
        Quality.AUTO -> listOf("320", "128")
        Quality.STANDARD -> listOf("128")
        Quality.HIGH -> listOf("320", "128")
        Quality.LOSSLESS -> listOf("flac", "320", "128")
    }
}
