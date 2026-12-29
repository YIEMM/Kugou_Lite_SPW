package cn.spw.kugou.lite.widget

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import cn.spw.kugou.lite.sidecar.DiscoverConfig
import cn.spw.kugou.lite.sidecar.RecentPlaylistStore
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.ui.KugouColors

/**
 * 酷狗 Lite SPW 自定义小组件公开 Kotlin SDK（供 `widgets/` 目录下的 `.zip` 包内用户代码实现）。
 *
 * 支持两种开发模式：
 * 1. [KugouCustomWidget]：完整 Compose UI 模式，完全自由绘制卡片内容（需使用 Compose Compiler 编译）。
 * 2. [KugouDataWidget]：纯 Kotlin 逻辑模式，无需 Compose Compiler，在后台线程执行自定义逻辑并
 *    返回 [KugouWidgetView]，由插件内置 `SaltCard` 原生自动适配渲染。
 */
interface KugouCustomWidget {
    @Composable
    fun Content(ctx: KugouWidgetContext)
}

/**
 * 纯 Kotlin 逻辑小组件接口（推荐给不想配 Compose 编译器的开发者）。
 *
 * [render] 会在后台 IO 线程调用，可安全调用 [KugouWidgetContext.searchSongs]、
 * [KugouWidgetContext.loadPlaylistSongs]、[KugouWidgetContext.loadRankSongs] 等阻塞方法。
 */
interface KugouDataWidget {
    fun render(ctx: KugouWidgetContext): KugouWidgetView
}

/**
 * 插件自动计算的卡片布局形态。
 *
 * 小组件无需手动声明适配逻辑，插件内置渲染器会自动按 [KugouWidgetLayout] 调整列数和密度；
 * 若自定义 Compose 小组件想针对不同栏数做精细排版，也可直接读取 `ctx.layout` 或 [LocalKugouWidgetLayout]。
 */
enum class KugouWidgetLayoutMode {
    /** 微组件（1x1 格子，如纯图标 / 单按钮 / 小状态徽标）。 */
    Micro,

    /** 单栏窄卡（例如 3~4 栏下占 1 栏，可用宽度 < 320dp）。 */
    Compact,

    /** 标准单栏（例如 1~2 栏下占 1 栏，可用宽度 320~519dp）。 */
    Standard,

    /** 宽幅（占 2 栏或可用宽度 520~779dp）。 */
    Wide,

    /** 超宽 / 通栏（占 3~4 栏或可用宽度 >= 780dp）。 */
    UltraWide,
}

/** 当前小组件所处的发现页栏数与自身跨栏 / 二维网格布局信息。 */
data class KugouWidgetLayout(
    /** 发现页当前生效的总栏数（1..4）。 */
    val pageColumns: Int = 2,
    /** 当前这张小组件实际占用的栏数（1..pageColumns）。 */
    val spanColumns: Int = 1,
    /** 当前小组件卡片可用宽度（dp）。 */
    val availableWidthDp: Float = 360f,
    /** 当前卡片的尺寸档位。 */
    val cardSize: DiscoverConfig.CardSize = DiscoverConfig.CardSize.Standard,
    /** 当前二维 Bento 网格总列数（4栏=8, 3栏=6, 2栏=8, 1栏=8）。 */
    val gridColumns: Int = 8,
    /** 当前小组件占用的网格宽度（格数，如 1/2/4/6/8）。 */
    val gridW: Int = 2,
    /** 当前小组件占用的网格高度（格数，如 1/2/4）。 */
    val gridH: Int = 2,
    /** 当前小组件可用高度（dp，0 表示自适应内容高度）。 */
    val availableHeightDp: Float = 0f,
) {
    /** 自动推导的布局形态。 */
    val mode: KugouWidgetLayoutMode
        get() = when {
            gridW == 1 && gridH == 1 -> KugouWidgetLayoutMode.Micro
            spanColumns >= 3 || availableWidthDp >= 780f -> KugouWidgetLayoutMode.UltraWide
            spanColumns == 2 || availableWidthDp >= 520f -> KugouWidgetLayoutMode.Wide
            availableWidthDp < 320f -> KugouWidgetLayoutMode.Compact
            else -> KugouWidgetLayoutMode.Standard
        }

    /** 自动推荐的瓷贴 / 封面网格列数（无需小组件自行声明）。 */
    val recommendedGridColumns: Int
        get() = when (mode) {
            KugouWidgetLayoutMode.Micro -> 1
            KugouWidgetLayoutMode.Compact -> 2
            KugouWidgetLayoutMode.Standard -> 2
            KugouWidgetLayoutMode.Wide -> 4
            KugouWidgetLayoutMode.UltraWide -> if (spanColumns >= 4 || availableWidthDp >= 960f) 6 else 4
        }

    /** 自动推荐的歌曲列表列数（1x1/1栏->1列，2栏->2列，3~4栏->3列）。 */
    val recommendedSongColumns: Int
        get() = when (mode) {
            KugouWidgetLayoutMode.Micro, KugouWidgetLayoutMode.Compact, KugouWidgetLayoutMode.Standard -> 1
            KugouWidgetLayoutMode.Wide -> 2
            KugouWidgetLayoutMode.UltraWide -> 3
        }

    /** 自动推荐展示的曲目数量（兼顾跨栏列数与固定网格高度，避免底部半行裁切）。 */
    val recommendedSongCount: Int
        get() {
            if (mode == KugouWidgetLayoutMode.Micro) return 1
            val perCol = when {
                availableHeightDp in 1f..210f -> 2
                availableHeightDp in 211f..320f -> 4
                availableHeightDp > 320f -> 5
                cardSize.tall || gridH >= 4 -> 5
                else -> 4
            }
            return perCol * recommendedSongColumns
        }

    companion object {
        val Default = KugouWidgetLayout()
    }
}

/** CompositionLocal：任意嵌套在自定义 Compose 小组件内部的子组件也可直接读取当前栏数布局。 */
val LocalKugouWidgetLayout = compositionLocalOf { KugouWidgetLayout.Default }

/** [KugouWidgetView] 中的可点击快捷瓷贴。 */
data class KugouWidgetTile(
    val title: String,
    val subtitle: String = "",
    val action: String,
    val accent: Boolean = false,
)

/** [KugouDataWidget.render] 返回的原生渲染视图模型。 */
data class KugouWidgetView(
    val title: String? = null,
    val subtitle: String = "",
    val badge: String = "",
    val lines: List<String> = emptyList(),
    val tiles: List<KugouWidgetTile> = emptyList(),
    val songs: List<Song> = emptyList(),
    val action: String = "",
)

/** 传递给用户自定义 Kotlin 小组件的宿主上下文。 */
interface KugouWidgetContext {
    /** 小组件唯一 ID（`custom:<slug>`）。 */
    val widgetId: String

    /** `widget.json` 声明的标题。 */
    val title: String

    /** `widget.json` 声明的描述。 */
    val description: String

    /** 当前发现页栏数与本卡片跨栏布局快照（含自动推荐列数与形态）。 */
    val layout: KugouWidgetLayout

    /** 当前发现页总栏数（1..4）。 */
    val pageColumns: Int get() = layout.pageColumns

    /** 当前小组件实际占用的栏数（1..pageColumns）。 */
    val spanColumns: Int get() = layout.spanColumns

    /** 当前卡片可用宽度（dp）。 */
    val availableWidthDp: Float get() = layout.availableWidthDp

    /** 自动推导的布局形态（Compact / Standard / Wide / UltraWide）。 */
    val layoutMode: KugouWidgetLayoutMode get() = layout.mode

    /** 自动推荐的瓷贴/网格列数。 */
    val recommendedGridColumns: Int get() = layout.recommendedGridColumns

    /** 自动推荐的歌曲列表列数（1 / 2 / 3）。 */
    val recommendedSongColumns: Int get() = layout.recommendedSongColumns

    /** 自动推荐的曲目数量。 */
    val recommendedSongCount: Int get() = layout.recommendedSongCount

    /** 当前卡片的尺寸档位。 */
    val cardSize: DiscoverConfig.CardSize get() = layout.cardSize

    /** 当前是否处于加长模式（Tall / Span2Tall / Span3Tall / Large）。 */
    val isTall: Boolean get() = cardSize.tall

    /** 当前是否处于跨多栏或通栏模式（spanColumns >= 2 或 spanFull）。 */
    val isWide: Boolean get() = spanColumns >= 2 || cardSize.spanFull

    /** 当前布局建议展示的曲目数量（自动随栏数与高度缩放）。 */
    val songCount: Int get() = layout.recommendedSongCount

    /** `widget.json` 中 `"config": { ... }` 透传的自定义配置表。 */
    val config: Map<String, Any?>

    /** 当前 Salt Player 主题配色（深浅色 + 动态主题强调色）。 */
    val colors: KugouColors

    /** 当前热重载版本号（每次点「重载」递增）。 */
    val reloadVersion: Int

    /** 执行内置动作 URI（`playlist:` / `rank:` / `artist:` / `album:` / `search:` / `tab:` / `url:`）。 */
    fun executeAction(action: String, fallbackTitle: String = title)

    /** 通过高优先级交互通道起播歌曲列表。 */
    fun playSongs(songs: List<Song>, startIndex: Int = 0, sourceLabel: String = title)

    /** 搜索酷狗歌曲（阻塞，请在协程/后台线程或 [KugouDataWidget.render] 中调用）。 */
    fun searchSongs(keyword: String, page: Int = 1): List<Song>

    /** 拉取歌单曲目（阻塞）。 */
    fun loadPlaylistSongs(playlistId: String, listId: String = "", pageSize: Int = 30): List<Song>

    /** 拉取榜单曲目（阻塞）。 */
    fun loadRankSongs(rankId: String, pageSize: Int = 30): List<Song>

    /** 获取本地历史播放歌单记录。 */
    fun recentPlaylists(): List<RecentPlaylistStore.Entry>

    /** 当前正在播放的轨道 ID（如 `kugou-<hash>`，无播放时为空串）。 */
    fun currentTrackId(): String

    /** 判断某首歌是否为当前正在播放的曲目。 */
    fun isPlaying(song: Song): Boolean

    /** 写入插件诊断日志。 */
    fun log(message: String)

    fun configString(key: String, default: String = ""): String =
        config[key]?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: default

    fun configInt(key: String, default: Int = 0): Int =
        when (val v = config[key]) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull() ?: default
            else -> default
        }

    fun configBool(key: String, default: Boolean = false): Boolean =
        when (val v = config[key]) {
            is Boolean -> v
            is String -> v.trim().equals("true", ignoreCase = true)
            else -> default
        }
}
